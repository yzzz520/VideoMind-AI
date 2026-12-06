/*
 * PipelineRunner —— 启动 Python 流水线进程，把它的输出翻译成 Java 能理解的进度和结果。
 *
 * 它只做四件事：
 *   1. 拼命令行（python pipeline.py --input ... --source ... --target ...）
 *   2. 起进程，用一条独立线程逐行读 stdout
 *   3. 认出两类约定行：
 *        @@PROGRESS@@ {"stage":"ASR","progress":42,"detail":"chunk 21/49"}
 *        @@ERROR@@    {"code":50002,"stage":"ASR","message":"..."}
 *      前者交给回调去更新数据库，后者记下来作为失败原因
 *   4. 进程退出后读 result.json，原样交给上层存进 result_json 字段
 *
 * 为什么不解析 stdout 里其它内容：
 * pipeline.py 的约定是"stdout 上除了这两类行只有最后一行摘要"，其余日志全走 stderr。
 * 这里 redirectErrorStream(true) 把 stderr 并进来，只为在失败时能拿到最后的报错文本，
 * 正常业务逻辑完全不依赖它。
 */
package org.example.aispringboot.worker;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.example.aispringboot.task.TaskRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class PipelineRunner {

    private static final Logger log = LoggerFactory.getLogger(PipelineRunner.class);

    /** 进度行前缀，必须和 pipeline.py 里 emit_progress() 打出来的完全一致。 */
    private static final String PROGRESS_PREFIX = "@@PROGRESS@@";

    /** 错误行前缀。 */
    private static final String ERROR_PREFIX = "@@ERROR@@";

    // 手工从 JSON 里抠字段，不引入 Jackson。
    // 原因：这两行是我们自己拼的、结构固定，用正则比反序列化快也更抗格式变化
    //（比如以后 pipeline 多打一个字段，正则照样工作，强类型反序列化会直接报错）。
    private static final Pattern P_STAGE = Pattern.compile("\"stage\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern P_PROGRESS = Pattern.compile("\"progress\"\\s*:\\s*(\\d+)");
    private static final Pattern P_DETAIL = Pattern.compile("\"detail\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern P_CODE = Pattern.compile("\"code\"\\s*:\\s*(\\d+)");
    private static final Pattern P_MESSAGE = Pattern.compile("\"message\"\\s*:\\s*\"(.*)\"\\s*\\}?\\s*$");

    private final WorkerProperties properties;

    public PipelineRunner(WorkerProperties properties) {
        this.properties = properties;
    }

    // ------------------------------------------------------------------
    // 对外的两个数据类型
    // ------------------------------------------------------------------

    /** 一次进度回调。stage 还是 pipeline 的原始阶段名（PREPARE/ASR/...），映射成库里字段由 TaskWorker 决定。 */
    public record ProgressEvent(String stage, int progress, String detail) {
    }

    /**
     * 一次执行的最终结果。
     * success=true  时 resultJson 有值；
     * success=false 时 errorCode / errorMessage 有值，errorCode 是契约里的数字码字符串（如 "50002"）。
     */
    public record PipelineOutcome(
            boolean success,
            String errorCode,
            String errorMessage,
            String resultJson,
            int exitCode,
            String tailLog) {
    }

    // ------------------------------------------------------------------
    // 主方法
    // ------------------------------------------------------------------

    /**
     * 跑一次完整流水线，阻塞直到进程结束或超时。
     *
     * @param task      数据库里的任务行，用来取 sourceLang / targetLang / taskId
     * @param inputFile 已经解析好的视频绝对路径
     * @param workDir   本次任务的中间产物目录，pipeline 会把 asr.json、cues.json、result.json 都写这里
     * @param onProgress 每收到一条进度行调一次，实现方负责节流后写库
     */
    public PipelineOutcome run(TaskRow task,
                               Path inputFile,
                               Path workDir,
                               Consumer<ProgressEvent> onProgress) {

        Path subtitleFile = subtitleFile(task, inputFile);
        if (task.subtitlePath() != null && !task.subtitlePath().isBlank() && subtitleFile == null) {
            return new PipelineOutcome(
                    false,
                    "50005",
                    "导入的 SRT 文件已丢失，请重新上传字幕",
                    null,
                    -1,
                    "");
        }
        List<String> command = buildCommand(task, inputFile, subtitleFile, workDir);
        Path scriptDir = Path.of(properties.getPipelineScript()).toAbsolutePath().getParent();
        long timeoutSeconds = timeoutSecondsFor(inputFile);

        log.info("[{}] 启动流水线，超时上限 {} 秒，命令 {} 个参数",
                task.taskId(), timeoutSeconds, command.size());
        log.debug("[{}] 完整命令: {}", task.taskId(), String.join(" ", command));

        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            // 工作目录设成脚本所在目录：pipeline.py 内部用 __file__ 定位兄弟脚本和 models，相对路径都靠它
            if (scriptDir != null) {
                builder.directory(scriptDir.toFile());
            }
            builder.redirectErrorStream(true);   // stderr 并进 stdout，保证行序不乱

            // Python 子进程必须明确用 UTF-8，否则 Windows 默认 GBK，中文路径和日志会直接炸
            builder.environment().put("PYTHONIOENCODING", "utf-8");
            builder.environment().put("PYTHONUTF8", "1");

            process = builder.start();
        } catch (IOException e) {
            log.error("[{}] 无法启动 Python 进程", task.taskId(), e);
            return new PipelineOutcome(false, "50007",
                    "无法启动 AI 处理进程，请检查 videomind.worker.python-exe 配置：" + e.getMessage(),
                    null, -1, "");
        }

        // 失败时要带回最后的输出，最多留 40 行，够看清 traceback 结尾了
        Deque<String> tail = new ArrayDeque<>();
        AtomicReference<String> errorCode = new AtomicReference<>();
        AtomicReference<String> errorMessage = new AtomicReference<>();

        Thread reader = new Thread(
                () -> drainOutput(process, task.taskId(), tail, errorCode, errorMessage, onProgress),
                "pipeline-reader-" + task.taskId());
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return new PipelineOutcome(false, "50001", "处理被中断", null, -1, joinTail(tail));
        }

        if (!finished) {
            // 超时：先温和 destroy，再强杀，避免留下孤儿子进程继续占显存
            process.destroy();
            try {
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            log.warn("[{}] 处理超时（{} 秒），已终止进程", task.taskId(), timeoutSeconds);
            return new PipelineOutcome(false, "50004",
                    "处理超时（超过 " + timeoutSeconds + " 秒），请重试或换更短的视频",
                    null, -1, joinTail(tail));
        }

        // 等读线程把缓冲区里剩下的行读完，否则可能漏掉最后一条 @@ERROR@@
        try {
            reader.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        int exitCode = process.exitValue();
        log.info("[{}] 流水线结束，退出码 {}", task.taskId(), exitCode);

        if (exitCode != 0) {
            String code = errorCode.get() != null ? errorCode.get() : "50001";
            String message = errorMessage.get() != null
                    ? errorMessage.get()
                    : "AI 处理失败（退出码 " + exitCode + "）" + lastLineSuffix(tail);
            return new PipelineOutcome(false, code, message, null, exitCode, joinTail(tail));
        }

        // 退出码 0 但没写出结果文件，说明流水线内部逻辑有问题，不能当成功
        Path resultFile = workDir.resolve("result.json");
        if (!Files.exists(resultFile)) {
            return new PipelineOutcome(false, "50001",
                    "流水线没有生成 result.json，请查看日志 " + workDir.resolve("pipeline.log"),
                    null, exitCode, joinTail(tail));
        }

        String resultJson;
        try {
            resultJson = Files.readString(resultFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("[{}] 读取 result.json 失败", task.taskId(), e);
            return new PipelineOutcome(false, "50005", "读取处理结果失败：" + e.getMessage(),
                    null, exitCode, joinTail(tail));
        }

        return new PipelineOutcome(true, null, null, resultJson, exitCode, joinTail(tail));
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 拼命令。参数名必须和 pipeline.py 的 argparse 定义逐字一致。 */
    private List<String> buildCommand(TaskRow task, Path inputFile, Path subtitleFile, Path workDir) {
        List<String> cmd = new ArrayList<>();
        cmd.add(properties.getPythonExe());
        cmd.add(properties.getPipelineScript());
        cmd.add("--input");
        cmd.add(inputFile.toAbsolutePath().toString());
        cmd.add("--source");
        cmd.add(task.sourceLang() == null || task.sourceLang().isBlank() ? "auto" : task.sourceLang());
        cmd.add("--target");
        cmd.add(task.targetLang() == null || task.targetLang().isBlank() ? "zh" : task.targetLang());
        cmd.add("--task-id");
        cmd.add(task.taskId());
        if (subtitleFile != null) {
            cmd.add("--subtitles");
            cmd.add(subtitleFile.toAbsolutePath().toString());
        }
        cmd.add("--workdir");
        cmd.add(workDir.toAbsolutePath().toString());
        cmd.add("--output");
        cmd.add(workDir.resolve("result.json").toAbsolutePath().toString());
        cmd.add("--ollama");
        cmd.add(properties.getOllamaUrl());

        // 术语表是可选的，配了才传
        String glossary = properties.getGlossaryPath();
        if (glossary != null && !glossary.isBlank() && Files.exists(Path.of(glossary))) {
            cmd.add("--glossary");
            cmd.add(glossary);
        }

        // 注意这里故意不传 --device：让 pipeline 的 auto 去探测显卡。
        // 本机有 4060 会走 cuda+float16，以后部署到没卡的阿里云会自动落 CPU+int8，代码不用改。
        return cmd;
    }

    private Path subtitleFile(TaskRow task, Path inputFile) {
        if (task.subtitlePath() == null || task.subtitlePath().isBlank()) {
            return null;
        }
        Path parent = inputFile.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            return null;
        }
        Path fileName = Path.of(task.subtitlePath()).getFileName();
        if (fileName == null) {
            return null;
        }
        Path candidate = parent.resolve(fileName).normalize();
        if (!candidate.startsWith(parent) || !Files.exists(candidate)) {
            return null;
        }
        return candidate;
    }

    /**
     * 超时上限 = 文件大小(MB) × 每秒配额 + 固定加成。
     * 用文件大小而不是视频时长，是因为任务表里没存时长，而 pipeline 自己算的时长要等跑完才知道。
     * 实测 40MB / 465 秒的视频全流程 224 秒，这个公式给出 3*40+300 = 420 秒，留了一倍余量。
     */
    private long timeoutSecondsFor(Path inputFile) {
        long sizeMb;
        try {
            sizeMb = Math.max(1, Files.size(inputFile) / (1024 * 1024));
        } catch (IOException e) {
            sizeMb = 1;
        }
        long computed = sizeMb * properties.getSecondsPerMegabyte() + properties.getBaseTimeoutSeconds();
        return Math.max(60, computed);
    }

    /**
     * 读线程主体：逐行读，认进度行和错误行，其余塞进 tail。
     * 这个方法会一直跑到流结束（进程退出），由 run() 用 join 等它收尾。
     */
    private void drainOutput(Process process,
                             String taskId,
                             Deque<String> tail,
                             AtomicReference<String> errorCode,
                             AtomicReference<String> errorMessage,
                             Consumer<ProgressEvent> onProgress) {

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {

                if (line.startsWith(PROGRESS_PREFIX)) {
                    ProgressEvent event = parseProgress(line);
                    if (event != null) {
                        try {
                            onProgress.accept(event);
                        } catch (Exception e) {
                            // 回调里是写数据库，万一挂了不能把整个读取线程带崩
                            log.warn("[{}] 进度回调异常: {}", taskId, e.getMessage());
                        }
                    }
                    continue;
                }

                if (line.startsWith(ERROR_PREFIX)) {
                    Matcher codeMatcher = P_CODE.matcher(line);
                    if (codeMatcher.find()) {
                        errorCode.set(codeMatcher.group(1));
                    }
                    Matcher msgMatcher = P_MESSAGE.matcher(line);
                    if (msgMatcher.find()) {
                        errorMessage.set(msgMatcher.group(1).trim());
                    } else {
                        errorMessage.set(line.substring(ERROR_PREFIX.length()).trim());
                    }
                    log.warn("[{}] 流水线报错: {}", taskId, line);
                    tail.addLast(line);
                    continue;
                }

                // 普通日志行：只留最近 40 行，其余丢弃，避免长视频把内存吃满
                synchronized (tail) {
                    tail.addLast(line);
                    if (tail.size() > 40) {
                        tail.removeFirst();
                    }
                }
            }
        } catch (IOException e) {
            // 进程被强杀时管道会提前关闭，这是预期内的情况，不用报错
            log.debug("[{}] 读取流水线输出时流被关闭: {}", taskId, e.getMessage());
        }
    }

    /** 解析 @@PROGRESS@@ 行。格式不对就返回 null，不让脏数据污染进度条。 */
    private ProgressEvent parseProgress(String line) {
        Matcher progress = P_PROGRESS.matcher(line);
        if (!progress.find()) {
            return null;
        }
        int value;
        try {
            value = Integer.parseInt(progress.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
        value = Math.max(0, Math.min(100, value));

        Matcher stage = P_STAGE.matcher(line);
        String stageName = stage.find() ? stage.group(1) : "UNKNOWN";

        Matcher detail = P_DETAIL.matcher(line);
        String detailText = detail.find() ? detail.group(1) : "";

        return new ProgressEvent(stageName, value, detailText);
    }

    private String joinTail(Deque<String> tail) {
        synchronized (tail) {
            return String.join("\n", tail);
        }
    }

    /** 取最后一行非空输出，拼进错误信息，方便用户一眼看到是 FFmpeg 还是模型报错。 */
    private String lastLineSuffix(Deque<String> tail) {
        synchronized (tail) {
            for (var it = tail.descendingIterator(); it.hasNext(); ) {
                String line = it.next();
                if (line != null && !line.isBlank()) {
                    String trimmed = line.length() > 200 ? line.substring(0, 200) : line;
                    return "：" + trimmed;
                }
            }
        }
        return "";
    }
}
