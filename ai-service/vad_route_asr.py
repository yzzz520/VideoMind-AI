import argparse
import json
import math
import os
import shutil
import subprocess
import tempfile
import time
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

import numpy as np
from faster_whisper import WhisperModel
from faster_whisper.audio import decode_audio
from faster_whisper.vad import VadOptions, get_speech_timestamps

import asr_cache


SAMPLE_RATE = 16000
LANGUAGE_PROBE_SECONDS = 20.0
LANGUAGE_PROBE_COUNT = 5
LANGUAGE_PROBE_MIN_SECONDS = 5.0

# 切分策略参考 VideoLingo（Huanshere/VideoLingo，19.5k stars）的
# core/asr_backend/audio_preprocess.py：切点优先落在静默里，只在窗口首尾削静音。
# 差别在于它的窗口是 30 分钟——因为它额外用 whisperX 做强制对齐；
# 我们用 faster-whisper 自带的词时间戳，窗口一旦超过约 30 秒，
# add_word_timestamps 会把整段日文当成一个超长 word，时间轴整体退化成 1.4 秒。
# 所以这里把窗口压到 25 秒，同时保留它"静默优先 + 边缘 1 秒 padding"的做法。
# 搜索窗口不能太大，否则 25 秒目标段可能膨胀到 35 秒。
# 前后各 5 秒既能在句子间找到静音，也能保证段落不超过约 30 秒。
SPLIT_SEARCH_WINDOW_SECONDS = 5.0
SPLIT_MIN_SILENCE_SECONDS = 1.0
SPLIT_SAFE_MARGIN_SECONDS = 0.5
EDGE_PADDING_SECONDS = 1.0

DEFAULT_FFMPEG = (
    r"C:\Users\Y\AppData\Local\Microsoft\WinGet\Packages"
    r"\Gyan.FFmpeg_Microsoft.Winget.Source_8wekyb3d8bbwe"
    r"\ffmpeg-9.1-full_build\bin\ffmpeg.exe"
)


@dataclass
class AudioChunk:
    index: int
    core_start: float
    core_end: float
    context_start: float
    context_end: float


def resolve_ffmpeg(path: str | None) -> Path:
    candidate = Path(path) if path else Path(DEFAULT_FFMPEG)
    if candidate.exists():
        return candidate
    discovered = shutil.which("ffmpeg")
    if discovered:
        return Path(discovered)
    raise FileNotFoundError("FFmpeg was not found")


def extract_audio(ffmpeg: Path, source: Path, target: Path) -> None:
    command = [
        str(ffmpeg),
        "-y",
        "-i",
        str(source),
        "-vn",
        "-ac",
        "1",
        "-ar",
        str(SAMPLE_RATE),
        "-c:a",
        "pcm_s16le",
        str(target),
    ]
    subprocess.run(
        command,
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )


def merge_speech_regions(regions: list[dict[str, int]], max_gap_seconds: float = 0.35) -> list[dict[str, int]]:
    if not regions:
        return []
    merged = [dict(regions[0])]
    max_gap = int(max_gap_seconds * SAMPLE_RATE)
    for region in regions[1:]:
        previous = merged[-1]
        if region["start"] - previous["end"] <= max_gap:
            previous["end"] = region["end"]
        else:
            merged.append(dict(region))
    return merged


def speech_gaps(speech_regions: list[dict[str, int]], duration_samples: int) -> list[tuple[int, int]]:
    """把 VAD 语音区间反过来，得到"静默区间"列表（样本坐标）。

    切点只允许落在这些区间里，这样两边都不含语音，重叠 1 秒也不会重复识别。
    """
    gaps: list[tuple[int, int]] = []
    cursor = 0
    for region in speech_regions:
        if region["start"] > cursor:
            gaps.append((cursor, region["start"]))
        cursor = max(cursor, region["end"])
    if cursor < duration_samples:
        gaps.append((cursor, duration_samples))
    return gaps


