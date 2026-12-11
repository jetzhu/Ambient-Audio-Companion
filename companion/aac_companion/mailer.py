"""邮件验证码的发信(HH-17,docs/household-design.md 13.4)。

主人在电脑上配一个发信账户(`admin mail set`,交互式输入,发信口令不上命令行),
存在 data/mail.sealed,用电脑的主密钥封着、只有主人能读。不配就没有"邮件验证码"这一项。

信里只有验证码、什么时候、哪个浏览器要的;没有任何记录内容。
邮件服务商看得到"什么时候给哪个地址发了验证码"(写在设计文档里)。
日志里不写邮箱地址、不写码。
"""
from __future__ import annotations

import base64
import json
import re
import smtplib
import ssl
import threading
from email.message import EmailMessage
from email.utils import formatdate, make_msgid
from pathlib import Path

from .archive import _master_key, _open, _seal, _write_private

SECURITY = ("starttls", "ssl", "none")
LOCAL_HOSTS = ("localhost", "127.0.0.1", "::1")
ADDRESS = re.compile(r"^[^@\s<>\"',;]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$")
TIMEOUT_S = 20


class MailError(Exception):
    """发信失败(原因代码:not_configured、connect、auth、refused、tls)。"""


def valid_address(a: str) -> bool:
    return len(a) <= 254 and ADDRESS.match(a) is not None


def mask_address(a: str) -> str:
    """j***@example.org:网页上告诉"码发到哪里了",不把整个地址给没登录的人看。"""
    user, _, dom = a.partition("@")
    return (user[:1] + "***@" + dom) if dom else "***"


class Mailer:
    def __init__(self, data_dir: Path):
        self.data_dir = data_dir
        self.path = data_dir / "mail.sealed"
        self._lock = threading.Lock()

    # ---- 配置 ----
    def configured(self) -> bool:
        return self.path.exists()

    def load(self) -> dict | None:
        if not self.path.exists():
            return None
        t = self.path.read_text().strip()
        return json.loads(_open(_master_key(self.data_dir), base64.urlsafe_b64decode(t + "=" * (-len(t) % 4)), "mail"))

    def save(self, cfg: dict) -> None:
        cfg = check_config(cfg)
        self.data_dir.mkdir(parents=True, exist_ok=True)
        blob = _seal(_master_key(self.data_dir), json.dumps(cfg).encode(), "mail")
        _write_private(self.path, base64.urlsafe_b64encode(blob).decode() + "\n")

    def clear(self) -> None:
        self.path.unlink(missing_ok=True)

    def describe(self) -> dict | None:
        """给主人看的(没有发信口令)。"""
        c = self.load()
        return None if c is None else {k: c[k] for k in ("host", "port", "security", "user", "sender")}

    # ---- 发信 ----
    def send(self, to: str, subject: str, body: str) -> None:
        cfg = self.load()
        if cfg is None:
            raise MailError("not_configured")
        if not valid_address(to):
            raise MailError("refused")
        msg = EmailMessage()
        msg["From"] = cfg["sender"]
        msg["To"] = to
        msg["Subject"] = subject
        msg["Date"] = formatdate(localtime=True)
        msg["Message-ID"] = make_msgid(domain=cfg["sender"].rpartition("@")[2] or None)
        msg["Auto-Submitted"] = "auto-generated"
        msg.set_content(body)
        ctx = ssl.create_default_context()
        with self._lock:
            try:
                if cfg["security"] == "ssl":
                    s = smtplib.SMTP_SSL(cfg["host"], cfg["port"], timeout=TIMEOUT_S, context=ctx)
                else:
                    s = smtplib.SMTP(cfg["host"], cfg["port"], timeout=TIMEOUT_S)
                with s:
                    s.ehlo()
                    if cfg["security"] == "starttls":
                        s.starttls(context=ctx)
                        s.ehlo()
                    if cfg.get("user"):
                        s.login(cfg["user"], cfg.get("password") or "")
                    s.send_message(msg)
            except smtplib.SMTPAuthenticationError as e:
                raise MailError("auth") from e
            except (smtplib.SMTPRecipientsRefused, smtplib.SMTPSenderRefused, smtplib.SMTPDataError) as e:
                raise MailError("refused") from e
            except ssl.SSLError as e:
                raise MailError("tls") from e
            except (OSError, smtplib.SMTPException) as e:
                raise MailError("connect") from e


def check_config(cfg: dict) -> dict:
    host = str(cfg.get("host") or "").strip()
    security = str(cfg.get("security") or "starttls").strip().lower()
    if not host or any(c.isspace() for c in host):
        raise ValueError("发信服务器地址不对")
    if security not in SECURITY:
        raise ValueError("加密方式只能是 starttls、ssl、none")
    if security == "none" and host not in LOCAL_HOSTS:
        raise ValueError("不加密只许发给本机的发信服务(口令和验证码会明文过网络)")
    port = int(cfg.get("port") or {"ssl": 465, "starttls": 587, "none": 25}[security])
    if not 0 < port < 65536:
        raise ValueError("端口不对")
    sender = str(cfg.get("sender") or cfg.get("user") or "").strip()
    if not valid_address(sender):
        raise ValueError("发件人地址不对")
    return {"host": host, "port": port, "security": security, "user": str(cfg.get("user") or "").strip(),
            "password": str(cfg.get("password") or ""), "sender": sender}
