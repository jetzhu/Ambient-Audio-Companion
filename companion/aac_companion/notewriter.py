"""电脑替成员写笔记和每日摘要(构建顺序第 4 步第 3 段;NOTE-11、NOTE-12;protocol/records.md §2a)。

**和手机上的生成器(app/.../notes/NoteGenerator.kt)照同一套规则**,这样同一段转写在哪一端写出来都是同一条笔记:
- 切段只看时间(静 5 分钟、最长 30 分钟、凌晨 4 点、忘掉的时间段都是边界);最后一段等静了 5 分钟才写;
- 话太少的段不问模型;模型说不值得记的记下来,不再问(除非转写变好了);没写成的隔一阵再试;
- 用户改过 / 删过的那段时间不碰;时间段一样的沿用原来那条的 id(手机上那条就地更新);
- 手机在电脑够不着时写的临时稿(provisional)由电脑的正式版换掉;手机早先写的正式笔记不重写,除非转写变好了;
- 提示词用 protocol/prompts/ 下同一份文件,版本号同手机。

模型的答复不可信:读不懂的整条不要,拿不准的字段留空。日志里只有数量和原因,没有转写和笔记的内容。
这个模块不碰网络、不碰队列:问模型的那个函数是传进来的(NotesWorker 接线),所以可以整个在测试里跑。
"""
from __future__ import annotations

import hashlib
import json
import logging
import re
import time
import uuid
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Callable
from zoneinfo import ZoneInfo

from .archive import Archive, DAY_START_HOUR, day_key

log = logging.getLogger("aac.notes")

NOTE_VERSION = "note-4"
AAC_TAIL_MS = 120_000          # 回答在一段结尾之后才说完:这么久之内、回答的是这一段里的话的,也算这一段的(和手机一样)
DIGEST_VERSION = "digest-2"

GAP_MS = 5 * 60_000
MAX_SPAN_MS = 30 * 60_000
MIN_LINES = 2
MIN_CHARS = 40
MAX_TRANSCRIPT_CHARS = 24_000
REFRESH_WAIT_MS = 24 * 60 * 60_000
DIGEST_MIN_INTERVAL_MS = 3 * 60 * 60_000
MAX_UNREADABLE = 3             # 一天里有这么多段的答复不能用(读不懂,或者关了思考重问还是用完了 token)就停下这一天
RAN_OUT = "答复用完了 token(length)"                 # 记账用的原因:模型把 max_tokens 用完了还没给出读得懂的答复
RAN_OUT_NO_SWITCH = "答复用完了 token(length;关不了思考)"   # 同上,模型服务不收关思考的开关,没能重问

MAX_TITLE, MAX_SUMMARY, MAX_ITEM_TEXT, MAX_OWNER, MAX_ITEMS, MAX_DIGEST = 80, 1_200, 300, 40, 40, 6_000
KINDS = ("person", "decision", "action", "fact")
LANGUAGES = ("zh", "en", "mixed")
WEEKDAYS = ("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")
KIND_LABEL = {"person": "人物", "decision": "决定", "action": "待办", "fact": "事实"}


class ModelError(Exception):
    """问模型没问成(连不上、超时、排满了)。消息里没有内容。"""


@dataclass
class Reply:
    """问一次模型的结果。

    @param finish 模型服务说的 finish_reason("stop"、"length"……);不知道为 None
    @param completion_tokens 这次生成了多少 token(含思考);不知道为 None
    @param thought_chars 思考有多少字(message.reasoning;只要字数)
    @param reasoning_tokens 思考用了多少 token(usage.completion_tokens_details.reasoning_tokens);模型服务没报为 None"""
    text: str
    source: str
    finish: str | None = None
    completion_tokens: int | None = None
    thought_chars: int = 0
    reasoning_tokens: int | None = None

    @property
    def ran_out(self) -> bool:
        """把 max_tokens 用完了(会思考的模型常常思考完就没剩下给答复的了)"""
        return self.finish == "length"


def _as_reply(r) -> Reply | None:
    """ask 可以回 Reply,也可以回老的(正文, 谁答的);None = 这么问不了(模型服务关不了思考)。"""
    if r is None or isinstance(r, Reply):
        return r
    text, source = r
    return Reply(text, source)


