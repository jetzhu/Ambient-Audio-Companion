"""网页上加手机(HH-22,docs/household-design.md 13.5 方式二):新手机申请、网页上批准,中间核对一个 6 位数字。

- 网页开一张**门票**:household 里一台 kind=pair-ticket 的设备,10 分钟,前门只许它走 /v1/pair/…。
  直连服务照常替它在碰头点上等着,所以碰头点不用改。门票被人拍到也没用:批准之前什么都不建。
- 手机经直连:commit(名字、型号、H(公钥‖n_p))→ 电脑回 n_c → reveal(公钥、n_p)→ 两边都算出同一个数字。
  先承诺再交换随机数(和蓝牙的数字比对一样):别人拿到门票,也没法在知道 n_c 之前凑出同一个数字。
- 人在网页上看两个数字一样,批准(要先再过一道,见 web.py)。电脑建设备,把设备码用手机的公钥封起来交给它;
  中间有人冒充两头(知道门票就能)也拆不开。

这里只放算法和内存里的申请簿;门票设备、网页接口、手机接口在 household.py / web.py / server.py。
"""
from __future__ import annotations

import base64
import hashlib
import os
import secrets
import threading
import time
from dataclasses import dataclass, field

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

TICKET_S = 10 * 60              # 门票多久有效
MAX_REQUESTS = 5                # 一张门票最多收几个申请(有人拿着门票狂发)
COMMIT_LABEL = b"aac-pair-v1/commit"
NUMBER_LABEL = b"aac-pair-v1/number"
SEAL_LABEL = b"aac-pair-v1/seal"


