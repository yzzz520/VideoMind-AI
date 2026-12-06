/*
 * TaskController 任务接口入口。
 * 按「前端接口契约 v2」实现任务接口：
 *   POST /api/tasks                       上传文件并创建任务（multipart，可选 SRT）
 *   GET  /api/tasks?page=&size=           任务列表（列表项不含 result）
 *   GET  /api/tasks/{taskId}              任务详情（轮询用）
 *   POST /api/tasks/{taskId}/retry        失败任务重试（生成新 taskId）
 *   DELETE /api/tasks/{taskId}            删除任务和文件
 *   GET  /api/tasks/{taskId}/video        Range 视频流
 *   GET  /api/tasks/{taskId}/subtitles    下载字幕（srt/vtt/json，直返文件流不走信封）
 * 所有 JSON 统一返回 Result{code,message,data} 信封。
 */
package org.example.aispringboot.task;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.example.aispringboot.auth.AuthContext;
import org.example.aispringboot.common.BusinessException;
import org.example.aispringboot.common.ErrorCode;
import org.example.aispringboot.common.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/tasks")
public class TaskController {

    /** 合法媒体后缀（契约 4 媒体限制） */
    private static final Set<String> ALLOWED_EXT = Set.of("mp4", "mov", "mkv", "mp3", "wav", "m4a");

    /** 合法源语言 */
    private static final Set<String> ALLOWED_SOURCE = Set.of("auto", "zh", "yue", "en", "ja", "ko");

    /** 合法目标语言 */
    private static final Set<String> ALLOWED_TARGET = Set.of("zh", "en", "ja", "ko");