def retry_delay(attempts: int) -> int:
    """没写成的段隔多久再试:10 分钟起,每失败一次加 10 分钟,最多 2 小时(同手机)。"""
    return max(1, min(12, attempts)) * 10 * 60_000


def load_prompt(version: str) -> str:
    """protocol/prompts/aac-<version>.txt。装好的服务里在包内的 prompts/(install.sh 拷过去),仓库里在 protocol/prompts/。"""
    name = f"aac-{version}.txt"
    here = Path(__file__).resolve().parent
    for p in (here / "prompts" / name, here.parent.parent / "protocol" / "prompts" / name):
        if p.exists():
            return p.read_text(encoding="utf-8").strip()
    raise FileNotFoundError(f"提示词文件不在:{name}")


# ---------------------------------------------------------------- 切段

@dataclass
class Line:
    start: int
    end: int
    text: str
    stamp: int
    awaiting: bool
    tz: str | None


@dataclass
class Section:
    lines: list[Line]
    closed: bool

    @property
    def start(self) -> int:
        return self.lines[0].start

    @property
    def end(self) -> int:
        return max(max(l.end for l in self.lines), self.start + 1)

    @property
    def spoken(self) -> list[Line]:
        return [l for l in self.lines if l.text.strip()]

    @property
    def stamp(self) -> int:
        return max(l.stamp for l in self.lines)

    @property
    def awaiting(self) -> bool:
        return any(l.awaiting for l in self.lines)


def cut(lines: list[Line], now: int, day_over: bool, forgotten_ends: list[int] = ()) -> list[Section]:
    if not lines:
        return []

    def behind(l: Line) -> int:
        return sum(1 for e in forgotten_ends if e <= l.start)

    groups: list[list[Line]] = []
    cur: list[Line] = []
    cur_end = None
    for l in lines:
        if cur:
            quiet = l.start - cur_end >= GAP_MS
            too_long = l.end - cur[0].start > MAX_SPAN_MS
            across = bool(forgotten_ends) and behind(l) != behind(cur[-1])
            if quiet or too_long or across:
                groups.append(cur)
                cur, cur_end = [], None
        cur.append(l)
        cur_end = l.end if cur_end is None else max(cur_end, l.end)
    groups.append(cur)
    out = []
    for i, g in enumerate(groups):
        last = i == len(groups) - 1
        out.append(Section(g, closed=(not last) or day_over or now - max(l.end for l in g) >= GAP_MS))
    return out


def worth_a_note(s: Section) -> bool:
    sp = s.spoken
    return len(sp) >= MIN_LINES and sum(len(l.text.strip()) for l in sp) >= MIN_CHARS


# ---------------------------------------------------------------- 给模型看的

def _zone(tz: str | None) -> timezone | ZoneInfo:
    try:
        return ZoneInfo(tz) if tz else timezone.utc
    except Exception:
        return timezone.utc


def _at(ms: int, tz: str | None) -> datetime:
    return datetime.fromtimestamp(ms / 1000, _zone(tz))


def note_user(s: Section, aac: list[dict] | None = None) -> str:
    """AAC 说的话(CONV-7)按时间插进去,开头写 AAC:、不编行号(条目不从它出)。和手机的 NotePrompts.noteUser 一样。"""
    sp = s.spoken
    tz = s.lines[0].tz
    a, b = _at(s.start, tz), _at(s.end, tz)
    out = [f"这一段的时间:{a.date().isoformat()}({WEEKDAYS[a.weekday()]}){a:%H:%M} 到 {b:%H:%M},时区 {tz or 'UTC'}。\n\n",
           "转写(每行开头是 [行号 时间];开头写着 AAC: 的是语音助手 AAC 说的,没有行号):\n"]
    turns = sorted(aac or [], key=lambda t: int(t["startMs"]))
    k = 0

    def aac_up_to(ms):
        nonlocal k
        while k < len(turns) and int(turns[k]["startMs"]) <= ms:
            t = turns[k]
            k += 1
            out.append(f"[AAC {_at(int(t['startMs']), tz):%H:%M:%S}] AAC:{str(t.get('text') or '').strip().replace(chr(10), ' ')}\n")

    used = 0
    for i, l in enumerate(sp):
        aac_up_to(l.start - 1)
        text = l.text.strip().replace("\n", " ")
        if used + len(text) > MAX_TRANSCRIPT_CHARS:
            out.append(f"(后面还有 {len(sp) - i} 行,太长没有给出)\n")
            break
        used += len(text)
        out.append(f"[{i + 1} {_at(l.start, l.tz):%H:%M:%S}] {text}\n")
    aac_up_to(1 << 62)
    return "".join(out)


