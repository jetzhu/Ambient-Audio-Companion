"""每个成员一份归档和同步(构建顺序第 4 步第 2 段):加密落盘、采集和转写段、音频一块一块传(断了接着传)、
忘掉一段时间、笔记和页面的规则、成员之间分开。
跑法:
    cd companion
    .venv/bin/python tests/archive_test.py
全在临时目录里,不碰 companion/data。
"""
from __future__ import annotations

import hashlib
import os
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion.archive import Archive, day_key  # noqa: E402
from aac_companion.household import Registry, http_token_of  # noqa: E402

passed = 0
T0 = 1_765_270_800_000          # 2025-12-09 09:00 UTC(北京时间 17:00)
SECRET_WORDS = "预算三十万交给李工"


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def tmpdir() -> Path:
    return Path(tempfile.mkdtemp(prefix="aac-archive-"))


def capture(cid: str, start: int, minutes: int = 3, texts=(SECRET_WORDS, "下周五之前给我"), has_audio=True) -> dict:
    segs = [{"startMs": i * 20_000, "endMs": i * 20_000 + 15_000, "text": t, "language": "zh", "engine": "sherpa"}
            for i, t in enumerate(texts)]
    return {"id": cid, "startTime": start, "endTime": start + minutes * 60_000, "durationMs": minutes * 60_000,
            "timeZone": "Asia/Shanghai", "sampleRate": 16000, "bitrateBps": 24000, "hasAudio": has_audio, "segments": segs}


def all_bytes(root: Path) -> bytes:
    out = b""
    for p in root.rglob("*"):
        if p.is_file():
            out += p.read_bytes()
    return out


def test_archive() -> None:
    print("归档")
    d = tmpdir()
    a = Archive(d, "p1")
    r = a.put_captures("dev1", [capture("c1", T0)])
    check("采集和转写段收下了;有音频要传", r[0].text == "ok" and r[0].audio == "need")
    check("转写段解得开,时间对", [s["text"] for s in a.segments("c1")] == [SECRET_WORDS, "下周五之前给我"])
    a.put_captures("dev1", [capture("c1", T0, texts=("重转后的一句",))])
    check("同一条采集再交一次:句子和手机的字跟着手机换", [s["text"] for s in a.segments("c1")] == ["重转后的一句"])
    a.put_captures("dev1", [capture("c1", T0)])

    # 音频:三块,中途"断了"再接着传
    audio = os.urandom(2_500_000) + "音频里的话".encode()
    sha = hashlib.sha256(audio).hexdigest()
    n = len(audio)
    r = a.put_audio_chunk("c1", 0, n, sha, audio[:1_000_000])
    check("第一块收下", r == {"received": 1_000_000, "done": False})
    r = a.put_audio_chunk("c1", 0, n, sha, audio[:1_000_000])
    check("断了以后从头重发:告诉它从哪里接着传", r == {"error": "offset", "received": 1_000_000})
    a.put_audio_chunk("c1", 1_000_000, n, sha, audio[1_000_000:2_000_000])
    r = a.put_audio_chunk("c1", 2_000_000, n, sha, audio[2_000_000:])
    check("收齐、校验和对上", r == {"received": n, "done": True})
    check("取出来和原来一样", a.audio("c1") == audio)
    check("再交一次采集:音频已经有了", a.put_captures("dev1", [capture("c1", T0)])[0].audio == "have")
    check("没有正在传的残片", not any((a.root / "incoming").glob("*")))

    a.put_captures("dev1", [capture("c2", T0 + 3_600_000)])
    bad = os.urandom(1000)
    r = a.put_audio_chunk("c2", 0, 1000, "0" * 64, bad)
    check("校验和对不上:扔掉重来", r.get("error") == "checksum" and a.audio("c2") is None)
    check("还没交采集就传音频:不收", a.put_audio_chunk("cX", 0, 10, "0" * 64, b"x" * 10).get("error") == "unknown_capture")

    # 加密落盘:库文件、音频、残片里都搜不到原话
    a.put_audio_chunk("c2", 0, 2000, hashlib.sha256(b"y" * 2000).hexdigest(), b"y" * 1000)   # 留一块残片
    raw = all_bytes(a.root)
    check("盘上搜不到转写的原话(库文件和日志里都是密文)", SECRET_WORDS.encode() not in raw)
    check("盘上搜不到音频的原样", "音频里的话".encode() not in raw and b"y" * 1000 not in raw)
    check("目录和文件只有自己能读", (os.stat(a.root).st_mode & 0o077) == 0
          and (os.stat(a.root / "records.sqlite").st_mode & 0o077) == 0 and (os.stat(d / "archive.key").st_mode & 0o077) == 0)
    a.close()
    b = Archive(d, "p1")
    check("重新打开:密钥和内容都还在", [s["text"] for s in b.segments("c1")][0] == SECRET_WORDS and b.audio("c1") == audio)
    other = Archive(d, "p2")
    check("两个成员的数据密钥不一样", other.key != b.key)
    b.close()
    other.close()