def find_split_sample(
    gaps: list[tuple[int, int]],
    threshold: int,
    window: int,
    min_silence: int,
    margin: int,
) -> int | None:
    """在 threshold ±window 内挑一个离 threshold 最近的静默点。

    静默段本身至少要 min_silence 长，切点还要离两侧语音各留 margin。
    返回 None 表示附近没有可用静默，调用方应当直接硬切。
    """
    low, high = threshold - window, threshold + window
    candidates: list[int] = []
    for start, end in gaps:
        if end - start < min_silence:
            continue
        # 切点尽量贴 threshold，但不能贴到静默段两端，避免削掉相邻语音的起音/尾音
        cut = max(start + margin, min(threshold, end - margin))
        if low <= cut <= high:
            candidates.append(cut)
    if not candidates:
        return None
    return min(candidates, key=lambda item: abs(item - threshold))


def trim_core_edges(
    core_start: int,
    core_end: int,
    speech_regions: list[dict[str, int]],
    padding: int,
) -> tuple[int, int]:
    """只把窗口首尾的空白削掉，内部一律不动（VideoLingo 的 speech_edges 做法）。

    如果窗口里压根没检测到语音，原样返回：VAD 漏掉轻声不能把整段内容丢掉。
    """
    overlapping = [
        region
        for region in speech_regions
        if region["end"] > core_start and region["start"] < core_end
    ]
    if not overlapping:
        return core_start, core_end
    start = max(core_start, overlapping[0]["start"] - padding)
    end = min(core_end, overlapping[-1]["end"] + padding)
    if end <= start:
        return core_start, core_end
    return start, end


def build_chunks(
    speech_regions: list[dict[str, int]],
    audio_duration: float,
    max_chunk_seconds: float,
    overlap_seconds: float,
) -> list[AudioChunk]:
    """按"30 分钟一窗 + 静默优先 + 边缘修剪"生成识别窗口。

    与旧实现的区别：旧实现把 VAD 语音段当切分依据，每 12/28 秒硬切一刀；
    这里 VAD 只用来找静默和削窗口边缘，不再决定"一句话从哪开始"。
    """
    if not speech_regions:
        return []

    duration_samples = int(audio_duration * SAMPLE_RATE)
    target = max(1, int(max_chunk_seconds * SAMPLE_RATE))
    window = int(SPLIT_SEARCH_WINDOW_SECONDS * SAMPLE_RATE)
    min_silence = int(SPLIT_MIN_SILENCE_SECONDS * SAMPLE_RATE)
    margin = int(SPLIT_SAFE_MARGIN_SECONDS * SAMPLE_RATE)
    padding = int(EDGE_PADDING_SECONDS * SAMPLE_RATE)
    context_pad = int(overlap_seconds * SAMPLE_RATE)

    gaps = speech_gaps(speech_regions, duration_samples)

    # 第一步：只定"粗窗口"，正常情况下整段音频就是一个窗口
    cores: list[tuple[int, int]] = []
    position = 0
    while position < duration_samples:
        if duration_samples - position <= target + window:
            cores.append((position, duration_samples))
            break
        threshold = position + target
        split_at = find_split_sample(gaps, threshold, window, min_silence, margin)
        if split_at is None:
            # 30 分钟里找不到 1 秒静默：硬切。一次只影响这一处，远好过每 12 秒切一次。
            split_at = threshold
        split_at = min(max(split_at, position + 1), duration_samples)
        cores.append((position, split_at))
        position = split_at
        if len(cores) > 1000:  # 防御：参数被传成极小值时不要死循环
            cores.append((position, duration_samples))
            break

    # 第二步：削窗口首尾静音，再给上下文留 1 秒
    chunks: list[AudioChunk] = []
    for index, (raw_start, raw_end) in enumerate(cores):
        core_start, core_end = trim_core_edges(raw_start, raw_end, speech_regions, padding)
        chunks.append(
            AudioChunk(
                index=index,
                core_start=core_start / SAMPLE_RATE,
                core_end=core_end / SAMPLE_RATE,
                context_start=max(0, core_start - context_pad) / SAMPLE_RATE,
                context_end=min(duration_samples, core_end + context_pad) / SAMPLE_RATE,
            )
        )
    return chunks


