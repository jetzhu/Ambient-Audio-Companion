"""网页访问的凭据(HH-15 到 HH-21,docs/household-design.md 13.4)。

每个成员一份,存在 data/web/<成员编号>.sealed,用电脑的主密钥(archive.key)封着。**凭据都是本人在手机上设的**:
- **口令**:电脑见不到口令本身。打字的那台设备(手机、浏览器)用 KDF 把口令变成"口令钥匙",
  再算 auth = HMAC-SHA256(口令钥匙, "aac-web-login") 交上来;电脑只存 SHA-256(auth)。
  KDF 现在是 PBKDF2-SHA256、60 万轮(两边都是系统自带的);存着 kdf 名字和参数,以后换 Argon2id 不用改协议。
- **抄写码**:手机生成 10 个,每个 20 个字符(Crockford base32,19 个随机 + 1 个校验),电脑只存 SHA-256(规范化以后的码)。
  一次性:用了就删。
- **验证器 App**(TOTP,RFC 6238:SHA-1、6 位、30 秒,前后各容一步,同一步不收两次):密钥电脑要存着才能核对。
- **浏览器**:第一次登录成功的浏览器登记成这个人的一台设备,cookie 里放它的钥匙,这里只存散列;能单独作废。
- **登录记录**:时间、方式、浏览器名、来源地址;没有内容。最多留 200 条。
- **试错上限**:同一个人、同一个来源地址各自算:连错 5 次停 1 分钟,之后每错一次翻倍,最多 1 小时。

日志里只有成员编号的开头和事件名,没有口令、码、密钥。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import secrets
import struct
import threading
import time
from pathlib import Path

from .archive import _master_key, _open, _seal, _write_private

KDF = {"name": "pbkdf2-sha256", "iter": 600_000}
LOGIN_LABEL = b"aac-web-login"
CODES = 10
CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"     # Crockford base32
CODE_LEN = 20
TOTP_STEP = 30
TOTP_DIGITS = 6
LOG_MAX = 200
# 试错的节奏(jet 2026-12-10 定):每错一次,下一次至少等 3 秒,再错翻倍(3、6、12、24、48、96),最多 120 秒;
# 对了一次就清零。按成员和按来源地址各算一份,取长的那个。
PAUSE_FIRST_S = 3
PAUSE_MAX_S = 120


def pause_after(n: int) -> int:
    """连错 n 次以后,下一次要等几秒。"""
    return 0 if n <= 0 else min(PAUSE_MAX_S, PAUSE_FIRST_S * 2 ** min(n - 1, 16))


def _b64(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def _unb64(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


# ---------------------------------------------------------------- 抄写码

def code_check_char(body: str) -> str:
    """19 个字符的校验位:按位置加权求和,模 32。抄错一个字符一定能看出来。"""
    total = sum((i + 1) * CODE_ALPHABET.index(c) for i, c in enumerate(body))
    return CODE_ALPHABET[total % 32]


def normalize_code(code: str) -> str | None:
    """去掉空格和横线,大写;O→0,I/L→1(Crockford);长度或校验位不对返回 None。"""
    s = "".join(c for c in code.upper() if c not in " -_\t")
    s = s.replace("O", "0").replace("I", "1").replace("L", "1")
    if len(s) != CODE_LEN or any(c not in CODE_ALPHABET for c in s):
        return None
    return s if code_check_char(s[:-1]) == s[-1] else None


def new_code() -> str:
    """生成一个抄写码(手机端也照这个做;这里给测试和以后网页上的"重新生成"用)。"""
    body = "".join(secrets.choice(CODE_ALPHABET) for _ in range(CODE_LEN - 1))
    s = body + code_check_char(body)
    return "-".join(s[i:i + 4] for i in range(0, CODE_LEN, 4))


def code_hash(normalized: str) -> str:
    return hashlib.sha256(b"aac-web-code:" + normalized.encode()).hexdigest()


# ---------------------------------------------------------------- TOTP

def totp_at(secret_b32: str, step: int) -> str:
    key = base64.b32decode(secret_b32 + "=" * (-len(secret_b32) % 8))
    h = hmac.new(key, struct.pack(">Q", step), hashlib.sha1).digest()
    o = h[-1] & 0x0F
    n = (struct.unpack(">I", h[o:o + 4])[0] & 0x7FFFFFFF) % (10 ** TOTP_DIGITS)
    return str(n).zfill(TOTP_DIGITS)


def totp_uri(secret_b32: str, account: str, issuer: str = "AAC") -> str:
    from urllib.parse import quote
    return (f"otpauth://totp/{quote(issuer)}:{quote(account)}?secret={secret_b32}&issuer={quote(issuer)}"
            f"&algorithm=SHA1&digits={TOTP_DIGITS}&period={TOTP_STEP}")


# ---------------------------------------------------------------- 浏览器名

def browser_name(ua: str) -> str:
    ua = ua or ""
    b = ("Edge" if "Edg/" in ua else "Opera" if "OPR/" in ua else "Firefox" if "Firefox/" in ua
         else "Chrome" if "Chrome/" in ua or "CriOS/" in ua else "Safari" if "Safari/" in ua else "Browser")
    o = ("Android" if "Android" in ua else "iOS" if ("iPhone" in ua or "iPad" in ua) else "Windows" if "Windows" in ua
         else "macOS" if "Mac OS X" in ua else "Linux" if "Linux" in ua else "")
    return f"{b} · {o}" if o else b


class WebAuth:
    def __init__(self, data_dir: Path, now=time.time):
        self.dir = data_dir / "web"
        self.data_dir = data_dir
        self._key: bytes | None = None
        self.now = now
        self.lock = threading.RLock()
        self._fails: dict[str, tuple[int, float]] = {}        # "p:<编号>" / "ip:<地址>" → (连错次数, 停到什么时候)

    # ---- 存取 ----
    @property
    def key(self) -> bytes:
        if self._key is None:
            self._key = _master_key(self.data_dir)
        return self._key

    def _path(self, pid: str) -> Path:
        if not pid.isalnum():
            raise ValueError("bad person id")
        return self.dir / f"{pid}.sealed"

    def load(self, pid: str) -> dict:
        p = self._path(pid)
        if not p.exists():
            return {"enabled": False, "password": None, "codes": [], "totp": None, "pendingTotp": None,
                    "email": None, "browsers": {}, "log": [], "gen": 0}
        return json.loads(_open(self.key, _unb64(p.read_text().strip()), f"web/{pid}"))

    def save(self, pid: str, d: dict) -> None:
        self.dir.mkdir(parents=True, exist_ok=True)
        os.chmod(self.dir, 0o700)
        _write_private(self._path(pid), _b64(_seal(self.key, json.dumps(d, ensure_ascii=False).encode(), f"web/{pid}")) + "\n")

    def forget_person(self, pid: str) -> None:
        """成员被去掉、或者主人关掉 ta 的网页访问:凭据、浏览器、记录全删。"""
        with self.lock:
            self._path(pid).unlink(missing_ok=True)

    def _edit(self, pid: str, fn):
        with self.lock:
            d = self.load(pid)
            r = fn(d)
            self.save(pid, d)
            return r

    # ---- 手机上设(经前门,用这台手机自己的钥匙)----
    def status(self, pid: str) -> dict:
        d = self.load(pid)
        return {"enabled": d["enabled"], "password": d["password"] is not None, "codesLeft": len(d["codes"]),
                "totp": d["totp"] is not None, "email": d["email"],
                "kdf": (d["password"] or {}).get("kdf") or KDF, "salt": (d["password"] or {}).get("salt"),
                "browsers": [{"id": k, "name": b["name"], "created": b["created"], "lastSeen": b.get("lastSeen")}
                             for k, b in d["browsers"].items()],
                "log": d["log"][-30:]}

    def set_enabled(self, pid: str, on: bool) -> None:
        def f(d):
            d["enabled"] = bool(on)
            if not on:
                d["gen"] += 1                # 关掉:所有会话作废
        self._edit(pid, f)

    def set_password(self, pid: str, salt: str, kdf: dict, verifier: str) -> None:
        if len(_unb64(salt)) < 16 or kdf.get("name") != KDF["name"] or int(kdf.get("iter", 0)) < KDF["iter"]:
            raise ValueError("bad kdf")
        if len(bytes.fromhex(verifier)) != 32:
            raise ValueError("bad verifier")
        self._edit(pid, lambda d: d.update(password={"salt": salt, "kdf": {"name": kdf["name"], "iter": int(kdf["iter"])},
                                                    "verifier": verifier}))
        self.record(pid, "password_set", "phone")

    def set_codes(self, pid: str, hashes: list[str]) -> None:
        if len(hashes) != CODES or any(len(bytes.fromhex(h)) != 32 for h in hashes) or len(set(hashes)) != CODES:
            raise ValueError("bad codes")
        self._edit(pid, lambda d: d.update(codes=list(hashes)))
        self.record(pid, "codes_set", "phone")

    def totp_start(self, pid: str) -> str:
        secret = base64.b32encode(os.urandom(20)).decode().rstrip("=")
        self._edit(pid, lambda d: d.update(pendingTotp=secret))
        return secret

    def totp_confirm(self, pid: str, code: str) -> bool:
        def f(d):
            s = d.get("pendingTotp")
            step = self._totp_match(s, code, None) if s else None
            if step is None:
                return False
            d["totp"] = {"secret": s, "lastStep": step}
            d["pendingTotp"] = None
            return True
        ok = self._edit(pid, f)
        if ok:
            self.record(pid, "totp_set", "phone")
        return ok

    def totp_remove(self, pid: str) -> None:
        self._edit(pid, lambda d: d.update(totp=None, pendingTotp=None))
        self.record(pid, "totp_removed", "phone")

    def revoke_browser(self, pid: str, bid: str) -> bool:
        def f(d):
            return d["browsers"].pop(bid, None) is not None
        ok = self._edit(pid, f)
        if ok:
            self.record(pid, "browser_revoked", "phone")
        return ok

    def signout_all(self, pid: str, by: str) -> None:
        self._edit(pid, lambda d: d.update(gen=d["gen"] + 1))
        self.record(pid, "signout_all", by)

    # ---- 网页登录 ----
    def fake_salt(self, name: str) -> str:
        """名字不对、或者这个人没设口令时也给一个固定的假盐,看不出成员在不在。"""
        return _b64(hmac.new(self.key, b"aac-web-fake-salt:" + name.encode(), hashlib.sha256).digest()[:16])

    def login_params(self, pid: str | None, name: str) -> dict:
        d = self.load(pid) if pid else None
        pw = (d or {}).get("password") if d and d["enabled"] else None
        return {"salt": pw["salt"] if pw else self.fake_salt(name), "kdf": pw["kdf"] if pw else KDF}

    def check_password(self, pid: str, auth_b64: str) -> bool:
        d = self.load(pid)
        pw = d.get("password")
        try:
            auth = _unb64(auth_b64)
        except Exception:  # noqa: BLE001
            return False
        got = hashlib.sha256(auth).hexdigest()
        return bool(d["enabled"] and pw) and hmac.compare_digest(got, pw["verifier"])

    def second_factors(self, pid: str) -> list[str]:
        d = self.load(pid)
        return [f for f, on in (("totp", d["totp"] is not None), ("email", bool(d["email"]))) if on]

    def check_totp(self, pid: str, code: str) -> bool:
        def f(d):
            t = d.get("totp")
            if not d["enabled"] or not t:
                return False
            step = self._totp_match(t["secret"], code, t.get("lastStep"))
            if step is None:
                return False
            t["lastStep"] = step
            return True
        return self._edit(pid, f)

    def _totp_match(self, secret: str, code: str, last_step: int | None) -> int | None:
        code = "".join(c for c in (code or "") if c.isdigit())
        if len(code) != TOTP_DIGITS:
            return None
        now = int(self.now() // TOTP_STEP)
        for step in (now, now - 1, now + 1):
            if last_step is not None and step <= last_step:
                continue                   # 同一个码不收两次
            if hmac.compare_digest(totp_at(secret, step), code):
                return step
        return None

    def use_code(self, pid: str, code: str) -> bool:
        n = normalize_code(code)
        if n is None:
            return False
        h = code_hash(n)

        def f(d):
            if not d["enabled"] or h not in d["codes"]:
                return False
            d["codes"].remove(h)
            return True
        return self._edit(pid, f)

    def codes_left(self, pid: str) -> int:
        return len(self.load(pid)["codes"])

    def enabled(self, pid: str) -> bool:
        return self.load(pid)["enabled"]

    # ---- 浏览器 ----
    def browser_for(self, pid: str, cookie: str | None, ua: str) -> tuple[str, str | None, bool]:
        """登录成功以后:认出这个浏览器,或者登记一个新的。返回(浏览器编号, 新 cookie 或 None, 是不是新的)。"""
        def f(d):
            if cookie and "." in cookie:
                bid, _, tok = cookie.partition(".")
                b = d["browsers"].get(bid)
                if b and hmac.compare_digest(b["tokenHash"], hashlib.sha256(tok.encode()).hexdigest()):
                    b["lastSeen"] = int(self.now() * 1000)
                    return bid, None, False
            bid = secrets.token_hex(6)
            tok = secrets.token_urlsafe(32)
            d["browsers"][bid] = {"name": browser_name(ua), "created": int(self.now() * 1000),
                                  "lastSeen": int(self.now() * 1000), "tokenHash": hashlib.sha256(tok.encode()).hexdigest()}
            return bid, f"{bid}.{tok}", True
        return self._edit(pid, f)

    def browser_valid(self, pid: str, bid: str) -> bool:
        return bid in self.load(pid)["browsers"]

    def gen(self, pid: str) -> int:
        return self.load(pid)["gen"]

    # ---- 登录记录 ----
    def record(self, pid: str, event: str, method: str, browser: str | None = None, source: str | None = None) -> None:
        entry = {"at": int(self.now() * 1000), "event": event, "method": method, "browser": browser, "source": source}

        def f(d):
            d["log"].append(entry)
            del d["log"][:-LOG_MAX]
        self._edit(pid, f)

    def events_since(self, pid: str, since_ms: int) -> list[dict]:
        return [e for e in self.load(pid)["log"] if e["at"] > since_ms]

    # ---- 试错上限(只在内存里;重启清零)----
    def wait_s(self, *keys: str) -> int:
        now = self.now()
        with self.lock:
            return max([int(self._fails.get(k, (0, 0.0))[1] - now) + 1 for k in keys if self._fails.get(k, (0, 0.0))[1] > now] or [0])

    def failed(self, *keys: str) -> None:
        now = self.now()
        with self.lock:
            for k in keys:
                n = self._fails.get(k, (0, 0.0))[0] + 1
                self._fails[k] = (n, now + pause_after(n))

    def fails(self, key: str) -> int:
        with self.lock:
            return self._fails.get(key, (0, 0.0))[0]

    def succeeded(self, *keys: str) -> None:
        with self.lock:
            for k in keys:
                self._fails.pop(k, None)
