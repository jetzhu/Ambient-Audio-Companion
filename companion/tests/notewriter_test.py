"""电脑写笔记(构建顺序第 4 步第 3 段,NOTE-11、NOTE-12):切段、读答复、条目标识和手机一致、整天写笔记和日摘要、
用户改过的不碰、手机临时稿被换掉、手机后到的临时稿不收、忘掉、失败重试、取回(pull)、成员之间分开、提示词两端一致;
会思考的模型:请求带思考上限、模型服务不收就去掉并记住、用完了 token 关掉思考重问一次、分开记账、日志里没有内容。
跑法:
    cd companion
    .venv/bin/python tests/notewriter_test.py
全在临时目录里,不碰 companion/data;模型是假的。
"""
from __future__ import annotations

import json
import logging
import os
import re
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion import notesworker as nwk  # noqa: E402
from aac_companion import notewriter as nw  # noqa: E402
from aac_companion.archive import Archive  # noqa: E402
from aac_companion.household import Registry, http_token_of  # noqa: E402

passed = 0
T0 = 1_765_270_800_000          # 2025-12-09 17:00 北京时间(这一天是 2025-12-09)
MIN = 60_000
DAY = "2025-12-09"


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def capture(cid: str, start: int, texts: list[str], step: int = 10_000) -> dict:
    segs = [{"startMs": i * step, "endMs": i * step + 8_000, "text": t, "language": "zh", "engine": "sherpa"} for i, t in enumerate(texts)]
    return {"id": cid, "startTime": start, "endTime": start + len(texts) * step, "durationMs": len(texts) * step,
            "timeZone": "Asia/Shanghai", "hasAudio": False, "segments": segs}


MEETING = ["今天开会定一下明年的预算安排", "市场部预算定为三十万元", "研发部预算定为五十万元", "Bob 下周五之前把方案发给大家"]
HIKE = ["周六早上八点在公园东门集合一起去爬山", "记得每个人都带上水和自己的午饭", "小李负责提前订好下山以后吃饭的餐厅"]


class FakeModel:
    def __init__(self):
        self.calls: list[str] = []
        self.note_answer = None          # None = 照内容编一条
        self.fail = False

    def __call__(self, system: str, user: str):
        kind = "note" if "转写(每行开头" in user else "digest"
        self.calls.append(kind)
        if self.fail:
            raise nw.ModelError("模型服务连不上:ConnectionRefusedError")
        if kind == "digest":
            return "这一天开了预算会,也约了周六爬山。\n\n## 做了什么\n- 17:00 预算会", "pc/fake"
        if self.note_answer is not None:
            return self.note_answer, "pc/fake"
        title = "预算会" if "预算" in user else "约爬山"
        return ('好的,笔记如下:\n{"title": "%s", "summary": "谈了安排。", "language": "zh", '
                '"items": [{"kind": "fact", "text": "%s", "line": 2}, {"kind": "action", "text": "发方案", "line": 4, '
                '"owner": "Bob", "due": "2025-12-19"}, {"kind": "bogus", "text": "不要"}]}' % (title, title)), "pc/fake"


class ScriptedModel:
    """按顺序回预先排好的答复(nw.Reply,或者 None = 关不了思考);记下每次是笔记还是摘要、开没开思考。"""

    def __init__(self, replies):
        self.replies = list(replies)
        self.calls: list[tuple[str, bool]] = []

    def __call__(self, system: str, user: str, thinking: bool = True):
        self.calls.append(("note" if "转写(每行开头" in user else "digest", thinking))
        r = self.replies.pop(0)
        if isinstance(r, Exception):
            raise r
        return r


NOTE_JSON = '{"title": "预算会", "summary": "谈了安排。", "items": []}'
RAN_OUT = nw.Reply("", "pc/fake", "length", 8192)                 # 思考把 token 花光了:答复是空的
CUT = nw.Reply('{"title": "预算会", "summ', "pc/fake", "length", 8192)  # 答到一半没 token 了
GOOD = nw.Reply(NOTE_JSON, "pc/fake", "stop", 300)
DIGEST = nw.Reply("这一天开了预算会。", "pc/fake", "stop", 200)


def setup(now: int):
    d = Path(tempfile.mkdtemp(prefix="aac-notes-"))
    a = Archive(d, "p1")
    a.put_captures("dev1", [capture("c1", T0, MEETING), capture("c2", T0 + 20 * MIN, HIKE)])
    m = FakeModel()
    w = nw.NoteWriter(a, m, now=lambda: now)
    return a, m, w


