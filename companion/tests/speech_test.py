"""电脑这一头的语音服务(S4,docs/speech-service-design.md 9.7):节点名单、客户端、路由器、入口把关、
/v1/transcribe 不进排队、没有引擎回 503(绝不回占位的字)、aac speech 命令。
用假节点(tests/fake_speech_node.py,说真的线上格式);不起真的语音服务、不碰 8790、不碰 companion/data。
跑法:
    cd companion
    .venv/bin/python -m tests.speech_test
"""
from __future__ import annotations

import asyncio
import contextlib
import io
import json
import logging
import math
import os
import random
import socket
import stat
import struct
import sys
import tempfile
import threading
import time
import wave
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from tests.fake_speech_node import STUB_KEY, SV_KEY, FakeNode, engine  # noqa: E402

from aac_companion.engine import BadWav, join_texts, read_pcm16, split_items  # noqa: E402
from aac_companion.household import Registry, http_token_of  # noqa: E402
from aac_companion.speech import cli as speech_cli  # noqa: E402
from aac_companion.speech.client import BadResult, SpeechClient, check_result  # noqa: E402
from aac_companion.speech.nodes import (NodeBook, NodeBookError, NodeCodeError, NodeRecord, loopback_http_url,  # noqa: E402
                                        may_send_unsealed, parse_local_code)
from aac_companion.speech.router import Busy, Router, Unavailable  # noqa: E402

passed = 0
CANARY = "金丝雀-7Q3ZK-canary"


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


_DIRS: list[Path] = []


def tmpdir() -> Path:
    d = Path(tempfile.mkdtemp(prefix="aac-speech-test-"))
    _DIRS.append(d)
    return d


@__import__("atexit").register
def _cleanup() -> None:
    import shutil
    for d in _DIRS:                     # 里面有假节点的钥匙、临时归档:用完就删
        shutil.rmtree(d, ignore_errors=True)


