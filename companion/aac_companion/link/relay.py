"""中继这条路:UDP 打不通时,手机和电脑各自连到碰头点的中继(只往外连 HTTPS / WebSocket),在里面再建一条端到端加密的通道。

    电脑端 --ws--> /r/<信箱名>?role=listen     在那儿等着
    手机   --ws--> /r/<信箱名>?role=dial       碰头点把两条连接对接起来

碰头点只搬运字节,看到的全是密文。对接上之后,两头在里面做:

    手机 -> 电脑   HELLO   0x01 | nonce_c (16) | eph_c (65 字节,P-256 的点,不压缩)
    电脑 -> 手机   HELLO   0x01 | nonce_s (16) | eph_s (65)
    两边           shared = ECDH(eph_c, eph_s)                      两边每次都用新的密钥对
                   psk    = HKDF(配对密钥, info "tunnel/psk")       (sealing.py 里的那一套)
                   k_c2s, k_s2c = HKDF(ikm = shared || psk, salt = SHA-256(hello_c || hello_s),
                                       info = "tunnel/c2s" | "tunnel/s2c")
    电脑 -> 手机   seal("ok")      证明电脑端有配对密钥
    手机 -> 电脑   seal("ok")      证明手机有
    之后           每条 WebSocket 消息 = seal(一帧 dc-http/1),两个方向都是

    seal(p) = AES-256-GCM(这个方向的密钥, nonce = 00 00 00 00 | 计数器(8 字节,大端), p, aad "p2plink-tunnel/v1")
              计数器从 0 开始,不在线上传。

为什么是这个形状:没有配对密钥的人(包括碰头点)算不出密钥,所以换掉 HELLO 只会让 "ok" 对不上。
两个 HELLO 都绑进了密钥。两个方向各用各的密钥,一条消息不能被原样弹回去。底下是有序的流(TCP),
所以丢一条、重复一条、换个顺序都会让计数器对不上,连接就此结束。密钥对是临时的:
配对密钥日后泄露,也解不开以前录下来的流量。

手机端是 RelayCipher.kt / RelayLink.kt,和这里用同一组样本互相验证(tests/link_test.py)。
**这套东西还没有请懂密码学的人审过。**
"""
from __future__ import annotations

import asyncio
import hashlib
import os
import struct

import aiohttp
from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

from .sealing import SealError

VERSION = 1
NONCE_LEN = 16
POINT_LEN = 65
HELLO_LEN = 1 + NONCE_LEN + POINT_LEN
AAD = b"p2plink-tunnel/v1"
OK = b"ok"
MAX_WS_MESSAGE = 64 * 1024       # 一帧 dc-http/1 最多 16 KiB,封好以后多 16 字节
HANDSHAKE_TIMEOUT_S = 10


class RelayCipher:
    """一次中继连接的密钥协商和消息加解密。"""

    def __init__(self, psk: bytes, is_client: bool, _private_value: int | None = None, _nonce: bytes | None = None):
        # 后两个参数只给测试用(固定的密钥对和 nonce,才能和手机端对同一组样本)
        self._psk = psk
        self._is_client = is_client
        self._priv = (ec.derive_private_key(_private_value, ec.SECP256R1()) if _private_value is not None
                      else ec.generate_private_key(ec.SECP256R1()))
        point = self._priv.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)
        self.hello = bytes([VERSION]) + (_nonce if _nonce is not None else os.urandom(NONCE_LEN)) + point
        self._out: AESGCM | None = None
        self._in: AESGCM | None = None
        self._out_n = 0
        self._in_n = 0
        self.keys: tuple[bytes, bytes] | None = None      # (k_c2s, k_s2c),只给测试对样本用

    def complete(self, peer_hello: bytes) -> None:
        if len(peer_hello) != HELLO_LEN or peer_hello[0] != VERSION:
            raise SealError("HELLO 格式不对")
        try:
            peer = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), peer_hello[1 + NONCE_LEN:])
        except ValueError:
            raise SealError("HELLO 里的点不在曲线上") from None
        shared = self._priv.exchange(ec.ECDH(), peer)
        self._priv = None
        hello_c, hello_s = (self.hello, peer_hello) if self._is_client else (peer_hello, self.hello)
        salt = hashlib.sha256(hello_c + hello_s).digest()

        def key(label: bytes) -> bytes:
            return HKDF(algorithm=hashes.SHA256(), length=32, salt=salt, info=label).derive(shared + self._psk)

        c2s, s2c = key(b"tunnel/c2s"), key(b"tunnel/s2c")
        self.keys = (c2s, s2c)
        self._out, self._in = (AESGCM(c2s), AESGCM(s2c)) if self._is_client else (AESGCM(s2c), AESGCM(c2s))

    @staticmethod
    def _nonce(counter: int) -> bytes:
        return b"\x00\x00\x00\x00" + struct.pack(">Q", counter)

    def seal(self, plaintext: bytes) -> bytes:
        out = self._out.encrypt(self._nonce(self._out_n), plaintext, AAD)
        self._out_n += 1
        return out

    def open(self, message: bytes) -> bytes:
        try:
            plaintext = self._in.decrypt(self._nonce(self._in_n), message, AAD)
        except InvalidTag:
            raise SealError("中继消息验证失败(密钥不对、被改过,或者顺序乱了)") from None
        self._in_n += 1
        return plaintext


