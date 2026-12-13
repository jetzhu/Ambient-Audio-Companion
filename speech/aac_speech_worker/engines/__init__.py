"""引擎的适配器(docs/speech-service-design.md 7.1、7.2)。一个适配器可以带好几个模型。

这一版有两个:`stub`(测试和故障注入用,不是转写)和 `sherpa_onnx`(SenseVoice-Small)。
`faster_whisper`(ct2 工作进程)按第 20 节复 2 挪到 S7,给显卡节点用。
"""
from __future__ import annotations

from .base import AsrEngine


def make(spec: dict) -> AsrEngine:
    adapter = spec.get("adapter")
    if adapter == "stub":
        from .stub import StubEngine
        return StubEngine(spec)
    if adapter == "sherpa_onnx":
        from .sherpa_onnx import SherpaOnnxEngine
        return SherpaOnnxEngine(spec)
    raise ValueError("unknown_adapter")
