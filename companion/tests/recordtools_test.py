"""只读的记录工具(构建顺序第 4 步第 3 段,QA-9):分词和查询和手机一致、检索、列笔记和条目、读原话、日摘要、
出处框、索引跟着写入和忘掉走、成员之间分开、端点。
跑法:
    cd companion
    .venv/bin/python tests/recordtools_test.py
全在临时目录里,不碰 companion/data。
"""
from __future__ import annotations

import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion import recordtools as rt  # noqa: E402
from aac_companion.archive import Archive  # noqa: E402
from aac_companion.household import Registry, http_token_of  # noqa: E402
from aac_companion.recordsearch import match_query, tokens  # noqa: E402

passed = 0
T0 = 1_765_270_800_000          # 2025-12-09 17:00 北京时间
DAY = 86_400_000


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def capture(cid: str, start: int, texts: list[str]) -> dict:
    segs = [{"startMs": i * 10_000, "endMs": i * 10_000 + 8_000, "text": t, "language": "zh", "engine": "sherpa"}
            for i, t in enumerate(texts)]
    return {"id": cid, "startTime": start, "endTime": start + len(texts) * 10_000, "durationMs": len(texts) * 10_000,
            "timeZone": "Asia/Shanghai", "hasAudio": False, "segments": segs}


def note(nid: str, start: int, end: int, title: str, summary: str, items: list[dict], updated: int = 1) -> dict:
    return {"id": nid, "startMs": start, "endMs": end, "updatedAt": updated, "title": title, "summary": summary, "items": items}


def item(iid: str, kind: str, text: str, at: int, pos: int = 0, **kw) -> dict:
    return {"id": iid, "kind": kind, "text": text, "atMs": at, "position": pos, "dismissed": False, **kw}


def test_tokens() -> None:
    print("分词和查询(和手机端 SearchText 一样)")
    check("中文逐字、英文小写、全角转半角", tokens("讨论Alice的ＰＰＴ") == ["讨", "论", "alice", "的", "ppt"])
    check("长数字 6 位一组、字母数字拆开", tokens("13812345678 iphone15pro") == ["138123", "45678", "iphone", "15", "pro"]
          and tokens("x15") == ["x15"])
    check("ALL:词组要求相邻", match_query("预算 Bob") == '"预 算" "bob"')
    check("ANY:或", match_query("预算 Bob", "ANY") == '"预 算" OR "bob"')
    check("LOOSE:中文二字组、短英文词丢掉", match_query("Bob 的预算 a", "LOOSE") == '"bob" OR "的 预" OR "预 算"')
    check("FTS 语法字符都当分隔符", match_query('a" OR * NEAR(x', "ANY") == '"a" OR "or" OR "near x"')
    check("什么都没有:None", match_query("?!。", "ANY") is None)


def setup() -> tuple[Path, Archive]:
    d = Path(tempfile.mkdtemp(prefix="aac-tools-"))
    a = Archive(d, "p1")
    a.put_captures("dev", [
        capture("c1", T0, ["今天开会说一下预算", "市场部预算三十万", "研发预算五十万", "Bob 下周五之前交初稿", "初稿交给王经理"]),
        capture("c2", T0 + DAY, ["周末去爬山", "我们七点在地铁站见"]),
    ])
    a.put_records([note("n1", T0, T0 + 50_000, "预算会", "定了市场和研发的预算", [
        item("i1", "decision", "市场部预算三十万", T0 + 10_000, 0),
        item("i2", "action", "交初稿", T0 + 30_000, 1, owner="Bob", due="2025-12-19"),
        item("i3", "fact", "用户删掉的", T0 + 40_000, 2, dismissed=True),
    ]), note("n2", T0 + DAY, T0 + DAY + 20_000, "爬山", "周末去爬山", [item("j1", "action", "订票", T0 + DAY, 0, done=True)])],
        [{"id": "pg1", "kind": "day", "pageKey": "2025-12-09", "startMs": T0, "endMs": T0 + 50_000, "updatedAt": 2,
          "title": "12 月 9 日", "body": "开了预算会。" + "很长" * 2000}], [])
    return d, a


