"""配对窗口 + 一次性 PIN + bearer token + 暴力防护(slice 3d-i)。

设计(tiered §5.1 方案 C):
- **配对默认关闭**;首启自动开窗(仅当还没配过任何设备时)/ `--pair` 显式开窗。窗口 N 分钟后自动关。
- 开窗时**轮换**一个新随机 6 位 PIN(或用 AAC_COMPANION_PIN 固定值便于联调)。
- 窗口外 `/v1/pair` 一律拒(不论 PIN 对错)。
- **暴力防护**:连续失败达阈值 → 锁定冷却 + 指数退避。
- 配对成功下发不过期 bearer token,持久化到 data/paired.json。

不引入时钟到顶层 import:用 time.monotonic()(daemon 内,非 Workflow 脚本沙箱)。
"""
from __future__ import annotations

import json
import secrets
import time
from dataclasses import dataclass, asdict
from enum import Enum
from pathlib import Path
from threading import Lock

# 暴力防护参数
FAIL_THRESHOLD = 5          # 连续失败到此触发锁定
LOCK_BASE_S = 60.0          # 首次锁定冷却
LOCK_MAX_S = 3600.0         # 退避上限
DEFAULT_WINDOW_S = 300.0    # 配对窗口默认 5 分钟


class PairOutcome(Enum):
    CLOSED = "pairing_closed"   # 窗口未开 → 403
    LOCKED = "locked"           # 暴力锁定中 → 429
    BAD_PIN = "bad_pin"         # PIN 错 → 401
    OK = "ok"                   # 成功


@dataclass
class PairedDevice:
    token: str
    device_name: str
    paired_at_iso: str


class PairingStore:
    """线程安全:已配对设备(持久) + 配对窗口/PIN/锁定(运行态)。"""

    def __init__(self, path: Path, pin_override: str | None = None):
        self._path = path
        self._pin_override = pin_override  # 固定 PIN(联调用);None = 每次开窗随机
        self._lock = Lock()
        self._by_token: dict[str, PairedDevice] = {}
        # 窗口/锁定运行态
        self._window_pin: str | None = None
        self._window_expiry = 0.0   # monotonic
        self._fail_count = 0
        self._lock_until = 0.0      # monotonic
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
            self._by_token = {}

    def _save(self) -> None:
        payload = {"devices": [asdict(d) for d in self._by_token.values()]}
        self._path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    # ---- 配对窗口 ----
    def open_window(self, duration_s: float = DEFAULT_WINDOW_S) -> str:
        """开窗:轮换新 PIN(或用固定值),清零失败计数。返回当前 PIN。"""
        with self._lock:
            self._window_pin = self._pin_override or generate_pin()
            self._window_expiry = time.monotonic() + duration_s
            self._fail_count = 0
            self._lock_until = 0.0
            return self._window_pin

    def close_window(self) -> None:
        with self._lock:
            self._window_pin = None
            self._window_expiry = 0.0

    def window_open(self) -> bool:
        return self._window_pin is not None and time.monotonic() < self._window_expiry

    def window_remaining_s(self) -> float:
        return max(0.0, self._window_expiry - time.monotonic()) if self.window_open() else 0.0

    def current_pin(self) -> str | None:
        """当前窗口 PIN(窗口关则 None)。仅供本机日志显示。"""
        return self._window_pin if self.window_open() else None

    def lock_remaining_s(self) -> float:
        return max(0.0, self._lock_until - time.monotonic())

    # ---- 配对尝试 ----
    def attempt_pair(self, pin: str, device_name: str, paired_at_iso: str) -> tuple[PairOutcome, str | None]:
        """返回 (结果, token?)。token 仅在 OK 时非空。"""
        with self._lock:
            if not (self._window_pin is not None and time.monotonic() < self._window_expiry):
                return PairOutcome.CLOSED, None
            if time.monotonic() < self._lock_until:
                return PairOutcome.LOCKED, None
            if not secrets.compare_digest(pin or "", self._window_pin):
                self._fail_count += 1
                if self._fail_count >= FAIL_THRESHOLD:
                    backoff = min(LOCK_BASE_S * (2 ** (self._fail_count - FAIL_THRESHOLD)), LOCK_MAX_S)
                    self._lock_until = time.monotonic() + backoff
                return PairOutcome.BAD_PIN, None
            # 成功:发 token,清零失败
            token = secrets.token_urlsafe(32)
            self._by_token[token] = PairedDevice(token, device_name, paired_at_iso)
            self._fail_count = 0
            self._save()
            return PairOutcome.OK, token

    # ---- token 校验 ----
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
