import argparse
import json
import re
from pathlib import Path


DEFAULT_PHRASES = [
    "ご視聴ありがとうございました",
    "ご視聴ありがとうございます",
    "チャンネル登録お願いします",
    "最後までご覧いただきありがとうございました",
    "Thank you for watching",
    "Thanks for watching",
    "请不吝点赞订阅转发",
    "感谢观看",
]


def normalize_text(text: str) -> str:
    return re.sub(r"\s+", " ", text).strip()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("asr", type=Path)
    parser.add_argument("--phrase", action="append", default=[])
    parser.add_argument("--blacklist-no-speech-threshold", type=float, default=0.35)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    phrases = DEFAULT_PHRASES + args.phrase
    data = json.loads(args.asr.read_text(encoding="utf-8"))
    cleaned = []
    removed = []

    for segment in data["segments"]:
        original = segment["text"]
        duration = float(segment["end"]) - float(segment["start"])
        if duration < 0.2:
            removed.append(
                {
                    "start": segment["start"],
                    "end": segment["end"],
                    "text": original,
                    "reason": "too_short",
                }
            )
            continue
        text = original
        no_speech_prob = float(segment.get("no_speech_prob", 1.0))
        vad_speech_ratio = float(segment.get("vadSpeechRatio", 1.0))
        if (
            no_speech_prob >= args.blacklist_no_speech_threshold
            or vad_speech_ratio <= 0.5
        ):
            for phrase in phrases:
                text = text.replace(phrase, "")
        text = normalize_text(text)

        if not text or not re.search(r"[\w\u3040-\u30ff\u3400-\u9fff]", text):
            removed.append(
                {
                    "start": segment["start"],
                    "end": segment["end"],
                    "text": original,
                    "reason": "empty_after_cleanup",
                }
            )
            continue

        segment = {**segment, "text": text}
        cleaned.append(segment)

    for index, segment in enumerate(cleaned):
        segment["index"] = index

    output = {
        **{key: value for key, value in data.items() if key != "segments"},
        "segmentCountBeforeCleanup": data.get("segmentCount", len(data.get("segments", []))),
        "removedSegmentCount": len(removed),
        "removedSegments": removed,
        "segmentCount": len(cleaned),
        "segments": cleaned,
    }
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8")
    print(
        json.dumps(
            {
                "before": output["segmentCountBeforeCleanup"],
                "removed": output["removedSegmentCount"],
                "after": output["segmentCount"],
                "output": str(args.output),
            },
            ensure_ascii=False,
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
