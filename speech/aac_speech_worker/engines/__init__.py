"""引擎的适配器(docs/speech-service-design.md 7.1、7.2)。一个适配器可以带好几个模型。

这一版有三个:
- `stub`(测试和故障注入用,不是转写);
- `sherpa_onnx`(SenseVoice、FireRedASR2-AED、X-ASR、Qwen3-ASR、Paraformer、Fun-ASR-Nano;CPU 或 CUDA);
- `faster_whisper`(Whisper;CPU,显卡那一套依赖下一轮)。
下一轮:`torch_native`(PyTorch 的 FireRedASR2、Qwen3-ASR,显卡)、`openai_audio`(本机回环上的模型服务器)。
`config.py` 的 ADAPTERS / PLANNED_ADAPTERS 和这里一致:设置里写了下一轮的适配器,读设置时就挡掉。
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
    if adapter == "faster_whisper":
        from .faster_whisper import FasterWhisperEngine
        return FasterWhisperEngine(spec)
    raise ValueError("unknown_adapter")
