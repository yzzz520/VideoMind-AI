/*
 * WorkerProperties —— Worker 的全部可调参数，绑定 application-*.properties 里 vendimind.worker.* 前缀。
 *
 * 为什么单独建一个类而不是到处 @Value：
 * 这里有十来个参数，散在三个类里用 @Value 注入，改一个路径要翻三处；
 * 集中成一个 properties 类之后，新增参数只改这里和配置文件两行。
 *
 * 这些值的含义：
 *   pythonExe        哪个 python.exe 去跑流水线（必须是装了 faster-whisper 的那个 venv）
 *   pipelineScript   pipeline.py 的绝对路径
 *   workRoot         中间产物根目录，每个任务一个子目录，跑完保留方便排障
 *   ollamaUrl        翻译服务地址
 *   maxConcurrent    同时跑几个任务。默认 1，因为只有一张显卡，并发会抢显存
 *   timeoutScale     超时上限 = 文件大小MB × 3 + baseTimeoutSeconds，兜底用
 *   recoverOnStartup 启动时把上次遗留的 RUNNING 任务标记为失败，避免永远卡在"处理中"
 */
package org.example.aispringboot.worker;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "videomind.worker")
public class WorkerProperties {

    /** 总开关。关掉之后 @Scheduled 仍然会触发，但方法第一行就 return。 */
    private boolean enabled = true;

    /** 装了 faster-whisper 的那个虚拟环境里的 python.exe。 */
    private String pythonExe;

    /** pipeline.py 的绝对路径。 */
    private String pipelineScript;

    /** 中间产物根目录，例如 D:/videomind/work。 */
    private String workRoot;

    /** Ollama 地址，翻译阶段会连它。 */
    private String ollamaUrl = "http://127.0.0.1:11434";

    /** 术语表 json 路径，可为空。 */
    private String glossaryPath;

    /** 轮询间隔，毫秒。 */
    private long pollIntervalMs = 3000;

    /** 同时处理的任务数。单卡建议 1。 */
    private int maxConcurrent = 1;

    /** 超时计算的固定加成，秒。 */
    private long baseTimeoutSeconds = 900;

    /** 超时计算里每 MB 文件给多少秒。 */
    private long secondsPerMegabyte = 4;

    /** 启动时是否把遗留的 RUNNING 任务标记为失败。 */
    private boolean recoverOnStartup = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getPythonExe() {
        return pythonExe;
    }

    public void setPythonExe(String pythonExe) {
        this.pythonExe = pythonExe;
    }

    public String getPipelineScript() {
        return pipelineScript;
    }

    public void setPipelineScript(String pipelineScript) {
        this.pipelineScript = pipelineScript;
    }

    public String getWorkRoot() {
        return workRoot;
    }

    public void setWorkRoot(String workRoot) {
        this.workRoot = workRoot;
    }

    public String getOllamaUrl() {
        return ollamaUrl;
    }

    public void setOllamaUrl(String ollamaUrl) {
        this.ollamaUrl = ollamaUrl;
    }

    public String getGlossaryPath() {
        return glossaryPath;
    }

    public void setGlossaryPath(String glossaryPath) {
        this.glossaryPath = glossaryPath;
    }

    public long getPollIntervalMs() {
        return pollIntervalMs;
    }

    public void setPollIntervalMs(long pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    public int getMaxConcurrent() {
        return maxConcurrent;
    }

    public void setMaxConcurrent(int maxConcurrent) {
        this.maxConcurrent = maxConcurrent;
    }

    public long getBaseTimeoutSeconds() {
        return baseTimeoutSeconds;
    }

    public void setBaseTimeoutSeconds(long baseTimeoutSeconds) {
        this.baseTimeoutSeconds = baseTimeoutSeconds;
    }

    public long getSecondsPerMegabyte() {
        return secondsPerMegabyte;
    }

    public void setSecondsPerMegabyte(long secondsPerMegabyte) {
        this.secondsPerMegabyte = secondsPerMegabyte;
    }

    public boolean isRecoverOnStartup() {
        return recoverOnStartup;
    }

    public void setRecoverOnStartup(boolean recoverOnStartup) {
        this.recoverOnStartup = recoverOnStartup;
    }
}
