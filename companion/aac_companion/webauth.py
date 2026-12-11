"""网页访问的凭据(HH-15 到 HH-21,docs/household-design.md 13.4)。

每个成员一份,存在 data/web/<成员编号>.sealed,用电脑的主密钥(archive.key)封着。**凭据都是本人在手机上设的**:
- **口令**:电脑见不到口令本身。打字的那台设备(手机、浏览器)用 KDF 把口令变成"口令钥匙",
  再算 auth = HMAC-SHA256(口令钥匙, "aac-web-login") 交上来;电脑只存 SHA-256(auth)。
  KDF 现在是 PBKDF2-SHA256、60 万轮(两边都是系统自带的);存着 kdf 名字和参数,以后换 Argon2id 不用改协议。
- **抄写码**:手机生成 10 个,每个 20 个字符(Crockford base32,19 个随机 + 1 个校验),电脑只存 SHA-256(规范化以后的码)。
  一次性:用了就删。
- **验证器 App**(TOTP,RFC 6238:SHA-1、6 位、30 秒,前后各容一步,同一步不收两次):密钥电脑要存着才能核对。
- **邮件验证码**:8 位数字,10 分钟有效,一次性。邮箱地址本人在手机上填,电脑先往那里发一个码、手机上填对了才算设好。
  主人在电脑上配了发信账户(mailer.py)才有这一项。发信有上限:同一个人 30 秒一封、一小时 10 封。
- **通行密钥**(passkey,passkey.py):每次要本人验证(指纹、面容、PIN),一把就够,不要第二道。
  只能在浏览器里加(绑在网页的主机名上),而且要**手机先给一个加钥匙码**(8 位、10 分钟、错 5 次作废):
  偷到口令和第二道的人,加不了一把长久能用的钥匙。电脑存公钥、算法、签名计数、在哪个主机名上加的;手机上能看、能删。
- **浏览器**:第一次登录成功的浏览器登记成这个人的一台设备,cookie 里放它的钥匙,这里只存散列;能单独作废。
- **登录记录**:时间、方式、浏览器名、来源地址;没有内容。最多留 200 条。
- **试错上限**:同一个人、同一个来源地址各自算:每错一次,下一次至少等 3 秒,再错翻倍,最多 120 秒(见 pause_after)。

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
from .mailer import Mailer, valid_address

KDF = {"name": "pbkdf2-sha256", "iter": 600_000}
LOGIN_LABEL = b"aac-web-login"
CODES = 10
CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"     # Crockford base32
CODE_LEN = 20
TOTP_STEP = 30
TOTP_DIGITS = 6
EMAIL_DIGITS = 8
EMAIL_VALID_S = 10 * 60
EMAIL_TRIES = 5                      # 一个邮件码最多试 5 次,再错就要重发
EMAIL_GAP_S = 30                     # 同一个人两封信至少隔 30 秒
EMAIL_PER_HOUR = 10
PASSKEYS_MAX = 10
ENROL_VALID_S = 10 * 60              # 手机给的加钥匙码:10 分钟、错 5 次作废
ENROL_TRIES = 5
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


# ---------------------------------------------------------------- 邮件验证码

def new_email_code() -> str:
    return "".join(secrets.choice("0123456789") for _ in range(EMAIL_DIGITS))


def email_code_hash(code: str) -> str:
    return hashlib.sha256(b"aac-web-email:" + code.encode()).hexdigest()


def clean_email_code(code: str) -> str | None:
    c = "".join(ch for ch in (code or "") if ch.isdigit())
    return c if len(c) == EMAIL_DIGITS else None


def show_email_code(code: str) -> str:
    return code[:4] + " " + code[4:]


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
        self._sent: dict[str, list[float]] = {}                # 成员编号 → 最近一小时发信的时间
        self.mailer = Mailer(data_dir)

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
                "totp": d["totp"] is not None, "email": d["email"], "mailConfigured": self.mailer.configured(),
                "emailPending": (d.get("pendingEmail") or {}).get("address"),
                "kdf": (d["password"] or {}).get("kdf") or KDF, "salt": (d["password"] or {}).get("salt"),
                "browsers": [{"id": k, "name": b["name"], "created": b["created"], "lastSeen": b.get("lastSeen")}
                             for k, b in d["browsers"].items()],
                "passkeys": [{"id": k, "name": p["name"], "rpId": p["rpId"], "created": p["created"],
                              "lastUsed": p.get("lastUsed"), "synced": bool(p.get("backedUp")), "prf": bool(p.get("prf"))}
                             for k, p in (d.get("passkeys") or {}).items()],
                "passkeyEnrolUntil": (int(d["pendingPasskey"]["until"] * 1000)
                                      if d.get("pendingPasskey") and d["pendingPasskey"]["until"] > self.now() else None),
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

    # ---- 邮箱(手机上设:先发码到这个地址,手机上填对了才算)----
    def email_start(self, pid: str, address: str) -> str:
        """记下要设的地址,返回要发出去的码(调用的负责发信)。地址不对抛 ValueError。"""
        address = address.strip()
        if not valid_address(address):
            raise ValueError("bad address")
        code = new_email_code()
        self._edit(pid, lambda d: d.update(pendingEmail={"address": address, "hash": email_code_hash(code),
                                                         "until": self.now() + EMAIL_VALID_S, "tries": 0}))
        return code

    def email_confirm(self, pid: str, code: str) -> str:
        """ok / wrong / expired(过期、试满了、没有在等的)。"""
        c = clean_email_code(code)

        def f(d):
            pe = d.get("pendingEmail")
            if not pe or pe["until"] < self.now() or pe["tries"] >= EMAIL_TRIES:
                d["pendingEmail"] = None
                return "expired"
            if c is None or not hmac.compare_digest(email_code_hash(c), pe["hash"]):
                pe["tries"] += 1
                return "wrong"
            d["email"] = pe["address"]
            d["pendingEmail"] = None
            return "ok"
        r = self._edit(pid, f)
        if r == "ok":
            self.record(pid, "email_set", "phone")
        return r

    def email_remove(self, pid: str) -> None:
        self._edit(pid, lambda d: d.update(email=None, pendingEmail=None))
        self.record(pid, "email_removed", "phone")

    def email_of(self, pid: str) -> str | None:
        return self.load(pid).get("email")

    def send_wait_s(self, pid: str) -> int:
        """这个人还要等几秒才能再发一封(30 秒一封、一小时 10 封)。"""
        now = self.now()
        with self.lock:
            sent = [t for t in self._sent.get(pid, []) if now - t < 3600]
            self._sent[pid] = sent
            waits = [0]
            if sent:
                waits.append(int(sent[-1] + EMAIL_GAP_S - now) + 1)
            if len(sent) >= EMAIL_PER_HOUR:
                waits.append(int(sent[-EMAIL_PER_HOUR] + 3600 - now) + 1)
            return max(0, *waits)

    def note_sent(self, pid: str) -> None:
        with self.lock:
            self._sent.setdefault(pid, []).append(self.now())

    # ---- 通行密钥 ----
    def passkey_enrol_start(self, pid: str) -> str:
        """手机上点"在网页上加通行密钥":给一个 8 位码,10 分钟内在已登录的网页上填。"""
        code = new_email_code()
        self._edit(pid, lambda d: d.update(pendingPasskey={"hash": email_code_hash("pk:" + code),
                                                           "until": self.now() + ENROL_VALID_S, "tries": 0}))
        self.record(pid, "passkey_code", "phone")
        return code

    def passkey_enrol_check(self, pid: str, code: str, consume: bool = False) -> str:
        """ok / wrong / expired。consume=True:对了就用掉(钥匙真加上了才用掉)。"""
        c = clean_email_code(code)

        def f(d):
            pe = d.get("pendingPasskey")
            if not pe or pe["until"] < self.now() or pe["tries"] >= ENROL_TRIES:
                d["pendingPasskey"] = None
                return "expired"
            if c is None or not hmac.compare_digest(email_code_hash("pk:" + c), pe["hash"]):
                pe["tries"] += 1
                return "wrong"
            if consume:
                d["pendingPasskey"] = None
            return "ok"
        return self._edit(pid, f)

    def passkey_enrol_cancel(self, pid: str) -> None:
        self._edit(pid, lambda d: d.update(pendingPasskey=None))

    def passkey_user(self, pid: str) -> str:
        """这个人在通行密钥里的 user.id(随机 16 字节,不是成员编号,浏览器和钥匙里看不出是谁)。"""
        def f(d):
            if not d.get("passkeyUser"):
                d["passkeyUser"] = _b64(os.urandom(16))
            return d["passkeyUser"]
        return self._edit(pid, f)

    def passkey_add(self, pid: str, rec: dict, name: str, rp_id: str, prf: bool) -> str:
        def f(d):
            pks = d.setdefault("passkeys", {})
            if len(pks) >= PASSKEYS_MAX:
                raise ValueError("too many passkeys")
            if any(p["credId"] == rec["credId"] for p in pks.values()):
                raise ValueError("already added")
            kid = hashlib.sha256(rec["credId"].encode()).hexdigest()[:12]
            pks[kid] = {**rec, "name": name, "rpId": rp_id, "prf": bool(prf), "created": int(self.now() * 1000), "lastUsed": None}
            return kid
        kid = self._edit(pid, f)
        self.record(pid, "passkey_added", "web", name)
        return kid

    def passkey_remove(self, pid: str, kid: str) -> bool:
        ok = self._edit(pid, lambda d: (d.get("passkeys") or {}).pop(kid, None) is not None)
        if ok:
            self.record(pid, "passkey_removed", "phone")
        return ok

    def passkey_ids(self, pid: str, rp_id: str) -> list[str]:
        return [p["credId"] for p in (self.load(pid).get("passkeys") or {}).values() if p["rpId"] == rp_id]

    def find_passkey(self, cred_id: str) -> tuple[str, str, dict, str] | None:
        """按 credential id 找:(成员编号, 钥匙编号, 记录, 这个人的 user.id)。没有返回 None。"""
        if not self.dir.exists():
            return None
        for f in sorted(self.dir.glob("*.sealed")):
            pid = f.stem
            try:
                d = self.load(pid)
            except Exception:  # noqa: BLE001
                continue
            for kid, p in (d.get("passkeys") or {}).items():
                if hmac.compare_digest(p["credId"], cred_id):
                    return pid, kid, p, d.get("passkeyUser") or ""
        return None

    def passkey_used(self, pid: str, kid: str, sign_count: int) -> None:
        def f(d):
            p = (d.get("passkeys") or {}).get(kid)
            if p:
                p["signCount"] = sign_count
                p["lastUsed"] = int(self.now() * 1000)
        self._edit(pid, f)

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
        return [f for f, on in (("totp", d["totp"] is not None),
                                ("email", bool(d["email"]) and self.mailer.configured())) if on]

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


# ---------------------------------------------------------------- 信的内容(没有任何记录内容)

def code_mail(purpose: str, code: str, computer: str, browser: str | None = None, source: str | None = None,
              when: float | None = None) -> tuple[str, str]:
    """(标题, 正文)。purpose:signin(网页登录的第二道验证)/ confirm(手机上设这个邮箱)。中英两段。"""
    from datetime import datetime
    t = datetime.fromtimestamp(when if when is not None else time.time()).astimezone().strftime("%Y-%m-%d %H:%M %Z")
    shown = show_email_code(code)
    if purpose == "confirm":
        subject = "AAC 邮箱确认码 / AAC email confirmation code"
        zh = (f"你在手机上把这个邮箱设成 AAC 网页登录的第二道验证(电脑「{computer}」)。\n"
              f"确认码:{shown}\n10 分钟内在手机上填进去才算设好。\n"
              f"不是你本人设的,不用理这封信,这个地址不会被用上。")
        en = (f"You are setting this address as the second sign-in step for AAC web access (computer \"{computer}\").\n"
              f"Confirmation code: {shown}\nEnter it on your phone within 10 minutes.\n"
              f"If this was not you, ignore this email; the address will not be used.")
    else:
        where = " · ".join(x for x in (browser, source) if x)
        subject = "AAC 网页登录验证码 / AAC sign-in code"
        zh = (f"AAC 网页登录验证码:{shown}\n10 分钟内有效,只能用一次。\n"
              f"电脑「{computer}」,{t}" + (f",来自 {where}" if where else "") + "。\n"
              f"口令是对的才会发这封信。不是你本人在登录的话,别把码告诉任何人,并在手机上改口令"
              f"(设置 → 我的电脑 → 网页访问)。")
        en = (f"AAC web sign-in code: {shown}\nValid for 10 minutes, once.\n"
              f"Computer \"{computer}\", {t}" + (f", from {where}" if where else "") + ".\n"
              f"This email is only sent after the correct password. If this was not you, do not share the code, "
              f"and change your password on your phone (Settings → 我的电脑 → 网页访问).")
    return subject, zh + "\n\n" + en + "\n"
