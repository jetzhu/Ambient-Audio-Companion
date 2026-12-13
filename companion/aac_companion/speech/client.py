"""和一个语音节点说话(docs/speech-service-design.md 5.1、5.4、5.5、5.9;S4 只有不封的路,6.7)。

- 每次发之前查 may_send_unsealed(本机节点、地址全是回环、没要求封);不满足就不发(SealRequired)。
- 请求头:`Authorization: Bearer <token>`;作业和管理指令另带 `X-AAC-Seal: none`、`X-AAC-Job`。内容(音频、语言提示)装在帧里。
- 每个操作一个新的 aiohttp 会话(trust_env=False:回环的请求不走 HTTP(S)_PROXY;不绑在某一个事件循环上——
  FastAPI 的 TestClient 不开 lifespan 时每个请求一个新循环)。回环上多花的不到一毫秒;连接池是 S7 的事。
- 节点回来的结果先核过再往外交:引擎键对得上、段号正好是发出去的那几段、字的长度合理、没有占位引擎的标记
  (除非明说了在测试:AAC_COMPANION_SPEECH_TEST=1)。核不过的一律 BadResult,不会变成转写。
- 拿到结果就叫节点把这个作业取消:做完了的作业取消 = 丢掉结果(节点的 JobTable.cancel → drop),字不在节点内存里多留 15 分钟。
- 出错只带代码(和类型名),不带任何内容。
"""
from __future__ import annotations

import asyncio
import json
import time

import aiohttp

from aac_speech_proto import frames as fr
from aac_speech_proto.asr import build_asr_body, build_command, parse_result
from aac_speech_proto.messages import BULK, FRESH, LIVE, new_job_id

from .nodes import NodeRecord, loopback_http_url, may_send_unsealed

PROBE_TIMEOUT_S = 3.0
CONNECT_TIMEOUT_S = 3.0
POLL_S = 25.0                      # 节点的长轮询最多等多久(它自己封顶 60)
POLL_FAILS = 3                     # 归档重转:连着这么多次问不到 → 节点不在(8.7)
RUN_BASE_S, RUN_FACTOR = 30.0, 4.0  # 在算的作业最多等 30 秒 + 4 × 音频秒数 × 实时率(8.7)
BUSY_MAX_S = 1800.0                # 节点一直说忙(429)最多等这么久,再交回 pending
CANCEL_TIMEOUT_S = 2.0
MAX_LANG = 16


class SpeechError(Exception):
    """和节点说话出了事。code 是代码,不带内容。"""

    code = "error"

    def __init__(self, code: str | None = None):
        super().__init__(code or self.code)
        if code:
            self.code = code


class SealRequired(SpeechError):
    code = "seal_required"


class Transport(SpeechError):
    """连不上、超时、断了、回的不是该回的格式。"""
    code = "transport"


class NodeBusy(SpeechError):
    code = "busy"

    def __init__(self, retry_after: int):
        super().__init__("busy")
        self.retry_after = retry_after


class NodeRejected(SpeechError):
    code = "rejected"


class UnknownEngine(SpeechError):
    code = "unknown_engine"


class EngineUnavailable(SpeechError):
    code = "engine_unavailable"


class TooLarge(SpeechError):
    code = "too_large"


class JobFailed(SpeechError):
    code = "engine_error"


class BadResult(SpeechError):
    code = "bad_result"


class NodeAbsent(SpeechError):
    """归档重转:节点连着几次没回(或者作业在节点上过期了)。作业回到 pending,不算失败。"""
    code = "node_absent"


def _retry_after(h: str | None) -> int:
    try:
        return max(1, min(300, int(float(h or "2"))))
    except ValueError:
        return 2


def check_result(result: object, engine_key: str, item_ms: list[int], allow_test: bool) -> dict:
    """核对节点回来的结果。返回 {n: {"text", "lang"}};不对抛 BadResult(代码)。"""
    if not isinstance(result, dict):
        raise BadResult("not_object")
    if result.get("engine") != engine_key:
        raise BadResult("wrong_engine")
    if result.get("test") and not allow_test:
        raise BadResult("test_engine")
    items = result.get("items")
    if not isinstance(items, list):
        raise BadResult("items")
    out: dict[int, dict] = {}
    for it in items:
        if not isinstance(it, dict):
            raise BadResult("items")
        n = it.get("n")
        if isinstance(n, bool) or not isinstance(n, int) or not 0 <= n < len(item_ms) or n in out:
            raise BadResult("items")
        if it.get("stub") and not allow_test:
            raise BadResult("test_engine")
        if it.get("error"):
            raise JobFailed("engine_error")
        text = it.get("text")
        if text is None:
            text = ""
        if not isinstance(text, str) or len(text) > 60 * item_ms[n] / 1000 + 200:
            raise BadResult("text")
        lang = it.get("lang")
        if lang is not None and (not isinstance(lang, str) or len(lang) > MAX_LANG):
            raise BadResult("lang")
        out[n] = {"text": text, "lang": lang or None}
    if len(out) != len(item_ms):
        raise BadResult("items")
    return out