def analyze_vad(args: argparse.Namespace) -> dict[str, Any]:
    """Run only FFmpeg + VAD and return the shared chunk plan for Qwen3-ASR."""
    started_at = time.perf_counter()
    ffmpeg = resolve_ffmpeg(args.ffmpeg)

    with tempfile.TemporaryDirectory(prefix="videomind-vad-") as temp_dir:
        audio_path = Path(temp_dir) / "audio.wav"
        extract_audio(ffmpeg, args.input.resolve(), audio_path)
        audio = decode_audio(str(audio_path), sampling_rate=SAMPLE_RATE)

    duration = len(audio) / SAMPLE_RATE
    speech_regions = get_speech_timestamps(
        audio,
        VadOptions(
            threshold=args.vad_threshold,
            min_speech_duration_ms=args.min_speech_ms,
            min_silence_duration_ms=args.min_silence_ms,
            speech_pad_ms=args.speech_pad_ms,
            max_speech_duration_s=max(3600.0, args.max_chunk_seconds),
        ),
    )
    chunks = (
        build_chunks(
            speech_regions,
            duration,
            args.max_chunk_seconds,
            args.overlap_seconds,
        )
        if speech_regions
        else []
    )
    elapsed = time.perf_counter() - started_at

    return {
        "input": str(args.input.resolve()),
        "duration": round(duration, 3),
        "elapsedSeconds": round(elapsed, 3),
        "vad": {
            "speechRegionCount": len(speech_regions),
            "speechRegions": [
                {
                    "start": round(region["start"] / SAMPLE_RATE, 3),
                    "end": round(region["end"] / SAMPLE_RATE, 3),
                }
                for region in speech_regions
            ],
            "chunkCount": len(chunks),
            "maxChunkSeconds": args.max_chunk_seconds,
            "overlapSeconds": args.overlap_seconds,
            "threshold": args.vad_threshold,
            "minSpeechMs": args.min_speech_ms,
            "minSilenceMs": args.min_silence_ms,
            "speechPadMs": args.speech_pad_ms,
        },
        "chunks": [asdict(chunk) for chunk in chunks],
    }


def load_glossary_prompt(path: Path | None) -> str:
    if not path:
        return ""
    data = json.loads(path.read_text(encoding="utf-8"))
    values = list(data.get("characters", []))
    values.extend(
        item.get("source", "")
        for item in data.get("terms", [])
        if item.get("source")
    )
    return ", ".join(dict.fromkeys(values))


def text_similarity(left: str, right: str) -> float:
    left_set = set(left.replace(" ", ""))
    right_set = set(right.replace(" ", ""))
    if not left_set and not right_set:
        return 1.0
    if not left_set or not right_set:
        return 0.0
    return len(left_set & right_set) / len(left_set | right_set)


def deduplicate_segments(
    segments: list[dict[str, Any]],
    overlap_seconds: float,
) -> tuple[list[dict[str, Any]], int]:
    deduplicated = []
    removed = 0
    for segment in sorted(segments, key=lambda item: (item["start"], item["end"])):
        if deduplicated:
            previous = deduplicated[-1]
            overlaps = segment["start"] < previous["end"] - overlap_seconds * 0.5
            similar = text_similarity(segment["text"], previous["text"]) > 0.8
            if overlaps and similar:
                removed += 1
                continue
        deduplicated.append(segment)
    return deduplicated, removed


def overlap_seconds(regions: list[dict[str, int]], start: float, end: float) -> float:
    total = 0.0
    for region in regions:
        region_start = region["start"] / SAMPLE_RATE
        region_end = region["end"] / SAMPLE_RATE
        total += max(0.0, min(end, region_end) - max(start, region_start))
    return total


