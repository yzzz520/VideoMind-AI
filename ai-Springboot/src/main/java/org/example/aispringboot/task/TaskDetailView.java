/*
 * TaskDetailView 任务详情视图。
 * 对应前端 types/api.ts 的 Task（含 result），由 GET /api/tasks/{taskId} 返回。
 * result 仅在任务成功时非空；列表接口不使用本视图（列表项不返回 result）。
 */
package org.example.aispringboot.task;

import java.util.List;
import java.util.Map;

/**
 * 任务详情，轮询时前端用它对 status/stage/progress 做展示。
 */
public record TaskDetailView(
        String taskId,
        String fileName,
        String status,
        String stage,
        Integer progress,
        String errorCode,
        String errorMessage,
        TaskResultView result,
        String createdAt,
        String updatedAt,
        String expiresAt,
        Boolean retainForever) {

    /** 任务结果，结构与契约 3.2 的 result 一致。 */
    public record TaskResultView(
            Long durationMs,
            String sourceLang,
            String targetLang,
            Integer subtitleCount,
            List<SubtitleLineView> subtitles,
            Map<String, String> downloads,
            /**
             * 这份结果是不是命中影片字幕库直接复用的。
             * true 表示没跑 ASR 和翻译，前端可以提示“秒出”。
             */
            Boolean libraryHit) {
    }

    /** 单条字幕。 */
    public record SubtitleLineView(
            Long id,
            Long startMs,
            Long endMs,
            String sourceText,
            String translatedText) {
    }
}
