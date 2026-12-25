"""电脑自己回答问题(ask.py,QA-9、HH-15):先检索一次、工具循环、上限、出处核对、追问、"没找到"、模型出错、
格式不对、/v1/ask 端点(没有归档、没有模型、不允许远程模型、成员之间分开、忘掉以后对话丢掉)。
模型是照剧本回话的假模型,不连真的模型服务。

跑法:cd companion && .venv/bin/python -m tests.ask_test
全在临时目录里,不碰 companion/data。
"""
from __future__ import annotations

import json
import os
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion import ask as askmod  # noqa: E402
from aac_companion.archive import Archive  # noqa: E402
from aac_companion.notewriter import ModelError  # noqa: E402
from tests.recordtools_test import T0, DAY, capture, item, note  # noqa: E402

passed = 0
TZ = "Asia/Shanghai"
NOW = T0 + 2 * DAY          # 2025-12-11 17:00


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def archive() -> Archive:
    a = Archive(Path(tempfile.mkdtemp(prefix="aac-ask-")), "p1")
    a.put_captures("dev", [
        capture("c1", T0, ["今天开会说一下预算", "市场部预算三十万", "研发预算五十万", "Bob 下周五之前交初稿", "初稿交给王经理"]),
        capture("c2", T0 + DAY, ["周末去爬山", "我们七点在地铁站见"]),
    ])
    a.put_records([note("n1", T0, T0 + 50_000, "预算会", "定了市场和研发的预算", [
        item("i1", "decision", "市场部预算三十万", T0 + 10_000, 0),
        item("i2", "action", "交初稿", T0 + 30_000, 1, owner="Bob", due="2025-12-19")])], [], [])
    return a


class Script:
    """照剧本回话;记下每一轮收到的用户消息。"""

    def __init__(self, *replies):
        self.replies = list(replies)
        self.seen: list[str] = []

    def __call__(self, system: str, user: str) -> str:
        assert "私人记忆助手" in system
        self.seen.append(user)
        r = self.replies.pop(0) if self.replies else '{"answer": "没找到", "found": false}'
        if isinstance(r, Exception):
            raise r
        return r if isinstance(r, str) else json.dumps(r, ensure_ascii=False)


def handle_of(user: str, text: str) -> str:
    for line in user.splitlines():
        if line.startswith("[") and text in line:
            return line[1:line.index("]")]
    raise AssertionError(f"材料里没有「{text}」")