def test_tools() -> None:
    print("记录工具")
    d, a = setup()
    r = rt.search(a, "预算", "ANY", 0, 2**62)
    kinds = {x["kind"] for x in r["excerpts"]}
    check("检索:原话、条目、笔记、日摘要都找得到", {"sentence", "item", "note", "day"} <= kinds)
    sent = [x for x in r["excerpts"] if x["kind"] == "sentence"]
    check("原话带前后各 2 句,不重复", len(sent) == len({x["ref"] for x in sent}) and any(x["text"] == "Bob 下周五之前交初稿" for x in sent))
    check("原话的 ref 是 采集:相对开始", any(x["ref"] == "c1:10000" for x in sent))
    check("日摘要只给前 600 字", all(len(x["text"]) <= rt.DAY_PREVIEW_CHARS for x in r["excerpts"] if x["kind"] == "day"))
    check("用户删掉的条目搜不到", not rt.search(a, "用户删掉的", "ALL", 0, 2**62)["excerpts"])
    check("时间范围:第二天的不出来", all(x["startMs"] < T0 + DAY for x in rt.search(a, "周末 预算", "ANY", 0, T0 + DAY - 1)["excerpts"]))
    check("整句问题(LOOSE)也找得到", any(x["text"] == "Bob 下周五之前交初稿" for x in rt.search(a, "Bob 什么时候交初稿?", "LOOSE", 0, 2**62)["excerpts"]))
    i2 = next(x for x in rt.list_items(a, "action", 0, 2**62)["excerpts"] if x["ref"] == "n1/i2")
    check("条目带负责人和截止(和手机一样的写法)", i2["extra"] == "负责人 Bob,截止 2025-12-19" and i2["label"] == "action")
    j1 = rt.list_items(a, None, T0 + DAY - 1, 2**62)["excerpts"]
    check("列条目:按时间、做完的标上", [x["ref"] for x in j1] == ["n2/j1"] and j1[0]["extra"] == "已完成")
    check("列笔记:有交集的、按时间", [x["ref"] for x in rt.list_notes(a, 0, 2**62)["excerpts"]] == ["n1", "n2"]
          and rt.list_notes(a, 0, 2**62)["total"] == 2)
    r = rt.read(a, "note", "n1", T0, T0 + 50_000)
    check("读笔记:那段时间的原话", [x["text"] for x in r["excerpts"]][:2] == ["今天开会说一下预算", "市场部预算三十万"])
    r = rt.read(a, "item", "n1/i2", T0 + 30_000, T0 + 30_000)
    check("读条目:那一刻前后", len(r["excerpts"]) == 5)
    check("读日摘要:全文最多 3000 字", len(rt.read(a, "day", "pg1", 0, 0)["excerpts"][0]["text"]) == rt.DAY_FULL_CHARS)
    check("读不在的笔记:None", rt.read(a, "note", "nX", 0, 0) is None)
    r = rt.read_day(a, "2025-12-09", T0 - 3600_000, T0 + 20 * 3600_000)
    check("某天:有日摘要给日摘要", r["digest"] is True and r["excerpts"][0]["ref"] == "pg1")
    r = rt.read_day(a, "2025-12-10", T0 + DAY - 3600_000, T0 + DAY + 20 * 3600_000)
    check("某天没有日摘要:列那天的笔记", r["digest"] is False and [x["ref"] for x in r["excerpts"]] == ["n2"])
    r = rt.around(a, "sentence", "c1:30000", T0 + 30_000, 3 * 60_000)
    check("出处框:还在、前后的原话", r["exists"] and len(r["sentences"]) == 5)

    print("索引跟着写入和忘掉走")
    a.put_captures("dev", [capture("c3", T0 + 2 * DAY, ["新来的一句关于报销"])])
    check("新交的采集马上搜得到", any(x["ref"] == "c3:0" for x in rt.search(a, "报销", "ALL", 0, 2**62)["excerpts"]))
    a.put_captures("dev", [capture("c3", T0 + 2 * DAY, ["重转以后变成发票"])])
    check("同一条采集重交:旧的字搜不到了,新的搜得到", not rt.search(a, "报销", "ALL", 0, 2**62)["excerpts"]
          and rt.search(a, "发票", "ALL", 0, 2**62)["excerpts"])
    a.put_records([note("n3", T0 + 10_000, T0 + 40_000, "新切法", "重新写的", [])], [], [])
    check("规则 6 换掉的旧笔记搜不到了", not any(x["ref"] == "n1" for x in rt.search(a, "预算会", "ALL", 0, 2**62)["excerpts"]))
    a.forget([{"id": "f1", "startMs": T0 + 10_000, "endMs": T0 + 20_000}])
    r = rt.search(a, "三十万", "ALL", 0, 2**62)
    check("忘掉以后:那句话搜不到了", not any(x["kind"] == "sentence" and "三十万" in x["text"] for x in r["excerpts"]))
    check("……出处框说它不在了", rt.around(a, "sentence", "c1:10000", T0 + 10_000, 60_000)["exists"] is False)
    check("……读那一刻前后也读不到它", all("三十万" not in x["text"] for x in rt.read(a, "sentence", "c1:10000", T0 + 10_000, T0 + 10_000)["excerpts"]))
    b = Archive(d, "p1")
    check("重新打开(索引重建):照样搜得到", rt.search(b, "爬山", "ALL", 0, 2**62)["excerpts"])
    check("另一个成员的归档里什么都搜不到", not rt.search(Archive(d, "p2"), "爬山", "ALL", 0, 2**62)["excerpts"])