def test_rules() -> None:
    print("切段、读答复、条目标识")
    L = lambda s, e, t="一句话": nw.Line(s, e, t, 0, False, "Asia/Shanghai")  # noqa: E731
    secs = nw.cut([L(0, 1000), L(2000, 3000), L(10 * MIN, 10 * MIN + 1000)], now=10 * MIN + 2000, day_over=False)
    check("静了 5 分钟另起一段;最后一段还在进行", len(secs) == 2 and secs[0].closed and not secs[1].closed)
    long = [L(i * MIN, i * MIN + 1000) for i in range(40)]
    check("超过 30 分钟在下一句话处切开", len(nw.cut(long, now=10**12, day_over=True)) == 2)
    check("忘掉的时间段是边界", len(nw.cut([L(0, 1000), L(5000, 6000)], 10**12, True, forgotten_ends=[3000])) == 2)
    check("话太少的段不写", not nw.worth_a_note(nw.Section([L(0, 1, "喂"), L(2, 3, "嗯")], True)))
    r = nw.parse_note('前面的话 ```json\n{"title":"T","summary":"S","items":[{"kind":"Action","text":"做","line":"2","due":"2025-02-30"},'
                      '{"kind":"fact","text":"x","line":9}]}\n```', [100, 200])
    check("答复前后夹着话也读得出;行号换成时间;不存在的行号和日期留空",
          r["kind"] == "note" and r["items"][0]["atMs"] == 200 and r["items"][0]["due"] is None and r["items"][1]["atMs"] is None)
    check("skip", nw.parse_note('{"skip": "只有电视声"}', [])["kind"] == "nothing")
    check("没有 title:不收", nw.parse_note('{"summary": "S"}', [])["kind"] == "unreadable")
    check("日摘要去掉代码块", nw.parse_digest("```markdown\n正文\n```") == "正文")
    check("条目标识的散列和 Kotlin 的 String.hashCode 一样", nw._java_hash_hex("abc") == "17862"
          and nw._java_hash_hex("polygenelubricants") == "80000000")
    check("有证据时间的条目标识是 kind@时间", nw.item_key("fact", "x", 123) == "fact@123")
    kotlin = (Path(__file__).resolve().parents[2] / "app/src/main/java/com/jetzhu/aac/notes/NotePrompts.kt").read_text()
    versions = re.findall(r'const val (?:NOTE|DIGEST)_VERSION = "([^"]+)"', kotlin)
    check("提示词版本两端一样,文件都在", versions == [nw.NOTE_VERSION, nw.DIGEST_VERSION]
          and nw.load_prompt(nw.NOTE_VERSION).startswith("你在为一个人整理这个人自己的随身录音"))
    check("提示词里没有用「他」指这个人", "他" not in nw.load_prompt(nw.NOTE_VERSION) + nw.load_prompt(nw.DIGEST_VERSION))


def test_day() -> None:
    print("整天:写笔记、日摘要、再来一遍不重复问")
    late = T0 + 3 * 3600_000
    a, m, w = setup(late)
    rep, plan = w.run_day(DAY)
    notes = a.notes_overlapping(0, 2**62)
    check("两段各一条笔记、一页日摘要", rep.written == 2 and rep.digest == "written" and len(notes) == 2 and m.calls.count("digest") == 1)
    n = notes[0]
    check("电脑写的:generator、版本、不是临时稿;条目只收认得的种类,带标识",
          n["generator"] == "pc/fake" and n["promptVersion"] == "note-4" and n["provisional"] is False
          and [i["kind"] for i in n["items"]] == ["fact", "action"] and n["items"][0]["itemKey"].startswith("fact@"))
    check("待办的负责人和期限", n["items"][1]["owner"] == "Bob" and n["items"][1]["due"] == "2025-12-19")
    check("这一天跟上了", rep.caught_up(plan))
    m.calls.clear()
    rep2, _ = w.run_day(DAY)
    check("再来一遍:不问模型", rep2.calls == 0 and m.calls == [])
    ch = a.changes_since(0, 50)
    check("取回:两条笔记、一页摘要、摘要链到笔记", len(ch["notes"]) == 2 and len(ch["pages"]) == 1 and len(ch["links"]) == 2
          and ch["more"] is False)
    check("取回:从上次的序号接着取,没有新的就是空", a.changes_since(ch["next"], 50)["notes"] == [])
    a.put_captures("dev1", [capture("c3", T0 + 50 * MIN, ["晚上又聊了几句预算的事情,市场部可能要追加十万元"] * 2)])
    check("新转写进来:那一天记为要重新看", any(d == DAY for d, _ in a.dirty_days()))