def test_forget() -> None:
    print("忘掉一段时间(records.md §5a,电脑这一份)")
    d = tmpdir()
    a = Archive(d, "p1")
    a.put_captures("dev1", [capture("c1", T0), capture("c2", T0 + 10 * 60_000, texts=("后面的话",))])
    audio = b"z" * 5000
    sha = hashlib.sha256(audio).hexdigest()
    a.put_audio_chunk("c1", 0, 5000, sha, audio)
    a.put_audio_chunk("c2", 0, 5000, sha, audio)
    day = day_key(T0, "Asia/Shanghai")
    note = {"id": "n1", "startMs": T0, "endMs": T0 + 60_000, "title": "预算", "summary": SECRET_WORDS,
            "updatedAt": 10, "userEdited": True, "items": []}
    later = {"id": "n2", "startMs": T0 + 10 * 60_000, "endMs": T0 + 12 * 60_000, "title": "后面", "summary": "x",
             "updatedAt": 10, "items": []}
    page = {"id": "pg1", "kind": "day", "pageKey": day, "title": day, "body": "今天:" + SECRET_WORDS, "updatedAt": 10}
    a.put_records([note, later], [page], [{"fromKind": "page", "fromId": "pg1", "relation": "contains", "toKind": "note", "toId": "n1"}])

    # 忘掉第一段采集里第一句话的那 10 秒
    done = a.forget([{"id": "f1", "startMs": T0 + 5_000, "endMs": T0 + 10_000, "createdAt": 1}])
    check("照办了,回执带着记号的 id", done == ["f1"])
    check("碰到的那句删了,没碰到的留着", [s["text"] for s in a.segments("c1")] == ["下周五之前给我"])
    check("碰到的那片音频整片删了;别的不动", a.audio("c1") is None and a.audio("c2") == audio)
    check("重叠的笔记删了(用户改过的也删,不留墓碑);不重叠的留着", a.note("n1") is None and a.note("n2") is not None)
    s = a.stats()
    check("那天的日页面拿掉,等手机重写", s["pages"] == 0)
    check("同一个记号再交一次:照样回执,不重复做", a.forget([{"id": "f1", "startMs": T0 + 5_000, "endMs": T0 + 10_000}]) == ["f1"])

    # 之后不许再出现
    r = a.put_captures("dev1", [capture("c1", T0)])
    check("晚到的同一条采集:落在忘掉的时间里的那句不收", [x["text"] for x in a.segments("c1")] == ["下周五之前给我"])
    check("……它的音频也不再收", r[0].audio == "forgotten"
          and a.put_audio_chunk("c1", 0, 5000, sha, audio).get("error") == "forgotten")
    r = a.put_records([dict(note, id="n3", userEdited=False, updatedAt=20)], [], [])
    check("和忘掉的时间重叠的笔记不收", r["notes"][0]["result"] == "forgotten" and a.note("n3") is None)
    a.forget([{"id": "f2", "startMs": T0 + 10 * 60_000 - 1, "endMs": T0 + 14 * 60_000}])
    check("整条采集都在忘掉的时间里:没音频也没转写了,这一行也删", a.stats()["captures"] == 1)
    check("整条落在忘掉的时间里的采集:不收", a.put_captures("dev1", [capture("c9", T0 + 11 * 60_000, minutes=1)])[0].text == "forgotten")
    raw = all_bytes(a.root)
    check("盘上搜不到被忘掉的那句(本来也是密文;删掉的页写零)", SECRET_WORDS.encode() not in raw)
    a.close()


