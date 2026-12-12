"""导出一个成员的归档(构建顺序第 4 步第 4 段;docs/household-design.md 第 12 节)。

    python -m aac_companion people export <成员> [--out 文件.zip]

导出的是**明文**:给这个人带走(离开这台电脑、换电脑、自己留底)。zip 里:

    README.txt                说明(中英文)
    manifest.json             格式 aac-export-1、谁的、哪台电脑、什么时候、各有多少
    records/captures.jsonl    每条采集一行:时间、时区、转写段(和同步协议交上来的字段一样),音频在 zip 里的位置
    records/notes.jsonl       笔记(整条,连同条目)
    records/pages.jsonl       页面(日摘要等)
    records/links.jsonl       笔记和页面之间的链接
    records/forgotten.jsonl   忘掉过的时间段(只有时间)
    records/assistant_turns.jsonl  AAC 在对话里说的话(CONV-7);text/ 里按时间插进去,行首标"AAC:"
    text/2026-12-10.txt       每天一个文件:时刻 + 这句话(最好的那一版)
    notes/2026-12-10.md       每天一个文件:当天的摘要和笔记
    audio/2026/12/10/<采集>.opus   解密后的音频(能直接播放)

records/ 下的字段和同步协议(protocol/sync-protocol.md)交上来的一样,以后"恢复"可以原样交回去。
文件只有自己能读(0600);它是明文,用完要删,别放进会同步到别处的目录。日志里只写数量。
"""
from __future__ import annotations

import json
import os
import time
import zipfile
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

from .archive import Archive, day_key

FORMAT = "aac-export-1"
KIND_LABEL = {"person": "人物 person", "decision": "决定 decision", "action": "待办 to-do", "fact": "事实 fact"}

README = """AAC 归档导出 / AAC archive export

这是「{person}」在电脑「{computer}」上的全部记录,导出于 {when}。
This is everything the computer "{computer}" held for "{person}", exported at {when}.

text/     每天的转写(纯文本) / each day's transcript, plain text
notes/    每天的摘要和笔记(Markdown) / each day's digest and notes, Markdown
audio/    录音(Opus,能直接播放) / recordings (Opus, playable)
records/  机器读的原始记录(JSON Lines) / machine-readable records (JSON Lines)

这个文件没有加密。谁拿到都能读,用完请删掉。
This file is not encrypted. Anyone who has it can read it; delete it when you are done.
"""


def _local(ms: int, tz: str | None) -> datetime:
    zone = None
    if tz:
        try:
            zone = ZoneInfo(tz)
        except Exception:
            zone = None
    return datetime.fromtimestamp(ms / 1000, tz=zone) if zone else datetime.fromtimestamp(ms / 1000).astimezone()


def _best(seg: dict) -> str:
    q = seg.get("qwenText")
    return q if q and q.strip() else (seg.get("text") or "")


def _jl(obj) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":")) + "\n"


def default_name(person: str, now: float | None = None) -> str:
    safe = "".join(c if c.isalnum() or c in "-_" else "_" for c in person)[:40] or "person"
    return f"aac-export-{safe}-{time.strftime('%Y%m%d-%H%M', time.localtime(now))}.zip"


