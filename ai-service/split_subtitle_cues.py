"""把 ASR 的词级结果切成字幕条，并整理时间轴。

分三步：
1. 拼文本 —— 按"相邻两词"判断要不要空格：汉字/假名之间不加，其它加。
2. 切条   —— 按标点、时长、字数把词分组。
3. 顺时间轴 —— 合并重叠、处理虚词的超短时间戳、用 VAD 语音段做硬边界。

为什么必须有第 3 步：
whisper 给 "Of""But" 这种虚词的时间戳经常只有 0.08 秒，甚至被标到静音里。
直接按词时间切，会出现三种毛病：
  ① 字幕闪一下就没（0.08 秒的条目）
  ② 字幕赖着不走（一条跨过静音，比语音晚消失 1~2 秒）
  ③ 词凭空消失（超短词被相似去重吞掉）
这里的挂起机制 + VAD 硬边界就是依次解决这三件事。
"""

import argparse
import json
import re
from difflib import SequenceMatcher
from pathlib import Path
from typing import Any


# 一条字幕至少要显示这么久，否则人眼来不及看。
MIN_CUE_SECONDS = 0.12

# 挂起词和下一句的间隔超过这个数，就不再合并（可能已经换场景、换说话人了）。
PENDING_MAX_GAP = 0.8

# 挂起词离下一句足够近时，把字幕开始时间往前挪到挂起词真实出现的位置。
PENDING_MAX_SHIFT = 0.4

# VAD 静音区里短于这个时长的词，视为下一句的句首虚词，归到后一段。
VAD_ORPHAN_MAX_SECONDS = 0.30

# 这些符号贴着前一个词：逗号句号永远不留空格。
CLOSE_PUNCT = set(",.!?;:%)]}>»…，。！？；：、）】》”’")

# 这些符号贴着后一个词：开引号、左括号。单独判断，避免和闭引号混为一谈。
OPEN_QUOTES = set("([{<«（【《“‘\"'")

# 不用空格分词的文字范围：平假名、片假名、汉字。
# 韩语（谚文 U+AC00–U+D7A3）故意不列进来 —— 韩语词之间是要空格的。
UNSPACED_RANGES = (
    ("\u3040", "\u30ff"),  # 平假名 + 片假名
    ("\u3400", "\u9fff"),  # 汉字（含扩展 A）
    ("\uf900", "\ufaff"),  # 兼容汉字
)


def is_unspaced_char(char: str) -> bool:
    """这个字符是否属于"不用空格分隔"的文字。"""
    return any(low <= char <= high for low, high in UNSPACED_RANGES)


def is_unspaced_script(text: str) -> bool:
    """整条文本是不是中文/日文（用于判断两条字幕能否按字符重叠合并）。

    只统计非 ASCII 字符，这样"我用 Python 写代码"不会被英文单词稀释成拉丁文本。
    """
    chars = [char for char in text if not char.isspace() and not char.isascii()]
    if not chars:
        return False
    return sum(1 for char in chars if is_unspaced_char(char)) / len(chars) >= 0.5


def normalized_text(words: list[dict[str, Any]]) -> str:
    """把词拼成一行字幕文本。

    关键规则（逐对判断，不看整条）：
      - 前一词的末字符和后一词的首字符都是汉字/假名 → 直接拼，不加空格
      - 其它情况 → 加一个空格
      - 逗号句号等贴着前一个词；开引号贴着后一个词

    逐对判断是必须的：整条按比例判断时，"我用Python写代码"里英文一多，
    整句会被当成英文，中文词之间也被插上空格（"写 代码"）。
    """
    parts = [str(word.get("word", "")).strip() for word in words]
    parts = [part for part in parts if part]
    if not parts:
        return ""

    text = parts[0]
    for part in parts[1:]:
        if part[0] in CLOSE_PUNCT:
            # 逗号、句号、右括号：贴着前一个词
            text += part
        elif part[0] in OPEN_QUOTES and len(part) > 1:
            # 开引号开头的词（"Hi、'cause）：前面留空格，引号本身贴着后面的字
            text += " " + part
        elif text and is_unspaced_char(text[-1]) and is_unspaced_char(part[0]):
            # 汉字/假名接汉字/假名：不加空格
            text += part
        else:
            text += " " + part
    return re.sub(r"\s+", " ", text).strip()