def pcm_noise(seconds: float, amp: int = 6000, seed: int = 1) -> bytes:
    rnd = random.Random(seed)
    n = int(seconds * 16000)
    return struct.pack(f"<{n}h", *(int(amp * math.sin(i / 7) + rnd.randint(-amp // 3, amp // 3)) for i in range(n)))


def wav(seconds: float = 1.0, rate: int = 16000, channels: int = 1, pcm: bytes | None = None) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(channels)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm if pcm is not None else pcm_noise(seconds)[: int(seconds * rate) * 2 * channels] * 1)
    return buf.getvalue()


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def book_with(d: Path, node: FakeNode, **over) -> NodeBook:
    b = NodeBook(d)
    rec = NodeRecord(id=node.service_id, name="本机", key=node.key, addresses=[node.url], local=True, seal="auto",
                     enabled=True, created_at=int(time.time() * 1000), client_name="this-pc")
    for k, v in over.items():
        setattr(rec, k, v)
    b.add(rec)
    return b


def router(d: Path, node: FakeNode | None = None, allow_test=False, deadline_s=20.0, **over) -> Router:
    b = book_with(d, node, **over) if node else NodeBook(d)
    return Router(b, d, True, allow_test, deadline_s=deadline_s)


def run(coro):
    return asyncio.run(coro)


# ======================================================================
def test_nodes() -> None:
    print("节点名单和节点码")
    for u in ("http://127.0.0.1:8790", "http://[::1]:8790", "http://127.0.0.2:9", "http://127.0.0.1:8790/"):
        check(f"回环地址收:{u}", loopback_http_url(u) is not None)
    check("整理过的写法", loopback_http_url("http://127.0.0.1:8790/") == "http://127.0.0.1:8790"
          and loopback_http_url("http://[::1]:1") == "http://[::1]:1")
    for u in ("http://localhost:8790", "https://127.0.0.1:8790", "http://10.0.0.1:8790", "http://127.0.0.1",
              "http://u:p@127.0.0.1:1", "http://127.0.0.1:1/x", "http://127.0.0.1:1/?q", "http://127.0.0.1:1#f", "", None):
        check(f"别的不收:{u!r}", loopback_http_url(u) is None)

    node = FakeNode(port=8790)          # 不起;只拿它的钥匙和编号做码
    good = node.code()
    c = parse_local_code(good)
    check("好的码读得出:地址、钥匙、节点编号、电脑在节点上的名字", c["u"] == ["http://127.0.0.1:8790"] and c["k"] == node.key
          and c["c"] == node.service_id and c["n"] == "this-pc")
    from aac_speech_proto.messages import b64u
    bad = {
        "前缀不对": "aacspeech2." + good[len("aacspeech1."):],
        "local 是 false": node.code(local=False),
        "没有 local": node.code(local=None),
        "过期了": node.code(claim_in_s=-1),
        "钥匙 31 字节": node.code(k=b64u(os.urandom(31))),
        "地址不是回环": node.code(u=["http://192.168.1.2:8790"]),
        "地址是 localhost": node.code(u=["http://localhost:8790"]),
        "没有节点编号": node.code(c=""),
        "不是 base64/JSON": "aacspeech1.!!!!",
    }
    for what, code in bad.items():
        try:
            parse_local_code(code)
            check(f"不收:{what}", False)
        except NodeCodeError as e:
            leak = any(code[i:i + 8] in str(e) for i in range(0, max(1, len(code) - 8)))
            check(f"不收:{what}(说明里没有码的任何一截)", not leak)

    d = tmpdir()
    b = book_with(d, node)
    p = d / "speech-nodes.sealed"
    raw = p.read_bytes()
    from aac_speech_proto.messages import http_token_of as tok
    check("名单文件 0600", stat.S_IMODE(p.stat().st_mode) == 0o600)
    check("名单文件里没有钥匙、token(明文或 base64 都没有)",
          node.key.encode() not in raw and tok(node.key).encode() not in raw
          and node.key.encode() not in __import__("base64").b64decode(raw.strip() + b"=" * (-len(raw.strip()) % 4), altchars=b"-_"))
    b2 = NodeBook(d)
    check("另一个对象读得出同一份", [n.id for n in b2.nodes()] == [node.service_id] and b2.nodes()[0].key == node.key)
    r = b2.nodes()[0]
    check("repr 里没有钥匙", node.key not in repr(r) and tok(node.key) not in repr(r))
    time.sleep(0.01)
    rec2 = NodeRecord(id="0123456789abcdef", name="第二个", key=FakeNode().key, addresses=["http://127.0.0.1:9"])
    NodeBook(d).add(rec2)
    check("别的进程改了文件,读的一方跟着变", len(b2.nodes()) == 2)
    replaced = b2.add(NodeRecord(id="0123456789abcdef", name="第二个改", key=rec2.key, addresses=["http://127.0.0.1:10"]))
    check("同一个编号再加 = 换掉", replaced and len(b2.nodes()) == 2 and b2.find("第二个改").addresses == ["http://127.0.0.1:10"])
    for what, kw in (("seal on 不许(要等 S1)", {"seal": "on"}), ("本机节点不收不是回环的地址", {"address": "http://10.0.0.1:1"})):
        try:
            b2.set("第二个改", **kw)
            check(what, False)
        except NodeBookError:
            check(what, True)
    b2.set("0123", enabled=False)
    check("按编号前几位找、关掉;active 里没有它", b2.find("0123").enabled is False and len(b2.active()) == 1)
    b2.remove("第二个改")
    check("去掉", [n.name for n in b2.nodes()] == ["本机"])
    check("may_send_unsealed:本机 + 回环 + 不要求封", may_send_unsealed(b2.nodes()[0]))
    check("may_send_unsealed:远程的不行", not may_send_unsealed(NodeRecord(id="x", name="x", key="k", addresses=["http://127.0.0.1:1"], local=False)))
    check("may_send_unsealed:地址不是回环不行", not may_send_unsealed(NodeRecord(id="x", name="x", key="k", addresses=["http://10.0.0.1:1"])))
    p.write_text("坏了\n")
    b3 = NodeBook(d)
    check("文件坏了:当成空名单,error = unreadable,不抛", b3.nodes() == [] and b3.error == "unreadable")


# ======================================================================
def test_wav_split_join() -> None:
    print("WAV、切段、接字")
    pcm, ms = read_pcm16(wav(2.0))
    check("16 kHz 单声道 16 位:读出 PCM 和时长", len(pcm) == 64000 and ms == 2000)
    for what, w in (("8 kHz", wav(1.0, rate=8000)), ("双声道", wav(1.0, channels=2)), ("不是 WAV", b"not a wav")):
        try:
            read_pcm16(w)
            check(f"{what} → BadWav", False)
        except BadWav:
            check(f"{what} → BadWav", True)
    check("不到 30 秒:一段", len(split_items(pcm_noise(12), 30)) == 1)
    loud = bytearray(pcm_noise(75))
    loud[28 * 32000: 29 * 32000] = bytes(32000)          # 28–29 秒没声音
    items = split_items(bytes(loud), 30)
    check("75 秒:切成 3 段,每段不超过 30 秒", len(items) == 3 and all(len(x) <= 30 * 32000 for x in items))
    check("第一刀切在没声音的那一秒里", 28 * 32000 <= len(items[0]) <= 29 * 32000)
    check("切开再接起来一个字节不差", b"".join(items) == bytes(loud) and all(len(x) % 2 == 0 for x in items))
    tail = split_items(pcm_noise(30.05), 30)
    check("剩下不到 0.2 秒时往前挪,最后一段至少 0.2 秒", len(tail) == 2 and len(tail[1]) >= 0.2 * 32000 and len(tail[0]) <= 30 * 32000)
    check("接字:中文不加空格", join_texts(["你好", "世界"]) == "你好世界")
    check("接字:英文加一个空格", join_texts([" hello ", "world"]) == "hello world")
    check("接字:一边是中文不加", join_texts(["hello", "世界", "ok"]) == "hello世界ok")
    check("接字:空的不要", join_texts(["", "a", "  ", "b"]) == "a b")


# ======================================================================
def test_client_router() -> None:
    print("客户端和路由器(假节点)")
    node = FakeNode().start()
    try:
        d = tmpdir()
        r = router(d, node)
        node.text_of = lambda n, b: "hello"
        t = run(r.transcribe(pcm_noise(3), 3000, "auto"))
        check("转出来:字、语言、引擎名、引擎键", (t.text, t.lang, t.engine, t.engine_key) == ("hello", "en", "sensevoice-small", SV_KEY))
        j = node.jobs[-1]
        check("请求带 X-AAC-Seal: none 和 token;按 live 交", j["seal"] == "none" and j["priority"] == "live"
              and all(x["auth"] == f"Bearer {node.token}" for x in node.requests if x["path"] != "/health"))
        check("内容帧里只有语言提示", j["content"] == {"lang": "auto"})
        check("拿到结果以后叫节点取消这个作业(丢掉节点那份结果)",
              any(c.get("op") == "cancel" and c.get("jobs") == [j["jid"]] for c in node.cancels))
        check("前门第一次看到节点时叫它取消全部,只一次",
              sum(1 for c in node.cancels if c.get("all") is True) == 1)
        run(r.probe(next(iter(r.nodes.values()))))
        check("再看一次不再取消全部", sum(1 for c in node.cancels if c.get("all") is True) == 1)
        check("交作业、取结果、取消都带 X-AAC-Seal: none、帧对:节点都收了(假节点和真的一样会拒)", node.rejected == [])

        # 长的切段,字接起来
        node.text_of = lambda n, b: ["前面", "中间", "后面"][n]
        node.lang = "zh"
        t = run(r.transcribe(pcm_noise(75), 75000, "zh"))
        check("75 秒:一个作业 3 段,每段不超过 30 秒;中文接起来不加空格",
              len(node.jobs[-1]["sizes"]) == 3 and max(node.jobs[-1]["sizes"]) <= 30 * 32000 and t.text == "前面中间后面" and t.lang == "zh")
        node.lang = "en"

        # 候选:过滤
        cases = {
            "占位引擎": [engine("stub", test=True)],
            "没测过不落盘": [engine(disk_clean="unverified")],
            "自测没过": [engine(self_test="failed")],
        }
        for what, engs in cases.items():
            node.engines = engs
            r2 = router(tmpdir(), node)
            try:
                run(r2.transcribe(pcm_noise(1), 1000, "auto"))
                check(f"只有{what}:503 no_engine", False)
            except Unavailable as u:
                check(f"只有{what}:503 no_engine", u.reason == "no_engine")
        node.engines = [engine(langs=("zh", "en"))]
        try:
            run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "ja"))
            check("要日语、引擎只有中英:503 no_engine", False)
        except Unavailable as u:
            check("要日语、引擎只有中英:503 no_engine", u.reason == "no_engine")
        t = run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "en-US"))
        check("lang=en-US 对得上 en", t.engine == "sensevoice-small")
        node.unsealed = False
        try:
            run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
            check("节点不收不封的:503 no_engine", False)
        except Unavailable as u:
            check("节点不收不封的:503 no_engine", u.reason == "no_engine")
        node.unsealed = True

        node.engines = [engine("stub", test=True, disk_clean="verified")]
        node.mode = "test_result"
        t = run(router(tmpdir(), node, allow_test=True).transcribe(pcm_noise(1), 1000, "auto"))
        check("AAC_COMPANION_SPEECH_TEST=1:占位引擎能用,engine == stub", t.engine == "stub" and t.engine_key == STUB_KEY)
        node.engines = [engine()]
        for mode in ("test_result", "stub_result"):
            node.mode = mode
            try:
                run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
                check(f"不是占位引擎、结果却标着占位({mode}):503 node_error,不回字", False)
            except Unavailable as u:
                check(f"不是占位引擎、结果却标着占位({mode}):503 node_error,不回字", u.reason == "node_error")
        node.mode = "ok"

        # 先验表
        node.engines = [engine("whisper-small"), engine("sensevoice-small")]
        d2 = tmpdir()
        t = run(router(d2, node).transcribe(pcm_noise(1), 1000, "auto"))
        check("先验表:sensevoice-small 比 whisper-small 好", t.engine == "sensevoice-small")
        (d2 / "speech").mkdir(exist_ok=True)
        (d2 / "speech" / "policy.json").write_text(json.dumps({"prior": {"whisper-small": 0.05}}))
        t = run(router(d2, node).transcribe(pcm_noise(1), 1000, "auto"))
        check("policy.json 改了先验:用 whisper-small", t.engine == "whisper-small")
        node.engines = [engine()]

        # 422 一次 → 重看能力再试
        node.unknown_n = 1
        t = run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
        check("422 unknown_engine 一次:重看能力,再交就成", t.engine == "sensevoice-small" and node.unknown_n == 0)
        # 503 → 别的引擎;只有一个 → no_engine
        node.unavail_n = 1
        try:
            run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
            check("节点说这个引擎不能用(503):503 no_engine", False)
        except Unavailable as u:
            check("节点说这个引擎不能用(503):503 no_engine", u.reason == "no_engine")
        node.engines = [engine("whisper-small"), engine("sensevoice-small")]
        node.unavail_n = 1
        t = run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
        check("最好的那个不能用:退到下一个", t.engine == "whisper-small")
        node.engines = [engine()]

        # 429
        node.busy_n, node.retry_after = 1, 1
        t0 = time.monotonic()
        t = run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
        check("节点回 429(Retry-After 1):等一下再交同一个,成", t.text and time.monotonic() - t0 >= 0.9)
        node.busy_n = 100
        try:
            run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
            check("节点一直 429:前门回 429", False)
        except Busy as b:
            check("节点一直 429:前门回 429", b.retry_after >= 1)
        node.busy_n = 0

        # 作业失败
        for code, want in (("engine_error", "engine_error"), ("timeout", "timeout")):
            node.mode, node.fail_code = "job_failed", code
            try:
                run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
                check(f"作业失败 {code}:503 {want}", False)
            except Unavailable as u:
                check(f"作业失败 {code}:503 {want}", u.reason == want)
        for mode, want in (("garbage_200", "node_error"), ("json_200_done", "node_error"),
                           ("wrong_engine", "node_error"), ("drop", "node_unreachable")):
            node.mode = mode
            try:
                run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
                check(f"{mode}:503 {want},不回字", False)
            except Unavailable as u:
                check(f"{mode}:503 {want},不回字", u.reason == want)
        node.mode = "hang"
        n_before = len(node.cancels)
        t0 = time.monotonic()
        try:
            run(router(tmpdir(), node, deadline_s=2).transcribe(pcm_noise(1), 1000, "auto"))
            check("节点一直不回(时限 2 秒):503 timeout", False)
        except Unavailable as u:
            check("节点一直不回(时限 2 秒):503 timeout", u.reason == "timeout" and time.monotonic() - t0 < 5)
        check("……并叫节点取消那个作业", any(c.get("jobs") == [node.jobs[-1]["jid"]] for c in node.cancels[n_before:]))
        node.mode = "ok"

        # 位子:节点 maxLive = 1
        node.max_live, node.delay_s = 1, 0.5
        node.live_max = 0
        r3 = router(tmpdir(), node)

        async def two():
            return await asyncio.gather(r3.transcribe(pcm_noise(1), 1000, "auto"), r3.transcribe(pcm_noise(1), 1000, "auto"))
        res = run(two())
        check("maxLive = 1、两个一起来:都成,节点上同时只有一个", len(res) == 2 and node.live_max == 1)
        node.max_live, node.delay_s = 4, 0.0

        # 401
        node.unauthorized = True
        try:
            run(router(tmpdir(), node).transcribe(pcm_noise(1), 1000, "auto"))
            check("节点不认钥匙:503 node_rejected", False)
        except Unavailable as u:
            check("节点不认钥匙:503 node_rejected", u.reason == "node_rejected")
        node.unauthorized = False

        # 不在、回来
        d4 = tmpdir()
        r4 = router(d4, node)
        run(r4.transcribe(pcm_noise(1), 1000, "auto"))
        ns = next(iter(r4.nodes.values()))
        n_all = sum(1 for c in node.cancels if c.get("all") is True)
        port = node.port
        node.stop()
        for _ in range(3):
            run(r4.probe(ns))
        check("连着 3 次看不到:不在", ns.state == "absent")
        t0 = time.monotonic()
        try:
            run(r4.transcribe(pcm_noise(1), 1000, "auto"))
            check("不在时:503 node_unreachable,很快", False)
        except Unavailable as u:
            check("不在时:503 node_unreachable,很快", u.reason == "node_unreachable" and time.monotonic() - t0 < 2)
        check("/health 的 ready 跟着变 false", r4.summary() == {"engine": "none", "ready": False})
        node.port = port
        node.start()
        ns.last_probe -= 6                                 # 上次看已经过了 5 秒
        t = run(r4.transcribe(pcm_noise(1), 1000, "auto"))
        check("节点回来了:来转写时当场再看,马上能用", t.engine == "sensevoice-small" and ns.state == "available")
        check("节点回来时不再取消全部(只在前门刚起来时做一次)", sum(1 for c in node.cancels if c.get("all") is True) == n_all
              and r4.summary()["ready"] is True)

        # 名单空、关着
        try:
            run(Router(NodeBook(tmpdir()), tmpdir(), True, False).transcribe(b"", 0, "auto"))
            check("没有节点:503 no_nodes", False)
        except Unavailable as u:
            check("没有节点:503 no_nodes", u.reason == "no_nodes")
        try:
            run(Router(NodeBook(d4), d4, False, False).transcribe(b"", 0, "auto"))
            check("语音关着:503 speech_off", False)
        except Unavailable as u:
            check("语音关着:503 speech_off", u.reason == "speech_off")

        # state.json 和日志:没有字
        node.text_of = lambda n, b: CANARY
        logs = io.StringIO()
        h = logging.StreamHandler(logs)
        logging.getLogger("aac").addHandler(h)
        logging.getLogger("aac").setLevel(logging.DEBUG)
        try:
            r5 = router(d4, node)
            t = run(r5.transcribe(pcm_noise(1), 1000, "auto"))
            r5._write_state()
        finally:
            logging.getLogger("aac").removeHandler(h)
        sp = d4 / "speech" / "state.json"
        check("state.json 0600,目录 0700", stat.S_IMODE(sp.stat().st_mode) == 0o600
              and stat.S_IMODE(sp.parent.stat().st_mode) == 0o700)
        check("转出来的字在应答里,但不在 state.json、日志里", t.text == CANARY and CANARY not in sp.read_text()
              and CANARY not in logs.getvalue())
        st = json.loads(sp.read_text())
        check("state.json 里有节点状态和计数", st["nodes"][node.service_id]["state"] == "available" and st["counts"]["ok"] >= 1)
        check("state.json 里没有钥匙", node.key not in sp.read_text() and node.token not in sp.read_text())
        node.text_of = lambda n, b: "hello"

        # 核对结果的规则
        try:
            check_result({"engine": SV_KEY, "items": [{"n": 0, "text": "x" * 1000}]}, SV_KEY, [1000], False)
            check("1 秒的音频回 1000 个字:不收", False)
        except BadResult:
            check("1 秒的音频回 1000 个字:不收", True)
        try:
            check_result({"engine": SV_KEY, "items": [{"n": 0, "text": "a"}, {"n": 5, "text": "b"}]}, SV_KEY, [1000, 1000], False)
            check("段号对不上:不收", False)
        except BadResult:
            check("段号对不上:不收", True)
        # 每次发之前查封不封
        c = SpeechClient(NodeRecord(id="x", name="x", key=node.key, addresses=[node.url], local=False))
        try:
            run(c.run_live(SV_KEY, [b"\0\0"], {"lang": "auto"}, time.monotonic() + 5))
            check("不是本机节点:不发", False)
        except Exception as e:  # noqa: BLE001
            check("不是本机节点:不发(SealRequired)", type(e).__name__ == "SealRequired")
        check("这一路下来,客户端发给节点的请求没有一个因为缺 X-AAC-Seal 或帧不对被拒", node.rejected == [])
    finally:
        node.stop()


