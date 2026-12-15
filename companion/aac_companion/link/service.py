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
from .netutil import (MailboxClient, MailboxRefused, advertise_public_address, candidate_summary, dtls_library,
                      key_exchange, lan_address, pin_link_port, public_ip_from_stun, resolve_ipv4,
                      selected_pair_label, stun_reported_private, tune_gathering)
from .relay import MAX_WS_MESSAGE, accept, invite_headers, relay_url
from .sealing import Pairing, SealError, new_secret
from .stun import DEFAULT_PUBLIC, MAX_OWN, MAX_PUBLIC, Choice, StunChooser, host_of, parse_url

log = logging.getLogger("aac.link")

ALLOWED_METHODS = {"GET", "POST"}
FORWARD_REQUEST_HEADERS = {"authorization", "content-type", "accept"}
# 转给前门时加上的两个头(server.py):手机带来的同名头一律去掉,只有这里填的算数
LINK_AUTH_HEADER = "x-aac-link-auth"
LINK_DEVICE_HEADER = "x-aac-device"
REGISTRY_POLL_S = 2.0               # 多久看一次成员和设备名单变没变(作废一台设备几秒内生效)
FORWARD_RESPONSE_HEADERS = {"content-type"}
MAX_REQUEST_BODY = 2 * 1024 * 1024
MAX_OPEN_REQUESTS = 8
MAX_SESSIONS = 8                    # 同时最多几条连接;再来新的,最老的那条让位
RELAY_LISTENERS = 2                 # 在中继上同时等着的连接数(一条被手机接走以后,马上补一条)
MAX_RELAY_SESSIONS = 4              # 同时最多几条走中继的连接
RELAY_IDLE_S = 150                  # 中继通道上这么久没有消息就关(碰头点那边 120 秒也会断)
SEND_HIGH_WATER = 1024 * 1024       # 发送缓冲里积到这么多就先停一停
SEND_LOW_WATER = 256 * 1024
UPSTREAM_TIMEOUT_S = 330            # 模型出一段回答可能要几分钟;手机那边等 300 秒

# Tailscale 的地址段:直连就是为了不靠 Tailscale,而且从这些地址问 STUN 问不到,会拖慢每一次应答
DEFAULT_ICE_SKIP = "100.64.0.0/10,fd7a:115c:a1e0::/48"


@dataclass(frozen=True)
class LinkSettings:
    mailbox: str                    # 碰头点地址
    secret: str | None              # 升级前整台电脑共用的配对密钥(没有成员名单时才用;有名单时每台设备一把,见 household.py)
    upstream: str                   # 请求直接转给谁(本机的模型服务)。设了前门就不用它
    frontdoor: str | None = None    # 前门(companion)地址,如 https://127.0.0.1:8765。设了就转给前门,由前门认人、再转给模型
    frontdoor_fp: str | None = None # 前门证书的 SHA-256 指纹(hex);连前门时钉住它
    stun_public: list[str] = field(default_factory=list)   # 先用的 STUN 服务器(公共的)
    stun_own: list[str] = field(default_factory=list)      # 公共的一个都问不到时才用的(自己的)
    allow: list[str] = field(default_factory=lambda: ["/v1/"])
    link_port: int | None = None    # 路由器转发到这台电脑的 UDP 端口(没有就不填)
    public_name: str | None = None  # 这台电脑的公网域名(没有就不填)
    ice_skip: list[str] = field(default_factory=lambda: DEFAULT_ICE_SKIP.split(","))
    gather_timeout: float = 2.0
    invite: str | None = None       # 碰头点的邀请码(碰头点的主人发的);有它才能用中继

    def link_code(self) -> str:
        if not self.secret:
            raise ValueError("没有共用的配对密钥")
        return linkcode.make(self.mailbox, self.secret, self.stun_public, self.invite, self.stun_own)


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
    stun_public, stun_own = load_stun(env)
    frontdoor = (env.get("AAC_LINK_FRONTDOOR") or "").strip().rstrip("/") or None
    frontdoor_fp = None
    if frontdoor:
        if not frontdoor.startswith("https://"):
            raise ValueError("AAC_LINK_FRONTDOOR 要以 https:// 开头(前门只开 HTTPS)")
        frontdoor_fp = cert_fingerprint(data_dir)
        if frontdoor_fp is None:
            raise ValueError("找不到前门的证书(data/cert.pem):先启动一次前门(python -m aac_companion)")
    secret_path = data_dir / "link_secret.txt"
    return LinkSettings(
        mailbox=mailbox,
        secret=secret_path.read_text().strip() if secret_path.exists() else None,
        upstream=(env.get("AAC_LINK_UPSTREAM") or "http://127.0.0.1:11434").strip().rstrip("/"),
        frontdoor=frontdoor,
        frontdoor_fp=frontdoor_fp,
        stun_public=stun_public,
        stun_own=stun_own,
        link_port=int(port) if port else None,
        public_name=(env.get("AAC_LINK_PUBLIC_NAME") or "").strip() or None,
        ice_skip=[s.strip() for s in env.get("AAC_LINK_ICE_SKIP", DEFAULT_ICE_SKIP).split(",") if s.strip()],
        gather_timeout=float(env.get("AAC_LINK_GATHER_TIMEOUT") or 2.0),
        invite=load_invite(data_dir, env),
    )