def test_respects_user_and_phone() -> None:
    print("用户改过的、手机写的、忘掉的")
    late = T0 + 3 * 3600_000
    a, m, w = setup(late)
    meeting_end = T0 + 30_000 + 8_000
    # 手机先写了会议那段的临时稿(电脑够不着时),和用户改过的爬山那段
    a.put_records([{"id": "phone-1", "startMs": T0, "endMs": meeting_end, "updatedAt": 5, "title": "临时", "summary": "s",
                    "provisional": True, "sourceStamp": 0, "items": [
                        {"id": "i1", "kind": "action", "text": "发方案", "atMs": T0 + 30_000, "position": 0, "done": True,
                         "userEdited": True, "dismissed": False, "itemKey": "action@%d" % (T0 + 30_000)}]},
                   {"id": "phone-2", "startMs": T0 + 20 * MIN, "endMs": T0 + 20 * MIN + 28_000, "updatedAt": 5, "title": "我改的",
                    "summary": "s", "userEdited": True, "items": []}], [], [])
    rep, _ = w.run_day(DAY)
    notes = {n["id"]: n for n in a.notes_overlapping(0, 2**62)}
    check("临时稿被电脑的正式版换掉,沿用原来的 id", "phone-1" in notes and notes["phone-1"]["provisional"] is False
          and notes["phone-1"]["generator"] == "pc/fake")
    check("用户勾过的待办接到新的一版上", any(i["done"] and i["userEdited"] for i in notes["phone-1"]["items"]))
    check("用户改过的那段:不问模型、不动", notes["phone-2"]["title"] == "我改的" and m.calls.count("note") == 1)
    r = a.put_records([{"id": "phone-3", "startMs": T0, "endMs": meeting_end, "updatedAt": 99, "title": "又一份临时稿",
                        "summary": "s", "provisional": True, "items": []}], [], [])
    check("手机后到的临时稿:不收(电脑那一版会回到手机)", r["notes"][0]["result"] == "superseded" and "phone-3" not in
          {n["id"] for n in a.notes_overlapping(0, 2**62)})
    a.forget([{"id": "f1", "startMs": T0, "endMs": T0 + 60_000}])
    m.calls.clear()
    w.run_day(DAY)
    check("忘掉的那段:笔记没了,也不再写", all(not (n["startMs"] < T0 + 60_000 and n["endMs"] > T0) for n in a.notes_overlapping(0, 2**62))
          and m.calls.count("note") == 0)


def test_backfill() -> None:
    print("升级前同步进来的:升级后第一次打开时把那些天记上")
    d = Path(tempfile.mkdtemp(prefix="aac-notes-bf-"))
    a = Archive(d, "p1")
    a.put_captures("dev1", [capture("c1", T0, MEETING)])
    a.db.execute("DELETE FROM dirty_days")              # 模拟老归档:有转写,没有"哪天要看"的记号
    a.db.execute("DELETE FROM meta WHERE k='days_backfilled'")
    a.db.close()
    b = Archive(d, "p1")
    check("重新打开:有转写的那天记上了", [x for x, _ in b.dirty_days()] == [DAY])
    b.clear_dirty(DAY, b.dirty_days()[0][1])
    b.db.close()
    check("只补一次", Archive(d, "p1").dirty_days() == [])


def test_failures() -> None:
    print("没写成、不值得记")
    late = T0 + 3 * 3600_000
    a, m, w = setup(late)
    m.fail = True
    rep, plan = w.run_day(DAY)
    check("模型连不上:这一轮停下,记下来,不写摘要", rep.stopped_by is not None and rep.failed == 1 and m.calls.count("digest") == 0
          and not rep.caught_up(plan))
    m.fail = False
    m.calls.clear()
    w.run_day(DAY)
    check("没写成的那段隔一阵再试:还没到时候不问它,只写另一段(和手机一样,等着重试的段不挡日摘要)",
          m.calls.count("note") == 1 and len(a.notes_overlapping(0, 2**62)) == 1)
    a2, m2, w2 = setup(late)
    m2.note_answer = '{"skip": "没有值得记的"}'
    w2.run_day(DAY)
    m2.calls.clear()
    w2.run_day(DAY)
    check("模型说不值得记的:不再问", m2.calls.count("note") == 0)
    a3, m3, w3 = setup(late)
    m3.note_answer = "我不按格式回答"
    rep3, _ = w3.run_day(DAY)
    check("读不懂的答复不收", rep3.written == 0 and rep3.failed == 2 and a3.notes_overlapping(0, 2**62) == [])
    a4, m4, w4 = setup(T0 + 30_000 + 8_000 + MIN)
    rep4, plan4 = w4.run_day(DAY)
    check("刚说完的话(还没静 5 分钟):先不写", m4.calls.count("note") <= 1 and plan4.count(nw.OPEN) == 1 and not rep4.caught_up(plan4))


