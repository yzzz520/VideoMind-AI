"""Language-aware display line wrapping for subtitle overlays."""

from __future__ import annotations

import re


CJK_LANGUAGES = {"zh", "yue", "ja"}
CJK_PUNCTUATION = "、，,。！？!?；;：:"
LATIN_PUNCTUATION = ",.;:!?"


def max_chars_for(language: str) -> int:
    if language in CJK_LANGUAGES:
        return 20
    if language == "ko":
        return 24
    return 48


def wrap_text(text: str, language: str, width: int | None = None) -> list[str]:
    cleaned = re.sub(r"\s+", " ", (text or "").replace("\u3000", " ")).strip()
    if not cleaned:
        return []
    limit = width or max_chars_for(language)
    return _wrap_cjk(cleaned, limit) if language in CJK_LANGUAGES else _wrap_words(cleaned, limit)


def _wrap_cjk(text: str, limit: int) -> list[str]:
    lines: list[str] = []
    remaining = text
    while len(remaining) > limit:
        window = remaining[:limit]
        candidates = [window.rfind(mark) for mark in CJK_PUNCTUATION]
        cut = max(candidates)
        if cut >= max(4, limit // 3):
            cut += 1
        else:
            cut = limit
        lines.append(remaining[:cut].strip())
        remaining = remaining[cut:].strip()
    if remaining:
        lines.append(remaining)
    return lines


def _wrap_words(text: str, limit: int) -> list[str]:
    lines: list[str] = []
    current = ""
    for word in re.split(r"\s+", text):
        candidate = word if not current else f"{current} {word}"
        if len(candidate) <= limit:
            current = candidate
            continue

        if current:
            lines.append(current)
        if len(word) <= limit:
            current = word
            continue

        # A single unusually long token: cut on punctuation or by width.
        remaining = word
        while len(remaining) > limit:
            window = remaining[:limit]
            punctuation = max(window.rfind(mark) for mark in LATIN_PUNCTUATION)
            cut = punctuation + 1 if punctuation >= max(8, limit // 2) else limit
            lines.append(remaining[:cut].strip())
            remaining = remaining[cut:].strip()
        current = remaining

    if current:
        lines.append(current)
    return [line for line in lines if line]
