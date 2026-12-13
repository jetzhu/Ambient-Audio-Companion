"""测试用的假语音节点:说真的线上格式(aac_speech_proto 的帧、token),但不跑引擎。不是测试本身。

在 127.0.0.1 上系统给的端口听(不碰 8790),跑在自己的线程和事件循环里。每个测试按需要改它的样子:
引擎的能力、要不要回 429 / 503 / 422 / 401、作业算多久、结果里放什么。它把收到的东西记下来(头有没有、作业编号、
几段多少字节、取消了哪些),给测试核对。stop() 再 start() 用同一个端口(测节点不在、回来)。
"""
from __future__ import annotations

import asyncio
import json
import threading
import time

from aiohttp import web

import aac_companion.speech  # noqa: F401  让 aac_speech_proto 可以 import(仓库里的那一份)
from aac_speech_proto import frames as fr
from aac_speech_proto.messages import ERRORS, HeadError, check_asr_head, engine_key, http_token_of, job_bytes, new_node_key

SV_KEY = engine_key("sensevoice-small", "c71f0ce00bec" + "0" * 52, "int8", {"use_itn": True})
WS_KEY = engine_key("whisper-small", "abcdefabcdef" + "0" * 52, "int8", {})
STUB_KEY = engine_key("stub", "none", "int8", {})


FR_KEY = engine_key("fireredasr2-aed-int8", "f1e2d3c4b5a6" + "0" * 52, "int8", {})


def engine(eid="sensevoice-small", key=None, self_test="ok", disk_clean="verified", test=False, langs=("zh", "en"),
           available=True, rtf=0.07, live_worker=None) -> dict:
    key = key or {"sensevoice-small": SV_KEY, "whisper-small": WS_KEY, "stub": STUB_KEY,
                  "fireredasr2-aed-int8": FR_KEY}.get(eid) or engine_key(eid, "none", "int8", {})
    e = {"id": eid, "key": key, "family": "onnx", "adapter": "x", "langs": list(langs), "maxItemSec": 30,
         "selfTest": self_test, "loaded": True, "diskClean": disk_clean, "test": test, "available": available,
         "speed": {"workRtf": rtf}}
    if live_worker is not None:
        e["liveWorker"] = live_worker
    return e