def export_archive(archive: Archive, out: Path, person: str, computer: str) -> dict:
    """把这份归档写成一个 zip。返回数量(只有数字)。写到临时文件,写完才改名,中途失败不留半个文件。"""
    out = Path(out)
    tmp = out.with_name(out.name + f".part{os.getpid()}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    os.close(fd)
    counts = {"captures": 0, "segments": 0, "audio": 0, "audioBytes": 0, "notes": 0, "pages": 0, "links": 0, "forgotten": 0,
              "assistantTurns": 0}
    try:
        with zipfile.ZipFile(tmp, "w", compression=zipfile.ZIP_DEFLATED) as z:
            _write_all(archive, z, counts)
            when = time.strftime("%Y-%m-%d %H:%M")
            z.writestr("README.txt", README.format(person=person, computer=computer, when=when))
            stats = archive.stats()
            z.writestr("manifest.json", json.dumps({
                "format": FORMAT, "person": person, "computer": computer, "exportedAt": int(time.time() * 1000),
                "firstMs": stats["firstMs"], "lastMs": stats["lastMs"], "counts": counts,
            }, ensure_ascii=False, indent=2) + "\n")
        os.chmod(tmp, 0o600)
        os.replace(tmp, out)
    except BaseException:
        try:
            tmp.unlink()
        except FileNotFoundError:
            pass
        raise
    return counts


def _write_all(a: Archive, z: zipfile.ZipFile, counts: dict) -> None:
    with a.lock:
        caps = a.db.execute(
            "SELECT id, device_id, start_ms, end_ms, duration_ms, time_zone, sample_rate, bitrate_bps, audio_path, audio_size "
            "FROM captures ORDER BY start_ms").fetchall()
    days_text: dict[str, list[tuple[int, str]]] = {}
    cap_lines: list[str] = []          # 只有文字,放内存里;音频一段一段直接进 zip
    for cid, dev, start, end, dur, tz, rate, bps, apath, asize in caps:
        segs = a.segments(cid)
        audio_name = None
        if apath:
            blob = a.audio(cid)
            if blob is not None:
                t = _local(start, tz)
                audio_name = f"audio/{t:%Y/%m/%d}/{cid}.opus"
                z.writestr(zipfile.ZipInfo(audio_name, date_time=t.timetuple()[:6]), blob, compress_type=zipfile.ZIP_STORED)
                counts["audio"] += 1
                counts["audioBytes"] += len(blob)
        cap_lines.append(_jl({"id": cid, "deviceId": dev, "startTime": start, "endTime": end, "durationMs": dur,
                              "timeZone": tz, "sampleRate": rate, "bitrateBps": bps, "audioFile": audio_name,
                              "segments": segs}))
        counts["captures"] += 1
        counts["segments"] += len(segs)
        for s in segs:
            text = _best(s).strip()
            if text:
                at = start + int(s["startMs"])
                days_text.setdefault(day_key(at, tz), []).append((at, f"{_local(at, tz):%H:%M:%S}  {text}"))
    z.writestr("records/captures.jsonl", "".join(cap_lines))
    # AAC 说的话:按时间插进每天的文本,行首标 AAC(不是在场的人说的)
    turns = a.assistant_turns()
    for t in turns:
        at = int(t["startMs"])
        with a.lock:
            tz = a._tz_at(at)
        text = " ".join(str(t.get("text") or "").split())
        if text:
            days_text.setdefault(day_key(at, tz), []).append((at, f"{_local(at, tz):%H:%M:%S}  AAC:{text}"))
    z.writestr("records/assistant_turns.jsonl", "".join(_jl(t) for t in turns))
    counts["assistantTurns"] = len(turns)
    for day, lines in sorted(days_text.items()):
        z.writestr(f"text/{day}.txt", "".join(line + "\n" for _, line in sorted(lines)))

    with a.lock:
        note_rows = a.db.execute(
            "SELECT id, body FROM notes WHERE deleted_at IS NULL AND body IS NOT NULL ORDER BY start_ms").fetchall()
        page_rows = a.db.execute(
            "SELECT id, body FROM pages WHERE deleted_at IS NULL AND body IS NOT NULL ORDER BY start_ms").fetchall()
        links = a.db.execute("SELECT from_kind, from_id, relation, to_kind, to_id FROM links").fetchall()
        forgotten = a.db.execute("SELECT id, start_ms, end_ms, created_at FROM forgotten ORDER BY start_ms").fetchall()
    notes = [a._dec(b, f"note/{nid}") for nid, b in note_rows]
    pages = [a._dec(b, f"page/{pid}") for pid, b in page_rows]
    z.writestr("records/notes.jsonl", "".join(_jl(n) for n in notes))
    z.writestr("records/pages.jsonl", "".join(_jl(p) for p in pages))
    z.writestr("records/links.jsonl", "".join(
        _jl({"fromKind": r[0], "fromId": r[1], "relation": r[2], "toKind": r[3], "toId": r[4]}) for r in links))
    z.writestr("records/forgotten.jsonl", "".join(
        _jl({"id": r[0], "startMs": r[1], "endMs": r[2], "createdAt": r[3]}) for r in forgotten))
    counts.update(notes=len(notes), pages=len(pages), links=len(links), forgotten=len(forgotten))

    # 每天一个 Markdown:先摘要,再按时间排的笔记
    by_day: dict[str, dict] = {}
    for p in pages:
        if p.get("kind") == "day" and p.get("pageKey"):
            by_day.setdefault(p["pageKey"], {"digest": None, "notes": []})["digest"] = p
    for n in notes:
        tz = a._tz_at(int(n["startMs"]))
        by_day.setdefault(day_key(int(n["startMs"]), tz), {"digest": None, "notes": []})["notes"].append((n, tz))
    for day, v in sorted(by_day.items()):
        z.writestr(f"notes/{day}.md", _day_md(day, v["digest"], v["notes"]))


def _day_md(day: str, digest: dict | None, notes: list[tuple[dict, str | None]]) -> str:
    out = [f"# {day}\n"]
    if digest and (digest.get("body") or "").strip():
        out.append(f"\n## 当天摘要 / Daily digest\n\n{digest['body'].strip()}\n")
    for n, tz in notes:
        t0, t1 = _local(int(n["startMs"]), tz), _local(int(n["endMs"]), tz)
        out.append(f"\n## {t0:%H:%M}–{t1:%H:%M}  {n.get('title') or ''}\n")
        if (n.get("summary") or "").strip():
            out.append(f"\n{n['summary'].strip()}\n")
        items = sorted((i for i in n.get("items") or [] if not i.get("dismissed")), key=lambda i: i.get("position") or 0)
        if items:
            out.append("\n")
        for it in items:
            extra = []
            if it.get("owner"):
                extra.append(str(it["owner"]))
            if it.get("due"):
                extra.append(str(it["due"]))
            box = ("[x] " if it.get("done") else "[ ] ") if it.get("kind") == "action" else ""
            tail = f"({', '.join(extra)})" if extra else ""
            out.append(f"- {box}{KIND_LABEL.get(it.get('kind'), it.get('kind'))}:{(it.get('text') or '').strip()}{tail}\n")
    return "".join(out)
