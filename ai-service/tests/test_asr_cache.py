import sys
import tempfile
import unittest
from pathlib import Path

# 让测试能 import 到上一级目录里的项目脚本（直接跑本文件时也能用）
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import asr_cache  # noqa: E402


class AsrCacheTests(unittest.TestCase):
    def test_round_trip_and_content_key(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            media = root / "sample.wav"
            media.write_bytes(b"same-content")
            cache_dir = root / "cache"
            key = asr_cache.cache_key(
                media,
                "auto",
                Path("model"),
                {"chunk": 25},
            )
            self.assertIsNone(asr_cache.load(cache_dir, key))
            expected = {"segments": [{"start": 0, "end": 1, "text": "hello"}]}
            asr_cache.save(cache_dir, key, expected)
            self.assertEqual(asr_cache.load(cache_dir, key), expected)

            same = asr_cache.cache_key(
                media,
                "auto",
                Path("model"),
                {"chunk": 25},
            )
            changed = asr_cache.cache_key(
                media,
                "ja",
                Path("model"),
                {"chunk": 25},
            )
            self.assertEqual(key, same)
            self.assertNotEqual(key, changed)


if __name__ == "__main__":
    unittest.main()