def cert_fingerprint(data_dir: Path) -> str | None:
    """前门的自签证书(data/cert.pem)的 SHA-256 指纹;没有返回 None。"""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes
    path = data_dir / "cert.pem"
    if not path.exists():
        return None
    return x509.load_pem_x509_certificate(path.read_bytes()).fingerprint(hashes.SHA256()).hex()


def load_stun(env=os.environ) -> tuple[list[str], list[str]]:
    """两档 STUN 服务器:(公共的, 自己的)。怎么用见 stun.py。

    - AAC_LINK_STUN_PUBLIC:不设 = 内置的那几个公共服务器;设成 none = 不用公共的;否则是逗号分隔的列表。
    - AAC_LINK_STUN_OWN:自己的,公共的一个都问不到时才用。不设 = 没有。
    - AAC_LINK_STUN 是改名之前的写法,那时填的是自己的服务器:现在当作 AAC_LINK_STUN_OWN。
    """
    def urls(name: str, text: str, limit: int) -> list[str]:
        found = list(dict.fromkeys(s.strip() for s in text.split(",") if s.strip()))
        for url in found:
            if parse_url(url) is None:
                raise ValueError(f"{name} 里的 {url!r} 不是 stun:主机:端口")
        if len(found) > limit:
            raise ValueError(f"{name} 最多 {limit} 个(手机端只认这么多)")
        return found

    raw = env.get("AAC_LINK_STUN_PUBLIC")
    if raw is None:
        public = list(DEFAULT_PUBLIC)
    elif raw.strip().lower() in ("", "none", "off"):
        public = []
    else:
        public = urls("AAC_LINK_STUN_PUBLIC", raw, MAX_PUBLIC)
    own_name = "AAC_LINK_STUN_OWN" if (env.get("AAC_LINK_STUN_OWN") or "").strip() else "AAC_LINK_STUN"
    own = [u for u in urls(own_name, env.get(own_name) or "", MAX_OWN) if u not in public]
    if own and own_name == "AAC_LINK_STUN":
        log.warning("AAC_LINK_STUN 是旧名字:里面的服务器现在当作\"自己的\"(AAC_LINK_STUN_OWN),"
                    "公共的都问不到时才用。把这个变量改名就不再提示")
    return public, own


def load_invite(data_dir: Path, env=os.environ) -> str | None:
    """碰头点的邀请码:环境变量 AAC_LINK_INVITE,或者 data/link_invite.txt 里的那一行。没有就是 None。"""
    invite = (env.get("AAC_LINK_INVITE") or "").strip()
    if not invite:
        path = data_dir / "link_invite.txt"
        if path.exists():
            invite = path.read_text().strip()
    return invite or None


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