def test_engine() -> None:
    print("回答的循环")
    a = archive()

    # 1) 代码先检索一次,模型直接回答,出处核对
    m = Script()
    eng = askmod.AskEngine(a, TZ, m, now=lambda: NOW)
    s = askmod.Session()

    def first_answer(system, user):
        m.seen.append(user)
        h = handle_of(user, "研发预算五十万")
        return json.dumps({"answer": f"研发预算五十万 [{h}],另外 [S99] 是编的。", "found": True}, ensure_ascii=False)

    eng.call = first_answer
    r = eng.ask(s, "研发的预算是多少")
    check("第一轮之前代码已经检索过,材料里有原话", "原话:研发预算五十万" in m.seen[0])
    check("回答带出处,出处是给过模型的那句", r["found"] and r["citations"][0]["text"] == "研发预算五十万"
          and r["citations"][0]["kind"] == "sentence")
    check("没给过的编号单独列出来", r["unknownHandles"] == ["S99"])
    check("时间说明里有今天和最近两周", "今天是 2025-12-11 周四" in m.seen[0] and "最近两周:" in m.seen[0])

    # 2) 工具:模型调 list_items,再回答;时间说法由代码算好
    m = Script({"tool": "list_items", "kind": "action", "from": "2025-12-01", "to": "2025-12-11"}, None)

    def second(system, user):
        m.seen.append(user)
        if len(m.seen) == 1:
            return json.dumps({"tool": "list_items", "kind": "action", "from": "2025-12-01", "to": "2025-12-11"})
        h = handle_of(user, "交初稿")
        return json.dumps({"answer": f"Bob 要交初稿,截止 12 月 19 日 [{h}]", "found": True}, ensure_ascii=False)

    eng.call = second
    r = eng.ask(askmod.Session(), "前天说的待办有哪些")
    check("问题里的时间已经算好给模型", "「前天」= 2025-12-09" in m.seen[0])
    check("工具调用了一次,第二轮材料里有条目(带负责人和截止)", r["toolCalls"] == 1 and r["toolLog"] == ["list_items"]
          and "负责人 Bob" in m.seen[1])
    check("出处是条目", r["citations"][0]["kind"] == "item")

    # 3) 追问:上一轮的出处继续给模型看,前一问一答带上
    seen = []

    def follow(system, user):
        seen.append(user)
        return json.dumps({"answer": "交给王经理 [S5]", "found": True}, ensure_ascii=False)

    eng.call = follow
    s2 = askmod.Session()
    eng.call = first_answer
    m = Script()
    eng.ask(s2, "研发的预算是多少")
    eng.call = follow
    r = eng.ask(s2, "那初稿交给谁")
    check("追问时带上之前的问答", "之前的对话" in seen[0] and "问:研发的预算是多少" in seen[0])

    # 4) 工具次数有上限:一直要调工具的模型会被停下
    always_tool = Script(*[{"tool": "search", "query": "预算"}] * 20)
    eng.call = always_tool
    r = eng.ask(askmod.Session(), "预算")
    check("最多 4 次工具,之后不再执行", r["toolCalls"] == askmod.MAX_TOOL_CALLS and len(always_tool.seen) <= askmod.MAX_TOOL_CALLS + 3)
    check("用完了还要调:按没找到结束", r["found"] is False)

    # 5) "没找到"开头却标 found:按回答说的算
    eng.call = Script({"answer": "没找到王经理的电话。", "found": True})
    r = eng.ask(askmod.Session(), "王经理的电话")
    check("开头说没找到 → found=false", r["found"] is False and r["uncited"] is False)

    # 6) 格式不对两次:原话当回答
    eng.call = Script("就是五十万。", "还是五十万。")
    r = eng.ask(askmod.Session(), "研发预算")
    check("两次都不是 JSON:原话收下并标出来", r["looseFormat"] and r["answer"] == "还是五十万。")

    # 7) 模型出错
    eng.call = Script(ModelError("模型服务连不上"))
    r = eng.ask(askmod.Session(), "研发预算")
    check("模型出错:error 有原因,回答为空", r["error"] == "模型服务连不上" and r["answer"] == "")

    # 8) 英文问题要英文回答;参数不对的工具不执行
    seen = []

    def bad_tool(system, user):
        seen.append(user)
        if len(seen) == 1:
            return json.dumps({"tool": "search", "query": "hiking", "from": "last week"})
        return json.dumps({"answer": "They meet at seven [S1]", "found": True})

    eng.call = bad_tool
    r = eng.ask(askmod.Session(), "when do we meet for hiking")
    check("英文问题:结尾要求英文", "Write the answer in English." in seen[0])
    check("日期写错的工具不执行并告诉模型", "参数不对" in seen[1] and r["toolCalls"] == 1)

    # 9) 解析
    check("回复里夹着 ``` 和别的话也能取出 JSON", askmod.parse_object('好的\n```json\n{"answer": "a {b}", "found": true}\n```')["answer"] == "a {b}")
    check("出处只认方括号里的", askmod.cited_handles("N2 说了 [S3][I1] 和【D2】") == ["S3", "I1", "D2"])
    check("AAC 自己以前的回答的编号也认(A),每一种材料的字母都在",
          askmod.cited_handles("AAC 说过 [A1],原话是 [S2, a3]") == ["A1", "S2", "A3"]
          and all(askmod.cited_handles(f"[{p}7]") == [f"{p}7"] for p in askmod.PREFIX.values()))
    # 和手机、网页同一条规则:挨着汉字、标点的认;挨着英文字母或数字的不认;数字只认半角
    check("编号挨着汉字也认,挨着字母数字不认",
          askmod.cited_handles("预算八十万 [见S1] 还有 [S1和S2]、【S3、N4】") == ["S1", "S2", "S3", "N4"]
          and askmod.cited_handles("[XS1] [S1x] [S12345678] [S１] [2S3]") == [])

    # 10) 出处是 AAC 自己以前的回答(CONV-7):编号认得出、能打开;出处只有它时标出来
    a = archive()
    a.put_records([], [], [], [{
        "id": "t1", "threadId": "th", "seq": 1, "startMs": T0 + 60_000, "endMs": T0 + 65_000,
        "replyToStartMs": T0 + 10_000, "replyToEndMs": T0 + 18_000, "text": "猫的名字可以叫 Whiskers。",
        "language": "zh", "spoken": True, "interrupted": False, "lookedUp": False, "sources": [],
        "generator": "LOCAL/m", "updatedAt": 1, "createdAt": 1}])
    eng = askmod.AskEngine(a, TZ, None, now=lambda: NOW)
    seen = []

    def aac_only(system, user):
        seen.append(user)
        return json.dumps({"answer": f"AAC 当时建议叫 Whiskers [{handle_of(user, 'Whiskers')}]。", "found": True}, ensure_ascii=False)

    eng.call = aac_only
    r = eng.ask(askmod.Session(), "AAC 之前建议猫叫什么名字 Whiskers")
    check("AAC 的话作为材料给了模型,编号是 A 开头、写明是 AAC 当时说的",
          handle_of(seen[0], "Whiskers").startswith("A") and "AAC 当时说" in seen[0])
    check("回答引了它:认得出、是出处,不算没给过的编号", len(r["citations"]) == 1 and r["citations"][0]["kind"] == "assistant"
          and r["citations"][0]["handle"].startswith("A") and r["unknownHandles"] == [] and r["uncited"] is False)
    check("出处只有 AAC 自己的回答:标出来", r["onlyAacSources"] is True)

    def mixed(system, user):
        return json.dumps({"answer": f"研发预算五十万 [{handle_of(user, '研发预算五十万')}],AAC 也这样说过 [{handle_of(user, 'Whiskers')}]。",
                           "found": True}, ensure_ascii=False)

    a.put_records([], [], [], [{
        "id": "t2", "threadId": "th", "seq": 2, "startMs": T0 + 70_000, "endMs": T0 + 75_000,
        "replyToStartMs": T0 + 20_000, "replyToEndMs": T0 + 28_000, "text": "研发预算是五十万,Whiskers 也行。",
        "language": "zh", "spoken": True, "interrupted": False, "lookedUp": True, "sources": [],
        "generator": "LOCAL/m", "updatedAt": 1, "createdAt": 1}])
    eng.call = mixed
    r = eng.ask(askmod.Session(), "研发预算五十万 Whiskers")
    check("出处里还有记录里的原话:不标", len(r["citations"]) == 2 and r["onlyAacSources"] is False)
    eng.call = lambda system, user: json.dumps({"answer": "没找到相关记录。", "found": False}, ensure_ascii=False)
    check("没有出处:不标", eng.ask(askmod.Session(), "完全无关的问题")["onlyAacSources"] is False)