def test_endpoints() -> None:
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.server import create_app

    print("端点:hello 带设置、取回、成员分开")
    d = Path(tempfile.mkdtemp(prefix="aac-notes-ep-"))
    cfg = load(d)
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = "http://127.0.0.1:9"       # 没人听的端口:后台写笔记会连不上,不影响这里
    os.environ["AAC_COMPANION_MODEL_REMOTE"] = "1"
    try:
        with TestClient(create_app(cfg, registry=reg)) as c:
            M = {"Authorization": f"Bearer {http_token_of(mk)}"}
            D = {"Authorization": f"Bearer {http_token_of(dk)}"}
            r = c.post("/v1/sync/hello", headers=M)
            check("hello 不带东西也行;外面的模型、没说允许:电脑不写", r.status_code == 200 and r.json()["notes"]["pc"] is False)
            r = c.post("/v1/sync/hello", headers=M, json={"settings": {"notesRemoteAllowed": True}})
            check("说了允许远程模型写笔记:电脑写", r.json()["notes"]["pc"] is True)
            check("这个选择只是妈妈的", c.post("/v1/sync/hello", headers=D).json()["notes"]["pc"] is False)
            r = c.post("/v1/sync/pull", headers=D, json={"since": 0})
            check("还没东西:空", r.status_code == 200 and r.json() == {"notes": [], "pages": [], "links": [], "next": 0, "more": False})
            a = c.app.state.archives.get(mom.id)
            a.put_captures("x", [capture("c1", T0, MEETING), capture("c2", T0 + 20 * MIN, HIKE)])
            nw.NoteWriter(a, FakeModel(), now=lambda: T0 + 3 * 3600_000).run_day(DAY)
            r = c.post("/v1/sync/pull", headers=M, json={"since": 0, "limit": 2})
            j = r.json()
            check("妈妈取回电脑写的(分批)", r.status_code == 200 and len(j["notes"]) + len(j["pages"]) == 2 and j["more"] is True)
            check("爸爸取不到妈妈的", c.post("/v1/sync/pull", headers=D, json={"since": 0}).json()["notes"] == [])
            check("since 不对:400", c.post("/v1/sync/pull", headers=M, json={"since": "x"}).status_code == 400)
    finally:
        del os.environ["AAC_COMPANION_MODEL_UPSTREAM"]
        del os.environ["AAC_COMPANION_MODEL_REMOTE"]


def test_note_user_with_aac() -> None:
    print("写笔记时看得到 AAC 说的话(note-3 起)")
    L = nw.Line
    s = nw.Section([L(1_765_270_800_000, 1_765_270_805_000, "珠峰多高?", 0, False, "Asia/Shanghai"),
                    L(1_765_270_830_000, 1_765_270_835_000, "好的谢谢。", 0, False, "Asia/Shanghai")], True)
    u = nw.note_user(s, [{"startMs": 1_765_270_810_000, "text": "大约 8849 米。"}])
    lines = u.splitlines()
    check("AAC 的话按时间插在两句之间、没有行号", lines[-3].startswith("[1 ") and lines[-2].startswith("[AAC ")
          and lines[-2].endswith("AAC:大约 8849 米。") and lines[-1].startswith("[2 "))
    check("提示词(note-3 起)写着条目不从 AAC 的话里出", "items 只从人说的话" in nw.load_prompt(nw.NOTE_VERSION))


def test_reply_vectors() -> None:
    print("读答复:两端共用的例子(protocol/testdata/note-replies.json),字符串里的英文双引号")
    d = json.loads((Path(__file__).resolve().parents[2] / "protocol/testdata/note-replies.json").read_text(encoding="utf-8"))
    for c in d["cases"]:
        check(c["name"], nw.parse_note(c["answer"], d["lines"]) == c["expect"])
    prompt = nw.load_prompt(nw.NOTE_VERSION)
    check("提示词是 note-4,写着引原话用「」、不用英文双引号", nw.NOTE_VERSION == "note-4" and "一律用「」" in prompt
          and "不要用英文双引号" in prompt and nw.load_prompt("note-3") != prompt)
    valid = [{"title": 'a"b\\c{d}[e],f:g', "summary": "第一句\n「二」", "items": [{"kind": "fact", "text": "}", "line": 1}]},
             {"skip": "x"}, {"a": [[], {}, "", None, 1.5, True]}]
    same = all(nw._repair_from(t, 0) == (t, len(t)) for o in valid for ea in (True, False) for ind in (None, 2)
               for t in [json.dumps(o, ensure_ascii=ea, indent=ind)])
    check("合法的 JSON 修补前后一字不差", same)
    check("套得太深、一长串 '{' 都不修,也不出错", nw._first_object('{"a":' * 5000) is None
          and nw._first_object("{" * 5000 + '{"title": "T", "summary": "S"}') == {"title": "T", "summary": "S"})


def four_sections(now: int, model):
    """四段(每段之间隔 20 分钟),都够长、都该写。"""
    d = Path(tempfile.mkdtemp(prefix="aac-notes-ro-"))
    a = Archive(d, "p1")
    a.put_captures("dev1", [capture(f"c{i}", T0 + i * 20 * MIN, MEETING) for i in range(4)])
    return a, nw.NoteWriter(a, model, now=lambda: now)


