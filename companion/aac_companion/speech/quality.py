"""两份重转碰到一起时留哪一份(计划 B.9;S8 量出 q 以前的过渡规则,docs/speech-service-design.md 7.4、9.2)。

只比重转的三样(qwenText、qwenEngine、qwenAt);手机的第一遍 `text` 从来不动。

- q(qwenEngine):`pc/<引擎>` → 发表过的对话错误率(目录 convError / 100,prior_q);`qwen-local`(手机自己的
  Qwen3-ASR-0.6B)→ 0.1498;`cloud-chain` → 不知道;`pc-only`(老版本电脑的路)→ 最差(总是输);占位字 → 不收(S4 已经挡了)。
- 知道的 q 小的赢;差不到 5 % 算一样好,这时 qwenAt 新的赢。知道的赢不知道的。两个都不知道:qwenAt 新的赢(以前的做法)。
  存着的没有(空的)→ 拿来的。拿来的空的(手机没重转过)→ 留着存着的。
"""
from __future__ import annotations

import logging

log = logging.getLogger("aac.speech")

# S4 猜的先验表,按引擎**家族**(目录里没有对话错误率的才用它;fireredasr-aed-l 是 FireRedASR 第一版,不是 FireRedASR2)
FAMILY_PRIOR = {"qwen3-asr-1.7b": 0.10, "fireredasr-llm": 0.10, "fireredasr2-llm": 0.10, "fireredasr-aed-l": 0.12,
                "whisper-large-v3": 0.20, "sensevoice-small": 0.30, "paraformer": 0.30, "whisper-large-v3-turbo": 0.30,
                "whisper-small": 0.50, "x-asr-zh-en": 0.30}
UNKNOWN_Q = 0.90
QWEN_LOCAL_Q = 0.1498           # 手机上的 Qwen3-ASR-0.6B(目录里 qwen3-asr-0.6b-int8 的 Open VN 数)
WORST_Q = 9.0                   # pc-only:老版本电脑回的,总是输
TIE = 0.05


def _catalog():
    try:
        from aac_speech_proto import catalog     # 包的 __init__ 已经让它能 import 了
        return catalog.load()
    except Exception as e:  # noqa: BLE001
        log.warning("引擎目录读不了(%s):先验只用猜的表", type(e).__name__)
        return None


def prior_q(engine_id: str, unknown: float | None = UNKNOWN_Q, overrides: dict | None = None) -> float | None:
    """一个引擎的 q(小的好):policy.json 的 prior 覆盖 > 目录里的对话错误率 / 100 > 按家族猜的 > unknown(计划 B.8)。"""
    if overrides and engine_id in overrides:
        return float(overrides[engine_id])
    cat = _catalog()
    fam = None
    if cat is not None:
        e = cat.get(engine_id)
        if e is not None:
            v = (e.get("convError") or {}).get("value")
            if isinstance(v, (int, float)) and not isinstance(v, bool):
                return round(float(v) / 100, 4)
            fam = e.get("family")
    for k in (engine_id, fam):
        if k and k in FAMILY_PRIOR:
            return FAMILY_PRIOR[k]
    return unknown


def q_of(engine) -> float | None:
    """一份重转的引擎 → q(小的好);不知道是 None。"""
    if not isinstance(engine, str) or not engine:
        return None
    if engine.startswith("pc/"):
        return prior_q(engine[3:], unknown=None)
    if engine == "qwen-local":
        return QWEN_LOCAL_Q
    if engine == "pc-only":
        return WORST_Q
    return None                  # cloud-chain 和别的:不知道


def _has(seg: dict | None) -> bool:
    return bool(seg) and isinstance(seg.get("qwenText"), str) and bool(seg["qwenText"].strip())


def _at(seg: dict) -> int:
    try:
        return int(seg.get("qwenAt") or 0)
    except (TypeError, ValueError):
        return 0


def pick(stored: dict | None, incoming: dict | None) -> str:
    """"stored" 或 "incoming":这一句的重转三样用哪一份。"""
    if not _has(incoming):
        return "stored" if _has(stored) else "incoming"
    if not _has(stored):
        return "incoming"
    qs, qi = q_of(stored.get("qwenEngine")), q_of(incoming.get("qwenEngine"))
    if qs is not None and qi is not None:
        if abs(qs - qi) > TIE * max(qs, qi):
            return "stored" if qs < qi else "incoming"
        return "incoming" if _at(incoming) > _at(stored) else "stored"
    if qs is not None:
        return "stored"
    if qi is not None:
        return "incoming"
    return "incoming" if _at(incoming) > _at(stored) else "stored"
