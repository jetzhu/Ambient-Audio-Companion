"""电脑自己回答问题(QA-9、HH-15;和手机端 ask/AskEngine.kt 是同一套做法)。

1. 代码先把问题里的时间说法算成日期(timeresolve.py),再用整句问题在这段时间里检索一次(第一次检索不交给模型)。
2. 模型看材料,每一轮要么调用一个只读工具(recordtools.py),要么回答。轮数、材料总量的上限在这里卡死(QA-2)。
3. 回答里的出处编号逐个核对:给过模型的才算出处,没给过的单独列出来提醒(QA-4a)。
4. 每一轮问模型之前算一下这一轮算不算难题(replylimits.is_hard:问题本身、问的天数、这一轮给的材料有多少字),
   记在 self.hard;调用的一方(server.py)照它定 max_tokens、思考上限和等多久。

系统提示是两端共用的文件 protocol/prompts/aac-ask-N.txt;下面几段短的提醒(每轮的结尾、格式提醒、时间说明)
和手机端 AskPrompts.kt 里的一样,改的时候两边一起改。
对话(追问用,QA-5)只在内存里,不进归档,也不进检索(QA-4b)。日志里只有轮数、工具名、条数、用时,没有问题、材料和回答。
"""
from __future__ import annotations

import json
import logging
import time
from dataclasses import dataclass, field
from datetime import date, datetime
from typing import Callable
from zoneinfo import ZoneInfo

from . import recordtools as rt
from . import replylimits as rl
from . import timeresolve as tr
from .archive import Archive
from .notewriter import ModelError, load_prompt

log = logging.getLogger("aac.ask")

VERSION = "ask-4"
MAX_TOOL_CALLS = 4
MAX_EXCERPT_CHARS = 16_000
HISTORY_TURNS = 3
DAY_MS = 86_400_000
ITEM_KINDS = ("action", "decision", "person", "fact")
PREFIX = {"sentence": "S", "item": "I", "note": "N", "day": "D", "assistant": "A"}

FORMAT_REMINDER = ('上一条回复不是一个合法的 JSON 对象。只回复一个 JSON 对象,比如 {"tool": "search", "query": "…"} '
                   '或 {"answer": "…", "found": true}。')

_NOT_FOUND_OPENINGS = (
    "没找到", "没有找到", "找不到", "没查到", "没有查到", "材料里没有", "记录里没有",
    "i couldn't find", "i could not find", "i didn't find", "i did not find", "not found", "no record",
    "there is no record", "there's no record", "the records don't", "the records do not",
)


@dataclass
class Excerpt:
    handle: str
    kind: str            # sentence | item | note | day
    startMs: int
    endMs: int
    text: str
    label: str | None
    ref: str
    extra: str | None = None

    def public(self) -> dict:
        return {"handle": self.handle, "kind": self.kind, "startMs": self.startMs, "endMs": self.endMs,
                "text": self.text, "label": self.label, "ref": self.ref, "extra": self.extra}


class Ledger:
    """一次对话里给过模型的全部材料。同一条源记录只编一个号;编号在整个对话里不变。"""

    def __init__(self):
        self.by_handle: dict[str, Excerpt] = {}
        self._by_ref: dict[str, str] = {}
        self._counters = {k: 0 for k in PREFIX}

    def add(self, x: dict) -> Excerpt:
        key = f"{x['kind']}:{x['ref']}"
        h = self._by_ref.get(key)
        if h:
            return self.by_handle[h]
        self._counters[x["kind"]] += 1
        h = f"{PREFIX[x['kind']]}{self._counters[x['kind']]}"
        e = Excerpt(h, x["kind"], int(x["startMs"]), int(x["endMs"]), (x.get("text") or "").strip(), x.get("label"), x["ref"], x.get("extra"))
        self.by_handle[h] = e
        self._by_ref[key] = h
        return e

    def get(self, handle: str) -> Excerpt | None:
        return self.by_handle.get(handle.upper())


@dataclass
class Turn:
    question: str
    answer: str
    found: bool
    citations: list[tuple[int, Excerpt]]
    error: str | None = None


@dataclass
class Session:
    """一次对话(可以追问)。只在内存里。"""
    ledger: Ledger = field(default_factory=Ledger)
    turns: list[Turn] = field(default_factory=list)
    used_at: float = field(default_factory=time.monotonic)
    busy: bool = False