def test_ran_out() -> None:
    print("用完了 token:关掉思考重问一次、分开记账、连着几段就停")
    late = T0 + 5 * 3600_000
    a, w = four_sections(late, m := ScriptedModel([RAN_OUT, GOOD, GOOD, GOOD, GOOD, DIGEST]))
    rep, _ = w.run_day(DAY)
    check("第一段用完了 token:关掉思考重问一次就写成了;别的段照常只问一次",
          rep.written == 4 and rep.fallbacks == 1 and m.calls[:3] == [("note", True), ("note", False), ("note", True)]
          and rep.calls == 6 and rep.digest == "written")
    a, w = four_sections(late, m := ScriptedModel([RAN_OUT, RAN_OUT, GOOD, GOOD, GOOD, DIGEST]))
    rep, _ = w.run_day(DAY)
    first = a.book(T0, T0 + 30_000 + 8_000)
    check("重问还是用完了:没写成,记的原因是「答复用完了 token」(不是「答复里没有 JSON 对象」),隔一阵再试",
          rep.failed == 1 and rep.ran_out == 1 and rep.written == 3 and first["outcome"] == "failed"
          and first["detail"] == nw.RAN_OUT and first["attempts"] == 1)
    a, w = four_sections(late, m := ScriptedModel([CUT, CUT] + [GOOD] * 3 + [DIGEST]))
    rep, _ = w.run_day(DAY)
    check("答到一半没 token 了(读不懂)也重问;两次都截断:记「用完了 token」",
          m.calls[1] == ("note", False) and a.book(T0, T0 + 38_000)["detail"] == nw.RAN_OUT)
    a, w = four_sections(late, m := ScriptedModel([RAN_OUT, None, GOOD, GOOD, GOOD, DIGEST]))
    rep, _ = w.run_day(DAY)
    check("模型服务关不了思考:不重问,记「关不了思考」;没发的重问不算调用、也不算「关了思考重问」",
          a.book(T0, T0 + 38_000)["detail"] == nw.RAN_OUT_NO_SWITCH and rep.ran_out == 1 and rep.calls == 5 and rep.fallbacks == 0
          and len(m.calls) == 6)
    a2, w2 = four_sections(late, m2 := ScriptedModel([nw.Reply("我不按格式回答", "pc/fake", "stop", 50)] * 3))
    rep2, _ = w2.run_day(DAY)
    check("没用完 token 的读不懂:不重问,照旧记「答复里没有 JSON 对象」,连着 3 段就停",
          all(t for _, t in m2.calls) and len(m2.calls) == 3 and rep2.stopped_by is not None and "不是约定的格式" in rep2.stopped_by
          and a2.book(T0, T0 + 38_000)["detail"] == "答复里没有 JSON 对象")
    a3, w3 = four_sections(late, m3 := ScriptedModel([RAN_OUT] * 6))
    rep3, plan3 = w3.run_day(DAY)
    check("一直用完 token 的模型服务:每段问两次,3 段后这一天停下(第 4 段不问、不写日摘要)",
          len(m3.calls) == 6 and rep3.ran_out == 3 and rep3.stopped_by is not None and "用完了 token" in rep3.stopped_by
          and rep3.digest == "not_due" and not rep3.caught_up(plan3))
    a4, w4 = four_sections(late, m4 := ScriptedModel([GOOD, GOOD, nw.Reply("x", "pc/fake", "stop", 1), RAN_OUT, RAN_OUT, DIGEST]))
    rep4, _ = w4.run_day(DAY)
    check("读不懂一段、用完一段:不到 3 段不停,别的段照写(等着重试的段不挡日摘要)",
          rep4.stopped_by is None and rep4.failed == 2 and rep4.ran_out == 1 and rep4.written == 2 and len(m4.calls) == 6
          and rep4.digest == "written")
    a5, w5 = four_sections(late, m5 := ScriptedModel([nw.Reply("x", "pc/fake", "stop", 1)] * 2 + [RAN_OUT, RAN_OUT]))
    rep5, _ = w5.run_day(DAY)
    check("读不懂和用完 token 合起来数:两段读不懂、一段用完,第 3 段就停;停下的话两种各几段都写对",
          rep5.stopped_by is not None and rep5.failed == 3 and rep5.ran_out == 1 and len(m5.calls) == 4
          and "不是约定的格式 2 段" in rep5.stopped_by and "用完了 token 1 段" in rep5.stopped_by)
    a5c, w5c = four_sections(late, m5c := ScriptedModel([GOOD] * 4 + [RAN_OUT, None]))
    rep5c, _ = w5c.run_day(DAY)
    check("日摘要用完了 token、关不了思考:不重问、没写成,只算一次调用", rep5c.digest == "failed" and rep5c.calls == 5
          and rep5c.fallbacks == 0 and len(m5c.calls) == 6)
    a6, w6 = four_sections(late, m6 := ScriptedModel([RAN_OUT, nw.ModelError("模型服务连不上:URLError")]))
    rep6, _ = w6.run_day(DAY)
    check("重问时连不上:照连不上记、这一轮停下", rep6.stopped_by == "模型服务连不上:URLError"
          and a6.book(T0, T0 + 38_000)["detail"] == "模型服务连不上:URLError")
    a7, w7 = four_sections(late, m7 := ScriptedModel([GOOD] * 4 + [nw.Reply("这一天开了预", "pc/fake", "length", 8192), DIGEST]))
    rep7, _ = w7.run_day(DAY)
    check("日摘要用完了 token:关掉思考重问一次", rep7.digest == "written" and m7.calls[-1] == ("digest", False) and rep7.fallbacks == 1
          and rep7.calls == 6 and a7.page_row("day", DAY) is not None)
    a8, w8 = four_sections(late, m8 := ScriptedModel([GOOD] * 4 + [RAN_OUT, nw.Reply("这一天开了预", "pc/fake", "length", 8192)]))
    rep8, _ = w8.run_day(DAY)
    check("日摘要重问还是用完了:不存半截的摘要", rep8.digest == "failed" and a8.page_row("day", DAY) is None)
    a9, w9 = four_sections(late, FakeModel())
    check("老的 ask(只回(正文, 谁答的))照样能用", w9.run_day(DAY)[0].written == 4)


