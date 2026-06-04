"""服务器持久实例 ID(slice 3a)。

首次启动生成一个 UUID 存 data/instance.json,之后进程重启 / IP 变都不变。
用途(见 tiered §5.1):手机配对时存下此 id,连接按 id 校验/重解析 —— 只认身份不认 IP,
解 IP 漂移 + 同网多服务器防串台。
"""
from __future__ import annotations

import json
import uuid
from pathlib import Path


def load_or_create_instance_id(data_dir: Path) -> str:
    """读 data/instance.json 的 id;没有或损坏则新建一个 32 位 hex UUID。"""
    p = data_dir / "instance.json"
    if p.exists():
        try:
            iid = json.loads(p.read_text(encoding="utf-8")).get("id")
            if isinstance(iid, str) and iid:
                return iid
        except (json.JSONDecodeError, OSError):
            pass
    iid = uuid.uuid4().hex
    p.write_text(json.dumps({"id": iid}), encoding="utf-8")
    return iid