def digest_user(day: str, notes: list[dict], tz_at: Callable[[int], str | None]) -> str:
    d = date.fromisoformat(day)
    out = [f"日期:{day}({WEEKDAYS[d.weekday()]})\n"]
    for n in notes:
        tz = tz_at(n["startMs"])
        out.append(f"\n[{_at(n['startMs'], tz):%H:%M}–{_at(n['endMs'], tz):%H:%M}] {n.get('title', '').replace(chr(10), ' ')}\n")
        out.append(f"摘要:{n.get('summary', '').replace(chr(10), ' ')}\n")
        for it in live_items(n):
            line = f"- {KIND_LABEL.get(it['kind'], it['kind'])}:{it.get('text', '').replace(chr(10), ' ')}"
            if it["kind"] == "action":
                extra = [x for x in (f"负责人:{it['owner']}" if it.get("owner") else None,
                                     f"期限:{it['due']}" if it.get("due") else None,
                                     "已完成" if it.get("done") else None) if x]
                if extra:
                    line += "(" + ";".join(extra) + ")"
            out.append(line + "\n")
    return "".join(out)


def live_items(note: dict) -> list[dict]:
    return sorted((i for i in note.get("items") or [] if not i.get("dismissed")), key=lambda i: i.get("position") or 0)


# ---------------------------------------------------------------- 读答复

def _text(v) -> str | None:
    if not isinstance(v, str):
        return None
    v = v.strip()
    return v if v and v.lower() != "null" else None


def _int(v) -> int | None:
    if isinstance(v, bool):
        return None
    if isinstance(v, int):
        return v
    if isinstance(v, str) and v.strip().lstrip("-").isdigit():
        return int(v.strip())
    return None


def _is_date(s: str) -> bool:
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", s):
        return False
    try:
        date.fromisoformat(s)
        return True
    except ValueError:
        return False


REPAIR_MAX_STARTS = 16         # 修补时最多从几个 '{' 起试(答复只有几 KB;防止故意造的一长串 '{' 把它拖成平方级)
REPAIR_MAX_DEPTH = 32          # 修补时括号套得比这还深就不修了(笔记只有三层)
_AFTER_STRING = frozenset(",:}]")
_CONTROL_ESCAPES = {"\n": "\\n", "\r": "\\r", "\t": "\\t"}


def _strict_object(answer: str, dec: json.JSONDecoder, i: int) -> tuple[dict, int] | None:
    try:
        obj, end = dec.raw_decode(answer, i)
    except (ValueError, RecursionError):
        return None
    return (obj, end) if isinstance(obj, dict) else None


def _repair_from(answer: str, start: int) -> tuple[str, int] | None:
    """从 start 处的 '{' 起修补一遍(和手机 NoteParser.repairFrom 一样),返回(修好的文字, 配对的 '}' 之后的位置);没配上返回 None。

    模型常在字符串里用英文双引号引原话(如 "如"好冷"、"吃饭"")。在字符串里碰到 '"' 时,只有后面第一个不是空白的字符是
    , : } ] 或者到头了才算字符串结束,否则当成字符串里的一个字、转义成 \\";字符串里的控制字符(换行等)也转义。
    字符串外面原样照抄。合法的 JSON 修补前后一字不差(合法 JSON 里字符串结束的引号后面只能是这几个字符)。
    引号紧挨着逗号这类(如 "他说"好",然后走了")修不回来:那样的答复照旧读不懂。"""
    out: list[str] = []
    depth = 0
    in_string = False
    n = len(answer)
    i = start
    while i < n:
        c = answer[i]
        if in_string:
            if c == "\\":
                out.append(answer[i:i + 2])
                i += 2
                continue
            if c == '"':
                j = i + 1
                while j < n and answer[j] in " \t\r\n":
                    j += 1
                if j == n or answer[j] in _AFTER_STRING:
                    in_string = False
                    out.append(c)
                else:
                    out.append('\\"')
            elif c < " ":
                out.append(_CONTROL_ESCAPES.get(c) or f"\\u{ord(c):04x}")
            else:
                out.append(c)
        else:
            out.append(c)
            if c == '"':
                in_string = True
            elif c in "{[":
                depth += 1
                if depth > REPAIR_MAX_DEPTH:
                    return None
            elif c in "}]":
                depth -= 1
                if depth == 0:
                    return "".join(out), i + 1
        i += 1
    return None


