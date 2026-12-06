/*
 * TaskRow 数据库行映射（内部记录，不走持久层框架）。
 * 只承载 translate_task 一行的原始字段，Controller/Service 再转成对外视图。
 */
package org.example.aispringboot.task;

import java.time.LocalDateTime;

/**
 * translate_task 表一行的原始映射，SQL 查询结果直接塞进这个记录。
 */
public record TaskRow(
        Long id,
        String taskId,
        String userId,
        String clientRequestId,
        String filePath,
        String subtitlePath,
        String fileName,
        String sourceLang,
        String targetLang,
        String formats,
        String status,
        String stage,
        Integer progress,
        String errorCode,
        String errorMessage,
        String resultJson,
        Integer retryCount,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        LocalDateTime expiresAt,
        Boolean retainForever) {
}
