import unittest

from subtitle_text_layout import wrap_text


class SubtitleTextLayoutTests(unittest.TestCase):
    def test_english_wraps_on_words(self):
        lines = wrap_text(
            "Could you help me carve the meat before everyone sits down at the table?",
            "en",
            width=32,
        )
        self.assertGreater(len(lines), 1)
        self.assertTrue(all(len(line) <= 32 for line in lines))
        self.assertEqual(" ".join(lines).replace(" ", ""), (
            "Couldyouhelpmecarvethemeatbeforeeveryonesitsdownatthetable?"
        ).replace(" ", ""))

    def test_chinese_prefers_punctuation(self):
        lines = wrap_text("蜡笔小新开始喽，今天爸爸也回来了，我们一起吃饭吧。", "zh", width=16)
        self.assertGreater(len(lines), 1)
        self.assertTrue(any("，" in line or "。" in line for line in lines))

    def test_empty_text(self):
        self.assertEqual(wrap_text("  ", "zh"), [])


if __name__ == "__main__":
    unittest.main()
