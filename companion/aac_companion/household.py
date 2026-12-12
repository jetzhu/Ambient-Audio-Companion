"""成员和设备(几个人共用一台电脑,docs/household-design.md 第 3、5、16 节)。

    data/people.json    成员:id、名字、建立时间
    data/devices.json   设备:id、属于哪个成员、名字、钥匙、建立时间、作废时间
    data/devices-seen.json  每台设备最后一次连上来的时间(只有前门写,和上面两个分开,免得和管理命令抢着写)

- **每台设备一把钥匙**(32 字节随机数,电脑上生成)。从它推出(HKDF-SHA256,和直连同一个 salt):
  `device/id` → 设备 id;`http/token` → 局域网 / Tailscale / 公网 HTTPS 上的 bearer token;
  直连用的信箱名、封信密钥、中继预共享密钥照旧(link/sealing.py)。一把钥匙管所有的路。
- **"是谁"只从钥匙来**:前门和直连服务按钥匙认出设备,再得出成员;请求里不接受"我是谁"的字段。
- **旧式钥匙**(从升级前的配置迁过来的):PIN 配对发的 token,和整台电脑共用的直连密钥。照旧有效,`devices list` 里标出来;
  共用的那把在,"丢一部手机要全部换码"的问题就还在。
- 管理只在电脑上敲命令(admin.py);文件只有自己能读,写的时候先写临时文件再改名,读的一方按修改时间重读,
  所以作废一台设备以后,正在跑的前门和直连服务几秒内就不再认它。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import socket
import stat
import time
import uuid
from dataclasses import asdict, dataclass, field, fields
from datetime import datetime, timezone
from pathlib import Path

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

SALT = b"p2plink-proto/v1"       # 和 link/sealing.py 一样:同一把钥匙,不同的标签
FORMAT = 1
KIND_PHONE = "phone"
LEGACY_TOKEN = "legacy-token"     # 升级前 PIN 配对发的 token
LEGACY_LINK = "legacy-link"       # 升级前整台电脑共用的直连密钥
KIND_TICKET = "pair-ticket"       # 网页开的申请门票(13.5 方式二):只许走 /v1/pair/…,claim_by 到了就失效


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def new_key() -> str:
    """一把新的设备钥匙:32 个随机字节,base64url、不带填充(和直连的配对密钥同一个样子)。"""
    return base64.urlsafe_b64encode(os.urandom(32)).decode().rstrip("=")


def _decode_key(text: str) -> bytes:
    raw = base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
    if len(raw) < 32:
        raise ValueError("设备钥匙至少 32 字节")
    return raw


def _derive(key_text: str, label: bytes) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=SALT, info=label).derive(_decode_key(key_text))


def device_id_of(key_text: str) -> str:
    """设备 id:两头各自从钥匙算出来,不用另外传。"""
    return _derive(key_text, b"device/id").hex()[:32]


def http_token_of(key_text: str) -> str:
    """这台设备在 HTTPS 上用的 bearer token。"""
    return base64.urlsafe_b64encode(_derive(key_text, b"http/token")).decode().rstrip("=")


@dataclass
class Person:
    id: str
    name: str
    created: str


@dataclass
class Device:
    id: str
    person: str
    name: str
    kind: str = KIND_PHONE            # phone | legacy-token | legacy-link
    key: str | None = None            # 设备钥匙(legacy-token 没有)
    token: str | None = None          # 只有 legacy-token 有:升级前发的 token 原文
    created: str = field(default_factory=now_iso)
    revoked: str | None = None
    claim_by: float | None = None     # 设备码发出去以后要在这之前(epoch 秒)第一次连上来,不然作废;连上过就是 None

    @property
    def legacy(self) -> bool:
        return self.kind in (LEGACY_TOKEN, LEGACY_LINK)

    @property
    def unclaimed_expired(self) -> bool:
        """发了码,到时候还没有手机拿它连上来:这个码不再认(扫过屏幕、留在终端历史里的码不会一直有效)。"""
        return self.claim_by is not None and time.time() > self.claim_by

    @property
    def active(self) -> bool:
        return self.revoked is None and not self.unclaimed_expired

    def http_token(self) -> str | None:
        if self.kind == LEGACY_TOKEN:
            return self.token
        return http_token_of(self.key) if self.key else None


def _write_private(path: Path, obj) -> None:
    """只有自己能读;先写临时文件再改名,读的一方不会读到写了一半的文件。"""
    tmp = path.with_name(path.name + f".tmp{os.getpid()}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, stat.S_IRUSR | stat.S_IWUSR)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


class _FileLock:
    """几个进程(前门、直连服务、管理命令)可能同时第一次启动:迁移和改名单时互斥。"""

    def __init__(self, path: Path):
        self.path = path
        self.fd = None

    def __enter__(self):
        self.fd = os.open(self.path, os.O_RDWR | os.O_CREAT, stat.S_IRUSR | stat.S_IWUSR)
        try:
            import fcntl
            fcntl.flock(self.fd, fcntl.LOCK_EX)
        except ImportError:  # Windows
            import msvcrt
            msvcrt.locking(self.fd, msvcrt.LK_LOCK, 1)
        return self

    def __exit__(self, *exc):
        try:
            import fcntl
            fcntl.flock(self.fd, fcntl.LOCK_UN)
        except ImportError:
            import msvcrt
            msvcrt.locking(self.fd, msvcrt.LK_UNLCK, 1)
        os.close(self.fd)


class Registry:
    """成员和设备。读的一方调 [refresh](只看一下文件修改时间,便宜),管理命令改完马上生效。"""

    def __init__(self, data_dir: Path, computer_name: str | None = None):
        self.dir = data_dir
        self.dir.mkdir(parents=True, exist_ok=True)
        self.people_path = data_dir / "people.json"
        self.devices_path = data_dir / "devices.json"
        self.seen_path = data_dir / "devices-seen.json"
        self._lock_path = data_dir / ".registry.lock"
        self._stamp: tuple = ()
        self.people: dict[str, Person] = {}
        self.devices: dict[str, Device] = {}
        self._by_token: dict[str, str] = {}      # http token → 设备 id(只含有效的)
        with _FileLock(self._lock_path):
            if not self.people_path.exists():
                self._migrate(computer_name or _hostname())
        self.refresh(force=True)

    # ---- 读 ----
    def _file_stamp(self) -> tuple:
        out = []
        for p in (self.people_path, self.devices_path):
            try:
                st = p.stat()
                out.append((st.st_mtime_ns, st.st_size, st.st_ino))
            except FileNotFoundError:
                out.append(None)
        return tuple(out)

    def refresh(self, force: bool = False) -> bool:
        """文件变了就重读。返回有没有重读。"""
        stamp = self._file_stamp()
        if not force and stamp == self._stamp:
            return False
        people = json.loads(self.people_path.read_text(encoding="utf-8")) if self.people_path.exists() else {}
        devices = json.loads(self.devices_path.read_text(encoding="utf-8")) if self.devices_path.exists() else {}
        self.people = {p["id"]: Person(**p) for p in people.get("people", [])}
        known = {f.name for f in fields(Device)}       # 新版本多写的字段,老版本读的时候跳过
        self.devices = {d["id"]: Device(**{k: v for k, v in d.items() if k in known}) for d in devices.get("devices", [])}
        self._by_token = {}
        for d in self.devices.values():
            if d.active and d.person in self.people:
                tok = d.http_token()
                if tok:
                    self._by_token[tok] = d.id
        self._stamp = stamp
        return True

    def device_by_token(self, token: str | None) -> tuple[Device, Person] | None:
        """bearer token → (设备, 成员);作废的、成员不在了的都不认。比较不泄露时间。"""
        if not token:
            return None
        self.refresh()
        found = None
        for tok, dev_id in self._by_token.items():
            if hmac.compare_digest(tok.encode(), token.encode()):
                found = dev_id
        return self._active(found)

    def device_by_id(self, device_id: str | None) -> tuple[Device, Person] | None:
        self.refresh()
        return self._active(device_id)

    def _active(self, device_id: str | None) -> tuple[Device, Person] | None:
        d = self.devices.get(device_id or "")
        if d is None or not d.active or d.person not in self.people:
            return None
        return d, self.people[d.person]

    def link_devices(self) -> list[Device]:
        """要在碰头点上等着的设备:有钥匙、没作废、成员还在。"""
        self.refresh()
        return [d for d in self.devices.values() if d.key and d.active and d.person in self.people]

    def find_person(self, ref: str) -> Person | None:
        """按名字或 id(的开头,至少 4 位)找成员。"""
        self.refresh()
        exact = [p for p in self.people.values() if p.name == ref]
        if len(exact) == 1:
            return exact[0]
        if len(ref) >= 4:
            by_id = [p for p in self.people.values() if p.id.startswith(ref)]
            if len(by_id) == 1:
                return by_id[0]
        return None

    def find_device(self, ref: str) -> Device | None:
        self.refresh()
        exact = [d for d in self.devices.values() if d.name == ref and d.active]
        if len(exact) == 1:
            return exact[0]
        if len(ref) >= 4:
            by_id = [d for d in self.devices.values() if d.id.startswith(ref)]
            if len(by_id) == 1:
                return by_id[0]
        return None

    # ---- 写(管理命令、PIN 配对) ----
    def _save(self) -> None:
        _write_private(self.people_path, {"format": FORMAT, "people": [asdict(p) for p in self.people.values()]})
        _write_private(self.devices_path, {"format": FORMAT, "devices": [asdict(d) for d in self.devices.values()]})
        self.refresh(force=True)

    def add_person(self, name: str) -> Person:
        name = name.strip()
        if not name:
            raise ValueError("名字不能是空的")
        with _FileLock(self._lock_path):
            self.refresh()
            if any(p.name == name for p in self.people.values()):
                raise ValueError(f"已经有叫「{name}」的成员了")
            p = Person(uuid.uuid4().hex, name, now_iso())
            self.people[p.id] = p
            self._save()
            return p

    def add_device(self, person_id: str, name: str, kind: str = KIND_PHONE,
                   claim_within_s: float | None = None) -> tuple[Device, str]:
        """加一台设备,返回 (设备, 钥匙)。钥匙只在这时候给出去(装进设备码或 PIN 配对的应答)。
        claim_within_s:给了就要在这么多秒内有手机拿它第一次连上来,不然这台设备作废(设备码用的;PIN 配对当场就连着,不用)。"""
        with _FileLock(self._lock_path):
            self.refresh()
            if person_id not in self.people:
                raise ValueError("没有这个成员")
            key = new_key()
            d = Device(device_id_of(key), person_id, name.strip() or "手机", kind=kind, key=key,
                       claim_by=time.time() + claim_within_s if claim_within_s else None)
            self.devices[d.id] = d
            self._save()
            return d, key

    def add_ticket(self, person_id: str, valid_s: float) -> tuple[Device, str]:
        """网页上「让新手机来申请」开的门票。它不是这个人的设备:前门只许它申请,别的一律不认。"""
        return self.add_device(person_id, "申请门票", kind=KIND_TICKET, claim_within_s=valid_s)

    def phones_of(self, person_id: str) -> list[Device]:
        """这个人在用的设备(不算门票)。"""
        self.refresh()
        return [d for d in self.devices.values() if d.person == person_id and d.active and d.kind != KIND_TICKET]

    def mark_claimed(self, device_id: str) -> None:
        """这台设备第一次连上来了:不再有「到时候没人认就作废」。只有前门在认出设备时调。"""
        with _FileLock(self._lock_path):
            self.refresh()
            d = self.devices.get(device_id)
            if d is not None and d.claim_by is not None and d.active and d.kind != KIND_TICKET:
                d.claim_by = None
                self._save()

    def revoke_device(self, device_id: str) -> Device:
        with _FileLock(self._lock_path):
            self.refresh()
            d = self.devices.get(device_id)
            if d is None:
                raise ValueError("没有这台设备")
            if d.revoked is None:
                d.revoked = now_iso()
                self._save()
            return d

    def remove_person(self, person_id: str) -> tuple[Person, int]:
        """先作废这个成员的全部设备,再从名单里去掉。返回 (成员, 作废了几台)。
        归档不在这里删:admin.py 的 people remove 先导出(要的话)、抹掉归档,最后才调这里。"""
        with _FileLock(self._lock_path):
            self.refresh()
            p = self.people.get(person_id)
            if p is None:
                raise ValueError("没有这个成员")
            n = 0
            for d in self.devices.values():
                if d.person == person_id and d.revoked is None:
                    d.revoked = now_iso()
                    n += 1
            del self.people[person_id]
            self._save()
            return p, n

    # ---- 最后一次连上来的时间(只有前门写) ----
    def mark_seen(self, device_id: str, min_interval_s: float = 600) -> None:
        try:
            seen = json.loads(self.seen_path.read_text(encoding="utf-8")) if self.seen_path.exists() else {}
        except (json.JSONDecodeError, OSError):
            seen = {}
        last = seen.get(device_id, {}).get("t", 0)
        if time.time() - last < min_interval_s:
            return
        seen[device_id] = {"t": time.time(), "at": now_iso()}
        _write_private(self.seen_path, seen)

    def last_seen(self) -> dict[str, str]:
        try:
            seen = json.loads(self.seen_path.read_text(encoding="utf-8")) if self.seen_path.exists() else {}
        except (json.JSONDecodeError, OSError):
            return {}
        return {k: v.get("at", "") for k, v in seen.items()}

    # ---- 从升级前的配置迁过来(HH-11) ----
    def _migrate(self, computer_name: str) -> None:
        """第一次以新版本启动:建一个成员(名字取电脑的名字),把已有的 PIN 配对设备和共用的直连密钥挂在这个成员名下。
        没有旧配置时也建这个成员:只有一部手机的人升级以后不该有任何感觉。"""
        person = Person(uuid.uuid4().hex, computer_name, now_iso())
        devices: list[Device] = []
        paired = self.dir / "paired.json"
        if paired.exists():
            try:
                for d in json.loads(paired.read_text(encoding="utf-8")).get("devices", []):
                    tok = d.get("token")
                    if tok:
                        dev_id = "t" + hashlib.sha256(tok.encode()).hexdigest()[:31]
                        devices.append(Device(dev_id, person.id, str(d.get("device_name") or "手机"), kind=LEGACY_TOKEN,
                                              token=tok, created=str(d.get("paired_at_iso") or now_iso())))
            except (json.JSONDecodeError, OSError, AttributeError):
                pass
        link_secret = self.dir / "link_secret.txt"
        if link_secret.exists():
            secret = link_secret.read_text().strip()
            if secret:
                devices.append(Device(device_id_of(secret), person.id, "升级前的直连码", kind=LEGACY_LINK, key=secret))
        self.people = {person.id: person}
        self.devices = {d.id: d for d in devices}
        _write_private(self.devices_path, {"format": FORMAT, "devices": [asdict(d) for d in devices]})
        _write_private(self.people_path, {"format": FORMAT, "people": [asdict(person)]})


def _hostname() -> str:
    try:
        return socket.gethostname() or "这台电脑"
    except OSError:
        return "这台电脑"
