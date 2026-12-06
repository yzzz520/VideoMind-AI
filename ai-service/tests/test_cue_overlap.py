from pathlib import Path
import sys
import unittest

# 让测试能 import 到上一级目录里的项目脚本（直接跑本文件时也能用）
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from split_subtitle_cues import merge_cjk_overlap, normalize_timeline  # noqa: E402


class CueOverlapTests(unittest.TestCase):
    def test_merges_japanese_suffix_prefix(self):
        previous = {
            "start": 1.0,
            "end": 3.0,
            "text": "おおいえいえここで座ってて",
            "words": [],
        }
        current = {
            "start": 2.5,
            "end": 6.0,
            "text": "ここで座っててください先生はお客様です",
            "words": [],
        }
        merged = merge_cjk_overlap(previous, current)
        self.assertIsNotNone(merged)
        self.assertEqual(
            merged["text"],
            "おおいえいえここで座っててください先生はお客様です",
        )
        self.assertEqual(merged["start"], 1.0)
        self.assertEqual(merged["end"], 6.0)

    def test_does_not_merge_unrelated_text(self):
        previous = {"start": 1, "end": 2, "text": "こんにちは", "words": []}
        current = {"start": 1.8, "end": 3, "text": "さようなら", "words": []}
        self.assertIsNone(merge_cjk_overlap(previous, current))

    def test_normalize_timeline_reduces_duplicate_boundary(self):
        merged = normalize_timeline([
            {"start": 1, "end": 3, "text": "ここで座ってて", "words": []},
            {"start": 2.5, "end": 5, "text": "ここで座っててください", "words": []},
        ])
        self.assertEqual(len(merged), 1)
        self.assertEqual(merged[0]["text"], "ここで座っててください")


if __name__ == "__main__":
    unittest.main()
