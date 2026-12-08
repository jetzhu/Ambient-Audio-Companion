"""直连码:手机 App 需要的全部东西,打包成一串字,用户复制到 App 的设置里。

    aaclink1.<base64url(JSON {"m": 碰头点地址, "s": 配对密钥, "t": [STUN 地址…], "i": 碰头点的邀请码})>

"i" 可以没有(碰头点不要邀请码时)。有的话手机每次找碰头点都带上它;中继只给带邀请码的用。

**直连码就是钥匙**:拿到它的人能冒充手机连到这台电脑。不要写进日志,不要发到不该看的地方。
手机端是 LinkCode.kt。
"""
from __future__ import annotations

import base64
import json

from .sealing import decode_secret

PREFIX = "aaclink1."


def make(mailbox: str, secret: str, stun: list[str], invite: str | None = None) -> str:
    decode_secret(secret)  # 太短的密钥在这里就拒掉
    fields = {"m": mailbox.rstrip("/"), "s": secret.rstrip("="), "t": list(stun)}
    if invite:
        fields["i"] = invite
    body = json.dumps(fields, separators=(",", ":"))
    return PREFIX + base64.urlsafe_b64encode(body.encode()).decode().rstrip("=")


def parse(code: str) -> dict:
    """返回 {"m", "s", "t"},有邀请码时还有 "i";不是直连码抛 ValueError。"""
    code = code.strip()
    if not code.startswith(PREFIX):
        raise ValueError("不是直连码")
    b = code[len(PREFIX):]
    obj = json.loads(base64.urlsafe_b64decode(b + "=" * (-len(b) % 4)))
    if not isinstance(obj, dict) or not obj.get("m") or not obj.get("s"):
        raise ValueError("直连码里缺东西")
    obj.setdefault("t", [])
    return obj