def is_chinese(text: str) -> bool:
    return any("一" <= c <= "鿿" or "㐀" <= c <= "䶿" for c in text)


def says_not_found(answer: str) -> bool:
    head = answer.lstrip()[:24].lower()
    return any(head.startswith(o) for o in _NOT_FOUND_OPENINGS)


# 一个出处编号:材料的种类字母(PREFIX 里的,S I N D A)加数字。字母照 PREFIX 列,以后多一种材料不用再改这里
# (2026-12-24 以前这里漏了 A:AAC 自己以前的回答引了也认不出来)。手机(AskEngine.HANDLE)和网页(app.js 的
# renderAnswer)各有一份同样的规则。
# 前后不能紧挨着英文字母或数字(挨着汉字、标点可以:「见S1」「S1和S2」都认),数字只认半角;
# 手机(AskEngine.HANDLE)和网页(app.js)用的是同一条规则
_HANDLE = r"(?<![A-Za-z0-9])([" + "".join(sorted(set(PREFIX.values()))) + r"])([0-9]{1,5})(?![A-Za-z0-9])"


def cited_handles(answer: str) -> list[str]:
    """回答里写的出处编号,按第一次出现的先后,不重复。只认方括号里的。"""
    import re
    out: list[str] = []
    for b in re.finditer(r"[\[【]([^\]】]{1,80})[\]】]", answer):
        for h in re.finditer(_HANDLE, b.group(1).upper()):
            k = h.group(1) + h.group(2)
            if k not in out:
                out.append(k)
    return out


def parse_object(reply: str) -> dict | None:
    """从模型的回复里找出第一个带 answer 或 tool 的 JSON 对象(容忍前后多出来的话和 ``` 包裹)。"""
    start = reply.find("{")
    while start >= 0:
        depth, in_str, esc = 0, False, False
        for i in range(start, len(reply)):
            c = reply[i]
            if in_str:
                if esc:
                    esc = False
                elif c == "\\":
                    esc = True
                elif c == '"':
                    in_str = False
                continue
            if c == '"':
                in_str = True
            elif c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    try:
                        obj = json.loads(reply[start:i + 1])
                    except ValueError:
                        obj = None
                    if isinstance(obj, dict) and ("answer" in obj or "tool" in obj):
                        return obj
                    break
        start = reply.find("{", start + 1)
    return None


def item_kind_name(kind: str | None) -> str:
    return {"action": "待办", "decision": "决定", "person": "人物", "fact": "事实"}.get(kind or "", "条目")


def _str(obj: dict, key: str) -> str | None:
    v = obj.get(key)
    return v if isinstance(v, str) else (None if v is None else str(v))


def _parse_date(s: str) -> date | None:
    try:
        return date.fromisoformat(s.strip()[:10])
    except ValueError:
        return None


