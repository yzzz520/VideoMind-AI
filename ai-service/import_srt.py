#!/usr/bin/env python
"""Import an existing SRT file into the pipeline's standard subtitle JSON."""

from __future__ import annotations

import argparse
import json
import re
from dataclasses import dataclass
from pathlib import Path


TIMESTAMP_RE = re.compile(
    r"(?P<sh>\d{1,2}):(?P<sm>\d{2}):(?P<ss>\d{2})[,.](?P<sms>\d{3})"
    r"\s*-->\s*"
    r"(?P<eh>\d{1,2}):(?P<em>\d{2}):(?P<es>\d{2})[,.](?P<ems>\d{3})"
)
TIMECODE_RE = re.compile(
    r"(?P<h>\d{1,2}):(?P<m>\d{2}):(?P<s>\d{2})[,.](?P<ms>\d{3})"
)


@dataclass
class ImportedCue:
    start: float
    end: float
    text: str


def parse_timestamp(value: str) -> float:
    match = TIMECODE_RE.search(value)
    if not match:
        raise ValueError(f"Invalid SRT timestamp: {value!r}")
    parts = {key: int(number) for key, number in match.groupdict().items()}
    return parts["h"] * 3600 + parts["m"] * 60 + parts["s"] + parts["ms"] / 1000


def parse_range(value: str) -> tuple[float, float]:
    match = TIMESTAMP_RE.search(value)
    if not match:
        raise ValueError(f"Invalid SRT range: {value!r}")
    parts = {key: int(number) for key, number in match.groupdict().items()}
    start = parts["sh"] * 3600 + parts["sm"] * 60 + parts["ss"] + parts["sms"] / 1000
    end = parts["eh"] * 3600 + parts["em"] * 60 + parts["es"] + parts["ems"] / 1000
    if end <= start:
        raise ValueError(f"SRT cue ends before it starts: {value!r}")
    return start, end


def parse_srt(content: str) -> list[ImportedCue]:
    normalized = content.lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n").strip()
    if not normalized:
        raise ValueError("SRT file is empty")

    cues: list[ImportedCue] = []
    for block in re.split(r"\n{2,}", normalized):
        lines = [line.rstrip() for line in block.split("\n")]
        timing_index = next((index for index, line in enumerate(lines) if "-->" in line), None)
        if timing_index is None:
            continue

        start, end = parse_range(lines[timing_index])
        text = "\n".join(line.strip() for line in lines[timing_index + 1 :]).strip()
        if not text:
            continue
        cues.append(ImportedCue(start=start, end=end, text=text))

    if not cues:
        raise ValueError("No valid subtitle cues found in SRT file")
    return cues


def build_pipeline_json(cues: list[ImportedCue], source_language: str, input_path: Path) -> dict:
    segments = [
        {
            "index": index,
            "start": round(cue.start, 3),
            "end": round(cue.end, 3),
            "text": cue.text,
            "words": [],
            "imported": True,
        }
        for index, cue in enumerate(cues)
    ]
    return {
        "input": str(input_path.resolve()),
        "sourceLanguage": source_language,
        "detectedLanguage": source_language,
        "importedFromSrt": True,
        "languageDetection": {
            "mode": "provided_srt",
            "confidence": 1.0,
            "evidence": ["source language selected explicitly for imported subtitles"],
        },
        "duration": round(cues[-1].end, 3),
        "segmentCount": len(segments),
        "segments": segments,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Import SRT into VideoMind pipeline JSON")
    parser.add_argument("srt", type=Path)
    parser.add_argument("--source", required=True)
    parser.add_argument("--input", type=Path, required=True, help="Original media path for metadata")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    content = args.srt.read_text(encoding="utf-8-sig")
    cues = parse_srt(content)
    result = build_pipeline_json(cues, args.source, args.input)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(
        json.dumps(
            {"cues": len(cues), "duration": result["duration"], "output": str(args.output)},
            ensure_ascii=False,
        ),
        flush=True,
    )


if __name__ == "__main__":
    main()
