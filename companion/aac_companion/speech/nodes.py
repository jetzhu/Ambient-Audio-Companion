"""这台电脑登记过的语音节点(docs/speech-service-design.md 4.2、6.7、12.4)。

    data/speech-nodes.sealed     节点名单。**里面有节点钥匙**:用电脑的主密钥(archive.key)封着,和 mail.sealed 一个封法,0600。
                                 前门按文件的修改时间重读,所以 `aac speech nodes …` 在另一个进程里改了,前门几秒内照新的走。

一条记录:节点的实例 id(节点码里的 `c`)、名字、钥匙、地址、是不是本机节点、封不封(auto / off;on 要等 S1)、开着没有、
这台电脑在节点上叫什么(节点码里的 `n`,`clientName`)。钥匙推出来的 token、电脑在节点上的编号都是现算的,不存、不印、不进日志。

**这一版只有本机节点、只有不封的路(6.7)**:地址只收 `http://` 加字面的回环地址加端口(`localhost` 这种名字不认,
因为名字可以被改到别处);每次发之前再查一遍"是本机节点、地址全是回环、没要求封"(may_send_unsealed)。
"""
from __future__ import annotations

import base64
import ipaddress
import json
import logging
import os
import threading
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path
from urllib.parse import urlsplit

from aac_speech_proto.messages import client_id_of, http_token_of, unb64u

from ..archive import _master_key, _open, _seal, _write_private

log = logging.getLogger("aac.speech")

FILE = "speech-nodes.sealed"
AAD = "speech-nodes"
FORMAT = 1
CODE_PREFIX = "aacspeech1."
SEALS = ("auto", "off")            # "on" 要等 S1(封着的路)


class NodeCodeError(ValueError):
    """节点码不对。消息是固定的一句话,不带码的任何一截。"""


class NodeBookError(ValueError):
    """改名单时参数不对(给人看的一句话)。"""


@dataclass
class NodeRecord:
    id: str
    name: str
    key: str = field(repr=False)           # 节点钥匙:不进 repr、不印、不进日志
    addresses: list[str] = field(default_factory=list)
    local: bool = True
    seal: str = "auto"
    enabled: bool = True
    created_at: int = 0
    client_name: str = ""

    @property
    def token(self) -> str:
        return http_token_of(self.key)

    @property
    def client_id(self) -> str:
        return client_id_of(self.key)

    def to_json(self) -> dict:
        d = asdict(self)
        return {"id": d["id"], "name": d["name"], "key": d["key"], "addresses": d["addresses"], "local": d["local"],
                "seal": d["seal"], "enabled": d["enabled"], "createdAt": d["created_at"], "clientName": d["client_name"]}

    @staticmethod
    def from_json(d: dict) -> "NodeRecord":
        return NodeRecord(id=str(d["id"]), name=str(d.get("name") or ""), key=str(d["key"]),
                          addresses=[str(a) for a in d.get("addresses") or []], local=bool(d.get("local")),
                          seal=str(d.get("seal") or "auto"), enabled=bool(d.get("enabled", True)),
                          created_at=int(d.get("createdAt") or 0), client_name=str(d.get("clientName") or ""))


# ---- 地址 ----

def loopback_http_url(u: object) -> str | None:
    """只收 `http://<字面的回环地址>:<端口>`(可以带一个结尾的 /);别的一律 None。返回整理过的写法。"""
    if not isinstance(u, str) or len(u) > 200:
        return None
    try:
        p = urlsplit(u)
        port = p.port
    except ValueError:
        return None
    if p.scheme != "http" or p.username is not None or p.password is not None or p.query or p.fragment:
        return None
    if p.path not in ("", "/") or port is None or not 0 < port < 65536:
        return None
    host = p.hostname or ""
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return None                        # localhost 这种名字不认(6.7)
    if not ip.is_loopback:
        return None
    return f"http://[{ip}]:{port}" if ip.version == 6 else f"http://{ip}:{port}"


def may_send_unsealed(rec: NodeRecord) -> bool:
    """不封的请求能不能发给它:本机节点、地址全是回环、没要求封。每次发之前查(6.7)。"""
    return bool(rec.local and rec.addresses and all(loopback_http_url(a) for a in rec.addresses) and rec.seal != "on")


# ---- 本机节点码(aac-speech enrol --local 写的 local-enrol.code) ----

def parse_local_code(text: str, now_ms: int | None = None) -> dict:
    """读本机节点码。返回 {"u": [地址], "k": 钥匙, "c": 节点实例 id, "n": 这台电脑在节点上的名字, "claimBy": 毫秒}。
    不对就抛 NodeCodeError(固定的一句,不带码的任何一截)。"""
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    t = (text or "").strip()
    if not t.startswith(CODE_PREFIX):
        raise NodeCodeError("这不是本机节点码(要 aac-speech enrol --local 写的那个文件)")
    try:
        d = json.loads(unb64u(t[len(CODE_PREFIX):]))
    except Exception:  # noqa: BLE001  base64、JSON、编码哪一样不对都一样
        raise NodeCodeError("节点码读不懂(文件坏了?在节点上再跑一次 aac-speech enrol --local)") from None
    if not isinstance(d, dict) or d.get("local") is not True:
        raise NodeCodeError("这不是本机节点码(远程节点的登记要等 S7)")
    claim_by = d.get("claimBy")
    if isinstance(claim_by, bool) or not isinstance(claim_by, int):
        raise NodeCodeError("节点码读不懂(没有作废时间)")
    if claim_by <= now_ms:
        raise NodeCodeError("节点码过期了(15 分钟),在节点上再跑一次 aac-speech enrol --local")
    k = d.get("k")
    try:
        ok_key = isinstance(k, str) and len(unb64u(k)) == 32
    except Exception:  # noqa: BLE001
        ok_key = False
    if not ok_key:
        raise NodeCodeError("节点码里的钥匙不对(在节点上再跑一次 aac-speech enrol --local)")
    c = d.get("c")
    if not isinstance(c, str) or not c.strip() or len(c) > 64:
        raise NodeCodeError("节点码里没有节点的编号")
    u = d.get("u")
    if not isinstance(u, list) or not u:
        raise NodeCodeError("节点码里没有地址")
    addrs = []
    for a in u:
        n = loopback_http_url(a)
        if n is None:
            raise NodeCodeError("节点码里的地址不是本机的回环地址(本机节点只收 http://127.0.0.1:端口 这种)")
        addrs.append(n)
    n = d.get("n")
    return {"u": addrs, "k": k, "c": c.strip(), "n": str(n)[:60] if isinstance(n, str) else "", "claimBy": claim_by}


