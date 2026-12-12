"""电脑写笔记(构建顺序第 4 步第 3 段,NOTE-11、NOTE-12):切段、读答复、条目标识和手机一致、整天写笔记和日摘要、
用户改过的不碰、手机临时稿被换掉、手机后到的临时稿不收、忘掉、失败重试、取回(pull)、成员之间分开、提示词两端一致。
跑法:
    cd companion
    .venv/bin/python tests/notewriter_test.py
全在临时目录里,不碰 companion/data;模型是假的。
"""
from __future__ import annotations

import json
import os
import re
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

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
          n["generator"] == "pc/fake" and n["promptVersion"] == "note-3" and n["provisional"] is False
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
    print("写笔记时看得到 AAC 说的话(note-3)")
    L = nw.Line
    s = nw.Section([L(1_765_270_800_000, 1_765_270_805_000, "珠峰多高?", 0, False, "Asia/Shanghai"),
                    L(1_765_270_830_000, 1_765_270_835_000, "好的谢谢。", 0, False, "Asia/Shanghai")], True)
    u = nw.note_user(s, [{"startMs": 1_765_270_810_000, "text": "大约 8849 米。"}])
    lines = u.splitlines()
    check("AAC 的话按时间插在两句之间、没有行号", lines[-3].startswith("[1 ") and lines[-2].startswith("[AAC ")
          and lines[-2].endswith("AAC:大约 8849 米。") and lines[-1].startswith("[2 "))
    check("提示词是 note-3,写着条目不从 AAC 的话里出", "items 只从人说的话" in nw.load_prompt(nw.NOTE_VERSION))


if __name__ == "__main__":
    test_note_user_with_aac()
    test_rules()
    test_day()
    test_respects_user_and_phone()
    test_backfill()
    test_failures()
    test_endpoints()
    print(f"✅ 电脑写笔记测试全部通过({passed} 项)")
