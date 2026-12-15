"""直连(aac_companion/link)的测试:不出本机,不需要真的碰头点 / STUN / 模型服务。

1. 封信、直连码、路径检查、公网地址这些纯逻辑。封信用的样本和手机端单元测试(LinkProtocolTest.kt)是同一组:
   两边任何一边改了格式,有一边的测试就会失败。
2. 整条链路:一个假的碰头点 + 一个假的模型服务 + 直连服务 + 一个扮手机的客户端(aiortc),都在本机回环上,
   真的建一条 WebRTC 数据通道,发一个 chat 请求,看应答。

跑法:
    cd companion
    .venv/bin/python -m tests.link_test
"""
from __future__ import annotations

import asyncio
import json
import io
import os
import contextlib
import socket
import struct
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

try:
    from aiohttp import web
    from aiortc import RTCConfiguration, RTCPeerConnection, RTCSessionDescription
except ImportError as exc:  # 没装直连的依赖:说清楚,不算失败
    print(f"跳过直连测试:没有装 {exc.name}(pip install -r requirements.txt)")
    sys.exit(0)

from aac_companion.link import dcproto as P
from aac_companion.link import linkcode
from aac_companion.link import qr
from aac_companion.link import relay
from aac_companion.link import stun as S
from aac_companion.link.netutil import (advertise_public_address, candidate_summary, dtls_library, key_exchange,
                                        stun_reported_private)
from aac_companion.link.relay import RelayCipher
from aac_companion.link.sealing import Pairing, SealError
from aac_companion.link.service import (LinkService, LinkSettings, check_path, load_or_create_secret, load_settings,
                                        load_stun)

# 固定的测试密钥(字节 0..31),不是任何真实配对的密钥
SECRET = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
OFFER_TOPIC = "86fa1aa7f1d909956680a1b492650d8cf8428ba5"
SID = "00112233445566778899aabbccddeeff"
ANSWER_TOPIC = "869aeed6abb72fe7d00b7751087badab08b6c77b"
TS = 1796700000.0
ANSWER_BLOB = bytes.fromhex(
    "01013c6ba228e8ba9793daaeb9e9c49e12db32e313fa76c04621144f7c45bf5dd2e236ba77a1c83784bcc5a375678f8916b4f4"
    "1207827775a9bde5022c323691b4a9ae782ae39838bc009205ab7922df8a072503e421b2d63e26896ee5924251561d80dd8f"
    "a82a9b99ed85b87bc9f720399490b1054079d2190111fd770c54902a260b70d71e8111a1ceb44aa3a7fe97ad81490515904f"
    "9ace97dc8a30186b2d4f71dcbd5b3b85818dba920816791006974046a8"
)
TOKEN = "test-token"
INVITE = "aacinv1." + "T" * 24          # 测试用的邀请码,不是真的

# 带两档 STUN 的直连码(上面那个测试密钥和邀请码):手机端 LinkProtocolTest.kt 里是同一串
LINK_CODE_TWO_TIERS = (
    "aaclink1.eyJtIjoiaHR0cHM6Ly9leGFtcGxlLm9yZy9hYWMtbWFpbGJveCIsInMiOiJBQUVDQXdRRkJnY0lDUW9MREEwT0R4QVJFaE1VRlJZW"
    "EdCa2FHeHdkSGg4IiwidCI6WyJzdHVuOmEuZXhhbXBsZTozNDc4Il0sImkiOiJhYWNpbnYxLlRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUVCIsImY"
    "iOlsic3R1bjpleGFtcGxlLm9yZzozNDc4Il19")

# STUN 的样本(RFC 5769 的事务号和地址):手机端 StunTest.kt 里是同一组
STUN_TXID = bytes.fromhex("b7e7a701bc34d686fa87dfae")
STUN_REQUEST = bytes.fromhex("000100002112a442b7e7a701bc34d686fa87dfae")
STUN_V4 = bytes.fromhex("0101000c2112a442b7e7a701bc34d686fa87dfae002000080001a147e112a643")
STUN_V6 = bytes.fromhex("010100182112a442b7e7a701bc34d686fa87dfae002000140002a1470113a9faa5d3f179bc25f4b5bed2b9d9")
STUN_PLAIN = bytes.fromhex("010100182112a442b7e7a701bc34d686fa87dfae8022000561626364650000000001000800018055c0000201")
STUN_BOTH = bytes.fromhex("010100182112a442b7e7a701bc34d686fa87dfae00010008000100017f000001002000080001a147e112a643")

# 中继通道的样本:上面那个测试密钥,两边的临时私钥固定为 0x11…11(手机)和 0x22…22(电脑),nonce 固定。
# 手机端的单元测试(RelayCipherTest.kt)用的是同一组。
RELAY_TOPIC = "ba54ee78e1c0948368df5d2a1ec17cd0c4cdd598"
RELAY_PSK = "b6c76c1304463a1a3710682b848f070501933b7c067ea2a999741d60693fd4ff"
PRIV_C, PRIV_S = int("11" * 32, 16), int("22" * 32, 16)
NONCE_C, NONCE_S = bytes(range(0xC0, 0xD0)), bytes(range(0xD0, 0xE0))
HELLO_C = bytes.fromhex(
    "01c0c1c2c3c4c5c6c7c8c9cacbcccdcecf040217e617f0b6443928278f96999e69a23a4f2c152bdf6d6cdf66e5b80282d4ed"
    "194a7debcb97712d2dda3ca85aa8765a56f45fc758599652f2897c65306e5794")
HELLO_S = bytes.fromhex(
    "01d0d1d2d3d4d5d6d7d8d9dadbdcdddedf04d65a93977caa3d1b081852ff57a79e465f1660577304baead505dd3a48589cf3"
    "50185e895372df6221ea3a137557e473fddb6755f05bd507c3c533fce9c91285")
