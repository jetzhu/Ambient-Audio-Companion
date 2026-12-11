"""通行密钥(WebAuthn / passkey)的核对,给网页登录用(HH-16,docs/household-design.md 13.4)。

只做这台电脑需要的那一部分,不引新的库:
- **证明(attestation)一律 none**:不查是哪家的设备,只认"这把钥匙是本人登录着、拿手机给的码加上的"。
- **公钥用浏览器给的 SPKI**(AuthenticatorAttestationResponse.getPublicKey()),不解析 CBOR;
  再核一下这把公钥的原始字节确实出现在 authenticatorData 里的 COSE 公钥里(防有人另塞一把)。
- **算法**:ES256(-7,P-256)、EdDSA(-8,Ed25519)、RS256(-257,至少 2048 位)。
- **每次都要本人验证**(UV:指纹、面容、PIN):有了 UV,通行密钥一样就够,不要第二道。
- **RP ID** 是网页的主机名(不带端口);IP 地址当不了 RP ID,所以 127.0.0.1 上没有通行密钥,用 localhost。
  通行密钥绑在主机名上:localhost 上加的,换成 Tailscale 的名字就用不了,要在那边再加一把。
- **签名计数**:两边有一边不是 0,新的就必须比存着的大,否则当成被复制了,拒绝。

这里不碰会话、不记日志;出错一律抛 PasskeyError(原因只给日志和测试看,网页上统一说"登录不成功")。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import ipaddress
import json
import struct

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, ed25519, padding, rsa

ES256, EDDSA, RS256 = -7, -8, -257
ALGS = (ES256, EDDSA, RS256)
FLAG_UP, FLAG_UV, FLAG_AT = 0x01, 0x04, 0x40
TIMEOUT_MS = 120_000


class PasskeyError(Exception):
    pass


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def unb64u(s: str) -> bytes:
    try:
        return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))
    except Exception as e:  # noqa: BLE001
        raise PasskeyError("bad base64") from e


def rp_id_for(host: str) -> str | None:
    """Host 头(可能带端口)→ RP ID;IP 地址、空的返回 None。"""
    h = (host or "").strip().lower()
    if h.startswith("["):
        return None                                   # IPv6 字面量
    h = h.rsplit(":", 1)[0] if h.count(":") == 1 else h
    if not h:
        return None
    try:
        ipaddress.ip_address(h)
        return None
    except ValueError:
        return h


def parse_auth_data(b: bytes) -> dict:
    if len(b) < 37:
        raise PasskeyError("authData too short")
    out = {"rpIdHash": b[:32], "flags": b[32], "signCount": struct.unpack(">I", b[33:37])[0]}
    if b[32] & FLAG_AT:
        if len(b) < 55:
            raise PasskeyError("attested data too short")
        n = struct.unpack(">H", b[53:55])[0]
        if len(b) < 55 + n + 1:
            raise PasskeyError("credential id too short")
        out["aaguid"] = b[37:53]
        out["credId"] = b[55:55 + n]
        out["coseKey"] = b[55 + n:]                    # COSE 公钥(和可能跟着的扩展),只用来找公钥字节
    return out


def check_client_data(raw: bytes, typ: str, challenge: bytes, origin: str) -> None:
    try:
        cd = json.loads(raw.decode("utf-8"))
    except Exception as e:  # noqa: BLE001
        raise PasskeyError("clientData not json") from e
    if not isinstance(cd, dict) or cd.get("type") != typ:
        raise PasskeyError("wrong type")
    if not hmac.compare_digest(unb64u(str(cd.get("challenge") or "")), challenge):
        raise PasskeyError("wrong challenge")
    if cd.get("origin") != origin:
        raise PasskeyError("wrong origin")
    if cd.get("crossOrigin") is True:
        raise PasskeyError("cross origin")


def _check_flags(ad: dict, rp_id: str) -> None:
    if not hmac.compare_digest(ad["rpIdHash"], hashlib.sha256(rp_id.encode()).digest()):
        raise PasskeyError("wrong rp id")
    if not ad["flags"] & FLAG_UP:
        raise PasskeyError("user not present")
    if not ad["flags"] & FLAG_UV:
        raise PasskeyError("user not verified")


def _load_key(spki: bytes, alg: int):
    try:
        key = serialization.load_der_public_key(spki)
    except Exception as e:  # noqa: BLE001
        raise PasskeyError("bad public key") from e
    if alg == ES256 and isinstance(key, ec.EllipticCurvePublicKey) and isinstance(key.curve, ec.SECP256R1):
        return key
    if alg == EDDSA and isinstance(key, ed25519.Ed25519PublicKey):
        return key
    if alg == RS256 and isinstance(key, rsa.RSAPublicKey) and key.key_size >= 2048:
        return key
    raise PasskeyError("key does not match algorithm")


def _key_bytes_in_cose(key, cose: bytes) -> bool:
    """公钥的原始字节(EC 的 x、y,Ed25519 的 32 字节,RSA 的 n)要以 CBOR 字节串的样子出现在 COSE 公钥里。"""
    def bstr(b: bytes) -> bytes:
        n = len(b)
        head = bytes([0x40 + n]) if n < 24 else bytes([0x58, n]) if n < 256 else bytes([0x59]) + struct.pack(">H", n)
        return head + b
    if isinstance(key, ec.EllipticCurvePublicKey):
        nums = key.public_numbers()
        return bstr(nums.x.to_bytes(32, "big")) in cose and bstr(nums.y.to_bytes(32, "big")) in cose
    if isinstance(key, ed25519.Ed25519PublicKey):
        return bstr(key.public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)) in cose
    n = key.public_numbers().n
    return bstr(n.to_bytes((n.bit_length() + 7) // 8, "big")) in cose


def verify_registration(*, rp_id: str, origin: str, challenge: bytes, client_data: bytes, auth_data: bytes,
                        cred_id: bytes, spki: bytes, alg: int) -> dict:
    """加通行密钥。对了返回要存的东西:credId、publicKey(SPKI)、alg、signCount、backedUp(会不会同步到别的设备)。"""
    check_client_data(client_data, "webauthn.create", challenge, origin)
    ad = parse_auth_data(auth_data)
    _check_flags(ad, rp_id)
    if "credId" not in ad:
        raise PasskeyError("no attested credential")
    if not hmac.compare_digest(ad["credId"], cred_id) or not 16 <= len(cred_id) <= 1023:
        raise PasskeyError("credential id mismatch")
    if alg not in ALGS:
        raise PasskeyError("algorithm not allowed")
    key = _load_key(spki, alg)
    if not _key_bytes_in_cose(key, ad["coseKey"]):
        raise PasskeyError("public key not in authenticator data")
    return {"credId": b64u(cred_id), "publicKey": b64u(spki), "alg": alg, "signCount": ad["signCount"],
            "backedUp": bool(ad["flags"] & 0x10)}


def verify_assertion(*, rp_id: str, origin: str, challenge: bytes, client_data: bytes, auth_data: bytes,
                     signature: bytes, stored: dict) -> int:
    """用通行密钥登录。对了返回新的签名计数。"""
    check_client_data(client_data, "webauthn.get", challenge, origin)
    ad = parse_auth_data(auth_data)
    _check_flags(ad, rp_id)
    alg = int(stored["alg"])
    key = _load_key(unb64u(stored["publicKey"]), alg)
    signed = auth_data + hashlib.sha256(client_data).digest()
    try:
        if alg == ES256:
            key.verify(signature, signed, ec.ECDSA(hashes.SHA256()))
        elif alg == EDDSA:
            key.verify(signature, signed)
        else:
            key.verify(signature, signed, padding.PKCS1v15(), hashes.SHA256())
    except InvalidSignature as e:
        raise PasskeyError("bad signature") from e
    old, new = int(stored.get("signCount") or 0), ad["signCount"]
    if (old or new) and new <= old:
        raise PasskeyError("sign count went back (cloned authenticator?)")
    return new
