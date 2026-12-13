"""前门接真的语音节点(S4):节点的管事的进程是真的(speech/aac_speech),引擎是它的占位引擎(不加载模型,几秒跑完)。

走一遍真的登记:节点上 `aac-speech enrol --local` 写码 → 前门 `aac speech nodes add-local` 认领 → 节点的名单里记成已认领。
然后:占位引擎平时不用(503 no_engine);测过不落盘、又明说在测试(AAC_COMPANION_SPEECH_TEST=1)才用,回空字、engine 是 stub;
kill -9 节点 → 503 node_unreachable;同一个端口再起来 → 又能用。前门的日志里没有 token。
节点听 127.0.0.1 上临时挑的端口(不碰 8790),目录都在临时目录里;起的进程最后都停掉。没有 aac_speech 就跳过。
跑法:
    cd companion
    .venv/bin/python -m tests.speech_node_test
"""
from __future__ import annotations

import asyncio
import contextlib
import io
import json
import logging
import os
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

REPO = Path(__file__).resolve().parents[2]
SPEECH = REPO / "speech"
passed = 0


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def free_port() -> int:
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def main() -> int:
    sys.path.append(str(SPEECH))
    try:
        from aac_speech.tempnode import TempNode, to_toml
    except ImportError:
        print("跳过:没有 aac_speech")
        return 0
    import aac_companion.speech  # noqa: F401
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.speech import cli as speech_cli
    from aac_companion.speech.client import SpeechClient
    from aac_companion.speech.nodes import NodeBook
    from aac_companion.speech.router import Router, Unavailable

    work = Path(tempfile.mkdtemp(prefix="aac-speech-node-test-"))
    fd = work / "frontdoor"
    port = free_port()
    raw = {"service": {"name": "test-node", "models_lock": str(SPEECH / "models.lock")},
           "limits": {"live_worker": "off", "threads": 1, "live_quiet_s": 0, "idle_unload_s": 0},
           "engines": {"asr": {"stub": {"adapter": "stub", "worker": "stub"}}}}
    (work / "node").mkdir(mode=0o700)
    node = TempNode(raw, SPEECH, workdir=work / "node")
    node.raw["service"]["listen"] = f"127.0.0.1:{port}"            # 固定端口:停了再起还是它
    node.cfg_path.write_text(to_toml(node.raw), encoding="utf-8")
    logs = io.StringIO()
    h = logging.StreamHandler(logs)
    logging.getLogger("aac").addHandler(h)
    logging.getLogger("aac").setLevel(logging.DEBUG)
    try:
        print("真的节点(占位引擎)")
        node.start(timeout=120)
        check("一次性节点起来了,端口是挑好的那个", node.port == port)

        env = dict(os.environ, PYTHONPATH=str(SPEECH), PYTHONDONTWRITEBYTECODE="1")
        r = subprocess.run([sys.executable, "-P", "-m", "aac_speech", "enrol", "--local", "--name", "test-pc",
                            "--config", str(node.cfg_path)], cwd=str(work), env=env, capture_output=True, text=True, timeout=60)
        code_path = Path(r.stdout.strip())
        check("aac-speech enrol --local 写了码文件(0600),屏幕上只有路径",
              r.returncode == 0 and code_path.is_file() and stat.S_IMODE(code_path.stat().st_mode) == 0o600
              and "aacspeech1." not in r.stdout)
        code_text = code_path.read_text().strip()

        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            rc = speech_cli.main(["nodes", "add-local", "--code-file", str(code_path)], data_dir=fd)
        recs = NodeBook(fd).nodes()
        check("aac speech nodes add-local:接上了", rc == 0 and len(recs) == 1 and recs[0].name == "test-node"
              and recs[0].client_name == "test-pc" and recs[0].addresses == [f"http://127.0.0.1:{port}"])
        check("……码文件删掉了", not code_path.exists())
        rows = json.loads((node.data_dir / "clients.json").read_text())["clients"]
        mine = [x for x in rows if x.get("name") == "test-pc"]
        check("……节点的名单里这台电脑记成已认领", len(mine) == 1 and mine[0]["claimed"] is True)
        check("……输出里没有钥匙、token、码", recs[0].key not in out.getvalue() and recs[0].token not in out.getvalue()
              and code_text[11:40] not in out.getvalue())
        check("……提醒占位引擎平时不用", "占位引擎" in out.getvalue())

        pcm = bytes(32000)
        try:
            asyncio.run(Router(NodeBook(fd), fd, True, False).transcribe(pcm, 1000, "auto"))
            check("只有占位引擎、没开测试:503 no_engine", False)
        except Unavailable as u:
            check("只有占位引擎、没开测试:503 no_engine", u.reason == "no_engine")
        try:
            asyncio.run(Router(NodeBook(fd), fd, True, True).transcribe(pcm, 1000, "auto"))
            check("开了测试、但没测过不落盘:503 no_engine", False)
        except Unavailable as u:
            check("开了测试、但没测过不落盘:503 no_engine", u.reason == "no_engine")

        caps = asyncio.run(SpeechClient(recs[0]).capabilities())
        stub_key = caps["asr"][0]["key"]
        node.stop()
        (node.data_dir / "selftest.json").write_text(json.dumps({"engines": {stub_key: {"diskClean": "verified"}}}))
        node.start(timeout=120)
        check("节点停了再起(读进 selftest.json),还是同一个端口", node.port == port)

        os.environ["AAC_COMPANION_SPEECH_TEST"] = "1"
        try:
            reg = Registry(fd)
            _, key = reg.add_device(next(iter(reg.people)), "手机")
            app = create_app(load(fd), registry=reg)
        finally:
            os.environ.pop("AAC_COMPANION_SPEECH_TEST", None)
        c = TestClient(app)
        auth = {"Authorization": f"Bearer {http_token_of(key)}"}
        # 记下客户端读完结果以后叫节点取消的作业编号(只记编号),好去节点那边看它真的收了
        cancelled_ids: list[str] = []
        orig_cancel = SpeechClient.cancel

        async def spy_cancel(self, jobs=None, all_jobs=False):
            cancelled_ids.extend(jobs or [])
            return await orig_cancel(self, jobs, all_jobs)
        SpeechClient.cancel = spy_cancel
        import wave
        buf = io.BytesIO()
        with wave.open(buf, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(16000)
            w.writeframes(bytes(32000 * 2))
        wav = buf.getvalue()
        r = c.post("/v1/transcribe", content=wav, headers=auth)
        b = r.json()
        if r.status_code != 200:
            print("    应答:", r.status_code, b)
        check("测过不落盘 + AAC_COMPANION_SPEECH_TEST=1:200,engine stub,空字(占位引擎从不回假字)",
              r.status_code == 200 and b["engine"] == "stub" and b["text"] == "" and b["engineKey"] == stub_key)
        SpeechClient.cancel = orig_cancel

        async def job_on_node(jid: str):
            import aiohttp
            async with aiohttp.ClientSession(trust_env=False) as s:
                async with s.get(f"http://127.0.0.1:{port}/v1/asr/jobs/{jid}",
                                 headers={"Authorization": f"Bearer {recs[0].token}", "X-AAC-Seal": "none"}) as resp:
                    return resp.status, (await resp.json() if resp.content_type == "application/json" else None)
        st, body = asyncio.run(job_on_node(cancelled_ids[-1])) if cancelled_ids else (None, None)
        check("读完结果叫节点取消:真的节点收了(去问那个作业,节点说 cancelled,结果已经丢了)",
              len(cancelled_ids) == 1 and st == 200 and (body or {}).get("state") == "cancelled")
        nl0 = node.log_path.read_text() if node.log_path.exists() else ""
        import re
        check("……节点的日志里有这次取消(cancel … n=1 all=false)", re.search(r" cancel client=\S+ n=1 all=false", nl0) is not None)
        h1 = c.get("/health").json()
        check("/health:engine stub,ready", h1["engine"] == "stub" and h1["ready"] is True)

        node.kill9()
        t0 = time.monotonic()
        r = c.post("/v1/transcribe", content=wav, headers=auth)
        check("kill -9 节点:503 node_unreachable,很快", r.status_code == 503 and r.json()["reason"] == "node_unreachable"
              and time.monotonic() - t0 < 3)
        check("……别的照常(/v1/whoami)", c.get("/v1/whoami", headers=auth).status_code == 200)
        node.start(timeout=120)
        t0 = time.monotonic()
        while True:
            r = c.post("/v1/transcribe", content=wav, headers=auth)
            if r.status_code == 200 or time.monotonic() - t0 > 15:
                break
            time.sleep(0.5)
        check(f"同一个端口再起来:又能转({time.monotonic() - t0:.1f} 秒内)", r.status_code == 200 and r.json()["engine"] == "stub")
        text = logs.getvalue()
        check("前门的日志里没有 token、钥匙", recs[0].token not in text and recs[0].key not in text)
        nl = node.log_path.read_text() if node.log_path.exists() else ""
        check("节点的日志里没有 token、钥匙", recs[0].token not in nl and recs[0].key not in nl)
    finally:
        logging.getLogger("aac").removeHandler(h)
        node.stop()
        shutil.rmtree(work, ignore_errors=True)
    print(f"\n全部通过:{passed} 条")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