K_C2S = "bb2915b2814478e948a708df2769c498ef4ee78edd6d93d86299775fcc82c6e8"
K_S2C = "91c5494cbaf73aed1951b92fce147765de3d74430938451e8465f49237d7ff52"
OK_S = bytes.fromhex("8a437384a67e766da52242077decc296d86b")       # 电脑 -> 手机的第 0 条:"ok"
OK_C = bytes.fromhex("127d40094b4d1a8ef41e50f68d32c9d3e734")       # 手机 -> 电脑的第 0 条:"ok"
C_MSG1 = bytes.fromhex("0267ea7fa979be5d28a5c50156fb1db9ea14db96f2e433")   # 手机 -> 电脑的第 1 条:"frame-2"

passed = 0


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        raise AssertionError(what)
    passed += 1
    print(f"  ok  {what}")


def raises(fn, exc=SealError) -> bool:
    try:
        fn()
    except exc:
        return True
    return False


def test_pure() -> None:
    print("封信")
    p = Pairing(SECRET, now=lambda: TS + 0.5)
    check("信箱名和手机端一致", p.offer_topic == OFFER_TOPIC and p.answer_topic(SID) == ANSWER_TOPIC)
    opened = p.open("answer", ANSWER_TOPIC, ANSWER_BLOB, expect_sid=SID)
    check("样本打得开", opened["sid"] == SID and "192.0.2.7 3480 typ host" in opened["sdp"])
    check("同一封信第二次不收(重放)", raises(lambda: p.open("answer", ANSWER_TOPIC, ANSWER_BLOB, expect_sid=SID)))
    check("过期的不收", raises(lambda: Pairing(SECRET, now=lambda: TS + 121).open("answer", ANSWER_TOPIC, ANSWER_BLOB)))
    check("放错信箱的不收", raises(lambda: Pairing(SECRET, now=lambda: TS).open("answer", OFFER_TOPIC, ANSWER_BLOB)))
    check("别的连接的回信不收", raises(lambda: Pairing(SECRET, now=lambda: TS).open("answer", ANSWER_TOPIC, ANSWER_BLOB, "ff" * 16)))
    flipped = bytearray(ANSWER_BLOB)
    flipped[-20] ^= 1
    check("被改过的不收", raises(lambda: Pairing(SECRET, now=lambda: TS).open("answer", ANSWER_TOPIC, bytes(flipped))))
    other = Pairing("BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc", now=lambda: TS)
    check("别人的密钥打不开", raises(lambda: other.open("answer", ANSWER_TOPIC, ANSWER_BLOB)))
    a, b = Pairing(SECRET), Pairing(SECRET)
    sid = a.new_sid()
    check("自己封的自己打得开", b.open("offer", b.offer_topic, a.seal("offer", a.offer_topic, sid, "v=0\r\n"))["sid"] == sid)

    print("中继通道的密钥协商")
    check("中继的信箱名和预共享密钥与手机端一致", p.relay_topic == RELAY_TOPIC and p.relay_psk.hex() == RELAY_PSK)

    def pair(psk_c: bytes = p.relay_psk, psk_s: bytes = p.relay_psk) -> tuple[RelayCipher, RelayCipher]:
        c = RelayCipher(psk_c, True, _private_value=PRIV_C, _nonce=NONCE_C)
        srv = RelayCipher(psk_s, False, _private_value=PRIV_S, _nonce=NONCE_S)
        c.complete(srv.hello)
        srv.complete(c.hello)
        return c, srv

    c, srv = pair()
    check("HELLO 和样本一致", c.hello == HELLO_C and srv.hello == HELLO_S)
    check("两边算出同一对密钥,和样本一致", c.keys == srv.keys == (bytes.fromhex(K_C2S), bytes.fromhex(K_S2C)))
    check("封出来的消息和样本一致", srv.seal(b"ok") == OK_S and c.seal(b"ok") == OK_C and c.seal(b"frame-2") == C_MSG1)
    check("对方打得开,顺序对", c.open(OK_S) == b"ok" and srv.open(OK_C) == b"ok" and srv.open(C_MSG1) == b"frame-2")
    c, srv = pair()
    check("自己发的消息弹回给自己:打不开(两个方向的密钥不同)", raises(lambda: c.open(c.seal(b"ok"))))
    c, srv = pair()
    check("跳过一条:打不开", raises(lambda: srv.open(C_MSG1)))
    c, srv = pair()
    srv.open(OK_C)
    check("同一条再来一次:打不开", raises(lambda: srv.open(OK_C)))
    c, srv = pair()
    bent = bytearray(OK_C)
    bent[0] ^= 1
    check("被改过的:打不开", raises(lambda: srv.open(bytes(bent))))
    c, srv = pair(psk_s=bytes(32))
    check("配对密钥不一样:对方的 ok 打不开", raises(lambda: c.open(srv.seal(b"ok"))) and c.keys != srv.keys)
    fresh = RelayCipher(p.relay_psk, True)
    check("HELLO 长度不对的不收", raises(lambda: fresh.complete(HELLO_S[:-1])))
    off_curve = HELLO_S[:-1] + bytes([HELLO_S[-1] ^ 1])
    check("HELLO 里的点不在曲线上的不收", raises(lambda: RelayCipher(p.relay_psk, True).complete(off_curve)))
    check("版本号不对的不收", raises(lambda: RelayCipher(p.relay_psk, True).complete(b"\x02" + HELLO_S[1:])))
    a, b = RelayCipher(p.relay_psk, True), RelayCipher(p.relay_psk, True)
    check("每次连接的临时密钥和 nonce 都是新的", a.hello != b.hello and a.hello[17:] != b.hello[17:])

    print("直连码")
    code = linkcode.make("https://example.org/aac-mailbox/", SECRET, ["stun:example.org:3478"])
    info = linkcode.parse(code)
    check("来回一致", info == {"m": "https://example.org/aac-mailbox", "s": SECRET, "t": ["stun:example.org:3478"], "f": []})
    two = linkcode.make("https://example.org/aac-mailbox", SECRET, ["stun:a.example:3478"], INVITE, ["stun:example.org:3478"])
    check("两档 STUN 都在直连码里:公共的在 t,自己的在 f(和手机端 LinkProtocolTest 里的是同一串)",
          linkcode.parse(two)["t"] == ["stun:a.example:3478"] and linkcode.parse(two)["f"] == ["stun:example.org:3478"]
          and two == LINK_CODE_TWO_TIERS)
    with_invite = linkcode.parse(linkcode.make("https://example.org/aac-mailbox", SECRET, [], INVITE))
    check("带邀请码的直连码:邀请码在里面", with_invite.get("i") == INVITE and "i" not in info)
    check("开头是 aaclink1.", code.startswith("aaclink1.") and "=" not in code)
    check("太短的密钥不行", raises(lambda: linkcode.make("https://example.org/x", "AAAA", []), SealError))
    check("不是直连码的认得出来", raises(lambda: linkcode.parse("https://example.org"), ValueError))

    print("配对密钥的存取")
    with tempfile.TemporaryDirectory() as d:
        first = load_or_create_secret(Path(d))
        check("第一次生成,之后一直是同一个", load_or_create_secret(Path(d)) == first and len(first) >= 43)
        check("密钥文件只有自己能读", (Path(d) / "link_secret.txt").stat().st_mode & 0o077 == 0)
        check("没配碰头点时说清楚", raises(lambda: load_settings(Path(d), env={}), ValueError))
        s = load_settings(Path(d), env={"AAC_LINK_MAILBOX": "https://example.org/aac-mailbox/",
                                        "AAC_LINK_STUN_PUBLIC": "stun:a:3478, stun:b:3478", "AAC_LINK_STUN_OWN": "stun:c:3478"})
        check("从环境变量读配置", s.mailbox == "https://example.org/aac-mailbox" and s.stun_public == ["stun:a:3478", "stun:b:3478"]
              and s.stun_own == ["stun:c:3478"] and s.upstream == "http://127.0.0.1:11434" and s.link_port is None)
        made = linkcode.parse(s.link_code())
        check("直连码里:公共的 STUN 在 t,自己的在 f", made["t"] == s.stun_public and made["f"] == s.stun_own)
        check("直连码里是同一个密钥", linkcode.parse(s.link_code())["s"] == first)

    print("只转发允许的路径")
    allow = ["/v1/"]
    check("正常的路径可以", check_path("/v1/chat/completions", allow) is None and check_path("/v1/models?x=1", allow) is None)
    for bad in ["/admin", "/v1/../admin", "/v1/%2e%2e/admin", "//evil.example/v1/", "http://evil.example/v1/x",
                "/v1/a b", "/v1//x", "/v1/x#y", "/v1\\x", "v1/x", "/v1/%00"]:
        check(f"不可以: {bad}", check_path(bad, allow) is not None)

    print("公网地址")
    sdp = "\r\n".join([
        "v=0",
        "a=candidate:1 1 udp 2130706431 192.168.1.20 3480 typ host",
        "a=candidate:2 1 udp 1694498815 192.168.1.1 3480 typ srflx raddr 192.168.1.20 rport 3480",
        "",
    ])
    check("认得出 STUN 报回来的是内网地址", stun_reported_private(sdp))
    out, summary = advertise_public_address(sdp, "192.168.1.20", "203.0.113.9", 3480)
    check("加上公网地址 + 转发的端口,去掉内网的 STUN 应答",
          "203.0.113.9 3480 typ srflx" in out and "192.168.1.1 3480" not in out
          and summary == {"added": [(3480, "forwarded")], "dropped": 1})
    check("日志用的摘要不带地址", candidate_summary(out) == "host=1 srflx=1")
    check("还没连上的连接:密钥交换读不到,不算混合", key_exchange(object()) == ("?", False))


