"""适配器的接口(docs/speech-service-design.md 7.1、7.3)。

引擎只收内存里的音频,**不收文件路径**,也不许自己先写成 WAV 再读(6.3)。
线上和管道里的音频是 16 kHz 单声道 s16le;`transcribe_pcm16` 把它转成 float32 数组交给 `transcribe`,
算完把数组填零。不需要 numpy 的适配器(stub)可以直接重写 `transcribe_pcm16`。
"""
from __future__ import annotations

import time

RATE = 16000


class EngineError(Exception):
    """带原因代码的异常;消息里只有代码,不带内容。"""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


class AsrEngine:
    adapter = "base"

    def __init__(self, spec: dict):
        self.spec = spec
        self.name: str = spec["name"]
        self.threads: int = int(spec.get("threads") or 1)
        self.decode: dict = dict(spec.get("decode") or {})
        self.loaded = False
        self.load_ms = 0

    # ---- 能力(5.4、7.3);质量和速度不在这里,是量出来的 ----
    def info(self) -> dict:
        return {"langs": [], "codeSwitch": False, "timestamps": "none", "hotwords": "none", "punct": False,
                "itn": False, "maxItemSec": 30, "streaming": False,
                "device": self.spec.get("device", "cpu"), "precision": self.spec.get("precision", "fp32")}

    def load(self) -> None:
        raise NotImplementedError

    def unload(self) -> None:
        self.loaded = False

    def ensure_loaded(self) -> int:
        """没装就装上;返回这次装载花的毫秒数(已经装着是 0)。"""
        if self.loaded:
            return 0
        t = time.monotonic()
        self.load()
        self.loaded = True
        self.load_ms = int((time.monotonic() - t) * 1000)
        return self.load_ms

    def transcribe(self, items: list, opts: dict) -> list[dict]:
        """items:16 kHz float32 的 numpy 数组。回每段一个 {text, lang, segments, error}。"""
        raise NotImplementedError

    def transcribe_pcm16(self, items: list[memoryview], opts: dict) -> list[dict]:
        import numpy as np
        arrays = []
        try:
            for mv in items:
                a = np.frombuffer(mv, dtype="<i2").astype(np.float32)
                a *= 1.0 / 32768.0
                arrays.append(a)
            return self.transcribe(arrays, opts)
        finally:
            for a in arrays:
                a.fill(0.0)

    def selftest(self) -> None:
        """装好以后转一段合成的声音(公开、和谁都无关);不出错就算过。不对字,字对不对是参照集的事。"""
        import math
        n = RATE
        pcm = bytearray(2 * n)
        for i in range(n):
            v = int(6000 * math.sin(2 * math.pi * 220 * i / RATE) * (0.5 + 0.5 * math.sin(2 * math.pi * 3 * i / RATE)))
            pcm[2 * i:2 * i + 2] = v.to_bytes(2, "little", signed=True)
        self.transcribe_pcm16([memoryview(pcm)], {"lang": "auto"})


def empty_result(error: str | None = None) -> dict:
    return {"text": "", "lang": None, "segments": [], "nbest": None, "speaker": None, "error": error}
