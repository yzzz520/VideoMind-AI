from pathlib import Path
import sys
import unittest

# 让测试能 import 到上一级目录里的项目脚本（直接跑本文件时也能用）
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from vad_route_asr import choose_language_probe_clips, correct_language_by_script  # noqa: E402


class LanguageProbeTests(unittest.TestCase):
    def test_korean_detection_corrected_to_japanese_by_kana(self):
        self.assertEqual(
            correct_language_by_script(
                "ko",
                {"hangul": 0.0, "kana": 0.7, "han": 0.3},
            ),
            "ja",
        )

    def test_japanese_detection_corrected_to_korean_by_hangul(self):
        self.assertEqual(
            correct_language_by_script(
                "ja",
                {"hangul": 0.8, "kana": 0.1, "han": 0.1},
            ),
            "ko",
        )

    def test_korean_script_keeps_korean(self):
        self.assertEqual(
            correct_language_by_script(
                "ko",
                {"hangul": 0.9, "kana": 0.0, "han": 0.1},
            ),
            "ko",
        )

    def test_probe_clips_are_spread_and_limited(self):
        regions = [
            {"start": i * 16000, "end": i * 16000 + 80000}
            for i in range(10)
        ]
        clips = choose_language_probe_clips(regions, 10 * 16000)
        self.assertLessEqual(len(clips), 5)
        self.assertEqual(clips, sorted(clips))


if __name__ == "__main__":
    unittest.main()