# ---------------------------------------------------------------- STUN:先问公共的,问不到才问自己的

class FakeStun(asyncio.DatagramProtocol):
    """本机回环上的假 STUN 服务器:答"你的地址"就是请求来的那个地址。
    silent=True 不应答;drop=N 头 N 个请求不应答;decoy=True 先回一个事务号不对的包,再回对的。"""

    def __init__(self, silent: bool = False, drop: int = 0, decoy: bool = False):
        self.silent, self.drop, self.decoy = silent, drop, decoy
        self.received = 0

    @classmethod
    async def start(cls, **kwargs) -> "FakeStun":
        self = cls(**kwargs)
        self.transport, _ = await asyncio.get_running_loop().create_datagram_endpoint(lambda: self, local_addr=("127.0.0.1", 0))
        self.url = f"stun:127.0.0.1:{self.transport.get_extra_info('sockname')[1]}"
        return self

    def datagram_received(self, data: bytes, addr) -> None:
        if len(data) < 20 or data[:2] != b"\x00\x01":
            return
        self.received += 1
        if self.silent or self.received <= self.drop:
            return

        def success(txid: bytes) -> bytes:
            xored = bytes(a ^ b for a, b in zip(socket.inet_aton(addr[0]), struct.pack("!I", S.MAGIC_COOKIE)))
            return (struct.pack("!HHI12s", 0x0101, 12, S.MAGIC_COOKIE, txid)
                    + struct.pack("!HHBBH", 0x0020, 8, 0, 1, addr[1] ^ 0x2112) + xored)

        if self.decoy:
            self.transport.sendto(success(bytes(12)), addr)
        self.transport.sendto(success(data[8:20]), addr)

    def close(self) -> None:
        self.transport.close()


