"""提问和对话的答复上限:max_tokens、思考上限、等多久;问题分"普通"和"难"两档(2026-12-13,jet 定的)。

两端是同一套规则:手机上的 Kotlin 版本和这里读同一份测试例子(protocol/testdata/question-tiers.json),结果必须一样。
设计和理由在 docs/conversation-design.md 第 10.9 节;计时测试在 reports/Reply limit timing.md。

- **三条路**:手机上打字提问(typed)、网页提问(web,电脑的 /v1/ask)、说话的对话(conversation,只在手机上)。
  网页 = 手机打字的两倍;难 > 普通;对话思考最少(要快)。
- **分档**(is_hard):只看问题本身和这一轮给模型的材料,纯函数、不问模型。几个信号:问题长、一句里问了几件事、
  "总结 / 比较 / 分析 / 为什么"一类的词、问的时间超过一天、材料多。强信号有一个就算难;弱信号要两个。
- **收一收**(clamp):提示估计(每个字 1 个 token 再加 512)+ max_tokens + 1024 不超过模型的上下文长度
  (max_model_len,/v1/models 里读到的;读不到用 131072)。剩下的放不下"思考上限 + 2000"时,思考上限降到剩下的一半。
- **等多久**:按思考上限算,不按 max_tokens 算(65536 按 max_tokens 算要等 2215 秒,等于没有超时)。
  表里的数是计时测试定的;电脑上把思考上限调大了,时间跟着加长,但一次调用最多 MAX_CALL_S(900 秒);
  思考上限设成不带(off)时用表里的时间(提问在 LIVE 那一档排队,一个请求等半个多小时会把后面的全堵住)。
- **放不下**:模型服务回 400、报错里说了真的上下文长度(context_limit_in)→ 记住,按它收一收再问一次(notesworker.py)。
- 这里没有日志、不碰内容;只是数。
"""
from __future__ import annotations

import logging
import math
import os
import re
from dataclasses import dataclass, replace

log = logging.getLogger("aac.ask")

PATH_TYPED = "typed"                  # 手机上打字提问(手机自己问模型;手机设备来问电脑的 /v1/ask 也算这一路)
PATH_WEB = "web"                      # 网页提问(网页 web.py 经电脑的 /v1/ask 那一套)
PATH_CONVERSATION = "conversation"    # 说话的对话(只在手机上;电脑这边没有这一路,表里留着是为了两端对得上)
PATHS = (PATH_TYPED, PATH_WEB, PATH_CONVERSATION)
PATH_NAMES = {PATH_TYPED: "打字提问", PATH_WEB: "网页提问", PATH_CONVERSATION: "对话"}
NORMAL, HARD = "normal", "hard"


@dataclass(frozen=True)
class Limits:
    """一条路一档的上限。

    @param max_tokens 这次最多生成多少 token(含思考)
    @param thinking_budget 思考最多多少 token(请求里的 thinking_token_budget);None = 不带
    @param first_token_s 等第一个 token 最多多久(含模型服务上的排队;只有流式的手机用得上)
    @param call_s 一次调用最多多久
    @param question_s 一次提问(最多 5 轮调用)一共最多多久"""
    max_tokens: int
    thinking_budget: int | None
    first_token_s: int
    call_s: int
    question_s: int


# 计时测试(reports/Reply limit timing.md)定的数。改的时候手机那边一起改,测试例子(question-tiers.json 的 limits)也一起改
TABLE: dict[tuple[str, str], Limits] = {
    (PATH_TYPED, NORMAL): Limits(16384, 2000, 60, 180, 300),
    (PATH_TYPED, HARD): Limits(32768, 6000, 60, 300, 600),
    (PATH_WEB, NORMAL): Limits(32768, 4000, 60, 300, 600),
    (PATH_WEB, HARD): Limits(65536, 12000, 60, 480, 900),
    (PATH_CONVERSATION, NORMAL): Limits(8192, 500, 45, 90, 120),
    (PATH_CONVERSATION, HARD): Limits(16384, 1500, 45, 120, 180),
}

