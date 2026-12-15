"""提问和对话的答复上限(replylimits.py)和电脑自己回答问模型的那一次(notesworker.ask_call):
问题分档(两端共用的例子 protocol/testdata/question-tiers.json)、各路的上限(网页 = 手机打字 ×2、难 > 普通、对话思考最少)、
按上下文长度收一收、环境变量、等多久、思考上限、回 400 去掉再问并记住、思考上限不起作用、空着用完了 token 关思考重问一次、
时限、/v1/models 的上下文长度、/v1/ask 和网页走哪一路、日志里没有内容。

跑法:cd companion && .venv/bin/python -m tests.replylimits_test
模型服务是假的(本机临时端口),不连真的模型服务;全是编的话。
"""
from __future__ import annotations

import json
import logging
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion import ask as askmod  # noqa: E402
from aac_companion import notesworker as nwk  # noqa: E402
from aac_companion import replylimits as rl  # noqa: E402
from aac_companion.notewriter import ModelError  # noqa: E402

passed = 0
SECRET = "机密暗号丁戊己"                     # 问题、思考、答复里都带着它:日志里不能出现
VECTORS = Path(__file__).resolve().parents[2] / "protocol/testdata/question-tiers.json"


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


# ---- 纯函数 ----

def test_vectors() -> None:
    print("两端共用的例子(protocol/testdata/question-tiers.json)")
    d = json.loads(VECTORS.read_text(encoding="utf-8"))
    r = d["rules"]
    check("规则里的数和代码一样", (r["longUnits"], r["mediumUnits"], r["latinWordWeight"], r["bigContextChars"], r["wideRangeDays"],
                              r["enumCommas"], r["questionMarks"], r["weakNeeded"])
          == (rl.LONG_UNITS, rl.MEDIUM_UNITS, rl.LATIN_WORD_WEIGHT, rl.BIG_CONTEXT_CHARS, rl.WIDE_RANGE_DAYS,
              rl.ENUM_COMMAS, rl.QUESTION_MARKS, rl.WEAK_NEEDED))
    check("规则里的词和代码一样", r["cuesZh"] == list(rl.CUES_ZH) and r["cuesEn"] == list(rl.CUES_EN)
          and r["multiZh"] == list(rl.MULTI_ZH) and r["multiEn"] == list(rl.MULTI_EN)
          and r["signals"] == list(rl.SIGNALS) and r["strong"] == list(rl.STRONG))
    c = r["clamp"]
    check("收一收的数和代码一样", (c["defaultMaxModelLen"], c["promptOverhead"], c["margin"], c["minMaxTokens"], c["answerRoom"])
          == (rl.DEFAULT_MAX_MODEL_LEN, rl.PROMPT_OVERHEAD, rl.CLAMP_MARGIN, rl.MIN_MAX_TOKENS, rl.ANSWER_ROOM))
    check("例子至少 30 个", len(d["cases"]) >= 30)
    bad = []
    for case in d["cases"]:
        sig = rl.signals(case["question"], case["contextChars"], case["rangeDays"])
        hard = rl.is_hard(case["question"], case["contextChars"], case["rangeDays"])
        if sig != case["expect"]["signals"] or hard != case["expect"]["hard"]:
            bad.append(case["name"])
    check(f"分档的 {len(d['cases'])} 个例子都对" + (f"(不对:{bad})" if bad else ""), not bad)
    check("难和普通的例子都有", {c["expect"]["hard"] for c in d["cases"]} == {True, False})
    bad = [c["name"] for c in d["clamp"]
           if rl.clamp(c["maxTokens"], c["thinkingBudget"], c["promptChars"], c["maxModelLen"])
           != (c["expect"]["maxTokens"], c["expect"]["thinkingBudget"])]
    check(f"收一收的 {len(d['clamp'])} 个例子都对" + (f"(不对:{bad})" if bad else ""), not bad)
    table = {(p, t): [v["maxTokens"], v["thinkingBudget"], v["firstTokenS"], v["callS"], v["questionS"]]
             for p, tiers in d["limits"].items() for t, v in tiers.items()}
    check("各路的上限和代码的表一样", table == {k: [v.max_tokens, v.thinking_budget, v.first_token_s, v.call_s, v.question_s]
                                         for k, v in rl.TABLE.items()})


