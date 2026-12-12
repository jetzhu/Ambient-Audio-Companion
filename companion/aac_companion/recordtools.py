"""只读的记录工具(QA-9;契约见 protocol/sync-protocol.md §4b)。和手机端 ask/AskTools.kt 是同一套:同样的工具、同样的上限、同样的取舍。

手机上的问答引擎调这些工具,在电脑上这个成员的全部记录里找材料(手机因为存储预算删掉的老记录也在)。
**全部只读**(SAFE-2):不改记录,也不往外发任何东西;绑死在钥匙认出的那个成员的归档上。

每条材料(excerpt):`{kind: sentence|item|note|day|assistant, startMs, endMs, text, label, ref, extra}`。
- ref:原话 = `<采集 id>:<相对开始 ms>`;条目 = `<笔记 id>/<条目 id>`;笔记 = 笔记 id;日摘要 = 页面 id。
- 编号(S12、I3 …)由手机在一次对话里统一分配,电脑不管。给模型看的说明文字也由手机写,电脑只回数量。
"""
from __future__ import annotations

from .archive import Archive, _live_items

SEARCH_LIMIT = 8
NOTES_LIMIT = 15
ITEMS_LIMIT = 30
CONTEXT_SENTENCES = 2
CONTEXT_WINDOW_MS = 3 * 60_000
READ_SENTENCES = 8
READ_WINDOW_MS = 10 * 60_000
NOTE_READ_MAX = 40
DAY_PREVIEW_CHARS = 600
DAY_FULL_CHARS = 3000
AROUND_MAX_WINDOW_MS = 10 * 60_000
ITEM_KINDS = ("action", "decision", "person", "fact")
SEARCH_KINDS = ("segment", "note", "page", "item", "assistant")
MAX_LIMIT = 50


def _sentence_ex(s: dict) -> dict:
    return {"kind": "sentence", "startMs": s["startMs"], "endMs": s["endMs"], "text": s["text"], "label": None, "ref": s["ref"], "extra": None}


def _note_ex(n: dict) -> dict:
    return {"kind": "note", "startMs": n["startMs"], "endMs": n["endMs"], "text": n.get("summary") or "",
            "label": n.get("title") or "", "ref": n["id"], "extra": None}


def _item_ex(n: dict, i: dict) -> dict:
    at = i.get("atMs") or n["startMs"]
    extra = [x for x in (
        f"负责人 {i['owner']}" if (i.get("owner") or "").strip() else None,
        f"截止 {i['due']}" if (i.get("due") or "").strip() else None,
        "已完成" if i.get("kind") == "action" and i.get("done") else None,
    ) if x]
    return {"kind": "item", "startMs": at, "endMs": at, "text": i.get("text") or "", "label": i.get("kind"),
            "ref": f"{n['id']}/{i['id']}", "extra": ",".join(extra) or None}


def _day_ex(p: dict, chars: int) -> dict:
    s = p.get("startMs") or p.get("updatedAt") or 0
    return {"kind": "day", "startMs": s, "endMs": p.get("endMs") or s, "text": (p.get("body") or "")[:chars],
            "label": p.get("pageKey"), "ref": p["id"], "extra": None}


def _turn_ex(t: dict) -> dict:
    """AAC 以前在对话里说的话(CONV-7):只说明 AAC 当时这样说过。"""
    return {"kind": "assistant", "startMs": int(t["startMs"]), "endMs": int(t["endMs"]), "text": t.get("text") or "",
            "label": "AAC", "ref": t["id"], "extra": None}


def _around(a: Archive, at_ms: int, n: int, window_ms: int) -> list[dict]:
    near = a.sentences_between(at_ms - window_ms, at_ms + window_ms)
    if not near:
        return []
    center = next((k for k, s in enumerate(near) if s["startMs"] >= at_ms), len(near) - 1)
    return [_sentence_ex(s) for s in near[max(0, center - n): center + n + 1]]


def _item_of(a: Archive, ref: str) -> tuple[dict, dict] | None:
    nid, _, iid = ref.partition("/")
    n = a.note(nid) if nid else None
    if not n or n.get("deletedAt") is not None:
        return None
    i = next((i for i in _live_items(n) if i.get("id") == iid), None)
    return (n, i) if i else None


def _dedupe(xs: list[dict]) -> list[dict]:
    seen, out = set(), []
    for x in xs:
        k = (x["kind"], x["ref"])
        if k not in seen:
            seen.add(k)
            out.append(x)
    return out