    /** 轮询详情只返回前 50 条字幕，完整下载走文件接口。 */
    private static final int PREVIEW_SUBTITLE_LIMIT = 50;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TaskController.class);

    /** 上传时算好的音频指纹，放在任务目录里给 Worker 复用，避免跑完再解一遍音频。 */
    public static final String FINGERPRINT_FILE = ".fingerprint";

    private final TaskRepository taskRepository;
    private final TaskStorageService taskStorageService;
    private final MediaNormalizationService mediaNormalizationService;
    private final AudioFingerprintService audioFingerprintService;
    private final SubtitleLibraryRepository subtitleLibraryRepository;
    private final ObjectMapper objectMapper;
    private final Path storageRoot;

    public TaskController(TaskRepository taskRepository,
                          TaskStorageService taskStorageService,
                          MediaNormalizationService mediaNormalizationService,
                          AudioFingerprintService audioFingerprintService,
                          SubtitleLibraryRepository subtitleLibraryRepository,
                          ObjectMapper objectMapper,
                          @Value("${videomind.storage.root}") String storageRoot) {
        this.taskRepository = taskRepository;
        this.taskStorageService = taskStorageService;
        this.mediaNormalizationService = mediaNormalizationService;
        this.audioFingerprintService = audioFingerprintService;
        this.subtitleLibraryRepository = subtitleLibraryRepository;
        this.objectMapper = objectMapper;
        this.storageRoot = Paths.get(storageRoot).toAbsolutePath().normalize();
    }

    // ---------------------------------------------------------------
    // 3.1 上传文件并创建任务
    // ---------------------------------------------------------------
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<TaskCreatedView> create(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "subtitleFile", required = false) MultipartFile subtitleFile,
            @RequestParam("sourceLang") String sourceLang,
            @RequestParam("targetLang") String targetLang) {

        validateUpload(file, sourceLang, targetLang);
        validateSubtitle(subtitleFile, sourceLang);

        String taskId = generateTaskId();
        String originalFileName = file.getOriginalFilename() == null ? "upload.bin" : file.getOriginalFilename();

        // 流式落盘：{storageRoot}/{taskId}/{fileName}，用 transferTo() 流式写盘，禁止 getBytes()
        Path taskDir = storageRoot.resolve(taskId);
        Path target = taskDir.resolve(safeFileName(originalFileName));
        String subtitlePath = null;
        String filePath = taskId + "/" + safeFileName(originalFileName);
        AudioFingerprintService.Fingerprint fingerprint = null;
        String libraryHit = null;
        try {
            Files.createDirectories(taskDir);
            file.transferTo(target);
            mediaNormalizationService.normalizeForPlayback(target);
            // 先看片库里有没有这部片：命中就直接下发已有字幕，不用等 GPU 跑一遍。
            // 用户自己带了字幕文件的，以他的文件为准，不查片库。
            fingerprint = audioFingerprintService.fingerprint(target);
            if (fingerprint != null && (subtitleFile == null || subtitleFile.isEmpty())) {
                long hitStartedAt = System.currentTimeMillis();
                libraryHit = subtitleLibraryRepository.findMatch(
                        fingerprint.durationMs(), fingerprint.signature(), sourceLang, targetLang);
                if (libraryHit != null) {
                    libraryHit = rebindLibraryResult(
                            libraryHit, taskId, target.toString(), System.currentTimeMillis() - hitStartedAt);
                }
            }
            if (subtitleFile != null && !subtitleFile.isEmpty()) {
                String subtitleName = "source.srt";
                subtitleFile.transferTo(taskDir.resolve(subtitleName));
                subtitlePath = taskId + "/" + subtitleName;
            }
            // 指纹留在任务目录里，跑完直接入库，Worker 不用再解一遍音频
            if (fingerprint != null) {
                Files.writeString(taskDir.resolve(FINGERPRINT_FILE),
                        fingerprint.durationMs() + "\n" + fingerprint.signature());
            }
        } catch (IOException e) {
            taskStorageService.deleteUploadDirectory(taskId);
            throw new BusinessException(ErrorCode.STORAGE_ERROR);
        }

        // 写入任务记录。命中片库的，直接是成功态，用户拿到 taskId 就能播
        String initialStatus = libraryHit != null ? "SUCCEEDED" : "QUEUED";
        int initialProgress = libraryHit != null ? 100 : 0;
        try {
            taskRepository.insert(
                    taskId, filePath, subtitlePath, originalFileName,
                    sourceLang, targetLang, initialStatus, initialProgress,
                    AuthContext.userId());
            if (libraryHit != null) {
                taskRepository.markSucceeded(taskId, libraryHit);
            }
        } catch (RuntimeException e) {
            taskStorageService.deleteUploadDirectory(taskId);
            throw e;
        }

        TaskRow row = taskRepository.findByTaskId(taskId).orElseThrow();
        return Result.ok(TaskCreatedView.of(row.taskId(), row.status(), row.stage(), row.progress(), row.createdAt()));
    }

    /**
     * 片库命中后，把结果里的旧任务痕迹改成这次的新任务。
     *
     * 一份 result.json 是上一次任务产出的，里面的下载链接写着上一个人的 taskId，
     * 直接下发会让用户点"下载字幕"跳到 404。meta 里的旧路径和旧耗时也一样要换掉，
     * 否则页面上会显示"耗时 585 秒"，跟秒出的体验对不上。
     */
    @SuppressWarnings("unchecked")
    private String rebindLibraryResult(String resultJson, String newTaskId, String inputPath, long elapsedMs) {
        try {
            Map<String, Object> root = objectMapper.readValue(resultJson, Map.class);

            Object downloadsRaw = root.get("downloads");
            if (downloadsRaw instanceof Map<?, ?> downloads) {
                Map<String, Object> fixed = new java.util.LinkedHashMap<>();
                downloads.forEach((key, value) -> fixed.put(String.valueOf(key),
                        value instanceof String text
                                ? text.replaceAll("tsk_[0-9a-f]{14}", newTaskId)
                                : value));
                root.put("downloads", fixed);
            }

            Object metaRaw = root.get("meta");
            Map<String, Object> meta = new java.util.LinkedHashMap<>();
            if (metaRaw instanceof Map<?, ?> existing) {
                existing.forEach((key, value) -> meta.put(String.valueOf(key), value));
            }
            meta.put("input", inputPath);
            meta.put("elapsedSeconds", Math.round(elapsedMs / 100.0) / 10.0);
            meta.put("libraryHit", true);
            root.put("meta", meta);

            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            // 重绑失败不影响可用性：字幕本体是对的，只是下载链接可能指向旧任务
            log.warn("重绑片库结果失败，按原样下发：{}", e.getMessage());
            return resultJson;
        }
    }

    // ---------------------------------------------------------------
    // 3.3 任务列表（分页）
    // ---------------------------------------------------------------
    @GetMapping
    public Result<TaskPageView> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {

        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 100);
        String userId = AuthContext.userId();
        List<TaskSummaryView> items = taskRepository.findPage(safePage, safeSize, userId).stream()
                .map(TaskSummaryView::from)
                .toList();
        long total = taskRepository.count(userId);
        return Result.ok(new TaskPageView(items, total, safePage, safeSize));
    }

    // ---------------------------------------------------------------
    // 3.2 查询任务（轮询）
    // ---------------------------------------------------------------
    @GetMapping("/{taskId}")
    public Result<TaskDetailView> detail(@PathVariable String taskId) {
        TaskRow row = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        requireOwner(row);

        TaskDetailView view = new TaskDetailView(
                row.taskId(),
                row.fileName(),
                row.status(),
                row.stage(),
                row.progress(),
                row.errorCode(),
                row.errorMessage(),
                parseResult(row),
                row.createdAt() != null ? org.example.aispringboot.common.TimeUtil.toIsoUtc(row.createdAt()) : null,
                row.updatedAt() != null ? org.example.aispringboot.common.TimeUtil.toIsoUtc(row.updatedAt()) : null,
                row.expiresAt() != null ? org.example.aispringboot.common.TimeUtil.toIsoUtc(row.expiresAt()) : null,
                row.retainForever());
        return Result.ok(view);
    }

    /** Frontend subtitle overlay: full cues without result_json diagnostics. */
    @GetMapping("/{taskId}/cues")
    public Result<TaskCuesView> cues(@PathVariable String taskId) {
        TaskRow row = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        requireOwner(row);
        if (!"SUCCEEDED".equals(row.status()) || row.resultJson() == null || row.resultJson().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "任务尚未生成可用字幕");
        }
        try {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> result = objectMapper.readValue(row.resultJson(), java.util.Map.class);
            @SuppressWarnings("unchecked")
            List<java.util.Map<String, Object>> raw = (List<java.util.Map<String, Object>>) result.get("subtitles");
            if (raw == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "任务没有字幕数据");
            }
            String sourceLang = String.valueOf(result.get("sourceLang"));
            String targetLang = String.valueOf(result.get("targetLang"));
            List<TaskCuesView.CueView> cues = raw.stream().map(item -> {
                String sourceText = SubtitleTextNormalizer.clean(
                        String.valueOf(item.getOrDefault("sourceText", "")));
                String translatedText = SubtitleTextNormalizer.clean(item.get("translatedText") == null
                        ? ""
                        : String.valueOf(item.get("translatedText")));
                return new TaskCuesView.CueView(
                        ((Number) item.get("id")).longValue(),
                        ((Number) item.get("startMs")).longValue(),
                        ((Number) item.get("endMs")).longValue(),
                        sourceText,
                        translatedText,
                        stringList(item.get("sourceLines"), sourceText, sourceLang),
                        stringList(item.get("translatedLines"), translatedText, targetLang));
            }).toList();
            return Result.ok(new TaskCuesView(
                    row.taskId(), sourceLang, targetLang, cues.size(), cues));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "读取字幕 cues 失败");
        }
    }

    @PostMapping("/{taskId}/retention")
    public Result<Void> retention(@PathVariable String taskId, @RequestBody RetentionRequest request) {
        TaskRow row = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        requireOwner(row);
        taskRepository.setRetention(taskId, request.retainForever());
        return Result.ok();
    }

    // ---------------------------------------------------------------
    // 3.4 失败任务重试（生成新 taskId）
    // ---------------------------------------------------------------
    @PostMapping("/{taskId}/retry")
    public Result<TaskCreatedView> retry(@PathVariable String taskId) {
        TaskRow source = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        requireOwner(source);

        if (!"FAILED".equals(source.status())) {
            throw new BusinessException(ErrorCode.TASK_NOT_RETRYABLE, "只有失败的任务可以重试");
        }

        // 契约 3.4：原文件必须还在，被清理了就按任务不存在处理（40401），否则新任务会指向不存在的文件
        Path sourceFile = storageRoot.resolve(source.filePath()).normalize();
        if (!sourceFile.startsWith(storageRoot) || !Files.exists(sourceFile)) {
            throw new BusinessException(ErrorCode.TASK_NOT_FOUND, "任务文件已被清理，请重新上传");
        }

        // 新任务复用原文件路径（不复制，文件在磁盘上），归属沿用原任务
        String newTaskId = generateTaskId();
        taskRepository.insert(
                newTaskId, source.filePath(), source.subtitlePath(), source.fileName(),
                source.sourceLang(), source.targetLang(), "QUEUED", 0,
                source.userId() != null ? source.userId() : AuthContext.userId());

        TaskRow row = taskRepository.findByTaskId(newTaskId).orElseThrow();
        return Result.ok(TaskCreatedView.of(row.taskId(), row.status(), row.stage(), row.progress(), row.createdAt()));
    }

    // ---------------------------------------------------------------
    // 3.7 删除任务：数据库记录（含字幕 result_json）+ 磁盘视频文件
    // ---------------------------------------------------------------
    @DeleteMapping("/{taskId}")
    public Result<Void> delete(@PathVariable String taskId) {
        TaskRow row = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        requireOwner(row);

        // 正在跑的任务还在读写文件和目录，直接拒掉，避免删了记录 Worker 还在写
        if ("RUNNING".equals(row.status())) {
            throw new BusinessException(ErrorCode.TASK_ALREADY_RUNNING, "任务正在处理中，暂时不能删除");
        }

        // 排队中的可以删，但要防一个竞态：点删除的同时 Worker 刚好认领了它。
        // deleteIfQueued 是一条带 status='QUEUED' 条件的 DELETE，影响 0 行就说明被抢走了。
        if ("QUEUED".equals(row.status()) && !taskRepository.deleteIfQueued(taskId)) {
            throw new BusinessException(ErrorCode.TASK_ALREADY_RUNNING, "任务刚好开始处理，请等它结束或稍后重试");
        }
        if (!"QUEUED".equals(row.status())) {
            taskRepository.deleteByTaskId(taskId);
        }
        taskStorageService.deleteWorkDirectory(taskId);

        // 重试任务与原任务共用同一个文件，只有最后一个引用被删时才清理磁盘
        if (!taskRepository.existsByFilePath(row.filePath(), taskId)) {
            taskStorageService.deleteUploadDirectory(taskId);
        }
        return Result.ok();
    }

    // ---------------------------------------------------------------
    // 3.6 视频/音频流（支持 HTTP Range，浏览器才能拖动进度条）
    // ---------------------------------------------------------------
    @GetMapping("/{taskId}/video")
    public ResponseEntity<StreamingResponseBody> video(
            @PathVariable String taskId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) throws IOException {

        TaskRow row = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        requireOwner(row);

        // 路径穿越防护：规范化之后必须仍在存储根目录内
        Path file = storageRoot.resolve(row.filePath()).normalize();
        if (!file.startsWith(storageRoot) || !Files.exists(file)) {
            throw new BusinessException(ErrorCode.TASK_NOT_FOUND, "任务文件已被清理，请重新上传");
        }

        long total = Files.size(file);
        MediaType mediaType = MediaType.parseMediaType(guessContentType(file));

        // 没有 Range 头：完整返回，同时声明 Accept-Ranges，浏览器据此判断能否拖动
        if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) {
            StreamingResponseBody whole = out -> copyRange(file, 0, total, out);
            return ResponseEntity.ok()
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .contentType(mediaType)
                    .contentLength(total)
                    .body(whole);
        }

        // 只处理第一段 Range，播放器不会发多段
        String spec = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return rangeNotSatisfiable(total);
        }

        long start;
        long end;
        try {
            String left = spec.substring(0, dash).trim();
            String right = spec.substring(dash + 1).trim();
            if (left.isEmpty()) {
                // 形如 "-500"，表示最后 500 字节
                start = Math.max(0, total - Long.parseLong(right));
                end = total - 1;
            } else {
                start = Long.parseLong(left);
                end = right.isEmpty() ? total - 1 : Long.parseLong(right);
            }
        } catch (NumberFormatException e) {
            return rangeNotSatisfiable(total);
        }

        if (start < 0 || start >= total || start > end) {
            return rangeNotSatisfiable(total);
        }
        if (end > total - 1) {
            end = total - 1;
        }

        long length = end - start + 1;
        long from = start;
        StreamingResponseBody part = out -> copyRange(file, from, length, out);

        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total)
                .contentType(mediaType)
                .contentLength(length)
                .body(part);
    }

    /** Range 越界：按 RFC 7233 返回 416，并告知真实文件大小 */
    private ResponseEntity<StreamingResponseBody> rangeNotSatisfiable(long total) {
        return ResponseEntity.<StreamingResponseBody>status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + total)
                .build();
    }

    /** 从 from 位置读 length 字节写入响应，内存恒定为 64KB，不会把大文件读进堆 */
    private void copyRange(Path file, long from, long length, java.io.OutputStream out) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            channel.position(from);
            InputStream in = Channels.newInputStream(channel);
            byte[] buffer = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    break;
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    /** 按后缀给出 Content-Type，浏览器靠它决定用视频还是音频解码器 */
    private String guessContentType(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".mp4")) return "video/mp4";
        if (name.endsWith(".mov")) return "video/quicktime";
        if (name.endsWith(".mkv")) return "video/x-matroska";
        if (name.endsWith(".m4a")) return "audio/mp4";
        if (name.endsWith(".mp3")) return "audio/mpeg";
        if (name.endsWith(".wav")) return "audio/wav";
        return "application/octet-stream";
    }

    // ---------------------------------------------------------------
    // 3.5 下载字幕（不走信封，直接返文件流）
    // ---------------------------------------------------------------
    @GetMapping("/{taskId}/subtitles")
    public ResponseEntity<byte[]> subtitles(@PathVariable String taskId,
            @RequestParam(defaultValue = "srt") String format,
            @RequestParam(defaultValue = "attachment") String disposition,
            @RequestParam(defaultValue = "bilingual") String mode) {
        TaskRow row = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND));
        requireOwner(row);

        if (!"SUCCEEDED".equals(row.status())) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "任务尚未成功，无法下载字幕");
        }

        if (!Set.of("source", "translation", "bilingual").contains(mode)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "不支持的字幕模式: " + mode);
        }
        SubtitleResult subtitleResult = renderSubtitles(row, format, mode);
        MediaType contentType = "json".equals(format)
                ? MediaType.APPLICATION_JSON
                : new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8);

        String baseName = row.fileName().replaceFirst("\\.[^.]+$", "");
        String downloadName = baseName + "." + row.targetLang() + "." + format;
        // inline：供 <track> 直接加载；attachment：供用户点击下载
        ContentDisposition contentDisposition = "inline".equals(disposition)
                ? ContentDisposition.inline().filename(downloadName, java.nio.charset.StandardCharsets.UTF_8).build()
                : ContentDisposition.attachment().filename(downloadName, java.nio.charset.StandardCharsets.UTF_8).build();
        String dispositionHeader = contentDisposition.toString();

        return ResponseEntity.ok()
                .contentType(contentType)
                .header(HttpHeaders.CONTENT_DISPOSITION, dispositionHeader)
                .body(subtitleResult.content().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------
    // 约定：字幕渲染，从 result_json 读取字幕并输出 srt/vtt/json
    // ---------------------------------------------------------------
    private record SubtitleResult(String content) {
    }

    private SubtitleResult renderSubtitles(TaskRow row, String format, String mode) {
        if (row.resultJson() == null || row.resultJson().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "任务没有字幕数据");
        }
        try {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> resultMap = objectMapper.readValue(row.resultJson(), java.util.Map.class);
            @SuppressWarnings("unchecked")
            List<java.util.Map<String, Object>> items = (List<java.util.Map<String, Object>>) resultMap.get("subtitles");
            if (items == null) {
                throw new BusinessException(ErrorCode.INVALID_PARAM, "任务没有字幕数据");
            }
            items.forEach(this::normalizeSubtitleItem);
            resultMap.put("downloads", downloadUrls(row.taskId()));

            // 统一转为内部行，避免格式分支里到处 get
            List<TaskDetailView.SubtitleLineView> lines = items.stream()
                    .map(m -> new TaskDetailView.SubtitleLineView(
                            ((Number) m.get("id")).longValue(),
                            ((Number) m.get("startMs")).longValue(),
                            ((Number) m.get("endMs")).longValue(),
                            SubtitleTextNormalizer.clean(String.valueOf(m.get("sourceText"))),
                            m.get("translatedText") == null
                                    ? null
                                    : SubtitleTextNormalizer.clean(String.valueOf(m.get("translatedText")))))
                    .toList();

            String content = switch (format.toLowerCase(Locale.ROOT)) {
                case "srt" -> toSrt(lines);
                case "vtt" -> toVtt(lines, mode);
                case "json" -> objectMapper.writeValueAsString(resultMap);
                default -> throw new BusinessException(ErrorCode.INVALID_PARAM, "不支持的格式: " + format);
            };
            return new SubtitleResult(content);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "字幕渲染失败");
        }
    }

    private String toSrt(List<TaskDetailView.SubtitleLineView> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            TaskDetailView.SubtitleLineView l = lines.get(i);
            sb.append(i + 1).append('\n')
                    .append(formatSrtTime(l.startMs())).append(" --> ").append(formatSrtTime(l.endMs())).append('\n')
                    .append(l.translatedText() != null ? l.translatedText() : l.sourceText()).append('\n')
                    .append('\n');
        }
        return sb.toString();
    }

    private String formatSrtTime(long ms) {
        long h = ms / 3600000;
        long m = (ms % 3600000) / 60000;
        long s = (ms % 60000) / 1000;
        long millis = ms % 1000;
        return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", h, m, s, millis);
    }

    private String toVtt(List<TaskDetailView.SubtitleLineView> lines, String mode) {
        StringBuilder sb = new StringBuilder("WEBVTT\n\n");
        for (TaskDetailView.SubtitleLineView l : lines) {
            sb.append(formatVttTime(l.startMs())).append(" --> ").append(formatVttTime(l.endMs())).append('\n');
            String source = l.sourceText() == null ? "" : l.sourceText().trim();
            String translated = l.translatedText() == null ? "" : l.translatedText().trim();
            switch (mode) {
                case "source" -> sb.append(source.isEmpty() ? translated : source).append('\n');
                case "translation" -> sb.append(translated.isEmpty() ? source : translated).append('\n');
                default -> {
                    if (!source.isEmpty() && !source.equals(translated)) {
                        sb.append(source).append('\n');
                    }
                    sb.append(translated.isEmpty() ? source : translated).append('\n');
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private String formatVttTime(long ms) {
        String srt = formatSrtTime(ms);
        return srt.replace(',', '.');
    }

    // ---------------------------------------------------------------
    // 私有工具
    // ---------------------------------------------------------------
    /** 解析 result_json 为详情视图，失败或为空返回 null（前端此时应为未成功）。 */
    private TaskDetailView.TaskResultView parseResult(TaskRow row) {
        if (row.resultJson() == null || row.resultJson().isBlank()) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> m = objectMapper.readValue(row.resultJson(), java.util.Map.class);
            Long durationMs = m.get("durationMs") == null ? null : ((Number) m.get("durationMs")).longValue();
            String sourceLang = (String) m.get("sourceLang");
            String targetLang = (String) m.get("targetLang");
            Integer subtitleCount = m.get("subtitleCount") == null ? null : ((Number) m.get("subtitleCount")).intValue();

            @SuppressWarnings("unchecked")
            List<java.util.Map<String, Object>> rawLines = (List<java.util.Map<String, Object>>) m.get("subtitles");
            List<TaskDetailView.SubtitleLineView> lines = rawLines == null ? List.of() : rawLines.stream()
                    .limit(PREVIEW_SUBTITLE_LIMIT)
                    .map(x -> new TaskDetailView.SubtitleLineView(
                            ((Number) x.get("id")).longValue(),
                            ((Number) x.get("startMs")).longValue(),
                            ((Number) x.get("endMs")).longValue(),
                            SubtitleTextNormalizer.clean(String.valueOf(x.get("sourceText"))),
                            x.get("translatedText") == null
                                    ? null
                                    : SubtitleTextNormalizer.clean(String.valueOf(x.get("translatedText")))))
                    .toList();

            // meta.libraryHit 是命中字幕库时写进去的，普通任务没有这个字段
            boolean libraryHit = false;
            Object metaRaw = m.get("meta");
            if (metaRaw instanceof java.util.Map<?, ?> meta && Boolean.TRUE.equals(meta.get("libraryHit"))) {
                libraryHit = true;
            }

            return new TaskDetailView.TaskResultView(
                    durationMs, sourceLang, targetLang, subtitleCount, lines,
                    downloadUrls(row.taskId()), libraryHit);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 任务归属校验。
     *
     * 有归属的任务只允许本人读写；历史匿名任务（user_id 为 null）暂时谁都能访问，
     * 因为第一个用户注册时会被统一认领，过渡期锁死反而会让老数据看起来丢了。
     *
     * 越权一律抛 404 而不是 403：403 等于告诉对方「这个 taskId 真实存在」，
     * 用 404 让对方连存在性都判断不出来。
     */
    private void requireOwner(TaskRow row) {
        String owner = row.userId();
        if (owner == null) {
            return;
        }
        if (!owner.equals(AuthContext.userId())) {
            throw new BusinessException(ErrorCode.TASK_NOT_FOUND);
        }
    }

    /** 对外只暴露后端下载接口，不泄露服务器本地磁盘路径。 */
    private Map<String, String> downloadUrls(String taskId) {
        String base = "/api/tasks/" + taskId + "/subtitles?format=";
        return Map.of(
                "srt", base + "srt",
                "vtt", base + "vtt",
                "json", base + "json");
    }

    private List<String> stringList(Object value, String fallback, String language) {
        if (value instanceof List<?> list && !list.isEmpty()) {
            return SubtitleTextNormalizer.cleanLines(
                    list.stream().map(String::valueOf).filter(item -> !item.isBlank()).toList());
        }
        return SubtitleTextNormalizer.cleanLines(SubtitleTextLayout.wrap(fallback, language));
    }

    private void normalizeSubtitleItem(Map<String, Object> item) {
        item.put("sourceText", SubtitleTextNormalizer.clean(
                String.valueOf(item.getOrDefault("sourceText", ""))));
        if (item.get("translatedText") != null) {
            item.put("translatedText", SubtitleTextNormalizer.clean(
                    String.valueOf(item.get("translatedText"))));
        }
        for (String key : List.of("sourceLines", "translatedLines")) {
            if (item.get(key) instanceof List<?> lines) {
                item.put(key, SubtitleTextNormalizer.cleanLines(
                        lines.stream().map(String::valueOf).toList()));
            }
        }
    }

    private void validateUpload(MultipartFile file, String sourceLang, String targetLang) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.FILE_EMPTY);
        }
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        if (!ALLOWED_EXT.contains(ext)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FORMAT, "不支持的格式 ." + ext);
        }
        if (!ALLOWED_SOURCE.contains(sourceLang)) {
            throw new BusinessException(ErrorCode.INVALID_LANGUAGE, "源语言不支持: " + sourceLang);
        }
        if (!ALLOWED_TARGET.contains(targetLang)) {
            throw new BusinessException(ErrorCode.INVALID_LANGUAGE, "目标语言不支持: " + targetLang);
        }
    }

    private void validateSubtitle(MultipartFile subtitleFile, String sourceLang) {
        if (subtitleFile == null || subtitleFile.isEmpty()) {
            return;
        }
        String name = subtitleFile.getOriginalFilename() == null
                ? ""
                : subtitleFile.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".srt")) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_FORMAT, "导入字幕只支持 SRT");
        }
        if ("auto".equals(sourceLang)) {
            throw new BusinessException(ErrorCode.INVALID_LANGUAGE, "导入 SRT 时必须明确选择源语言");
        }
    }

    /** 只保留合法文件名字符，防止路径穿越。 */
    private String safeFileName(String name) {
        return name.replaceAll("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5 ]", "_").replace("..", "_");
    }

    /** 生成对外任务号 tsk_xxx。 */
    private String generateTaskId() {
        return "tsk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    public record RetentionRequest(boolean retainForever) {
    }
}