# ---- 名单 ----

class NodeBook:
    """data/speech-nodes.sealed。读的一方按 (修改时间, 大小) 重读;打不开(钥匙不对、坏了)当成空名单,error = "unreadable"。"""

    def __init__(self, data_dir: Path):
        self.data_dir = Path(data_dir)
        self.path = self.data_dir / FILE
        self._stamp: tuple[int, int] | None = None
        self._nodes: list[NodeRecord] = []
        self.error: str | None = None
        self._lock = threading.Lock()

    def _stat(self) -> tuple[int, int] | None:
        try:
            st = self.path.stat()
        except FileNotFoundError:
            return None
        return (st.st_mtime_ns, st.st_size)

    def nodes(self) -> list[NodeRecord]:
        with self._lock:
            stamp = self._stat()
            if stamp != self._stamp or (stamp is None and self._nodes):
                self._nodes, self.error = self._read(stamp)
                self._stamp = stamp
            return list(self._nodes)

    def active(self) -> list[NodeRecord]:
        return [n for n in self.nodes() if n.enabled]

    def _read(self, stamp) -> tuple[list[NodeRecord], str | None]:
        if stamp is None:
            return [], None
        try:
            t = self.path.read_text().strip()
            blob = base64.urlsafe_b64decode(t + "=" * (-len(t) % 4))
            d = json.loads(_open(_master_key(self.data_dir), blob, AAD))
            if d.get("format") != FORMAT:
                raise ValueError("format")
            return [NodeRecord.from_json(x) for x in d.get("nodes") or []], None
        except Exception as e:  # noqa: BLE001  只记类型名
            log.warning("节点名单打不开(%s):当成没有节点", type(e).__name__)
            return [], "unreadable"

    def _save(self, nodes: list[NodeRecord]) -> None:
        self.data_dir.mkdir(parents=True, exist_ok=True)
        blob = _seal(_master_key(self.data_dir), json.dumps({"format": FORMAT, "nodes": [n.to_json() for n in nodes]},
                                                            ensure_ascii=False).encode(), AAD)
        _write_private(self.path, base64.urlsafe_b64encode(blob).decode() + "\n")
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass
        with self._lock:
            self._stamp = None                 # 下次读重读

    def _editable(self) -> list[NodeRecord]:
        nodes = self.nodes()
        if self.error:
            raise NodeBookError("节点名单打不开(主密钥换过?文件坏了?):不改它。要重来就删掉 data/speech-nodes.sealed 再登记")
        return nodes

    def add(self, rec: NodeRecord) -> bool:
        """加一条;同一个节点(同一个 id)再登记就换掉原来的。返回是不是换掉了一条。"""
        nodes = self._editable()
        replaced = any(n.id == rec.id for n in nodes)
        nodes = [n for n in nodes if n.id != rec.id] + [rec]
        self._save(nodes)
        return replaced

    def find(self, ref: str) -> NodeRecord:
        """按名字,或者编号的前几位(至少 4 位)找。找不到、找到好几个都抛 NodeBookError。"""
        ref = (ref or "").strip()
        nodes = self.nodes()
        hits = [n for n in nodes if n.name == ref]
        if not hits and len(ref) >= 4:
            hits = [n for n in nodes if n.id.startswith(ref)]
        if not hits:
            raise NodeBookError(f"没有叫「{ref}」的节点(aac speech nodes list 看名单)")
        if len(hits) > 1:
            raise NodeBookError(f"「{ref}」对得上好几个节点:用编号的前几位")
        return hits[0]

    def set(self, ref: str, enabled: bool | None = None, address: str | None = None, seal: str | None = None) -> NodeRecord:
        nodes = self._editable()
        rec = self.find(ref)
        if seal is not None:
            if seal == "on":
                raise NodeBookError("封着的请求要等 S1;本机节点现在只能不封")
            if seal not in SEALS:
                raise NodeBookError("--seal 只能是 auto 或 off")
            rec.seal = seal
        if address is not None:
            a = loopback_http_url(address)
            if a is None:
                raise NodeBookError("本机节点只收回环地址(http://127.0.0.1:端口);要用别的机器,删掉再当远程节点登记(远程节点 S7 才有)")
            rec.addresses = [a]
        if enabled is not None:
            rec.enabled = enabled
        self._save([rec if n.id == rec.id else n for n in nodes])
        return rec

    def remove(self, ref: str) -> NodeRecord:
        nodes = self._editable()
        rec = self.find(ref)
        self._save([n for n in nodes if n.id != rec.id])
        return rec