class Forwarder:
    """一部手机发来的请求,不管它走的是哪条路(打洞直连的数据通道,或者中继通道):收齐、检查、转给上游、把应答送回去。"""

    def __init__(self, service: "LinkService", sid: str, link: "DeviceLink"):
        self.service = service
        self.sid = sid
        self.link = link            # 这条连接是用哪台设备的钥匙通过验证的
        self.requests: dict[int, dict] = {}
        self.tasks: set[asyncio.Task] = set()
        self.running: dict[int, asyncio.Task] = {}   # 正在转给上游的请求(按 rid),手机发 REQ_CANCEL 时取消
        self.t0 = time.monotonic()

    def tag(self) -> str:
        return f"[{self.sid[:6]} {self.link.device_id[:6]}]"

    def ms(self) -> int:
        return int((time.monotonic() - self.t0) * 1000)

    def spawn(self, coro) -> asyncio.Task:
        task = asyncio.ensure_future(coro)
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)
        return task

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
            task = self.spawn(self.forward(rid, self.requests.pop(rid), send))
            self.running[rid] = task
            task.add_done_callback(lambda t, rid=rid: self.running.pop(rid, None) if self.running.get(rid) is t else None)
        elif mtype == P.REQ_CANCEL:
            # 手机不等了(时限到了、换了一档、对话重来了):停下,断开到上游的连接,模型服务据此不再生成。不回应答
            self.requests.pop(rid, None)
            task = self.running.pop(rid, None)
            if task is not None and not task.done():
                log.info("%s #%d 手机不等了,停下", self.tag(), rid)
                task.cancel()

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
        s = self.service.settings
        ssl = None
        if s.frontdoor:
            # 转给前门:"是谁"由这里按钥匙认出来的设备说了算,手机带来的 authorization 不往后传
            headers = {k: v for k, v in headers.items() if k.lower() != "authorization"}
            headers[LINK_AUTH_HEADER] = self.service.link_auth
            headers[LINK_DEVICE_HEADER] = self.link.device_id
            url = yarl.URL(s.frontdoor + path, encoded=True)
            ssl = aiohttp.Fingerprint(bytes.fromhex(s.frontdoor_fp)) if s.frontdoor_fp else False
        else:
            url = yarl.URL(s.upstream + path, encoded=True)
        sent = 0
        try:
            async with self.service.http.request(method, url, data=body if body else None, headers=headers,
                                                 allow_redirects=False, ssl=ssl) as resp:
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

class Session(Forwarder):
    """一条手机打洞连上来的连接,和在它的数据通道上跑着的请求。"""

    def __init__(self, service: "LinkService", sid: str, stun: Choice, link: "DeviceLink"):
        super().__init__(service, sid, link)
        self.stun = stun        # 这条连接问的是哪个 STUN、是哪一档
        # aioice 只用一个 STUN 服务器,所以给它的是挑好的那一个(stun.py)。
        # 不用 STUN 时也要给一个空列表:给 None 的话 aiortc 会自己去用它内置的默认服务器
        servers = [RTCIceServer(urls=stun.url)] if stun.url else []
        self.pc = RTCPeerConnection(RTCConfiguration(iceServers=servers))
        self.pc.on("datachannel", self.on_datachannel)
        self.pc.on("connectionstatechange", self.on_state)

    async def on_state(self) -> None:
        state = self.pc.connectionState
        if state == "connected":
            kex, hybrid = key_exchange(self.pc)
            log.info("%s 连上了(+%d ms),走的是 %s;密钥交换 %s%s", self.tag(), self.ms(), selected_pair_label(self.pc),
                     kex, "(抗量子混合)" if hybrid else "")
            if not hybrid:
                self.service.warn_classical(kex)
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