async def test_stun() -> None:
    print("STUN:报文")
    check("请求是 20 个字节,和样本一致(里面没有任何能认出这个软件的东西)", S.binding_request(STUN_TXID) == STUN_REQUEST)
    check("应答里异或过的 IPv4 地址读得对", S.parse_binding_response(STUN_V4, STUN_TXID) == ("192.0.2.1", 32853))
    check("异或过的 IPv6 地址读得对",
          S.parse_binding_response(STUN_V6, STUN_TXID) == ("2001:db8:1234:5678:11:2233:4455:6677", 32853))
    check("只有老式的明文地址、前面夹着别的属性:也读得对", S.parse_binding_response(STUN_PLAIN, STUN_TXID) == ("192.0.2.1", 32853))
    check("两种地址都有:用异或过的那个", S.parse_binding_response(STUN_BOTH, STUN_TXID) == ("192.0.2.1", 32853))
    check("事务号不对的不认", S.parse_binding_response(STUN_V4, bytes(12)) is None)
    check("截断的、不是成功应答的、魔数不对的都不认",
          S.parse_binding_response(STUN_V4[:-1], STUN_TXID) is None and S.parse_binding_response(STUN_V4[:19], STUN_TXID) is None
          and S.parse_binding_response(b"\x01\x11" + STUN_V4[2:], STUN_TXID) is None
          and S.parse_binding_response(STUN_V4[:4] + bytes(4) + STUN_V4[8:], STUN_TXID) is None
          and S.parse_binding_response(STUN_REQUEST, STUN_TXID) is None)
    check("地址的写法:端口可以不写,IPv6 用方括号",
          [S.parse_url(u) for u in ("stun:example.org:3478", "stun:example.org", "STUN:[2001:db8::1]:3479")]
          == [("example.org", 3478), ("example.org", 3478), ("2001:db8::1", 3479)])
    check("不是 stun: 的、写坏的都不认", all(S.parse_url(u) is None for u in (
        "stuns:example.org:5349", "turn:example.org", "stun:", "stun:a:0", "stun:a:99999", "stun:a b:1", "stun:[::1", "http://a")))

    print("STUN:问一遍")
    good, slow, lossy, decoy, dead = (await FakeStun.start(), await FakeStun.start(drop=1), await FakeStun.start(drop=2),
                                      await FakeStun.start(decoy=True), await FakeStun.start(silent=True))
    try:
        got = await S.ask([good.url, dead.url])
        check("有一个答了就返回,报回来的是本机的地址", list(got) == [good.url] and got[good.url].address == "127.0.0.1"
              and got[good.url].port > 0 and got[good.url].rtt_ms < 200)
        t, before = time.monotonic(), dead.received     # 上一次有没有来得及问到它不一定(另一个先答了就收工)
        check("不应答的:等满 0.8 秒,期间发了 3 次", await S.ask([dead.url]) == {} and 0.7 < time.monotonic() - t < 1.2
              and dead.received - before == 3)
        t = time.monotonic()
        check("头一个请求丢了:靠重发问到(约 0.2 秒)", list(await S.ask([slow.url])) == [slow.url] and 0.15 < time.monotonic() - t < 0.6)
        check("头两个都丢了:第三次问到", list(await S.ask([lossy.url])) == [lossy.url] and lossy.received == 3)
        check("夹着一个事务号不对的包:不上当,认后面那个对的", list(await S.ask([decoy.url])) == [decoy.url])
        check("要看全部时等满时限,每个答了的都在", set(await S.ask([good.url, decoy.url, dead.url], window=0.3, wait_all=True))
              == {good.url, decoy.url})
        check("一个能用的地址都没有:马上返回空", await S.ask(["stuns:127.0.0.1:1", "turn:x"]) == {} and await S.ask([]) == {})
    finally:
        for server in (good, slow, lossy, decoy, dead):
            server.close()

    print("STUN:先公共的,问不到才用自己的")
    public, public2, own = await FakeStun.start(), await FakeStun.start(silent=True), await FakeStun.start()
    clock = [0.0]

    def now() -> float:
        return time.monotonic() + clock[0]

    try:
        chooser = S.StunChooser([public2.url, public.url], [own.url], now=now)
        c = await chooser.choose()
        check("公共的有一个答了:用它,自己的那个一个包都没收到", (c.tier, c.url) == ("public", public.url) and own.received == 0
              and c.waited_ms < 300)
        public.silent = True
        before = public.received
        c = await chooser.choose()
        check("公共的都不答:等 0.8 秒后用自己的", (c.tier, c.url, c.skipped_public) == ("own", own.url, False)
              and 700 < c.waited_ms < 1300 and public.received > before)
        before = public.received + public2.received
        c = await chooser.choose()
        check("紧接着的下一条连接:记得公共的问不到,不再白等,直接用自己的", (c.tier, c.skipped_public) == ("own", True)
              and c.waited_ms < 300 and public.received + public2.received == before)
        public.silent = False
        c = await chooser.choose()
        check("2 分钟之内,公共的就算恢复了也还是用自己的", c.tier == "own" and c.skipped_public)
        clock[0] += S.PUBLIC_DOWN_MEMORY_S + 1
        c = await chooser.choose()
        check("过了 2 分钟:重新从公共的问起,通了就用回公共的", (c.tier, c.url) == ("public", public.url))

        public.silent = True
        await chooser.choose()                      # 又记住"公共的问不到"
        public.silent, own.silent = False, True     # 然后反过来:自己的坏了,公共的好了
        c = await chooser.choose()
        check("走近路时自己的不答:回头把公共的再问一遍,用公共的", (c.tier, c.url) == ("public", public.url))
        public.silent = True
        t = time.monotonic()
        c = await chooser.choose()
        check("两档都不答:这一次不用 STUN,总共约 1.6 秒", (c.tier, c.url) == ("none", None) and 1.4 < time.monotonic() - t < 2.4)

        own.silent = False
        c = await S.StunChooser([], [own.url]).choose()
        check("只配了自己的:直接问它", (c.tier, c.url, c.skipped_public) == ("own", own.url, False))
        c = await S.StunChooser([public2.url], []).choose()
        check("只配了公共的、又问不到:不用 STUN", c.tier == "none")
        c = await S.StunChooser([], []).choose()
        check("一个都没配:不等", (c.tier, c.url, c.waited_ms) == ("off", None, 0))
        check("日志里的那句话不带自己那台服务器的名字", "127.0.0.1" not in (await S.StunChooser([], [own.url]).choose()).describe())
    finally:
        for server in (public, public2, own):
            server.close()

    print("STUN:设置")
    check("什么都不设:公共的是内置的三个,自己的没有", load_stun({}) == (S.DEFAULT_PUBLIC, []) and len(S.DEFAULT_PUBLIC) == 3)
    check("内置的公共服务器写法都对,而且放得进直连码", all(S.parse_url(u) for u in S.DEFAULT_PUBLIC)
          and len(S.DEFAULT_PUBLIC) <= S.MAX_PUBLIC)
    check("AAC_LINK_STUN_PUBLIC=none:不用公共的", load_stun({"AAC_LINK_STUN_PUBLIC": "none", "AAC_LINK_STUN_OWN": "stun:a:1"})
          == ([], ["stun:a:1"]))
    check("改名之前的 AAC_LINK_STUN:当作自己的,排在内置的公共服务器后面",
          load_stun({"AAC_LINK_STUN": "stun:example.org:3478"}) == (S.DEFAULT_PUBLIC, ["stun:example.org:3478"]))
    check("同一个服务器两档都写了:只算公共的", load_stun({"AAC_LINK_STUN_PUBLIC": "stun:a:1", "AAC_LINK_STUN_OWN": "stun:a:1,stun:b:1"})
          == (["stun:a:1"], ["stun:b:1"]))
    check("写错的地址、写得太多:启动时就说", raises(lambda: load_stun({"AAC_LINK_STUN_OWN": "example.org:3478"}), ValueError)
          and raises(lambda: load_stun({"AAC_LINK_STUN_PUBLIC": ",".join(f"stun:h{n}:1" for n in range(5))}), ValueError)
          and raises(lambda: load_stun({"AAC_LINK_STUN_OWN": "stun:a:1,stun:b:1,stun:c:1"}), ValueError))