# ======================================================================
def test_fake_node_is_strict() -> None:
    print("假节点和真的节点一样拒绝不带 X-AAC-Seal 的请求、不对的管理指令帧")
    import aiohttp
    from aac_speech_proto import frames as fr
    from aac_speech_proto.asr import build_command
    from aac_speech_proto.messages import job_bytes, new_job_id
    node = FakeNode().start()
    try:
        async def post(headers, body):
            async with aiohttp.ClientSession() as s:
                async with s.post(node.url + "/v1/control", data=body, headers=headers) as r:
                    return r.status, ((await r.json()).get("error") if r.status != 200 else None)
        jid = new_job_id()
        good = build_command(fr.UNSEALED, jid, {"op": "cancel", "jobs": []})
        base = {"Authorization": f"Bearer {node.token}", "X-AAC-Job": jid, "Content-Type": fr.CONTENT_TYPE}
        check("管理指令不带 X-AAC-Seal → 501 sealing_unavailable", run(post(base, good)) == (501, "sealing_unavailable"))
        w = fr.FrameWriter(fr.UNSEALED, job_bytes(jid), fr.DIR_C2N)
        not_cmd = w.frame(fr.CONTENT, b"{}", last=True)
        check("管理指令不是 COMMAND 帧 → 400 bad_frame", run(post(dict(base, **{"X-AAC-Seal": "none"}), not_cmd)) == (400, "bad_frame"))
        check("对的那一份收下", run(post(dict(base, **{"X-AAC-Seal": "none"}), good))[0] == 200 and len(node.cancels) == 1)
    finally:
        node.stop()