def decode_segments(
    model: WhisperModel,
    clip_audio: np.ndarray,
    context_start: float,
    core_start: float,
    core_end: float,
    language: str,
    glossary_prompt: str,
    args: argparse.Namespace,
    stats: dict[str, float],
    label: str,
    speech_regions: list[dict[str, int]],
) -> list[dict[str, Any]]:
    segments, _ = model.transcribe(
        clip_audio,
        language=language,
        task="transcribe",
        beam_size=5,
        temperature=0,
        vad_filter=False,
        word_timestamps=True,
        condition_on_previous_text=False,
        initial_prompt=glossary_prompt or None,
    )
    accepted: list[dict[str, Any]] = []
    for segment in segments:
        stats["raw"] += 1
        absolute_start = context_start + segment.start
        absolute_end = context_start + segment.end
        midpoint = (absolute_start + absolute_end) / 2
        print(
            "asr-debug "
            + json.dumps(
                {
                    "label": label,
                    "start": round(absolute_start, 3),
                    "end": round(absolute_end, 3),
                    "midpoint": round(midpoint, 3),
                    "noSpeech": round(segment.no_speech_prob, 4),
                    "logprob": round(segment.avg_logprob, 4),
                    "compression": round(segment.compression_ratio, 4),
                    "words": len(segment.words or []),
                },
                ensure_ascii=False,
            ),
            flush=True,
        )
        clip_seconds = max(1e-6, len(clip_audio) / SAMPLE_RATE)
        print(f"asr-progress {min(99, int(segment.end / clip_seconds * 100))}", flush=True)
        if segment.no_speech_prob > args.max_no_speech_prob:
            stats["no_speech"] += 1
            continue
        if segment.avg_logprob < args.min_avg_logprob:
            stats["logprob"] += 1
            continue
        if segment.compression_ratio > args.max_compression_ratio:
            stats["compression"] += 1
            stats["compression_seconds"] += max(0.0, segment.end - segment.start)
            continue
        if midpoint < core_start or midpoint > core_end:
            stats["outside"] += 1
            continue
        text = segment.text.strip()
        if not text:
            stats["empty"] += 1
            continue
        accepted.append(
            {
                "start": round(absolute_start, 3),
                "end": round(absolute_end, 3),
                "text": text,
                "vadSpeechRatio": round(
                    overlap_seconds(speech_regions, absolute_start, absolute_end)
                    / max(1e-6, absolute_end - absolute_start),
                    4,
                ),
                "no_speech_prob": round(segment.no_speech_prob, 4),
                "avg_logprob": round(segment.avg_logprob, 4),
                "compression_ratio": round(segment.compression_ratio, 4),
                "words": [
                    {
                        "word": word.word,
                        "start": round(context_start + word.start, 3),
                        "end": round(context_start + word.end, 3),
                        "probability": round(word.probability, 4),
                    }
                    for word in (segment.words or [])
                ],
            }
        )
    return accepted


def recognized_seconds(items: list[dict[str, Any]], start: float, end: float) -> float:
    return sum(
        max(0.0, min(float(item["end"]), end) - max(float(item["start"]), start))
        for item in items
    )


def salvage_short_windows(
    model: WhisperModel,
    audio: np.ndarray,
    speech_regions: list[dict[str, int]],
    core_start: float,
    core_end: float,
    language: str,
    glossary_prompt: str,
    args: argparse.Namespace,
    stats: dict[str, float],
    label: str,
) -> list[dict[str, Any]]:
    """Retry a failed window as short speech-aware slices."""
    items: list[dict[str, Any]] = []
    window_seconds = 8.0
    context_pad = 0.6
    position = core_start
    while position < core_end:
        end = min(core_end, position + window_seconds)
        if overlap_seconds(speech_regions, position, end) >= 0.4:
            context_start = max(0.0, position - context_pad)
            context_end = min(len(audio) / SAMPLE_RATE, end + context_pad)
            clip = audio[
                int(context_start * SAMPLE_RATE) : int(context_end * SAMPLE_RATE)
            ]
            items.extend(
                decode_segments(
                    model,
                    clip,
                    context_start,
                    position,
                    end,
                    language,
                    glossary_prompt,
                    args,
                    stats,
                    f"{label}-salvage-{position:.1f}",
                    speech_regions,
                )
            )
        position = end
    return items


def probe_text(model: WhisperModel, clip: np.ndarray, language: str) -> str:
    """Transcribe one short speech clip with a forced language."""
    try:
        segments, _ = model.transcribe(
            clip,
            language=language,
            task="transcribe",
            beam_size=1,
            temperature=0,
            vad_filter=False,
            word_timestamps=False,
            condition_on_previous_text=False,
        )
        return "".join(segment.text for segment in segments)
    except Exception:
        return ""


