"""问题里的时间说法 → 具体的日期范围(QA-1)。和手机端 ask/TimeResolver.kt 是同一套规则,测试用的也是同一组例子。

- "今天"按一天从凌晨 4 点开始算(archive.DAY_START_HOUR),所以凌晨 2 点问"今天"指的还是前一天。
- 一周从周一开始。单说"周二" = 最近的一个周二(今天是周二就是今天);"上周二" = 上一周里的周二。
- 单说"三月" = 今年三月;今年三月还没到就是去年三月。"3 月 5 日"同理。
- 说的是将来的(明天、下周)不算:记录里不会有将来的事。

改规则时两边一起改。
"""
from __future__ import annotations

import re
from dataclasses import dataclass, replace
from datetime import date, datetime, timedelta, timezone
from zoneinfo import ZoneInfo

from .archive import DAY_START_HOUR


@dataclass(frozen=True)
class Span:
    phrase: str
    start: date          # 含
    end: date            # 含


def today(now_ms: int, tz: str) -> date:
    t = datetime.fromtimestamp(now_ms / 1000, ZoneInfo(tz))
    return (t - timedelta(hours=DAY_START_HOUR)).date()


def to_millis(start: date, end: date, tz: str) -> tuple[int, int]:
    """[start]..[end] 这几天在 [tz] 里的绝对时间范围 [起, 止)。"""
    z = ZoneInfo(tz)
    a = datetime(start.year, start.month, start.day, DAY_START_HOUR, tzinfo=z)
    e = end + timedelta(days=1)
    b = datetime(e.year, e.month, e.day, DAY_START_HOUR, tzinfo=z)
    return int(a.astimezone(timezone.utc).timestamp() * 1000), int(b.astimezone(timezone.utc).timestamp() * 1000)


def union(spans: list[Span]) -> tuple[date, date] | None:
    return (min(s.start for s in spans), max(s.end for s in spans)) if spans else None


def cn_weekday(d: date) -> str:
    return "周" + "一二三四五六日"[d.weekday()]


def en_weekday(d: date) -> str:
    return ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[d.weekday()]


# ------------------------------------------------------------------ 日期小工具

def _week_start(d: date) -> date:
    return d - timedelta(days=d.weekday())


def _prev_or_same(d: date, dow: int) -> date:
    return d - timedelta(days=(d.weekday() - dow) % 7)


def _next_or_same(d: date, dow: int) -> date:
    return d + timedelta(days=(dow - d.weekday()) % 7)


def _month_end(y: int, m: int) -> date:
    return (date(y + (m == 12), m % 12 + 1, 1)) - timedelta(days=1)


def _add_months(d: date, n: int) -> date:
    """加减月份;那个月没有这一天就取月底(和 java.time 一样)。"""
    k = d.year * 12 + d.month - 1 + n
    y, m = divmod(k, 12)
    return date(y, m + 1, min(d.day, _month_end(y, m + 1).day))


def _month(y: int, m: int) -> tuple[date, date]:
    return date(y, m, 1), _month_end(y, m)


def _past_month(t: date, m: int) -> tuple[int, int] | None:
    if not 1 <= m <= 12:
        return None
    return (t.year, m) if (t.year, m) <= (t.year, t.month) else (t.year - 1, m)


def _past_date(t: date, m: int, d: int, y: int | None = None) -> date | None:
    if not (1 <= m <= 12 and 1 <= d <= 31):
        return None
    try:
        r = date(y or t.year, m, d)
    except ValueError:
        return None
    if y is None and r > t:
        try:
            return date(t.year - 1, m, d)
        except ValueError:
            return None
    return r


