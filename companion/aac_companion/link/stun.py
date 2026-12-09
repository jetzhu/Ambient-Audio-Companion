"""STUN:问一句"我的公网地址是什么",以及先问谁、后问谁。

打洞要靠 STUN 知道自己在路由器外面的地址。服务器分两档(jet 2026-12-08 定的):

- **公共的**(AAC_LINK_STUN_PUBLIC;不设就是 DEFAULT_PUBLIC 那几个):先用它们;
- **自己的**(AAC_LINK_STUN_OWN):公共的一个都问不到时才用。

做法(手机端是同一套,见 Stun.kt)。每次要建一条连接之前,自己先发一轮最简单的 STUN 请求(RFC 8489 的 Binding):

1. 同时问所有公共的,每个最多发 3 次(第 0 / 0.2 / 0.45 秒)。有一个答了就定下来:用公共的,不碰自己的;
2. 0.8 秒内一个都没答,再同样地问自己的。答了就用自己的,并且记住"公共的问不到",
   接下来 2 分钟里新的连接直接问自己的,不再每次白等那 0.8 秒;2 分钟后重新从公共的问起;
3. 自己的也没答:这一次不用 STUN(这个网络多半不让 UDP 出去)。
   如果第 2 步走的是记住的近路,这里会回头把公共的再问一遍才下结论。

为什么要自己先问一遍,而不是把几个地址都交给 WebRTC 的库:
- 电脑这头的库(aioice)只用**一个** STUN 服务器,它不应答时每一次回应都要白等到超时。所以得先挑出一个活的给它;
- 手机那头的库同时问所有给它的服务器,不分先后,做不到"公共的不行才用自己的"。

请求只有协议规定的 20 个字节(类型、长度、固定的魔数、随机的事务号),没有任何能认出这个软件或这个用户的东西。
STUN 服务器的运营者看得到的是:发请求的公网地址和时间。
"""
from __future__ import annotations

import asyncio
import ipaddress
import os
import socket
import struct
import time
from dataclasses import dataclass

# 不设 AAC_LINK_STUN_PUBLIC 时用的公共 STUN 服务器:三家不同的公司,都公开提供、不要账号。
# 2026-12-08 从家里的网络、另一个网络和一部手机的移动网络上都问得到。它们没有对谁承诺过一直开着,所以才有"自己的"那一档。
DEFAULT_PUBLIC = [
    "stun:stun.cloudflare.com:3478",
    "stun:stun.l.google.com:19302",
    "stun:global.stun.twilio.com:3478",
]
MAX_PUBLIC = 4          # 手机端的直连码里最多认这么多个(LinkCode.kt)
MAX_OWN = 2

SEND_AT_S = (0.0, 0.2, 0.45)        # 每个服务器在这几个时刻各发一次(UDP 会丢包)
WINDOW_S = 0.8                      # 一档最多等多久
PUBLIC_DOWN_MEMORY_S = 120.0        # 发现公共的问不到之后,多久之内直接问自己的

MAGIC_COOKIE = 0x2112A442
BINDING_REQUEST = 0x0001
BINDING_SUCCESS = 0x0101
ATTR_MAPPED_ADDRESS = 0x0001
ATTR_XOR_MAPPED_ADDRESS = 0x0020
_HEADER = struct.Struct("!HHI12s")


def binding_request(txid: bytes) -> bytes:
    """一个不带任何属性的 Binding 请求:20 个字节。"""
    if len(txid) != 12:
        raise ValueError("事务号要 12 个字节")
    return _HEADER.pack(BINDING_REQUEST, 0, MAGIC_COOKIE, txid)