class FakeUpstream:
    """冒充 OpenAI 兼容的模型服务(像 vLLM:思考在 message.reasoning)。respond(请求体) -> (状态码, 应答)。"""

    def __init__(self, respond):
        self.bodies: list[dict] = []
        up = self

        class H(BaseHTTPRequestHandler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                up.bodies.append(body)
                code, out = respond(body)
                data = json.dumps(out, ensure_ascii=False).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *a):
                pass

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.srv.server_address[1]}"

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()


SECRET = "机密暗号甲乙丙"                       # 转写、思考、答复里都带着它:日志和记账里不能出现


def completion(content: str, finish: str = "stop", ctok: int = 300, thought: bool = True) -> dict:
    """thought=False:没有思考(关了思考的答复)"""
    msg = {"role": "assistant", "content": content}
    if thought:
        msg["reasoning"] = f"想了想{SECRET}" * 20
    return {"choices": [{"index": 0, "finish_reason": finish, "message": msg}],
            "usage": {"prompt_tokens": 1234, "completion_tokens": ctok, "total_tokens": 1234 + ctok}}


def vllm_like(body: dict):
    """思考上限 / 关思考都认;没有它们就把 token 花光。"""
    if body.get("chat_template_kwargs") == {"enable_thinking": False} or body.get("thinking_token_budget"):
        kind = "digest" if "日期:" in body["messages"][1]["content"] else "note"
        return 200, completion(f"{SECRET}这一天。" if kind == "digest" else
                               '{"title": "%s", "summary": "谈了安排。", "items": []}' % SECRET,
                               thought="chat_template_kwargs" not in body)
    return 200, completion("", "length", body["max_tokens"])


def ignores_all(body: dict):
    """不认识的字段收下却不理(回 200,像不认识这两个字段的 vLLM / 别的服务):一直思考到把 token 花光。"""
    return 200, completion("", "length", body["max_tokens"])


def ignores_budget(body: dict):
    """认关思考的开关,不理思考上限(像老一点的 vLLM)。"""
    if body.get("chat_template_kwargs") == {"enable_thinking": False}:
        return 200, completion('{"title": "%s", "summary": "谈了安排。", "items": []}' % SECRET, thought=False)
    return 200, completion("", "length", body["max_tokens"])


def think_in_content(body: dict):
    """没解析思考的服务:思考写在答复里;开关不理,关了也照样想,只是这回想完了答出来。"""
    if body.get("chat_template_kwargs"):
        return 200, completion("<think>想了想</think>" + '{"title": "t", "summary": "s", "items": []}', thought=False)
    return 200, completion("<think>想了很久还没想完", "length", body["max_tokens"], thought=False)


def strict(body: dict):
    """不认识的字段一律 400(像严格校验的服务);不带它们时把 token 花光。"""
    if "thinking_token_budget" in body or "chat_template_kwargs" in body:
        return 400, {"error": {"message": f"unknown field {SECRET}"}}
    return 200, completion("", "length", body["max_tokens"])


class Logs(logging.Handler):
    def __init__(self):
        super().__init__(logging.DEBUG)
        self.lines: list[str] = []

    def emit(self, record):
        self.lines.append(record.getMessage())


def worker(url: str, **env) -> nwk.NotesWorker:
    keys = ("AAC_COMPANION_NOTES_MAX_TOKENS", "AAC_COMPANION_NOTES_THINKING_BUDGET")
    old = {k: os.environ.pop(k, None) for k in keys}
    os.environ.update({k: v for k, v in env.items()})
    try:
        return nwk.NotesWorker(None, None, None, url)
    finally:
        for k in keys:
            os.environ.pop(k, None)
            if old[k] is not None:
                os.environ[k] = old[k]