# ---- 收一收 ----
DEFAULT_MAX_MODEL_LEN = 131_072       # /v1/models 里读不到 max_model_len 时
PROMPT_OVERHEAD = 512                 # 提示估计:每个字 1 个 token(实测 0.70~0.76,偏保守)再加 512 给聊天模板
CLAMP_MARGIN = 1024                   # 提示估计 + max_tokens 之外再留的
MIN_MAX_TOKENS = 1024                 # max_tokens 最少这么多(再少也答不出什么;真放不下让模型服务回 400)
ANSWER_ROOM = 2000                    # 思考上限之外至少给答复留这么多,留不出就把思考上限降到剩下的一半
NO_BUDGET_ANSWER_ROOM = 4096          # 思考上限不起作用(模型服务不收或者不理)时:max_tokens 收到"思考上限 + 这么多"

# ---- 等多久 ----
SLOW_TOKENS_PER_S = 30                # 慢的时候每秒这么多 token(实测单独跑 180 多;几个请求一起跑时 30~60)
ANSWER_TOKENS = 1000                  # 一次答复大约多少 token(实测难题 800~1100)
MAX_CALL_S = 900                      # 按思考上限算出来的一次调用最多这么久(= 表里最长的一次提问,网页难档)

# ---- 分档 ----
LONG_UNITS = 60                       # 问题长度(汉字数 + 2 × 英文词数)到这么多:强信号
MEDIUM_UNITS = 30                     # 到这么多:弱信号
LATIN_WORD_WEIGHT = 2                 # 一个英文词顶两个汉字
BIG_CONTEXT_CHARS = 8000              # 这一轮给模型的材料到这么多字:强信号(实测 9k token 的材料就是难题)
WIDE_RANGE_DAYS = 7                   # 问的时间超过这么多天:强信号;2 到这么多天:弱信号
ENUM_COMMAS = 2                       # 顿号"、"到这么多个:算一句里问了几件事
QUESTION_MARKS = 2                    # 问号(半角 ? 和全角 U+FF1F)到这么多个:同上

# 中文的词:出现就算(子串)。英文的词:在词的开头出现才算(前面不是字母或数字),只把 A-Z 变小写
CUES_ZH = ("总结", "概括", "归纳", "汇总", "梳理", "回顾", "复盘", "比较", "对比", "区别", "异同", "分析", "评估",
           "计划", "规划", "列出", "所有", "全部", "每一", "为什么", "为何", "原因", "如何", "怎么样", "怎么变",
           "变化", "趋势", "进展", "建议")
CUES_EN = ("summar", "overview", "recap", "review", "compar", "contrast", "differen", "analy", "evaluat", "assess",
           "plan", "list all", "list every", "all the", "every", "why", "how did", "how do", "how does", "how has",
           "how have", "how should", "how come", "explain", "trend", "progress", "pros and cons", "suggest", "recommend")
MULTI_ZH = ("以及", "并且", "另外", "此外", "分别", "同时")
MULTI_EN = ("and also", "as well as", "in addition", "and what", "and who", "and when", "and where", "and why",
            "and how", "and which")

# 信号的名字和次序(测试例子里按这个次序写)
SIGNALS = ("long", "context", "wide_range", "medium", "multi", "cue", "range")
STRONG = ("long", "context", "wide_range")
WEAK_NEEDED = 2


def _cjk(o: int) -> bool:
    """汉字(含扩展 A、兼容)、日文假名、韩文音节。都在 BMP 里,手机按 UTF-16 一个一个看结果一样"""
    return (0x3400 <= o <= 0x4DBF or 0x4E00 <= o <= 0x9FFF or 0xF900 <= o <= 0xFAFF
            or 0x3040 <= o <= 0x30FF or 0xAC00 <= o <= 0xD7AF)


def _word_char(o: int) -> bool:
    """英文词里的字:ASCII 字母、数字,带附加符号的拉丁字母(À–ɏ,除了 × ÷)"""
    return (0x30 <= o <= 0x39 or 0x41 <= o <= 0x5A or 0x61 <= o <= 0x7A
            or (0xC0 <= o <= 0x24F and o not in (0xD7, 0xF7)))


def length_units(question: str) -> int:
    """问题有多长:汉字数 + 2 × 英文词数(连着的字母数字算一个词)。表情、标点、空格不算。"""
    cjk = words = 0
    in_word = False
    for ch in question:
        o = ord(ch)
        if _cjk(o):
            cjk += 1
        if _word_char(o):
            if not in_word:
                words += 1
            in_word = True
        else:
            in_word = False
    return cjk + LATIN_WORD_WEIGHT * words