def text_similarity(left: str, right: str) -> float:
    """两条字幕有多像。

    用字符序列相似度，不用字符集合 —— 字符集合会把 "and then" 和 "then and"
    判成完全一样，然后误删一条。
    """
    a = re.sub(r"\s+", " ", str(left)).strip().lower()
    b = re.sub(r"\s+", " ", str(right)).strip().lower()
    if not a and not b:
        return 1.0
    if not a or not b:
        return 0.0
    return SequenceMatcher(None, a, b).ratio()


def is_suffix_dup(left: str, right: str) -> bool:
    """right 是不是 left 的尾巴（同一句话被 ASR 重复吐了两次）。"""
    a = re.sub(r"\s+", "", str(left))
    b = re.sub(r"\s+", "", str(right))
    if not a or not b or len(b) > len(a):
        return False
    return a.endswith(b)


def is_prefix_dup(left: str, right: str) -> bool:
    """left 是不是 right 的开头（同一句话被 ASR 吐了两次，前一次只剩开头）。"""
    a = re.sub(r"\s+", "", str(left))
    b = re.sub(r"\s+", "", str(right))
    if not a or not b:
        return False
    return b.startswith(a)


def merge_cjk_overlap(previous: dict[str, Any], cue: dict[str, Any]) -> dict[str, Any] | None:
    """中文/日文相邻两条如果首尾字符重复，合成一条，避免"炒饭""饭好"这种叠字。"""
    left = re.sub(r"\s+", "", str(previous.get("text", "")))
    right = re.sub(r"\s+", "", str(cue.get("text", "")))
    if not left or not right or not is_unspaced_script(left) or not is_unspaced_script(right):
        return None
    maximum = min(len(left), len(right), 40)
    overlap = 0
    for size in range(maximum, 3, -1):
        if left[-size:] == right[:size]:
            overlap = size
            break
    if overlap == 0:
        return None
    return {
        **cue,
        "start": round(min(float(previous["start"]), float(cue["start"])), 3),
        "end": round(max(float(previous["end"]), float(cue["end"])), 3),
        "text": left[:-overlap] + right,
        "words": [*(previous.get("words") or []), *(cue.get("words") or [])],
    }


