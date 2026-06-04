"""转写引擎抽象 + 两种实现。

- StubEngine:不依赖任何模型,解析 WAV 头算时长,回占位文本。用于联调协议/配对/发现。
- FasterWhisperEngine:真转写(faster-whisper)。模型按需懒加载。

两者都吃「16k mono PCM16 的 WAV 字节」,对齐手机端 WavEncoder + 协议 v1。
"""
from __future__ import annotations

import io
import logging
import wave
from dataclasses import dataclass
from typing import Protocol

log = logging.getLogger("aac.engine")


@dataclass
class TranscribeResult:
    text: str
    lang: str
    duration_ms: int


class BadWav(ValueError):
    """body 不是合法 WAV(→ 415)。"""


def wav_duration_ms(wav_bytes: bytes) -> int:
    try:
        with wave.open(io.BytesIO(wav_bytes), "rb") as w:
            frames = w.getnframes()
            rate = w.getframerate() or 16_000
            return int(frames * 1000 / rate)
    except (wave.Error, EOFError) as e:
        raise BadWav(str(e)) from e


class Engine(Protocol):
    id: str

    def ready(self) -> bool: ...

    def transcribe(self, wav_bytes: bytes, lang: str = "auto") -> TranscribeResult: ...


class StubEngine:
    """无模型占位引擎:回 [stub] + 时长,验证整条链路。"""

    id = "stub"

    def ready(self) -> bool:
        return True

    def transcribe(self, wav_bytes: bytes, lang: str = "auto") -> TranscribeResult:
        dur = wav_duration_ms(wav_bytes)
        detected = "zh" if lang == "auto" else lang
        return TranscribeResult(
            text=f"[stub transcription {dur / 1000:.1f}s]",
            lang=detected,
            duration_ms=dur,
        )


class FasterWhisperEngine:
    """真转写。faster-whisper 懒加载(import + 模型在首次用时,避免启动阻塞 / 无依赖时也能起 stub)。"""

    id = "faster-whisper"

    def __init__(self, model_size: str = "base", compute_type: str = "int8"):
        self._model_size = model_size
        self._compute_type = compute_type
        self._model = None  # 懒加载

    def ready(self) -> bool:
        return self._model is not None

    def _ensure_model(self):
        if self._model is None:
            from faster_whisper import WhisperModel  # 懒 import:未装依赖时不影响 stub

            log.info("加载 faster-whisper 模型 size=%s compute=%s ...", self._model_size, self._compute_type)
            self._model = WhisperModel(self._model_size, compute_type=self._compute_type)
            log.info("模型就绪")
        return self._model

    def transcribe(self, wav_bytes: bytes, lang: str = "auto") -> TranscribeResult:
        duration_ms = wav_duration_ms(wav_bytes)  # 先校验 WAV(坏 → BadWav → 415)
        model = self._ensure_model()
        language = None if lang == "auto" else lang
        segments, info = model.transcribe(io.BytesIO(wav_bytes), language=language)
        text = "".join(seg.text for seg in segments).strip()
        return TranscribeResult(
            text=text,
            lang=getattr(info, "language", None) or (lang if lang != "auto" else "auto"),
            duration_ms=duration_ms,
        )


def build_engine(engine_id: str, model: str, compute_type: str) -> Engine:
    if engine_id == "faster-whisper":
        return FasterWhisperEngine(model_size=model, compute_type=compute_type)
    if engine_id == "stub":
        return StubEngine()
    raise ValueError(f"unknown engine: {engine_id!r} (expected 'stub' or 'faster-whisper')")