def script_profile(text: str) -> dict[str, float]:
    """Return Hangul, Kana and Han shares among non-space characters.

    Whisper can be confidently wrong on music-heavy openings. The writing system in
    the actual transcript is a useful independent signal.
    """
    if not text:
        return {"hangul": 0.0, "kana": 0.0, "han": 0.0}
    hangul = sum(1 for char in text if "\uac00" <= char <= "\ud7a3")
    kana = sum(1 for char in text if "\u3040" <= char <= "\u30ff")
    han = sum(1 for char in text if "\u4e00" <= char <= "\u9fff")
    total = max(1, hangul + kana + han)
    return {"hangul": hangul / total, "kana": kana / total, "han": han / total}


def correct_language_by_script(detected: str, profile: dict[str, float]) -> str:
    if detected not in {"ko", "ja", "zh"}:
        return detected
    hangul, kana, han = profile["hangul"], profile["kana"], profile["han"]
    if detected == "ko" and hangul < 0.05 and kana > 0.05:
        return "ja"
    if detected == "ko" and hangul < 0.05 and han > 0.5 and kana < 0.02:
        return "zh"
    if detected == "zh" and kana > 0.15:
        return "ja"
    if detected == "ja" and hangul > 0.30:
        return "ko"
    return detected


def choose_language_probe_clips(
    speech_regions: list[dict[str, int]],
    duration_samples: int,
) -> list[tuple[int, int]]:
    """Pick speech clips spread across the whole video for language voting."""
    minimum = int(LANGUAGE_PROBE_MIN_SECONDS * SAMPLE_RATE)
    usable = [
        region
        for region in speech_regions
        if region["end"] - region["start"] >= minimum
    ]
    if not usable:
        return []

    targets = [
        int(duration_samples * fraction)
        for fraction in (0.1, 0.3, 0.5, 0.7, 0.9)
    ]
    selected: list[dict[str, int]] = []
    for target in targets:
        remaining = [region for region in usable if region not in selected]
        if not remaining:
            break
        region = min(
            remaining,
            key=lambda item: abs((item["start"] + item["end"]) / 2 - target),
        )
        selected.append(region)
        if len(selected) >= LANGUAGE_PROBE_COUNT:
            break

    clips: list[np.ndarray] = []
    for region in selected:
        start = region["start"]
        end = min(
            region["end"],
            start + int(LANGUAGE_PROBE_SECONDS * SAMPLE_RATE),
        )
        if end - start >= minimum:
            clips.append((start, end))
    return sorted(clips)


def language_probe_plan(
    model: WhisperModel,
    audio: np.ndarray,
    speech_regions: list[dict[str, int]],
    initial_language: str,
    initial_probability: float,
) -> tuple[str, dict[str, Any]]:
    """Detect language from multiple speech clips and verify it by script."""
    ranges = choose_language_probe_clips(speech_regions, len(audio))
    evidence: list[dict[str, Any]] = []
    votes: dict[str, float] = {}

    for start, end in ranges:
        clip = audio[start:end]
        detected, probability, _ = model.detect_language(
            clip,
            vad_filter=False,
            language_detection_segments=3,
        )
        text = probe_text(model, clip, detected)
        profile = script_profile(text)
        corrected = correct_language_by_script(detected, profile)
        text_weight = min(1.0, math.sqrt(max(1, len(text))) / 8.0)
        weight = max(0.01, float(probability)) * (end - start) / SAMPLE_RATE * text_weight
        votes[corrected] = votes.get(corrected, 0.0) + weight
        evidence.append(
            {
                "start": round(start / SAMPLE_RATE, 3),
                "end": round(end / SAMPLE_RATE, 3),
                "detected": detected,
                "used": corrected,
                "probability": round(float(probability), 4),
                "script": {key: round(value, 3) for key, value in profile.items()},
                "textPreview": text[:80],
            }
        )
        print(
            f"language-probe {start / SAMPLE_RATE:.1f}-{end / SAMPLE_RATE:.1f}s "
            f"detected={detected}({probability:.2f}) used={corrected}",
            flush=True,
        )

    if not votes:
        fallback = audio[: int(LANGUAGE_PROBE_SECONDS * SAMPLE_RATE)]
        text = probe_text(model, fallback, initial_language)
        fallback_language = correct_language_by_script(initial_language, script_profile(text))
        print(
            f"language-probe fallback detected={initial_language}"
            f"({initial_probability:.2f}) used={fallback_language}",
            flush=True,
        )
        return fallback_language, {
            "mode": "full-audio-fallback",
            "confidence": round(float(initial_probability), 4),
            "votes": {fallback_language: round(float(initial_probability), 4)},
            "evidence": evidence,
        }

    total = sum(votes.values())
    language = max(votes, key=votes.get)
    confidence = votes[language] / total if total else 0.0
    return language, {
        "mode": "multi-probe-vote",
        "confidence": round(confidence, 4),
        "votes": {key: round(value, 4) for key, value in sorted(votes.items())},
        "initialLanguage": initial_language,
        "initialProbability": round(float(initial_probability), 4),
        "evidence": evidence,
    }