# ---------------------------------------------------------------- 整条链路(本机回环)

def make_mailbox(invites: dict[str, str] | None = None) -> web.Application:
    """
    碰头点:用仓库里真的那个(meeting-point/meetingpoint.py),这样两边的接口对不上时这里就会失败。
    invites = 名字 -> 邀请码:给了就和线上一样,信箱和中继都要邀请码;不给就是开放的信箱、没有中继。
    """
    sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "meeting-point"))
    import meetingpoint
    return meetingpoint.make_app(invites=meetingpoint.InviteBook.of(invites) if invites else None)


SLOW = {"started": 0, "finished": 0, "stopped": 0}     # 慢的流式应答:开始了几次、写完了几次、半路被断开了几次


def make_model() -> web.Application:
    """假的模型服务:要 Bearer token,把用户的话原样答回来。/v1/slow:像排着队的 vLLM,0.3 秒后才开始、慢慢地流 3 秒。"""
    async def chat(request: web.Request) -> web.Response:
        if request.headers.get("Authorization") != f"Bearer {TOKEN}":
            return web.json_response({"error": "unauthorized"}, status=401)
        body = await request.json()
        said = body["messages"][-1]["content"]
        return web.json_response({"choices": [{"message": {"role": "assistant", "content": f"收到:{said}"}}]})

    async def secret_page(_request: web.Request) -> web.Response:
        return web.Response(text="不该被看到")

    async def slow(request: web.Request) -> web.StreamResponse:
        SLOW["started"] += 1
        resp = web.StreamResponse(headers={"content-type": "text/event-stream"})
        await resp.prepare(request)
        try:
            await asyncio.sleep(0.3)
            for _ in range(60):
                await resp.write(b"data: {}\n\n")
                await asyncio.sleep(0.05)
        except ConnectionResetError:
            SLOW["stopped"] += 1           # 对方断开了:真的 vLLM 这时就不再生成
            return resp
        except asyncio.CancelledError:
            SLOW["stopped"] += 1
            raise
        SLOW["finished"] += 1
        return resp

    app = web.Application()
    app.router.add_post("/v1/chat/completions", chat)
    app.router.add_post("/v1/slow", slow)
    app.router.add_get("/admin", secret_page)
    return app


async def serve(app: web.Application) -> tuple[web.AppRunner, str]:
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    return runner, f"http://127.0.0.1:{port}"


class Phone:
    """扮手机:和 App 里的 DirectLink.kt 做同样的事。"""

    def __init__(self, code: str, http):
        info = linkcode.parse(code)
        self.mailbox, self.pairing, self.http = info["m"], Pairing(info["s"]), http
        self.auth = {"Authorization": f"Bearer {info['i']}"} if info.get("i") else {}
        # 空的列表 = 不问 STUN。什么都不给的话 aiortc 会去问它内置的公共服务器,测试就出了本机
        self.pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
        self.pending: dict[int, asyncio.Queue] = {}
        self.rid = 0

    async def connect(self) -> None:
        self.dc = self.pc.createDataChannel(P.LABEL, ordered=True)
        opened = asyncio.Event()
        self.dc.on("open", opened.set)

        @self.dc.on("message")
        def on_message(message) -> None:
            mtype, rid, payload = P.parse(message)
            if rid in self.pending:
                self.pending[rid].put_nowait((mtype, payload))

        await self.pc.setLocalDescription(await self.pc.createOffer())
        sid = self.pairing.new_sid()
        topic = self.pairing.offer_topic
        async with self.http.post(f"{self.mailbox}/m/{topic}", headers=self.auth,
                                  data=self.pairing.seal("offer", topic, sid, self.pc.localDescription.sdp)) as r:
            if r.status != 204:
                raise RuntimeError(f"碰头点不收({r.status})")
        answer_topic = self.pairing.answer_topic(sid)
        async with self.http.get(f"{self.mailbox}/m/{answer_topic}", params={"wait": "3"}, headers=self.auth) as r:
            if r.status != 200:
                raise RuntimeError("电脑端没有回应")
            answer = self.pairing.open("answer", answer_topic, await r.read(), expect_sid=sid)
        await self.pc.setRemoteDescription(RTCSessionDescription(sdp=answer["sdp"], type="answer"))
        await asyncio.wait_for(opened.wait(), timeout=10)

    async def request(self, method: str, path: str, headers: dict, body: bytes = b"") -> tuple[int, bytes]:
        self.rid += 1
        rid, q = self.rid, asyncio.Queue()
        self.pending[rid] = q
        self.dc.send(P.frame_json(P.REQ_HEAD, rid, {"method": method, "path": path, "headers": headers}))
        for piece in P.chunks(body):
            self.dc.send(P.frame(P.REQ_BODY, rid, piece))
        self.dc.send(P.frame(P.REQ_END, rid))
        status, out = 0, b""
        while True:
            mtype, payload = await asyncio.wait_for(q.get(), timeout=10)
            if mtype == P.RES_HEAD:
                status = json.loads(payload)["status"]
            elif mtype == P.RES_BODY:
                out += payload
            elif mtype == P.RES_END:
                return status, out
            elif mtype == P.RES_ERROR:
                raise RuntimeError(json.loads(payload)["error"])


