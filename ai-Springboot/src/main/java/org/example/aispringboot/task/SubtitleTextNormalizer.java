package org.example.aispringboot.task;

import java.util.List;

final class SubtitleTextNormalizer {

    private static final String TRAILING_PUNCTUATION = "。．，,；;：:";

    private SubtitleTextNormalizer() {
    }

    static String clean(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        int end = value.length();
        while (end > 0 && TRAILING_PUNCTUATION.indexOf(value.charAt(end - 1)) >= 0) {
            end--;
        }
        return value.substring(0, end).trim();
    }

    static List<String> cleanLines(List<String> lines) {
        return lines.stream()
                .map(SubtitleTextNormalizer::clean)
                .filter(line -> line != null && !line.isBlank())
                .toList();
    }
}
