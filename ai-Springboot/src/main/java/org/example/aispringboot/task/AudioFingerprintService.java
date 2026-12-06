package org.example.aispringboot.task;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 音频指纹：判断"这是不是同一部片子"。
 *
 * 不能用文件 SHA256——转码、换封装、换个清晰度，SHA 全变，但片子还是那部。
 * 这里取音频前 300 秒的能量走势：每 0.25 秒算一次均方根音量，量化成 0-15 的等级。
 * 声音的起伏是内容本身决定的，重新编码只会让数值轻微抖动，不影响整体形状。
 */
@Service
public class AudioFingerprintService {

    private static final Logger log = LoggerFactory.getLogger(AudioFingerprintService.class);

    private static final int SAMPLE_RATE = 8000;
    private static final int SAMPLE_BYTES = 2;
    private static final double POINT_SECONDS = 0.25;
    private static final int MAX_SECONDS = 300;
    private static final int LEVELS = 16;
    /** 量化下界：低于这个分贝当作完全静音。 */
    private static final double FLOOR_DB = -70.0;

    private final Path ffmpegPath;

    public AudioFingerprintService(@Value("${videomind.media.ffmpeg-path:}") String ffmpegPath) {
        this.ffmpegPath = ffmpegPath == null || ffmpegPath.isBlank()
                ? null
                : Path.of(ffmpegPath).toAbsolutePath().normalize();
    }

    /** 指纹结果：时长 + 等级序列。 */
    public record Fingerprint(long durationMs, String signature) {
    }

    /**
     * 计算音频指纹。失败返回 null，调用方按"没有命中"处理。
     */
    public Fingerprint fingerprint(Path media) {
        if (ffmpegPath == null || !Files.isRegularFile(ffmpegPath)) {
            log.warn("跳过指纹计算：FFmpeg 不存在");
            return null;
        }
        long startedAt = System.nanoTime();
        try {
            byte[] pcm = readPcm(media);
            if (pcm == null || pcm.length < SAMPLE_RATE * SAMPLE_BYTES) {
                log.warn("指纹计算失败：PCM 太短 {}", media.getFileName());
                return null;
            }
            String signature = signatureOf(pcm);
            long durationMs = probeDurationMs(media);
            log.info("音频指纹：{}，时长 {} 秒，{} 个采样点，耗时 {}ms",
                    media.getFileName(), durationMs / 1000, signature.length(),
                    (System.nanoTime() - startedAt) / 1_000_000);
            return new Fingerprint(durationMs, signature);
        } catch (Exception e) {
            log.warn("音频指纹计算异常：{} ({})", media.getFileName(), e.getMessage());
            return null;
        }
    }

    /**
     * 两段指纹的相似度，0~1。
     *
     * 逐点比较，允许一个等级的抖动（重新编码会让能量等级偶尔跳一格），
     * 相等或者差一级都算命中。这样同一部片子在不同码率下也能对上。
     */
    public static double similarity(String left, String right) {
        if (left == null || right == null || left.isEmpty() || right.isEmpty()) {
            return 0.0;
        }
        int length = Math.min(left.length(), right.length());
        if (length < 200) {
            return 0.0;
        }
        int matched = 0;
        for (int index = 0; index < length; index++) {
            int a = hexValue(left.charAt(index));
            int b = hexValue(right.charAt(index));
            if (a < 0 || b < 0) {
                continue;
            }
            if (Math.abs(a - b) <= 1) {
                matched++;
            }
        }
        return (double) matched / length;
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    // ------------------------------------------------------------------

    /** 用 ffmpeg 解出前 300 秒的单声道 8kHz 16bit PCM。 */
    private byte[] readPcm(Path media) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(
                ffmpegPath.toString(),
                "-hide_banner", "-loglevel", "error",
                "-i", media.toString(),
                "-vn",
                "-t", String.valueOf(MAX_SECONDS),
                "-ac", "1",
                "-ar", String.valueOf(SAMPLE_RATE),
                "-f", "s16le",
                "-acodec", "pcm_s16le",
                "pipe:1");
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        try (InputStream input = process.getInputStream()) {
            byte[] pcm = input.readAllBytes();
            if (!process.waitFor(180, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return process.exitValue() == 0 ? pcm : null;
        }
    }

    private static String signatureOf(byte[] pcm) {
        int samplesPerPoint = (int) Math.round(SAMPLE_RATE * POINT_SECONDS);
        int pointCount = pcm.length / SAMPLE_BYTES / samplesPerPoint;
        StringBuilder signature = new StringBuilder(pointCount);
        for (int point = 0; point < pointCount; point++) {
            int offset = point * samplesPerPoint * SAMPLE_BYTES;
            double sum = 0.0;
            for (int index = 0; index < samplesPerPoint; index++) {
                int low = pcm[offset + index * 2] & 0xFF;
                int high = pcm[offset + index * 2 + 1];
                int sample = (high << 8) | low;   // 小端 16bit 有符号
                sum += (double) sample * sample;
            }
            double rms = Math.sqrt(sum / samplesPerPoint);
            double db = rms <= 1.0 ? FLOOR_DB : 20 * Math.log10(rms / 32768.0);
            int level = (int) Math.round((db - FLOOR_DB) / -FLOOR_DB * (LEVELS - 1));
            level = Math.max(0, Math.min(LEVELS - 1, level));
            signature.append(Character.forDigit(level, 16));
        }
        return signature.toString();
    }

    /** 读容器里的总时长，用来做粗筛和结果展示。 */
    private long probeDurationMs(Path media) {
        Path ffprobe = ffmpegPath.getParent() == null ? null : ffmpegPath.getParent().resolve("ffprobe.exe");
        if (ffprobe == null || !Files.isRegularFile(ffprobe)) {
            return 0;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    ffprobe.toString(),
                    "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    media.toString());
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes()).trim();
            process.waitFor(30, TimeUnit.SECONDS);
            return Math.round(Double.parseDouble(output) * 1000);
        } catch (Exception e) {
            return 0;
        }
    }
}