async def test_end_to_end() -> None:
    import aiohttp

    print("整条链路(本机回环:假碰头点 + 假模型服务 + 直连服务 + 扮手机的客户端)")
    mailbox_runner, mailbox_url = await serve(make_mailbox())
    model_runner, model_url = await serve(make_model())
    dead_public, own = await FakeStun.start(silent=True), await FakeStun.start()
    settings = LinkSettings(mailbox=mailbox_url, secret=SECRET, upstream=model_url, ice_skip=[], gather_timeout=1.0,
                            stun_public=[dead_public.url], stun_own=[own.url])
    service = LinkService(settings)
    service_task = asyncio.ensure_future(service.run())
    await asyncio.wait_for(service.ready.wait(), timeout=5)
    try:
        async with aiohttp.ClientSession() as http:
            phone = Phone(settings.link_code(), http)
            await phone.connect()
            check("数据通道建起来了", phone.dc.readyState == "open")
            used = [s.stun for s in service.sessions.values()]
            check("公共的 STUN 不应答:这条连接问的是自己的那个,而且真的从它那里问到了",
                  [(c.tier, c.url) for c in used] == [("own", own.url)] and dead_public.received >= 3 and own.received >= 2)
            # 两头都是这台电脑上的库:协商不出混合密钥交换,说明这里的 OpenSSL 不够新(要 4.1 以上),
            # 那真手机连上来也只会是经典的 X25519
            kex, hybrid = key_exchange(phone.pc)
            check(f"密钥交换是抗量子混合的(协商出 {kex};库 {dtls_library()[0]})", hybrid and dtls_library()[1])
            seen = [key_exchange(s.pc) for s in service.sessions.values()]
            check("电脑这头读到的协商结果和手机那头一样", seen == [(kex, hybrid)])

            chat = json.dumps({"model": "test", "messages": [{"role": "user", "content": "你好"}]}).encode()
            headers = {"content-type": "application/json", "authorization": f"Bearer {TOKEN}"}
            status, body = await phone.request("POST", "/v1/chat/completions", headers, chat)
            check("chat 请求经直连到了模型服务,应答回来了",
                  status == 200 and json.loads(body)["choices"][0]["message"]["content"] == "收到:你好")

            big = json.dumps({"model": "test", "messages": [{"role": "user", "content": "长" * 60_000}]}).encode()
            status, body = await phone.request("POST", "/v1/chat/completions", headers, big)
            check(f"{len(big) // 1024} KB 的请求分片过去、应答分片回来,内容完整",
                  status == 200 and json.loads(body)["choices"][0]["message"]["content"] == "收到:" + "长" * 60_000)

            status, _ = await phone.request("POST", "/v1/chat/completions", {"content-type": "application/json"}, chat)
            check("没带 key:模型服务的 401 原样回来", status == 401)
            status, body = await phone.request("GET", "/admin", {})
            check("/v1/ 之外的路径不转发(403)", status == 403 and b"\xe4\xb8\x8d\xe8\xaf\xa5" not in body)
            status, _ = await phone.request("DELETE", "/v1/models", {})
            check("GET / POST 之外的方法不转发(405)", status == 405)
            status, _ = await phone.request("POST", "/v1/chat/completions", headers, b"x" * (2 * 1024 * 1024 + 1))
            check("太大的请求体不转发(413)", status == 413)

            # 密钥不对的"手机":电脑端打不开它的 offer,不会回应
            wrong = linkcode.make(mailbox_url, "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc", [])
            stranger = Phone(wrong, http)
            try:
                await stranger.connect()
                refused = False
            except RuntimeError:
                refused = True
            finally:
                await stranger.pc.close()
            check("密钥不对的连不上", refused)

            await phone.pc.close()
            await asyncio.sleep(0.3)
            check("手机断开之后,电脑端把这条连接收掉", len(service.sessions) == 0)
    finally:
        service_task.cancel()
        try:
            await service_task
        except asyncio.CancelledError:
            pass
        await mailbox_runner.cleanup()
        await model_runner.cleanup()
        dead_public.close()
        own.close()


class RelayPhone:
    """扮手机,走中继:和 App 里的 RelayLink.kt 做同样的事。"""

    def __init__(self, code: str, http):
        info = linkcode.parse(code)
        self.mailbox, self.pairing, self.invite, self.http = info["m"], Pairing(info["s"]), info.get("i"), http
        self.rid = 0

    async def connect(self, psk: bytes | None = None) -> None:
        self.stream = await relay.dial(self.http, self.mailbox, self.pairing.relay_topic,
                                       psk or self.pairing.relay_psk, self.invite)

    async def request(self, method: str, path: str, headers: dict, body: bytes = b"") -> tuple[int, bytes]:
        self.rid += 1
        rid = self.rid
        await self.stream.send(P.frame_json(P.REQ_HEAD, rid, {"method": method, "path": path, "headers": headers}))
        for piece in P.chunks(body):
            await self.stream.send(P.frame(P.REQ_BODY, rid, piece))
        await self.stream.send(P.frame(P.REQ_END, rid))
        status, out = 0, b""
        while True:
            message = await self.stream.recv(timeout=10)
            if message is None:
                raise RuntimeError("中继通道关了")
            mtype, got_rid, payload = P.parse(message)
            if got_rid != rid:
                continue
            if mtype == P.RES_HEAD:
                status = json.loads(payload)["status"]
            elif mtype == P.RES_BODY:
                out += payload
            elif mtype == P.RES_END:
                return status, out
            elif mtype == P.RES_ERROR:
                raise RuntimeError(json.loads(payload)["error"])