def _repaired_object(answer: str, dec: json.JSONDecoder, start: int) -> tuple[dict, int] | None:
    fixed = _repair_from(answer, start)
    if fixed is None:
        return None
    try:
        obj = dec.decode(fixed[0])
    except (ValueError, RecursionError):
        return None
    return (obj, fixed[1]) if isinstance(obj, dict) else None


def _reject_constant(name: str):
    # Python 的 json 默认收 NaN、Infinity,严格的 JSON(和手机)不收
    raise ValueError(f"不是 JSON:{name}")


def _looks_like_note(obj: dict) -> bool:
    """有 title 或 skip 的对象才像一条完整的答复(条目没有这两个字段)。和手机 NoteParser.looksLikeNote 一样。"""
    return _text(obj.get("title")) is not None or _text(obj.get("skip")) is not None


def _first_object(answer: str) -> dict | None:
    """答复里的那个 JSON 对象(模型常在前后加话、或者包一层代码块)。和手机 NoteParser.firstObject 同一个算法:

    1. 照严格的 JSON(不收 NaN、Infinity,也不收没加引号的键和值),从每个 '{' 起试,取第一个读得出的对象(和以前一样);
    2. 它本身不像一条答复(没有 title 也没有 skip)、前面还有 '{'(说明外面那层没读出来)时,从这些 '{' 起修补
       (_repair_from)再读:修好的对象像一条答复、并且真把它包在里面(在它的 '}' 后面还有自己的 '}')就用外面这个 ——
       不然外层一坏就会读到里面的一个条目,报"没有 title"。本来就像一条答复的,不去修前面的;
    3. 严格的一个都没有:从每个 '{' 起修补,取第一个读得出的。
    修补最多从 REPAIR_MAX_STARTS 个 '{' 起试,括号最多套 REPAIR_MAX_DEPTH 层。"""
    dec = json.JSONDecoder(parse_constant=_reject_constant)
    starts: list[int] = []
    i = answer.find("{")
    while i >= 0:
        found = _strict_object(answer, dec, i)
        if found is not None:
            if _looks_like_note(found[0]):
                return found[0]
            for s in starts[:REPAIR_MAX_STARTS]:
                outer = _repaired_object(answer, dec, s)
                if outer is not None and outer[1] > found[1] and _looks_like_note(outer[0]):
                    return outer[0]
            return found[0]
        starts.append(i)
        i = answer.find("{", i + 1)
    for s in starts[:REPAIR_MAX_STARTS]:
        outer = _repaired_object(answer, dec, s)
        if outer is not None:
            return outer[0]
    return None


def parse_note(answer: str, line_times: list[int]) -> dict:
    """{"kind": "note", ...} / {"kind": "nothing", "reason"} / {"kind": "unreadable", "why"}(why 里没有答复原文)。"""
    obj = _first_object(answer)
    if obj is None:
        return {"kind": "unreadable", "why": "答复里没有 JSON 对象"}
    skip = _text(obj.get("skip"))
    if skip:
        return {"kind": "nothing", "reason": skip[:200]}
    title, summary = _text(obj.get("title")), _text(obj.get("summary"))
    if not title:
        return {"kind": "unreadable", "why": "没有 title"}
    if not summary:
        return {"kind": "unreadable", "why": "没有 summary"}
    items, seen = [], set()
    for it in obj.get("items") if isinstance(obj.get("items"), list) else []:
        if not isinstance(it, dict):
            continue
        kind = (_text(it.get("kind")) or "").lower()
        text = _text(it.get("text"))
        if kind not in KINDS or not text:
            continue
        text = text[:MAX_ITEM_TEXT]
        if (kind, text) in seen:
            continue
        seen.add((kind, text))
        line = _int(it.get("line"))
        action = kind == "action"
        due = _text(it.get("due")) if action else None
        items.append({"kind": kind, "text": text,
                      "atMs": line_times[line - 1] if line is not None and 1 <= line <= len(line_times) else None,
                      "owner": (_text(it.get("owner")) or "")[:MAX_OWNER] or None if action else None,
                      "due": due if due and _is_date(due) else None})
    lang = (_text(obj.get("language")) or "").lower()
    return {"kind": "note", "title": title.replace("\n", " ")[:MAX_TITLE], "summary": summary[:MAX_SUMMARY],
            "language": lang if lang in LANGUAGES else None, "items": items[:MAX_ITEMS]}