def test_endpoint() -> None:
    print("/v1/ask 端点")
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app

    d = Path(tempfile.mkdtemp(prefix="aac-ask-ep-"))
    reg = Registry(d, computer_name="测试电脑")
    mom = reg.add_person("妈妈")
    dad = reg.add_person("爸爸")
    _, mom_code = reg.add_device(mom.id, "妈妈的手机")
    _, dad_code = reg.add_device(dad.id, "爸爸的手机")
    H = lambda code: {"Authorization": f"Bearer {http_token_of(code)}"}  # noqa: E731

    calls = []
    paths = []

    def fake_call(self, model, system, user, path, hard, deadline=None):
        calls.append(user)
        paths.append((path, hard, deadline is not None))
        return Reply(json.dumps({"answer": "研发预算五十万 [S1]", "found": True}, ensure_ascii=False), f"pc/{model}")

    from aac_companion import notesworker
    from aac_companion.notewriter import Reply
    notesworker.NotesWorker.ask_call = fake_call
    notesworker.NotesWorker._model_name = lambda self: "fake-model"

    def app_with(upstream: str | None, remote: bool = False):
        for k in ("AAC_COMPANION_MODEL_UPSTREAM", "AAC_COMPANION_MODEL_REMOTE", "AAC_COMPANION_NOTES"):
            os.environ.pop(k, None)
        if upstream:
            os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = upstream
        if remote:
            os.environ["AAC_COMPANION_MODEL_REMOTE"] = "1"
        os.environ["AAC_COMPANION_NOTES"] = "0"
        cfg = load(d)
        return TestClient(create_app(cfg, registry=reg))

    with app_with("http://127.0.0.1:9") as c:
        r = c.post("/v1/ask", json={"question": "研发预算"}, headers=H(mom_code))
        check("没有归档:409 no_archive", r.status_code == 409 and r.json()["error"] == "no_archive")
        c.post("/v1/sync/hello", json={"settings": {"archive": "full"}}, headers=H(mom_code))
        r = c.post("/v1/sync/captures", json={"captures": [capture("c1", T0, ["研发预算五十万"])]}, headers=H(mom_code))
        check("妈妈交了一段", r.status_code == 200)
        r = c.post("/v1/ask", json={"question": "研发预算", "tz": TZ}, headers=H(mom_code))
        body = r.json()
        check("回答带对话 id、模型、出处", r.status_code == 200 and body["found"] and body["conversation"]
              and body["model"] == "pc/fake-model" and body["citations"][0]["text"] == "研发预算五十万")
        check("手机设备来问:打字那一路、普通档、带着时限", paths[-1] == ("typed", False, True))
        conv = body["conversation"]
        r = c.post("/v1/ask", json={"question": "研发预算", "conversation": conv}, headers=H(dad_code))
        check("爸爸没有归档:问不到妈妈的", r.status_code == 409)
        r = c.post("/v1/ask", json={"question": "再说一遍", "conversation": conv}, headers=H(mom_code))
        check("同一个对话可以追问", r.status_code == 200 and "之前的对话" in calls[-1])
        c.post("/v1/sync/forget", json={"spans": [{"id": "f1", "startMs": T0 - 1, "endMs": T0 + 60_000, "createdAt": 1}]},
               headers=H(mom_code))
        r = c.post("/v1/ask", json={"question": "再说一遍", "conversation": conv}, headers=H(mom_code))
        check("忘掉一段以后,内存里的对话也丢了", r.status_code == 200 and "之前的对话" not in calls[-1])
        check("空问题 400", c.post("/v1/ask", json={"question": " "}, headers=H(mom_code)).status_code == 400)
        check("坏的对话 id 400", c.post("/v1/ask", json={"question": "x", "conversation": "../x"}, headers=H(mom_code)).status_code == 400)
        check("没有钥匙 401", c.post("/v1/ask", json={"question": "x"}).status_code == 401)

    with app_with(None) as c:
        r = c.post("/v1/ask", json={"question": "研发预算"}, headers=H(mom_code))
        check("没有模型:503 no_model", r.status_code == 503 and r.json()["error"] == "no_model")

    with app_with("http://127.0.0.1:9", remote=True) as c:
        r = c.post("/v1/ask", json={"question": "研发预算"}, headers=H(mom_code))
        check("模型在外面、本人没允许:503 no_model_allowed", r.status_code == 503 and r.json()["error"] == "no_model_allowed")
        h = c.post("/v1/sync/hello", json={"settings": {"notesRemoteAllowed": True}}, headers=H(mom_code)).json()
        check("hello 说电脑的模型在外面", h.get("model", {}).get("remote") is True)
        r = c.post("/v1/ask", json={"question": "研发预算"}, headers=H(mom_code))
        check("老手机只送了写笔记的开关:照它", r.status_code != 503 or r.json()["error"] != "no_model_allowed")
        c.post("/v1/sync/hello", json={"settings": {"notesRemoteAllowed": True, "askRemoteAllowed": False}}, headers=H(mom_code))
        r = c.post("/v1/ask", json={"question": "研发预算"}, headers=H(mom_code))
        check("提问的开关关着(QA-3a):哪怕写笔记允许,也 503 no_model_allowed",
              r.status_code == 503 and r.json()["error"] == "no_model_allowed")
        c.post("/v1/sync/hello", json={"settings": {"askRemoteAllowed": True}}, headers=H(mom_code))
        r = c.post("/v1/ask", json={"question": "研发预算"}, headers=H(mom_code))
        check("提问的开关开着:不拦", r.status_code != 503 or r.json()["error"] != "no_model_allowed")


def main() -> None:
    test_engine()
    test_endpoint()
    print(f"✅ 电脑回答问题测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