class RelaySession(Forwarder):
    """一部经中继连进来的手机。碰头点只是搬运;密钥协商和加解密在 relay.py。"""

    ws = None

    async def close(self) -> None:
        """设备作废时:断开这条中继连接(run 里的收消息循环随之结束,收尾在那边做)。"""
        for t in list(self.tasks):
            t.cancel()
        if self.ws is not None:
            await self.ws.close()

    async def run(self, ws, client_hello: bytes) -> None:
        service = self.service
        self.ws = ws
        service.relay_sessions.add(self)          # 握手中的也算一条,免得一堆半开的连接挤进来
        stream = None
        try:
            try:
                stream = await accept(ws, client_hello, self.link.pairing.relay_psk)
            except (SealError, asyncio.TimeoutError) as exc:
                log.info("%s 中继:握手没通过(%s),关掉", self.tag(), exc or type(exc).__name__)
                return
            log.info("%s 中继:连上了(密钥协商 +%d ms)。流量经碰头点转发,内容是端到端加密的", self.tag(), self.ms())
            while True:
                try:
                    message = await stream.recv(timeout=RELAY_IDLE_S)
                except asyncio.TimeoutError:
                    break
                if message is None:
                    break
                try:
                    mtype, rid, payload = P.parse(message)
                except ValueError:
                    continue
                self.dispatch(mtype, rid, payload, stream.send)
        except SealError as exc:
            log.info("%s 中继:断开(%s)", self.tag(), exc)
        finally:
            service.relay_sessions.discard(self)
            for t in list(self.tasks):
                t.cancel()
            await ws.close()
            if stream is not None:
                log.info("%s 中继:连接结束(+%d ms)", self.tag(), self.ms())


class DeviceLink:
    """一台设备在碰头点上的那一份:它的钥匙推出来的信箱名和密钥,和替它等着的任务。"""

    def __init__(self, device_id: str, name: str, key: str):
        self.device_id = device_id
        self.name = name
        self.key = key
        self.pairing = Pairing(key)
        self.tasks: list[asyncio.Task] = []