def test_records() -> None:
    print("笔记和页面(records.md §5 规则 1、2、6)")
    d = tmpdir()
    a = Archive(d, "p1")
    gen = lambda nid, s, e, u=1, **kw: {"id": nid, "startMs": s, "endMs": e, "title": nid, "summary": "", "updatedAt": u, "items": [], **kw}
    a.put_records([gen("a", 0, 100), gen("b", 100, 200), gen("u", 200, 300, userEdited=True)], [], [])
    r = a.put_records([gen("c", 50, 250, u=2)], [], [])
    check("新笔记替换和它严格重叠的生成的旧笔记;用户改过的不动", r["notes"][0]["result"] == "ok"
          and a.note("a") is None and a.note("b") is None and a.note("u") is not None)
    check("旧版本晚到:不覆盖新的", a.put_records([gen("c", 50, 250, u=1)], [], [])["notes"][0]["result"] == "stale")
    a.put_records([{"id": "c", "startMs": 50, "endMs": 250, "updatedAt": 3, "deletedAt": 3}], [], [])
    check("墓碑:内容清掉,只留时间和删除时间", a.note("c") == {"id": "c", "deletedAt": 3})
    a.put_records([], [{"id": "p1", "kind": "day", "pageKey": "2026-12-09", "title": "t", "body": "b", "updatedAt": 1}], [])
    a.put_records([], [{"id": "p2", "kind": "day", "pageKey": "2026-12-09", "title": "t", "body": "b2", "updatedAt": 2}], [])
    check("同一天的日页面换了 id:旧的那页拿掉", a.stats()["pages"] == 1)
    a.close()


def test_endpoints() -> None:
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.server import create_app

    print("同步端点(前门)")
    d = tmpdir()
    cfg = load(d)
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    c = TestClient(create_app(cfg, registry=reg))
    with c:
        M = {"Authorization": f"Bearer {http_token_of(mk)}"}
        D = {"Authorization": f"Bearer {http_token_of(dk)}"}
        r = c.post("/v1/sync/hello", headers=M)
        check("hello:有归档、电脑和成员的名字、一块多大", r.status_code == 200 and r.json()["archive"] == 1
              and r.json()["person"] == "妈妈" and r.json()["max_chunk"] == 1024 * 1024)
        check("没带钥匙:401", c.post("/v1/sync/hello").status_code == 401)
        r = c.post("/v1/sync/captures", headers=M, json={"captures": [capture("c1", T0)]})
        check("交采集", r.status_code == 200 and r.json()["results"] == [{"id": "c1", "text": "ok", "audio": "need"}])
        audio = b"a" * 3000
        sha = hashlib.sha256(audio).hexdigest()
        check("爸爸还没 hello(没有归档):交东西 409,不替他建", c.post("/v1/sync/captures", headers=D,
              json={"captures": [capture("d0", T0)]}).status_code == 409 and not c.app.state.archives.exists(dad.id))
        c.post("/v1/sync/hello", headers=D)
        r = c.post(f"/v1/sync/audio?capture=c1&offset=0&total=3000&sha256={sha}", headers=M, content=audio[:1000])
        check("传音频第一块", r.status_code == 200 and r.json()["received"] == 1000)
        r = c.post(f"/v1/sync/audio?capture=c1&offset=0&total=3000&sha256={sha}", headers=M, content=audio[:1000])
        check("位置不对:409,带着从哪里接着传", r.status_code == 409 and r.json()["received"] == 1000)
        r = c.post(f"/v1/sync/audio?capture=c1&offset=1000&total=3000&sha256={sha}", headers=M, content=audio[1000:])
        check("收齐", r.status_code == 200 and r.json()["done"] is True)
        r = c.post("/v1/sync/audio?capture=c1&offset=0&total=3000&sha256=" + sha, headers=D, content=audio)
        check("爸爸的手机传同一个 id 的音频:在爸爸的归档里找不到这条采集(404),碰不到妈妈的", r.status_code == 404)
        c.post("/v1/sync/captures", headers=D, json={"captures": [capture("d1", T0, texts=("爸爸的话",))]})
        ma, da = c.app.state.archives.get(mom.id), c.app.state.archives.get(dad.id)
        check("记录在各自的目录里", ma.stats()["captures"] == 1 and da.stats()["captures"] == 1
              and [s["text"] for s in da.segments("d1")] == ["爸爸的话"] and da.segments("c1") == [])
        r = c.post("/v1/sync/forget", headers=D, json={"spans": [{"id": "f1", "startMs": T0, "endMs": T0 + 60_000}]})
        check("爸爸忘掉一段:只删爸爸的", r.json()["applied"] == ["f1"] and da.segments("d1") == []
              and len(ma.segments("c1")) == 2)
        r = c.post("/v1/sync/records", headers=M, json={"notes": [{"id": "n1", "startMs": T0, "endMs": T0 + 1, "title": "t",
                                                                   "summary": "s", "updatedAt": 1, "items": []}], "pages": []})
        check("交笔记", r.status_code == 200 and r.json()["notes"][0]["result"] == "ok")
        check("格式不对:400", c.post("/v1/sync/captures", headers=M, json={"captures": [{"id": "../x"}]}).status_code == 400
              and c.post("/v1/sync/captures", headers=M, content=b"not json").status_code == 400
              and c.post("/v1/sync/captures", headers=M, json={"captures": [{"id": "x"}]}).status_code == 400)
        check("一批太多:400", c.post("/v1/sync/captures", headers=M,
                                     json={"captures": [capture(f"c{i}", T0) for i in range(201)]}).status_code == 400)
        check("盘上搜不到妈妈的原话", SECRET_WORDS.encode() not in all_bytes(d / "people"))


