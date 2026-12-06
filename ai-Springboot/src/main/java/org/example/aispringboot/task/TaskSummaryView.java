/*
 * TaskSummaryView 列表项视图。
 * 字段名必须与前端 types/api.ts 的 TaskSummary 一模一样，
 * 否则列表页拿不到数据或长时间显示 Loading。
 */
package org.example.aispringboot.task;

import java.time.LocalDateTime;

import org.example.aispringboot.common.TimeUtil;

/**
 * 任务列表项（不含 result，响应要轻）。
 */
public record TaskSummaryView(
        String taskId,
        String fileName,
        String status,
        String stage,
        Integer progress,
        String errorCode,
        String errorMessage,
        String createdAt,
        String updatedAt,
        String expiresAt,
        Boolean retainForever) {

    /** 从数据库行构造视图，把 DATETIME 转成契约要的 ISO 8601 UTC 字符串。 */
    public static TaskSummaryView from(TaskRow row) {
        return new TaskSummaryView(
                row.taskId(),
                row.fileName(),
                row.status(),
                row.stage(),
                row.progress(),
                row.errorCode(),
                row.errorMessage(),
                TimeUtil.toIsoUtc(row.createdAt()),
                TimeUtil.toIsoUtc(row.updatedAt()),
                row.expiresAt() == null ? null : TimeUtil.toIsoUtc(row.expiresAt()),
                row.retainForever());
    }
}
