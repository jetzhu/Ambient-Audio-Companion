"""一次性配对 + bearer token 鉴权。

POC 实现:companion 启动时持有一个 6 位 PIN(配置或随机)。手机出示 PIN → 下发不过期 token。
配对态持久化到 data/paired.json。撤销 = 删该文件条目(后续做撤销端点)。
"""
from __future__ import annotations

import json
import secrets
from dataclasses import dataclass, asdict
from pathlib import Path
from threading import Lock


@dataclass
class PairedDevice:
    token: str
    device_name: str
    paired_at_iso: str  # 由调用方传入(避免在库里引入时钟依赖)


class PairingStore:
    """线程安全的配对态存储(FastAPI 在线程池里跑同步 handler)。"""

    def __init__(self, path: Path, pin: str):
        self._path = path
        self._pin = pin
        self._lock = Lock()
        self._by_token: dict[str, PairedDevice] = {}
        self._load()

    # ---- 持久化 ----
    def _load(self) -> None:
        if not self._path.exists():
            return
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
            for d in raw.get("devices", []):
                dev = PairedDevice(**d)
                self._by_token[dev.token] = dev
        except (json.JSONDecodeError, TypeError, KeyError):
            # 损坏的配对文件不致命:当作空,重新配对即可
            self._by_token = {}

    def _save(self) -> None:
        payload = {"devices": [asdict(d) for d in self._by_token.values()]}
        self._path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    # ---- API ----
    def verify_pin(self, pin: str) -> bool:
        # 常量时间比较,避免计时侧信道
        return secrets.compare_digest(pin or "", self._pin)

    def pair(self, device_name: str, paired_at_iso: str) -> str:
        """配对成功 → 生成并持久化 token,返回之。"""
        token = secrets.token_urlsafe(32)
        with self._lock:
            self._by_token[token] = PairedDevice(token, device_name, paired_at_iso)
            self._save()
        return token

    def is_valid(self, token: str | None) -> bool:
        if not token:
            return False
        with self._lock:
            return token in self._by_token

    def device_count(self) -> int:
        with self._lock:
            return len(self._by_token)


def generate_pin() -> str:
    """6 位数字 PIN(允许前导零)。"""
    return f"{secrets.randbelow(1_000_000):06d}"