def test_table() -> None:
    print("各路的上限")
    T = rl.TABLE
    for t in (rl.NORMAL, rl.HARD):
        w, p = T[(rl.PATH_WEB, t)], T[(rl.PATH_TYPED, t)]
        check(f"网页 = 手机打字 ×2({t}:max_tokens 和思考上限)",
              w.max_tokens == 2 * p.max_tokens and w.thinking_budget == 2 * p.thinking_budget)
    for path in rl.PATHS:
        n, h = T[(path, rl.NORMAL)], T[(path, rl.HARD)]
        check(f"难 > 普通({path}):max_tokens、思考上限、一次调用、整个提问都更大",
              h.max_tokens > n.max_tokens and h.thinking_budget > n.thinking_budget and h.call_s >= n.call_s
              and h.question_s > n.question_s)
    for t in (rl.NORMAL, rl.HARD):
        conv = T[(rl.PATH_CONVERSATION, t)]
        check(f"对话思考最少、等得最短({t})", all(conv.thinking_budget < T[(p, t)].thinking_budget and conv.call_s < T[(p, t)].call_s
                                         and conv.first_token_s < T[(p, t)].first_token_s
                                         for p in (rl.PATH_TYPED, rl.PATH_WEB)))
    check("计时测试定的数", [(T[k].max_tokens, T[k].thinking_budget, T[k].call_s) for k in
                        [(rl.PATH_TYPED, rl.NORMAL), (rl.PATH_TYPED, rl.HARD), (rl.PATH_WEB, rl.NORMAL), (rl.PATH_WEB, rl.HARD),
                         (rl.PATH_CONVERSATION, rl.NORMAL), (rl.PATH_CONVERSATION, rl.HARD)]]
          == [(16384, 2000, 180), (32768, 6000, 300), (32768, 4000, 300), (65536, 12000, 480), (8192, 500, 90), (16384, 1500, 120)])
    check("每档留给答复的不少于 2000(思考上限 + 2000 <= max_tokens)",
          all(v.thinking_budget + rl.ANSWER_ROOM <= v.max_tokens for v in T.values()))
    check("一次提问的时限不小于一次调用的", all(v.question_s >= v.call_s for v in T.values()))
    check("按思考上限算的时间都不超过表里的(表是计时测试给的,留了排队的余量)",
          all(rl.scaled_call_s(v.thinking_budget) <= v.call_s for v in T.values()))
    check("不按 max_tokens 算(65536 按每秒 30 个要 2000 多秒):不带思考上限时用表里的时间",
          rl.scaled_call_s(None) == 0 and T[(rl.PATH_WEB, rl.HARD)].call_s == 480)
    check("按思考上限算出来的最多 MAX_CALL_S(900 秒)", rl.scaled_call_s(200_000) == rl.MAX_CALL_S == 900
          and rl.scaled_call_s(12000) == 464)
    from aac_companion.server import MODEL_TIMEOUT_S
    longest = max(T[(p, t)].call_s for p in (rl.PATH_TYPED, rl.PATH_CONVERSATION) for t in (rl.NORMAL, rl.HARD))
    check("转给模型服务的总时限不小于手机最长的一次调用 + 30 秒", MODEL_TIMEOUT_S >= longest + 30)


