/*
 * TaskWorker —— 后台轮询器，把数据库里 QUEUED 的任务真正跑起来。
 *
 * 它解决的问题：
 * 用户上传完文件，后端只写了一条 status=QUEUED 的记录就返回了。没有这个类，
 * 任务会永远停在"排队中"——前端进度条一动不动，字幕永远出不来。
 *
 * 一个任务从 QUEUED 到 SUCCEEDED 的完整路径：
 *   1. poll() 每 3 秒查一次有没有 QUEUED 的任务
 *   2. claim() 用一条带 status='QUEUED' 条件的 UPDATE 抢占，改成功才说明是我抢到的
 *      （这个条件很关键：即使以后部署多个实例，同一个任务也只会被一个实例认领）
 *   3. 丢进线程池，立即返回，不阻塞调度线程
 *   4. 线程里调 PipelineRunner 起 Python 进程
 *   5. 每收到一条进度行，节流后写库（变化不足 2% 就跳过，避免高频 UPDATE）
 *   6. 结束后写 SUCCEEDED + result_json，或 FAILED + 错误码
 *
 * 另外负责一件容易被忽略的事：服务重启时，上次跑到一半的任务会永远停在 RUNNING。
 * 用 recoverInterrupted() 在启动时把它们标记成失败，让用户可以点重试。
 */
