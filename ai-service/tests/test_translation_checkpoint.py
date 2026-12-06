import json
import tempfile
import unittest
from pathlib import Path

from ollama_translate_subtitles import (
    checkpoint_key,
    load_checkpoint,
    save_checkpoint,
)


class TranslationCheckpointTests(unittest.TestCase):
    def test_round_trip(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cues = root / "cues.json"
            cues.write_text('{"segments":[{"text":"hello"}]}', encoding="utf-8")
            key = checkpoint_key(cues, "en", ["zh"], None, None)
            path = root / "checkpoint.json"
            translated = {
                "seg_001": {"zh": "你好"},
                "seg_002": {"zh": "再见"},
            }

            save_checkpoint(path, key, translated)

            self.assertEqual(load_checkpoint(path, key), translated)
            payload = json.loads(path.read_text(encoding="utf-8"))
            self.assertEqual(payload["cacheKey"], key)

    def test_changed_cues_invalidate_checkpoint(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cues = root / "cues.json"
            cues.write_text('{"segments":[{"text":"hello"}]}', encoding="utf-8")
            first = checkpoint_key(cues, "en", ["zh"], None, None)

            cues.write_text('{"segments":[{"text":"hello world"}]}', encoding="utf-8")
            second = checkpoint_key(cues, "en", ["zh"], None, None)

            self.assertNotEqual(first, second)

    def test_wrong_key_is_ignored(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "checkpoint.json"
            save_checkpoint(path, "right", {"seg_001": {"zh": "你好"}})
            self.assertEqual(load_checkpoint(path, "wrong"), {})


if __name__ == "__main__":
    unittest.main()
