/*
 * TaskPageView 任务列表分页视图。
 * 对应前端 types/api.ts 的 TaskListResponse：{ items, total, page, size }。
 */
package org.example.aispringboot.task;

import java.util.List;

/**
 * 任务列表分页结果。
 */
public record TaskPageView(
        List<TaskSummaryView> items,
        long total,
        int page,
        int size) {
}