/*
 * AdminService 管理员面板的数据组装。
 *
 * 三块内容：
 *   1. 用户用量总览 —— 全走 SQL 聚合，磁盘占用另外按目录扫一次；
 *   2. 全局任务页   —— 跨用户 + 状态筛选，附带状态分布；
 *   3. 系统健康     —— 磁盘、队列、Ollama 探活、近 24 小时平均耗时。
 *
 * 这里不做任何写操作，重试和删除由 AdminController 直接调用任务侧已有的仓储方法，
 * 避免管理员和普通用户走两条不同的业务规则。
 */
package org.example.aispringboot.admin;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class AdminService {

    private static final Logger log = LoggerFactory.getLogger(AdminService.class);
    private static final Pattern OLLAMA_MODEL = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");

    private final AdminRepository adminRepository;

    @Value("${videomind.storage.root}")
    private String storageRootValue;

    @Value("${videomind.worker.work-root}")
    private String workRootValue;

    @Value("${videomind.admin.logs-root:D:/videomind/logs}")
    private String logsRootValue;

    @Value("${videomind.worker.ollama-url:http://127.0.0.1:11434}")
    private String ollamaUrl;

    @Value("${videomind.worker.enabled:true}")
    private boolean workerEnabled;

    @Value("${videomind.worker.max-concurrent:1}")
    private int maxConcurrent;

    public AdminService(AdminRepository adminRepository) {
        this.adminRepository = adminRepository;
    }

    // ------------------------------------------------------------------
    // 一档：用户用量总览
    // ------------------------------------------------------------------

    public AdminViews.Overview overview() {
        List<AdminViews.UserUsage> users = adminRepository.findUserUsage();
        AdminViews.UserUsage anonymous = adminRepository.findAnonymousUsage();

        // 每个 taskId 目录的体积只量一次，同一 file_path 被多个重试任务引用也只算一份
        Map<String, Long> dirSizeCache = new HashMap<>();
        Map<String, Long> bytesByUser = new HashMap<>();
        long anonymousBytes = 0;
        for (Map.Entry<String, String> entry : adminRepository.findUserFilePaths()) {
            String userId = entry.getKey();
            String taskDir = firstSegment(entry.getValue());
            if (taskDir == null) {
                continue;
            }
            long size = dirSizeCache.computeIfAbsent(taskDir,
                    key -> directorySize(Path.of(storageRootValue, key)));
            if (userId.isEmpty()) {
                anonymousBytes += size;
            } else {
                bytesByUser.merge(userId, size, Long::sum);
            }
        }

        List<AdminViews.UserUsage> enriched = new ArrayList<>(users.size());
        for (AdminViews.UserUsage user : users) {
            long bytes = bytesByUser.getOrDefault(user.userId(), 0L);
            enriched.add(new AdminViews.UserUsage(user.userId(), user.username(), user.role(),
                    user.createdAt(), user.lastActiveAt(), user.taskTotal(), user.succeeded(), user.failed(),
                    user.active(), user.videoCount(), bytes, user.retained()));
        }
        AdminViews.UserUsage anonymousEnriched = anonymous == null ? null
                : new AdminViews.UserUsage(null, anonymous.username(), "USER", null, anonymous.lastActiveAt(),
                        anonymous.taskTotal(), anonymous.succeeded(), anonymous.failed(), anonymous.active(),
                        anonymous.videoCount(), anonymousBytes, anonymous.retained());

        long taskTotal = 0;
        long succeeded = 0;
        long failed = 0;
        long videoCount = 0;
        long diskBytes = 0;
        for (AdminViews.UserUsage row : enriched) {
            taskTotal += row.taskTotal();
            succeeded += row.succeeded();
            failed += row.failed();
            videoCount += row.videoCount();
            diskBytes += row.diskBytes();
        }
        if (anonymousEnriched != null) {
            taskTotal += anonymousEnriched.taskTotal();
            succeeded += anonymousEnriched.succeeded();
            failed += anonymousEnriched.failed();
            videoCount += anonymousEnriched.videoCount();
            diskBytes += anonymousEnriched.diskBytes();
        }
        Map<String, Long> statusCounts = adminRepository.countByStatus();
        long queued = statusCounts.getOrDefault("QUEUED", 0L);
        long running = statusCounts.getOrDefault("RUNNING", 0L);

        AdminViews.Totals totals = new AdminViews.Totals(enriched.size(), taskTotal, succeeded, failed,
                queued, running, videoCount, diskBytes);
        return new AdminViews.Overview(enriched, anonymousEnriched, totals);
    }

    // ------------------------------------------------------------------
    // 二档：全局任务
    // ------------------------------------------------------------------

    public AdminViews.AdminTaskPage tasks(String status, int page, int size) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 100);
        String filter = status == null || status.isBlank() || "ALL".equalsIgnoreCase(status) ? null : status;
        List<AdminViews.AdminTask> items = adminRepository.findTasks(filter, safeSize, (safePage - 1) * safeSize);
        long total = adminRepository.countTasks(filter);
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("ALL", adminRepository.countTasks(null));
        counts.putAll(adminRepository.countByStatus());
        return new AdminViews.AdminTaskPage(items, total, safePage, safeSize, counts);
    }

    // ------------------------------------------------------------------
    // 三档：系统健康
    // ------------------------------------------------------------------

    public AdminViews.Health health() {
        AdminViews.StorageInfo storage = storageInfo();
        AdminViews.OllamaInfo ollama = ollamaInfo();
        List<AdminViews.RunningTask> runningTasks = adminRepository.findRunningTasks();
        Double avgSeconds = adminRepository.avgSucceededSeconds24h();
        long last24h = adminRepository.countSucceeded24h();
        long queued = adminRepository.countByStatusValue("QUEUED");
        long running = adminRepository.countByStatusValue("RUNNING");
        return new AdminViews.Health(storage, ollama, queued, running, runningTasks,
                avgSeconds == null ? null : Math.round(avgSeconds * 10) / 10.0, last24h,
                workerEnabled, maxConcurrent);
    }

    private AdminViews.StorageInfo storageInfo() {
        Path uploads = Path.of(storageRootValue);
        long total = 0;
        long usable = 0;
        try {
            var store = Files.getFileStore(existingParent(uploads));
            total = store.getTotalSpace();
            usable = store.getUsableSpace();
        } catch (IOException e) {
            log.debug("读取磁盘信息失败：{}", e.getMessage());
        }
        return new AdminViews.StorageInfo(total, usable,
                directorySize(uploads),
                directorySize(Path.of(workRootValue)),
                directorySize(Path.of(logsRootValue)));
    }

    private AdminViews.OllamaInfo ollamaInfo() {
        String base = ollamaUrl == null ? "http://127.0.0.1:11434" : ollamaUrl.replaceAll("/+$", "");
        long started = System.currentTimeMillis();
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(1500))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/api/tags"))
                    .timeout(Duration.ofMillis(2500))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            long cost = System.currentTimeMillis() - started;
            if (response.statusCode() != 200) {
                return new AdminViews.OllamaInfo(false, base, List.of(), cost);
            }
            List<String> models = new ArrayList<>();
            Matcher matcher = OLLAMA_MODEL.matcher(response.body());
            while (matcher.find()) {
                models.add(matcher.group(1));
            }
            return new AdminViews.OllamaInfo(true, base, models, cost);
        } catch (Exception e) {
            // 探活失败是正常状态（模型没启动），不往上抛，页面显示红点就行
            return new AdminViews.OllamaInfo(false, base, List.of(), System.currentTimeMillis() - started);
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /** file_path 形如 tsk_xxx/视频.mp4，磁盘目录就是第一段 */
    private String firstSegment(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return null;
        }
        String normalized = filePath.replace('\\', '/');
        int slash = normalized.indexOf('/');
        return slash <= 0 ? normalized : normalized.substring(0, slash);
    }

    /** 目录不存在返回 0，不抛异常：面板不能因为一个空目录就整页报错 */
    public long directorySize(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> stream = Files.walk(dir, 3)) {
            return stream.filter(Files::isRegularFile).mapToLong(path -> {
                try {
                    return Files.size(path);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    /** storage.root 可能还没创建（首次启动），往上找到第一个存在的目录来读磁盘信息 */
    private Path existingParent(Path path) {
        Path current = path.toAbsolutePath();
        while (current != null && !Files.exists(current)) {
            current = current.getParent();
        }
        return current == null ? Path.of(".") : current;
    }
}