def _ascii_lower(s: str) -> str:
    return "".join(chr(ord(c) + 32) if "A" <= c <= "Z" else c for c in s)


def _has_en(text: str, cue: str) -> bool:
    """cue 在 text 里某个词的开头出现(前面是开头,或者不是 ASCII 字母数字)"""
    i = text.find(cue)
    while i >= 0:
        if i == 0 or not ("a" <= text[i - 1] <= "z" or "0" <= text[i - 1] <= "9"):
            return True
        i = text.find(cue, i + 1)
    return False


def signals(question: str, context_chars: int = 0, range_days: int | None = None) -> list[str]:
    """这个问题有哪些信号(按 SIGNALS 的次序)。

    @param context_chars 这一轮给模型的材料有多少字(不含系统提示和问题本身);不知道写 0
    @param range_days 问题里的时间算出来一共几天(含头尾);没有时间说法写 None"""
    q = question or ""
    low = _ascii_lower(q)
    units = length_units(q)
    out = set()
    if units >= LONG_UNITS:
        out.add("long")
    elif units >= MEDIUM_UNITS:
        out.add("medium")
    if context_chars >= BIG_CONTEXT_CHARS:
        out.add("context")
    if range_days is not None:
        if range_days > WIDE_RANGE_DAYS:
            out.add("wide_range")
        elif range_days >= 2:
            out.add("range")
    if (q.count("?") + q.count("\uff1f") >= QUESTION_MARKS or q.count("、") >= ENUM_COMMAS
            or any(c in q for c in MULTI_ZH) or any(_has_en(low, c) for c in MULTI_EN)):
        out.add("multi")
    if any(c in q for c in CUES_ZH) or any(_has_en(low, c) for c in CUES_EN):
        out.add("cue")
    return [s for s in SIGNALS if s in out]


def is_hard(question: str, context_chars: int = 0, range_days: int | None = None) -> bool:
    """难不难:强信号有一个,或者弱信号有两个"""
    sig = signals(question, context_chars, range_days)
    return any(s in STRONG for s in sig) or len(sig) >= WEAK_NEEDED


def tier(hard: bool) -> str:
    return HARD if hard else NORMAL


# ---- 收一收 ----

def estimate_prompt_tokens(prompt_chars: int) -> int:
    return max(0, prompt_chars) + PROMPT_OVERHEAD


_CONTEXT_IN_ERROR = (
    re.compile(r"maximum context length is (\d{3,9})"),          # vLLM、OpenAI 一类:提示 + max_tokens 放不下
    re.compile(r"max_model_len=(?:[a-z_]+=)?(\d{3,9})"),         # vLLM:max_tokens 本身就比上下文长度大
    re.compile(r'"n_ctx"\s*:\s*(\d{3,9})'),                      # llama.cpp 的 exceed_context_size_error
)


def context_limit_in(error_body: str) -> int | None:
    """模型服务回 400 说"放不下"时,报错正文里的上下文长度;没有返回 None。只取这个数,报错的正文不留、不记。

    jet 的 vLLM 实际回的(2026-12-14 试过,编的提示):提示 + max_tokens 太多时
    "This model's maximum context length is 131072 tokens. However, you requested …";
    max_tokens 本身就太大时 "max_tokens=… cannot be greater than max_model_len=max_total_tokens=131072"。"""
    for rx in _CONTEXT_IN_ERROR:
        m = rx.search(error_body or "")
        if m:
            v = int(m.group(1))
            if v > 0:
                return v
    return None


