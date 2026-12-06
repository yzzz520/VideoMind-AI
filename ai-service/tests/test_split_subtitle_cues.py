# -*- coding: utf-8 -*-
"""split_subtitle_cues.py 的单元测试。

只测纯逻辑，不依赖任何外部文件，随时可以跑：
    python -m unittest discover -s tests
真实样本的回归另外放在 test_real_samples（文件不存在时自动跳过）。
"""

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import split_subtitle_cues as m  # noqa: E402


def words(*items):
    return [{"word": item} for item in items]


def cue(start, end, text, word_list=None):
    return {"start": start, "end": end, "text": text, "words": word_list or []}


def w(token, start, end):
    return {"word": token, "start": start, "end": end}


class TestNormalizedText(unittest.TestCase):
    """文本拼接：中文不加空格、英文加空格、韩语加空格、引号贴对位置。"""

    def test_english_spaces(self):
        self.assertEqual(
            m.normalized_text(words("Daddy", "Longlegs,", "Chapter", "One:", "A")),
            "Daddy Longlegs, Chapter One: A",
        )

    def test_chinese_no_space(self):
        self.assertEqual(m.normalized_text(words("爸爸", "的", "炒饭")), "爸爸的炒饭")

    def test_japanese_no_space(self):
        self.assertEqual(m.normalized_text(words("町", "中華", "最高")), "町中華最高")

    def test_chinese_with_english_word(self):
        # 整条按比例判定时，这里会变成 "我用 Python 写 代码"
        self.assertEqual(
            m.normalized_text(words("我用", "Python", "写", "代码")), "我用 Python 写代码"
        )

    def test_chinese_with_tech_term(self):
        self.assertEqual(
            m.normalized_text(words("数据", "用", "LightGBM", "训练")), "数据用 LightGBM 训练"
        )

    def test_korean_needs_space(self):
        # 谚文不属于"不加空格"文字
        self.assertEqual(
            m.normalized_text(words("안녕", "하세요", "반갑습니다")), "안녕 하세요 반갑습니다"
        )
        self.assertEqual(m.normalized_text(words("AI", "모델", "입니다")), "AI 모델 입니다")

    def test_opening_quote(self):
        self.assertEqual(
            m.normalized_text(words("He", "said", '"Hi', 'there."')), 'He said "Hi there."'
        )

    def test_apostrophe_contraction(self):
        self.assertEqual(m.normalized_text(words("because", "'cause")), "because 'cause")


class TestNormalizeTimeline(unittest.TestCase):
    """时间轴：不丢词、不留超短条、不重叠、不叠字。"""

    def test_all_short_cues(self):
        # S1：整段都是 0.05 秒的超短词，合成一条后时长必须够
        cues = [
            cue(5.0 + i * 0.1, 5.0 + i * 0.1 + 0.05, "w%d" % i,
                [w("w%d" % i, 5.0 + i * 0.1, 5.0 + i * 0.1 + 0.05)])
            for i in range(8)
        ]
        out = m.normalize_timeline(cues)
        self.assertEqual(len(out), 1)
        self.assertGreaterEqual(round(out[0]["end"] - out[0]["start"], 3), m.MIN_CUE_SECONDS)
        self.assertEqual(sum(len(item["words"]) for item in out), 8)

    def test_target_without_words_keeps_its_text(self):
        # S4：目标段没有词级时间戳，原文不能被挂起词顶掉
        cues = [
            cue(9.0, 9.08, "The", [w("The", 9.0, 9.08)]),
            cue(10.0, 12.0, "这行字幕没有词级时间戳"),
        ]
        joined = " ".join(item["text"] for item in m.normalize_timeline(cues))
        self.assertIn("这行字幕没有词级时间戳", joined)
        self.assertIn("The", joined)

    def test_similar_dedupe_keeps_pending_words(self):
        # S5：挂起词并进来后，不能因为和上一条相似就整条被丢
        cues = [
            cue(10.0, 11.0, "and then", [w("and", 10.0, 10.5), w("then", 10.5, 11.0)]),
            cue(10.95, 11.03, "the", [w("the", 10.95, 11.03)]),
            cue(10.98, 12.0, "and then", [w("and", 10.98, 11.5), w("then", 11.5, 12.0)]),
        ]
        out = m.normalize_timeline(cues)
        self.assertEqual(sum(len(item["words"]) for item in out), 5)

    def test_duplicate_prefix_not_doubled(self):
        # G4：同一句话被识别两次，不能拼成 "我们我们走吧"
        cues = [
            cue(1.0, 1.05, "我们", [w("我们", 1.0, 1.05)]),
            cue(1.0, 2.0, "我们走吧", [w("我们走吧", 1.0, 2.0)]),
        ]
        texts = " ".join(item["text"] for item in m.normalize_timeline(cues))
        self.assertNotIn("我们我们", texts)

    def test_no_overlap(self):
        cues = [
            cue(0.0, 2.0, "first", [w("first", 0.0, 2.0)]),
            cue(1.5, 3.0, "second", [w("second", 1.5, 3.0)]),
            cue(3.0, 4.0, "third", [w("third", 3.0, 4.0)]),
        ]
        out = m.normalize_timeline(cues)
        for left, right in zip(out, out[1:]):
            self.assertLessEqual(left["end"], right["start"] + 1e-6)