class RelayStream:
    """一条建好的中继通道:一条 WebSocket 加它的密钥。send() 和 recv() 收发的是整条明文消息。"""

    def __init__(self, ws: aiohttp.ClientWebSocketResponse, cipher: RelayCipher):
        self.ws = ws
        self.cipher = cipher
        self._send_lock = asyncio.Lock()   # 计数器的顺序和线上的顺序必须一致

    async def send(self, plaintext: bytes) -> None:
        async with self._send_lock:
            await self.ws.send_bytes(self.cipher.seal(plaintext))

    async def recv(self, timeout: float | None = None) -> bytes | None:
        """下一条明文消息;通道关了返回 None。"""
        msg = await self.ws.receive(timeout=timeout)
        if msg.type != aiohttp.WSMsgType.BINARY:
            return None
        return self.cipher.open(msg.data)

    async def close(self) -> None:
        await self.ws.close()


def relay_url(mailbox: str, topic: str, role: str) -> str:
    return f"{mailbox.rstrip('/')}/r/{topic}?role={role}"


def invite_headers(invite: str | None) -> dict:
    return {"Authorization": f"Bearer {invite}"} if invite else {}


async def accept(ws: aiohttp.ClientWebSocketResponse, client_hello: bytes, psk: bytes) -> RelayStream:
    """电脑端:一条等着的连接刚收到手机的 HELLO,把密钥协商做完。"""
    cipher = RelayCipher(psk, is_client=False)
    cipher.complete(client_hello)
    stream = RelayStream(ws, cipher)
    await ws.send_bytes(cipher.hello)
    await stream.send(OK)
    if await stream.recv(timeout=HANDSHAKE_TIMEOUT_S) != OK:
        raise SealError("手机没有确认密钥")
    return stream


async def dial(http: aiohttp.ClientSession, mailbox: str, topic: str, psk: bytes, invite: str | None,
               tries: int = 3) -> RelayStream:
    """手机这一侧(测试和排查用;真正的手机端是 RelayLink.kt):连到中继,对接上等着的电脑端,协商密钥。"""
    last = "没有试"
    ws = None
    for _ in range(tries):
        try:
            ws = await http.ws_connect(relay_url(mailbox, topic, "dial"), headers=invite_headers(invite),
                                       max_msg_size=MAX_WS_MESSAGE, heartbeat=20)
            break
        except aiohttp.WSServerHandshakeError as exc:
            last = f"中继答 {exc.status}"
            if exc.status != 404:          # 404 = 这会儿没有电脑端在等;它可能正在重新去等
                raise RuntimeError(last) from None
            await asyncio.sleep(0.3)
    if ws is None:
        raise RuntimeError(f"中继上没有电脑端在等({last})")
    cipher = RelayCipher(psk, is_client=True)
    stream = RelayStream(ws, cipher)
    try:
        await ws.send_bytes(cipher.hello)
        msg = await ws.receive(timeout=HANDSHAKE_TIMEOUT_S)
        if msg.type != aiohttp.WSMsgType.BINARY:
            raise RuntimeError("还没收到电脑端的 HELLO,通道就关了")
        cipher.complete(msg.data)
        if await stream.recv(timeout=HANDSHAKE_TIMEOUT_S) != OK:
            raise SealError("电脑端没有确认密钥")
        await stream.send(OK)
    except BaseException:
        await ws.close()
        raise
    return stream