async def refused(coro) -> str | None:
    """这个连接动作被拒了返回原因,没被拒返回 None。"""
    try:
        await coro
    except (RuntimeError, SealError) as exc:
        return str(exc) or type(exc).__name__
    return None


async def test_relay_end_to_end() -> None:
    import aiohttp

    print("中继这条路(本机回环:真的碰头点带邀请码 + 假模型服务 + 直连服务 + 扮手机的客户端)")
    mailbox_runner, mailbox_url = await serve(make_mailbox({"测试": INVITE}))
    model_runner, model_url = await serve(make_model())
    settings = LinkSettings(mailbox=mailbox_url, secret=SECRET, upstream=model_url, ice_skip=[], gather_timeout=1.0,
                            invite=INVITE)
    service = LinkService(settings)
    service_task = asyncio.ensure_future(service.run())
    await asyncio.wait_for(service.ready.wait(), timeout=5)
    await asyncio.wait_for(service.relay_ready.wait(), timeout=5)
    await asyncio.sleep(0.2)                      # 等第二条也挂上
    code = settings.link_code()
    chat = json.dumps({"model": "test", "messages": [{"role": "user", "content": "你好"}]}).encode()
    headers = {"content-type": "application/json", "authorization": f"Bearer {TOKEN}"}
    try:
        async with aiohttp.ClientSession() as http:
            phone = RelayPhone(code, http)
            await phone.connect()
            check("经中继连上了(密钥协商通过)", len(service.relay_sessions) == 1)
            status, body = await phone.request("POST", "/v1/chat/completions", headers, chat)
            check("chat 请求经中继到了模型服务,应答回来了",
                  status == 200 and json.loads(body)["choices"][0]["message"]["content"] == "收到:你好")
            big = json.dumps({"model": "test", "messages": [{"role": "user", "content": "长" * 60_000}]}).encode()
            status, body = await phone.request("POST", "/v1/chat/completions", headers, big)
            check(f"{len(big) // 1024} KB 的请求和应答经中继分片来回,内容完整",
                  status == 200 and json.loads(body)["choices"][0]["message"]["content"] == "收到:" + "长" * 60_000)
            status, _ = await phone.request("GET", "/admin", {})
            check("中继上也一样:/v1/ 之外的路径不转发(403)", status == 403)

            # 手机不等了(REQ_CANCEL):电脑停下、断开到上游的连接,模型服务不再接着生成
            phone.rid += 1
            rid = phone.rid
            await phone.stream.send(P.frame_json(P.REQ_HEAD, rid, {"method": "POST", "path": "/v1/slow", "headers": headers}))
            await phone.stream.send(P.frame(P.REQ_END, rid))
            await asyncio.sleep(0.6)
            started = SLOW["started"]
            await phone.stream.send(P.frame(P.REQ_CANCEL, rid))
            await asyncio.sleep(1.0)
            check("REQ_CANCEL:电脑断开了到模型服务的连接,应答没有流完", started == 1 and SLOW["stopped"] == 1
                  and SLOW["finished"] == 0 and not any(s.running for s in service.relay_sessions))
            await phone.stream.send(P.frame(P.REQ_CANCEL, 9999))
            status, _ = await phone.request("POST", "/v1/chat/completions", headers, chat)
            check("取消一个不存在的请求:什么都不做,这条连接照常能用", status == 200)

            second = RelayPhone(code, http)
            await second.connect()
            status, _ = await second.request("POST", "/v1/chat/completions", headers, chat)
            check("第一部还连着时,第二部手机也能经中继连上", status == 200 and len(service.relay_sessions) == 2)
            await second.stream.close()
            await phone.stream.close()
            await asyncio.sleep(0.4)
            check("手机断开之后,电脑端把中继连接收掉", len(service.relay_sessions) == 0)

            third = RelayPhone(code, http)
            await third.connect()
            status, _ = await third.request("POST", "/v1/chat/completions", headers, chat)
            check("用过的等待连接会补上:之后还能再连", status == 200)
            await third.stream.close()

            no_invite = RelayPhone(linkcode.make(mailbox_url, SECRET, []), http)
            check("没有邀请码的手机:中继不让进", "401" in (await refused(no_invite.connect()) or ""))
            stranger = RelayPhone(linkcode.make(mailbox_url, "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc", [], INVITE), http)
            check("有邀请码但配对密钥不对:找不到这台电脑(信箱名不同)", "没有电脑端在等" in (await refused(stranger.connect()) or ""))
            await asyncio.sleep(0.3)
            imposter = RelayPhone(code, http)
            why = await refused(imposter.connect(psk=bytes(32)))
            await asyncio.sleep(0.4)              # 等电脑端看到对方关了
            check("知道信箱名但没有配对密钥:握手通不过,电脑端不留这条连接", why is not None and len(service.relay_sessions) == 0)

            direct = Phone(code, http)
            await direct.connect()
            status, _ = await direct.request("POST", "/v1/chat/completions", headers, chat)
            check("同一个带邀请码的碰头点上,打洞那条路照常能用", status == 200)
            await direct.pc.close()
            outsider = Phone(linkcode.make(mailbox_url, SECRET, []), http)
            why = await refused(outsider.connect())
            await outsider.pc.close()
            check("没有邀请码:信箱也不让进", "401" in (why or ""))
    finally:
        service_task.cancel()
        try:
            await service_task
        except asyncio.CancelledError:
            pass
        await mailbox_runner.cleanup()
        await model_runner.cleanup()