def test_day_key() -> None:
    print("哪一天(凌晨 4 点换天,和手机端 DayClock 一样)")
    sh_0330 = 1_765_308_600_000   # 2025-12-10 03:30 北京时间
    check("凌晨 3:30 算前一天", day_key(sh_0330, "Asia/Shanghai") == "2025-12-09")
    check("凌晨 4:30 算当天", day_key(sh_0330 + 3_600_000, "Asia/Shanghai") == "2025-12-10")
    check("按录的时候的时区算(同一刻在伦敦还是 9 号晚上)", day_key(sh_0330 + 3_600_000, "Europe/London") == "2025-12-09")


def test_assistant_turns() -> None:
    print("AAC 在对话里说的话(CONV-7、CONV-15)")
    d = tmpdir()
    a = Archive(d, "p1")
    a.put_captures("dev1", [capture("c1", T0, minutes=30)])
    M = 60_000

    def turn(tid, start, thread="t1", seq=1, reply=None, sources=(), text=None, u=1):
        return {"id": tid, "threadId": thread, "seq": seq, "startMs": start, "endMs": start + 5_000,
                "replyToStartMs": reply[0] if reply else None, "replyToEndMs": reply[1] if reply else None,
                "text": text or f"AAC 答的 {tid}", "language": "zh", "spoken": True, "interrupted": False,
                "lookedUp": bool(sources), "sources": [list(x) for x in sources], "generator": "LOCAL/m",
                "updatedAt": u, "createdAt": u}

    r = a.put_records([], [], [], [
        turn("inside", T0 + 12 * M, text="AAC:" + SECRET_WORDS),
        turn("answers", T0 + 25 * M, thread="t2", reply=(T0 + 19 * M, T0 + 20 * M + 30_000)),
        turn("after", T0 + 26 * M, thread="t2", seq=2),
        turn("before", T0 + 5 * M, thread="t2", seq=0),
        turn("recap", T0 + 2 * 24 * 60 * M, thread="y", sources=[(T0 + 11 * M, T0 + 12 * M)]),
        turn("cites-recap", T0 + 3 * 24 * 60 * M, thread="z", sources=[(T0 + 2 * 24 * 60 * M + 1000, T0 + 2 * 24 * 60 * M + 2000)]),
        turn("unrelated", T0 + 40 * M, thread="t3"),
    ])
    check("收下了,每条都有回执", [x["result"] for x in r["assistantTurns"]] == ["ok"] * 7 and a.stats()["assistantTurns"] == 7)
    check("旧版本晚到:不覆盖新的", a.put_records([], [], [], [turn("inside", T0 + 12 * M, u=0)])["assistantTurns"][0]["result"] == "stale")
    check("盘上是密文", SECRET_WORDS.encode() not in all_bytes(a.root))
    a.put_records([{"id": "n-recap", "startMs": T0 + 2 * 24 * 60 * M - M, "endMs": T0 + 2 * 24 * 60 * M + M, "title": "问 AAC",
                    "summary": "x", "updatedAt": 1, "items": []}], [], [])

    a.forget([{"id": "f1", "startMs": T0 + 10 * M, "endMs": T0 + 20 * M}])
    left = sorted(t["id"] for t in a.assistant_turns())
    check("五条规则:说在里面的、回答这一段的、同一条线后面的、看过这一段的、看过被删那条的,都删了",
          left == ["before", "unrelated"])
    check("写到被删的那条 AAC 的话的笔记一起删", a.note("n-recap") is None)
    r = a.put_records([], [], [], [turn("late", T0 + 50 * M, sources=[(T0 + 15 * M, T0 + 16 * M)])])
    check("之后再交看过忘掉那一段的:不收", r["assistantTurns"][0]["result"] == "forgotten")
    a.close()