def test_endpoints() -> None:
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.server import create_app

    print("记录工具端点(前门)")
    d = Path(tempfile.mkdtemp(prefix="aac-tools-ep-"))
    cfg = load(d)
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    with TestClient(create_app(cfg, registry=reg)) as c:
        M = {"Authorization": f"Bearer {http_token_of(mk)}"}
        D = {"Authorization": f"Bearer {http_token_of(dk)}"}
        r = c.post("/v1/records/search", headers=M, json={"query": "预算"})
        check("还没同步过:404 no_archive,也不替人建空归档", r.status_code == 404 and not (d / "people" / mom.id).exists())
        c.post("/v1/sync/hello", headers=M)          # 手机每次同步都先 hello(归档由它建)
        c.post("/v1/sync/hello", headers=D)
        c.post("/v1/sync/captures", headers=M, json={"captures": [capture("c1", T0, ["市场部预算三十万", "研发预算五十万"])]})
        c.post("/v1/sync/captures", headers=D, json={"captures": [capture("d1", T0, ["爸爸说的预算"])]})
        r = c.post("/v1/records/search", headers=M, json={"query": "预算", "mode": "ANY", "fromMs": 0, "toMs": 2**62})
        texts = [x["text"] for x in r.json()["excerpts"]]
        check("检索:只在自己的归档里", r.status_code == 200 and "市场部预算三十万" in texts and "爸爸说的预算" not in texts)
        r = c.post("/v1/records/read", headers=M, json={"kind": "sentence", "ref": "c1:0", "startMs": T0, "endMs": T0})
        check("读原话", r.status_code == 200 and len(r.json()["excerpts"]) == 2)
        check("读不在的笔记:410", c.post("/v1/records/read", headers=M,
                                         json={"kind": "note", "ref": "nX", "startMs": 0, "endMs": 0}).status_code == 410)
        r = c.post("/v1/records/around", headers=D, json={"kind": "sentence", "ref": "c1:0", "atMs": T0})
        check("爸爸问妈妈那句话:在爸爸的归档里不存在,也看不到妈妈的原话",
              r.status_code == 200 and r.json()["exists"] is False and r.json()["sentences"] == [])
        check("没带钥匙:401", c.post("/v1/records/search", json={"query": "预算"}).status_code == 401)
        check("缺时间:400", c.post("/v1/records/read", headers=M, json={"kind": "sentence", "ref": "c1:0"}).status_code == 400)
        r = c.post("/v1/records/notes", headers=M, json={"fromMs": 0, "toMs": 2**62})
        r2 = c.post("/v1/records/items", headers=M, json={"kind": "action"})
        r3 = c.post("/v1/records/day", headers=M, json={"date": "2025-12-09", "fromMs": T0 - 3600_000, "toMs": T0 + 3600_000})
        check("列笔记、列条目、某天:都通", r.status_code == r2.status_code == r3.status_code == 200 and r3.json()["digest"] is False)


def test_assistant_turns() -> None:
    print("AAC 以前说的话(CONV-7):找得到,标着 AAC")
    d, a = setup()
    turn = {"id": "t1", "threadId": "th", "seq": 1, "startMs": T0 + 60_000, "endMs": T0 + 65_000,
            "replyToStartMs": T0 + 10_000, "replyToEndMs": T0 + 18_000, "text": "AAC 说市场部的预算大概是三十万。",
            "language": "zh", "spoken": True, "interrupted": False, "lookedUp": True, "sources": [[T0 + 10_000, T0 + 18_000]],
            "generator": "LOCAL/m", "updatedAt": 1, "createdAt": 1}
    a.put_records([], [], [], [turn])
    hits = [x for x in rt.search(a, "市场部 预算", "ANY", 0, 2**62)["excerpts"] if x["kind"] == "assistant"]
    check("检索找得到 AAC 的话,kind 是 assistant、label 是 AAC", len(hits) == 1 and hits[0]["ref"] == "t1" and hits[0]["label"] == "AAC")
    r = rt.read(a, "assistant", "t1", 0, 0)
    check("读它:它回答的那句话前后的原话,再加它自己", r["excerpts"][-1]["kind"] == "assistant"
          and any(x["kind"] == "sentence" for x in r["excerpts"]))
    check("出处框:还在", rt.around(a, "assistant", "t1", T0 + 60_000, 60_000)["exists"])
    a.forget([{"id": "f1", "startMs": T0 + 10_000, "endMs": T0 + 20_000}])
    check("忘掉它回答的那句话:它也没了,搜不到", not [x for x in rt.search(a, "市场部 预算", "ANY", 0, 2**62)["excerpts"] if x["kind"] == "assistant"]
          and rt.around(a, "assistant", "t1", 0, 0)["exists"] is False)


if __name__ == "__main__":
    test_tokens()
    test_assistant_turns()
    test_tools()
    test_endpoints()
    print(f"✅ 记录工具测试全部通过({passed} 项)")