package org.example.aispringboot.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.example.aispringboot.task.AudioFingerprintService;
import org.example.aispringboot.task.SubtitleLibraryRepository;
import org.example.aispringboot.task.TaskController;
import org.example.aispringboot.task.TaskRepository;
import org.example.aispringboot.task.TaskRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class TaskWorker {

    private static final Logger log = LoggerFactory.getLogger(TaskWorker.class);

    private final WorkerProperties properties;
    private final TaskRepository repository;
    private final PipelineRunner runner;
    private final AudioFingerprintService fingerprintService;
    private final SubtitleLibraryRepository subtitleLibrary;
    private final ExecutorService executor;
    private final Path storageRoot;
    private final long stallWarnSeconds;

    /** 当前正在跑的任务数。用它和 maxConcurrent 比较决定这一轮还能不能再领任务。 */
    private final AtomicInteger running = new AtomicInteger();
    private final ConcurrentMap<String, RunningProgress> activeProgress = new ConcurrentHashMap<>();

    public TaskWorker(WorkerProperties properties,
                      TaskRepository repository,
                      PipelineRunner runner,
                      AudioFingerprintService fingerprintService,
                      SubtitleLibraryRepository subtitleLibrary,
                      @Qualifier("pipelineExecutor") ExecutorService executor,
                      @Value("${videomind.storage.root}") String storageRoot,
                      @Value("${videomind.worker.stall-warn-seconds:60}") long stallWarnSeconds) {
        this.properties = properties;
        this.repository = repository;
        this.runner = runner;
        this.fingerprintService = fingerprintService;
        this.subtitleLibrary = subtitleLibrary;
        this.executor = executor;
        this.storageRoot = Paths.get(storageRoot).toAbsolutePath().normalize();
        this.stallWarnSeconds = stallWarnSeconds;
    }

    private record RunningProgress(
            String stage,
            int progress,
            long startedAtMs,
            long lastChangeMs) {
    }

    // ------------------------------------------------------------------
    // 轮询
    // ------------------------------------------------------------------

    /**
     * 定时轮询。fixedDelay 表示"上一次执行结束之后"再等这么久，而不是固定频率，
     * 所以即使这一轮查库慢了一点，也不会堆积重复执行。
     */
    @Scheduled(fixedDelayString = "${videomind.worker.poll-interval-ms:3000}")
    public void poll() {
        if (!properties.isEnabled()) {
            return;
        }

        int capacity = properties.getMaxConcurrent() - running.get();
        if (capacity <= 0) {
            return;   // 名额满了，下一轮再看
        }

        List<TaskRow> candidates = repository.findQueued(capacity);
        for (TaskRow task : candidates) {
            // claim 是一条 UPDATE ... WHERE status='QUEUED'，影响行数为 1 才算抢到
            if (!repository.claim(task.taskId())) {
                log.debug("[{}] 已被其他消费者认领，跳过", task.taskId());
                continue;
            }

            running.incrementAndGet();
            executor.submit(() -> {
                try {
                    execute(task);
                } catch (Exception e) {
                    // 兜底：execute 内部已经尽量自己处理异常，这里防的是数据库连接断了之类
                    log.error("[{}] 任务执行异常", task.taskId(), e);
                    safeMarkFailed(task.taskId(), "50001", "任务执行异常：" + e.getMessage());
                } finally {
                    running.decrementAndGet();
                }
            });
            log.info("[{}] 已认领并提交到线程池（当前运行 {} 个）", task.taskId(), running.get());
        }
    }

    @Scheduled(fixedDelayString = "${videomind.worker.heartbeat-interval-ms:15000}")
    public void logRunningProgress() {
        if (activeProgress.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        activeProgress.forEach((taskId, snapshot) -> {
            long idleSeconds = Math.max(0, (now - snapshot.lastChangeMs()) / 1000);
            long elapsedSeconds = Math.max(0, (now - snapshot.startedAtMs()) / 1000);
            if (idleSeconds >= stallWarnSeconds) {
                log.warn("[{}] 可能卡住：stage={} progress={}% idle={}s elapsed={}s",
                        taskId, snapshot.stage(), snapshot.progress(), idleSeconds, elapsedSeconds);
            } else {
                log.info("[{}] 运行中：stage={} progress={}% idle={}s elapsed={}s",
                        taskId, snapshot.stage(), snapshot.progress(), idleSeconds, elapsedSeconds);
            }
        });
    }

    // ------------------------------------------------------------------
    // 单个任务
    // ------------------------------------------------------------------

    private void execute(TaskRow task) {
        // ---------- 1. 校验源文件还在 ----------
        Path inputFile = storageRoot.resolve(task.filePath()).normalize();
        if (!inputFile.startsWith(storageRoot) || !Files.exists(inputFile)) {
            log.warn("[{}] 源文件不存在：{}", task.taskId(), inputFile);
            safeMarkFailed(task.taskId(), "40401", "原始视频文件已丢失，请重新上传");
            return;
        }
        long fileSize;
        try {
            fileSize = Files.size(inputFile);
        } catch (IOException e) {
            fileSize = -1;
        }
        log.info("[{}] 开始处理：file={} size={}MB source={} target={}",
                task.taskId(), inputFile.getFileName(), fileSize < 0 ? "?" : fileSize / 1024 / 1024,
                task.sourceLang(), task.targetLang());

        // ---------- 2. 准备中间产物目录 ----------
        Path workDir = Paths.get(properties.getWorkRoot())
                .toAbsolutePath()
                .normalize()
                .resolve(task.taskId());
        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            log.error("[{}] 无法创建中间目录 {}", task.taskId(), workDir, e);
            safeMarkFailed(task.taskId(), "50005", "无法创建处理目录：" + e.getMessage());
            return;
        }

        // ---------- 3. 进度节流 ----------
        // pipeline 平均每秒打一到两行进度，直接每条都 UPDATE 数据库没必要，
        // 这里只在"阶段变了"或"进度前进超过 2%"时才写。
        AtomicInteger lastProgress = new AtomicInteger(-1);
        AtomicReference<String> lastStage = new AtomicReference<>("");
        String taskId = task.taskId();
        long startedAt = System.currentTimeMillis();
        activeProgress.put(taskId, new RunningProgress("EXTRACT_AUDIO", 0, startedAt, startedAt));

        Consumer<PipelineRunner.ProgressEvent> onProgress = event -> {
            String dbStage = mapStage(event.stage());
            int progress = event.progress();

            boolean stageChanged = !dbStage.equals(lastStage.get());
            boolean movedEnough = progress - lastProgress.get() >= 2;
            if (!stageChanged && !movedEnough) {
                return;
            }
            lastStage.set(dbStage);
            lastProgress.set(progress);
            repository.updateProgress(taskId, dbStage, progress);
            activeProgress.put(taskId, new RunningProgress(
                    dbStage, progress, startedAt, System.currentTimeMillis()));
            log.info("[{}] 进度：stage={} progress={}% detail={}",
                    taskId, dbStage, progress, event.detail());
        };

        // ---------- 4. 跑流水线 ----------
        long pipelineStartedAt = System.currentTimeMillis();
        PipelineRunner.PipelineOutcome outcome;
        try {
            outcome = runner.run(task, inputFile, workDir, onProgress);
        } finally {
            activeProgress.remove(taskId);
        }
        long elapsed = System.currentTimeMillis() - pipelineStartedAt;

        // ---------- 5. 落库 ----------
        if (outcome.success()) {
            repository.markSucceeded(taskId, outcome.resultJson());
            log.info("[{}] 成功，耗时 {} 秒，结果 {} 字节",
                    taskId, elapsed / 1000, outcome.resultJson() == null ? 0 : outcome.resultJson().length());
            rememberInLibrary(task, inputFile, outcome.resultJson());
        } else {
            String message = trim(outcome.errorMessage(), 480);
            repository.markFailed(taskId, outcome.errorCode(), message);
            log.warn("[{}] 失败，错误码 {}，耗时 {} 秒，信息：{}",
                    taskId, outcome.errorCode(), elapsed / 1000, message);
            if (log.isDebugEnabled() && outcome.tailLog() != null && !outcome.tailLog().isBlank()) {
                log.debug("[{}] 末尾输出:\n{}", taskId, outcome.tailLog());
            }
        }
    }

    /**
     * 把这次跑出来的结果记进影片字幕库，下次同一部片直接秒出。
     *
     * 指纹优先用上传时算好的那份（任务目录里的 .fingerprint），没有就现场算。
     * 入库失败只打日志：用户的结果已经落库了，不能因为缓存写不进去就报错。
     */
    private void rememberInLibrary(TaskRow task, Path inputFile, String resultJson) {
        if (resultJson == null || resultJson.isBlank()) {
            return;
        }
        try {
            AudioFingerprintService.Fingerprint fingerprint = readFingerprint(inputFile.getParent());
            if (fingerprint == null) {
                fingerprint = fingerprintService.fingerprint(inputFile);
            }
            if (fingerprint == null) {
                return;
            }
            String source = jsonString(resultJson, "sourceLang");
            String target = jsonString(resultJson, "targetLang");
            subtitleLibrary.save(
                    fingerprint.durationMs(),
                    fingerprint.signature(),
                    source == null ? task.sourceLang() : source,
                    target == null ? task.targetLang() : target,
                    resultJson,
                    task.subtitlePath());
            log.info("[{}] 已写入字幕库（时长 {} 秒）", task.taskId(), fingerprint.durationMs() / 1000);
        } catch (Exception e) {
            log.warn("[{}] 写入字幕库失败，不影响任务结果：{}", task.taskId(), e.getMessage());
        }
    }

    /** 读上传时留下的指纹文件，第一行时长、第二行等级序列。 */
    private AudioFingerprintService.Fingerprint readFingerprint(Path directory) {
        try {
            Path file = directory.resolve(TaskController.FINGERPRINT_FILE);
            if (!Files.isRegularFile(file)) {
                return null;
            }
            List<String> lines = Files.readAllLines(file);
            if (lines.size() < 2) {
                return null;
            }
            return new AudioFingerprintService.Fingerprint(
                    Long.parseLong(lines.get(0).trim()), lines.get(1).trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** 从结果 JSON 里取个字符串字段，取不到返回 null。只用于语言这种短值。 */
    private static String jsonString(String json, String key) {
        Matcher matcher = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    // ------------------------------------------------------------------
    // 阶段名映射
    // ------------------------------------------------------------------

    /**
     * pipeline 的阶段名 → 数据库 stage 字段的枚举值。
     *
     * 两套名字是故意不一样的：
     *   pipeline 按"做的事"分（CLEAN 清洗幻觉、CUE 切句），语义更细；
     *   数据库按"前端要显示的阶段"分，契约里只有 EXTRACT_AUDIO/VAD/ASR/TRANSLATE/RENDER 五个。
     * 这里做一次收拢，前端就不用认识 CLEAN 和 CUE 是什么。
     */
    private static String mapStage(String pipelineStage) {
        if (pipelineStage == null) {
            return "ASR";
        }
        return switch (pipelineStage) {
            case "PREPARE" -> "EXTRACT_AUDIO";
            case "ASR" -> "ASR";
            case "CLEAN", "CUE" -> "ASR";        // 清洗和切句都算识别阶段的一部分
            case "TERMS", "TRANSLATE" -> "TRANSLATE";
            case "EXPORT", "DONE" -> "RENDER";
            default -> "ASR";
        };
    }

    // ------------------------------------------------------------------
    // 启动自检与恢复
    // ------------------------------------------------------------------

    /**
     * 应用启动完成后做两件事：
     *   1. 把上次遗留的 RUNNING 任务标成失败 —— 否则它们既没人跑，前端又永远显示"处理中"
     *   2. 检查 python 和脚本路径是否存在 —— 配置写错了要在启动日志里就喊出来，
     *      而不是等用户上传完、等了五分钟才发现根本起不来进程
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!properties.isEnabled()) {
            log.warn("Worker 已关闭（videomind.worker.enabled=false），任务将停在 QUEUED");
            return;
        }

        if (properties.isRecoverOnStartup()) {
            int recovered = repository.recoverInterrupted();
            if (recovered > 0) {
                log.warn("启动恢复：{} 条上次未完成的任务已标记为失败，用户可点重试", recovered);
            }
        }

        checkPaths();

        log.info("Worker 就绪：并发 {}，轮询 {} ms，工作目录 {}",
                properties.getMaxConcurrent(), properties.getPollIntervalMs(), properties.getWorkRoot());
    }

    private void checkPaths() {
        Path python = properties.getPythonExe() == null ? null : Path.of(properties.getPythonExe());
        if (python == null || !Files.exists(python)) {
            log.error("配置错误：videomind.worker.python-exe 不存在 → {}。"
                    + "任务会全部失败，请检查 application-dev.properties", properties.getPythonExe());
        }

        Path script = properties.getPipelineScript() == null ? null : Path.of(properties.getPipelineScript());
        if (script == null || !Files.exists(script)) {
            log.error("配置错误：videomind.worker.pipeline-script 不存在 → {}，"
                    + "任务会全部失败", properties.getPipelineScript());
        }

        Path workRoot = properties.getWorkRoot() == null ? null : Path.of(properties.getWorkRoot());
        if (workRoot != null) {
            try {
                Files.createDirectories(workRoot);
            } catch (IOException e) {
                log.error("配置错误：无法创建 videomind.worker.work-root → {}：{}",
                        workRoot, e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 失败落库失败时不能抛异常，否则会盖住真正的失败原因。 */
    private void safeMarkFailed(String taskId, String code, String message) {
        try {
            repository.markFailed(taskId, code, trim(message, 480));
        } catch (Exception e) {
            log.error("[{}] 写入失败状态时又失败了", taskId, e);
        }
    }

    /** error_message 字段是 VARCHAR(512)，留点余量按 480 截断，免得 MySQL 报超长。 */
    private static String trim(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