def parse_digest(answer: str) -> str | None:
    body = answer.strip()
    if body.startswith("```"):
        body = body.split("\n", 1)[1].rstrip() if "\n" in body else ""
        if body.endswith("```"):
            body = body[:-3]
    body = body.strip()[:MAX_DIGEST]
    return body or None


# ---------------------------------------------------------------- 条目合并(同手机 RecordStore.mergeItems)

def _plain(text: str) -> str:
    return "".join(c for c in text if c.isalnum()).lower()


def _java_hash_hex(s: str) -> str:
    """Kotlin 的 String.hashCode() 按 UTF-16 单元算,Integer.toHexString 取无符号的十六进制。两端的条目标识要一样。"""
    h = 0
    data = s.encode("utf-16-be")
    for i in range(0, len(data), 2):
        h = (31 * h + ((data[i] << 8) | data[i + 1])) & 0xFFFFFFFF
    return format(h, "x")


def item_key(kind: str, text: str, at_ms: int | None) -> str:
    return f"{kind}@{at_ms}" if at_ms is not None else f"{kind}#{_java_hash_hex(_plain(text))}"


def merge_items(fresh: list[dict], old: list[dict], new_id: Callable[[], str]) -> list[dict]:
    """新的一组条目接上旧条目里**用户动过的**(勾过、改过、删掉的);没动过的旧条目由新的一组取代。"""
    touched = [o for o in old if o.get("userEdited") or o.get("dismissed")]
    used: set[str] = set()
    shown, markers, keys = [], [], set()

    def unique(wanted: str) -> str:
        k, n = wanted, 2
        while k in keys:
            k, n = f"{wanted}~{n}", n + 1
        keys.add(k)
        return k

    for it in fresh:
        wanted = item_key(it["kind"], it["text"], it.get("atMs"))
        mine = next((o for o in touched if o["id"] not in used and o.get("itemKey") and o["itemKey"] == wanted), None) or \
            next((o for o in touched if o["id"] not in used and not o.get("dismissed") and o["kind"] == it["kind"]
                  and _plain(o.get("text", "")) and _plain(o.get("text", "")) == _plain(it["text"])), None)
        if mine is not None:
            used.add(mine["id"])
            if mine.get("dismissed"):
                markers.append(mine)
            else:
                shown.append({**mine, "atMs": mine.get("atMs") if mine.get("atMs") is not None else it.get("atMs")})
            continue
        shown.append({"id": new_id(), "kind": it["kind"], "text": it["text"], "atMs": it.get("atMs"), "owner": it.get("owner"),
                      "due": it.get("due"), "done": False, "itemKey": wanted, "userEdited": False, "dismissed": False})
    for o in touched:
        if o["id"] not in used:
            (markers if o.get("dismissed") else shown).append(o)
    out = []
    for i, it in enumerate(shown + markers):
        out.append({**it, "position": i, "itemKey": unique(it.get("itemKey") or item_key(it["kind"], it.get("text", ""), it.get("atMs")))})
    return out


# ---------------------------------------------------------------- 一天

TODO, OPEN, SHORT, NOTED, KEPT, EMPTY, WAITING = "todo", "open", "short", "noted", "kept", "empty", "waiting"


@dataclass
class DayPlan:
    day: str
    day_over: bool
    sections: list[tuple[Section, str]]
    notes: list[dict]                      # 属于这一天的笔记(不含墓碑),按时间
    tz_at: Callable[[int], str | None]
    digest_stale: bool

    def count(self, state: str) -> int:
        return sum(1 for _, s in self.sections if s == state)


