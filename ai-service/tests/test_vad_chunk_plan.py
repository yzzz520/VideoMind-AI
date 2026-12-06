import unittest

from vad_route_asr import SAMPLE_RATE, build_chunks


class VadChunkPlanTests(unittest.TestCase):
    def test_builds_short_windows_on_silence(self):
        regions = [
            {"start": 0, "end": 20 * SAMPLE_RATE},
            {"start": 21 * SAMPLE_RATE, "end": 45 * SAMPLE_RATE},
            {"start": 46 * SAMPLE_RATE, "end": 70 * SAMPLE_RATE},
            {"start": 71 * SAMPLE_RATE, "end": 80 * SAMPLE_RATE},
        ]
        chunks = build_chunks(
            regions,
            audio_duration=80.0,
            max_chunk_seconds=25.0,
            overlap_seconds=1.0,
        )

        self.assertGreaterEqual(len(chunks), 3)
        self.assertEqual(
            [chunk.core_start for chunk in chunks],
            sorted(chunk.core_start for chunk in chunks),
        )
        for chunk in chunks:
            self.assertLessEqual(chunk.core_end - chunk.core_start, 26.0)
            self.assertLessEqual(chunk.context_end - chunk.context_start, 28.0)
            self.assertLessEqual(chunk.context_start, chunk.core_start)
            self.assertGreaterEqual(chunk.context_end, chunk.core_end)

    def test_no_speech_yields_no_chunk_plan(self):
        self.assertEqual(
            build_chunks(
                [],
                audio_duration=30.0,
                max_chunk_seconds=25.0,
                overlap_seconds=1.0,
            ),
            [],
        )


if __name__ == "__main__":
    unittest.main()
