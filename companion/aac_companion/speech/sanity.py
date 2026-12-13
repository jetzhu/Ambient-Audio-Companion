"""写进归档以前看一眼重转的结果像不像话(docs/speech-service-design.md 8.4;计划 B.4、C13;padding study 第 5 节第 6 条)。

每一句一查;哪一条中了就**留手机的字**(这一句不写),算进这个引擎的"可疑"数。只比数(字数、词数、长度),不看意思。
手机的字只在这个进程里拿来数数,不进日志、不出这台电脑。

- `too_fast`:每秒多于 12 个汉字,或者多于 6 个拉丁词;
- `repeat`:4 个汉字(或 4 个词)的一截连着重复 5 次以上;
- `empty`:这一段 ≥ 2 秒、手机有 ≥ 6 个(汉字 + 词),新的是空的;
- `collapse`:这一段 ≥ 4 秒、手机有 ≥ 10 个,新的不到手机的 35 %(Qwen 1.7B 丢掉一种语言那种);
- `collapse_short`:这一段 ≥ 1.5 秒、手机有 ≥ 8 个字符(汉字、拉丁字母、数字),新的只有 ≤ 4 个(FireRed 在听不清的远场
  轻声上常回一串固定的三个字母;研究里 29 个 ≤ 4 字符的输出有 24 个是同一串);
- `en_runon`:以拉丁字母为主的一句,手机有 ≥ 4 个词,新的词数不到手机的 60 %(FireRed 把英文词连在一起:"ANDSO MY…")。
"""
from __future__ import annotations

import re

from ..engine import _cjk

MAX_CJK_PER_S = 12.0
MAX_WORDS_PER_S = 6.0
REPEAT_N = 4
REPEAT_TIMES = 5
EMPTY_MIN_S, EMPTY_PHONE_UNITS = 2.0, 6
COLLAPSE_MIN_S, COLLAPSE_PHONE_UNITS, COLLAPSE_SHARE = 4.0, 10, 0.35
SHORT_MIN_S, SHORT_PHONE_CHARS, SHORT_MAX_CHARS = 1.5, 8, 4
RUNON_PHONE_WORDS, RUNON_SHARE, LATIN_DOMINANT = 4, 0.60, 0.5

_WORD = re.compile(r"[A-Za-z0-9']+")


def counts(text: str | None) -> dict:
    """{cjk: 汉字数, words: 拉丁词数, letters: 拉丁字母和数字, units: 汉字 + 词, chars: 汉字 + 字母 + 数字}。"""
    t = text or ""
    cjk = sum(1 for ch in t if _cjk(ch) and ch.isalnum())
    words = _WORD.findall(t)
    letters = sum(len(w) - w.count("'") for w in words)
    return {"cjk": cjk, "words": len(words), "letters": letters, "units": cjk + len(words), "chars": cjk + letters}


def latin_dominant(text: str | None) -> bool:
    c = counts(text)
    return c["chars"] > 0 and c["letters"] / c["chars"] > LATIN_DOMINANT


def _tokens(text: str) -> list[str]:
    out = []
    for m in re.finditer(r"[A-Za-z0-9']+|\S", text):
        tok = m.group(0)
        if _WORD.fullmatch(tok) or _cjk(tok[0]):
            out.append(tok.lower())
    return out


def _repeats(text: str) -> bool:
    toks = _tokens(text)
    n = REPEAT_N
    if len(toks) < n * REPEAT_TIMES:
        return False
    for start in range(n):                          # 每个起点,按 n 个一截比相邻的
        run = 1
        prev = None
        for i in range(start, len(toks) - n + 1, n):
            g = tuple(toks[i:i + n])
            if g == prev:
                run += 1
                if run >= REPEAT_TIMES:
                    return True
            else:
                run = 1
            prev = g
    return False


def check(new_text: str | None, phone_text: str | None, item_s: float) -> str | None:
    """None = 可以写;不然是原因的代码(只有代码)。"""
    new, ph = counts(new_text), counts(phone_text)
    secs = max(0.5, float(item_s))
    if new["cjk"] / secs > MAX_CJK_PER_S or new["words"] / secs > MAX_WORDS_PER_S:
        return "too_fast"
    if new_text and _repeats(new_text):
        return "repeat"
    if new["units"] == 0:
        if item_s >= EMPTY_MIN_S and ph["units"] >= EMPTY_PHONE_UNITS:
            return "empty"
        return None
    if item_s >= COLLAPSE_MIN_S and ph["units"] >= COLLAPSE_PHONE_UNITS and new["units"] < COLLAPSE_SHARE * ph["units"]:
        return "collapse"
    if item_s >= SHORT_MIN_S and ph["chars"] >= SHORT_PHONE_CHARS and new["chars"] <= SHORT_MAX_CHARS:
        return "collapse_short"
    if latin_dominant(phone_text) and ph["words"] >= RUNON_PHONE_WORDS and new["words"] < RUNON_SHARE * ph["words"]:
        return "en_runon"
    return None