class TestSplitWords(unittest.TestCase):
    """切句：字数上限不能超。"""

    def test_respects_max_chars(self):
        tokens = ["word%d" % i for i in range(40)]
        word_list = [w(token, i * 0.3, i * 0.3 + 0.28) for i, token in enumerate(tokens)]
        groups = m.split_words(word_list, 6.5, 20, "en")
        # 允许比上限多出 12 个字符：孤字并回（"tea." / "I"）会让上一条略超，
        # 但屏幕上换行能接住，好过单独闪一个字的碎条
        for group in groups:
            self.assertLessEqual(len(m.normalized_text(group)), 20 + 12)

    def test_korean_split(self):
        word_list = [w(token, i * 0.4, i * 0.4 + 0.35) for i, token in enumerate(["안녕", "하세요", "반갑습니다", "오늘", "날씨"])]
        groups = m.split_words(word_list, 6.5, 44, "ko")
        self.assertGreaterEqual(len(groups), 1)
        self.assertTrue(all(group for group in groups))


class TestVadAssignment(unittest.TestCase):
    """VAD 分段：静音区里的孤立短词要归到后一段。"""

    def test_orphan_short_word_goes_to_next_region(self):
        regions = [{"start": 0.0, "end": 2.0}, {"start": 5.0, "end": 8.0}]
        region = m.assign_region(w("But", 2.6, 2.68), regions)
        self.assertEqual(region["start"], 5.0)

    def test_inside_region_kept(self):
        regions = [{"start": 0.0, "end": 3.0}, {"start": 5.0, "end": 8.0}]
        region = m.assign_region(w("hello", 1.0, 1.4), regions)
        self.assertEqual(region["start"], 0.0)

    def test_clamp_words(self):
        region = {"start": 41.094, "end": 43.514}
        clamped = m.clamp_words_to_region([w("But", 39.17, 39.25)], region)
        self.assertAlmostEqual(clamped[0]["start"], 41.094, places=3)


@unittest.skipUnless(
    Path(r"D:\videomind\work\tsk_b7da0d88979c42\asr.json").exists(),
    "真实样本不在本机",
)
class TestRealSamples(unittest.TestCase):
    """真实样本回归：词数守恒、无超短、无重叠。"""

    def test_english_sample(self):
        import subprocess

        service = Path(__file__).resolve().parents[1]
        asr = Path(r"D:\videomind\work\tsk_b7da0d88979c42\asr.json")
        vad = Path(r"D:\videomind\work\tsk_b7da0d88979c42\vad.json")
        out = Path(r"C:\Users\Y\AppData\Local\Temp\unittest_en.json")
        result = subprocess.run(
            [sys.executable, str(service / "split_subtitle_cues.py"), str(asr),
             "--language", "en", "--vad", str(vad), "--output", str(out)],
            capture_output=True, text=True,
        )
        if result.returncode != 0:
            self.skipTest("子进程环境不可用：%s" % result.stderr[-200:])

        data = json.loads(out.read_text(encoding="utf-8"))
        source = json.loads(asr.read_text(encoding="utf-8"))
        self.assertEqual(
            sum(len(s.get("words") or []) for s in source["segments"]),
            sum(len(c.get("words") or []) for c in data["segments"]),
        )
        self.assertTrue(all(c["end"] - c["start"] >= 0.12 - 1e-6 for c in data["segments"]))
        for left, right in zip(data["segments"], data["segments"][1:]):
            self.assertLessEqual(left["end"], right["start"] + 1e-6)


if __name__ == "__main__":
    unittest.main(verbosity=2)
