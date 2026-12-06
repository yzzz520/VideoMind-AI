package org.example.aispringboot.task;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 把上传的视频整理成"浏览器一定能顺播"的形态。
 *
 * 两件事：
 * 1. 编码不在放行档位就真转码。放行档位是 H.264 + Main/Baseline + level ≤ 4.0 +
 *    yuv420p + 1080p 以内 + AAC。实测同一部 1080p 片，High / level 4.1 / 有 B 帧
 *    的版本在 Edge 硬解上播到 35 秒左右画面定住、进度条不走，换成 Main / 4.0 / 无 B 帧
 *    内容完全一样就一路顺播，所以 High 不再放行。
 * 2. 已经在放行档位的，只重建索引（-c copy + faststart），几秒钟，不损失画质。
 */
@Service
public class MediaNormalizationService {

    private static final Logger log = LoggerFactory.getLogger(MediaNormalizationService.class);

    /** 转码允许的最长时间。GPU 编码 8 分钟片子通常 30 秒内，这里留足余量。 */
    private static final long TRANSCODE_TIMEOUT_SECONDS = 1800;
    private static final long PROBE_TIMEOUT_SECONDS = 30;

    /** 硬解最稳的一档 profile：Main / Baseline / Constrained Baseline，High 一律重编码。 */
    private static final Set<String> SAFE_PROFILES = Set.of("main", "baseline", "constrained baseline");

    /** 输出分辨率上限，等比缩，超过就压到 1080p */
    private static final String SCALE_FILTER =
            "scale='min(1920,iw)':'min(1080,ih)':force_original_aspect_ratio=decrease,"
                    + "scale=trunc(iw/2)*2:trunc(ih/2)*2";

    private final boolean enabled;
    private final Path ffmpegPath;
    private final Path ffprobePath;

    public MediaNormalizationService(
            @Value("${videomind.media.normalize-on-upload:true}") boolean enabled,
            @Value("${videomind.media.ffmpeg-path:}") String ffmpegPath,
            @Value("${videomind.media.ffprobe-path:}") String ffprobePath) {
        this.enabled = enabled;
        this.ffmpegPath = blankToNull(ffmpegPath);
        this.ffprobePath = blankToNull(ffprobePath) != null
                ? blankToNull(ffprobePath)
                : siblingProbe(this.ffmpegPath);
    }

    private static Path blankToNull(String value) {
        return value == null || value.isBlank() ? null : Path.of(value).toAbsolutePath().normalize();
    }

