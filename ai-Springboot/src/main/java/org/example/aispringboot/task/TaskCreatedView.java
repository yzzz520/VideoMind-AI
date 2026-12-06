/*
 * TaskCreatedView 上传/重试成功视图。
 * 对应前端 types/api.ts 的 TaskCreated：{ taskId, status, stage, progress, createdAt }。
 */
package org.example.aispringboot.task;

import java.time.LocalDateTime;

import org.example.aispringboot.common.TimeUtil;

/**
 * 上传并创建任务、以及失败重试时返回的轻量视图。
 */
public record TaskCreatedView(
        String taskId,
        String status,
        String stage,
        Integer progress,
        String createdAt) {

    public static TaskCreatedView of(String taskId, String status, String stage, Integer progress, LocalDateTime createdAt) {
        return new TaskCreatedView(taskId, status, stage, progress, TimeUtil.toIsoUtc(createdAt));
    }
}