def transcribe_video(args: argparse.Namespace) -> dict[str, Any]:
    started_at = time.perf_counter()
    ffmpeg = resolve_ffmpeg(args.ffmpeg)
    glossary_prompt = load_glossary_prompt(args.glossary)

    with tempfile.TemporaryDirectory(prefix="videomind-vad-") as temp_dir:
        audio_path = Path(temp_dir) / "audio.wav"
        extract_audio(ffmpeg, args.input.resolve(), audio_path)
        audio = decode_audio(str(audio_path), sampling_rate=SAMPLE_RATE)

    duration = len(audio) / SAMPLE_RATE
    # 这里刻意不合并语音区间：找静默切点必须看到原始停顿，
    # 旧实现用 merge_speech_regions(0.35) 把 0.35 秒的缝隙合并掉，
    # 结果"切点"落在语音里，等于没有静音可用。
    speech_regions = get_speech_timestamps(
        audio,
        VadOptions(
            threshold=args.vad_threshold,
            min_speech_duration_ms=args.min_speech_ms,
            min_silence_duration_ms=args.min_silence_ms,
            speech_pad_ms=args.speech_pad_ms,
            # 上限给到 1 小时：VAD 只负责圈出语音，切分交给 build_chunks
            max_speech_duration_s=max(3600.0, args.max_chunk_seconds),
        ),
    )
    chunks = build_chunks(
        speech_regions,
        duration,
        args.max_chunk_seconds,
        args.overlap_seconds,
    )

    model = WhisperModel(
        args.model,
        device=args.device,
        compute_type=args.compute_type,
    )

    # 语言只在整段层面检测一次，然后固定给所有 chunk。
    #
    # 旧实现让每个 chunk 各自 transcribe(language=None)，结果是：片头音乐把日语
    # 判成韩语(ko)，韩语分词按空格切，日文整段只剩一个 word，add_word_timestamps
    # 再把它截成 end-1.4 秒——所有字幕时间轴都是错的，中间还夹着「으흠흠」这种韩文。
    # 多段检测（language_detection_segments）比单段稳，能避开片头音效。
    if args.source == "auto":
        detected_language, detect_probability, _ = model.detect_language(
            audio,
            vad_filter=True,
            language_detection_segments=5,
        )
        # Samples spread across the whole video avoid letting a music-heavy intro
        # decide the language for every later chunk.
        run_language, language_detection = language_probe_plan(
            model,
            audio,
            speech_regions,
            detected_language,
            detect_probability,
        )
        print(
            f"language detected={detected_language}({detect_probability:.2f}) used={run_language}",
            flush=True,
        )
        detected_language = run_language
    else:
        run_language = args.source
        detected_language = args.source
        language_detection = {
            "mode": "explicit",
            "confidence": 1.0,
            "votes": {detected_language: 1.0},
            "evidence": [],
        }

    output_segments: list[dict[str, Any]] = []
    aggregate = {
        "raw": 0,
        "no_speech": 0,
        "logprob": 0,
        "compression": 0,
        "compression_seconds": 0.0,
        "outside": 0,
        "empty": 0,
    }
    salvaged_chunks = 0
    for chunk in chunks:
        context_audio = audio[
            int(chunk.context_start * SAMPLE_RATE) : int(chunk.context_end * SAMPLE_RATE)
        ]
        base_stats = {
            "raw": 0,
            "no_speech": 0,
            "logprob": 0,
            "compression": 0,
            "compression_seconds": 0.0,
            "outside": 0,
            "empty": 0,
        }
        base_items = decode_segments(
            model,
            context_audio,
            chunk.context_start,
            chunk.core_start,
            chunk.core_end,
            run_language,
            glossary_prompt,
            args,
            base_stats,
            f"chunk-{chunk.index + 1}",
            speech_regions,
        )
        speech_seconds = overlap_seconds(
            speech_regions,
            chunk.core_start,
            chunk.core_end,
        )
        base_seconds = recognized_seconds(
            base_items,
            chunk.core_start,
            chunk.core_end,
        )
        needs_salvage = speech_seconds >= 1.5 and (
            base_seconds < max(1.0, speech_seconds * 0.45)
            or base_stats["compression_seconds"] >= 1.0
        )
        chosen = base_items
        if needs_salvage:
            salvage_stats = {
                "raw": 0,
                "no_speech": 0,
                "logprob": 0,
                "compression": 0,
                "compression_seconds": 0.0,
                "outside": 0,
                "empty": 0,
            }
            salvage_items = salvage_short_windows(
                model,
                audio,
                speech_regions,
                chunk.core_start,
                chunk.core_end,
                run_language,
                glossary_prompt,
                args,
                salvage_stats,
                f"chunk-{chunk.index + 1}",
            )
            salvage_seconds = recognized_seconds(
                salvage_items,
                chunk.core_start,
                chunk.core_end,
            )
            if salvage_items and (
                salvage_seconds > base_seconds + 0.5
                or len(salvage_items) > max(1, len(base_items) + 1)
            ):
                chosen = salvage_items
                salvaged_chunks += 1
            for key, value in salvage_stats.items():
                base_stats[key] += value
        for key, value in base_stats.items():
            aggregate[key] += value
        output_segments.extend(chosen)

        print(
            f"chunk {chunk.index + 1}/{len(chunks)} "
            f"[{chunk.core_start:.2f}-{chunk.core_end:.2f}] "
            f"-> {len(chosen)} segments "
            f"(speech={speech_seconds:.1f}s recognized={recognized_seconds(chosen, chunk.core_start, chunk.core_end):.1f}s)",
            flush=True,
        )

    output_segments, deduplicated_count = deduplicate_segments(
        output_segments,
        args.overlap_seconds,
    )
    for index, item in enumerate(output_segments):
        item["index"] = index

    elapsed = time.perf_counter() - started_at
    return {
        "input": str(args.input.resolve()),
        "sourceLanguage": args.source,
        "detectedLanguage": detected_language,
        "languageDetection": language_detection,
        "model": args.model,
        "device": args.device,
        "computeType": args.compute_type,
        "duration": round(duration, 3),
        "elapsedSeconds": round(elapsed, 3),
        "rtf": round(elapsed / duration, 3) if duration else None,
        "vad": {
            "speechRegionCount": len(speech_regions),
            "speechRegions": [
                {
                    "start": round(region["start"] / SAMPLE_RATE, 3),
                    "end": round(region["end"] / SAMPLE_RATE, 3),
                }
                for region in speech_regions
            ],
            "chunkCount": len(chunks),
            "maxChunkSeconds": args.max_chunk_seconds,
            "overlapSeconds": args.overlap_seconds,
            "threshold": args.vad_threshold,
            "minSilenceMs": args.min_silence_ms,
            "speechPadMs": args.speech_pad_ms,
        },
        "filtering": {
            "rawSegmentCount": aggregate["raw"],
            "lowConfidenceRemoved": aggregate["no_speech"] + aggregate["logprob"] + aggregate["compression"],
            "removedNoSpeech": aggregate["no_speech"],
            "removedLogprob": aggregate["logprob"],
            "removedCompression": aggregate["compression"],
            "removedOutsideCore": aggregate["outside"],
            "removedEmpty": aggregate["empty"],
            "salvagedChunks": salvaged_chunks,
            "deduplicatedSegments": deduplicated_count,
        },
        "chunks": [asdict(chunk) for chunk in chunks],
        "segmentCount": len(output_segments),
        "segments": output_segments,
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("input", type=Path)
    parser.add_argument("--source", default="en", choices=["auto", "zh", "yue", "en", "ja", "ko"])
    parser.add_argument(
        "--model",
        default=str(
            Path(__file__).parent
            / "models"
            / "faster-whisper-large-v3-turbo"
        ),
    )
    parser.add_argument("--device", default="cuda")
    parser.add_argument("--compute-type", default="float16")
    parser.add_argument("--max-chunk-seconds", type=float, default=25, help="单个识别窗口的目标长度，超过 30 秒词级时间戳会退化")
    parser.add_argument("--overlap-seconds", type=float, default=1)
    parser.add_argument("--vad-threshold", type=float, default=0.5)
    parser.add_argument("--min-speech-ms", type=int, default=250)
    parser.add_argument("--min-silence-ms", type=int, default=400)
    parser.add_argument("--speech-pad-ms", type=int, default=250)
    parser.add_argument("--max-no-speech-prob", type=float, default=0.6)
    parser.add_argument("--min-avg-logprob", type=float, default=-1.0)
    parser.add_argument("--max-compression-ratio", type=float, default=2.4)
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=Path(os.environ.get("VIDEOMIND_ASR_CACHE_DIR", ".cache/asr")),
    )
    parser.add_argument("--no-cache", action="store_true")
    parser.add_argument("--glossary", type=Path)
    parser.add_argument("--ffmpeg")
    parser.add_argument(
        "--vad-only",
        action="store_true",
        help="只输出 VAD 切段计划，不加载 Whisper 模型",
    )
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    if args.vad_only:
        result = analyze_vad(args)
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
                    "speechRegionCount": result["vad"]["speechRegionCount"],
                    "chunkCount": result["vad"]["chunkCount"],
                    "output": str(args.output),
                },
                ensure_ascii=False,
            ),
            flush=True,
        )
        return

    if args.source in {"zh", "yue"}:
        raise SystemExit(
            "Chinese/Cantonese ASR now runs through qwen_route_asr.py; "
            "vad_route_asr.py only needs --vad-only for that route."
        )

    options = {
        "device": args.device,
        "computeType": args.compute_type,
        "maxChunkSeconds": args.max_chunk_seconds,
        "overlapSeconds": args.overlap_seconds,
        "vadThreshold": args.vad_threshold,
        "minSpeechMs": args.min_speech_ms,
        "minSilenceMs": args.min_silence_ms,
        "speechPadMs": args.speech_pad_ms,
        "maxNoSpeechProb": args.max_no_speech_prob,
        "minAvgLogprob": args.min_avg_logprob,
        "maxCompressionRatio": args.max_compression_ratio,
    }
    cache_key = None
    result = None
    if not args.no_cache:
        cache_key = asr_cache.cache_key(args.input, args.source, args.model, options)
        result = asr_cache.load(args.cache_dir, cache_key)
        if result is not None:
            result["cacheHit"] = True
            print(f"asr-cache hit key={cache_key}", flush=True)
    if result is None:
        result = transcribe_video(args)
        result["cacheHit"] = False
        if cache_key is not None:
            result["cacheKey"] = cache_key
            asr_cache.save(args.cache_dir, cache_key, result)
            print(f"asr-cache miss key={cache_key}", flush=True)
    args.output.write_text(
        json.dumps(result, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(
        json.dumps(
            {
                "duration": result["duration"],
                "elapsedSeconds": result["elapsedSeconds"],
                "rtf": result["rtf"],
                "chunkCount": result["vad"]["chunkCount"],
                "segmentCount": result["segmentCount"],
                "output": str(args.output),
            },
            ensure_ascii=False,
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