def test_stub_cleanup() -> None:
    print("占位字(老版本电脑的 [stub transcription …]):升级后清一次,以后不收(9.1、9.2)")
    d = tmpdir()
    a = Archive(d, "p1")
    check("新归档打开时也记上清过了(0 句)", a.stub_cleaned()["n"] == 0 and a.stub_cleaned_now == 0)
    a.put_captures("dev1", [capture("c1", T0, texts=("一", "二", "三", "四"))])
    # 以前收下的:绕过收的那一关,直接写密文(老版本前门就是这样收下的)
    rows = {r[0]: r for r in a.db.execute("SELECT start_ms, body FROM segments WHERE capture_id='c1'")}
    raw = {0: ("[stub transcription 4.2s]", "pc-only"), 20_000: ("  [stub transcription 1.0s]", "cloud-chain"),
           40_000: ("[stubborn] 真的字", "pc/sensevoice-small")}
    for s0, (q, eng) in raw.items():
        seg = a._dec(rows[s0][1], f"seg/c1/{s0}")
        seg.update(qwenText=q, qwenEngine=eng, qwenAt=T0 + 1, needsQwen=True)
        a.db.execute("UPDATE segments SET body=? WHERE capture_id='c1' AND start_ms=?", (a._enc(seg, f"seg/c1/{s0}"), s0))
    # 第一遍的 text 是占位字(老版本手机的"实时云端"先问电脑,存下了占位引擎回的字;qwenText 是空的)
    seg = a._dec(rows[60_000][1], "seg/c1/60000")
    seg.update(text="[stub transcription 2.0s]", engine="cloud-live", qwenText=None, needsQwen=False)
    a.db.execute("UPDATE segments SET body=? WHERE capture_id='c1' AND start_ms=60000", (a._enc(seg, "seg/c1/60000"), ))
    a.db.execute("DELETE FROM meta WHERE k='stub_cleaned'")
    a.db.execute("DELETE FROM dirty_days")
    a.close()
    b = Archive(d, "p1")
    segs = b.segments("c1")
    check("占位字的两句:重转的三样都清掉了,needsQwen 留着", all(segs[i][k] is None for i in (0, 1) for k in ("qwenText", "qwenEngine", "qwenAt"))
          and segs[0]["needsQwen"] is True and segs[0]["text"] == "一")
    check("真的字(只是碰巧以 [stub 开头)没动", segs[2]["qwenText"] == "[stubborn] 真的字" and segs[2]["qwenEngine"] == "pc/sensevoice-small")
    check("第一遍的 text 是占位字:清成空的,needsQwen 记成要重转,别的不动",
          segs[3]["text"] == "" and segs[3]["needsQwen"] is True and segs[3]["engine"] == "cloud-live" and segs[3]["qwenText"] is None)
    check("记下清了 3 句", b.stub_cleaned()["n"] == 3 and b.stub_cleaned_now == 3)
    check("seg_changes 记了这条采集(一条)", b.db.execute("SELECT capture_id FROM seg_changes").fetchall() == [("c1",)])
    check("那一天标脏了(笔记那边会再看)", [x[0] for x in b.dirty_days()] == [day_key(T0, "Asia/Shanghai")])
    check("检索里搜不到占位字", b.search("transcription", "ANY", ["segment"], 0, 2**62, 10) == [])
    b.close()
    c = Archive(d, "p1")
    check("再打开:不再清,数不变", c.stub_cleaned()["n"] == 3 and c.stub_cleaned_now == 0
          and c.db.execute("SELECT COUNT(*) FROM seg_changes").fetchone()[0] == 1)
    cap = capture("c2", T0 + 3_600_000, texts=("甲", "乙", "[stub transcription 1.5s]"))
    cap["segments"][0].update(qwenText="[stub transcription 2.0s]", qwenEngine="pc-only", qwenAt=5)
    cap["segments"][1].update(qwenText="真的重转", qwenEngine="pc/sensevoice-small", qwenAt=6)
    c.put_captures("dev1", [cap])
    s2 = c.segments("c2")
    check("手机再交来的占位字:不收(三样都当没有)", (s2[0]["qwenText"], s2[0]["qwenEngine"], s2[0]["qwenAt"]) == (None, None, None))
    check("真的重转照收", (s2[1]["qwenText"], s2[1]["qwenEngine"], s2[1]["qwenAt"]) == ("真的重转", "pc/sensevoice-small", 6))
    check("手机再交来第一遍 text 是占位字:不收(清空,记成要重转)", s2[2]["text"] == "" and s2[2]["needsQwen"] is True
          and s2[0]["text"] == "甲")
    check("检索里还是搜不到占位字", c.search("transcription", "ANY", ["segment"], 0, 2**62, 10) == [])
    c.close()


if __name__ == "__main__":
    test_stub_cleanup()
    test_day_key()
    test_assistant_turns()
    test_archive()
    test_forget()
    test_records()
    test_endpoints()
    print(f"✅ 归档和同步测试全部通过({passed} 项)")
