"""本机节点的一个小客户端:命令行(status、bench、selftest)和测试用。

电脑那一头的正式客户端(路由、重试、封)是 S4 的 companion/aac_companion/speech/client.py;这里只做不封的、本机的那一点。
只连回环地址。
"""
from __future__ import annotations

import json

import aiohttp

from aac_speech_proto import frames as fr
from aac_speech_proto.asr import build_asr_body, build_command, parse_result
from aac_speech_proto.messages import http_token_of, new_job_id


class Reply:
    def __init__(self, status: int, data: dict, headers: dict):
        self.status = status
        self.data = data
        self.headers = headers

    def __repr__(self):
        return f"Reply({self.status}, {sorted(self.data)})"


class LocalClient:
    def __init__(self, base_url: str, key: str | None = None, token: str | None = None):
        self.base = base_url.rstrip("/")
        self.token = token or (http_token_of(key) if key else "")
        self._s: aiohttp.ClientSession | None = None

    async def __aenter__(self):
        self._s = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=None, sock_connect=5))
        return self

    async def __aexit__(self, *a):
        if self._s:
            await self._s.close()

    def _h(self, extra: dict | None = None) -> dict:
        h = {"X-AAC-Seal": "none"}
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        h.update(extra or {})
        return h

    async def _reply(self, r: aiohttp.ClientResponse, job_id: str | None) -> Reply:
        body = await r.read()
        if r.content_type == fr.CONTENT_TYPE:
            return Reply(r.status, {"state": "done", "result": parse_result(fr.UNSEALED, job_id or "", body)}, dict(r.headers))
        try:
            d = json.loads(body) if body else {}
        except ValueError:
            d = {"error": "not_json"}
        return Reply(r.status, d, dict(r.headers))

    async def get(self, path: str, headers: dict | None = None) -> Reply:
        assert self._s
        async with self._s.get(self.base + path, headers=self._h(headers)) as r:
            return await self._reply(r, None)

    async def health(self) -> Reply:
        return await self.get("/health")

    async def capabilities(self) -> Reply:
        return await self.get("/v1/capabilities")

    async def status(self) -> Reply:
        return await self.get("/v1/status")

    async def submit(self, engine: str, items: list[bytes], priority: str = "bulk", content: dict | None = None,
                     wait: float = 25, job_id: str | None = None, body: bytes | None = None,
                     headers: dict | None = None) -> tuple[str, Reply]:
        assert self._s
        jid = job_id or new_job_id()
        if body is None:
            body = build_asr_body(fr.UNSEALED, jid, engine, items, priority=priority, content=content)
        h = self._h({"X-AAC-Job": jid, "Content-Type": fr.CONTENT_TYPE, **(headers or {})})
        async with self._s.post(f"{self.base}/v1/asr/jobs?wait={wait}", data=body, headers=h) as r:
            return jid, await self._reply(r, jid)

    async def job(self, jid: str, wait: float = 25) -> Reply:
        assert self._s
        async with self._s.get(f"{self.base}/v1/asr/jobs/{jid}?wait={wait}", headers=self._h()) as r:
            return await self._reply(r, jid)

    async def until_done(self, jid: str, first: Reply, limit_s: float = 600) -> Reply:
        import time
        r = first
        t0 = time.monotonic()
        while r.status == 202 and time.monotonic() - t0 < limit_s:
            r = await self.job(jid, wait=25)
        return r

    async def control(self, cmd: dict, job_id: str | None = None) -> Reply:
        assert self._s
        jid = job_id or new_job_id()
        body = build_command(fr.UNSEALED, jid, cmd)
        async with self._s.post(f"{self.base}/v1/control", data=body,
                                headers=self._h({"X-AAC-Job": jid, "Content-Type": fr.CONTENT_TYPE})) as r:
            rep = await self._reply(r, jid)
            if r.status == 200 and "result" in rep.data:
                rep.data = rep.data["result"]
            return rep
