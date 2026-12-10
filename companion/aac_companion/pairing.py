"""配对窗口 + 一次性 PIN + bearer token + 暴力防护(slice 3d-i)。

设计(tiered §5.1 方案 C):
- **配对默认关闭**;首启自动开窗(仅当还没配过任何设备时)/ `--pair` 显式开窗。窗口 N 分钟后自动关。
- 开窗时**轮换**一个新随机 6 位 PIN(或用 AAC_COMPANION_PIN 固定值便于联调)。
- 窗口外 `/v1/pair` 一律拒(不论 PIN 对错)。
- **暴力防护**:连续失败达阈值 → 锁定冷却 + 指数退避。
- 配对成功以后,前门在开窗时指定的成员名下加一台设备,把这台设备的钥匙和 token 发下去(household.py)。
  这里只管窗口、PIN 和暴力防护,不再存设备(升级前的 data/paired.json 由 household.py 迁成旧式设备)。

不引入时钟到顶层 import:用 time.monotonic()(daemon 内,非 Workflow 脚本沙箱)。
"""
from __future__ import annotations

import secrets
import time
from enum import Enum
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


class PairingStore:
    """线程安全:配对窗口 / PIN / 锁定(都是运行态,不存盘)。"""

    def __init__(self, pin_override: str | None = None):
        self._pin_override = pin_override  # 固定 PIN(联调用);None = 每次开窗随机
        self._lock = Lock()
        self.person: str | None = None    # 这次开窗配上的设备归谁
        # 窗口/锁定运行态
        self._window_pin: str | None = None
        self._window_expiry = 0.0   # monotonic
        self._fail_count = 0
        self._lock_until = 0.0      # monotonic

    # ---- 配对窗口 ----
    def open_window(self, duration_s: float = DEFAULT_WINDOW_S, person: str | None = None) -> str:
        """开窗:轮换新 PIN(或用固定值),清零失败计数。person:配上的设备归谁。返回当前 PIN。"""
        with self._lock:
            self.person = person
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
    def attempt_pair(self, pin: str) -> PairOutcome:
        """PIN 对不对、窗口开没开、锁没锁。OK 以后由调用方加设备。"""
        with self._lock:
            if not (self._window_pin is not None and time.monotonic() < self._window_expiry):
                return PairOutcome.CLOSED
            if time.monotonic() < self._lock_until:
                return PairOutcome.LOCKED
            if not secrets.compare_digest(pin or "", self._window_pin):
                self._fail_count += 1
                if self._fail_count >= FAIL_THRESHOLD:
                    backoff = min(LOCK_BASE_S * (2 ** (self._fail_count - FAIL_THRESHOLD)), LOCK_MAX_S)
                    self._lock_until = time.monotonic() + backoff
                return PairOutcome.BAD_PIN
            self._fail_count = 0
            return PairOutcome.OK


def generate_pin() -> str:
    """6 位数字 PIN(允许前导零)。"""
    return f"{secrets.randbelow(1_000_000):06d}"