class AskEngine:
    """一个成员的一次提问。[call](system, user) → 模型的回复正文;出错抛 ModelError。在工作线程里跑(同步)。"""

    def __init__(self, archive: Archive, tz: str, call: Callable[[str, str], str], now: Callable[[], int] | None = None):
        self.a = archive
        self.tz = tz
        self.zone = ZoneInfo(tz)
        self.call = call
        self.now = now or (lambda: int(time.time() * 1000))
        self.system = load_prompt(VERSION)
        # 这一轮算不算难题(replylimits.is_hard):每次调 call 之前更新,call 那一方照它定 max_tokens、思考上限、等多久
        self.hard = False
        self.hard_seen = False           # 这次提问里有没有哪一轮算过难题(整个提问的时限照难档)

    # ---- 给模型和人看的时间 ----
    def stamp(self, ms: int) -> str:
        t = datetime.fromtimestamp(ms / 1000, self.zone)
        return f"{t:%m-%d} {tr.cn_weekday(t.date())} {t:%H:%M}"

    # ---- 工具(把 recordtools 的结果记进账本,配一句给模型的说明) ----
    def _search(self, led: Ledger, q: str, f: int, t: int, mode: str = "ANY") -> tuple[list[Excerpt], str]:
        r = rt.search(self.a, q, mode, f, t)
        return [led.add(x) for x in r["excerpts"]], f"找到 {r['hits']} 处"

    def _list_notes(self, led: Ledger, f: int, t: int) -> tuple[list[Excerpt], str]:
        r = rt.list_notes(self.a, f, t)
        shown = [led.add(x) for x in r["excerpts"]]
        more = r["total"] - len(shown)
        return shown, f"有 {r['total']} 条笔记" + (f",只列了前 {len(shown)} 条" if more > 0 else "")

    def _list_items(self, led: Ledger, kind: str | None, f: int, t: int) -> tuple[list[Excerpt], str]:
        r = rt.list_items(self.a, kind, f, t)
        shown = [led.add(x) for x in r["excerpts"]]
        more = r["total"] - len(shown)
        return shown, f"有 {r['total']} 条" + (f",只列了前 {len(shown)} 条" if more > 0 else "")

    def _read(self, led: Ledger, handle: str) -> tuple[list[Excerpt], str] | None:
        e = led.get(handle)
        if e is None:
            return None
        r = rt.read(self.a, e.kind, e.ref, e.startMs, e.endMs)
        if r is None:
            return None
        got = [led.add(x) for x in r["excerpts"]]
        return got, ("日摘要全文" if e.kind == "day" else f"原话 {len(got)} 句")

    def _read_day(self, led: Ledger, d: date) -> tuple[list[Excerpt], str]:
        f, t = tr.to_millis(d, d, self.tz)
        r = rt.read_day(self.a, d.isoformat(), f, t)
        got = [led.add(x) for x in r["excerpts"]]
        if r.get("digest"):
            return got, "日摘要"
        return got, f"这天没有日摘要;有 {r.get('total', len(got))} 条笔记"

    # ---- 一次提问 ----
    def ask(self, session: Session, question: str) -> dict:
        t0 = time.monotonic()
        now = self.now()
        zh = is_chinese(question)
        today = tr.today(now, self.tz)
        spans = tr.resolve(question, now, self.tz)
        u = tr.union(spans)
        rng = tr.to_millis(u[0], u[1], self.tz) if u else None

        led = session.ledger
        shown: dict[str, Excerpt] = {}
        notices: list[str] = []
        tool_log: list[str] = []

        def show(got: tuple[list[Excerpt], str], what: str):
            items, note = got
            added = 0
            for e in items:
                if e.handle in shown:
                    continue
                if sum(len(x.text) for x in shown.values()) + len(e.text) > MAX_EXCERPT_CHARS:
                    notices.append(f"材料已经很多了,{what} 的结果没有全部放进来。")
                    break
                shown[e.handle] = e
                added += 1
            notices.append(f"{what}:{note}" + ("" if not items else f",新给出 {added} 条"))
            if not items and what.startswith("检索"):
                notices.append("没检索到:换些说法再试(中文、英文都写),或者用 list_notes 看看那段时间有哪些谈话。")

        for turn in session.turns[-HISTORY_TURNS:]:
            for _, e in turn.citations:
                shown.setdefault(e.handle, e)

        f0, t0_ms = rng or (0, 2**62)
        show(self._search(led, question, f0, t0_ms, mode="LOOSE"), "先按问题检索")
        if rng and rng[1] - rng[0] <= 8 * DAY_MS:
            show(self._list_notes(led, rng[0], rng[1]), "这段时间的笔记")

        range_days = (u[1] - u[0]).days + 1 if u else None
        first = rl.signals(question, 0, range_days)
        log.info("提问分档:%s(%s)", "难" if rl.is_hard(question, 0, range_days) else "普通", "、".join(first) or "没有信号")
        tool_calls = bad_format = over_budget = step = 0
        while True:
            step += 1
            user = self._user_message(session, question, spans, today, zh, shown, notices, MAX_TOOL_CALLS - tool_calls, bad_format > 0)
            notices = []
            self.hard = rl.is_hard(question, sum(len(e.text) for e in shown.values()), range_days)
            self.hard_seen = self.hard_seen or self.hard
            try:
                reply = self.call(self.system, user)
            except ModelError as e:
                log.warning("模型没答上来(第 %d 轮):%s", step, e)
                return self._fail(session, question, str(e), zh, tool_log, tool_calls, len(shown), t0)
            obj = parse_object(reply)
            if obj is None:
                bad_format += 1
                if bad_format >= 2 or step > MAX_TOOL_CALLS + 2:
                    return self._finish(session, question, reply.strip(), True, zh, shown, tool_log, tool_calls, True, t0)
                continue
            bad_format = 0
            answer = _str(obj, "answer")
            if answer is not None:
                found = obj.get("found")
                return self._finish(session, question, answer.strip(), found if isinstance(found, bool) else True,
                                    zh, shown, tool_log, tool_calls, False, t0)
            tool = _str(obj, "tool")
            if tool is None or tool_calls >= MAX_TOOL_CALLS:
                over_budget += 1
                if over_budget >= 2:
                    return self._finish(session, question, "", False, zh, shown, tool_log, tool_calls, True, t0)
                notices.append("工具次数已经用完,请直接回答。")
                continue
            tool_calls += 1
            tool_log.append(tool)
            got = self._run_tool(led, tool, obj, rng, now)
            if got is None:
                notices.append(f"工具 {tool} 的参数不对(日期要写成 YYYY-MM-DD,编号要是给过的),没有执行。")
            else:
                show(got[0], got[1])

    def _run_tool(self, led: Ledger, tool: str, obj: dict, rng, now: int):
        def dates():
            fs, ts = _str(obj, "from"), _str(obj, "to")
            f = _parse_date(fs) if fs else None
            t = _parse_date(ts) if ts else None
            if (fs and f is None) or (ts and t is None):
                return None
            if f is None and t is None:
                return 0, 2**62
            f = f or date(2000, 1, 1)
            t = t or tr.today(now, self.tz)
            if t < f:
                return None
            return tr.to_millis(f, t, self.tz)

        if tool == "search":
            q = (_str(obj, "query") or "").strip()
            d = dates()
            if not q or d is None:
                return None
            return self._search(led, q, d[0], d[1]), f"检索「{q}」"
        if tool == "list_notes":
            if _str(obj, "from") or _str(obj, "to"):
                d = dates()
                if d is None:
                    return None
            else:
                d = rng
                if d is None:
                    t = tr.today(now, self.tz)
                    d = tr.to_millis(date.fromordinal(t.toordinal() - 6), t, self.tz)
            return self._list_notes(led, d[0], d[1]), "列笔记"
        if tool == "list_items":
            k = (_str(obj, "kind") or "").lower()
            d = dates()
            if d is None:
                return None
            return self._list_items(led, k if k in ITEM_KINDS else None, d[0], d[1]), "列条目"
        if tool == "read":
            h = (_str(obj, "handle") or "").strip().strip("[]")
            got = self._read(led, h) if h else None
            return None if got is None else (got, f"读 {h} 前后的原话")
        if tool == "read_day":
            d = _parse_date(_str(obj, "date") or "")
            return None if d is None else (self._read_day(led, d), f"读 {d} 的日摘要")
        return None

    def _user_message(self, session: Session, question: str, spans, today: date, zh: bool,
                      shown: dict[str, Excerpt], notices: list[str], tools_left: int, format_warning: bool) -> str:
        out = [self._time_block(spans, today, zh), ""]
        history = [t for t in session.turns[-HISTORY_TURNS:] if t.error is None]
        if history:
            out.append("之前的对话(追问可能指这里面的事):")
            for t in history:
                out.append("问:" + t.question[:300])
                out.append("答:" + t.answer[:600])
            out.append("")
        out.append("问题:" + question)
        out.append("")
        out.append("材料(按时间先后):")
        if not shown:
            out.append("(还没有)")
        for e in sorted(shown.values(), key=lambda e: (e.startMs, e.handle)):
            out.append(self._render(e))
        if notices:
            out.append("")
            out.append("刚才:")
            out += ["- " + n for n in notices]
        out.append("")
        if format_warning:
            out.append(FORMAT_REMINDER)
        left = max(0, tools_left)
        footer = (f"还可以调用 {left} 次工具。材料够了就直接回答。" if left > 0
                  else '工具次数用完了。现在根据已有的材料回答,只回复 {"answer": …, "found": …}。')
        footer += "回答用中文。" if zh else "Write the answer in English."
        footer += "只回复一个 JSON 对象。"
        out.append(footer)
        return "\n".join(out)

    def _time_block(self, spans, today: date, zh: bool) -> str:
        lines = [f"今天是 {today.isoformat()} {tr.cn_weekday(today)}(一天从凌晨 4 点算起;一周从周一算起)。"]
        days = [date.fromordinal(today.toordinal() - d) for d in range(13, -1, -1)]
        lines.append("最近两周:" + " ".join(f"{d.month}/{d.day}{tr.cn_weekday(d)[1:]}" for d in days))
        if spans:
            lines.append("问题里的时间已经算好,用这些日期,不要自己推算:")
            for s in spans:
                lines.append(f"- 「{s.phrase}」= {s.start.isoformat()}" + (f" 到 {s.end.isoformat()}" if s.end != s.start else ""))
        if not zh:
            lines.append("(The question is in English; answer in English.)")
        return "\n".join(lines) + "\n"

    def _render(self, e: Excerpt) -> str:
        at = self.stamp(e.startMs)
        if e.kind == "sentence":
            return f"[{e.handle}] {at} 原话:{e.text}"
        if e.kind == "item":
            return f"[{e.handle}] {at} {item_kind_name(e.label)}(笔记):{e.text}" + (f"({e.extra})" if e.extra else "")
        if e.kind == "note":
            return f"[{e.handle}] {at}–{self.stamp(e.endMs)[-5:]} 笔记《{e.label}》:{e.text}"
        if e.kind == "assistant":
            return f"[{e.handle}] {at} AAC 当时说(AAC 自己以前的回答,不是记录里有人说的):{e.text}"
        return f"[{e.handle}] {e.label} 日摘要:{e.text}"

    def _finish(self, session: Session, question: str, answer: str, found: bool, zh: bool, shown: dict[str, Excerpt],
                tool_log: list[str], tool_calls: int, loose: bool, t0: float) -> dict:
        known: list[tuple[int, Excerpt]] = []
        unknown: list[str] = []
        for h in cited_handles(answer):
            e = shown.get(h)
            if e is not None:
                known.append((len(known) + 1, e))
            else:
                unknown.append(h)
        found = found and not says_not_found(answer)
        uncited = found and not known and bool(answer)
        # 出处只有 AAC 自己以前的回答(CONV-7):不是记录里有人说的话,页面上要标出来
        only_aac = bool(known) and all(e.kind == "assistant" for _, e in known)
        session.turns.append(Turn(question, answer, found, known))
        elapsed = int((time.monotonic() - t0) * 1000)
        log.info("回答:工具 %d 次 %s,材料 %d 条,出处 %d 个%s%s%s,找到=%s,用时 %d ms",
                 tool_calls, tool_log, len(shown), len(known),
                 f",没给过的编号 {len(unknown)} 个" if unknown else "", ",没写出处" if uncited else "",
                 ",格式不对按原话收" if loose else "", found, elapsed)
        return {"answer": answer, "found": found, "zh": zh,
                "citations": [{"number": n, **e.public()} for n, e in known],
                "unknownHandles": unknown, "uncited": uncited, "onlyAacSources": only_aac, "looseFormat": loose,
                "toolCalls": tool_calls, "toolLog": tool_log, "excerptsShown": len(shown), "elapsedMs": elapsed,
                "coverage": "pc", "error": None}

    def _fail(self, session: Session, question: str, why: str, zh: bool, tool_log, tool_calls, shown: int, t0: float) -> dict:
        session.turns.append(Turn(question, "", False, [], error=why))
        return {"answer": "", "found": False, "zh": zh, "citations": [], "unknownHandles": [], "uncited": False,
                "onlyAacSources": False, "looseFormat": False, "toolCalls": tool_calls, "toolLog": tool_log, "excerptsShown": shown,
                "elapsedMs": int((time.monotonic() - t0) * 1000), "coverage": "pc", "error": why}


class Sessions:
    """内存里的对话:(成员, 对话 id) → Session。30 分钟不用就丢;每人最多 8 个。"""
    IDLE_S = 30 * 60
    PER_PERSON = 8

    def __init__(self):
        self._s: dict[tuple[str, str], Session] = {}

    def get(self, person: str, conv: str) -> Session:
        self.sweep()
        key = (person, conv)
        s = self._s.get(key)
        if s is None:
            mine = sorted((k for k in self._s if k[0] == person), key=lambda k: self._s[k].used_at)
            for k in mine[:max(0, len(mine) - self.PER_PERSON + 1)]:
                del self._s[k]
            s = self._s[key] = Session()
        s.used_at = time.monotonic()
        return s

    def drop(self, person: str, conv: str | None = None):
        for k in [k for k in self._s if k[0] == person and (conv is None or k[1] == conv)]:
            del self._s[k]

    def sweep(self):
        cut = time.monotonic() - self.IDLE_S
        for k in [k for k, s in self._s.items() if s.used_at < cut]:
            del self._s[k]
