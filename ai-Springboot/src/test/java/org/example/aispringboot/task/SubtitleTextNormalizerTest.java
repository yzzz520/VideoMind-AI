package org.example.aispringboot.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;

class SubtitleTextNormalizerTest {

    @Test
    void removesOnlyTrailingNonEmotionalPunctuation() {
        assertEquals("你好", SubtitleTextNormalizer.clean("你好。"));
        assertEquals("你好", SubtitleTextNormalizer.clean("你好．，,；;：: "));
        assertEquals("你好吗？", SubtitleTextNormalizer.clean("你好吗？"));
        assertEquals("真的！", SubtitleTextNormalizer.clean("真的！"));
        assertEquals("Hello", SubtitleTextNormalizer.clean("Hello,"));
    }

    @Test
    void keepsInternalPunctuationAndCleansEachLine() {
        assertEquals("你好，世界", SubtitleTextNormalizer.clean("你好，世界。"));
        assertEquals(
                List.of("第一行", "第二行？"),
                SubtitleTextNormalizer.cleanLines(List.of("第一行。", "第二行？")));
    }

    @Test
    void handlesEmptyValues() {
        assertNull(SubtitleTextNormalizer.clean(null));
        assertEquals("", SubtitleTextNormalizer.clean("。。。"));
        assertEquals(List.of(), SubtitleTextNormalizer.cleanLines(List.of("；", " ")));
    }
}