def parse_binding_response(data: bytes, txid: bytes) -> tuple[str, int] | None:
    """是对 `txid` 那个请求的成功应答,就返回它报的(地址, 端口);别的一律 None。"""
    if len(data) < _HEADER.size:
        return None
    mtype, length, cookie, got = _HEADER.unpack_from(data)
    if mtype != BINDING_SUCCESS or cookie != MAGIC_COOKIE or got != txid or length % 4 or _HEADER.size + length > len(data):
        return None
    xored = plain = None
    pos, end = _HEADER.size, _HEADER.size + length
    while pos + 4 <= end:
        atype, alen = struct.unpack_from("!HH", data, pos)
        value = data[pos + 4:pos + 4 + alen]
        if pos + 4 + alen > end:
            return None
        if atype == ATTR_XOR_MAPPED_ADDRESS and xored is None:
            xored = _address(value, txid, True)
        elif atype == ATTR_MAPPED_ADDRESS and plain is None:
            plain = _address(value, txid, False)
        pos += 4 + alen + (-alen % 4)
    return xored or plain


def _address(value: bytes, txid: bytes, xored: bool) -> tuple[str, int] | None:
    if len(value) < 4:
        return None
    family, port, raw = value[1], struct.unpack_from("!H", value, 2)[0], value[4:]
    if (family, len(raw)) not in ((1, 4), (2, 16)):
        return None
    if xored:
        port ^= MAGIC_COOKIE >> 16
        raw = bytes(a ^ b for a, b in zip(raw, struct.pack("!I", MAGIC_COOKIE) + txid))
    return str(ipaddress.ip_address(raw)), port


def parse_url(url: str) -> tuple[str, int] | None:
    """'stun:主机[:端口]' → (主机, 端口),端口不写就是 3478,IPv6 地址写在方括号里。别的写法(stuns:、turn:…)返回 None。"""
    if not url[:5].lower() == "stun:":
        return None
    rest = url[5:]
    if rest.startswith("["):
        host, closed, tail = rest[1:].partition("]")
        if not closed or (tail and not tail.startswith(":")):
            return None
        port_text = tail[1:]
    else:
        host, _, port_text = rest.partition(":")
    if not host or any(not (c.isalnum() or c in ".-:") for c in host):
        return None
    if not port_text:
        return host, 3478
    if not port_text.isdigit() or not 0 < int(port_text) < 65536:
        return None
    return host, int(port_text)


def host_of(url: str | None) -> str | None:
    parsed = parse_url(url) if url else None
    return parsed[0] if parsed else None


@dataclass(frozen=True)
class Answer:
    rtt_ms: float           # 从第一次发出到收到应答
    address: str            # 它报回来的"你的地址"
    port: int


async def ask(urls: list[str], window: float = WINDOW_S, wait_all: bool = False) -> dict[str, Answer]:
    """同时问 `urls` 里的每一个 STUN 服务器(只用 IPv4:aioice 向 STUN 问的也只是 IPv4)。

    返回 {答了的 url: Answer}。默认有一个答了就返回;wait_all=True 时等满 `window`,看全部。
    域名解析不出来、发不出去、没有应答,都只是"没答",不抛异常。
    """
    loop = asyncio.get_running_loop()
    targets = [(url, parsed) for url, parsed in ((u, parse_url(u)) for u in dict.fromkeys(urls)) if parsed]
    if not targets:
        return {}
    answers: dict[str, Answer] = {}
    waiting: dict[bytes, tuple[str, float]] = {}       # 事务号 → (url, 第一次发出的时刻)
    first = loop.create_future()

    class Listener(asyncio.DatagramProtocol):
        def datagram_received(self, data: bytes, addr) -> None:
            entry = waiting.get(bytes(data[8:20]))
            if entry is None or entry[0] in answers:
                return
            mapped = parse_binding_response(data, bytes(data[8:20]))
            if mapped is None:
                return
            answers[entry[0]] = Answer((loop.time() - entry[1]) * 1000, mapped[0], mapped[1])
            if not first.done():
                first.set_result(None)

        def error_received(self, exc) -> None:      # 对方回了"端口不可达"之类:当作没答
            pass

    # 明确绑到 0.0.0.0:Windows 上没绑过的套接字收不了包
    transport, _ = await loop.create_datagram_endpoint(Listener, local_addr=("0.0.0.0", 0), family=socket.AF_INET)

    async def one(url: str, host: str, port: int) -> None:
        try:
            infos = await loop.getaddrinfo(host, port, family=socket.AF_INET, type=socket.SOCK_DGRAM)
        except OSError:
            return
        if not infos:
            return
        txid, start = os.urandom(12), loop.time()
        waiting[txid] = (url, start)
        for at in SEND_AT_S:
            if start + at > loop.time():
                await asyncio.sleep(start + at - loop.time())
            if url in answers:
                return
            try:
                transport.sendto(binding_request(txid), infos[0][4])   # 重发用同一个事务号
            except OSError:
                return

    tasks = [asyncio.ensure_future(one(url, *parsed)) for url, parsed in targets]
    try:
        if wait_all:
            await asyncio.sleep(window)
        else:
            try:
                await asyncio.wait_for(first, window)
            except asyncio.TimeoutError:
                pass
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        transport.close()
    return dict(answers)


