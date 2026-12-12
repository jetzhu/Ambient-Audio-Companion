"""直连码 / 设备码:手机 App 需要的全部东西,打包成一串字,用户复制(或扫码)到 App 的设置里。

    aaclink2.<base64url(JSON {"m", "s", "t", "i", "f", 再加 "c": 这台电脑的实例 id, "n": 这台电脑的名字})>
        设备码(2026-12-09 起):`devices add` 给每台设备发一个,"s" 是**这台设备自己的钥匙**(household.py)。
        设备 id 和 HTTPS 上的 token 都从这把钥匙推出来,不另外写进码里。

    aaclink1.<base64url(JSON {"m": 碰头点地址, "s": 配对密钥, "t": [公共的 STUN…], "i": 碰头点的邀请码, "f": [自己的 STUN…]})>

"i" 可以没有(碰头点不要邀请码时)。有的话手机每次找碰头点都带上它;中继只给带邀请码的用。
"t" 是先用的 STUN 服务器(公共的),"f" 是它们一个都问不到时才用的(自己的),没有就不写;怎么挑见 stun.py。

**直连码就是钥匙**:拿到它的人能冒充手机连到这台电脑。不要写进日志,不要发到不该看的地方。
手机端是 LinkCode.kt。
"""
from __future__ import annotations

import base64
import json

from .sealing import decode_secret

PREFIX = "aaclink1."
PREFIX_V2 = "aaclink2."


def make(mailbox: str, secret: str, stun: list[str], invite: str | None = None, stun_own: list[str] | None = None) -> str:
    decode_secret(secret)  # 太短的密钥在这里就拒掉
    fields = {"m": mailbox.rstrip("/"), "s": secret.rstrip("="), "t": list(stun)}
    if invite:
        fields["i"] = invite
    if stun_own:
        fields["f"] = list(stun_own)
    body = json.dumps(fields, separators=(",", ":"))
    return PREFIX + base64.urlsafe_b64encode(body.encode()).decode().rstrip("=")


def make_device_code(mailbox: str, key: str, stun: list[str], invite: str | None, stun_own: list[str] | None,
                     instance_id: str, computer_name: str, pair_ticket: bool = False) -> str:
    """一台设备的设备码。和直连码一样**是钥匙**。pair_ticket=True:网页开的申请门票("p":1),前门只许它申请加手机。"""
    decode_secret(key)
    fields = {"m": mailbox.rstrip("/"), "s": key.rstrip("="), "t": list(stun), "c": instance_id, "n": computer_name}
    if pair_ticket:
        fields["p"] = 1
    if invite:
        fields["i"] = invite
    if stun_own:
        fields["f"] = list(stun_own)
    body = json.dumps(fields, separators=(",", ":"), ensure_ascii=False)
    return PREFIX_V2 + base64.urlsafe_b64encode(body.encode()).decode().rstrip("=")


def parse(code: str) -> dict:
    """返回 {"m", "s", "t", "f"},有邀请码时还有 "i";不是直连码抛 ValueError。"""
    code = code.strip()
    prefix = next((p for p in (PREFIX, PREFIX_V2) if code.startswith(p)), None)
    if prefix is None:
        raise ValueError("不是直连码")
    b = code[len(prefix):]
    obj = json.loads(base64.urlsafe_b64decode(b + "=" * (-len(b) % 4)))
    if not isinstance(obj, dict) or not obj.get("m") or not obj.get("s"):
        raise ValueError("直连码里缺东西")
    obj.setdefault("t", [])
    obj.setdefault("f", [])
    return obj