@dataclass
class DayReport:
    day: str
    written: int = 0
    empty: int = 0
    failed: int = 0
    kept: int = 0
    digest: str = "not_due"
    remaining: int = 0
    stopped_by: str | None = None
    calls: int = field(default=0)
    ran_out: int = 0               # 没写成的段里,有几段是答复用完了 token(关了思考重问也没成)
    fallbacks: int = 0             # 关了思考重问了几次(笔记和日摘要)

    def caught_up(self, plan: DayPlan) -> bool:
        return (self.stopped_by is None and plan.count(TODO) == 0 and plan.count(WAITING) == 0 and plan.count(OPEN) == 0
                and self.digest != "failed" and not (self.digest == "not_due" and plan.digest_stale))


def widest(day: str) -> tuple[int, int]:
    """这一天在任何时区可能覆盖的范围(同手机 DayClock.widest)。"""
    d = date.fromisoformat(day)
    start = datetime(d.year, d.month, d.day, DAY_START_HOUR, tzinfo=timezone.utc) - timedelta(hours=14)
    end = start + timedelta(days=1, hours=28)
    return int(start.timestamp() * 1000), int(end.timestamp() * 1000)


def fingerprint(notes: list[dict]) -> str:
    h = hashlib.sha256()
    for n in notes:
        h.update(f"{n['id']}\0{n.get('sourceStamp', 0)}\0{n.get('title', '')}\0{n.get('summary', '')}\1".encode())
    return h.hexdigest()[:24]


