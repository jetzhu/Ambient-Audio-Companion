"""节点上的名单:哪几台电脑能用这个节点(docs/speech-service-design.md 4.2、6.4)。

- `data/clients.json`:每台电脑的编号、名字、节点钥匙、是不是本机登记的(`local`)、包法(`wrap`)。**这个文件是钥匙**,只有服务的账号能读(0600)。
- `data/instance.json`:节点的实例 id(随机,不敏感)。
- `enrol --local`(4.2):生成一把节点钥匙,写进名单(`local: true`),再把节点码写进 `data/local-enrol.code`(0600),
  给电脑上的 `aac speech nodes add-local` 读(那一头是 S4)。屏幕上只印文件的路径,不印钥匙也不印 token。
  这个文件 15 分钟作废:到时服务自己删掉它;到时还没有被用过(没有一次认得出的请求)的那条记录也一起作废。
- 认人:请求头里的 bearer token 和每台电脑从钥匙推出来的 token 逐个做常数时间比较。token 只管认人,不管授权(5.1)。
- 写文件先写临时文件再改名;读的一方按修改时间重读,所以在命令行里改了名单,正在跑的服务几秒内就照新的走。
  Windows 上 `chmod` 不起作用,那边要靠安装脚本用 `icacls` 收紧数据目录(12.2,S11)。
"""
from __future__ import annotations

import hmac
import json
import os
import secrets
import time
from dataclasses import dataclass
from pathlib import Path

from aac_speech_proto.messages import b64u, client_id_of, http_token_of, new_node_key

FORMAT = 1
CODE_PREFIX = "aacspeech1."


def now_ms() -> int:
    return int(time.time() * 1000)


def write_private(path: Path, text: str) -> None:
    """只有自己能读的文件:先写临时文件(0600)再改名。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + f".tmp{os.getpid()}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(text)
            f.flush()
            os.fsync(f.fileno())
    except BaseException:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise
    try:
        os.chmod(tmp, 0o600)
    except OSError:
        pass
    os.replace(tmp, path)


def instance_id(data_dir: Path) -> str:
    p = data_dir / "instance.json"
    try:
        return json.loads(p.read_text())["id"]
    except (OSError, ValueError, KeyError):
        iid = secrets.token_hex(8)
        data_dir.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps({"id": iid}))
        return iid


@dataclass
class Client:
    id: str
    name: str
    key: str
    local: bool
    created: int
    claim_by: int | None
    claimed: bool
    token: str


class ClientStore:
    def __init__(self, data_dir: Path):
        self.data_dir = Path(data_dir)
        self.path = self.data_dir / "clients.json"
        self.code_path = self.data_dir / "local-enrol.code"
        self._mtime: float | None = None
        self._clients: list[Client] = []

    # ---- 读写 ----
    def _read_raw(self) -> list[dict]:
        try:
            d = json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return []
        if d.get("format") != FORMAT:
            raise ValueError("clients.json 的格式不认识")
        return list(d.get("clients") or [])

    def _write_raw(self, rows: list[dict]) -> None:
        write_private(self.path, json.dumps({"format": FORMAT, "clients": rows}, ensure_ascii=False, indent=1))
        self._mtime = None

    def reload(self) -> list[Client]:
        try:
            m = self.path.stat().st_mtime_ns
        except FileNotFoundError:
            m = None
        if m != self._mtime:
            rows = self._read_raw()
            self._clients = [Client(id=r["id"], name=r.get("name", ""), key=r["key"], local=bool(r.get("local")),
                                    created=int(r.get("created", 0)), claim_by=r.get("claimBy"),
                                    claimed=bool(r.get("claimed")), token=http_token_of(r["key"]))
                             for r in rows if r.get("wrap", "file-v1") == "file-v1" and not r.get("revoked")]
            self._mtime = m
        return self._clients

    # ---- 认人 ----
    def by_token(self, token: str) -> Client | None:
        """逐个做常数时间比较;找到也比完,不早退。"""
        found = None
        tb = token.encode()
        for c in self.reload():
            if hmac.compare_digest(c.token.encode(), tb):
                found = c
        return found

    def mark_claimed(self, cid: str) -> None:
        rows = self._read_raw()
        changed = False
        for r in rows:
            if r["id"] == cid and not r.get("claimed"):
                r["claimed"] = True
                changed = True
        if changed:
            self._write_raw(rows)

    # ---- 登记 ----
    def enrol_local(self, name: str, url: str, iid: str, claim_s: int) -> Path:
        """本机登记:新钥匙进名单(local: true),节点码进 local-enrol.code。返回那个文件的路径。"""
        key = new_node_key()
        cid = client_id_of(key)
        rows = self._read_raw()
        claim_by = now_ms() + claim_s * 1000
        rows.append({"id": cid, "name": name, "key": key, "wrap": "file-v1", "local": True,
                     "created": now_ms(), "claimBy": claim_by, "claimed": False})
        self._write_raw(rows)
        code = CODE_PREFIX + b64u(json.dumps({"u": [url], "k": key, "f": None, "c": iid, "n": name,
                                               "local": True, "claimBy": claim_by},
                                              separators=(",", ":")).encode())
        write_private(self.code_path, code + "\n")
        return self.code_path

    def add_ephemeral_local(self, name: str = "selftest") -> str:
        """测试和自测用:直接写一条已认领的本机记录,返回钥匙(不出这个进程)。"""
        key = new_node_key()
        rows = self._read_raw()
        rows.append({"id": client_id_of(key), "name": name, "key": key, "wrap": "file-v1", "local": True,
                     "created": now_ms(), "claimBy": None, "claimed": True})
        self._write_raw(rows)
        return key

    def revoke(self, cid: str) -> bool:
        rows = self._read_raw()
        keep = [r for r in rows if r["id"] != cid]
        if len(keep) != len(rows):
            self._write_raw(keep)
            return True
        return False

    def local_key(self) -> str | None:
        """命令行(status、bench)找本机登记的那把钥匙:同一个账号,读同一个文件。"""
        for c in self.reload():
            if c.local:
                return c.key
        return None

    def prune(self) -> list[str]:
        """到了 claim_by:删掉 local-enrol.code;那时还没认领的记录一起作废。返回作废的编号。"""
        now = now_ms()
        rows = self._read_raw()
        expired = [r for r in rows if r.get("claimBy") and now >= r["claimBy"] and not r.get("claimed")]
        due = any(r.get("claimBy") and now >= r["claimBy"] for r in rows)
        if due and self.code_path.exists():
            try:
                # 文件里的那条到期了才删:同一个文件只放最近一次登记的码
                code_claim = _code_claim_by(self.code_path)
                if code_claim is None or now >= code_claim:
                    self.code_path.unlink()
            except OSError:
                pass
        if expired:
            ids = {r["id"] for r in expired}
            self._write_raw([r for r in rows if r["id"] not in ids])
            return sorted(ids)
        return []


def _code_claim_by(path: Path) -> int | None:
    from aac_speech_proto.messages import unb64u
    try:
        text = path.read_text().strip()
        if not text.startswith(CODE_PREFIX):
            return None
        return int(json.loads(unb64u(text[len(CODE_PREFIX):]))["claimBy"])
    except (OSError, ValueError, KeyError, TypeError):
        return None