def search(a: Archive, query: str, mode: str, from_ms: int, to_ms: int, limit: int = SEARCH_LIMIT) -> dict:
    mode = mode if mode in ("ALL", "ANY", "LOOSE") else "ANY"
    hits = a.search(query, mode, list(SEARCH_KINDS), from_ms, to_ms, min(limit, MAX_LIMIT))
    out: list[dict] = []
    for h in hits:
        if h["kind"] == "segment":
            out += _around(a, h["timeMs"], CONTEXT_SENTENCES, CONTEXT_WINDOW_MS)
        elif h["kind"] == "item":
            got = _item_of(a, h["refId"])
            if got:
                out.append(_item_ex(*got))
        elif h["kind"] == "note":
            n = a.note(h["refId"])
            if n and n.get("deletedAt") is None:
                out.append(_note_ex(n))
        elif h["kind"] == "page":
            p = a.page_by_id(h["refId"])
            if p and p.get("kind") == "day":
                out.append(_day_ex(p, DAY_PREVIEW_CHARS))
        elif h["kind"] == "assistant":
            t = a.assistant_turn(h["refId"])
            if t:
                out.append(_turn_ex(t))
    return {"excerpts": _dedupe(out), "hits": len(hits), "truncated": False}


def list_notes(a: Archive, from_ms: int, to_ms: int, limit: int = NOTES_LIMIT) -> dict:
    notes = a.notes_overlapping(from_ms, to_ms)
    return {"excerpts": [_note_ex(n) for n in notes[:min(limit, MAX_LIMIT)]], "total": len(notes)}


def list_items(a: Archive, kind: str | None, from_ms: int, to_ms: int, limit: int = ITEMS_LIMIT) -> dict:
    kinds = (kind,) if kind in ITEM_KINDS else ITEM_KINDS
    found = []
    # 条目的时间一般在笔记的时间段里;前后放宽一天,免得漏掉
    for n in a.notes_overlapping(from_ms - 86_400_000, to_ms + 86_400_000):
        for i in _live_items(n):
            at = i.get("atMs") or n["startMs"]
            if i.get("kind") in kinds and from_ms <= at <= to_ms:
                found.append((at, i.get("position") or 0, n, i))
    found.sort(key=lambda t: (t[0], t[1]))
    return {"excerpts": [_item_ex(n, i) for _, _, n, i in found[:min(limit, MAX_LIMIT)]], "total": len(found)}


def read(a: Archive, kind: str, ref: str, start_ms: int, end_ms: int) -> dict | None:
    """读原话:原话、条目读那一刻前后;笔记读它整段时间(太长只读开头和结尾);日摘要给全文。记录不在了返回 None。"""
    if kind in ("sentence", "item"):
        # 读的是那一刻前后(和手机一样),那一句本身不在了也照样读
        return {"excerpts": _around(a, start_ms, READ_SENTENCES, READ_WINDOW_MS)}
    if kind == "note":
        n = a.note(ref)
        if not n or n.get("deletedAt") is not None:
            return None
        all_ = a.sentences_between(n["startMs"], n["endMs"] + 1)
        picked = all_ if len(all_) <= NOTE_READ_MAX else all_[:NOTE_READ_MAX // 2] + all_[-(NOTE_READ_MAX // 2):]
        return {"excerpts": [_sentence_ex(s) for s in picked]}
    if kind == "day":
        p = a.page_by_id(ref)
        return {"excerpts": [_day_ex(p, DAY_FULL_CHARS)]} if p else None
    if kind == "assistant":
        # AAC 那一刻说的话,连同它回答的那句话前后的原话
        t = a.assistant_turn(ref)
        if not t:
            return None
        asked = _around(a, int(t["replyToStartMs"]), READ_SENTENCES, READ_WINDOW_MS) if t.get("replyToStartMs") is not None else []
        return {"excerpts": asked + [_turn_ex(t)]}
    return None


def read_day(a: Archive, date: str, from_ms: int, to_ms: int) -> dict:
    p = a.page("day", date)
    if p:
        ex = _day_ex(p, DAY_FULL_CHARS)
        ex["startMs"] = p.get("startMs") or from_ms
        ex["endMs"] = p.get("endMs") or to_ms
        return {"excerpts": [ex], "digest": True}
    r = list_notes(a, from_ms, to_ms)
    return {**r, "digest": False}


def around(a: Archive, kind: str, ref: str, at_ms: int, window_ms: int) -> dict:
    """出处框用:这条材料还在不在、那一刻前后的原话。"""
    window_ms = max(0, min(window_ms, AROUND_MAX_WINDOW_MS))
    if kind == "sentence":
        there = a.sentence(ref) is not None
    elif kind == "item":
        there = _item_of(a, ref) is not None
    elif kind == "note":
        n = a.note(ref)
        there = bool(n) and n.get("deletedAt") is None
    elif kind == "day":
        there = a.page_by_id(ref) is not None
    elif kind == "assistant":
        there = a.assistant_turn(ref) is not None
    else:
        there = False
    sentences = [] if kind == "day" or not there else a.sentences_between(at_ms - window_ms, at_ms + window_ms)
    return {"exists": there, "sentences": sentences}
