"""消息的字段、错误代码、作业编号、引擎键、推钥匙(docs/speech-service-design.md 4.1、5.4、5.5、5.8、5.9)。

只用标准库:HKDF-SHA256 照 RFC 5869 用 hmac 写,和 companion 的 household.py 用 cryptography 算出来的一样
(salt 同是 `p2plink-proto/v1`,只是标签不同),测试里核对了这一点。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import re
import secrets

SALT = b"p2plink-proto/v1"

# ---- 三档 ----
LIVE, FRESH, BULK = "live", "fresh", "bulk"
PRIORITIES = (LIVE, FRESH, BULK)             # 前面的先做

# ---- 作业的状态 ----
QUEUED, RUNNING, DONE, FAILED, CANCELLED, EXPIRED = "queued", "running", "done", "failed", "cancelled", "expired"
FINAL_STATES = (DONE, FAILED, CANCELLED, EXPIRED)

# ---- 错误代码(HTTP 状态, 代码);detail 里不许有内容 ----
ERRORS = {
    "bad_frame": 400, "bad_request": 400,
    "unauthorized": 401, "session_unknown": 401,
    "unsealed_not_allowed": 403,
    "unknown_job": 404, "not_found": 404,
    "job_conflict": 409,           # 同一个编号来了一份不一样的请求体(这一版加的,5.3 说一个编号只对应一份请求体)
    "job_gone": 410,
    "too_large": 413,
    "unknown_engine": 422, "unsupported": 422,
    "busy": 429,
    "sealing_unavailable": 501,    # 封着的请求:S1 之前的版本回这个
    "engine_unavailable": 503,
}
# 作业本身的失败(在结果或状态里,不是 HTTP 状态)
JOB_ERRORS = ("engine_error", "timeout", "cancelled", "expired", "decode")

AUDIO_CODEC = "pcm_s16le"
AUDIO_RATE = 16000
BYTES_PER_SEC = AUDIO_RATE * 2

_HEX32 = re.compile(r"^[0-9a-f]{32}$")


def new_job_id() -> str:
    """作业编号:电脑随机生成的 16 字节,hex。它同时是幂等键。"""
    return secrets.token_hex(16)


def is_job_id(s: str) -> bool:
    return bool(s) and bool(_HEX32.match(s))


def job_bytes(job_id: str) -> bytes:
    return bytes.fromhex(job_id)


# ---- 钥匙 ----
def hkdf(key: bytes, info: bytes, length: int = 32, salt: bytes = SALT) -> bytes:
    """HKDF-SHA256(RFC 5869)。"""
    prk = hmac.new(salt, key, hashlib.sha256).digest()
    out, t, i = b"", b"", 1
    while len(out) < length:
        t = hmac.new(prk, t + info + bytes([i]), hashlib.sha256).digest()
        out += t
        i += 1
    return out[:length]


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def unb64u(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def new_node_key() -> str:
    """节点钥匙:32 字节随机数,base64url(4.1)。"""
    return b64u(secrets.token_bytes(32))


def client_id_of(key_text: str) -> str:
    """这台电脑在节点上的编号(`speech/id`,hex 前 32 位),两头各自算。"""
    return hkdf(unb64u(key_text), b"speech/id").hex()[:32]


def http_token_of(key_text: str) -> str:
    """bearer token(`speech/http-token`)。它只管认人,不管授权(5.1)。"""
    return b64u(hkdf(unb64u(key_text), b"speech/http-token"))


def psk_of(key_text: str) -> bytes:
    """握手里混进去的预共享密钥(`speech/psk`,S1 用)。"""
    return hkdf(unb64u(key_text), b"speech/psk")


# ---- 引擎键(5.8) ----
def decode_hash(settings: dict) -> str:
    """凡是会改变输出的解码设置的散列,取前 4 位。线程数这种不改变输出的不要放进来。"""
    canon = json.dumps(settings, sort_keys=True, separators=(",", ":"), ensure_ascii=True)
    return hashlib.sha256(canon.encode()).hexdigest()[:4]


def engine_key(name: str, model_sha256: str, precision: str, decode_settings: dict) -> str:
    """`引擎名@模型版本+精度+解码设置的散列`,比如 `sensevoice-small@c71f0ce00bec+int8+1a2b`。"""
    return f"{name}@{model_sha256[:12]}+{precision}+{decode_hash(decode_settings)}"


def split_engine_key(key: str) -> tuple[str, str, str, str] | None:
    m = re.match(r"^([A-Za-z0-9_.\-]+)@([0-9a-f]{12}|none)\+([a-z0-9]+)\+([0-9a-f]{4})$", key or "")
    return m.groups() if m else None  # type: ignore[return-value]


# ---- 调度头的检查(5.5):这里面没有内容,只有档、引擎、几段各多长 ----
MAX_ITEMS = 1000                 # 一个作业最多几段:结果是一帧(最多 1 MiB),段数不封顶的话结果会装不下
MAX_CONTENT = 256 << 10          # 内容帧(语言提示、热词)整理后最多多少字节:它要原样进管道的头(最多 1 MiB)
MAX_HOTWORDS = 1000
MAX_HOTWORD_CHARS = 100
MAX_PROMPT_CHARS = 4000


class HeadError(ValueError):
    def __init__(self, code: str, detail: str = ""):
        super().__init__(code)
        self.code = code
        self.detail = detail


def check_asr_head(head: object, max_item_sec: float, max_job_bytes: int) -> dict:
    """核对一个转写作业的调度头,返回整理过的那一份。不对就抛 HeadError(代码)。"""
    if not isinstance(head, dict):
        raise HeadError("bad_request", "head")
    if head.get("task", "asr") != "asr":
        raise HeadError("unsupported", "task")
    pri = head.get("priority", BULK)
    if pri not in PRIORITIES:
        raise HeadError("bad_request", "priority")
    engine = head.get("engine")
    if not isinstance(engine, str) or not engine:
        raise HeadError("bad_request", "engine")
    ts = head.get("timestamps", "none")
    if ts not in ("none", "segment", "word"):
        raise HeadError("bad_request", "timestamps")
    audio = head.get("audio") or {}
    if not isinstance(audio, dict):
        raise HeadError("bad_request", "audio")
    if (audio.get("codec", AUDIO_CODEC), audio.get("rate", AUDIO_RATE), audio.get("channels", 1)) != (AUDIO_CODEC, AUDIO_RATE, 1):
        raise HeadError("unsupported", "audio")
    items = head.get("items")
    if not isinstance(items, list) or not items:
        raise HeadError("bad_request", "items")
    if len(items) > MAX_ITEMS:
        raise HeadError("too_large", "items")
    out_items, total = [], 0
    max_item_bytes = int(max_item_sec * BYTES_PER_SEC)
    for i, it in enumerate(items):
        if not isinstance(it, dict):
            raise HeadError("bad_request", "item")
        n, b, ms = it.get("n", i), it.get("bytes"), it.get("ms")
        if not isinstance(n, int) or not isinstance(b, int) or b < 0 or b % 2:
            raise HeadError("bad_request", "item")
        if b > max_item_bytes:
            raise HeadError("too_large", "item")
        if ms is None:
            ms = b * 1000 // BYTES_PER_SEC
        if not isinstance(ms, int) or abs(ms - b * 1000 // BYTES_PER_SEC) > 2:
            raise HeadError("bad_request", "item ms")
        out_items.append({"n": n, "bytes": b, "ms": ms})
        total += b
    if len({it["n"] for it in out_items}) != len(out_items):
        raise HeadError("bad_request", "item n")
    if total > max_job_bytes:
        raise HeadError("too_large", "job")
    drop = head.get("drop") or []
    if not isinstance(drop, list) or not all(isinstance(d, str) and is_job_id(d) for d in drop):
        raise HeadError("bad_request", "drop")
    return {"task": "asr", "priority": pri, "engine": engine, "timestamps": ts, "items": out_items,
            "audioBytes": total, "drop": drop}


def check_content(content: object) -> dict:
    """核对内容帧(语言提示、热词)。只看形状和大小,不看写的是什么;不对就抛 HeadError("bad_request")。
    编不成 UTF-8 的(落单的代理码,比如手机那头把一个表情符号切成了两半)在这里就挡掉,不让它到管道那一步才出错。"""
    if not isinstance(content, dict):
        raise HeadError("bad_request", "content")
    lang = content.get("lang", "auto")
    if not isinstance(lang, str) or not 0 < len(lang) <= 16:
        raise HeadError("bad_request", "lang")
    ctx = content.get("context")
    if ctx is not None:
        if not isinstance(ctx, dict):
            raise HeadError("bad_request", "context")
        hw = ctx.get("hotwords")
        if hw is not None and (not isinstance(hw, list) or len(hw) > MAX_HOTWORDS or not all(
                isinstance(x, str) and len(x) <= MAX_HOTWORD_CHARS for x in hw)):
            raise HeadError("bad_request", "hotwords")
        pr = ctx.get("prompt")
        if pr is not None and (not isinstance(pr, str) or len(pr) > MAX_PROMPT_CHARS):
            raise HeadError("bad_request", "prompt")
    stub = content.get("stub")
    if stub is not None and not isinstance(stub, dict):
        raise HeadError("bad_request", "stub")
    try:
        n = len(json.dumps(content, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
    except (UnicodeEncodeError, ValueError, TypeError, RecursionError):
        raise HeadError("bad_request", "content") from None
    if n > MAX_CONTENT:
        raise HeadError("too_large", "content")
    return content


def error_body(code: str, detail: str = "") -> dict:
    d = {"error": code}
    if detail:
        d["detail"] = detail
    return d