def test_env() -> None:
    print("电脑上的环境变量")
    check("没设:和表一样", rl.pc_table({}) == rl.TABLE)
    t = rl.pc_table({"AAC_COMPANION_ASK_MAX_TOKENS": "40000", "AAC_COMPANION_ASK_THINKING_BUDGET": "8000",
                     "AAC_COMPANION_ASK_HARD_MAX_TOKENS": "100000", "AAC_COMPANION_ASK_HARD_THINKING_BUDGET": "30000"})
    wn, wh, pn, ph = t[(rl.PATH_WEB, rl.NORMAL)], t[(rl.PATH_WEB, rl.HARD)], t[(rl.PATH_TYPED, rl.NORMAL)], t[(rl.PATH_TYPED, rl.HARD)]
    check("网页两档照设置", (wn.max_tokens, wn.thinking_budget, wh.max_tokens, wh.thinking_budget) == (40000, 8000, 100000, 30000))
    check("手机设备来问(打字那一路)跟着是一半", (pn.max_tokens, pn.thinking_budget, ph.max_tokens, ph.thinking_budget)
          == (20000, 4000, 50000, 15000))
    check("思考上限调大了,等的时间跟着加长(按思考上限算,不按 max_tokens)",
          wh.call_s == rl.scaled_call_s(30000) == 900 and wh.question_s >= wh.call_s and wn.call_s == 330)
    check("对话不受影响", t[(rl.PATH_CONVERSATION, rl.NORMAL)] == rl.TABLE[(rl.PATH_CONVERSATION, rl.NORMAL)])
    t = rl.pc_table({"AAC_COMPANION_ASK_THINKING_BUDGET": "off", "AAC_COMPANION_ASK_MAX_TOKENS": "很多",
                     "AAC_COMPANION_ASK_HARD_MAX_TOKENS": "4096"})
    wn = t[(rl.PATH_WEB, rl.NORMAL)]
    check("off = 不带思考上限,打字那一路也不带;写错了用默认;不带上限时用表里的时间(不按 max_tokens 算)",
          wn.thinking_budget is None and t[(rl.PATH_TYPED, rl.NORMAL)].thinking_budget is None and wn.max_tokens == 32768
          and (wn.call_s, wn.question_s) == (300, 600))
    wh = rl.pc_table({"AAC_COMPANION_ASK_HARD_THINKING_BUDGET": "off", "AAC_COMPANION_ASK_HARD_MAX_TOKENS": "65536"})[(rl.PATH_WEB, rl.HARD)]
    check("难档不带思考上限:一次调用还是 480 秒、一次提问 900 秒(不是按 65536 算的 2000 多秒)",
          wh.thinking_budget is None and (wh.call_s, wh.question_s) == (480, 900))
    check("难档设得比普通档小:用普通档的", t[(rl.PATH_WEB, rl.HARD)].max_tokens == 32768)


def test_context_limit_in() -> None:
    print("放不下时报错里的上下文长度")
    # jet 的 vLLM 实际回的两种(2026-12-14 用编的提示试的),和 llama.cpp 的
    check("提示 + max_tokens 太多", rl.context_limit_in(
        '{"error":{"message":"This model\'s maximum context length is 32768 tokens. However, you requested 32768 output tokens '
        'and your prompt contains at least 73 input tokens, for a total of at least 32841 tokens.","code":400}}') == 32768)
    check("max_tokens 本身就太大", rl.context_limit_in(
        '{"error":{"message":"max_tokens=65536 cannot be greater than max_model_len=max_total_tokens=16384. '
        'Please request fewer output tokens.","code":400}}') == 16384)
    check("llama.cpp", rl.context_limit_in('{"error":{"type":"exceed_context_size_error","n_prompt_tokens":9000,"n_ctx": 8192}}') == 8192)
    check("别的 400:没有", rl.context_limit_in('{"error":{"message":"unknown field thinking_token_budget"}}') is None
          and rl.context_limit_in("") is None)


def test_signals_misc() -> None:
    print("分档的细节")
    check("长度:汉字一个算一,英文词一个算二,表情不算", rl.length_units("预算 budget 😀") == 4)
    check("问的天数不知道:不算", rl.signals("总结", 0, None) == ["cue"])
    check("同一个问题,材料多了就算难", not rl.is_hard("研发预算是多少", 100, 1) and rl.is_hard("研发预算是多少", 9000, 1))


# ---- 问模型的那一次 ----

class Upstream:
    """冒充 vLLM:GET /v1/models 带 max_model_len;POST 时 respond(请求体) -> (状态码, 应答)。"""

    def __init__(self, respond, max_model_len: int | None = 131072):
        self.bodies: list[dict] = []
        up = self

        class H(BaseHTTPRequestHandler):
            def _send(self, code, out):
                data = json.dumps(out, ensure_ascii=False).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                m = {"id": "fake-35b", "object": "model"}
                if max_model_len is not None:
                    m["max_model_len"] = max_model_len
                self._send(200, {"data": [m]})

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                up.bodies.append(body)
                self._send(*respond(body))

            def log_message(self, *a):
                pass

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.srv.server_address[1]}"

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()


