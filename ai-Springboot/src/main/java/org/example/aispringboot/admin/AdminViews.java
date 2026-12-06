/*
 * 管理员面板的响应体。
 *
 * 统一放在一个文件里，是因为这些 record 只服务于同一个页面的三个区块，
 * 拆成三个文件反而要多跳三次。
 *
 * 原则：只给元数据（任务、计数、体积、状态），不下发别人的视频内容或字幕正文。
 */
package org.example.aispringboot.admin;

import java.util.List;
import java.util.Map;

public final class AdminViews {

    private AdminViews() {
    }

    /** 单个用户的用量。匿名历史任务用 userId = null 单独占一行。 */
    public record UserUsage(
            String userId,
            String username,
            String role,
            String createdAt,
            String lastActiveAt,
            long taskTotal,
            long succeeded,
            long failed,
            long active,
            long videoCount,
            long diskBytes,
            long retained) {
    }

    public record Totals(
            long userCount,
            long taskTotal,
            long succeeded,
            long failed,
            long queued,
            long running,
            long videoCount,
            long diskBytes) {
    }

    public record Overview(List<UserUsage> users, UserUsage anonymous, Totals totals) {
    }

    /** 跨用户的任务行，比普通用户的 TaskSummaryView 多一个归属用户名。 */
    public record AdminTask(
            String taskId,
            String userId,
            String username,
            String fileName,
            String status,
            String stage,
            int progress,
            String errorCode,
            String errorMessage,
            String createdAt,
            String updatedAt,
            boolean retainForever) {
    }

    public record AdminTaskPage(
            List<AdminTask> items,
            long total,
            int page,
            int size,
            Map<String, Long> statusCounts) {
    }

    public record StorageInfo(
            long totalBytes,
            long usableBytes,
            long uploadsBytes,
            long workBytes,
            long logsBytes) {
    }

    public record OllamaInfo(boolean reachable, String baseUrl, List<String> models, long latencyMs) {
    }

    public record RunningTask(
            String taskId,
            String userId,
            String username,
            String fileName,
            String stage,
            int progress,
            String startedAt) {
    }

    public record Health(
            StorageInfo storage,
            OllamaInfo ollama,
            long queued,
            long running,
            List<RunningTask> runningTasks,
            Double avgTaskSeconds24h,
            long tasksLast24h,
            boolean workerEnabled,
            int maxConcurrent) {
    }
}
