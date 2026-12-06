import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[1] / "postprocess_asr.py"


class PostprocessAsrTests(unittest.TestCase):
    def test_removes_zero_duration_alignment_residue(self):
        payload = {
            "duration": 10.0,
            "segmentCount": 2,
            "segments": [
                {
                    "start": 1.0,
                    "end": 4.0,
                    "text": "これは有効な字幕です。",
                    "vadSpeechRatio": 1.0,
                },
                {
                    "start": 5.0,
                    "end": 5.0,
                    "text": "ええ。",
                    "vadSpeechRatio": 1.0,
                },
            ],
        }
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "asr.json"
            output = Path(directory) / "clean.json"
            source.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")

            subprocess.run(
                [
                    sys.executable,
                    str(SCRIPT),
                    str(source),
                    "--output",
                    str(output),
                ],
                check=True,
                capture_output=True,
                text=True,
            )

            cleaned = json.loads(output.read_text(encoding="utf-8"))
            self.assertEqual(cleaned["segmentCount"], 1)
            self.assertEqual(cleaned["segments"][0]["text"], "これは有効な字幕です。")
            self.assertEqual(cleaned["removedSegmentCount"], 1)
            self.assertEqual(cleaned["removedSegments"][0]["reason"], "too_short")


if __name__ == "__main__":
    unittest.main()