def test_router_recovery() -> None:
    print("路由器:引擎暂时不能用、重新登记时在算的作业、一段的上限、等不到位子、停的时候取消")
    node = FakeNode().start()
    try:
        # 节点对一个引擎回一次 503(工作进程在重启):之后能力和原来一模一样,也要能再用上
        r = router(tmpdir(), node)
        check("先转一段,成", run(r.transcribe(pcm_noise(1), 1000, "auto")).engine == "sensevoice-small")
        ns = next(iter(r.nodes.values()))
        h0 = ns.caps_hash
        node.unavail_n = 1
        try:
            run(r.transcribe(pcm_noise(1), 1000, "auto"))
            check("节点回 503 一次:这一段 503 no_engine", False)
        except Unavailable as u:
            check("节点回 503 一次:这一段 503 no_engine", u.reason == "no_engine")
        check("……那个引擎暂时不挑(有到期时间),几秒后再看节点", list(ns.bad_engines) == [SV_KEY]
              and ns.next_probe - time.monotonic() <= 5.5)
        run(r.probe(ns))
        check("看节点:能力和原来一模一样(工作进程重启后照旧),也解开了", ns.caps_hash == h0 and not ns.bad_engines
              and r.summary() == {"engine": "sensevoice-small", "ready": True})
        check("……再转一段,成", run(r.transcribe(pcm_noise(1), 1000, "auto")).engine == "sensevoice-small")
        node.unavail_n = 1
        try:
            run(r.transcribe(pcm_noise(1), 1000, "auto"))
        except Unavailable:
            pass
        ns.next_probe = time.monotonic() - 1                 # 几秒过去了(没有定时看节点的循环:来转写时当场看)
        check("没人去看节点也不会一直挡着:到了再看的时候,来转写当场看,成",
              run(r.transcribe(pcm_noise(1), 1000, "auto")).engine == "sensevoice-small" and not ns.bad_engines)
        ns.bad_engines[SV_KEY] = time.monotonic() - 0.1      # 挡的时间过了(节点一直看不到时)
        check("挡的时间到了就又是候选", [e.key for _, e, _ in r.candidates("auto", 1.0)] == [SV_KEY])

        # 重新登记 / 换了地址时有作业在算:同一个对象,位子放得掉
        node.delay_s = 1.0
        d = tmpdir()
        r2 = router(d, node)
        run(r2.transcribe(pcm_noise(1), 1000, "auto"))
        ns2 = next(iter(r2.nodes.values()))

        async def change_while_running():
            t = asyncio.create_task(r2.transcribe(pcm_noise(1), 1000, "auto"))
            while ns2.live_inflight == 0:
                await asyncio.sleep(0.01)
            import dataclasses
            r2.book.add(dataclasses.replace(r2.book.nodes()[0], addresses=[node.url, "http://127.0.0.2:9"]))
            r2._sync()
            same = next(iter(r2.nodes.values())) is ns2
            fresh = ns2.state == "unknown" and ns2.caps is None
            await t
            return same, fresh
        same, fresh = run(change_while_running())
        check("换了地址:还是同一个节点状态对象,看到的状态从头算", same and fresh)
        check("……在算的那个作业做完,位子放掉了(不留放不掉的位子)", ns2.live_inflight == 0 and ns2.inflight_s == 0)
        node.delay_s = 0.0

        # 一段最长:节点的 limits.maxItemSec 比引擎说的小,按小的切
        node.max_item_sec = 20
        r3 = router(tmpdir(), node)
        try:
            t = run(r3.transcribe(pcm_noise(45), 45000, "auto"))
        except Unavailable as u:                            # 切得比节点的上限长:节点回 413 → 503 node_error
            t = None
            print(f"    得到 503 {u.reason}")
        check("节点 max_item_sec = 20、引擎说 30:45 秒切成 3 段,每段不超过 20 秒,200",
              t is not None and t.text and len(node.jobs[-1]["sizes"]) == 3 and max(node.jobs[-1]["sizes"]) <= 20 * 32000)
        node.max_item_sec = 30

        # 等位子等到时限:还没交给节点 → 429(忙),不是 503 timeout
        node.max_live, node.delay_s = 1, 1.5
        r4 = router(tmpdir(), node)

        async def second_times_out():
            first = asyncio.create_task(r4.transcribe(pcm_noise(1), 1000, "auto"))
            ns4 = None
            while ns4 is None or ns4.live_inflight == 0:
                await asyncio.sleep(0.01)
                ns4 = next(iter(r4.nodes.values()), None)
            r4.deadline_s = 0.4
            try:
                await r4.transcribe(pcm_noise(1), 1000, "auto")
                second = "ok"
            except Busy as b:
                second = ("busy", b.retry_after)
            except Unavailable as u:
                second = u.reason
            r4.deadline_s = 20.0
            return await first, second
        n_jobs = len(node.jobs)
        first, second = run(second_times_out())
        check("maxLive = 1:第二段等位子等到时限 → 429 带 Retry-After,不是 503 timeout",
              first.text and isinstance(second, tuple) and second[0] == "busy" and second[1] >= 1)
        check("……第二段没交给节点;429 算进次数,不算进 503", len(node.jobs) == n_jobs + 1 and r4.counts["busy429"] == 1
              and not r4.counts["unavailable"])
        node.max_live, node.delay_s = 4, 0.0
    finally:
        node.stop()

    # 停前门时取消(定时看节点的任务)正在发"取消全部":取消不能被吞掉
    srv = socket.socket()
    srv.bind(("127.0.0.1", 0))
    srv.listen(8)                                           # 连得上但从不回
    try:
        c = SpeechClient(NodeRecord(id="x", name="x", key=FakeNode().key, addresses=[f"http://127.0.0.1:{srv.getsockname()[1]}"]))

        async def cancel_the_cancel():
            t = asyncio.create_task(c.cancel(all_jobs=True))
            await asyncio.sleep(0.2)
            t.cancel()
            try:
                await asyncio.wait_for(t, 1.0)
                return "swallowed"
            except asyncio.CancelledError:
                return "cancelled"
        check("SpeechClient.cancel 被取消时照样抛 CancelledError(不然前门停不下来)", run(cancel_the_cancel()) == "cancelled")
    finally:
        srv.close()