class SpeechClient:
    def __init__(self, rec: NodeRecord, allow_test: bool = False):
        self.rec = rec
        self.allow_test = allow_test

    # ---- 小工具 ----
    def _bases(self) -> list[str]:
        return [b for b in (loopback_http_url(a) for a in self.rec.addresses) if b]

    def _check(self) -> None:
        if not may_send_unsealed(self.rec):
            raise SealRequired()

    @staticmethod
    def _session() -> aiohttp.ClientSession:
        return aiohttp.ClientSession(trust_env=False,
                                     timeout=aiohttp.ClientTimeout(total=None, sock_connect=CONNECT_TIMEOUT_S))

    def _headers(self, job: str | None = None) -> dict:
        h = {"Authorization": f"Bearer {self.rec.token}"}
        if job is not None:
            h.update({"X-AAC-Seal": "none", "X-AAC-Job": job, "Content-Type": fr.CONTENT_TYPE})
        return h

    async def _request(self, s: aiohttp.ClientSession, method: str, path: str, total: float, job: str | None = None,
                       data: bytes | None = None) -> tuple[int, str, bytes, dict]:
        """按地址的顺序试;连不上换下一个。返回 (状态, Content-Type, 应答体, 头)。"""
        bases = self._bases()
        if not bases:
            raise SealRequired()
        last: Exception | None = None
        for base in bases:
            try:
                async with s.request(method, base + path, data=data, headers=self._headers(job),
                                     timeout=aiohttp.ClientTimeout(total=max(0.1, total), sock_connect=CONNECT_TIMEOUT_S),
                                     allow_redirects=False) as r:
                    body = await r.read()
                    return r.status, r.content_type, body, dict(r.headers)
            except (aiohttp.ClientConnectorError, aiohttp.ConnectionTimeoutError) as e:
                last = e
                continue
        raise Transport("connect") from last

    @staticmethod
    def _json(body: bytes) -> dict:
        try:
            d = json.loads(body) if body else {}
        except ValueError:
            raise Transport("not_json") from None
        if not isinstance(d, dict):
            raise Transport("not_json")
        return d

    def _raise_for(self, status: int, body: bytes, headers: dict) -> None:
        """不是 2xx 的应答 → 对应的错。"""
        try:
            code = (json.loads(body) or {}).get("error") if body else None
        except (ValueError, AttributeError):
            code = None
        if status in (401, 403):
            raise NodeRejected(code or "unauthorized")
        if status == 429:
            raise NodeBusy(_retry_after(headers.get("Retry-After")))
        if status == 422:
            raise UnknownEngine(code or "unknown_engine")
        if status == 503:
            raise EngineUnavailable()
        if status == 413:
            raise TooLarge()
        if status == 410:
            raise JobFailed("cancelled")
        raise Transport(f"http_{status}")

    # ---- 探活、能力、状态 ----
    async def get_json(self, path: str, timeout: float = PROBE_TIMEOUT_S) -> dict:
        self._check()
        try:
            async with self._session() as s:
                status, _ct, body, headers = await self._request(s, "GET", path, timeout)
        except SpeechError:
            raise
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as e:
            raise Transport(type(e).__name__) from None
        if status != 200:
            self._raise_for(status, body, headers)
        return self._json(body)

    async def health(self) -> dict:
        return await self.get_json("/health")

    async def status(self) -> dict:
        return await self.get_json("/v1/status")

    async def capabilities(self) -> dict:
        return await self.get_json("/v1/capabilities")

    async def bench_result(self, bid: str) -> dict:
        return await self.get_json(f"/v1/bench/{bid}")

    # ---- 管理指令(5.9;不封时凭 token,同样走帧) ----
    async def control(self, cmd: dict, timeout: float = 10.0) -> dict:
        self._check()
        jid = new_job_id()
        body = build_command(fr.UNSEALED, jid, cmd)
        try:
            async with self._session() as s:
                status, ct, data, headers = await self._request(s, "POST", "/v1/control", timeout, job=jid, data=body)
        except SpeechError:
            raise
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as e:
            raise Transport(type(e).__name__) from None
        if status != 200:
            self._raise_for(status, data, headers)
        if ct != fr.CONTENT_TYPE:
            raise Transport("not_frames")
        try:
            return parse_result(fr.UNSEALED, jid, data)
        except (fr.FrameError, ValueError, UnicodeDecodeError):
            raise Transport("bad_frame") from None

    async def cancel(self, jobs: list[str] | None = None, all_jobs: bool = False) -> None:
        """尽力而为:出什么错都不往外抛。只有"自己被取消了"(前门在停)照样往外抛,不然停不下来。"""
        try:
            cmd = {"op": "cancel", "all": True} if all_jobs else {"op": "cancel", "jobs": list(jobs or [])}
            await asyncio.wait_for(self.control(cmd, timeout=CANCEL_TIMEOUT_S), CANCEL_TIMEOUT_S + 0.5)
        except (asyncio.CancelledError, KeyboardInterrupt, SystemExit):
            raise
        except Exception:  # noqa: BLE001
            pass

    # ---- 归档重转的作业(fresh / bulk;8.7) ----
    async def run_job(self, engine_key: str, items: list, content: dict, priority: str, rtf: float,
                      job_id: str | None = None, on_accepted=None, sleep=asyncio.sleep) -> dict:
        """交一个 fresh/bulk 作业,等到结果。返回 {"items": {n: {text, lang}}, "inferMs", "job"}。
        - 排队(queued)时不设时限,节点每次都要回(长轮询);连着 POLL_FAILS 次问不到 → NodeAbsent(回到 pending,不算失败)。
        - 在算(running)时:30 秒 + 4 × 音频秒数 × rtf,过了取消、JobFailed("timeout")。
        - 429:等 Retry-After,**同一个编号、同一份字节**再交(节点认得是同一个作业)。503 → EngineUnavailable;
          401/403 → NodeRejected;422 → UnknownEngine;413 → TooLarge;作业在节点上过期了 → NodeAbsent。
        - 节点收下了(202 或 200)就叫 on_accepted():准备好的 PCM 可以清掉了(C9)。items 打进 body 以后就清空
          (列表本身被改:调用的人别再用它),长轮询的时候不留 PCM 的副本;body 在节点收下以后也放掉。
        - 拿到结果就叫节点取消这个作业(丢掉结果);自己被取消(人被抹掉、忘掉)时也取消,护着不被打断。"""
        if priority not in (FRESH, BULK):
            raise ValueError("priority")
        self._check()
        jid = job_id or new_job_id()
        item_ms = [len(p) * 1000 // 32000 for p in items]
        body = build_asr_body(fr.UNSEALED, jid, engine_key, items, priority=priority, content=content)
        if isinstance(items, list):
            items.clear()                        # 音频只留在 body 里一份(节点收下就放掉);长轮询时不再留着这些 PCM 副本
        items = None
        audio_s = sum(item_ms) / 1000
        submitted = gone = False
        busy_waited = 0.0
        fails = 0
        run_deadline: float | None = None
        accepted = False
        try:
            async with self._session() as s:
                status = ct = data = headers = None
                while True:
                    try:
                        if not accepted:
                            submitted = True
                            status, ct, data, headers = await self._request(s, "POST", f"/v1/asr/jobs?wait={POLL_S:.0f}",
                                                                            POLL_S + 10, job=jid, data=body)
                        else:
                            status, ct, data, headers = await self._request(s, "GET", f"/v1/asr/jobs/{jid}?wait={POLL_S:.0f}",
                                                                            POLL_S + 10, job=jid)
                        fails = 0
                    except (Transport, aiohttp.ClientError, asyncio.TimeoutError, OSError) as e:
                        fails += 1
                        if fails >= POLL_FAILS:
                            raise NodeAbsent(getattr(e, "code", type(e).__name__)) from None
                        await sleep(min(5.0, 1.0 * fails))
                        continue
                    if status == 429 and not accepted:
                        ra = _retry_after(headers.get("Retry-After"))
                        busy_waited += ra
                        if busy_waited > BUSY_MAX_S:
                            gone = True
                            raise NodeBusy(ra)
                        await sleep(ra)
                        continue
                    if status in (200, 202) and not accepted:
                        accepted = True
                        body = b""                       # 节点收下了:这一份音频不再留(C9)
                        if on_accepted is not None:
                            on_accepted()
                    if status == 202:
                        d = self._json(data)
                        if d.get("state") == "running":
                            now = time.monotonic()
                            if run_deadline is None:
                                ran = d.get("runningMs")
                                ran_s = ran / 1000 if isinstance(ran, (int, float)) and not isinstance(ran, bool) else 0.0
                                run_deadline = now - ran_s + RUN_BASE_S + RUN_FACTOR * audio_s * max(0.05, rtf)
                            if now >= run_deadline:
                                raise JobFailed("timeout")
                        else:
                            run_deadline = None              # 又排回队里了(节点换了进程):不算时间
                        continue
                    break
            if status == 200 and ct == fr.CONTENT_TYPE:
                try:
                    result = parse_result(fr.UNSEALED, jid, data)
                except (fr.FrameError, ValueError, UnicodeDecodeError):
                    raise BadResult("bad_frame") from None
                out = check_result(result, engine_key, item_ms, self.allow_test)
                timing = result.get("timing") if isinstance(result.get("timing"), dict) else {}
                infer = timing.get("inferMs")
                infer = int(infer) if isinstance(infer, (int, float)) and not isinstance(infer, bool) and infer >= 0 else 0
                return {"items": out, "inferMs": infer, "job": jid}
            if status == 200:
                d = self._json(data)
                st = d.get("state")
                if st in ("failed", "cancelled", "expired"):
                    gone = True
                    if st == "expired":
                        raise NodeAbsent("expired")
                    err = d.get("error") if isinstance(d.get("error"), str) else st
                    raise JobFailed("timeout" if err == "timeout" else ("cancelled" if st == "cancelled" else "engine_error"))
                raise BadResult("unexpected_state")
            gone = True
            if status == 404:
                raise NodeAbsent("unknown_job")         # 节点重起过:作业没了
            self._raise_for(status, data, headers)
            raise Transport(f"http_{status}")
        finally:
            if submitted and not gone:
                await asyncio.shield(self.cancel([jid]))

    # ---- 一个有人在等的作业 ----
    async def run_live(self, engine_key: str, items: list[bytes], content: dict, deadline: float) -> dict:
        """交一个 live 作业,等到结果或者到 deadline(time.monotonic())。返回 check_result 核过的 {n: {text, lang}}。"""
        self._check()
        jid = new_job_id()
        body = build_asr_body(fr.UNSEALED, jid, engine_key, items, priority=LIVE, content=content)
        item_ms = [len(p) * 1000 // 32000 for p in items]
        submitted = False          # 请求发出去了:节点可能已经收下(哪怕应答没回来)
        gone = False               # 节点那边已经没有这个作业(回了错误、失败、取消、过期),不用再取消
        try:
            try:
                async with self._session() as s:
                    left = deadline - time.monotonic()
                    if left <= 0.5:
                        raise JobFailed("timeout")
                    submitted = True
                    status, ct, data, headers = await self._request(
                        s, "POST", f"/v1/asr/jobs?wait={min(POLL_S, max(0.0, left - 1)):.1f}", left, job=jid, data=body)
                    while status == 202:
                        left = deadline - time.monotonic()
                        if left <= 0.5:
                            raise JobFailed("timeout")
                        status, ct, data, headers = await self._request(
                            s, "GET", f"/v1/asr/jobs/{jid}?wait={min(POLL_S, max(0.0, left - 1)):.1f}", left, job=jid)
            except SpeechError:
                raise
            except asyncio.TimeoutError:
                # 总时限到了(deadline)算超时;别的超时(连接)算传输
                raise (JobFailed("timeout") if time.monotonic() >= deadline - 1 else Transport("timeout")) from None
            except (aiohttp.ClientError, OSError) as e:
                raise Transport(type(e).__name__) from None
            if status == 200 and ct == fr.CONTENT_TYPE:
                try:
                    result = parse_result(fr.UNSEALED, jid, data)
                except (fr.FrameError, ValueError, UnicodeDecodeError):
                    raise BadResult("bad_frame") from None
                return check_result(result, engine_key, item_ms, self.allow_test)
            if status == 200:
                try:
                    d = self._json(data)
                except Transport:
                    raise BadResult("not_json") from None
                if d.get("state") in ("failed", "cancelled", "expired"):
                    gone = True
                    err = d.get("error") if isinstance(d.get("error"), str) else d.get("state")
                    raise JobFailed("timeout" if err == "timeout" else (err if err in ("cancelled", "expired") else "engine_error"))
                raise BadResult("unexpected_state")
            gone = True
            self._raise_for(status, data, headers)
            raise Transport(f"http_{status}")          # 不会到这里
        finally:
            # 拿到结果的,取消 = 丢掉节点那份结果;没拿到的(超时、等的人走了、出错),取消 = 别算了
            if submitted and not gone:
                await asyncio.shield(self.cancel([jid]))