def test_model_requests() -> None:
    print("问模型的请求:思考上限、max_tokens、模型服务不收就去掉并记住、日志里没有内容")
    logs = Logs()
    lg = logging.getLogger("aac.notes")
    lg.addHandler(logs)
    lg.setLevel(logging.INFO)
    up = FakeUpstream(vllm_like)
    try:
        w = worker(up.url)
        r = w._note_call("m", "系统", f"转写(每行开头 {SECRET}")
        b = up.bodies[-1]
        check("默认:max_tokens 8192,带 thinking_token_budget 3000,不带关思考的开关",
              b["max_tokens"] == 8192 and b["thinking_token_budget"] == 3000 and "chat_template_kwargs" not in b)
        check("答复带回结束原因和生成的 token 数", r.finish == "stop" and r.completion_tokens == 300 and r.source == "pc/m")
        w._note_call("m", "系统", "u", thinking=False)
        b = up.bodies[-1]
        check("关思考重问:带 enable_thinking false,不带思考上限", b["chat_template_kwargs"] == {"enable_thinking": False}
              and "thinking_token_budget" not in b and b["max_tokens"] == 8192)
        w.ask_call("m", "系统", "u", "web", False)
        b = up.bodies[-1]
        check("电脑自己回答(/v1/ask)走自己的表:网页普通档 32768、思考上限 4000,不跟着写笔记的设置", b["max_tokens"] == 32768
              and b["thinking_token_budget"] == 4000 and "chat_template_kwargs" not in b)
        w2 = worker(up.url, AAC_COMPANION_NOTES_THINKING_BUDGET="off", AAC_COMPANION_NOTES_MAX_TOKENS="16384")
        w2._note_call("m", "s", "u")
        b = up.bodies[-1]
        check("设成 off:不带思考上限;max_tokens 照设置,等的时间跟着加长",
              "thinking_token_budget" not in b and b["max_tokens"] == 16384 and w2.call_timeout_s > nwk.CALL_TIMEOUT_S)
        w3 = worker(up.url, AAC_COMPANION_NOTES_THINKING_BUDGET="500", AAC_COMPANION_NOTES_MAX_TOKENS="很多")
        check("思考上限照设置;写错了的用默认值", w3.thinking_budget == 500 and w3.max_tokens == 8192
              and worker(up.url, AAC_COMPANION_NOTES_THINKING_BUDGET="0").thinking_budget is None
              and w.call_timeout_s >= nwk.CALL_TIMEOUT_S)
        # 整条路:笔记写手 → 真的 HTTP → 像 vLLM 的模型服务
        d = Path(tempfile.mkdtemp(prefix="aac-notes-http-"))
        a = Archive(d, "p1")
        a.put_captures("dev1", [capture("c1", T0, [f"{SECRET}{t}" for t in MEETING])])
        wn = worker(up.url, AAC_COMPANION_NOTES_THINKING_BUDGET="off")
        n0 = len(up.bodies)
        rep, _ = nw.NoteWriter(a, lambda s_, u, thinking=True: wn._note_call("m", s_, u, thinking), now=lambda: T0 + 5 * 3600_000).run_day(DAY)
        sent = up.bodies[n0:]
        check("不带思考上限时用完了 token:关掉思考重问,写成了;日摘要也一样",
              rep.written == 1 and rep.digest == "written" and rep.fallbacks == 2 and len(sent) == 4
              and [("chat_template_kwargs" in b) for b in sent] == [False, True, False, True])
        check("两个字段都认的(像 jet 的 vLLM):什么都不记成不理", not w._unsupported and not wn._unsupported)
    finally:
        up.close()

    up = FakeUpstream(strict)
    try:
        w = worker(up.url)
        r = w._note_call("m", "s", "u")
        check("回 400:去掉思考上限再问一次(问成了)", [("thinking_token_budget" in b) for b in up.bodies] == [True, False]
              and r.finish == "length")
        w._note_call("m", "s", "u")
        check("记住了:以后不再带", "thinking_token_budget" not in up.bodies[-1] and len(up.bodies) == 3)
        r = w._note_call("m", "s", "u", thinking=False)
        check("关思考的开关也回 400:去掉再问一次,也记住", [("chat_template_kwargs" in b) for b in up.bodies[3:]] == [True, False]
              and r is not None)
        n = len(up.bodies)
        check("记住之后关不了思考:不再发请求,回 None", w._note_call("m", "s", "u", thinking=False) is None and len(up.bodies) == n)
        d = Path(tempfile.mkdtemp(prefix="aac-notes-strict-"))
        a = Archive(d, "p1")
        a.put_captures("dev1", [capture("c1", T0, [f"{SECRET}{t}" for t in MEETING])])
        rep, _ = nw.NoteWriter(a, lambda s_, u, thinking=True: w._note_call("m", s_, u, thinking), now=lambda: T0 + 5 * 3600_000).run_day(DAY)
        check("这样的模型服务:记「关不了思考」", rep.ran_out == 1 and a.book(T0, T0 + 38_000)["detail"] == nw.RAN_OUT_NO_SWITCH)
    finally:
        up.close()

    up = FakeUpstream(ignores_all)
    try:
        w = worker(up.url)
        rep, _ = nw.NoteWriter(four_sections(T0 + 5 * 3600_000, None)[0], lambda s_, u, thinking=True: w._note_call("m", s_, u, thinking),
                               now=lambda: T0 + 5 * 3600_000).run_day(DAY)
        check("收下却不理两个字段的服务:第一段问两次(8192)看出来了都不理,之后每段只问一次、用 4096,3 段停下",
              [b["max_tokens"] for b in up.bodies] == [8192, 8192, 4096, 4096]
              and w._unsupported == {nwk.BUDGET_FIELD, nwk.SWITCH_FIELD}
              and "thinking_token_budget" not in up.bodies[2] and "chat_template_kwargs" not in up.bodies[3]
              and rep.ran_out == 3 and rep.stopped_by is not None and rep.calls == 4 and rep.fallbacks == 1)
    finally:
        up.close()

    up = FakeUpstream(ignores_budget)
    try:
        w = worker(up.url)
        a, _ = four_sections(T0 + 5 * 3600_000, None)
        rep, _ = nw.NoteWriter(a, lambda s_, u, thinking=True: w._note_call("m", s_, u, thinking), now=lambda: T0 + 5 * 3600_000).run_day(DAY)
        mt = [(b["max_tokens"], "thinking_token_budget" in b, "chat_template_kwargs" in b) for b in up.bodies]
        check("不理思考上限、认开关的服务:看出来之后不带上限、第一次用 4096,关了思考照样重问、写成",
              mt[:4] == [(8192, True, False), (8192, False, True), (4096, False, False), (8192, False, True)]
              and w._unsupported == {nwk.BUDGET_FIELD} and rep.written == 4 and rep.ran_out == 0)
    finally:
        up.close()

    up = FakeUpstream(think_in_content)
    try:
        w = worker(up.url, AAC_COMPANION_NOTES_THINKING_BUDGET="off")
        r = w._note_call("m", "s", "u", thinking=False)
        check("思考写在答复里(<think>)、关了还在想:开关记成不理,这次的答复照用",
              r is not None and r.finish == "stop" and w._unsupported == {nwk.SWITCH_FIELD})
        check("没写完的 <think> 算没答复;空的 <think></think> 不算在想",
              nwk._no_answer("<think>还在想") and not nwk._no_answer("<think>想完了</think>{}")
              and not nwk._shows_thinking("<think>\n\n</think>{}", 0) and nwk._shows_thinking("{}", 3))
    finally:
        up.close()

    # 等多久按每次的 max_tokens 算:提问那一路不跟着写笔记的设置变长
    seen_timeouts: list[float] = []
    real_urlopen = nwk.urllib.request.urlopen

    def spy(req, timeout=None):
        seen_timeouts.append(timeout)
        raise OSError("不真的发")

    nwk.urllib.request.urlopen = spy
    try:
        w = worker("http://127.0.0.1:9", AAC_COMPANION_NOTES_MAX_TOKENS="32768")
        for f in (lambda: w.ask_call("m", "s", "u", "web", False), lambda: w._note_call("m", "s", "u")):
            try:
                f()
            except nw.ModelError:
                pass
    finally:
        nwk.urllib.request.urlopen = real_urlopen
    check("提问按自己的表等(网页普通档 300 秒);写笔记按 max_tokens 加长", seen_timeouts == [300, w.call_timeout_s]
          and w.call_timeout_s > nwk.CALL_TIMEOUT_S)

    up = FakeUpstream(lambda b: (400, {"error": {"message": f"prompt too long {SECRET}"}}))
    try:
        w = worker(up.url)
        try:
            w._note_call("m", "s", "u")
            ok = False
        except nw.ModelError as e:
            ok = str(e) == "模型服务回 400"
        check("去掉字段还是 400(别的原因):没问成,也不记成不收", ok and len(up.bodies) == 2 and not w._unsupported)
    finally:
        up.close()
    lg.removeHandler(logs)
    check("每次调用记一行(结束原因、token 数、用时、字数),回 400 记码",
          any("结束原因 length" in l and "生成 8192 token" in l for l in logs.lines)
          and any("关了思考重问" in l and "结束原因 stop" in l for l in logs.lines)
          and any("回 400" in l for l in logs.lines))
    check("日志里没有转写、思考、答复的内容", logs.lines and not any(SECRET in l or "想了想" in l or "谈了安排" in l for l in logs.lines))


if __name__ == "__main__":
    test_note_user_with_aac()
    test_reply_vectors()
    test_rules()
    test_day()
    test_respects_user_and_phone()
    test_backfill()
    test_failures()
    test_ran_out()
    test_model_requests()
    test_endpoints()
    print(f"✅ 电脑写笔记测试全部通过({passed} 项)")