# ======================================================================
def _app(d: Path, env: dict | None = None):
    from fastapi.testclient import TestClient
    from aac_companion.config import load
    from aac_companion.server import create_app
    old = {k: os.environ.get(k) for k in (env or {})}
    os.environ.update(env or {})
    try:
        reg = Registry(d)
        app = create_app(load(d), registry=reg)
    finally:
        for k, v in old.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
    return app, TestClient(app), reg


def _token(reg: Registry, person_id: str | None = None, name: str = "手机") -> str:
    pid = person_id or next(iter(reg.people))
    _, key = reg.add_device(pid, name)
    return http_token_of(key)


def test_endpoints() -> None:
    print("前门的转写入口")
    d = tmpdir()
    app, c, reg = _app(d)
    auth = {"Authorization": f"Bearer {_token(reg)}"}
    w = wav(1.0)
    for path in ("/v1/transcribe", "/v1/transcribe-translate"):
        r = c.post(path, content=w, headers=auth)
        b = r.json()
        check(f"没有语音节点:{path} → 503 engine_unavailable / no_nodes,没有字",
              r.status_code == 503 and b["error"] == "engine_unavailable" and b["reason"] == "no_nodes"
              and "text" not in b and "original" not in b and b.get("detail"))
    h = c.get("/health").json()
    check("/health:engine none,ready false", h["engine"] == "none" and h["ready"] is False)
    check("别的照常:/v1/whoami 200", c.get("/v1/whoami", headers=auth).status_code == 200)
    check("别的照常:/v1/sync/hello 200", c.post("/v1/sync/hello", headers=auth, json={}).status_code == 200)
    check("坏 WAV 还是 415", c.post("/v1/transcribe", content=b"nope", headers=auth).status_code == 415)
    check("没有 token 还是 401", c.post("/v1/transcribe", content=w).status_code == 401)

    d0 = tmpdir()
    _, c0, reg0 = _app(d0, {"AAC_COMPANION_SPEECH": "0"})
    r = c0.post("/v1/transcribe", content=w, headers={"Authorization": f"Bearer {_token(reg0)}"})
    check("AAC_COMPANION_SPEECH=0:503 speech_off", r.status_code == 503 and r.json()["reason"] == "speech_off")
    check("……/health engine none", c0.get("/health").json()["engine"] == "none")

    node = FakeNode().start()
    try:
        book_with(d, node)
        node.text_of = lambda n, b: "hello world"
        r = c.post("/v1/transcribe?lang=auto", content=w, headers=auth)
        b = r.json()
        check("有节点:200,只有 text、lang、duration_ms、engine、engineKey",
              r.status_code == 200 and set(b) == {"text", "lang", "duration_ms", "engine", "engineKey"}
              and b["text"] == "hello world" and b["engine"] == "sensevoice-small" and b["engineKey"] == SV_KEY
              and b["duration_ms"] == 1000 and b["lang"] == "en")
        r = c.post("/v1/transcribe-translate?target=en", content=w, headers=auth)
        b = r.json()
        check("transcribe-translate:original、translated null、lang、engine、engineKey",
              r.status_code == 200 and set(b) == {"original", "translated", "lang", "engine", "engineKey"}
              and b["translated"] is None and b["original"] == "hello world")
        check("priority=bulk 照收,照样按 live 交给节点",
              c.post("/v1/transcribe?priority=bulk", content=w, headers=auth).status_code == 200
              and node.jobs[-1]["priority"] == "live")
        check("怪的 lang 当 auto", c.post("/v1/transcribe?lang=../x", content=w, headers=auth).status_code == 200
              and node.jobs[-1]["content"] == {"lang": "auto"})
        h = c.get("/health").json()
        check("/health:engine sensevoice-small,ready true", h["engine"] == "sensevoice-small" and h["ready"] is True)
        check("8 kHz → 415", c.post("/v1/transcribe", content=wav(1.0, rate=8000), headers=auth).status_code == 415)
        check("双声道 → 415", c.post("/v1/transcribe", content=wav(1.0, channels=2), headers=auth).status_code == 415)
        big = wav(pcm=bytes(241 * 32000))
        r = c.post("/v1/transcribe", content=big, headers=auth)
        check("超过 240 秒 → 413 too_large", r.status_code == 413 and r.json()["error"] == "too_large")

        # 入口把关:一个人同时 4 段
        node.delay_s = 1.5
        out: list[int] = []
        lock = threading.Lock()

        def one(hdr):
            s = c.post("/v1/transcribe", content=w, headers=hdr)
            with lock:
                out.append((s.status_code, s.headers.get("retry-after")))
        ths = [threading.Thread(target=one, args=(auth,)) for _ in range(5)]
        for t in ths:
            t.start()
            time.sleep(0.05)
        for t in ths:
            t.join()
        codes = sorted(x[0] for x in out)
        check("一个人同时 5 段:4 段 200,1 段 429 带 Retry-After",
              codes == [200, 200, 200, 200, 429] and all(x[1] for x in out if x[0] == 429))
        check("……入口回的 429 也算进 aac speech status 的 429 次数", app.state.speech.router.counts["busy429"] == 1)
        # 整台电脑 16 段
        heads = [auth] + [{"Authorization": f"Bearer {_token(reg, reg.add_person(f'人{i}').id)}"} for i in range(4)]
        out.clear()
        ths = [threading.Thread(target=one, args=(heads[i // 4],)) for i in range(17)]
        for t in ths:
            t.start()
            time.sleep(0.02)
        for t in ths:
            t.join()
        check("5 个人一共 17 段:至少一段 429(整台电脑最多 16 段在等)",
              sum(1 for x in out if x[0] == 429) >= 1 and sum(1 for x in out if x[0] == 200) >= 4)
        node.delay_s = 0.0

        # 不进排队:排队满了转写照样成;转写在算时排队里的活照样做
        from aac_companion.workqueue import LIVE, Busy as QueueBusy
        queue = app.state.queue
        pid = next(iter(reg.people))
        gate = threading.Event()
        loop = asyncio.new_event_loop()
        lt = threading.Thread(target=loop.run_forever, daemon=True)
        lt.start()
        futs = [asyncio.run_coroutine_threadsafe(queue.run(pid, LIVE, gate.wait), loop)]
        t0 = time.monotonic()
        while queue.running is None and time.monotonic() - t0 < 5:     # 第一个在工作线程里卡着
            time.sleep(0.02)
        futs += [asyncio.run_coroutine_threadsafe(queue.run(pid, LIVE, gate.wait), loop) for _ in range(8)]
        time.sleep(0.2)

        async def try_queue():
            try:
                await queue.run(pid, LIVE, lambda: 1)
                return False
            except QueueBusy:
                return True
        try:
            check("排队里这个人已经满了(queue.run 抛 Busy)", asyncio.run_coroutine_threadsafe(try_queue(), loop).result(5))
            r = c.post("/v1/transcribe", content=w, headers=auth)
            check("排队满了,/v1/transcribe 照样 200", r.status_code == 200)
        finally:
            gate.set()
        for f in futs:
            f.result(10)
        node.delay_s = 1.5
        ths = [threading.Thread(target=one, args=(auth,)) for _ in range(4)]
        for t in ths:
            t.start()
        time.sleep(0.3)
        t0 = time.monotonic()
        v = asyncio.run_coroutine_threadsafe(queue.run(pid, LIVE, lambda: 42), loop).result(5)
        check("4 段转写在算时,排队里的活照样马上做完(工作线程没被占)", v == 42 and time.monotonic() - t0 < 1.0)
        for t in ths:
            t.join()
        node.delay_s = 0.0
        loop.call_soon_threadsafe(loop.stop)

        # 日志里没有字
        node.text_of = lambda n, b: CANARY
        logs = io.StringIO()
        h = logging.StreamHandler(logs)
        logging.getLogger("aac").addHandler(h)
        logging.getLogger("aac").setLevel(logging.DEBUG)
        try:
            r = c.post("/v1/transcribe", content=w, headers=auth)
        finally:
            logging.getLogger("aac").removeHandler(h)
        check("应答里有字,日志里没有", r.json()["text"] == CANARY and CANARY not in logs.getvalue()
              and "/v1/transcribe" in logs.getvalue())

        # 节点停了:503 node_unreachable,别的照常
        node.stop()
        r = c.post("/v1/transcribe", content=w, headers=auth)
        check("节点停了:503 node_unreachable", r.status_code == 503 and r.json()["reason"] == "node_unreachable")
        check("……/v1/whoami 照常", c.get("/v1/whoami", headers=auth).status_code == 200)
        check("……/health ready false", c.get("/health").json()["ready"] is False)
    finally:
        node.stop()


# ======================================================================
def _cli(argv: list[str], d: Path) -> tuple[int, str]:
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        rc = speech_cli.main(argv, data_dir=d)
    return rc, out.getvalue() + err.getvalue()


def test_cli() -> None:
    print("aac speech 命令")
    node = FakeNode().start()
    try:
        d = tmpdir()

        def code_file(text: str, mode: int = 0o600) -> Path:
            p = tmpdir() / "local-enrol.code"
            p.write_text(text + "\n")
            os.chmod(p, mode)
            return p

        good = node.code()
        p = code_file(good)
        node.requests.clear()
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p)], d)
        recs = NodeBook(d).nodes()
        caps_reqs = [x for x in node.requests if x["path"] == "/v1/capabilities"]
        check("add-local:存下了,名字用节点的", rc == 0 and len(recs) == 1 and recs[0].name == "fake-node"
              and recs[0].client_name == "this-pc" and recs[0].local)
        check("add-local:码文件删掉了", not p.exists())
        check("add-local:节点只收到一次带 token 的 GET /v1/capabilities(认领)",
              len(caps_reqs) == 1 and caps_reqs[0]["auth"] == f"Bearer {node.token}" and len(node.requests) == 1)
        check("add-local:输出里没有钥匙、token、码", node.key not in out and node.token not in out and good[11:40] not in out)
        check("add-local:输出里有引擎", "sensevoice-small@" in out)

        d2 = tmpdir()
        p = code_file(node.code(), 0o644)
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p)], d2)
        check("码文件别人能读(0644):不用,什么都不存", rc != 0 and not NodeBook(d2).nodes() and p.exists())
        p = code_file(node.code(c="ffffffffffffffff"))
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p)], d2)
        check("连上的不是发码的节点:不存,码留着", rc != 0 and "不是发这个码的节点" in out and not NodeBook(d2).nodes() and p.exists())
        node.unauthorized = True
        p = code_file(node.code())
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p)], d2)
        check("节点不认这个码(401):不存", rc != 0 and "不认" in out and not NodeBook(d2).nodes())
        node.unauthorized = False
        node.unsealed = False
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p)], d2)
        check("节点不收不封的:不存", rc != 0 and "allow_unsealed" in out and not NodeBook(d2).nodes())
        node.unsealed = True
        p = code_file(node.code(port=free_port()))
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p)], d2)
        check("节点没在跑:说清楚,不存", rc != 0 and "没在跑" in out and not NodeBook(d2).nodes())
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p), "--address", node.url], d2)
        check("--address 换掉码里的地址", rc == 0 and NodeBook(d2).nodes()[0].addresses == [node.url])
        p = code_file(node.code())
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p), "--address", "http://localhost:1"], d2)
        check("--address 也只收回环", rc != 0 and p.exists())
        p = code_file(node.code(claim_in_s=-5))
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p)], d2)
        check("码过期了:说清楚", rc != 0 and "过期" in out)
        p = code_file(node.code())
        rc, out = _cli(["nodes", "add-local", "--code-file", str(p), "--name", "本机"], d2)
        check("同一个节点再登记:换掉原来的,说一声", rc == 0 and "换掉了" in out and len(NodeBook(d2).nodes()) == 1
              and NodeBook(d2).nodes()[0].name == "本机")

        rc, out = _cli(["nodes", "list"], d2)
        check("nodes list:有名字、地址,没有钥匙", rc == 0 and "本机" in out and node.url in out and node.key not in out)
        rc, out = _cli(["nodes", "set", "本机", "--seal", "on"], d2)
        check("nodes set --seal on:不许", rc != 0 and "S1" in out)
        rc, out = _cli(["nodes", "set", "本机", "--enabled", "no"], d2)
        check("nodes set --enabled no", rc == 0 and NodeBook(d2).active() == [])
        _cli(["nodes", "set", "本机", "--enabled", "yes"], d2)
        rc, out = _cli(["status"], d2)
        check("status:节点在、引擎、没有钥匙", rc == 0 and "在" in out and "sensevoice-small@" in out and node.key not in out
              and node.token not in out)
        rc, out = _cli(["status", "--json"], d2)
        js = json.loads(out)
        check("status --json:节点和引擎", js["nodes"][0]["engines"][0]["id"] == "sensevoice-small" and node.key not in out)
        rc, out = _cli(["nodes", "remove", "本机", "--yes"], d2)
        check("nodes remove --yes:去掉了,说节点那边还记着", rc == 0 and NodeBook(d2).nodes() == [] and "clients" in out)

        # status 只读地看清占位字的结果:不打开归档(打开会做一次性的升级、要写)
        from aac_companion.archive import Archive
        d3 = tmpdir()
        reg3 = Registry(d3)
        pid = next(iter(reg3.people))
        a = Archive(d3, pid)
        a.db.execute("DELETE FROM meta WHERE k='stub_cleaned'")
        a.close()
        rc, out = _cli(["status"], d3)
        a = Archive.peek_stub_cleaned(d3, pid)
        check("status:还没清的归档说\"还没清\",自己不去清(meta 里还是没有那一行)", rc == 0 and "占位字还没清" in out and a is None)
        Archive(d3, pid).close()                            # 前门打开时清
        rc, out = _cli(["status"], d3)
        check("status:清过的说清了几句", rc == 0 and "占位字清了 0 句" in out)
        check("只读地看:文件不在 → 读不了,不抛", Archive.peek_stub_cleaned(d3, "nobody") == "unreadable")
    finally:
        node.stop()


def test_admin_dispatch() -> None:
    print("admin 的 speech 分支")
    d = tmpdir()
    import subprocess
    env = dict(os.environ, AAC_COMPANION_DATA_DIR=str(d))
    r = subprocess.run([sys.executable, "-m", "aac_companion", "speech", "nodes", "list"], cwd=str(Path(__file__).resolve().parent.parent),
                       env=env, capture_output=True, text=True, timeout=60)
    check("python -m aac_companion speech nodes list 跑得通(没有节点)", r.returncode == 0 and "还没有登记" in r.stdout)
    check("……不在数据目录里建证书、名单(speech 命令不用它们)", not (d / "people.json").exists())


if __name__ == "__main__":
    test_nodes()
    test_wav_split_join()
    test_client_router()
    test_fake_node_is_strict()
    test_router_recovery()
    test_endpoints()
    test_cli()
    test_admin_dispatch()
    print(f"\n全部通过:{passed} 条")