def clamp(max_tokens: int, budget: int | None, prompt_chars: int, max_model_len: int | None = None) -> tuple[int, int | None]:
    """按模型的上下文长度收一下:返回(max_tokens, 思考上限)。

    max_tokens = min(档位值, max_model_len − 提示估计 − 1024),不少于 1024;
    剩下的不到"思考上限 + 2000"时,思考上限降到 max_tokens 的一半。"""
    mml = max_model_len if isinstance(max_model_len, int) and not isinstance(max_model_len, bool) and max_model_len > 0 \
        else DEFAULT_MAX_MODEL_LEN
    room = mml - estimate_prompt_tokens(prompt_chars) - CLAMP_MARGIN
    mt = max(MIN_MAX_TOKENS, min(max_tokens, room))
    if budget is not None and mt < budget + ANSWER_ROOM:
        budget = max(1, mt // 2)
    return mt, budget


# ---- 等多久 ----

def scaled_call_s(budget: int | None) -> int:
    """按思考上限算一次调用要等多久:(思考上限 + 一次答复)÷ 每秒 30 个再加 30 秒,最多 MAX_CALL_S。
    表里的数都不小于这个;电脑上把思考上限调大了才用得上。
    不带思考上限(None)返回 0,就是用表里的时间:不按 max_tokens 算(65536 按每秒 30 个要 2000 多秒,
    提问在 LIVE 那一档排队,这么久会把写笔记和别的提问全堵住)。"""
    if budget is None:
        return 0
    return min(MAX_CALL_S, math.ceil((budget + ANSWER_TOKENS) / SLOW_TOKENS_PER_S) + 30)


def _with_times(base: Limits, max_tokens: int, budget: int | None) -> Limits:
    call_s = max(base.call_s, scaled_call_s(budget))
    return replace(base, max_tokens=max_tokens, thinking_budget=budget, call_s=call_s,
                   question_s=max(base.question_s, call_s))


def _env_int(env, name: str, default: int | None, lo: int, hi: int, off_ok: bool = False) -> int | None:
    """读一个整数设置:没设用默认;off_ok 时 0 / off / no / false / none 表示不带(None);写错了用默认并记一行。"""
    raw = (env.get(name) or "").strip().lower()
    if not raw:
        return default
    if off_ok and raw in ("0", "off", "no", "false", "none"):
        return None
    try:
        v = int(raw)
    except ValueError:
        v = None
    if v is None or not lo <= v <= hi:
        log.warning("提问:%s 不是 %d 到 %d 之间的整数,用默认值 %s", name, lo, hi, default)
        return default
    return v


def pc_table(env=None) -> dict[tuple[str, str], Limits]:
    """电脑上用的表。网页那两档可以用环境变量改;手机设备来问 /v1/ask(打字那一路)永远是网页的一半;对话照表。

    AAC_COMPANION_ASK_MAX_TOKENS、AAC_COMPANION_ASK_THINKING_BUDGET(普通档),
    AAC_COMPANION_ASK_HARD_MAX_TOKENS、AAC_COMPANION_ASK_HARD_THINKING_BUDGET(难档);思考上限写 0 / off = 不带。"""
    env = os.environ if env is None else env
    wn, wh = TABLE[(PATH_WEB, NORMAL)], TABLE[(PATH_WEB, HARD)]
    mt_n = _env_int(env, "AAC_COMPANION_ASK_MAX_TOKENS", wn.max_tokens, 2048, 262_144)
    b_n = _env_int(env, "AAC_COMPANION_ASK_THINKING_BUDGET", wn.thinking_budget, 1, 262_144, off_ok=True)
    mt_h = _env_int(env, "AAC_COMPANION_ASK_HARD_MAX_TOKENS", wh.max_tokens, 2048, 262_144)
    b_h = _env_int(env, "AAC_COMPANION_ASK_HARD_THINKING_BUDGET", wh.thinking_budget, 1, 262_144, off_ok=True)
    if mt_h < mt_n:
        log.warning("提问:难档的 max_tokens(%d)比普通档(%d)小,用普通档的", mt_h, mt_n)
        mt_h = mt_n
    if b_n is not None and b_h is not None and b_h < b_n:
        log.warning("提问:难档的思考上限(%d)比普通档(%d)小,用普通档的", b_h, b_n)
        b_h = b_n
    half = lambda b: None if b is None else max(1, b // 2)  # noqa: E731
    out = dict(TABLE)
    out[(PATH_WEB, NORMAL)] = _with_times(wn, mt_n, b_n)
    out[(PATH_WEB, HARD)] = _with_times(wh, mt_h, b_h)
    out[(PATH_TYPED, NORMAL)] = _with_times(TABLE[(PATH_TYPED, NORMAL)], mt_n // 2, half(b_n))
    out[(PATH_TYPED, HARD)] = _with_times(TABLE[(PATH_TYPED, HARD)], mt_h // 2, half(b_h))
    return out
