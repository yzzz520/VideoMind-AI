from pathlib import Path
import sys
import unittest

# 让测试能 import 到上一级目录里的项目脚本（直接跑本文件时也能用）
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from import_srt import build_pipeline_json, parse_srt  # noqa: E402


SAMPLE = """\ufeff1
00:00:01,000 --> 00:00:02,500
こんにちは。

2
00:00:03,000 --> 00:00:05,200
元気ですか？
はい。
"""


class ImportSrtTests(unittest.TestCase):
    def test_parse_srt(self):
        cues = parse_srt(SAMPLE)
        self.assertEqual(len(cues), 2)
        self.assertAlmostEqual(cues[0].start, 1.0)
        self.assertAlmostEqual(cues[0].end, 2.5)
        self.assertEqual(cues[1].text, "元気ですか？\nはい。")

    def test_pipeline_json(self):
        cues = parse_srt(SAMPLE)
        result = build_pipeline_json(cues, "ja", Path("sample.mp4"))
        self.assertTrue(result["importedFromSrt"])
        self.assertEqual(result["detectedLanguage"], "ja")
        self.assertEqual(result["segmentCount"], 2)
        self.assertEqual(result["segments"][0]["words"], [])

    def test_invalid_srt(self):
        with self.assertRaises(ValueError):
            parse_srt("not an srt")


if __name__ == "__main__":
    unittest.main()
