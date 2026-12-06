#!/usr/bin/env python
"""Qwen3-ASR + ForcedAligner backend for all VideoMind source languages."""

from __future__ import annotations

import argparse
import difflib
import gc
import json
import math
import re
import shutil
import subprocess
import tempfile
import time
import unicodedata
import wave
from pathlib import Path
from typing import Any

import numpy as np
import torch
from qwen_asr import Qwen3ASRModel, Qwen3ForcedAligner

import asr_cache


SAMPLE_RATE = 16000
WINDOW_SECONDS = 25.0
OVERLAP_SECONDS = 1.0
MAX_NEW_TOKENS = 2400
TOKENS_PER_SECOND = 13
TOKEN_MARGIN = 32
DEFAULT_FFMPEG = (
    r"C:\Users\Y\AppData\Local\Microsoft\WinGet\Packages"
    r"\Gyan.FFmpeg_Microsoft.Winget.Source_8wekyb3d8bbwe"
    r"\ffmpeg-9.1-full_build\bin\ffmpeg.exe"
)

ISO_TO_QWEN = {
    "en": "English",
    "ja": "Japanese",
    "ko": "Korean",
    "zh": "Chinese",
    "yue": "Cantonese",
}
QWEN_TO_ISO = {value: key for key, value in ISO_TO_QWEN.items()}

EXPECTED_SCRIPTS = {
    "en": {"Latin"},
    "ja": {"Han", "Kana"},
    "ko": {"Hangul"},
    "zh": {"Han"},
}
SCRIPT_PREFIXES = (
    ("CJK", "Han"),
    ("IDEOGRAPHIC", "Han"),
    ("HIRAGANA", "Kana"),
    ("KATAKANA", "Kana"),
    ("HALFWIDTH KATAKANA", "Kana"),
    ("HANGUL", "Hangul"),
    ("LATIN", "Latin"),
)


def resolve_ffmpeg(path: str | None) -> Path:
    candidate = Path(path) if path else Path(DEFAULT_FFMPEG)
    if candidate.exists():
        return candidate
    discovered = shutil.which("ffmpeg")
    if discovered:
        return Path(discovered)
    raise FileNotFoundError("FFmpeg was not found")


