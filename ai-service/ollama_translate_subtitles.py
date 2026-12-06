import argparse
import hashlib
import json
import os
import re
import tempfile
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import requests


MODEL_NAME = "qwen3.5:9b"
PROMPT_VERSION = "subtitle-batch-v1"
CHECKPOINT_VERSION = 1


@dataclass
class Segment:
    segment_id: str
    source_language: str
    text: str
    start: float
    end: float


def load_segments(path: Path, limit: int | None) -> list[Segment]:
    data = json.loads(path.read_text(encoding="utf-8"))
    segments = []
    for index, item in enumerate(data["segments"], start=1):
        text = str(item.get("text", "")).strip()
        if not text:
            continue
        segments.append(
            Segment(
                segment_id=f"seg_{index:03d}",
                source_language="en",
                text=text,
                start=float(item["start"]),
                end=float(item["end"]),
            )
        )
    return segments[:limit] if limit else segments


def required_targets(segment: Segment, targets: list[str]) -> list[str]:
    return [target for target in targets if target != segment.source_language]


def build_context(segments: list[Segment], start: int, end: int, limit: int = 2) -> tuple[list[dict], list[dict]]:
    before = segments[max(0, start - limit) : start]
    after = segments[end : min(len(segments), end + limit)]
    return (
        [{"id": item.segment_id, "text": item.text} for item in before],
        [{"id": item.segment_id, "text": item.text} for item in after],
    )


def load_glossary(path: Path | None) -> dict[str, Any]:
    if path is None:
        return {"characters": [], "terms": []}
    return json.loads(path.read_text(encoding="utf-8"))


def load_terminology(path: Path | None) -> dict[str, Any]:
    if path is None or not path.exists():
        return {"theme": "", "terms": []}
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError("terminology file must contain a JSON object")
    return {
        "theme": str(data.get("theme") or "").strip(),
        "terms": data.get("terms") if isinstance(data.get("terms"), list) else [],
    }


def allowed_latin_tokens(glossary: dict[str, Any]) -> set[str]:
    return {
        str(value).strip().lower()
        for value in glossary.get("keep_latin", [])
        if str(value).strip()
    }


def call_ollama(
    base_url: str,
    batch: list[Segment],
    targets: list[str],
    context_before: list[dict],
    context_after: list[dict],
    strict: bool,
    glossary: dict[str, Any],
    terminology: dict[str, Any],
    allowed_latin: set[str],
) -> dict[str, dict[str, str]]:
    target_fields = sorted({target for item in batch for target in required_targets(item, targets)})
    sample_shape = {
        "translations": [
            {"id": item.segment_id, **{target: f"<{target} translation>" for target in target_fields}}
            for item in batch
        ]
    }
    system_prompt = (
        "You are a professional subtitle translator. "
        "Translate only the provided subtitle text into the requested target languages. "
        "Do not merge, split, omit, add, or reorder subtitle IDs. "
        "Do not output timestamps, explanations, Markdown, thinking, or speaker labels such as A: or B:. "
        "Use the video theme and terminology consistently when they are provided. "
        "Return one valid JSON object only. "
        f"Required JSON shape: {json.dumps(sample_shape, ensure_ascii=False)}"
    )
    payload = {
        "task": "translate_subtitles",
        "source_language": batch[0].source_language,
        "target_languages": target_fields,
        "context_before": context_before,
        "subtitles": [{"id": item.segment_id, "text": item.text} for item in batch],
        "context_after": context_after,
        "glossary": glossary,
        "theme": terminology.get("theme", ""),
        "terminology": terminology.get("terms", []),
    }
    if strict:
        payload["requirements"] = [
            "Return exactly one entry for every subtitle ID.",
            "Every target language value must be non-empty.",
            "Never return timestamps or additional IDs.",
            "Return JSON only.",
        ]

    response = requests.post(
        f"{base_url.rstrip('/')}/api/chat",
        json={
            "model": MODEL_NAME,
            "stream": False,
            "think": False,
            "format": "json",
            "keep_alive": "10m",
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": json.dumps(payload, ensure_ascii=False)},
            ],
            "options": {
                "temperature": 0 if strict else 0.1,
                "top_p": 0.8,
                "num_ctx": 8192,
                "num_predict": 2048,
                "repeat_penalty": 1.1,
                "repeat_last_n": 128,
                "seed": 42,
            },
        },
        timeout=300,
    )
    response.raise_for_status()
    body = response.json()
    content = body.get("message", {}).get("content", "")
    parsed = json.loads(content)
    translations = parsed.get("translations")
    if not isinstance(translations, list):
        raise ValueError("translations array missing")

    expected_ids = [item.segment_id for item in batch]
    mapped: dict[str, dict[str, str]] = {}
    for item in translations:
        if not isinstance(item, dict) or "id" not in item:
            raise ValueError("translation entry missing id")
        if "start_ms" in item or "end_ms" in item:
            raise ValueError("model returned timestamps")
        segment_id = str(item["id"])
        if segment_id in mapped:
            raise ValueError(f"duplicate id: {segment_id}")
        mapped[segment_id] = item

    if list(mapped.keys()) != expected_ids and set(mapped.keys()) != set(expected_ids):
        raise ValueError(f"id mismatch: expected={expected_ids}, actual={list(mapped.keys())}")
    if len(mapped) != len(batch):
        raise ValueError("translation count mismatch")

    for segment in batch:
        entry = mapped[segment.segment_id]
        for target in required_targets(segment, target_fields):
            value = entry.get(target)
            if not isinstance(value, str) or not value.strip():
                raise ValueError(f"empty {target} translation for {segment.segment_id}")
            value = re.sub(r"^\s*[A-ZＡ-Ｚ][:：]\s*", "", value).strip()
            entry[target] = value
            if len(value) > max(120, len(segment.text) * 6):
                raise ValueError(f"abnormal translation length for {segment.segment_id}")
            if re.search(r"(.{2,8})\1{4,}", value):
                raise ValueError(f"repeated translation loop for {segment.segment_id}")
            if target == "zh":
                latin_tokens = re.findall(r"[A-Za-z]+", value)
                residue = [
                    token for token in latin_tokens if token.lower() not in allowed_latin
                ]
                if residue:
                    raise ValueError(
                        f"unapproved English residue in zh translation for "
                        f"{segment.segment_id}: {residue}"
                    )

    return mapped


