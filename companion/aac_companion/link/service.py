"""直连服务:在碰头点等手机的连接请求,连上之后把手机的请求转给本机的模型服务。

流程:在碰头点上长轮询自己的 offer 信箱 → 收到一封封好的 offer,打开、验证 → 建一个 WebRTC 连接,
候选地址收齐之后把 answer 封好放回碰头点 → 手机连上来,在数据通道上按 dc-http/1(dcproto.py)收发请求。

**不是开放代理**:每个请求只发给**一个**配置好的上游地址,只允许 GET / POST 和允许的路径前缀(默认 /v1/),
不跟随重定向,只带过去几个白名单里的请求头。
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import posixpath
import stat
import time
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import unquote, urlsplit

import aiohttp
import yarl
from aiortc import RTCConfiguration, RTCDataChannel, RTCIceServer, RTCPeerConnection, RTCSessionDescription

from . import dcproto as P
from . import linkcode
from .netutil import (MailboxClient, advertise_public_address, candidate_summary, lan_address, pin_link_port,
                      public_ip_from_stun, resolve_ipv4, selected_pair_label, stun_host, stun_reported_private,
                      tune_gathering)
from .sealing import Pairing, SealError, new_secret

log = logging.getLogger("aac.link")

ALLOWED_METHODS = {"GET", "POST"}
FORWARD_REQUEST_HEADERS = {"authorization", "content-type", "accept"}
FORWARD_RESPONSE_HEADERS = {"content-type"}
MAX_REQUEST_BODY = 2 * 1024 * 1024
MAX_OPEN_REQUESTS = 8
MAX_SESSIONS = 8                    # 同时最多几条连接;再来新的,最老的那条让位
SEND_HIGH_WATER = 1024 * 1024       # 发送缓冲里积到这么多就先停一停
SEND_LOW_WATER = 256 * 1024
UPSTREAM_TIMEOUT_S = 330            # 模型出一段回答可能要几分钟;手机那边等 300 秒

# Tailscale 的地址段:直连就是为了不靠 Tailscale,而且从这些地址问 STUN 问不到,会拖慢每一次应答
DEFAULT_ICE_SKIP = "100.64.0.0/10,fd7a:115c:a1e0::/48"


@dataclass(frozen=True)
class LinkSettings:
    mailbox: str                    # 碰头点地址
    secret: str                     # 配对密钥
    upstream: str                   # 请求转给谁(本机的模型服务)
    stun: list[str] = field(default_factory=list)
    allow: list[str] = field(default_factory=lambda: ["/v1/"])
    link_port: int | None = None    # 路由器转发到这台电脑的 UDP 端口(没有就不填)
    public_name: str | None = None  # 这台电脑的公网域名(没有就不填)
    ice_skip: list[str] = field(default_factory=lambda: DEFAULT_ICE_SKIP.split(","))
    gather_timeout: float = 2.0

    def link_code(self) -> str:
        return linkcode.make(self.mailbox, self.secret, self.stun)


def load_or_create_secret(data_dir: Path) -> str:
    """配对密钥放在 data/link_secret.txt(只有自己能读);第一次用时生成。"""
    path = data_dir / "link_secret.txt"
    if path.exists():
        return path.read_text().strip()
    data_dir.mkdir(parents=True, exist_ok=True)
    secret = new_secret()
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, stat.S_IRUSR | stat.S_IWUSR)
    with os.fdopen(fd, "w") as f:
        f.write(secret + "\n")
    return secret


def load_settings(data_dir: Path, env=os.environ) -> LinkSettings:
    """从环境变量读配置(见 __main__.py 的说明);没配碰头点抛 ValueError。"""
    mailbox = (env.get("AAC_LINK_MAILBOX") or "").strip().rstrip("/")
    if not mailbox:
        raise ValueError("没有配碰头点:设环境变量 AAC_LINK_MAILBOX(如 https://example.org/aac-mailbox)")
    if not mailbox.startswith(("https://", "http://")):
        raise ValueError("AAC_LINK_MAILBOX 要以 https:// 开头")
    port = (env.get("AAC_LINK_PORT") or "").strip()
    return LinkSettings(
        mailbox=mailbox,
        secret=load_or_create_secret(data_dir),
        upstream=(env.get("AAC_LINK_UPSTREAM") or "http://127.0.0.1:11434").strip().rstrip("/"),
        stun=[s.strip() for s in (env.get("AAC_LINK_STUN") or "").split(",") if s.strip()],
        link_port=int(port) if port else None,
        public_name=(env.get("AAC_LINK_PUBLIC_NAME") or "").strip() or None,
        ice_skip=[s.strip() for s in env.get("AAC_LINK_ICE_SKIP", DEFAULT_ICE_SKIP).split(",") if s.strip()],
        gather_timeout=float(env.get("AAC_LINK_GATHER_TIMEOUT") or 2.0),
    )


def check_path(path: str, prefixes: list[str]) -> str | None:
    """`path` 可以转发返回 None,否则返回不可以的原因。"""
    if not path.startswith("/") or path.startswith("//"):
        return "path must be origin-form"
    if any(ord(c) < 0x21 or ord(c) == 0x7F for c in path) or "\\" in path or "#" in path:
        return "illegal character in path"
    parts = urlsplit(path)
    if parts.scheme or parts.netloc:
        return "path must not carry a host"
    decoded = unquote(parts.path)
    if "\\" in decoded or "\x00" in decoded or "//" in decoded:
        return "illegal character in path"
    # 比的是规范化、解过百分号的路径:/v1/../internal 和 /v1/%2e%2e/internal 都过不了
    normal = posixpath.normpath(decoded) + ("/" if decoded.endswith("/") else "")
    if normal != decoded:
        return "path is not normalised"
    if not any(decoded.startswith(p) for p in prefixes):
        return "path is outside the allowlist"
    return None


class Session:
    """一条手机连上来的连接,和在它的数据通道上跑着的请求。"""

    def __init__(self, service: "LinkService", sid: str):
        self.service = service
        self.sid = sid
        self.requests: dict[int, dict] = {}
        self.tasks: set[asyncio.Task] = set()
        self.t0 = time.monotonic()
        self.pc = RTCPeerConnection(service.rtc_config)
        self.pc.on("datachannel", self.on_datachannel)
        self.pc.on("connectionstatechange", self.on_state)

    def tag(self) -> str:
        return f"[{self.sid[:6]}]"

    def ms(self) -> int:
        return int((time.monotonic() - self.t0) * 1000)

    def spawn(self, coro) -> None:
        task = asyncio.ensure_future(coro)
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)

    async def on_state(self) -> None:
        state = self.pc.connectionState
        if state == "connected":
            log.info("%s 连上了(+%d ms),走的是 %s", self.tag(), self.ms(), selected_pair_label(self.pc))
        elif state in ("failed", "closed", "disconnected"):
            log.info("%s 连接结束:%s(+%d ms)", self.tag(), state, self.ms())
            await self.close()

    async def close(self) -> None:
        self.service.sessions.pop(self.sid, None)
        for t in list(self.tasks):
            t.cancel()
        await self.pc.close()

    def on_datachannel(self, channel: RTCDataChannel) -> None:
        if channel.label != P.LABEL:
            log.info("%s 不认识的数据通道 %r,关掉", self.tag(), channel.label[:40])
            channel.close()
            return
        channel.bufferedAmountLowThreshold = SEND_LOW_WATER
        drained = asyncio.Event()
        channel.on("bufferedamountlow", drained.set)

        async def send(data: bytes) -> None:
            if channel.bufferedAmount > SEND_HIGH_WATER:
                drained.clear()
                await drained.wait()
            channel.send(data)

        @channel.on("message")
        def on_message(message) -> None:
            try:
                mtype, rid, payload = P.parse(message)
            except ValueError:
                return
            self.dispatch(mtype, rid, payload, send)

    def dispatch(self, mtype: int, rid: int, payload: bytes, send) -> None:
        if mtype == P.REQ_HEAD:
            if len(self.requests) >= MAX_OPEN_REQUESTS:
                self.spawn(send(P.frame_json(P.RES_ERROR, rid, {"error": "too many open requests"})))
                return
            try:
                head = json.loads(payload)
            except ValueError:
                self.spawn(send(P.frame_json(P.RES_ERROR, rid, {"error": "bad request head"})))
                return
            self.requests[rid] = {"head": head if isinstance(head, dict) else {}, "body": bytearray(), "over": False}
        elif mtype == P.REQ_BODY and rid in self.requests:
            req = self.requests[rid]
            if len(req["body"]) + len(payload) > MAX_REQUEST_BODY:
                req["over"] = True
            else:
                req["body"] += payload
        elif mtype == P.REQ_END and rid in self.requests:
            self.spawn(self.forward(rid, self.requests.pop(rid), send))

    async def forward(self, rid: int, req: dict, send) -> None:
        head, body = req["head"], bytes(req["body"])
        method = str(head.get("method", "")).upper()
        path = str(head.get("path", ""))
        t0 = time.monotonic()

        async def refuse(status: int, reason: str) -> None:
            log.info("%s #%d 拒绝 %s %s -> %d %s", self.tag(), rid, method[:8], path[:80], status, reason)
            await send(P.frame_json(P.RES_HEAD, rid, {"status": status, "headers": {"content-type": "application/json"}}))
            await send(P.frame(P.RES_BODY, rid, json.dumps({"error": {"message": reason, "type": "aac-link"}}).encode()))
            await send(P.frame(P.RES_END, rid))

        if method not in ALLOWED_METHODS:
            return await refuse(405, "method not allowed")
        reason = check_path(path, self.service.settings.allow)
        if reason:
            return await refuse(403, reason)
        if req["over"]:
            return await refuse(413, "request body too large")
        raw_headers = head.get("headers") if isinstance(head.get("headers"), dict) else {}
        headers = {str(k): str(v) for k, v in raw_headers.items() if str(k).lower() in FORWARD_REQUEST_HEADERS}
        url = yarl.URL(self.service.settings.upstream + path, encoded=True)
        sent = 0
        try:
            async with self.service.http.request(method, url, data=body if body else None, headers=headers,
                                                 allow_redirects=False) as resp:
                out_headers = {k.lower(): v for k, v in resp.headers.items() if k.lower() in FORWARD_RESPONSE_HEADERS}
                await send(P.frame_json(P.RES_HEAD, rid, {"status": resp.status, "headers": out_headers}))
                async for data in resp.content.iter_any():  # 收到多少转多少(流式应答不会被攒着)
                    for piece in P.chunks(data):
                        await send(P.frame(P.RES_BODY, rid, piece))
                        sent += len(piece)
                await send(P.frame(P.RES_END, rid))
            # 日志里只有路径和大小,没有内容
            log.info("%s #%d %s %s -> %d,请求 %d 字节,应答 %d 字节,%d ms", self.tag(), rid, method, path[:80],
                     resp.status, len(body), sent, (time.monotonic() - t0) * 1000)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.info("%s #%d 上游出错:%s", self.tag(), rid, type(exc).__name__)
            try:
                await send(P.frame_json(P.RES_ERROR, rid, {"error": f"upstream: {type(exc).__name__}"}))
            except Exception:
                pass


class LinkService:
    def __init__(self, settings: LinkSettings):
        self.settings = settings
        self.pairing = Pairing(settings.secret)
        self.rtc_config = RTCConfiguration(iceServers=[RTCIceServer(urls=u) for u in settings.stun])
        self.sessions: dict[str, Session] = {}
        self.http: aiohttp.ClientSession
        self.stun_host = stun_host(settings.stun)
        self.lan_ip = lan_address()
        self.ready = asyncio.Event()   # 已经在碰头点上等着了(测试用)

    async def public_candidates(self, sdp: str) -> tuple[str, str]:
        """STUN 给不出这台电脑的公网地址时,从别处得到它,加进 answer(原因见 netutil.py)。"""
        s = self.settings
        if not self.lan_ip:
            return sdp, "找不到本机地址"
        why = None
        public_ip = None
        if s.public_name:
            public_ip, why = await resolve_ipv4(s.public_name), "配了公网域名"
        elif stun_reported_private(sdp) and self.stun_host:
            # STUN 报回来的是内网地址:它和我们在同一个路由器后面,它的域名解析出来的也就是我们的公网地址
            public_ip, why = await resolve_ipv4(self.stun_host), "STUN 服务器和这台电脑在同一个路由器后面"
        elif s.link_port:
            public_ip, why = public_ip_from_stun(sdp), "外面的 STUN 报回来的地址"
        if why is None:
            return sdp, "不需要"
        if not public_ip:
            return sdp, f"需要({why}),但没能得到公网地址"
        sdp, summary = advertise_public_address(sdp, self.lan_ip, public_ip, s.link_port)
        added = "、".join(f"端口 {port}({'转发的' if kind == 'forwarded' else '猜的'})" for port, kind in summary["added"]) or "无"
        return sdp, f"{why}:加了 {added};去掉 {summary['dropped']} 条内网的 STUN 应答"

    async def run(self) -> None:
        s = self.settings
        tune_gathering(s.ice_skip, s.gather_timeout)
        timeout = aiohttp.ClientTimeout(total=UPSTREAM_TIMEOUT_S, connect=10)
        async with aiohttp.ClientSession(timeout=timeout) as self.http:
            box = MailboxClient(s.mailbox, self.http)
            topic = self.pairing.offer_topic
            if s.link_port and self.lan_ip:
                pin_link_port(asyncio.get_running_loop(), self.lan_ip, s.link_port)
                log.info("ICE 用 UDP %d 端口(路由器要把它转发到这台电脑)", s.link_port)
            log.info("直连服务启动:请求转给 %s(只允许 %s),碰头点 %s,STUN %d 个", s.upstream, s.allow,
                     urlsplit(s.mailbox).hostname, len(s.stun))
            announced = False
            try:
                while True:
                    self.ready.set()
                    try:
                        # 刚启动(或刚连回来)时只等 1 秒:马上就能知道碰头点通不通,而不是 25 秒以后
                        blob = await box.get(topic, wait=25 if announced else 1)
                    except asyncio.CancelledError:
                        raise
                    except Exception as exc:
                        log.info("碰头点连不上(%s),3 秒后再试", type(exc).__name__)
                        announced = False
                        await asyncio.sleep(3)
                        continue
                    if not announced:
                        log.info("已经在碰头点上等着手机来连")
                        announced = True
                    if blob is not None:
                        asyncio.ensure_future(self.answer(box, topic, blob))
            finally:
                for session in list(self.sessions.values()):
                    await session.close()

    async def answer(self, box: MailboxClient, topic: str, blob: bytes) -> None:
        t0 = time.monotonic()
        try:
            offer = self.pairing.open("offer", topic, blob)
            sid = str(offer["sid"])
            bytes.fromhex(sid)
            offer_sdp = str(offer["sdp"])
        except (SealError, KeyError, ValueError) as exc:
            log.info("收到一封不能用的 offer:%s", exc)
            return
        if self.settings.link_port:
            # 一个转发的端口同一时间只能给一条连接用(aioice 不能让几条连接共用一个 UDP 端口)。
            # 所以新来的 offer 顶掉占着端口的那条:手机断网又回来时,马上又能用上转发的端口。
            for old in list(self.sessions.values()):
                log.info("%s 让位给新来的连接", old.tag())
                await old.close()
        while len(self.sessions) >= MAX_SESSIONS:
            oldest = min(self.sessions.values(), key=lambda x: x.t0)
            log.info("%s 连接太多,最老的这条让位", oldest.tag())
            await oldest.close()
        session = self.sessions[sid] = Session(self, sid)
        log.info("%s 收到 offer(时钟差 %.3f 秒,对方的候选地址:%s)", session.tag(), offer["skew_s"],
                 candidate_summary(offer_sdp))
        try:
            await session.pc.setRemoteDescription(RTCSessionDescription(sdp=offer_sdp, type="offer"))
            await session.pc.setLocalDescription(await session.pc.createAnswer())  # 这一步会把候选地址收齐
            sdp, public_note = await self.public_candidates(session.pc.localDescription.sdp)
            answer_topic = self.pairing.answer_topic(sid)
            await box.post(answer_topic, self.pairing.seal("answer", answer_topic, sid, sdp))
            log.info("%s answer 已放到碰头点(%d ms;自己的候选地址:%s;公网地址:%s)", session.tag(),
                     (time.monotonic() - t0) * 1000, candidate_summary(sdp), public_note)
        except Exception as exc:
            log.info("%s 没能回应:%s", session.tag(), type(exc).__name__)
            await session.close()