def extract_audio(ffmpeg: Path, source: Path, target: Path) -> None:
    subprocess.run(
        [
            str(ffmpeg), "-y", "-i", str(source), "-vn",
            "-ac", "1", "-ar", str(SAMPLE_RATE), "-c:a", "pcm_s16le",
            str(target),
        ],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def read_wav(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as source:
        if source.getnchannels() != 1 or source.getframerate() != SAMPLE_RATE:
            raise ValueError("Expected mono 16 kHz WAV")
        raw = source.readframes(source.getnframes())
    return np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0


def build_windows(duration: float) -> list[tuple[float, float]]:
    windows: list[tuple[float, float]] = []
    start = 0.0
    while start < duration:
        end = min(duration, start + WINDOW_SECONDS)
        windows.append((start, end))
        if end >= duration:
            break
        start = max(start + 1.0, end - OVERLAP_SECONDS)
    return windows


def load_vad_plan(path: Path, duration: float) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    """Load the shared VAD chunk plan produced by vad_route_asr.py --vad-only."""
    data = json.loads(path.read_text(encoding="utf-8"))
    raw_chunks = data.get("chunks")
    if not isinstance(raw_chunks, list) or not raw_chunks:
        raise ValueError("VAD plan contains no speech chunks")

    chunks: list[dict[str, Any]] = []
    for item in raw_chunks:
        core_start = max(0.0, float(item["core_start"]))
        core_end = min(duration, float(item["core_end"]))
        context_start = max(0.0, float(item.get("context_start", core_start)))
        context_end = min(duration, float(item.get("context_end", core_end)))
        if core_end <= core_start or context_end <= context_start:
            continue
        chunks.append(
            {
                "coreStart": round(core_start, 3),
                "coreEnd": round(core_end, 3),
                "contextStart": round(context_start, 3),
                "contextEnd": round(context_end, 3),
            }
        )
    if not chunks:
        raise ValueError("VAD plan contains no usable speech chunks")

    metadata = data.get("vad") if isinstance(data.get("vad"), dict) else {}
    return chunks, {
        **metadata,
        "planDuration": data.get("duration"),
        "windowSource": "silero-vad",
    }


def fixed_window_plan(duration: float) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    chunks = [
        {
            "coreStart": round(start, 3),
            "coreEnd": round(end, 3),
            "contextStart": round(start, 3),
            "contextEnd": round(end, 3),
        }
        for start, end in build_windows(duration)
    ]
    return chunks, {
        "speechRegionCount": None,
        "chunkCount": len(chunks),
        "maxChunkSeconds": WINDOW_SECONDS,
        "overlapSeconds": OVERLAP_SECONDS,
        "windowSource": "fixed",
    }


def token_budget(seconds: float) -> int:
    return min(MAX_NEW_TOKENS, TOKEN_MARGIN + math.ceil(seconds * TOKENS_PER_SECOND))


def primary_language(value: Any) -> str | None:
    if isinstance(value, list):
        value = ",".join(str(item) for item in value if item)
    if not value:
        return None
    name = str(value).split(",")[0].strip()
    name = name[:1].upper() + name[1:].lower()
    return name if name in QWEN_TO_ISO else None


def iso_language(value: Any) -> str | None:
    primary = primary_language(value)
    return QWEN_TO_ISO.get(primary) if primary else None


def script_counts(text: str) -> dict[str, int]:
    counts: dict[str, int] = {}
    for char in text or "":
        if not char.isalpha():
            continue
        try:
            name = unicodedata.name(char)
        except ValueError:
            continue
        for prefix, script in SCRIPT_PREFIXES:
            if name.startswith(prefix):
                counts[script] = counts.get(script, 0) + 1
                break
    return counts


def adjust_language(language: str, text: str) -> str:
    counts = script_counts(text)
    total = sum(counts.values())
    if total < 10:
        return language
    hangul = counts.get("Hangul", 0) / total
    kana = counts.get("Kana", 0) / total
    if language == "ko" and hangul < 0.05 and kana > 0.05:
        return "ja"
    if language == "ja" and hangul > 0.3:
        return "ko"
    return language


def normalized(text: str) -> str:
    return "".join(char for char in text.lower() if char.isalnum())


def repetitive(text: str) -> bool:
    value = normalized(text)
    if len(value) < 30:
        return False
    return re.search(r"(.{1,40}?)\1{3,}", value, re.S) is not None


def text_similarity(left: str, right: str) -> float:
    """两段文本的相似度。

    必须用字符序列，不能用字符集合。
    英文句子的字符集合几乎都是同一批字母（a–z），集合相似度会让
    "It was time for supper..." 和 "From my seat, I watched..." 被判成 90% 相似，
    后一段整段被当成重复删掉 —— 整段对白凭空消失就是这么来的。
    """
    a, b = normalized(left), normalized(right)
    if not a and not b:
        return 1.0
    if not a or not b:
        return 0.0
    return difflib.SequenceMatcher(None, a, b).ratio()


CJK_PATTERN = re.compile(
    r"[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af\uf900-\ufaff]"
)
CLOSE_PUNCT = ",.!?;:%)]}\"'，。！？；：、）」』】》"


def normalized_word(word: dict[str, Any]) -> str:
    """比较用的词形：去掉标点、统一小写。"""
    return re.sub(r"[^\w']+", "", str(word.get("word", "")).lower(), flags=re.UNICODE)


def join_words(words: list[dict[str, Any]]) -> str:
    """把词拼回句子，中文不插空格，英文标点不前置空格。"""
    out = ""
    for position, word in enumerate(words):
        token = str(word.get("word", "")).strip()
        if not token:
            continue
        # 句号后面紧跟小写词，说明这个句号是 chunk 边界误判的，改成逗号
        if position + 1 < len(words):
            following = str(words[position + 1].get("word", "")).strip()
            if following and following[0].islower() and re.search(r"[.?!]$", token):
                token = token[:-1] + ","
        if not out:
            out = token
            continue
        if CJK_PATTERN.match(token[0]) and CJK_PATTERN.match(out[-1]):
            out += token
        elif token[0] in CLOSE_PUNCT:
            out += token
        else:
            out += " " + token
    return out


def leading_overlap_length(
    previous: dict[str, Any], current: dict[str, Any]
) -> int:
    """后段开头与前段结尾重复了几个词。

    chunk 之间留了 1 秒重叠，边界那一句会被前后两个 chunk 各识别一次，
    时间只差零点几秒。不裁掉的话切句后就是
    "The The day day seemed seemed like like a a success."
    """
    prev = [normalized_word(word) for word in previous.get("words") or []]
    cur = [normalized_word(word) for word in current.get("words") or []]
    limit = min(len(prev), len(cur), 40)
    for size in range(limit, 1, -1):
        if prev[-size:] == cur[:size]:
            return size
    return 0


def migrate_tail_fragment(previous: dict[str, Any], current: dict[str, Any]) -> bool:
    """把前段尾巴上那句话挪到后段开头。

    chunk 边界正好落在句中时，前一个 chunk 只听到半句 "It was."，
    后一个 chunk 从 "time for supper" 接着往下，两段各自都成了一条字幕，
    画面就会先闪一下 "It was." 再跳到下一行。这种情况把残句挪到后段，
    合成完整的一句。
    """
    prev_words = previous.get("words") or []
    cur_words = current.get("words") or []
    if len(prev_words) < 4 or not cur_words:
        return False
    gap = float(cur_words[0]["start"]) - float(prev_words[-1]["end"])
    if gap > 0.4:
        return False
    first = str(cur_words[0].get("word", "")).strip()
    # 后段首词是大写，说明本来就是新的一句，不要动
    if not first or not first[0].islower():
        return False
    tail: list[dict[str, Any]] = []
    for position in range(len(prev_words) - 1, -1, -1):
        word = prev_words[position]
        # 最后一个词本身就带句号很正常，不用它判断；
        # 再往前碰到句末标点，说明那是上一句的结尾，到这里停
        if position < len(prev_words) - 1 and re.search(
            r"[.?!]['\"]?$", str(word.get("word", ""))
        ):
            break
        tail.insert(0, word)
    if len(tail) > 4 or len(tail) >= len(prev_words):
        return False
    current["words"] = tail + cur_words
    current["text"] = join_words(current["words"])
    current["start"] = current["words"][0]["start"]
    previous["words"] = prev_words[: len(prev_words) - len(tail)]
    previous["text"] = join_words(previous["words"])
    previous["end"] = previous["words"][-1]["end"]
    return True


def speech_overlap_ratio(
    start: float,
    end: float,
    speech_regions: list[dict[str, Any]],
) -> float:
    duration = max(0.0, end - start)
    if duration <= 0:
        return 0.0
    if not speech_regions:
        return 1.0
    covered = 0.0
    for region in speech_regions:
        region_start = float(region.get("start", 0.0))
        region_end = float(region.get("end", region_start))
        covered += max(0.0, min(end, region_end) - max(start, region_start))
    return min(1.0, covered / duration)


def attach_words(
    text: str,
    aligned: list[Any],
    offset: float,
) -> list[dict[str, Any]]:
    """Map aligner tokens to the ASR text while retaining punctuation."""
    words: list[dict[str, Any]] = []
    cursor = 0
    text_length = len(text)
    for token in aligned:
        raw = getattr(token, "text", "")
        start = offset + float(getattr(token, "start_time", 0.0))
        end = offset + float(getattr(token, "end_time", start))
        if not raw:
            continue
        found = text.find(raw, cursor)
        if found < 0:
            found = cursor
        end_text = found + len(raw)
        while end_text < text_length and not text[end_text].isspace() and not text[end_text].isalnum():
            end_text += 1
        surface = text[cursor:end_text].strip()
        if not surface:
            surface = raw
        cursor = end_text
        words.append({
            "word": surface,
            "start": round(start, 3),
            "end": round(max(start, end), 3),
        })
    if words and cursor < text_length:
        tail = text[cursor:].strip()
        if tail:
            words[-1]["word"] += tail
    return words


def release_cuda() -> None:
    gc.collect()
    if torch.cuda.is_available():
        torch.cuda.empty_cache()


def load_asr(model_path: Path, device: str) -> Qwen3ASRModel:
    dtype = torch.bfloat16 if device == "cuda" else torch.float32
    device_map = "cuda:0" if device == "cuda" else "cpu"
    return Qwen3ASRModel.from_pretrained(
        str(model_path),
        dtype=dtype,
        device_map=device_map,
        max_inference_batch_size=1,
        max_new_tokens=MAX_NEW_TOKENS,
    )


def load_aligner(model_path: Path, device: str) -> Qwen3ForcedAligner:
    dtype = torch.bfloat16 if device == "cuda" else torch.float32
    device_map = "cuda:0" if device == "cuda" else "cpu"
    return Qwen3ForcedAligner.from_pretrained(
        str(model_path),
        dtype=dtype,
        device_map=device_map,
    )


def transcribe_window(
    model: Qwen3ASRModel,
    audio: np.ndarray,
    language: str | None,
    seconds: float,
) -> tuple[str | None, str]:
    model.max_new_tokens = token_budget(seconds)
    output = model.transcribe(
        audio=(audio, SAMPLE_RATE),
        language=language,
    )[0]
    detected = language or getattr(output, "language", None)
    return primary_language(detected), str(output.text or "").strip()


def run(args: argparse.Namespace) -> dict[str, Any]:
    started = time.perf_counter()
    ffmpeg = resolve_ffmpeg(args.ffmpeg)
    device = "cuda" if args.device == "cuda" else "cpu"

    with tempfile.TemporaryDirectory(prefix="videomind-qwen-") as directory:
        wav = Path(directory) / "audio.wav"
        extract_audio(ffmpeg, args.input.resolve(), wav)
        audio = read_wav(wav)

    duration = len(audio) / SAMPLE_RATE
    if args.vad_json:
        windows, vad_metadata = load_vad_plan(args.vad_json, duration)
    else:
        windows, vad_metadata = fixed_window_plan(duration)
    speech_regions = (
        vad_metadata.get("speechRegions")
        if isinstance(vad_metadata.get("speechRegions"), list)
        else []
    )
    overlap_seconds = float(vad_metadata.get("overlapSeconds", OVERLAP_SECONDS))
    forced_language = None if args.source == "auto" else ISO_TO_QWEN[args.source]
    raw: list[dict[str, Any]] = []
    rejected = 0
    asr_started = time.perf_counter()
    model = load_asr(args.asr_model, device)
    try:
        for index, window in enumerate(windows, start=1):
            context_start = float(window["contextStart"])
            context_end = float(window["contextEnd"])
            clip = audio[
                int(context_start * SAMPLE_RATE) : int(context_end * SAMPLE_RATE)
            ]
            language, text = transcribe_window(
                model,
                clip,
                forced_language,
                context_end - context_start,
            )
            iso = iso_language(language)
            if iso and args.source == "auto":
                iso = adjust_language(iso, text)
            elif args.source != "auto":
                iso = args.source
            if not text or not iso or repetitive(text):
                rejected += 1
                print(
                    f"chunk {index}/{len(windows)} "
                    f"[{context_start:.2f}-{context_end:.2f}] -> rejected",
                    flush=True,
                )
                continue
            raw.append({
                "coreStart": float(window["coreStart"]),
                "coreEnd": float(window["coreEnd"]),
                "contextStart": context_start,
                "contextEnd": context_end,
                "language": iso,
                "qwenLanguage": ISO_TO_QWEN[iso],
                "text": text,
            })
            print(
                f"chunk {index}/{len(windows)} "
                f"[{context_start:.2f}-{context_end:.2f}] "
                f"language={iso} chars={len(text)}",
                flush=True,
            )
    finally:
        del model
        release_cuda()
    asr_seconds = time.perf_counter() - asr_started

    if not raw:
        raise RuntimeError("Qwen3-ASR did not produce usable speech")

    language_votes: dict[str, float] = {}
    for item in raw:
        language_votes[item["language"]] = (
            language_votes.get(item["language"], 0.0)
            + item["coreEnd"]
            - item["coreStart"]
        )
    detected_language = max(language_votes, key=language_votes.get)

    align_started = time.perf_counter()
    aligner = load_aligner(args.aligner_model, device)
    segments: list[dict[str, Any]] = []
    try:
        for item in raw:
            clip = audio[
                int(item["contextStart"] * SAMPLE_RATE)
                : int(item["contextEnd"] * SAMPLE_RATE)
            ]
            aligned = aligner.align(
                audio=(clip, SAMPLE_RATE),
                text=item["text"],
                language=item["qwenLanguage"],
            )[0]
            words = attach_words(item["text"], aligned, item["contextStart"])
            if not words:
                rejected += 1
                continue
            segment = {
                "start": words[0]["start"],
                "end": words[-1]["end"],
                "text": item["text"],
                "language": item["language"],
                "words": words,
                "coreStart": item["coreStart"],
                "coreEnd": item["coreEnd"],
            }
            segment["vadSpeechRatio"] = round(
                speech_overlap_ratio(
                    float(segment["start"]),
                    float(segment["end"]),
                    speech_regions,
                ),
                3,
            )
            if float(segment["end"]) - float(segment["start"]) < 0.2:
                rejected += 1
                continue
            segments.append(segment)
    finally:
        del aligner
        release_cuda()
    align_seconds = time.perf_counter() - align_started

    deduplicated: list[dict[str, Any]] = []
    removed = 0
    for segment in sorted(segments, key=lambda item: (item["start"], item["end"])):
        if deduplicated:
            previous = deduplicated[-1]
            overlap = segment["start"] < previous["end"] - overlap_seconds * 0.5
            if overlap:
                similarity = text_similarity(segment["text"], previous["text"])
                shorter = min(len(segment["text"]), len(previous["text"]))
                longer = max(len(segment["text"]), len(previous["text"]))
                # 长度差太多的两段不可能是"同一句话被识别两次"，不参与去重，
                # 否则一句 20 字和一句 200 字只要碰巧相似度高，短的就被吃掉了
                length_comparable = longer > 0 and shorter / longer > 0.6
                if similarity > 0.85 and length_comparable:
                    removed += 1
                    if segment["end"] - segment["start"] > previous["end"] - previous["start"]:
                        deduplicated[-1] = segment
                    continue
        deduplicated.append(segment)

    # 段级去重只管"整段几乎一样"，管不了段落边界上重复的半句话。
    # 这里按词做一次首尾裁剪，重叠区归前一段，后段从第一句新内容开始。
    trimmed_words = 0
    cleaned: list[dict[str, Any]] = []
    for segment in deduplicated:
        if cleaned:
            migrate_tail_fragment(cleaned[-1], segment)
            cut = leading_overlap_length(cleaned[-1], segment)
            if cut > 0:
                segment["words"] = segment["words"][cut:]
                trimmed_words += cut
                if not segment["words"]:
                    continue
                segment["text"] = join_words(segment["words"])
                segment["start"] = segment["words"][0]["start"]
                segment["end"] = segment["words"][-1]["end"]
                segment["vadSpeechRatio"] = round(
                    speech_overlap_ratio(
                        float(segment["start"]),
                        float(segment["end"]),
                        speech_regions,
                    ),
                    3,
                )
        cleaned.append(segment)
    deduplicated = cleaned

    for index, segment in enumerate(deduplicated):
        segment["index"] = index

    return {
        "input": str(args.input.resolve()),
        "sourceLanguage": args.source,
        "detectedLanguage": detected_language,
        "languageDetection": {
            "mode": "qwen3-asr",
            "confidence": 1.0,
            "source": "auto" if args.source == "auto" else "explicit",
            "votes": {
                key: round(value, 3)
                for key, value in sorted(language_votes.items())
            },
        },
        "model": str(args.asr_model),
        "aligner": str(args.aligner_model),
        "device": device,
        "duration": round(duration, 3),
        "elapsedSeconds": round(time.perf_counter() - started, 3),
        "asrSeconds": round(asr_seconds, 3),
        "alignSeconds": round(align_seconds, 3),
        "rtf": round((time.perf_counter() - started) / duration, 3) if duration else None,
        "vad": {
            **vad_metadata,
            "processedChunkCount": len(windows),
            "acceptedChunkCount": len(raw),
            "rejectedChunkCount": len(windows) - len(raw),
        },
        "filtering": {
            "rejectedWindows": rejected,
            "deduplicatedSegments": removed,
            "trimmedOverlapWords": trimmed_words,
        },
        "segmentCount": len(deduplicated),
        "segments": deduplicated,
    }


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("input", type=Path)
    parser.add_argument(
        "--source",
        required=True,
        choices=["auto", "zh", "yue", "en", "ja", "ko"],
    )
    parser.add_argument("--asr-model", type=Path, required=True)
    parser.add_argument("--aligner-model", type=Path, required=True)
    parser.add_argument("--device", choices=["cuda", "cpu"], default="cuda")
    parser.add_argument("--ffmpeg")
    parser.add_argument("--vad-json", type=Path)
    parser.add_argument("--max-chunk-seconds", type=float, default=WINDOW_SECONDS)
    parser.add_argument("--overlap-seconds", type=float, default=OVERLAP_SECONDS)
    parser.add_argument("--cache-dir", type=Path, default=Path(".cache/asr"))
    parser.add_argument("--no-cache", action="store_true")
    parser.add_argument("--output", type=Path, required=True)
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    global WINDOW_SECONDS, OVERLAP_SECONDS
    WINDOW_SECONDS = args.max_chunk_seconds
    OVERLAP_SECONDS = args.overlap_seconds
    options = {
        "backend": "qwen3-asr",
        "asrModel": args.asr_model.name,
        "alignerModel": args.aligner_model.name,
        "device": args.device,
        "windowSeconds": WINDOW_SECONDS,
        "overlapSeconds": OVERLAP_SECONDS,
        "vadPlanSha256": (
            asr_cache.file_digest(args.vad_json) if args.vad_json else None
        ),
    }
    key = None
    result = None
    if not args.no_cache:
        key = asr_cache.cache_key(args.input, args.source, args.asr_model, options)
        result = asr_cache.load(args.cache_dir, key)
        if result is not None:
            result["cacheHit"] = True
            print(f"asr-cache hit key={key}", flush=True)
    if result is None:
        result = run(args)
        result["cacheHit"] = False
        if key is not None:
            result["cacheKey"] = key
            asr_cache.save(args.cache_dir, key, result)
            print(f"asr-cache miss key={key}", flush=True)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(
        json.dumps(result, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(
        json.dumps(
            {
                "duration": result["duration"],
                "elapsedSeconds": result["elapsedSeconds"],
                "segmentCount": result["segmentCount"],
                "output": str(args.output),
            },
            ensure_ascii=False,
        ),
        flush=True,
    )


if __name__ == "__main__":
    main()
