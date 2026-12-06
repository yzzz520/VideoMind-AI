package org.example.aispringboot.task;

import java.util.List;

public record TaskCuesView(
        String taskId,
        String sourceLang,
        String targetLang,
        Integer subtitleCount,
        List<CueView> cues) {

    public record CueView(
            Long id,
            Long startMs,
            Long endMs,
            String sourceText,
            String translatedText,
            List<String> sourceLines,
            List<String> translatedLines) {
    }
}