class NoteWriter:
    """
    @param ask (system, user, thinking=True) -> [Reply](或者老的(答复正文, 谁答的,如 "pc/ornith-35b"));没问成抛 [ModelError]。
      平常只用两个参数调用;答复用完了 token 时再用 thinking=False 调用一次(关掉思考重问),这时回 None 表示模型服务关不了思考
    """

    def __init__(self, archive: Archive, ask: Callable[[str, str], tuple[str, str]],
                 now: Callable[[], int] = lambda: int(time.time() * 1000), new_id: Callable[[], str] = lambda: str(uuid.uuid4())):
        self.a = archive
        self.ask = ask
        self.now = now
        self.new_id = new_id
        self.note_system = load_prompt(NOTE_VERSION)
        self.digest_system = load_prompt(DIGEST_VERSION)
        self._digest_fallback = 0

    def plan(self, day: str) -> DayPlan:
        w0, w1 = widest(day)
        raw = self.a.lines_between(w0, w1)
        all_lines = [Line(r["startMs"], r["endMs"], r["text"], r["stamp"], r["awaiting"], r["tz"]) for r in raw]
        mine = [l for l in all_lines if day_key(l.start, l.tz) == day]

        def tz_at(t: int) -> str | None:
            best = None
            for l in all_lines:
                if l.start <= t:
                    best = l
                else:
                    break
            return (best or (all_lines[0] if all_lines else None)).tz if all_lines else None

        t = self.now()
        last_tz = mine[-1].tz if mine else None
        day_over = day_key(t, last_tz) > day
        forgotten = self.a.forgotten_between(w0, w1)
        sections = cut(mine, t, day_over, [e for _, e in forgotten])
        rows = self.a.note_rows(w0, w1)
        states = [(s, self._state(s, rows, t)) for s in sections]
        notes = [r["note"] for r in rows if r["deletedAt"] is None and r["note"] is not None
                 and day_key(r["startMs"], tz_at(r["startMs"])) == day]
        mark = self._digest_mark(day)
        return DayPlan(day, day_over, states, notes, tz_at, bool(notes) and (mark is None or mark[0] != fingerprint(notes)))

    def _state(self, s: Section, rows: list[dict], t: int) -> str:
        if not s.closed:
            return OPEN
        over = [r for r in rows if r["startMs"] < s.end and r["endMs"] > s.start]
        if any(r["deletedAt"] is not None or r["userEdited"] for r in over):
            return KEPT
        if not worth_a_note(s):
            return SHORT
        settled = not s.awaiting or t - s.end >= REFRESH_WAIT_MS
        exact = over[0] if len(over) == 1 and over[0]["startMs"] == s.start and over[0]["endMs"] == s.end else None
        if exact is not None:
            n = exact["note"] or {}
            if n.get("provisional") and exact["origin"] != "pc":
                return TODO                                   # 手机的临时稿:换成电脑的正式版(NOTE-12)
            improved = s.stamp > int(n.get("sourceStamp") or 0) and settled
            return TODO if improved else NOTED
        if over:
            return TODO                                       # 以前按别的分法写的:换掉
        book = self.a.book(s.start, s.end)
        if book and book["outcome"] == "empty" and not (s.stamp > book["sourceStamp"] and settled):
            return EMPTY
        if book and book["outcome"] == "failed" and t < book["triedAt"] + retry_delay(book["attempts"]):
            return WAITING
        return TODO

    def run_day(self, day: str, limit: int = 1_000) -> tuple[DayReport, DayPlan]:
        plan = self.plan(day)
        rep = DayReport(day)
        unusable = 0
        for s, state in plan.sections:
            if state != TODO:
                continue
            if rep.written + rep.empty + rep.failed + rep.kept >= limit:
                break
            outcome, why, calls = self._write_note(s)
            rep.calls += calls
            rep.fallbacks += max(0, calls - 1)
            if outcome == "written":
                rep.written += 1
            elif outcome == "empty":
                rep.empty += 1
            elif outcome == "kept":
                rep.kept += 1
            elif outcome in ("unreadable", "ran_out"):
                # 两种都是"问到了,答复不能用":一两段可能是那段内容的问题;多了多半是模型 / 设置的问题,别再白跑。
                # 用完 token 的一段已经问过两次(第二次关了思考),一直用完的模型服务这样每轮最多白问 2×MAX_UNREADABLE 次;
                # 那些段按失败记账,隔一阵(10 分钟起,最多 2 小时)才再试
                rep.failed += 1
                unusable += 1
                if outcome == "ran_out":
                    rep.ran_out += 1
                if unusable >= MAX_UNREADABLE:
                    # 两种各几段都写上(不一定挨着;只看最后一段会把"读不懂"说成"用完了 token")
                    rep.stopped_by = (f"一天里 {unusable} 段答复不能用(不是约定的格式 {unusable - rep.ran_out} 段、"
                                      f"用完了 token {rep.ran_out} 段;最后一段:{why})")
                    break
            else:
                rep.failed += 1
                rep.stopped_by = why
                break
        after = self.plan(day)
        if rep.stopped_by is None:
            rep.digest = self._write_digest(after)
            if rep.digest in ("written", "kept", "failed"):
                rep.calls += 1 + self._digest_fallback
                rep.fallbacks += self._digest_fallback
            after = self.plan(day)
        rep.remaining = after.count(TODO)
        return rep, after

    def _write_note(self, s: Section) -> tuple[str, str | None, int]:
        """返回(结果, 原因, 问了几次模型)。结果:written / empty / kept / unreadable / ran_out / failed。

        答复用完了 token(finish_reason 是 length)又读不出一条答复时,关掉思考再问这一段一次:
        会思考的模型常把 token 全花在思考上,关了思考几秒钟就答完(实测 ornith-35b)。重问还是用完了,记成 RAN_OUT,
        和"读不懂"(答复里没有 JSON 对象之类)分开记。"""
        if self.a.forgotten_overlaps(s.start, s.end):
            return "kept", None, 0
        times = [l.start for l in s.spoken]
        calls = 0
        try:
            aac = [t for t in self.a.assistant_turns(s.start, s.end + AAC_TAIL_MS)
                   if int(t["startMs"]) <= s.end or (t.get("replyToStartMs") is not None and s.start <= int(t["replyToStartMs"]) <= s.end)]
            user = note_user(s, aac)
            calls += 1
            reply = _as_reply(self.ask(self.note_system, user))
            if self.a.forgotten_overlaps(s.start, s.end):    # 问模型的这段时间里忘掉了:答复扔掉,也不再重问
                return "kept", None, calls
            draft = parse_note(reply.text, times)
            ran_out_why = None
            if draft["kind"] == "unreadable" and reply.ran_out:
                calls += 1                                   # 先算上:重问时出错(ModelError)也是发出去了一次
                again = _as_reply(self.ask(self.note_system, user, thinking=False))
                if again is None:                            # 模型服务关不了思考:没发请求,不算一次
                    calls -= 1
                if self.a.forgotten_overlaps(s.start, s.end):
                    return "kept", None, calls
                if again is None:
                    ran_out_why = RAN_OUT_NO_SWITCH
                else:
                    reply = again
                    draft = parse_note(reply.text, times)
                    ran_out_why = RAN_OUT if reply.ran_out else None
        except ModelError as e:
            why = str(e)[:200]
            self._book(s, "failed", why)
            return "failed", why, calls
        if draft["kind"] == "unreadable":
            why = ran_out_why or draft["why"]
            self._book(s, "failed", why)
            return ("ran_out" if ran_out_why else "unreadable"), why, calls
        if draft["kind"] == "nothing":
            self._book(s, "empty", None)
            return "empty", None, calls
        rows = [r for r in self.a.note_rows(s.start, s.end)]
        exact = next((r for r in rows if r["startMs"] == s.start and r["endMs"] == s.end and r["deletedAt"] is None), None)
        old_items = [i for r in rows if r["note"] for i in r["note"].get("items") or []]
        t = self.now()
        nid = exact["id"] if exact else self.new_id()
        note = {
            "id": nid, "startMs": s.start, "endMs": s.end, "title": draft["title"], "summary": draft["summary"],
            "language": draft["language"], "sourceStamp": s.stamp, "generator": reply.source, "promptVersion": NOTE_VERSION,
            "provisional": False, "userEdited": False,
            "createdAt": (exact["note"] or {}).get("createdAt", t) if exact else t, "updatedAt": t,
            "items": merge_items(draft["items"], old_items, self.new_id),
        }
        ok = self.a.save_pc_note(note, [r["id"] for r in rows])
        return ("written", None, calls) if ok else ("kept", None, calls)

    def _book(self, s: Section, outcome: str, detail: str | None):
        before = self.a.book(s.start, s.end)
        attempts = ((before or {}).get("attempts", 0) if (before or {}).get("outcome") == "failed" else 0) + 1 if outcome == "failed" else 0
        self.a.put_book(s.start, s.end, outcome, s.stamp, attempts, detail)

    def _digest_mark(self, day: str) -> tuple[str, int] | None:
        v = self.a.meta(f"digest:{day}")
        if not v:
            return None
        fp, _, at = v.partition("@")
        return fp, int(at or 0)

    def _write_digest(self, plan: DayPlan) -> str:
        """日摘要。答复用完了 token(会被截断,或者是空的)就关掉思考再问一次;还是用完了算没写成(不存半截的摘要)。"""
        self._digest_fallback = 0
        notes = plan.notes
        if not notes:
            return "no_notes"
        print_ = fingerprint(notes)
        mark = self._digest_mark(plan.day)
        if mark and mark[0] == print_:
            return "not_due"
        if plan.count(TODO) > 0 or plan.count(OPEN) > 0:
            return "not_due"
        if not plan.day_over and self.now() - (mark[1] if mark else 0) < DIGEST_MIN_INTERVAL_MS:
            return "not_due"
        row = self.a.page_row("day", plan.day)
        if row and (row["deletedAt"] is not None or row["userEdited"]):
            self.a.set_meta(f"digest:{plan.day}", f"{print_}@{self.now()}")
            return "kept"
        forgotten_before = self.a.forgotten_count()
        user = digest_user(plan.day, notes, plan.tz_at)
        try:
            reply = _as_reply(self.ask(self.digest_system, user))
            if reply.ran_out:
                self._digest_fallback = 1                    # 先算上:重问时出错也是发出去了一次
                reply = _as_reply(self.ask(self.digest_system, user, thinking=False))
                if reply is None:                            # 关不了思考:没发请求
                    self._digest_fallback = 0
        except ModelError:
            return "failed"
        if reply is None or reply.ran_out:
            log.info("日摘要 %s:答复用完了 token,这次不写", plan.day)
            return "failed"
        body = parse_digest(reply.text)
        if body is None:
            return "failed"
        source = reply.source
        t = self.now()
        page = {"id": row["id"] if row else self.new_id(), "kind": "day", "pageKey": plan.day, "title": plan.day, "body": body,
                "startMs": notes[0]["startMs"], "endMs": max(n["endMs"] for n in notes), "generator": source,
                "promptVersion": DIGEST_VERSION, "provisional": False, "userEdited": False, "createdAt": t, "updatedAt": t}
        if not self.a.save_pc_page(page, [n["id"] for n in notes], forgotten_before):
            return "kept"
        self.a.set_meta(f"digest:{plan.day}", f"{print_}@{t}")
        return "written"