@dataclass(frozen=True)
class Choice:
    url: str | None                 # 这一条连接用哪个 STUN 服务器;None = 不用
    tier: str                       # "public" / "own" / "none"(配了,但都问不到)/ "off"(一个都没配)
    waited_ms: int                  # 挑的过程花了多久
    skipped_public: bool = False    # 这一次没问公共的:不久前刚问过,没有应答

    def describe(self) -> str:
        """给日志看的一句话。公共服务器写名字;自己的那台不写(它的名字不进日志)。"""
        if self.tier == "public":
            return f"公共的({host_of(self.url)},问了 {self.waited_ms} ms)"
        if self.tier == "own":
            why = "不久前公共的没有应答,这次没再问" if self.skipped_public else "公共的都没有应答"
            return f"自己的({why},共 {self.waited_ms} ms)"
        if self.tier == "none":
            return f"都没有应答,这一次不用 STUN(问了 {self.waited_ms} ms)"
        return "没有配"


class StunChooser:
    """按上面的规则给一条新连接挑 STUN 服务器。`ask` 和 `now` 可以换掉,测试时不用真的等。"""

    def __init__(self, public: list[str], own: list[str], *, ask=ask, now=time.monotonic,
                 memory_s: float = PUBLIC_DOWN_MEMORY_S):
        self.public = [u for u in dict.fromkeys(public) if parse_url(u)]
        self.own = [u for u in dict.fromkeys(own) if parse_url(u) and u not in self.public]
        self._ask, self._now, self._memory_s = ask, now, memory_s
        self._public_down_at: float | None = None

    async def _fastest(self, urls: list[str]) -> str | None:
        answers = await self._ask(urls)
        return min(answers, key=lambda u: answers[u].rtt_ms) if answers else None

    async def choose(self) -> Choice:
        t0 = self._now()

        def done(url: str | None, tier: str, skipped: bool = False) -> Choice:
            return Choice(url, tier, int((self._now() - t0) * 1000), skipped)

        if not self.public and not self.own:
            return done(None, "off")
        # 记着"公共的问不到"而且还有自己的可用:先走近路
        shortcut = bool(self.public and self.own and self._public_down_at is not None
                        and self._now() - self._public_down_at < self._memory_s)
        if self.public and not shortcut:
            url = await self._fastest(self.public)
            if url:
                self._public_down_at = None
                return done(url, "public")
        if self.own:
            url = await self._fastest(self.own)
            if url:
                if not shortcut and self.public:
                    self._public_down_at = self._now()      # 从发现的那一刻记起;走近路时不续期
                return done(url, "own", skipped=shortcut)
            if shortcut:                                    # 近路没走通:把公共的再问一遍才下结论
                self._public_down_at = None
                url = await self._fastest(self.public)
                if url:
                    return done(url, "public")
        self._public_down_at = None
        return done(None, "none")