def translate_batch(
    base_url: str,
    batch: list[Segment],
    targets: list[str],
    context_before: list[dict],
    context_after: list[dict],
    glossary: dict[str, Any],
    terminology: dict[str, Any],
    allowed_latin: set[str],
    depth: int = 0,
) -> tuple[dict[str, dict[str, str]], int]:
    last_error: Exception | None = None
    for attempt in range(2):
        try:
            return (
                call_ollama(
                    base_url,
                    batch,
                    targets,
                    context_before,
                    context_after,
                    strict=attempt > 0,
                    glossary=glossary,
                    terminology=terminology,
                    allowed_latin=allowed_latin,
                ),
                attempt + 1,
            )
        except Exception as error:
            last_error = error
            print(f"batch attempt {attempt + 1} failed: {error}", flush=True)

    if len(batch) > 1:
        midpoint = len(batch) // 2
        left, left_attempts = translate_batch(
            base_url,
            batch[:midpoint],
            targets,
            context_before,
            [{"id": item.segment_id, "text": item.text} for item in batch[midpoint:]],
            glossary,
            terminology,
            allowed_latin,
            depth + 1,
        )
        right, right_attempts = translate_batch(
            base_url,
            batch[midpoint:],
            targets,
            [{"id": item.segment_id, "text": item.text} for item in batch[:midpoint]],
            context_after,
            glossary,
            terminology,
            allowed_latin,
            depth + 1,
        )
        return ({**left, **right}, left_attempts + right_attempts)

    print(f"single segment failed after retries: {batch[0].segment_id}: {last_error}", flush=True)
    return ({}, 2)


def unload_model(base_url: str) -> None:
    try:
        requests.post(
            f"{base_url.rstrip('/')}/api/generate",
            json={"model": MODEL_NAME, "keep_alive": 0},
            timeout=30,
        )
    except requests.RequestException:
        pass


def checkpoint_key(
    segments_path: Path,
    source: str,
    targets: list[str],
    glossary_path: Path | None,
    terminology_path: Path | None,
) -> str:
    digest = hashlib.sha256()
    for value in (
        str(CHECKPOINT_VERSION),
        MODEL_NAME,
        PROMPT_VERSION,
        source,
        ",".join(sorted(targets)),
    ):
        digest.update(value.encode("utf-8"))
        digest.update(b"\0")
    for path in (segments_path, glossary_path, terminology_path):
        if path is not None and path.exists():
            with path.open("rb") as source_file:
                for block in iter(lambda: source_file.read(1024 * 1024), b""):
                    digest.update(block)
            digest.update(b"\0")
    return digest.hexdigest()


