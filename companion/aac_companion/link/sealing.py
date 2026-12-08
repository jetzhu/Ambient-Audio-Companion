"""用配对密钥把交给碰头点的连接信息封起来。碰头点看到的只有这里产出的东西。

    密钥    HKDF-SHA256(ikm=配对密钥, salt=b"p2plink-proto/v1", info=标签, 32 字节)
            标签:"seal/offer"、"seal/answer"、"topic/offer"、"topic/answer",
                  以及中继那条路用的 "topic/tunnel"、"tunnel/psk"(见 relay.py)
    信箱名  offer 的  = hex(key("topic/offer"))[:40]                      (每个配对固定)
            answer 的 = hex(HMAC-SHA256(key("topic/answer"), sid))[:40]   (每次连接一个)
    封好的  0x01 || nonce(12) || AES-256-GCM(key, nonce, 明文, aad)
            aad  = b"p2plink-proto/v1|" + kind + b"|" + 信箱名
            明文 = JSON {"kind": "offer"|"answer", "ts": 毫秒时间戳, "sid": hex, "sdp": "..."}

防重放:时间戳偏差超过 WINDOW_S 的不收;这段时间里收过的 nonce 不再收;answer 必须带着它所回答的 offer 的 sid。
SDP 里有 DTLS 证书的指纹,所以打不开、伪造不了这封信的人,也插不进后面的 DTLS 握手。

手机端是 Sealing.kt,和这里是同一套(tests/link_test.py 和手机端的单元测试用同一组样本)。
这套东西还没有请懂密码学的人审过。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import time

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

SALT = b"p2plink-proto/v1"
VERSION = 1
WINDOW_S = 120
NONCE_LEN = 12


class SealError(Exception):
    pass


def new_secret() -> str:
    """一个新的配对密钥:32 个随机字节,base64url、不带填充。"""
    return base64.urlsafe_b64encode(os.urandom(32)).decode().rstrip("=")


def decode_secret(text: str) -> bytes:
    raw = base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
    if len(raw) < 32:
        raise SealError("配对密钥至少 32 字节")
    return raw


def _hkdf(secret: bytes, label: bytes) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=SALT, info=label).derive(secret)


class Pairing:
    """从一个配对密钥派生出来的密钥和信箱名。"""

    def __init__(self, secret_text: str, now=time.time):
        secret = decode_secret(secret_text)
        self._k = {"offer": _hkdf(secret, b"seal/offer"), "answer": _hkdf(secret, b"seal/answer")}
        self.offer_topic = _hkdf(secret, b"topic/offer").hex()[:40]
        self._answer_topic_key = _hkdf(secret, b"topic/answer")
        self.relay_topic = _hkdf(secret, b"topic/tunnel").hex()[:40]   # 中继上用的信箱名
        self.relay_psk = _hkdf(secret, b"tunnel/psk")                  # 中继通道密钥协商里的预共享密钥
        self._seen: dict[bytes, float] = {}  # nonce -> 收下的时间
        self._now = now

    def answer_topic(self, sid: str) -> str:
        return hmac.new(self._answer_topic_key, bytes.fromhex(sid), hashlib.sha256).hexdigest()[:40]

    @staticmethod
    def new_sid() -> str:
        return os.urandom(16).hex()

    def seal(self, kind: str, topic: str, sid: str, sdp: str) -> bytes:
        body = json.dumps(
            {"kind": kind, "ts": int(self._now() * 1000), "sid": sid, "sdp": sdp}, separators=(",", ":"),
        ).encode()
        nonce = os.urandom(NONCE_LEN)
        aad = SALT + b"|" + kind.encode() + b"|" + topic.encode()
        return bytes([VERSION]) + nonce + AESGCM(self._k[kind]).encrypt(nonce, body, aad)

    def open(self, kind: str, topic: str, blob: bytes, expect_sid: str | None = None) -> dict:
        """打开一封信;任何一条不满足就抛 SealError。返回 {"sid", "sdp", "skew_s", …}。"""
        if len(blob) < 1 + NONCE_LEN + 16 or blob[0] != VERSION:
            raise SealError("信封格式不对")
        nonce, ct = blob[1 : 1 + NONCE_LEN], blob[1 + NONCE_LEN :]
        aad = SALT + b"|" + kind.encode() + b"|" + topic.encode()
        try:
            body = AESGCM(self._k[kind]).decrypt(nonce, ct, aad)
        except Exception:
            raise SealError("验证失败(密钥不对、信箱不对,或者被改过)") from None
        msg = json.loads(body)
        now = self._now()
        if msg.get("kind") != kind:
            raise SealError("种类对不上")
        skew = now - msg["ts"] / 1000
        if abs(skew) > WINDOW_S:
            raise SealError(f"时间戳超出范围(差 {skew:.1f} 秒)")
        for n, t in list(self._seen.items()):  # 早就过了时间范围的 nonce 不用再记
            if now - t > 2 * WINDOW_S:
                del self._seen[n]
        if nonce in self._seen:
            raise SealError("重放(这封信已经收过)")
        if expect_sid is not None and msg.get("sid") != expect_sid:
            raise SealError("这是给另一次连接的回信")
        self._seen[nonce] = now
        msg["skew_s"] = round(skew, 3)
        return msg