def completion(content: str, finish: str = "stop", ctok: int = 300, thought: bool = True, rtok: int | None = None) -> dict:
    msg = {"role": "assistant", "content": content}
    if thought:
        msg["reasoning"] = f"想了想{SECRET}" * 20
    usage = {"prompt_tokens": 2345, "completion_tokens": ctok, "total_tokens": 2345 + ctok}
    if rtok is not None:
        usage["completion_tokens_details"] = {"reasoning_tokens": rtok}
    return {"choices": [{"index": 0, "finish_reason": finish, "message": msg}], "usage": usage}


ANSWER = '{"answer": "%s研发预算五十万 [S1]", "found": true}' % SECRET


def vllm_like(body: dict):
    """思考上限、关思考都认;思考停在上限 − 1 然后作答"""
    if body.get("chat_template_kwargs") == {"enable_thinking": False}:
        return 200, completion(ANSWER, thought=False, ctok=40)
    b = body.get("thinking_token_budget")
    if b:
        return 200, completion(ANSWER, ctok=b - 1 + 60)
    return 200, completion("", "length", body["max_tokens"])


def worker(url: str) -> nwk.NotesWorker:
    return nwk.NotesWorker(None, None, None, url)


class Logs(logging.Handler):
    def __init__(self):
        super().__init__(logging.DEBUG)
        self.lines: list[str] = []

    def emit(self, record):
        self.lines.append(record.getMessage())


