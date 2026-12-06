#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把翻译结果 json 导出成 SRT / VTT。

改动说明（相对实验版）
----------------------
实验版有两处只能在"英语视频翻中文"这一种组合下工作，接进流水线前必须先修：

1. 原来第 35-36 行写死了 segment["en"] 和 segment["zh"]。
   源语言是日语、目标语言是英语时，"en" 这个键根本不存在，直接 KeyError。
   现在按 --source-lang / --target-lang 动态取。

2. 原来用 encoding="utf-8-sig" 写 SRT，文件开头会多一个不可见的 BOM（\\ufeff）。
   部分播放器会把 BOM 当成第一行内容，第一条字幕显示成乱码；
   浏览器加载 VTT 时更严格，WEBVTT 前面有任何字符都不认。现在统一用 utf-8。

用法
----
    python export_bilingual_srt.py translation.json \
        --source-lang ja --target-lang zh \
        --output bilingual.srt --vtt-output bilingual.vtt \
        --target-only-output zh.srt --target-only-vtt-output zh.vtt
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path


def format_srt_timestamp(seconds: float) -> str:
    """7.25 -> 00:00:07,250（SRT 用逗号分隔毫秒）"""
    milliseconds = int(round(seconds * 1000))
    hours, milliseconds = divmod(milliseconds, 3_600_000)
    minutes, milliseconds = divmod(milliseconds, 60_000)
    secs, milliseconds = divmod(milliseconds, 1000)
    return f"{hours:02d}:{minutes:02d}:{secs:02d},{milliseconds:03d}"


def format_vtt_timestamp(seconds: float) -> str:
    """VTT 用点号分隔毫秒"""
    return format_srt_timestamp(seconds).replace(",", ".")


def pick(segment: dict, key: str) -> str:
    """取一段文本；源文本优先用 'source' 字段，兼容旧数据再用 source_lang 键。"""
    value = segment.get(key)
    return str(value).strip() if value is not None else ""


def build_blocks(segments: list[dict], source_lang: str, target_lang: str,
                 timestamp_fn, bilingual: bool, warn) -> list[str]:
    """
    生成字幕块。
    双语时两条文本上下叠；单语时只留译文。
    译文为空（翻译失败）时退回原文，并在控制台告警——总比让这条字幕凭空消失好。
    """
    blocks = []
    index = 0
    for segment in segments:
        start = float(segment["start"])
        end = float(segment["end"])
        if end <= start:
            continue

        source_text = pick(segment, "source") or pick(segment, source_lang)
        target_text = pick(segment, target_lang)
        if not target_text:
            warn.append(start)
            target_text = source_text

        index += 1
        body = [str(index), f"{timestamp_fn(start)} --> {timestamp_fn(end)}"]
        if bilingual:
            if source_text:
                body.append(source_text)
            body.append(target_text)
        else:
            body.append(target_text)
        blocks.append("\n".join(body))
    return blocks


def warn_empty_translation(missing: list[float], target_lang: str) -> None:
    if not missing:
        return
    preview = ", ".join(f"{value:.1f}s" for value in missing[:5])
    print(
        f"[warn] {len(missing)} 条字幕缺少 {target_lang} 译文，已用原文兜底：{preview}"
        + (" ..." if len(missing) > 5 else ""),
        flush=True,
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="导出双语 / 单语 SRT 与 VTT")
    parser.add_argument("translation", type=Path, help="翻译结果 json")
    parser.add_argument("--source-lang", default="en", help="源语言代码，用于兜底取原文")
    parser.add_argument("--target-lang", default="zh", help="目标语言代码，决定取哪个译文键")
    parser.add_argument("--output", type=Path, help="双语 SRT 输出路径")
    parser.add_argument("--vtt-output", type=Path, help="双语 VTT 输出路径")
    parser.add_argument("--target-only-output", type=Path, help="纯译文 SRT 输出路径")
    parser.add_argument("--target-only-vtt-output", type=Path, help="纯译文 VTT 输出路径")
    args = parser.parse_args()

    data = json.loads(args.translation.read_text(encoding="utf-8"))
    segments = data.get("segments", [])
    if not segments:
        raise SystemExit("翻译结果里没有 segments，无法导出字幕")

    # 优先用文件里记录的语言，命令行参数只在缺失时兜底
    source_lang = str(data.get("sourceLanguage") or args.source_lang)
    target_lang = args.target_lang

    def write_srt(path: Path, blocks: list[str]) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        # 注意：utf-8，不加 BOM
        path.write_text("\n\n".join(blocks) + "\n", encoding="utf-8")
        print(f"wrote {path} ({len(blocks)} 条)", flush=True)

    def write_vtt(path: Path, blocks: list[str]) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("WEBVTT\n\n" + "\n\n".join(blocks) + "\n", encoding="utf-8")
        print(f"wrote {path} ({len(blocks)} 条)", flush=True)

    if args.output:
        missing: list[float] = []
        blocks = build_blocks(segments, source_lang, target_lang, format_srt_timestamp, True, missing)
        write_srt(args.output, blocks)
        warn_empty_translation(missing, target_lang)

    if args.vtt_output:
        missing = []
        blocks = build_blocks(segments, source_lang, target_lang, format_vtt_timestamp, True, missing)
        write_vtt(args.vtt_output, blocks)

    if args.target_only_output:
        missing = []
        blocks = build_blocks(segments, source_lang, target_lang, format_srt_timestamp, False, missing)
        write_srt(args.target_only_output, blocks)

    if args.target_only_vtt_output:
        missing = []
        blocks = build_blocks(segments, source_lang, target_lang, format_vtt_timestamp, False, missing)
        write_vtt(args.target_only_vtt_output, blocks)


if __name__ == "__main__":
    main()
