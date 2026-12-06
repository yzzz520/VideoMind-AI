#!/usr/bin/env python
"""Generate a short video summary and terminology table with Ollama."""

from __future__ import annotations

import argparse
import json
import os
import re
from pathlib import Path
from typing import Any

import requests


MODEL_NAME = os.environ.get("VIDEOMIND_TRANSLATION_MODEL", "qwen3.5:9b")
PROMPT_VERSION = "subtitle-terminology-v1"


def load_custom_terms(path: Path | None) -> list[dict[str, str]]:
    if path is None or not path.exists():
        return []
    data = json.loads(path.read_text(encoding="utf-8"))
    terms: list[dict[str, str]] = []
    for item in data.get("terms", []):
        if not isinstance(item, dict):
            continue
        source = str(item.get("source") or item.get("src") or "").strip()
        target = str(item.get("target") or item.get("tgt") or "").strip()
        note = str(item.get("note") or "").strip()
        if source:
            terms.append({"src": source, "tgt": target, "note": note})
    return terms


def source_text(path: Path, max_chars: int) -> str:
    data = json.loads(path.read_text(encoding="utf-8"))
    lines = [
        re.sub(r"\s+", " ", str(segment.get("text", ""))).strip()
        for segment in data.get("segments", [])
        if str(segment.get("text", "")).strip()
    ]
    return "\n".join(lines)[:max_chars]


def prompt_for(text: str, source: str, target: str, custom_terms: list[dict[str, str]]) -> str:
    existing = json.dumps(custom_terms, ensure_ascii=False, indent=2)
    return f"""
You are preparing a subtitle translation glossary.

Source language: {source}
Target language: {target}

Read the video transcript below and return one JSON object:
- theme: a concise two-sentence summary of the whole video.
- terms: at most 15 important names, recurring expressions, slang, or domain terms.
  Each item must have src, tgt and note.
- Do not repeat terms already present in existing_terms.
- Keep the original meaning. Do not invent facts.

existing_terms:
{existing}

Return JSON only:
{{"theme":"...","terms":[{{"src":"...","tgt":"...","note":"..."}}]}}

transcript:
{text}
""".strip()


def clean_json(content: str) -> dict[str, Any]:
    text = re.sub(r"<think>.*?</think>", "", content, flags=re.DOTALL | re.IGNORECASE).strip()
    fenced = re.search(r"```(?:json)?\s*(.*?)```", text, flags=re.DOTALL | re.IGNORECASE)
    candidate = fenced.group(1) if fenced else text
    start, end = candidate.find("{"), candidate.rfind("}")
    if start < 0 or end <= start:
        raise ValueError("Ollama response did not contain a JSON object")
    parsed = json.loads(candidate[start : end + 1])
    if not isinstance(parsed, dict):
        raise ValueError("Ollama response is not a JSON object")
    return parsed


def normalize_terms(data: dict[str, Any]) -> list[dict[str, str]]:
    terms: list[dict[str, str]] = []
    for item in data.get("terms", []):
        if not isinstance(item, dict):
            continue
        source = str(item.get("src") or "").strip()
        if not source:
            continue
        terms.append(
            {
                "src": source,
                "tgt": str(item.get("tgt") or "").strip(),
                "note": str(item.get("note") or "").strip(),
            }
        )
    return terms[:15]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("cues", type=Path)
    parser.add_argument("--source", required=True)
    parser.add_argument("--target", required=True)
    parser.add_argument("--ollama", default="http://127.0.0.1:11434")
    parser.add_argument("--glossary", type=Path)
    parser.add_argument("--max-chars", type=int, default=8000)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    custom_terms = load_custom_terms(args.glossary)
    output: dict[str, Any] = {
        "model": MODEL_NAME,
        "promptVersion": PROMPT_VERSION,
        "sourceLanguage": args.source,
        "targetLanguage": args.target,
        "theme": "",
        "terms": custom_terms,
        "customTermCount": len(custom_terms),
        "generatedTermCount": 0,
        "degraded": False,
    }

    try:
        text = source_text(args.cues, args.max_chars)
        if not text:
            raise ValueError("No subtitle text available for terminology extraction")
        response = requests.post(
            f"{args.ollama.rstrip('/')}/api/chat",
            json={
                "model": MODEL_NAME,
                "stream": False,
                "think": False,
                "format": "json",
                "keep_alive": "10m",
                "messages": [
                    {
                        "role": "system",
                        "content": "Return valid JSON only. Do not include thinking or explanations.",
                    },
                    {
                        "role": "user",
                        "content": prompt_for(text, args.source, args.target, custom_terms),
                    },
                ],
                "options": {
                    "temperature": 0.1,
                    "top_p": 0.8,
                    "num_ctx": 8192,
                    "num_predict": 1600,
                    "repeat_penalty": 1.1,
                    "seed": 42,
                },
            },
            timeout=300,
        )
        response.raise_for_status()
        parsed = clean_json(response.json().get("message", {}).get("content", ""))
        generated = normalize_terms(parsed)
        output["theme"] = str(parsed.get("theme") or "").strip()
        output["generatedTermCount"] = len(generated)
        merged = {(item["src"].lower(), item["tgt"].lower()): item for item in custom_terms}
        for item in generated:
            merged.setdefault((item["src"].lower(), item["tgt"].lower()), item)
        output["terms"] = list(merged.values())
    except Exception as error:
        output["degraded"] = True
        output["error"] = str(error)
        print(f"[warn] terminology extraction degraded: {error}", flush=True)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8")
    print(
        json.dumps(
            {
                "terms": len(output["terms"]),
                "theme": bool(output["theme"]),
                "degraded": output["degraded"],
                "output": str(args.output),
            },
            ensure_ascii=False,
        ),
        flush=True,
    )


if __name__ == "__main__":
    main()