def load_checkpoint(path: Path, key: str) -> dict[str, dict[str, str]]:
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, TypeError):
        return {}
    if (
        not isinstance(payload, dict)
        or payload.get("checkpointVersion") != CHECKPOINT_VERSION
        or payload.get("cacheKey") != key
        or not isinstance(payload.get("translated"), dict)
    ):
        return {}
    return payload["translated"]


def save_checkpoint(path: Path, key: str, translated: dict[str, dict[str, str]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            dir=path.parent,
            delete=False,
        ) as output:
            temporary = Path(output.name)
            json.dump(
                {
                    "checkpointVersion": CHECKPOINT_VERSION,
                    "cacheKey": key,
                    "translated": translated,
                },
                output,
                ensure_ascii=False,
                indent=2,
            )
        os.replace(temporary, path)
    except OSError:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("segments", type=Path)
    parser.add_argument("--ollama", default="http://127.0.0.1:11434")
    parser.add_argument("--source", default="en")
    parser.add_argument("--targets", nargs="+", default=["zh", "en"])
    parser.add_argument("--batch-size", type=int, default=8)
    parser.add_argument("--glossary", type=Path)
    parser.add_argument("--terminology", type=Path)
    parser.add_argument("--limit", type=int)
    parser.add_argument("--output", type=Path, default=Path("ollama-translation.json"))
    args = parser.parse_args()

    segments = load_segments(args.segments, args.limit)
    glossary = load_glossary(args.glossary)
    terminology = load_terminology(args.terminology)
    allowed_latin = allowed_latin_tokens(glossary)
    for segment in segments:
        segment.source_language = args.source

    started_at = time.perf_counter()
    cache_key = checkpoint_key(
        args.segments,
        args.source,
        args.targets,
        args.glossary,
        args.terminology,
    )
    checkpoint_dir = Path(
        os.environ.get("VIDEOMIND_TRANSLATION_CACHE_DIR", ".cache/translation")
    )
    checkpoint_path = checkpoint_dir / f"{cache_key}.json"
    translated = load_checkpoint(checkpoint_path, cache_key)
    cached_batches = 0
    total_attempts = 0

    for start in range(0, len(segments), args.batch_size):
        end = min(len(segments), start + args.batch_size)
        batch = segments[start:end]
        if all(
            segment.segment_id in translated
            and all(
                target in translated[segment.segment_id]
                for target in required_targets(segment, args.targets)
            )
            for segment in batch
        ):
            cached_batches += 1
            print(f"translation-cache hit {start + 1}-{end}/{len(segments)}", flush=True)
            continue
        context_before, context_after = build_context(segments, start, end)
        print(f"translating {start + 1}-{end}/{len(segments)}", flush=True)
        result, attempts = translate_batch(
            args.ollama,
            batch,
            args.targets,
            context_before,
            context_after,
            glossary,
            terminology,
            allowed_latin,
        )
        translated.update(result)
        total_attempts += attempts
        save_checkpoint(checkpoint_path, cache_key, translated)

    rows = []
    for segment in segments:
        result = translated.get(segment.segment_id, {})
        row = {
            "id": segment.segment_id,
            "start": segment.start,
            "end": segment.end,
            "source_language": segment.source_language,
            "source": segment.text,
        }
        for target in args.targets:
            row[target] = (
                segment.text
                if target == segment.source_language
                else result.get(target, "")
            )
        rows.append(row)

    elapsed = time.perf_counter() - started_at
    output = {
        "model": MODEL_NAME,
        "promptVersion": PROMPT_VERSION,
        "sourceLanguage": args.source,
        "targetLanguages": args.targets,
        "elapsedSeconds": round(elapsed, 3),
        "attempts": total_attempts,
        "cacheKey": cache_key,
        "cachedBatches": cached_batches,
        "glossary": str(args.glossary) if args.glossary else None,
        "terminology": str(args.terminology) if args.terminology else None,
        "theme": terminology.get("theme", ""),
        "termCount": len(terminology.get("terms", [])),
        "segmentCount": len(rows),
        "successCount": sum(
            all(bool(row[target]) for target in args.targets)
            for row in rows
        ),
        "segments": rows,
    }
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8")
    unload_model(args.ollama)

    print(
        json.dumps(
            {
                "elapsedSeconds": output["elapsedSeconds"],
                "segmentCount": output["segmentCount"],
                "successCount": output["successCount"],
                "attempts": output["attempts"],
                "output": str(args.output),
            },
            ensure_ascii=False,
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