class LinkService:
    def __init__(self, settings: LinkSettings, registry=None):
        """registry:成员和设备名单(household.Registry)。给了就替名单上每台有钥匙的设备在碰头点上等着;
        没给(测试、升级前的用法)就只用 settings.secret 那一把。"""
        self.settings = settings
        self.registry = registry
        self.links: dict[str, DeviceLink] = {}
        self.link_auth = ""
        if settings.frontdoor:
            from ..server import load_or_create_link_auth
            from ..config import DATA_DIR
            self.link_auth = load_or_create_link_auth(registry.dir if registry is not None else DATA_DIR)
        self.stun_chooser = StunChooser(settings.stun_public, settings.stun_own)
        self.sessions: dict[str, Session] = {}
        self.relay_sessions: set[RelaySession] = set()
        self.relay_count = 0
        self.relay_ready = asyncio.Event()   # 至少有一条连接在中继上等着了(测试用)
        self.http: aiohttp.ClientSession
        self.lan_ip = lan_address()
        self.ready = asyncio.Event()   # 已经在碰头点上等着了(测试用)
        self.warned_classical = False

    def warn_classical(self, kex: str) -> None:
        """打洞连上了,但密钥交换不是抗量子混合的:说一次原因(每条连接自己的那行日志里一直有协商结果)。"""
        if self.warned_classical:
            return
        self.warned_classical = True
        library, capable = dtls_library()
        why = ("手机上的 App 是旧版本(没有打开混合密钥交换)" if capable
               else f"这台电脑的 {library} 太旧,要 4.1 以上(pip install -U cryptography pyopenssl)")
        log.warning("这条直连的密钥交换是经典的(%s):%s。连接照常能用、内容照常加密,"
                    "只是挡不住\"先把流量录下来,以后有了量子计算机再解开\"", kex, why)

    async def public_candidates(self, sdp: str, stun_url: str | None = None) -> tuple[str, str]:
        """STUN 给不出这台电脑的公网地址时,从别处得到它,加进 answer(原因见 netutil.py)。stun_url:这条连接问的是哪个 STUN。"""
        s = self.settings
        stun_host = host_of(stun_url)
        if not self.lan_ip:
            return sdp, "找不到本机地址"
        why = None
        public_ip = None
        if s.public_name:
            public_ip, why = await resolve_ipv4(s.public_name), "配了公网域名"
        elif stun_reported_private(sdp) and stun_host:
            # STUN 报回来的是内网地址:它和我们在同一个路由器后面,它的域名解析出来的也就是我们的公网地址
            public_ip, why = await resolve_ipv4(stun_host), "STUN 服务器和这台电脑在同一个路由器后面"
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
            box = MailboxClient(s.mailbox, self.http, s.invite)
            if s.link_port and self.lan_ip:
                pin_link_port(asyncio.get_running_loop(), self.lan_ip, s.link_port)
                log.info("ICE 用 UDP %d 端口(路由器要把它转发到这台电脑)", s.link_port)
            target = f"前门 {s.frontdoor}(由前门认人,再转给模型)" if s.frontdoor else f"{s.upstream}(直接给模型,前面没有前门)"
            log.info("直连服务启动:请求转给 %s(只允许 %s),碰头点 %s", target, s.allow, urlsplit(s.mailbox).hostname)
            if s.stun_public or s.stun_own:
                log.info("STUN:公共的 %d 个(先用),自己的 %d 个(公共的一个都问不到时才用);每条连接建之前先问一遍",
                         len(self.stun_chooser.public), len(self.stun_chooser.own))
            else:
                log.info("STUN:没有配。只有手机和这台电脑在同一个网络里,或者这边做了端口转发,才打得通")
            library, capable = dtls_library()
            if capable:
                log.info("打洞直连的密钥交换:%s,支持抗量子混合(X25519MLKEM768);手机端也支持时就用它", library)
            else:
                log.warning("打洞直连的密钥交换:%s 太旧,做不了抗量子混合(要 4.1 以上:pip install -U cryptography pyopenssl);"
                            "连接照常能用,用的是经典的密钥交换", library)
            if not s.invite:
                log.info("没有配邀请码(AAC_LINK_INVITE):只有打洞这一条路,打不通时没有中继可用")
            try:
                while True:
                    self.reconcile(box)
                    await asyncio.sleep(REGISTRY_POLL_S)
            finally:
                for link in list(self.links.values()):
                    await self.drop(link)

    def wanted(self) -> dict[str, tuple[str, str]]:
        """现在该替哪些设备等着:设备 id → (名字, 钥匙)。"""
        if self.registry is not None:
            return {d.id: (d.name, d.key) for d in self.registry.link_devices()}
        if self.settings.secret:
            from ..household import device_id_of
            return {device_id_of(self.settings.secret): ("直连码", self.settings.secret)}
        return {}

    def reconcile(self, box: MailboxClient) -> None:
        """名单上新加的设备开始等;作废的、去掉的马上停,它正连着的也断开。"""
        want = self.wanted()
        for dev_id, link in list(self.links.items()):
            if dev_id not in want or want[dev_id][1] != link.key:
                log.info("设备 %s(%s)作废了或者换了钥匙:不再等它,它正连着的断开", dev_id[:6], link.name)
                asyncio.ensure_future(self.drop(link))
        per_device = RELAY_LISTENERS if len(want) <= 4 else 1   # 碰头点每个邀请码最多 8 条等着的中继连接
        for dev_id, (name, key) in want.items():
            if dev_id in self.links:
                continue
            link = self.links[dev_id] = DeviceLink(dev_id, name, key)
            link.tasks.append(asyncio.ensure_future(self.offer_loop(box, link)))
            if self.settings.invite:
                link.tasks += [asyncio.ensure_future(self.relay_listen(link, n)) for n in range(per_device)]
            log.info("在碰头点上替设备 %s(%s)等着", dev_id[:6], name)

    async def drop(self, link: DeviceLink) -> None:
        self.links.pop(link.device_id, None)
        for t in link.tasks:
            t.cancel()
        for session in [x for x in self.sessions.values() if x.link is link]:
            await session.close()
        for session in [x for x in self.relay_sessions if x.link is link]:
            await session.close()

    async def offer_loop(self, box: MailboxClient, link: DeviceLink) -> None:
        topic = link.pairing.offer_topic
        announced = False
        while True:
            self.ready.set()
            try:
                # 刚启动(或刚连回来)时只等 1 秒:马上就能知道碰头点通不通,而不是 25 秒以后
                blob = await box.get(topic, wait=25 if announced else 1)
            except asyncio.CancelledError:
                raise
            except MailboxRefused as exc:
                why = "邀请码无效或已被作废(AAC_LINK_INVITE)" if exc.status == 401 else f"状态 {exc.status}"
                log.info("碰头点不让进:%s,30 秒后再试", why)
                announced = False
                await asyncio.sleep(30)
                continue
            except Exception as exc:
                log.info("碰头点连不上(%s),3 秒后再试", type(exc).__name__)
                announced = False
                await asyncio.sleep(3)
                continue
            if not announced:
                log.info("已经在碰头点上等着设备 %s 来连", link.device_id[:6])
                announced = True
            if blob is not None:
                asyncio.ensure_future(self.answer(box, link, topic, blob))

    async def relay_listen(self, link: DeviceLink, n: int) -> None:
        """中继这条路:保持一条 WebSocket 在碰头点的中继上等着;有手机被接过来就服务它,同时换一条新的继续等。只往外连。"""
        s = self.settings
        url = relay_url(s.mailbox, link.pairing.relay_topic, "listen")
        announced = False
        while True:
            try:
                ws = await self.http.ws_connect(url, headers=invite_headers(s.invite), max_msg_size=MAX_WS_MESSAGE,
                                                heartbeat=20, timeout=aiohttp.ClientWSTimeout(ws_close=5))
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                status = getattr(exc, "status", None)
                if status == 401:
                    why, pause = "邀请码无效或已被作废(AAC_LINK_INVITE)", 60
                elif status == 404:
                    why, pause = "这个碰头点没有开中继", 300
                elif status in (429, 503):
                    why, pause = "中继那边名额满了", 30
                else:
                    why, pause = (f"状态 {status}" if status else type(exc).__name__), 5
                if announced or n == 0:
                    log.info("中继连不上:%s,%d 秒后再试", why, pause)
                announced = False
                self.relay_ready.clear()
                await asyncio.sleep(pause)
                continue
            if not announced:
                if n == 0:
                    log.info("已经在中继上等着(打洞打不通的手机会从这里进来)")
                announced = True
            self.relay_ready.set()
            try:
                msg = await ws.receive()          # 一直等到有手机被接过来、发来 HELLO
            except asyncio.CancelledError:
                await ws.close()
                raise
            if msg.type != aiohttp.WSMsgType.BINARY:
                await ws.close()                  # 碰头点重启、或者这条连接断了:过一会儿重新去等
                await asyncio.sleep(1)
                continue
            if len(self.relay_sessions) >= MAX_RELAY_SESSIONS:
                log.info("中继:连接太多,这一条不接")
                await ws.close()
                continue
            self.relay_count += 1
            session = RelaySession(self, f"r{self.relay_count:05d}", link)
            asyncio.ensure_future(session.run(ws, msg.data))

    async def answer(self, box: MailboxClient, link: DeviceLink, topic: str, blob: bytes) -> None:
        t0 = time.monotonic()
        try:
            offer = link.pairing.open("offer", topic, blob)
            sid = str(offer["sid"])
            bytes.fromhex(sid)
            offer_sdp = str(offer["sdp"])
        except (SealError, KeyError, ValueError) as exc:
            log.info("收到一封不能用的 offer:%s", exc)
            return
        stun = await self.stun_chooser.choose()  # 先挑好这条连接问哪个 STUN(公共的问不到才用自己的)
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
        session = self.sessions[sid] = Session(self, sid, stun, link)
        log.info("%s 收到 offer(时钟差 %.3f 秒,对方的候选地址:%s)", session.tag(), offer["skew_s"],
                 candidate_summary(offer_sdp))
        try:
            await session.pc.setRemoteDescription(RTCSessionDescription(sdp=offer_sdp, type="offer"))
            await session.pc.setLocalDescription(await session.pc.createAnswer())  # 这一步会把候选地址收齐
            sdp, public_note = await self.public_candidates(session.pc.localDescription.sdp, stun.url)
            answer_topic = link.pairing.answer_topic(sid)
            await box.post(answer_topic, link.pairing.seal("answer", answer_topic, sid, sdp))
            log.info("%s answer 已放到碰头点(%d ms;STUN:%s;自己的候选地址:%s;公网地址:%s)", session.tag(),
                     (time.monotonic() - t0) * 1000, stun.describe(), candidate_summary(sdp), public_note)
        except Exception as exc:
            log.info("%s 没能回应:%s", session.tag(), type(exc).__name__)
            await session.close()