def normalize_timeline(cues: list[dict[str, Any]], max_chars: int = 84) -> list[dict[str, Any]]:
    """整理时间轴：不重叠、不丢词、不留超短条。

    核心是"挂起"机制：短于 0.12 秒的字幕先不输出，等下一句正常字幕出现时
    并到它开头（这些超短词几乎都是下一句的句首虚词）。
    """
    normalized: list[dict[str, Any]] = []
    pending: list[dict[str, Any]] = []

    def collect_words(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
        return [word for item in items for word in (item.get("words") or [])]

    def collect_text(items: list[dict[str, Any]]) -> str:
        return normalized_text(
            [{"word": str(item.get("text", ""))} for item in items if str(item.get("text", "")).strip()]
        )

    def with_pending(target: dict[str, Any], items: list[dict[str, Any]]) -> dict[str, Any]:
        """把挂起词并到 target 前面，文本重新拼。"""
        target_words = target.get("words") or []
        carried = collect_words(items)
        if target_words:
            target_text = normalized_text(target_words)
            carried_text = collect_text(items)
            if carried_text and is_prefix_dup(carried_text, target_text):
                # 挂起内容就是这条的开头（同一句话被重复识别），直接丢掉重复部分
                merged = target_words
                text = target_text
            else:
                merged = carried + target_words
                text = normalized_text(merged)
            start = float(target["start"])
            if carried and not is_prefix_dup(carried_text, target_text):
                first_start = min(float(word["start"]) for word in carried)
                # 挂起词离得近，就把字幕开头前移到它真实出现的位置
                if 0 <= start - first_start <= PENDING_MAX_SHIFT:
                    start = first_start
            return {
                **target,
                "start": round(start, 3),
                "words": merged,
                "text": text,
            }
        # target 本身没有词级时间戳：它自己的原文必须留着，不能被挂起词顶掉
        return {
            **target,
            "words": carried,
            "text": normalized_text(
                [
                    *[{"word": str(item.get("text", ""))} for item in items],
                    {"word": str(target.get("text", ""))},
                ]
            ),
        }

    for cue in sorted(cues, key=lambda item: (float(item["start"]), float(item["end"]))):
        # ① 超短字幕先进挂起区
        if float(cue["end"]) - float(cue["start"]) < MIN_CUE_SECONDS:
            pending.append(cue)
            continue

        # ② 挂起词隔太久：跨场景了，单独成条，不再硬并
        if pending and float(cue["start"]) - float(pending[-1]["end"]) > PENDING_MAX_GAP:
            start = float(pending[0]["start"])
            end = max(float(item["end"]) for item in pending)
            end = max(end, start + MIN_CUE_SECONDS)
            text = collect_text(pending)
            if text:
                normalized.append(
                    {
                        "start": round(start, 3),
                        "end": round(end, 3),
                        "text": text,
                        "words": collect_words(pending),
                    }
                )
            pending = []

        had_pending = bool(pending)
        if pending:
            cue = with_pending(cue, pending)
            pending = []

        if normalized:
            previous = normalized[-1]
            if float(cue["start"]) < float(previous["end"]):
                merged = merge_cjk_overlap(previous, cue)
                if merged is not None:
                    normalized[-1] = merged
                    continue
                # 挂起词刚并进来，这条不能因为"和上一条像"就被整条丢掉，
                # 否则并进来的词跟着一起消失
                if not had_pending and text_similarity(cue["text"], previous["text"]) > 0.9:
                    if (
                        float(cue["end"]) - float(cue["start"])
                        > float(previous["end"]) - float(previous["start"])
                    ):
                        normalized[-1] = cue
                    continue
                cue = {**cue, "start": round(float(previous["end"]), 3)}
                if float(cue["end"]) - float(cue["start"]) < MIN_CUE_SECONDS:
                    # 被上一条挤得看不见了：如果是重复内容直接丢，否则挂起给下一条
                    if is_suffix_dup(previous.get("text", ""), cue.get("text", "")):
                        continue
                    pending.append(cue)
                    continue
        normalized.append(cue)

    # ③ 收尾：还挂在 pending 里的词必须落地，不能消失
    if pending:
        if normalized:
            tail = normalized[-1]
            carried = collect_words(pending)
            merged = list(tail.get("words") or []) + carried
            text = normalized_text(merged) if merged else (
                str(tail.get("text", "")) + " " + collect_text(pending)
            ).strip()
            # 并完明显超长，就另起一条，时间用挂起词的真实时间
            if len(text) > max_chars and len(pending) >= 2:
                start = float(pending[0]["start"])
                end = max(float(item["end"]) for item in pending)
                end = max(end, start + MIN_CUE_SECONDS)
                normalized.append(
                    {
                        "start": round(start, 3),
                        "end": round(end, 3),
                        "text": collect_text(pending),
                        "words": carried,
                    }
                )
            else:
                normalized[-1] = {**tail, "words": merged, "text": text}
        else:
            # 整段全是超短词：合成一条，时间要覆盖全部，不能只留第一条的 0.05 秒
            carried = collect_words(pending)
            text = normalized_text(carried) if carried else collect_text(pending)
            if text:
                start = float(pending[0]["start"])
                end = max(float(item["end"]) for item in pending)
                end = max(end, start + MIN_CUE_SECONDS)
                normalized.append(
                    {
                        "start": round(start, 3),
                        "end": round(end, 3),
                        "text": text,
                        "words": carried,
                    }
                )

    return normalized


def group_span(group: list[dict[str, Any]]) -> float:
    return float(group[-1]["end"]) - float(group[0]["start"])


def merge_orphan_groups(
    cues: list[list[dict[str, Any]]],
) -> list[list[dict[str, Any]]]:
    """把"一行只有一个词"的碎条并回去。

    英文长句被字数上限硬切时，末尾常掉出 "tea." / "gates." 这种孤字；
    下一句的主语 "I" 也会被单独切成一行。这类单字条在画面上很刺眼。
    """
    merged: list[list[dict[str, Any]]] = []
    index = 0
    while index < len(cues):
        group = cues[index]
        if group and len(group) == 1 and group_span(group) < 1.2:
            next_gap = (
                float(cues[index + 1][0]["start"]) - float(group[-1]["end"])
                if index + 1 < len(cues)
                else 999.0
            )
            if next_gap < 1.5:
                # 和后一条几乎连着，多半是下一句的主语，往后并
                cues[index + 1] = group + cues[index + 1]
                index += 1
                continue
            if merged:
                # 后面隔得远，是上一句的尾巴，往前并
                merged[-1] = merged[-1] + group
                index += 1
                continue
        merged.append(group)
        index += 1
    return merged


def split_words(
    words: list[dict[str, Any]],
    max_duration: float,
    max_chars: int,
    language: str,
) -> list[list[dict[str, Any]]]:
    """把一串词按标点、停顿、时长、字数切成若干组（每组一条字幕）。"""
    if not words:
        return []

    cues: list[list[dict[str, Any]]] = []
    current: list[dict[str, Any]] = []

    if language == "ja":
        # 日文：靠助词和标点断句，助词后切比按字数切自然
        particles = ("は", "が", "を", "に", "で", "と", "へ", "も", "や", "ね", "よ", "な", "さ")
        for word in words:
            if not current:
                current.append(word)
                continue

            previous = current[-1]
            gap = float(word["start"]) - float(previous["end"])
            duration_before = float(previous["end"]) - float(current[0]["start"])

            if gap >= 0.35 and duration_before >= 0.8:
                cues.append(current)
                current = [word]
                continue

            current.append(word)
            duration = float(current[-1]["end"]) - float(current[0]["start"])
            text = normalized_text(current)

            if re.search(r"[。！？!?][\"']?$", text) and duration >= 0.8:
                cues.append(current)
                current = []
                continue
            if re.search(r"[、,][\"']?$", text) and duration >= 4.0:
                cues.append(current)
                current = []
                continue

            # 字数判定改成"追加后超了才切"，且切的时候不带上刚加的词
            if duration >= max_duration or len(text) > max_chars:
                split_at = None
                for candidate in range(len(current) - 2, 0, -1):
                    candidate_token = str(current[candidate].get("word", "")).strip()
                    if candidate_token.endswith(particles):
                        split_at = candidate
                        break
                if split_at is not None:
                    cues.append(current[: split_at + 1])
                    current = current[split_at + 1 :]
                elif len(text) > max_chars:
                    cues.append(current)
                    current = []

        if current:
            cues.append(current)
        return merge_orphan_groups(cues)

    for index, word in enumerate(words):
        if not current:
            current.append(word)
            continue

        previous = current[-1]
        gap = float(word["start"]) - float(previous["end"])
        text_with_word = normalized_text(current + [word])
        text_before = normalized_text(current)
        duration = float(word["end"]) - float(current[0]["start"])
        token = str(word.get("word", "")).strip()

        # 字数同时看"加进去之后"和"加之前"：
        # 加之前已经到上限就切，避免出现比 max_chars 多一个词的长条
        should_split = (
            gap >= 0.45
            or duration >= max_duration
            or len(text_with_word) > max_chars
            or len(text_before) >= max_chars
        )
        if not should_split and re.search(r"[.?!][\"']?$", text_before):
            # 句号后面紧跟小写词，说明这个句号是 chunk 边界误判出来的，
            # 句子其实还没完（"It was." + "time for supper" 本来是一句）
            next_token = str(word.get("word", "")).strip()
            if not next_token or not next_token[0].islower():
                should_split = True
        if not should_split and duration >= 4.5 and len(text_with_word) >= 28:
            if re.search(r"[,;:][\"']?$", text_before):
                should_split = True

        if should_split:
            # 断句点前如果孤零零挂着一个代词，它其实是下一句的主语，
            # 比如 "…in one of those carriages. I" / "wore a fur coat"，
            # 跟着切到下一句去，别让它挂在上一条尾巴上
            carried: list[dict[str, Any]] = []
            if len(current) > 1 and gap >= 0.45:
                tail_token = str(current[-1].get("word", "")).strip().strip(",.;:!?")
                if tail_token in {"I", "He", "She", "It", "They", "We", "You", "That", "This"}:
                    carried = [current.pop()]
            cues.append(current)
            current = carried + [word]
        else:
            current.append(word)

        if re.search(r"[.?!][\"']?$", token):
            lookahead_gap = (
                float(words[index + 1]["start"]) - float(word["end"])
                if index + 1 < len(words)
                else 999
            )
            if lookahead_gap >= 0.25:
                cues.append(current)
                current = []

    if current:
        cues.append(current)
    return merge_orphan_groups(cues)


def assign_region(word: dict[str, Any], regions: list[dict[str, Any]]) -> dict[str, Any]:
    """给一个词找它属于哪个 VAD 语音段。

    落在静音区里的孤立短词（Of / But 这类句首虚词），优先归后面那一段：
    它大概率是下一句的开头，只是 whisper 把时间标早了。
    """
    center = (float(word["start"]) + float(word["end"])) / 2.0
    for region in regions:
        if float(region["start"]) <= center <= float(region["end"]):
            return region

    previous = None
    following = None
    for region in regions:
        if float(region["end"]) <= center:
            previous = region
        elif following is None and float(region["start"]) >= center:
            following = region

    duration = float(word["end"]) - float(word["start"])
    if duration < VAD_ORPHAN_MAX_SECONDS and following is not None:
        if float(following["start"]) - center <= 3.0:
            return following
    if previous and following:
        gap_before = center - float(previous["end"])
        gap_after = float(following["start"]) - center
        return previous if gap_before <= gap_after else following
    return previous or following or regions[0]


def group_words_by_vad(
    words: list[dict[str, Any]], regions: list[dict[str, Any]]
) -> list[tuple[dict[str, Any], list[dict[str, Any]]]]:
    """按 VAD 语音段把词分组，每组内部再切句。

    这样每条字幕天然不会跨过静音间隙，是 A 方案（硬边界）的实现基础。
    """
    groups: dict[tuple[float, float], list[dict[str, Any]]] = {}
    for word in words:
        region = assign_region(word, regions)
        key = (round(float(region["start"]), 3), round(float(region["end"]), 3))
        groups.setdefault(key, []).append(word)

    return [
        (
            {"start": key[0], "end": key[1]},
            sorted(groups[key], key=lambda item: float(item["start"])),
        )
        for key in sorted(groups)
    ]


def clamp_words_to_region(
    words: list[dict[str, Any]], region: dict[str, Any]
) -> list[dict[str, Any]]:
    """把越出语音段的词，时间夹回段内。

    whisper 常把句首虚词标到前一秒的静音里（比如 But 标到 39.17，实际在 41.09 说）。
    不夹的话，它会单独占一条 0.12 秒的字幕；夹回段起点后，就能和后面那句话并在一起。
    """
    clamped: list[dict[str, Any]] = []
    for word in words:
        start = max(float(word["start"]), float(region["start"]))
        end = min(float(word["end"]), float(region["end"]))
        if end <= start:
            end = start + 0.01
        clamped.append({**word, "start": start, "end": end})
    return clamped


# 这些词单独落在一条字幕末尾，通常说明句子被边界切断了，要跟着下一句走
HANGING_WORDS = {
    "i", "he", "she", "it", "they", "we", "you", "that", "this", "there",
    "the", "a", "an", "of", "in", "on", "at", "to", "for", "with", "and", "or", "but",
    "my", "his", "her", "their", "our", "your", "its",
}


def migrate_across_groups(
    groups: list[tuple[dict[str, Any], list[dict[str, Any]]]]
) -> list[tuple[dict[str, Any], list[dict[str, Any]]]]:
    """在 VAD 语音段之间迁移被切碎的成分。

    VAD 硬边界能保证字幕不跨静音，但也会把一句话从中间劈开：
    前一段只剩 "It was." 或 "As the."，后一段从 "time for supper" / "automobile" 开始。
    这里把前段末尾没说完的部分挪到后段开头，让一条字幕装下完整的一句。
    """
    migrated: list[tuple[dict[str, Any], list[dict[str, Any]]]] = []
    for boundary, words in groups:
        if migrated and words:
            previous_boundary, previous_words = migrated[-1]
            if previous_words:
                gap = float(words[0]["start"]) - float(previous_words[-1]["end"])
                first_token = str(words[0].get("word", "")).strip()
                # 后段首词大写，说明本来就是新的一句，不要动
                if gap <= 0.6 and first_token and first_token[0].islower():
                    tail: list[dict[str, Any]] = []
                    for position in range(len(previous_words) - 1, -1, -1):
                        item = previous_words[position]
                        if position < len(previous_words) - 1 and re.search(
                            r"[.?!]['\"]?$", str(item.get("word", ""))
                        ):
                            break
                        tail.insert(0, item)
                    keep = len(previous_words) - len(tail)
                    move = 0
                    if 0 < len(tail) <= 4 and keep > 0:
                        move = len(tail)
                    else:
                        tail_token = str(previous_words[-1].get("word", "")).strip().strip(",.;:!?\"'")
                        if keep > 0 and tail_token.lower() in HANGING_WORDS:
                            move = 1
                    if move:
                        words = previous_words[keep:] + words
                        migrated[-1] = (previous_boundary, previous_words[:keep])
        migrated.append((boundary, words))
    return migrated


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("asr", type=Path)
    parser.add_argument("--vad", type=Path, help="vad.json；给了就用语音段做硬边界")
    parser.add_argument("--max-duration", type=float, default=6.5)
    parser.add_argument("--max-chars", type=int)
    parser.add_argument("--language", choices=["en", "ja", "zh", "yue", "ko", "auto"], default="en")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    data = json.loads(args.asr.read_text(encoding="utf-8"))

    # 先把所有词收起来：切句需要跨 segment 看，才能用同一个 VAD 段统一约束
    all_words: list[dict[str, Any]] = []
    orphan_cues: list[dict[str, Any]] = []
    for segment in data["segments"]:
        words = segment.get("words") or []
        if words:
            all_words.extend(words)
        elif str(segment.get("text", "")).strip():
            # 没有词级时间戳但有文字的段，原样保留；空文本的直接跳过
            orphan_cues.append(
                {
                    "start": round(float(segment["start"]), 3),
                    "end": round(float(segment["end"]), 3),
                    "text": str(segment["text"]).strip(),
                    "words": [],
                }
            )

    # 语言未知时按内容推断一次：中文不能套英文的 84 字上限，否则切出超长条
    language = args.language
    if language == "auto":
        sample = "".join(str(word.get("word", "")) for word in all_words[:300])
        language = "zh" if is_unspaced_script(sample) else "en"

    max_chars = args.max_chars or {
        "zh": 38,
        "yue": 38,
        "ja": 40,
        "ko": 44,
    }.get(language, 84)

    regions: list[dict[str, Any]] = []
    if args.vad and args.vad.exists():
        vad_data = json.loads(args.vad.read_text(encoding="utf-8"))
        regions = sorted(
            (vad_data.get("vad") or {}).get("speechRegions") or [],
            key=lambda item: float(item["start"]),
        )

    if regions:
        word_groups = group_words_by_vad(all_words, regions)
        # 硬边界会把一句话劈成两段，先把跨段的残句、悬挂成分挪到后段，再切句
        word_groups = migrate_across_groups(word_groups)
    else:
        word_groups = [
            (None, segment.get("words") or [])
            for segment in data["segments"]
            if segment.get("words")
        ]

    cues: list[dict[str, Any]] = []
    for boundary, group in word_groups:
        if boundary is not None:
            group = clamp_words_to_region(group, boundary)
        for word_group in split_words(group, args.max_duration, max_chars, language):
            text = normalized_text(word_group)
            if not text:
                continue
            start = float(word_group[0]["start"])
            end = float(word_group[-1]["end"])
            if boundary is not None:
                # 硬边界：字幕不许伸出所在语音段
                start = max(start, float(boundary["start"]))
                end = min(end, float(boundary["end"]))
                if end - start < MIN_CUE_SECONDS:
                    end = min(float(boundary["end"]), start + MIN_CUE_SECONDS)
            cues.append(
                {
                    "start": round(start, 3),
                    "end": round(end, 3),
                    "text": text,
                    "words": word_group,
                }
            )

    cues.extend(orphan_cues)
    cues = normalize_timeline(cues, max_chars)
    for cue in cues:
        # chunk 边界常被 ASR 误判成句末，留下 "It was. time for supper" 这种
        # 句号后面接小写词的写法。正常句末后面不会紧跟小写词，这里直接去掉句号，
        # 拼成 "It was time for supper"；改成逗号会多出一个不存在的停顿
        cue["text"] = re.sub(r"\.(\s+)(?=[a-z])", r"\1", str(cue.get("text", "")))
    for index, cue in enumerate(cues):
        cue["index"] = index

    output = {
        **{key: value for key, value in data.items() if key != "segments"},
        "rawSegmentCount": data.get("segmentCount", len(data.get("segments", []))),
        "segmentCount": len(cues),
        "vadConstrained": bool(regions),
        "segments": cues,
    }
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8")
    print(
        json.dumps(
            {
                "rawSegments": output["rawSegmentCount"],
                "subtitleCues": output["segmentCount"],
                "vadConstrained": output["vadConstrained"],
                "output": str(args.output),
            },
            ensure_ascii=False,
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