class FakeNode:
    def __init__(self, port: int = 0):
        self.key = new_node_key()
        self.token = http_token_of(self.key)
        self.service_id = "fa4e0de0fa4e0de0"
        self.name = "fake-node"
        self.engines = [engine()]
        self.unsealed = True
        self.max_live = 4
        self.max_item_sec = 30           # limits.maxItemSec;交来的一段比它长回 413 too_large(和真的节点一样)
        self.paused: dict = {}
        # 作业的样子
        self.mode = "ok"                 # ok | hang | job_failed | garbage_200 | json_200_done | wrong_engine | stub_result | drop | test_result
        self.delay_s = 0.0
        self.fail_code = "engine_error"
        self.busy_n = 0                  # 前几次交作业回 429
        self.retry_after = 1
        self.unavail_n = 0               # 前几次交作业回 503
        self.unknown_n = 0               # 前几次交作业回 422
        self.fail_from = None            # 交来的第几个作业(从 0 数,算上以前的)起算 failed(前面的照常算完)
        self.unauthorized = False
        self.text_of = lambda n, nbytes: f"text{n}"
        self.transcribe_fn = None        # (n, 这一段的 PCM 字节) -> 字;有了就不用 text_of(重转测试:按合成的音频认)
        self.infer_rtf = 0.5             # timing.inferMs = 音频秒数 × 这个 × 1000
        self.with_engines = False        # 能力里带 "engines"、有 /v1/engines(S5 的节点)
        self.extra_engine_rows: list[dict] = []   # /v1/engines 里另加的行(没配的、要 GPU 的)
        self.lang = "en"
        # 记下来的
        self.requests: list[dict] = []
        self.jobs: list[dict] = []
        self.cancels: list[dict] = []
        self.rejected: list[dict] = []     # 像真的节点一样不收的请求(缺 X-AAC-Seal、帧不对):只记路径和错误代码
        self.live_now = 0
        self.live_max = 0
        self._jobs: dict[str, dict] = {}
        self.port = port
        self._loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._runner: web.AppRunner | None = None

    # ---- 起、停 ----
    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.port}"

    def start(self) -> "FakeNode":
        ready = threading.Event()

        def run():
            loop = asyncio.new_event_loop()
            self._loop = loop
            asyncio.set_event_loop(loop)

            async def up():
                app = web.Application(client_max_size=64 << 20)
                app.router.add_get("/health", self.h_health)
                app.router.add_get("/v1/capabilities", self.h_caps)
                app.router.add_get("/v1/status", self.h_status)
                app.router.add_get("/v1/engines", self.h_engines)
                app.router.add_post("/v1/asr/jobs", self.h_submit)
                app.router.add_get("/v1/asr/jobs/{job}", self.h_get)
                app.router.add_post("/v1/control", self.h_control)
                self._runner = web.AppRunner(app, access_log=None, shutdown_timeout=0.5)
                await self._runner.setup()
                site = web.TCPSite(self._runner, "127.0.0.1", self.port, reuse_address=True)
                await site.start()
                self.port = site._server.sockets[0].getsockname()[1]  # type: ignore[union-attr]

            loop.run_until_complete(up())
            ready.set()
            loop.run_forever()
            loop.run_until_complete(self._runner.cleanup())
            loop.close()

        self._thread = threading.Thread(target=run, daemon=True)
        self._thread.start()
        if not ready.wait(10):
            raise RuntimeError("假节点没起来")
        return self

    def stop(self) -> None:
        if self._loop and self._thread:
            self._loop.call_soon_threadsafe(self._loop.stop)
            self._thread.join(10)
        self._loop = self._thread = None

    def code(self, claim_in_s: float = 900, port: int | None = None, local: bool = True, **over) -> str:
        """本机节点码(aac-speech enrol --local 写的那种)。"""
        from aac_speech_proto.messages import b64u
        d = {"u": [f"http://127.0.0.1:{port or self.port}"], "k": self.key, "f": None, "c": self.service_id, "n": "this-pc",
             "local": local, "claimBy": int(time.time() * 1000 + claim_in_s * 1000)}
        d.update(over)
        return "aacspeech1." + b64u(json.dumps(d, separators=(",", ":")).encode())

    # ---- 小工具 ----
    def _rec(self, request: web.Request) -> dict:
        r = {"method": request.method, "path": request.path, "auth": request.headers.get("Authorization", ""),
             "seal": request.headers.get("X-AAC-Seal"), "job": request.headers.get("X-AAC-Job")}
        self.requests.append(r)
        return r

    def _authed(self, request) -> bool:
        return not self.unauthorized and request.headers.get("Authorization", "") == f"Bearer {self.token}"

    @staticmethod
    def _err(code: str, status: int, headers=None):
        return web.json_response({"error": code}, status=status, headers=headers)

    def _unsealed_ok(self, request):
        """和真的节点一样(speech/aac_speech/server.py _unsealed_ok):作业、取结果、管理指令都要带 X-AAC-Seal: none,
        不带(或者别的值)回 501 sealing_unavailable。返回 None = 可以。"""
        if request.headers.get("X-AAC-Seal", "").lower() != "none":
            self.rejected.append({"path": request.path, "error": "sealing_unavailable"})
            return self._err("sealing_unavailable", 501)
        return None

    def caps(self) -> dict:
        return {"proto": 1, "features": ["asr.batch", "asr.now", "bench"] + (["engines"] if self.with_engines else []),
                "service": {"id": self.service_id, "name": self.name, "version": "fake", "os": "linux"},
                "limits": {"maxInflight": 4, "maxLive": self.max_live, "maxItemSec": self.max_item_sec, "maxJobBytes": 8 << 20},
                "seal": {"required": False, "available": False, "unsealed": self.unsealed, "spool": False},
                "asr": self.engines, "tts": []}

    # ---- 端点 ----
    async def h_health(self, request):
        self._rec(request)
        return web.json_response({"ok": True, "proto": 1})

    async def h_caps(self, request):
        self._rec(request)
        if not self._authed(request):
            return self._err("unauthorized", 401)
        return web.json_response(self.caps())

    async def h_status(self, request):
        self._rec(request)
        if not self._authed(request):
            return self._err("unauthorized", 401)
        return web.json_response({"proto": 1, "version": "fake", "queue": {"live": 0, "fresh": 0, "bulk": 0, "audioSec": 0},
                                  "running": 0, "paused": self.paused, "engines": [], "workers": [], "jobsDone": 0, "upS": 1})

    async def h_engines(self, request):
        self._rec(request)
        if not self._authed(request):
            return self._err("unauthorized", 401)
        if not self.with_engines:
            return self._err("not_found", 404)
        rows = []
        for e in self.engines:
            if e.get("test"):
                continue
            rtf = (e.get("speed") or {}).get("workRtf")
            rows.append({"id": e["id"], "key": e["key"], "configured": True, "state": "ok", "reason": None, "device": "cpu",
                         "gpuRequired": False, "liveWorker": e.get("liveWorker", True), "diskClean": e.get("diskClean"),
                         "rtf": {"value": rtf, "source": "work", "threads": 2, "host": None} if rtf is not None else None,
                         "speed": {"peakRssMb": 100}})
        return web.json_response({"engines": rows + list(self.extra_engine_rows),
                                  "hardware": {"cpu": "fake-cpu", "threads": 4, "ramGb": 8, "gpus": []}})

    def forget_jobs(self) -> None:
        """像节点重起过:作业都没了(再问回 404 unknown_job)。"""
        self._jobs.clear()

    def _result(self, jid: str, job: dict) -> web.Response:
        mode = self.mode
        items = []
        off = 0
        for it in job["head"]["items"]:
            pcm = job["audio"][off:off + it["bytes"]]
            off += it["bytes"]
            text = self.transcribe_fn(it["n"], pcm) if self.transcribe_fn else self.text_of(it["n"], it["bytes"])
            d = {"n": it["n"], "text": text, "lang": self.lang, "segments": [], "nbest": None,
                 "speaker": None, "error": None}
            if mode == "stub_result":
                d["stub"] = True
            items.append(d)
        res = {"engine": job["head"]["engine"] if mode != "wrong_engine" else STUB_KEY, "device": "cpu", "items": items,
               "timing": {"inferMs": int(job["audio_len"] / 32 * self.infer_rtf)}}
        if mode == "test_result":
            res["test"] = True
        if mode == "garbage_200":
            return web.Response(body=b"\x00garbage", content_type=fr.CONTENT_TYPE)
        if mode == "json_200_done":
            return web.json_response({"job": jid, "state": "done"})
        w = fr.FrameWriter(fr.UNSEALED, job_bytes(jid), fr.DIR_N2C)
        return web.Response(body=w.frame(fr.RESULT, json.dumps(res).encode(), last=True), content_type=fr.CONTENT_TYPE)

    async def _wait(self, jid: str, wait: float) -> web.Response:
        job = self._jobs[jid]
        end = time.monotonic() + wait
        while True:
            if job["state"] == "cancelled":
                return web.json_response({"job": jid, "state": "cancelled", "error": "cancelled"})
            if job["state"] == "queued":
                if not self.paused.get(job["priority"]):          # 插上电源了:开始算
                    job["state"] = "running"
                    job["done_at"] = time.monotonic() + self.delay_s
                elif time.monotonic() >= end:
                    return web.json_response({"job": jid, "state": "queued"}, status=202)
                else:
                    await asyncio.sleep(0.01)
                    continue
            if self.mode != "hang" and time.monotonic() >= job["done_at"]:
                if job["live_counted"]:
                    job["live_counted"] = False
                    self.live_now -= 1
                if self.mode == "job_failed" or job.get("fail"):
                    return web.json_response({"job": jid, "state": "failed", "error": self.fail_code})
                job["state"] = "done"
                return self._result(jid, job)
            if time.monotonic() >= end:
                return web.json_response({"job": jid, "state": "running", "runningMs": 0}, status=202)
            await asyncio.sleep(0.01)

    async def h_submit(self, request: web.Request):
        rec = self._rec(request)
        if not self._authed(request):
            return self._err("unauthorized", 401)
        bad = self._unsealed_ok(request)
        if bad is not None:
            return bad
        if self.busy_n > 0:
            self.busy_n -= 1
            return self._err("busy", 429, {"Retry-After": str(self.retry_after)})
        if self.unavail_n > 0:
            self.unavail_n -= 1
            return self._err("engine_unavailable", 503)
        if self.unknown_n > 0:
            self.unknown_n -= 1
            return self._err("unknown_engine", 422)
        jid = request.headers.get("X-AAC-Job", "")
        body = await request.read()
        if self.mode == "drop":
            request.transport.close()          # 连接断了
            return web.Response(status=500)
        frames = fr.read_all(fr.UNSEALED, job_bytes(jid), fr.DIR_C2N, body, 64 << 20)
        try:
            head = check_asr_head(json.loads(frames[0].payload), self.max_item_sec, 8 << 20)
        except HeadError as e:
            self.rejected.append({"path": request.path, "error": e.code})
            return self._err(e.code, ERRORS.get(e.code, 400))
        content = json.loads(frames[1].payload)
        audio = b"".join(f.payload for f in frames[2:])
        job = {"jid": jid, "head": head, "content": content, "sizes": [it["bytes"] for it in head["items"]],
               "audio_len": len(audio), "audio": audio, "seal": rec["seal"], "priority": head["priority"],
               "state": "queued" if self.paused.get(head["priority"]) else "running",
               "done_at": time.monotonic() + self.delay_s, "live_counted": True,
               "fail": self.fail_from is not None and len(self.jobs) >= self.fail_from}
        self._jobs[jid] = job
        self.jobs.append(job)
        self.live_now += 1
        self.live_max = max(self.live_max, self.live_now)
        return await self._wait(jid, float(request.query.get("wait", "0")))

    async def h_get(self, request: web.Request):
        self._rec(request)
        if not self._authed(request):
            return self._err("unauthorized", 401)
        bad = self._unsealed_ok(request)
        if bad is not None:
            return bad
        jid = request.match_info["job"]
        if jid not in self._jobs:
            return self._err("unknown_job", 404)
        return await self._wait(jid, float(request.query.get("wait", "0")))

    async def h_control(self, request: web.Request):
        self._rec(request)
        if not self._authed(request):
            return self._err("unauthorized", 401)
        bad = self._unsealed_ok(request)
        if bad is not None:
            return bad
        jid = request.headers.get("X-AAC-Job", "")
        body = await request.read()
        try:                              # 和真的节点一样:正好一帧,而且是 COMMAND 帧,不然 400 bad_frame
            frames = fr.read_all(fr.UNSEALED, job_bytes(jid), fr.DIR_C2N, body, 1 << 20)
            if len(frames) != 1 or frames[0].kind != fr.COMMAND:
                raise fr.FrameError("command")
            cmd = json.loads(frames[0].payload)
            if not isinstance(cmd, dict):
                raise fr.FrameError("command")
        except (fr.FrameError, ValueError, UnicodeDecodeError):
            self.rejected.append({"path": request.path, "error": "bad_frame"})
            return self._err("bad_frame", 400)
        self.cancels.append(cmd)
        n = 0
        if cmd.get("op") == "cancel":
            for j in (self._jobs.values() if cmd.get("all") else [self._jobs[x] for x in cmd.get("jobs") or [] if x in self._jobs]):
                if j["state"] != "cancelled":
                    if j["live_counted"]:
                        j["live_counted"] = False
                        self.live_now -= 1
                    j["state"] = "cancelled"
                    n += 1
        w = fr.FrameWriter(fr.UNSEALED, job_bytes(jid), fr.DIR_N2C)
        return web.Response(body=w.frame(fr.RESULT, json.dumps({"ok": True, "cancelled": n}).encode(), last=True),
                            content_type=fr.CONTENT_TYPE)