def b64(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def unb64(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def commitment(pub: bytes, n_p: bytes) -> bytes:
    return hashlib.sha256(COMMIT_LABEL + pub + n_p).digest()


def number(pub: bytes, n_p: bytes, n_c: bytes) -> str:
    """手机上和网页上显示的 6 位数字。"""
    h = hashlib.sha256(NUMBER_LABEL + pub + n_p + n_c).digest()
    return f"{int.from_bytes(h[:4], 'big') % 1_000_000:06d}"


def _seal_key(shared: bytes, pub: bytes, epub: bytes) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=None, info=SEAL_LABEL + pub + epub).derive(shared)


def seal(code: str, pub: bytes) -> dict:
    """设备码用手机的 X25519 公钥封起来:临时钥匙做 ECDH,HKDF-SHA256 出 AES-256-GCM 的钥匙。"""
    e = X25519PrivateKey.generate()
    epub = e.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    key = _seal_key(e.exchange(X25519PublicKey.from_public_bytes(pub)), pub, epub)
    nonce = os.urandom(12)
    ct = AESGCM(key).encrypt(nonce, code.encode(), SEAL_LABEL)
    return {"epk": b64(epub), "nonce": b64(nonce), "ct": b64(ct)}


def open_sealed(sealed: dict, priv: X25519PrivateKey) -> str:
    """手机那头做的事(测试用;手机上是 PairCrypto.kt)。"""
    pub = priv.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    epub = unb64(sealed["epk"])
    key = _seal_key(priv.exchange(X25519PublicKey.from_public_bytes(epub)), pub, epub)
    return AESGCM(key).decrypt(unb64(sealed["nonce"]), unb64(sealed["ct"]), SEAL_LABEL).decode()


@dataclass
class Request:
    id: str
    name: str
    model: str
    commit: bytes
    n_c: bytes
    at: float = field(default_factory=time.time)
    pub: bytes | None = None
    number: str | None = None
    state: str = "committed"            # committed → ready(数字有了) → approved / rejected
    sealed: dict | None = None
    device_id: str | None = None        # 批准后建的那台设备


@dataclass
class Ticket:
    device_id: str                      # 门票设备的 id
    pid: str
    until: float
    requests: dict[str, Request] = field(default_factory=dict)
    done: bool = False                  # 批准过一个(或取消了):不再收新的申请


class PairBook:
    """内存里的申请簿。前门重启就没了(门票设备在名单里,也就作废了 —— 见 server.py 启动时的清理)。"""

    def __init__(self, now=time.time):
        self.now = now
        self.lock = threading.Lock()
        self.tickets: dict[str, Ticket] = {}            # 门票设备 id → Ticket

    def open(self, pid: str, device_id: str, until: float) -> None:
        with self.lock:
            self.tickets[device_id] = Ticket(device_id, pid, until)

    def ticket_of(self, pid: str) -> Ticket | None:
        with self.lock:
            live = [t for t in self.tickets.values() if t.pid == pid and t.until > self.now()]
            return max(live, key=lambda t: t.until) if live else None

    def drop(self, device_id: str) -> Ticket | None:
        with self.lock:
            return self.tickets.pop(device_id, None)

    def commit(self, device_id: str, name: str, model: str, commit: bytes) -> Request:
        with self.lock:
            t = self.tickets.get(device_id)
            if t is None or t.until <= self.now() or t.done:
                raise ValueError("ticket_closed")
            if len(commit) != 32:
                raise ValueError("bad_commit")
            if len(t.requests) >= MAX_REQUESTS:
                raise ValueError("too_many")
            r = Request(secrets.token_urlsafe(9), name[:40], model[:60], commit, os.urandom(16))
            t.requests[r.id] = r
            return r

    def reveal(self, device_id: str, rid: str, pub: bytes, n_p: bytes) -> Request:
        with self.lock:
            t = self.tickets.get(device_id)
            r = t.requests.get(rid) if t else None
            if r is None or r.state != "committed" or t.until <= self.now():
                raise ValueError("no_request")
            if len(pub) != 32 or len(n_p) != 16 or not secrets.compare_digest(commitment(pub, n_p), r.commit):
                r.state = "rejected"                     # 亮出来的和承诺的对不上:这个申请作废
                raise ValueError("bad_reveal")
            r.pub, r.number, r.state = pub, number(pub, n_p, r.n_c), "ready"
            return r

    def find(self, pid: str, rid: str) -> tuple[Ticket, Request] | None:
        with self.lock:
            for t in self.tickets.values():
                if t.pid == pid and rid in t.requests:
                    return t, t.requests[rid]
        return None

    def approve(self, pid: str, rid: str, code_for) -> Request:
        """code_for(请求) → (设备码, 设备 id):由调用的人建设备;这里锁着,保证一张门票只批一个。"""
        with self.lock:
            hit = next(((t, t.requests[rid]) for t in self.tickets.values() if t.pid == pid and rid in t.requests), None)
            if hit is None:
                raise ValueError("no_request")
            t, r = hit
            if t.done or r.state != "ready" or t.until <= self.now():
                raise ValueError("not_ready")
            code, device_id = code_for(r)
            r.sealed, r.state, r.device_id = seal(code, r.pub), "approved", device_id
            t.done = True
            for other in t.requests.values():
                if other is not r and other.state in ("committed", "ready"):
                    other.state = "rejected"
            return r

    def reject(self, pid: str, rid: str) -> None:
        with self.lock:
            for t in self.tickets.values():
                if t.pid == pid and rid in t.requests:
                    t.requests[rid].state = "rejected"
                    return
        raise ValueError("no_request")

    def result(self, device_id: str, rid: str) -> Request | None:
        with self.lock:
            t = self.tickets.get(device_id)
            return t.requests.get(rid) if t else None

    def tickets_for_device(self, device_id: str) -> list[str]:
        """批准时建的那台设备 → 它的门票(那部手机连上来以后门票就作废)。"""
        with self.lock:
            hit = [k for k, tk in self.tickets.items() if any(r.device_id == device_id for r in tk.requests.values())]
            for k in hit:
                self.tickets.pop(k, None)
            return hit

    def expired_tickets(self) -> list[str]:
        """过期的门票(调用的人去名单里作废它们)。"""
        with self.lock:
            gone = [k for k, t in self.tickets.items() if t.until <= self.now()]
            for k in gone:
                self.tickets.pop(k, None)
            return gone