def test_calls() -> None:
    print("电脑自己回答问模型:上限、思考上限、重问")
    logs = Logs()
    for name in ("aac.notes", "aac.ask"):
        lg = logging.getLogger(name)
        lg.addHandler(logs)
        lg.setLevel(logging.INFO)
    user = f"问题:{SECRET}研发预算是多少"
    up = Upstream(vllm_like)
    try:
        w = worker(up.url)
        r = w.ask_call("m", "系统", user, rl.PATH_WEB, False)
        b = up.bodies[-1]
        check("网页普通档:32768 / 思考上限 4000,不带关思考的开关", b["max_tokens"] == 32768 and b["thinking_token_budget"] == 4000
              and "chat_template_kwargs" not in b and r.text == ANSWER)
        w.ask_call("m", "系统", user, rl.PATH_WEB, True)
        check("网页难档:65536 / 12000", (up.bodies[-1]["max_tokens"], up.bodies[-1]["thinking_token_budget"]) == (65536, 12000))
        w.ask_call("m", "系统", user, rl.PATH_TYPED, False)
        w.ask_call("m", "系统", user, rl.PATH_TYPED, True)
        check("手机设备来问(打字那一路):16384 / 2000、32768 / 6000",
              [(b["max_tokens"], b["thinking_token_budget"]) for b in up.bodies[-2:]] == [(16384, 2000), (32768, 6000)])
        check("思考停在上限上作答:不记成不理", not w._unsupported)
        # 上下文长度从 /v1/models 读
        check("列模型时读到上下文长度", w._model_name() == "fake-35b" and w.max_model_len == 131072)
        w.max_model_len = 40000
        w.ask_call("m", "系统", "字" * 20000, rl.PATH_WEB, True)
        b = up.bodies[-1]
        check("提示很长、上下文小:max_tokens 收到剩下的,思考上限放得下就不动",
              b["max_tokens"] == 40000 - (20000 + 2 + 512) - 1024 and b["thinking_token_budget"] == 12000)
        w.ask_call("m", "系统", "字" * 30000, rl.PATH_WEB, True)
        b = up.bodies[-1]
        room = 40000 - (30000 + 2 + 512) - 1024
        check("剩下的放不下思考上限 + 2000:思考上限降到一半", b["max_tokens"] == room and b["thinking_token_budget"] == room // 2)
    finally:
        up.close()

    # 用完了 token、答复空着:关思考、同样的 max_tokens 再问一次
    def runs_out(body: dict):
        if body.get("chat_template_kwargs"):
            return 200, completion(ANSWER, thought=False, ctok=50)
        return 200, completion("", "length", body["max_tokens"], rtok=body.get("thinking_token_budget", body["max_tokens"]) - 1)

    up = Upstream(runs_out)
    try:
        w = worker(up.url)
        r = w.ask_call("m", "s", user, rl.PATH_TYPED, False)
        sent = [(b["max_tokens"], "thinking_token_budget" in b, b.get("chat_template_kwargs")) for b in up.bodies]
        check("空着用完了 token:关了思考、同样的 max_tokens 重问一次,答上来了",
              sent == [(16384, True, None), (16384, False, {"enable_thinking": False})] and r.text == ANSWER)
        check("思考 token 数报了、在上限以内:上限不记成不理", not w._unsupported)
    finally:
        up.close()

    # 报了思考 token 数、比上限多出一截 → 上限不起作用,以后不带、max_tokens 收到"上限 + 4096"
    def ignores_budget(body: dict):
        if body.get("chat_template_kwargs"):
            return 200, completion(ANSWER, thought=False, ctok=50)
        return 200, completion(ANSWER, ctok=9000, rtok=8800)

    up = Upstream(ignores_budget)
    try:
        w = worker(up.url)
        w.ask_call("m", "s", user, rl.PATH_TYPED, False)
        check("思考比上限多出一截(报了思考 token 数):上限记成不理", w._unsupported == {nwk.BUDGET_FIELD})
        w.ask_call("m", "s", user, rl.PATH_TYPED, False)
        b = up.bodies[-1]
        check("以后不带上限,max_tokens 收到上限 + 4096", "thinking_token_budget" not in b and b["max_tokens"] == 2000 + 4096)
    finally:
        up.close()

    # 没报思考 token 数:生成的减去答复字数还比上限多出一截 → 也看得出
    up = Upstream(lambda body: (200, completion(ANSWER, ctok=5000)))
    try:
        w = worker(up.url)
        w.ask_call("m", "s", user, rl.PATH_TYPED, False)
        check("没报思考 token 数,生成的比上限 + 答复多出一截:上限记成不理", w._unsupported == {nwk.BUDGET_FIELD})
    finally:
        up.close()
    up = Upstream(lambda body: (200, completion(ANSWER, ctok=2300)))
    try:
        w = worker(up.url)
        w.ask_call("m", "s", user, rl.PATH_TYPED, False)
        check("多出的不到 512:不算", not w._unsupported)
    finally:
        up.close()

    # 不认识的字段回 400:去掉再问,问成了记住(和写笔记同一个记法)
    def strict(body: dict):
        if "thinking_token_budget" in body or "chat_template_kwargs" in body:
            return 400, {"error": {"message": f"unknown field {SECRET}"}}
        return 200, completion(ANSWER)

    up = Upstream(strict)
    try:
        w = worker(up.url)
        r = w.ask_call("m", "s", user, rl.PATH_WEB, False)
        check("回 400:去掉思考上限再问一次,问成了", [("thinking_token_budget" in b) for b in up.bodies] == [True, False]
              and r.text == ANSWER)
        w.ask_call("m", "s", user, rl.PATH_WEB, False)
        check("记住了:以后不带,max_tokens 收到上限 + 4096", "thinking_token_budget" not in up.bodies[-1]
              and up.bodies[-1]["max_tokens"] == 4000 + 4096 and len(up.bodies) == 3)
    finally:
        up.close()

    # 关思考的开关回 400:不去掉开关再问(那样只是同一个问题再问一遍),记住,ModelError
    def no_switch(body: dict):
        if "chat_template_kwargs" in body:
            return 400, {"error": {"message": "unknown field"}}
        return 200, completion("", "length", body["max_tokens"], rtok=body.get("thinking_token_budget", 1) - 1)

    up = Upstream(no_switch)
    try:
        w = worker(up.url)
        try:
            w.ask_call("m", "s", user, rl.PATH_WEB, False)
            ok = False
        except ModelError:
            ok = True
        check("开关回 400:不再问第三次,记住关不了,答不上来", ok and len(up.bodies) == 2 and nwk.SWITCH_FIELD in w._unsupported)
        try:
            w.ask_call("m", "s", user, rl.PATH_WEB, False)
            ok = False
        except ModelError:
            ok = True
        check("记住之后:空着用完了 token 就不再重问", ok and len(up.bodies) == 3)
    finally:
        up.close()

    # 关了思考还是空着用完了 token:开关记成不理,ModelError
    up = Upstream(lambda body: (200, completion("", "length", body["max_tokens"], thought="chat_template_kwargs" not in body,
                                                rtok=1999 if "thinking_token_budget" in body else None)))
    try:
        w = worker(up.url)
        try:
            w.ask_call("m", "s", user, rl.PATH_TYPED, False)
            ok = False
        except ModelError as e:
            ok = "没来得及回答" in str(e)
        check("重问还是空着:只重问一次,开关记成不理,答不上来", ok and len(up.bodies) == 2 and w._unsupported == {nwk.SWITCH_FIELD})
    finally:
        up.close()

    # 关思考重问回来的是一个工具调用(计时测试里见过):照样交给提问的循环,ask.py 会再催一次"直接回答"
    up = Upstream(lambda body: (200, completion('```json\n{"tool": "list_notes"}\n```', thought=False)) if body.get("chat_template_kwargs")
                  else (200, completion("", "length", body["max_tokens"], rtok=1999)))
    try:
        w = worker(up.url)
        r = w.ask_call("m", "s", user, rl.PATH_TYPED, False)
        check("重问回来的是工具调用:原样交回(提问的循环去处理)", askmod.parse_object(r.text) == {"tool": "list_notes"})
    finally:
        up.close()

    # 时限:剩下的时间给 urlopen;时间到了不发请求;剩下不到 10 秒不重问
    seen: list[float] = []
    real = nwk.urllib.request.urlopen

    def spy(req, timeout=None):
        seen.append(timeout)
        raise OSError("不真的发")

    nwk.urllib.request.urlopen = spy
    try:
        w = worker("http://127.0.0.1:9")
        for path, hard in ((rl.PATH_WEB, False), (rl.PATH_WEB, True), (rl.PATH_TYPED, False), (rl.PATH_TYPED, True)):
            try:
                w.ask_call("m", "s", "u", path, hard)
            except ModelError:
                pass
        check("没给时限:一次调用等表里的时间(网页 300 / 480,打字 180 / 300)", seen == [300, 480, 180, 300])
        try:
            w.ask_call("m", "s", "u", rl.PATH_WEB, True, deadline=time.monotonic() + 42)
        except ModelError:
            pass
        check("给了时限:等的不超过剩下的", 40 <= seen[-1] <= 42)
        n = len(seen)
        try:
            w.ask_call("m", "s", "u", rl.PATH_WEB, True, deadline=time.monotonic() - 1)
            ok = False
        except ModelError as e:
            ok = str(e) == "模型太久没回"
        check("时间已经到了:不发请求", ok and len(seen) == n)
    finally:
        nwk.urllib.request.urlopen = real

    def slow_empty(body: dict):
        time.sleep(0.3)
        return 200, completion("", "length", body["max_tokens"], rtok=1999)

    up = Upstream(slow_empty)
    try:
        w = worker(up.url)
        try:
            w.ask_call("m", "s", user, rl.PATH_TYPED, False, deadline=time.monotonic() + 5)
            ok = False
        except ModelError:
            ok = True
        check("剩下不到 10 秒:空着用完了 token 也不重问", ok and len(up.bodies) == 1)
    finally:
        up.close()

    # 放不下:模型服务的上下文只有 20000、/v1/models 里没写 → 回 400 说了长度,记住,收一收再问一次(不去掉思考上限)
    def small(body: dict):
        if body["max_tokens"] + 100 > 20000:
            return 400, {"error": {"message": f"This model's maximum context length is 20000 tokens. However, you requested "
                                              f"{body['max_tokens']} output tokens {SECRET}", "code": 400}}
        return vllm_like(body)

    up = Upstream(small, max_model_len=None)
    try:
        w = worker(up.url)
        check("/v1/models 里没有上下文长度", w._model_name() == "fake-35b" and w.max_model_len is None)
        r = w.ask_call("m", "s", user, rl.PATH_WEB, True)
        sent = [(b["max_tokens"], b.get("thinking_token_budget")) for b in up.bodies]
        room = 20000 - (len("s") + len(user) + 512) - 1024
        check("回 400 说放不下:按它说的上下文收一收再问一次,思考上限还带着", r.text == ANSWER and w.max_model_len == 20000
              and sent == [(65536, 12000), (room, 12000)])
        check("放不下不算不收字段", not w._unsupported)
        w.ask_call("m", "s", user, rl.PATH_WEB, False)
        check("记住了:下一次一开始就收好", up.bodies[-1]["max_tokens"] == min(32768, room) and len(up.bodies) == 3)
    finally:
        up.close()

    # 收不小了(提示本身就放不下):只问一次就算没问成
    up = Upstream(lambda body: (400, {"error": {"message": "This model's maximum context length is 2048 tokens."}}))
    try:
        w = worker(up.url)
        try:
            w.ask_call("m", "s", "字" * 5000, rl.PATH_WEB, False)
            ok = False
        except ModelError as e:
            ok = "放不下" in str(e)
        check("提示本身就放不下:收到最少 1024 再问一次,还是不行就算没问成,不去掉字段再问",
              ok and [b["max_tokens"] for b in up.bodies] == [32768, rl.MIN_MAX_TOKENS] and not w._unsupported)
    finally:
        up.close()

    # 设了模型名(AAC_COMPANION_NOTES_MODEL)也去 /v1/models 读上下文长度
    up = Upstream(vllm_like, max_model_len=32768)
    try:
        w = worker(up.url)
        w.model = "fake-35b"
        check("设了模型名:名字照设的,上下文长度也读到了", w._model_name() == "fake-35b" and w.max_model_len == 32768)
        w.ask_call("m", "s", user, rl.PATH_WEB, True)
        check("按读到的上下文收:网页难档不再发 65536", up.bodies[-1]["max_tokens"] == 32768 - (1 + len(user) + 512) - 1024)
    finally:
        up.close()
    w = worker("http://127.0.0.1:9")
    w.model = "别的模型"
    check("设了模型名、模型服务连不上:照样用设的名字,过一阵再去读", w._model_name() == "别的模型" and w.max_model_len is None
          and w._models_tried_at is not None)

    for name in ("aac.notes", "aac.ask"):
        logging.getLogger(name).removeHandler(logs)
    check("每次调用一行:哪一路哪一档、max_tokens、思考上限、结束原因、思考 token 数",
          any("网页提问·难" in l and "max_tokens 65536" in l and "思考上限 12000" in l and "结束原因 stop" in l for l in logs.lines)
          and any("打字提问·普通(关了思考重问)" in l and "思考上限 关了思考" in l for l in logs.lines)
          and any("(思考 1999)" in l for l in logs.lines))
    check("日志里没有问题、思考、答复的内容", logs.lines and not any(SECRET in l or "想了想" in l or "研发预算" in l for l in logs.lines))


def test_engine_tier() -> None:
    print("提问的循环每轮算档")
    from tests.ask_test import archive
    a = archive()
    seen: list[bool] = []
    eng = None

    def call(system, user):
        seen.append(eng.hard)
        return json.dumps({"answer": "没找到", "found": False}, ensure_ascii=False)

    eng = askmod.AskEngine(a, "Asia/Shanghai", call, now=lambda: 1_765_270_800_000 + 2 * 86_400_000)
    eng.ask(askmod.Session(), "研发的预算是多少")
    check("短问题:普通档", seen == [False] and not eng.hard_seen)
    eng2_seen: list[bool] = []
    eng2 = askmod.AskEngine(a, "Asia/Shanghai", lambda s, u: (eng2_seen.append(eng2.hard), '{"answer": "x", "found": false}')[1],
                            now=lambda: 1_765_270_800_000 + 2 * 86_400_000)
    eng2.ask(askmod.Session(), "总结一下这周的会议")
    check("总结 + 一周(时间说法由代码算成几天):难档", eng2_seen == [True] and eng2.hard_seen)


def main() -> None:
    test_vectors()
    test_table()
    test_env()
    test_context_limit_in()
    test_signals_misc()
    test_calls()
    test_engine_tier()
    print(f"✅ 答复上限测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
