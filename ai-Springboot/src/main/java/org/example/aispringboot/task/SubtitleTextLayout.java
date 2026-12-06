package org.example.aispringboot.task;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

final class SubtitleTextLayout {

    private static final Set<String> CJK = Set.of("zh", "yue", "ja");
    private static final String CJK_BREAKS = "、，,。！？!?；;：:";
    private static final String LATIN_BREAKS = ",.;:!?";

    private SubtitleTextLayout() {
    }

    static List<String> wrap(String text, String language) {
        String cleaned = text == null ? "" : text.replace('\u3000', ' ').replaceAll("\\s+", " ").trim();
        if (cleaned.isEmpty()) {
            return List.of();
        }
        int width = CJK.contains(language) ? 20 : ("ko".equals(language) ? 24 : 48);
        return CJK.contains(language) ? wrapCjk(cleaned, width) : wrapWords(cleaned, width);
    }

    private static List<String> wrapCjk(String text, int limit) {
        List<String> lines = new ArrayList<>();
        String remaining = text;
        while (remaining.length() > limit) {
            String window = remaining.substring(0, limit);
            int cut = -1;
            for (int i = 0; i < CJK_BREAKS.length(); i++) {
                cut = Math.max(cut, window.lastIndexOf(CJK_BREAKS.charAt(i)));
            }
            cut = cut >= Math.max(4, limit / 3) ? cut + 1 : limit;
            lines.add(remaining.substring(0, cut).trim());
            remaining = remaining.substring(cut).trim();
        }
        if (!remaining.isEmpty()) {
            lines.add(remaining);
        }
        return lines;
    }

    private static List<String> wrapWords(String text, int limit) {
        List<String> lines = new ArrayList<>();
        String current = "";
        for (String word : text.split("\\s+")) {
            String candidate = current.isEmpty() ? word : current + " " + word;
            if (candidate.length() <= limit) {
                current = candidate;
                continue;
            }
            if (!current.isEmpty()) {
                lines.add(current);
            }
            if (word.length() <= limit) {
                current = word;
                continue;
            }
            String remaining = word;
            while (remaining.length() > limit) {
                String window = remaining.substring(0, limit);
                int punctuation = -1;
                for (int i = 0; i < LATIN_BREAKS.length(); i++) {
                    punctuation = Math.max(punctuation, window.lastIndexOf(LATIN_BREAKS.charAt(i)));
                }
                int cut = punctuation >= Math.max(8, limit / 2) ? punctuation + 1 : limit;
                lines.add(remaining.substring(0, cut).trim());
                remaining = remaining.substring(cut).trim();
            }
            current = remaining;
        }
        if (!current.isEmpty()) {
            lines.add(current);
        }
        return lines;
    }
}