_CN_DIGITS = {"零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}


def cn_number(s: str) -> int | None:
    """"三" → 3,"十二" → 12,"二十五" → 25,"12" → 12。认不出返回 None。"""
    if s.isdigit() and s.isascii():
        return int(s)
    if not s:
        return None
    ten = s.find("十")
    if ten < 0:
        return _CN_DIGITS.get(s) if len(s) == 1 else None
    tens = 1 if ten == 0 else _CN_DIGITS.get(s[0])
    if tens is None:
        return None
    ones = 0 if ten == len(s) - 1 else _CN_DIGITS.get(s[ten + 1])
    if ones is None or len(s) > ten + 2:
        return None
    return tens * 10 + ones


def _cn_dow(c: str) -> int | None:
    return {"一": 0, "1": 0, "二": 1, "2": 1, "三": 2, "3": 2, "四": 3, "4": 3, "五": 4, "5": 4,
            "六": 5, "6": 5, "日": 6, "天": 6, "7": 6}.get(c)


_EN_DOW = {"monday": 0, "tuesday": 1, "wednesday": 2, "thursday": 3, "friday": 4, "saturday": 5, "sunday": 6,
           # 只收不会和普通英文词撞上的缩写(不收 sun / sat / wed / mon)
           "tue": 1, "tues": 1, "thu": 3, "thur": 3, "thurs": 3, "fri": 4}
_EN_DOW_RE = "monday|tuesday|wednesday|thursday|friday|saturday|sunday|tues?|thur?s?|fri"
_EN_MONTHS = ["january", "february", "march", "april", "may", "june", "july", "august",
              "september", "october", "november", "december"]
_EN_MONTH_RE = ("january|february|march|april|may|june|july|august|september|october|november|december|"
                "jan|feb|mar|apr|jun|jul|aug|sept?|oct|nov|dec")
_EN_NUM = {"one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7, "eight": 8, "nine": 9,
           "ten": 10, "a": 1, "a couple of": 2, "a few": 3}
_EN_NUM_RE = r"\d{1,3}|one|two|three|four|five|six|seven|eight|nine|ten|a couple of|a few"
_CN_NUM = "[零〇一二两三四五六七八九十0-9]{1,4}"
_CN_DOW = "[一二三四五六日天1-7]"


def _en_month(s: str) -> int | None:
    lo = s.lower()
    for i, m in enumerate(_EN_MONTHS):
        if m == lo or (len(lo) >= 3 and m.startswith(lo)):
            return i + 1
    return None


def _en_number(s: str) -> int | None:
    return int(s) if s.isdigit() else _EN_NUM.get(s.lower())


def _g(m: re.Match, i: int) -> str:
    return m.group(i) or ""


def _one(d: date) -> tuple[date, date]:
    return d, d


def _last_month(t: date) -> tuple[date, date]:
    p = _add_months(t.replace(day=1), -1)
    return _month(p.year, p.month)


def _weeks_ago(t: date, n: int) -> tuple[date, date]:
    s = _week_start(t) - timedelta(weeks=n)
    return s, s + timedelta(days=6)


# 每条规则:(正则, 函数(match, today) → (起, 止) 或 None)
def _r_cn_week_day(m, t):
    dow = _cn_dow(_g(m, 4))
    if dow is None:
        return None
    pre = _g(m, 1)
    if pre == "上上":
        return _one(_next_or_same(_week_start(t) - timedelta(weeks=2), dow))
    if pre == "上":
        return _one(_next_or_same(_week_start(t) - timedelta(weeks=1), dow))
    if pre in ("这", "本"):
        return _one(_next_or_same(_week_start(t), dow))
    return _one(_prev_or_same(t, dow))


def _r_cn_recent_days(m, t):
    n = cn_number(_g(m, 2))
    return (t - timedelta(days=n - 1), t) if n and 1 <= n <= 3660 else None


def _r_cn_recent_weeks(m, t):
    n = 1 if not _g(m, 2) else cn_number(_g(m, 2))
    return None if n is None else (t - timedelta(days=7 * n - 1), t)


def _r_cn_recent_months(m, t):
    n = 1 if not _g(m, 2) else cn_number(_g(m, 2))
    return None if n is None else (_add_months(t, -n) + timedelta(days=1), t)


def _r_cn_full_date(m, t):
    y = int(_g(m, 2)) if _g(m, 2) else None
    mo, d = cn_number(_g(m, 3)), cn_number(_g(m, 4))
    if mo is None or d is None:
        return None
    r = _past_date(t, mo, d, y)
    return _one(r) if r else None


def _r_cn_month(m, t):
    mo = cn_number(_g(m, 4))
    if mo is None:
        return None
    y = int(_g(m, 3)) if _g(m, 3) else None
    if y is not None:
        if not 1 <= mo <= 12:
            return None
        ym = (y, mo)
    else:
        ym = _past_month(t, mo)
        if ym is None:
            return None
    # "三月以来" / "从三月开始" = 三月一日到今天
    if _g(m, 1) or _g(m, 6):
        return date(ym[0], ym[1], 1), t
    return _month(*ym)


def _r_cn_day_of_month(m, t):
    d = cn_number(_g(m, 1).rstrip("号日").strip())
    if d is None or not 1 <= d <= 31:
        return None
    try:
        this_month = t.replace(day=d)
    except ValueError:
        this_month = None
    if this_month is not None and this_month <= t:
        return _one(this_month)
    prev = _add_months(t.replace(day=1), -1)
    try:
        return _one(prev.replace(day=d))
    except ValueError:
        return None


def _r_en_last_n(unit_days: int):
    def f(m, t):
        raw = _g(m, 1) or (_g(m, 2) if m.re.groups >= 2 else "")
        n = 1 if not raw else _en_number(raw)
        return None if n is None else (t - timedelta(days=unit_days * n - 1), t)
    return f


def _r_en_last_months(m, t):
    n = 1 if not _g(m, 1) else _en_number(_g(m, 1))
    return None if n is None else (_add_months(t, -n) + timedelta(days=1), t)


def _r_en_dow(m, t):
    dow = _EN_DOW.get(_g(m, 2).lower())
    if dow is None:
        return None
    pre = _g(m, 1).lower()
    if pre == "last":
        return _one(_prev_or_same(t - timedelta(days=1), dow))     # 不含今天
    if pre == "this":
        return _one(_next_or_same(_week_start(t), dow))
    return _one(_prev_or_same(t, dow))


def _r_en_iso(m, t):
    r = _past_date(t, int(_g(m, 2)), int(_g(m, 3)), int(_g(m, 1)))
    return _one(r) if r else None


def _r_en_month_day(m, t):
    mo = _en_month(_g(m, 1))
    if mo is None:
        return None
    r = _past_date(t, mo, int(_g(m, 2)), int(_g(m, 5)) if _g(m, 5) else None)
    return _one(r) if r else None


def _r_en_day_month(m, t):
    mo = _en_month(_g(m, 4))
    if mo is None:
        return None
    r = _past_date(t, mo, int(_g(m, 1)))
    return _one(r) if r else None


def _r_en_in_month(m, t):
    mo = _en_month(_g(m, 2))
    if mo is None:
        return None
    y = int(_g(m, 4)) if _g(m, 4) else None
    ym = (y, mo) if y is not None else _past_month(t, mo)
    if ym is None:
        return None
    # "since March" = 三月一日到今天;"in March" = 整个三月
    if _g(m, 1).lower() in ("since", "from"):
        return date(ym[0], ym[1], 1), t
    return _month(*ym)


_I = re.IGNORECASE
_RULES: list[tuple[re.Pattern, object]] = [
    # ---------------- 中文
    (re.compile("今天|今日|今儿"), lambda m, t: _one(t)),
    (re.compile("大前天"), lambda m, t: _one(t - timedelta(days=3))),
    (re.compile("(?<!大)前天"), lambda m, t: _one(t - timedelta(days=2))),
    (re.compile("昨天|昨日|昨儿|昨晚"), lambda m, t: _one(t - timedelta(days=1))),
    (re.compile("今晚|今早|今天早上|今天上午|今天下午|今天晚上"), lambda m, t: _one(t)),
    (re.compile(f"(这|本|这个)(周|星期|礼拜)(?!{_CN_DOW})"), lambda m, t: (_week_start(t), t)),
    (re.compile(f"上上(个)?(周|星期|礼拜)(?!{_CN_DOW})"), lambda m, t: _weeks_ago(t, 2)),
    (re.compile(f"(?<!上)上(个)?(周|星期|礼拜)(?!{_CN_DOW})"), lambda m, t: _weeks_ago(t, 1)),
    (re.compile(f"(上上|上|这|本)?(个)?(周|星期|礼拜)({_CN_DOW})"), _r_cn_week_day),
    (re.compile("(这|本)(个)?月"), lambda m, t: (t.replace(day=1), t)),
    (re.compile("上(个)?月(?![0-9零一二两三四五六七八九十]{1,3}[日号])"),
     lambda m, t: _last_month(t)),
    (re.compile("今年"), lambda m, t: (date(t.year, 1, 1), t)),
    (re.compile("去年"), lambda m, t: (date(t.year - 1, 1, 1), date(t.year - 1, 12, 31))),
    (re.compile(rf"({_CN_NUM})\s*(天|日)(之)?前"),
     lambda m, t: None if cn_number(_g(m, 1)) is None else _one(t - timedelta(days=cn_number(_g(m, 1))))),
    (re.compile(rf"({_CN_NUM})\s*(个)?(周|星期|礼拜)(之)?前"),
     lambda m, t: None if cn_number(_g(m, 1)) is None else _weeks_ago(t, cn_number(_g(m, 1)))),
    (re.compile(rf"(最近|过去|近|这)\s*({_CN_NUM})\s*(天|日)"), _r_cn_recent_days),
    (re.compile(rf"(最近|过去|近)\s*({_CN_NUM})?\s*(个)?(周|星期|礼拜)"), _r_cn_recent_weeks),
    (re.compile(rf"(最近|过去|近)\s*({_CN_NUM})?\s*个月"), _r_cn_recent_months),
    (re.compile(rf"((\d{{4}})\s*年\s*)?({_CN_NUM})\s*月\s*({_CN_NUM})\s*(日|号)"), _r_cn_full_date),
    (re.compile(rf"(从|自从|自)?((\d{{4}})\s*年\s*)?({_CN_NUM})\s*月(份)?(以来|开始|起)?(?!\s*[0-9零一二两三四五六七八九十]{{1,3}}\s*[日号])"),
     _r_cn_month),
    # 单说"5 号" / "5 日" / "五号"(汉字数字只认"号":"一日三餐"的"一日"不是日期)
    (re.compile(r"(?<![0-9零一二两三四五六七八九十月])(\d{1,2}\s*(号|日)|[零一二两三四五六七八九十]{1,3}号)(?![子期本记码楼线])"),
     _r_cn_day_of_month),
    # ---------------- English
    (re.compile(r"\b(the\s+)?day\s+before\s+yesterday\b", _I), lambda m, t: _one(t - timedelta(days=2))),
    (re.compile(r"\btoday\b|\btonight\b|\bthis\s+(morning|afternoon|evening)\b", _I), lambda m, t: _one(t)),
    (re.compile(r"\byesterday\b|\blast\s+night\b", _I), lambda m, t: _one(t - timedelta(days=1))),
    (re.compile(r"\bthis\s+week\b", _I), lambda m, t: (_week_start(t), t)),
    (re.compile(r"\blast\s+week\b|\bthe\s+previous\s+week\b", _I), lambda m, t: _weeks_ago(t, 1)),
    (re.compile(r"\bthis\s+month\b", _I), lambda m, t: (t.replace(day=1), t)),
    (re.compile(r"\blast\s+month\b", _I), lambda m, t: _last_month(t)),
    (re.compile(r"\bthis\s+year\b", _I), lambda m, t: (date(t.year, 1, 1), t)),
    (re.compile(r"\blast\s+year\b", _I), lambda m, t: (date(t.year - 1, 1, 1), date(t.year - 1, 12, 31))),
    (re.compile(rf"\b({_EN_NUM_RE})\s+days?\s+ago\b", _I),
     lambda m, t: None if _en_number(_g(m, 1)) is None else _one(t - timedelta(days=_en_number(_g(m, 1))))),
    (re.compile(rf"\b({_EN_NUM_RE})\s+weeks?\s+ago\b", _I),
     lambda m, t: None if _en_number(_g(m, 1)) is None else _weeks_ago(t, _en_number(_g(m, 1)))),
    (re.compile(rf"\b(?:in\s+)?the\s+(?:last|past)\s+({_EN_NUM_RE})?\s*days?\b|\b(?:last|past)\s+({_EN_NUM_RE})\s+days?\b", _I),
     _r_en_last_n(1)),
    (re.compile(rf"\b(?:in\s+)?the\s+(?:last|past)\s+({_EN_NUM_RE})?\s*weeks?\b|\b(?:last|past)\s+({_EN_NUM_RE})\s+weeks\b", _I),
     _r_en_last_n(7)),
    (re.compile(rf"\b(?:in\s+)?the\s+(?:last|past)\s+({_EN_NUM_RE})?\s*months?\b", _I), _r_en_last_months),
    (re.compile(rf"\b(last|this)?\s*({_EN_DOW_RE})\b", _I), _r_en_dow),
    (re.compile(r"\b(\d{4})-(\d{1,2})-(\d{1,2})\b", _I), _r_en_iso),
    (re.compile(rf"\b({_EN_MONTH_RE})\.?\s+(\d{{1,2}})(st|nd|rd|th)?\b(,?\s*(\d{{4}}))?", _I), _r_en_month_day),
    (re.compile(rf"\b(\d{{1,2}})(st|nd|rd|th)?\s+(of\s+)?({_EN_MONTH_RE})\b", _I), _r_en_day_month),
    (re.compile(rf"\b(in|during|since|from)\s+({_EN_MONTH_RE})\b(\s+(\d{{4}}))?", _I), _r_en_in_month),
]


def resolve(question: str, now_ms: int, tz: str) -> list[Span]:
    """认出问题里的全部时间说法,按在问题里出现的先后。同一处只认最长的那个说法。"""
    t = today(now_ms, tz)
    found: list[tuple[int, int, Span]] = []          # (起, 止(含), 说法)
    for rx, make in _RULES:
        for m in rx.finditer(question):
            got = make(m, t)
            if not got:
                continue
            a, b = got
            if a > t:
                continue
            found.append((m.start(), m.end() - 1, Span(m.group(0).strip(), a, min(b, t))))
    kept: list[tuple[int, int, Span]] = []
    for c in sorted(found, key=lambda c: (-(c[1] - c[0]), c[0])):
        if not any(k[0] <= c[1] and c[0] <= k[1] for k in kept):
            kept.append(c)
    return [replace(c[2]) for c in sorted(kept, key=lambda c: c[0])]