    /** ffmpeg 同目录一般就有 ffprobe，省得再配一个参数。 */
    private static Path siblingProbe(Path ffmpeg) {
        if (ffmpeg == null || ffmpeg.getParent() == null) {
            return null;
        }
        Path candidate = ffmpeg.getParent().resolve("ffprobe.exe");
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    /**
     * 入口：上传落盘后立刻调用。
     */
    public void normalizeForPlayback(Path media) {
        if (!enabled || !isMp4(media)) {
            return;
        }
        if (ffmpegPath == null || !Files.isRegularFile(ffmpegPath)) {
            log.warn("跳过视频整理：FFmpeg 不存在 {}", ffmpegPath);
            return;
        }

        MediaInfo info = probe(media);
        if (info != null && info.browserSafe()) {
            remux(media);
        } else {
            transcode(media, info);
        }
    }

    // ------------------------------------------------------------------
    // 探测
    // ------------------------------------------------------------------

    private record MediaInfo(String videoCodec, String pixFmt, String profile, Integer level,
                             int width, int height, String audioCodec) {

        /**
         * 浏览器能直接顺播的组合。
         *
         * 这里刻意收得比「H.264 就行」严得多：实测同一部 1080p 片，
         * High / level 4.1 / 有 B 帧的版本在 Edge 硬解上播到 35 秒就定住，
         * 换成 Main / level 4.0 / 无 B 帧、内容完全一样就顺播到底。
         * 所以只放行这一档，其余一律重编码，别指望播放器自己扛。
         */
        boolean browserSafe() {
            boolean videoOk = "h264".equalsIgnoreCase(videoCodec)
                    && pixFmt != null
                    && pixFmt.equals("yuv420p")
                    && profile != null
                    && SAFE_PROFILES.contains(profile.toLowerCase(Locale.ROOT))
                    && level != null
                    && level <= 40
                    && width > 0
                    && width <= 1920
                    && height > 0
                    && height <= 1080;
            boolean audioOk = audioCodec == null || "aac".equalsIgnoreCase(audioCodec);
            return videoOk && audioOk;
        }
    }

    private MediaInfo probe(Path media) {
        if (ffprobePath == null || !Files.isRegularFile(ffprobePath)) {
            log.warn("FFprobe 不可用，按需要转码处理：{}", media.getFileName());
            return null;
        }
        try {
            Map<String, String> video = probeStream(media, "v:0",
                    "codec_name,pix_fmt,profile,level,width,height");
            String videoCodec = video.get("codec_name");
            String pixFmt = video.get("pix_fmt");
            String profile = video.get("profile");
            Integer level = parseInt(video.get("level"));
            int width = parseInt(video.get("width")) == null ? 0 : parseInt(video.get("width"));
            int height = parseInt(video.get("height")) == null ? 0 : parseInt(video.get("height"));
            String audioCodec = probeStream(media, "a:0", "codec_name").get("codec_name");

            log.info("视频编码探测：{} video={} pix_fmt={} profile={} level={} {}x{} audio={}",
                    media.getFileName(), videoCodec, pixFmt, profile, level, width, height, audioCodec);
            return new MediaInfo(videoCodec, pixFmt, profile, level, width, height, audioCodec);
        } catch (Exception e) {
            log.warn("视频编码探测失败：{} ({})", media.getFileName(), e.getMessage());
            return null;
        }
    }

    /** 读单个流的关键字段，输出形如 codec_name=h264 的逐行 key=value，缺的字段不会出现 */
    private Map<String, String> probeStream(Path media, String stream, String entries)
            throws IOException, InterruptedException {
        List<String> command = List.of(
                ffprobePath.toString(),
                "-v", "error",
                "-select_streams", stream,
                "-show_entries", "stream=" + entries,
                "-of", "default=noprint_wrappers=1",
                media.toString());
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return Map.of();
        }
        Map<String, String> values = new HashMap<>();
        for (String line : output.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                values.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        return values;
    }

    private static Integer parseInt(String value) {
        if (value == null || value.isBlank() || "N/A".equalsIgnoreCase(value)) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 只重建索引：已经是 H.264
    // ------------------------------------------------------------------

    private void remux(Path media) {
        Path temporary = temporaryFor(media);
        List<String> command = List.of(
                ffmpegPath.toString(),
                "-y", "-hide_banner", "-loglevel", "error",
                "-fflags", "+genpts",
                "-i", media.toString(),
                "-map", "0:v:0",
                "-map", "0:a:0?",
                "-c", "copy",
                "-movflags", "+faststart",
                temporary.toString());
        long originalSize = sizeOf(media);
        if (runFfmpeg(command, 300)) {
            try {
                replace(temporary, media);
                log.info("视频索引重建完成：{}，{}MB -> {}MB",
                        media.getFileName(), originalSize / 1024 / 1024, sizeOf(media) / 1024 / 1024);
            } catch (IllegalStateException e) {
                log.warn("视频索引替换失败，保留原文件 {}：{}", media.getFileName(), e.getMessage());
                deleteQuietly(temporary);
            }
        } else {
            deleteQuietly(temporary);
        }
    }

    // ------------------------------------------------------------------
    // 真转码：HEVC / 10bit / 非 AAC
    // ------------------------------------------------------------------

    private void transcode(Path media, MediaInfo info) {
        String source = info == null ? "未知编码" : info.videoCodec() + "/" + info.pixFmt();
        log.info("视频需要转码为 H.264：{}（源 {}）", media.getFileName(), source);

        Path temporary = temporaryFor(media);
        long originalSize = sizeOf(media);
        long startedAt = System.nanoTime();

        boolean done = runFfmpeg(buildTranscodeCommand(media, temporary, true), TRANSCODE_TIMEOUT_SECONDS);
        if (!done) {
            // 显卡编码失败（显存被 ASR 占着、驱动不认等）就退回 CPU，慢一点但一定能成
            deleteQuietly(temporary);
            log.warn("GPU 转码失败，改用 CPU libx264 重试：{}", media.getFileName());
            done = runFfmpeg(buildTranscodeCommand(media, temporary, false), TRANSCODE_TIMEOUT_SECONDS);
        }

        if (!done) {
            deleteQuietly(temporary);
            log.warn("视频转码失败，保留原文件（浏览器可能卡顿）：{}", media.getFileName());
            return;
        }

        try {
            replace(temporary, media);
        } catch (IllegalStateException e) {
            log.warn("转码后替换失败，保留原文件 {}：{}", media.getFileName(), e.getMessage());
            deleteQuietly(temporary);
            return;
        }
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        log.info("视频转码完成：{}，{}MB -> {}MB，耗时 {}ms",
                media.getFileName(), originalSize / 1024 / 1024, sizeOf(media) / 1024 / 1024, elapsedMs);
    }

    private List<String> buildTranscodeCommand(Path media, Path temporary, boolean useGpu) {
        List<String> command = new ArrayList<>(List.of(
                ffmpegPath.toString(),
                "-y", "-hide_banner", "-loglevel", "error",
                "-fflags", "+genpts",
                "-i", media.toString(),
                "-map", "0:v:0",
                "-map", "0:a:0?"));

        if (useGpu) {
            command.addAll(List.of(
                    "-c:v", "h264_nvenc",
                    "-preset", "p4",
                    "-rc", "vbr",
                    "-cq", "23",
                    "-b:v", "0"));
        } else {
            command.addAll(List.of(
                    "-c:v", "libx264",
                    "-preset", "veryfast",
                    "-crf", "23"));
        }

        // 目标是"任何硬解都能顺播"：Main + level 4.0 + 无 B 帧 + 固定 GOP。
        // High profile 的 8x8 变换和加权预测会把一部分显卡驱动带进死循环，
        // 表现就是播放一会儿画面定住、进度条不走。这两组选项分开写，
        // 因为 nvenc 不认 keyint_min / sc_threshold，混在一起会让 GPU 路径直接失败。
        if (useGpu) {
            command.addAll(List.of(
                    "-profile:v", "main",
                    "-level", "4.0",
                    "-g", "48",
                    "-bf", "0"));
        } else {
            command.addAll(List.of(
                    "-profile:v", "main",
                    "-level", "4.0",
                    "-g", "48",
                    "-keyint_min", "48",
                    "-sc_threshold", "0",
                    "-bf", "0",
                    "-refs", "4"));
        }

        command.addAll(List.of(
                // 宽高必须是偶数，否则 yuv420p 编码直接报错；同时把超过 1080p 的压下来
                "-vf", SCALE_FILTER,
                "-pix_fmt", "yuv420p",
                "-c:a", "aac",
                "-b:a", "160k",
                "-ac", "2",
                "-movflags", "+faststart",
                "-max_muxing_queue_size", "1024",
                temporary.toString()));
        return command;
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    private boolean runFfmpeg(List<String> command, long timeoutSeconds) {
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Process process = builder.start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
                log.warn("FFmpeg 超时（{} 秒）", timeoutSeconds);
                return false;
            }
            return process.exitValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            log.warn("FFmpeg 启动失败：{}", e.getMessage());
            return false;
        }
    }

    private Path temporaryFor(Path media) {
        return media.resolveSibling(media.getFileName() + ".playback.tmp.mp4");
    }

    private long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0;
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.debug("删除临时文件失败：{}", path, e);
        }
    }

    private void replace(Path source, Path target) throws IllegalStateException {
        try {
            Files.move(source, target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException io) {
                throw new IllegalStateException("替换视频失败：" + io.getMessage(), io);
            }
        } catch (IOException e) {
            throw new IllegalStateException("替换视频失败：" + e.getMessage(), e);
        }
    }

    private boolean isMp4(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        return name.endsWith(".mp4");
    }
}