# 二维码的点阵样本:QR_CODE 这一串字画出来的 53 × 53 格,一行一个十六进制数(最高位是最左边一格,1 = 黑)。
# 手机端的测试(app/src/sharedTest/…/link/LinkCodeQrTest.kt)里是**同一份**:它用 App 里的扫码库把这份点阵解回文字,
# 再认成直连码。两边的样本对得上,就说明"电脑画的码,手机认得出来"。改了画法,两边一起改。
QR_CODE = linkcode.make("https://example.org/aac-mailbox", SECRET, ["stun:example.org:3478"], INVITE)
QR_ROWS = """
    1fdf7555577c7f 1053a9da565641 174f3fd79a5a5d 174eab9aaaad5d 1750d7dff44c5d 105fd911daec41
    1fd5555555557f 00155851c3fd00 1cdd357f99d7f3 1cb13a82bab2a9 0f556e75f4d3ad 0f36ba29158998
    1bde55679d5bd8 1b206aa8999aa5 0adae74996b3e5 030c9489f8ca48 004ad75d51db9a 1c228296abba85
    01dc565dadbc91 0aaf06a9c3181b 0ac37459d19617 05a320aaa93abc 15db3759001ed9 00a3766a4addfa
    05fa357f595ff9 0f113a31ba0b11 0b5fe955f21151 1710f6f1983d1a 1bff65df5113ff 010f62daa8a8e5
    0a74ec77abfa61 0c978662c27750 167cf5761d5782 1ca98abaa892a9 196bf6bd9a10d1 1a8584a6877eda
    166cd445d7b7bb 10b4e6189abaa0 094b25fd989755 01176a76514551 1b673575595669 0c20029a9ab869
    1bfa7e25de5851 0c1ecaaa70e990 0277d75fb59bf0 001b6291a9a11c 1fcd1975e6e359 10524ab17b4d19
    174f877f939dfb 174486999aab3a 175566d7ee195c 1056ba5381eba8 1fd90f59511ddd
""".split()


class FakeTerminal(io.StringIO):
    """装成一个真的终端(isatty),好测"另一块屏幕"那一套。"""

    def isatty(self) -> bool:
        return True


def test_qr() -> None:
    print("二维码")
    try:
        import segno  # noqa: F401
    except ImportError:
        print("  跳过:没有装 segno(pip install -r requirements.txt)")
        return
    m = qr.matrix(QR_CODE)
    rows = ["%014x" % int("".join("1" if cell else "0" for cell in row), 2) for row in m]
    check("点阵和样本一致(手机端的测试用同一份样本解码)", rows == QR_ROWS)
    check("……是正方形,53 格", len(m) == 53 and all(len(row) == 53 for row in m))
    check("……三个角上有定位块(左上、右上、左下),右下没有",
          all(m[r][c] for r, c in ((0, 0), (0, 52), (52, 0), (6, 6), (0, 46), (46, 0))) and not m[1][1] and not all(m[52][46:53]))

    lines = qr.half_block_lines(QR_CODE, colour=False)
    check("终端里:一个字符画上下两格,四周留白 4 格", len(lines) == 31 and all(len(line) == 61 for line in lines)
          and lines[0].strip() == "" and lines[1].strip() == "" and all(line[:4] == "    " and line[-4:] == "    " for line in lines))
    # 把画出来的字符读回点阵:画法本身不能把格子画错
    back = []
    for line in lines:
        back.append([ch in "▀█" for ch in line])
        back.append([ch in "▄█" for ch in line])
    inner = [row[4:57] for row in back[4:57]]
    check("……画出来的和点阵一格不差", inner == m)
    coloured = qr.half_block_lines(QR_CODE)
    check("……固定白底黑字(深色主题的终端里也不会变成反色的码)",
          all(line.startswith("\x1b[48;5;231m\x1b[38;5;16m") and line.endswith("\x1b[0m") for line in coloured))
    check("需要的终端大小算得对", qr.needed_size(QR_CODE) == (61, 34))

    piped = io.StringIO()
    check("输出不是终端(被重定向)时:照样画,不等回车、不换屏幕",
          qr.show(QR_CODE, stream=piped, stdin=io.StringIO()) == 0 and "▀" in piped.getvalue() and "\x1b[?1049" not in piped.getvalue())
    saved_env = {k: os.environ.get(k) for k in ("COLUMNS", "LINES")}
    try:
        os.environ["COLUMNS"], os.environ["LINES"] = "120", "40"
        term, keys = FakeTerminal(), FakeTerminal("\n")
        status = qr.show(QR_CODE, stream=term, stdin=keys)
        out = term.getvalue()
        check("真的终端里:换到另一块屏幕显示,按回车后退回来(二维码不留在滚动历史里)",
              status == 0 and out.startswith("\x1b[?1049h") and out.endswith("\x1b[?1049l") and "▀" in out and keys.read() == "")
        os.environ["COLUMNS"], os.environ["LINES"] = "80", "24"
        term = FakeTerminal()
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            status = qr.show(QR_CODE, stream=term, stdin=FakeTerminal("\n"))
        check("终端太小:不画半个码,说清楚要多大、还可以存成图片",
              status == 3 and term.getvalue() == "" and "61 列 × 34 行" in err.getvalue() and "--qr-png" in err.getvalue())
    finally:
        for k, v in saved_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v

    with tempfile.TemporaryDirectory() as d:
        png = Path(d) / "code.png"
        qr.save_png(QR_CODE, str(png))
        data = png.read_bytes()
        width, height = int.from_bytes(data[16:20], "big"), int.from_bytes(data[20:24], "big")
        check("存成图片:是 PNG,只有自己能读,大小 = (53 + 留白 8) × 8",
              data[:8] == b"\x89PNG\r\n\x1a\n" and (png.stat().st_mode & 0o077) == 0 and (width, height) == (488, 488))
        check("……图片里没有明文的直连码(只有点阵)", QR_CODE.encode() not in data and SECRET.encode() not in data)


def main() -> None:
    test_pure()
    test_qr()
    asyncio.run(test_stun())
    asyncio.run(test_end_to_end())
    asyncio.run(test_relay_end_to_end())
    print(f"✅ 直连测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
