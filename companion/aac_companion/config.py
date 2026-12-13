"""companion 配置(环境变量 + data/ 目录)。

所有可调项走 AAC_COMPANION_* 环境变量;运行态(配对 token 等)落 data/(已 gitignore)。
"""
from __future__ import annotations

import os
import socket
from dataclasses import dataclass
from pathlib import Path

# data/ 在 companion/ 下(.gitignore 已忽略 companion/data/)
_PKG_DIR = Path(__file__).resolve().parent
COMPANION_DIR = _PKG_DIR.parent
# AAC_COMPANION_DATA_DIR:测试用(管理命令的测试在临时目录里跑);平时不设
DATA_DIR = Path(os.environ["AAC_COMPANION_DATA_DIR"]) if os.environ.get("AAC_COMPANION_DATA_DIR") else COMPANION_DIR / "data"


def _default_name() -> str:
    try:
        return socket.gethostname() or "AAC-PC"
    except OSError:
        return "AAC-PC"


@dataclass(frozen=True)
class Config:
    host: str            # 绑定地址(0.0.0.0 = 局域网可达)
    port: int
    name: str            # 友好名,配对界面显示
    speech: bool         # AAC_COMPANION_SPEECH:转写交给语音服务(默认开);关了 /v1/transcribe 回 503,不回占位的字
    speech_test: bool    # AAC_COMPANION_SPEECH_TEST=1:许用语音服务的占位引擎(只给测试;常驻服务不写这一行)
    pin: str | None      # 配对 PIN;None = 启动时随机生成
    instance_id: str     # 持久实例 ID(UUID hex),只认身份不认 IP(见 identity.py / tiered §5.1)
    cert_file: str       # 自签 TLS 证书路径(slice 4)
    key_file: str        # 私钥路径
    cert_fp: str         # 证书 SHA-256 指纹(hex);配对时回带,手机 pin(§5.2)
    data_dir: Path = DATA_DIR   # 测试用临时目录;平时就是 companion/data
    deprecated: tuple[str, ...] = ()   # 设了、但已经作废的设置(启动时提醒一次)


DEPRECATED = ("AAC_COMPANION_ENGINE", "AAC_COMPANION_MODEL", "AAC_COMPANION_COMPUTE")   # 转写交给语音服务以后作废(9.7)


def _flag(name: str, default: bool) -> bool:
    """默认开的:只有 0/false/no/off 关掉;默认关的:只有 1/true/yes/on 打开(写错了照默认)。"""
    v = (os.environ.get(name) or "").strip().lower()
    if not v:
        return default
    return v not in ("0", "false", "no", "off") if default else v in ("1", "true", "yes", "on")


def load(data_dir: Path | None = None) -> Config:
    """data_dir:测试用临时目录(不碰 companion/data 里真的配对和设备)。"""
    from .cert import generate_or_load_cert
    from .identity import load_or_create_instance_id  # 局部 import,避免循环

    data_dir = data_dir or DATA_DIR
    data_dir.mkdir(parents=True, exist_ok=True)
    instance_id = load_or_create_instance_id(data_dir)
    cert_file, key_file, cert_fp = generate_or_load_cert(data_dir, instance_id)
    return Config(
        host=os.environ.get("AAC_COMPANION_HOST", "0.0.0.0"),
        port=int(os.environ.get("AAC_COMPANION_PORT", "8765")),
        name=os.environ.get("AAC_COMPANION_NAME", _default_name()),
        speech=_flag("AAC_COMPANION_SPEECH", True),
        speech_test=_flag("AAC_COMPANION_SPEECH_TEST", False),
        pin=os.environ.get("AAC_COMPANION_PIN") or None,
        instance_id=instance_id,
        cert_file=cert_file,
        key_file=key_file,
        cert_fp=cert_fp,
        data_dir=data_dir,
        deprecated=tuple(k for k in DEPRECATED if os.environ.get(k)),
    )
