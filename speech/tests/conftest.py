"""测试共用的东西。只用公开的 jfk.wav 和合成的声音;不碰任何人的录音、归档。
起的服务都听 127.0.0.1 上系统给的端口(不碰 8790),数据目录都在 pytest 的临时目录里。
"""
from __future__ import annotations

import asyncio
import sys
from pathlib import Path

import pytest

SPEECH = Path(__file__).resolve().parent.parent
REPO = SPEECH.parent
sys.path.insert(0, str(SPEECH))

JFK = REPO / "app" / "src" / "main" / "assets" / "test" / "jfk.wav"
SENSEVOICE_DIR = Path("/home/eavision/Projects/AAC/asr-bench/models/sensevoice")
LOCK = SPEECH / "models.lock"


def stub_raw(tmp: Path, **limits) -> dict:
    lim = {"live_worker": "off", "threads": 1, "live_quiet_s": 0, "idle_unload_s": 0}
    lim.update(limits)
    return {"service": {"listen": "127.0.0.1:0", "data_dir": str(tmp / "data"), "runtime_dir": str(tmp / "run"),
                        "models_lock": str(LOCK)},
            "limits": lim,
            "engines": {"asr": {"stub": {"adapter": "stub", "worker": "stub"}}}}


def pcm(seconds: float, seed: int = 1) -> bytes:
    """合成的声音(16 kHz s16le)。"""
    import math
    import random
    rnd = random.Random(seed)
    n = int(seconds * 16000)
    out = bytearray(2 * n)
    for i in range(n):
        v = int(3000 * math.sin(2 * math.pi * 200 * i / 16000) + rnd.gauss(0, 100))
        out[2 * i:2 * i + 2] = max(-32768, min(32767, v)).to_bytes(2, "little", signed=True)
    return bytes(out)


def run_service(raw: dict, base: Path, fn, power=None, log_file: Path | None = None):
    """在这个进程里起一个服务(工作进程是真的子进程),跑 fn(svc, client),再停掉。"""
    from aac_speech import log
    from aac_speech.clients import ClientStore
    from aac_speech.config import from_dict
    from aac_speech.localclient import LocalClient
    from aac_speech.server import Service

    log.setup(log_file)

    async def main():
        cfg = from_dict(raw, base)
        svc = Service(cfg, power_probe=power or (lambda: False))
        await svc.start()
        key = ClientStore(cfg.data_dir).add_ephemeral_local("test")
        try:
            async with LocalClient(f"http://127.0.0.1:{svc.port}", key=key) as c:
                return await fn(svc, c)
        finally:
            await svc.stop()

    return asyncio.run(main())


async def wait_for(pred, timeout: float = 20, step: float = 0.05):
    import time
    t0 = time.monotonic()
    while time.monotonic() - t0 < timeout:
        r = pred()
        if asyncio.iscoroutine(r):
            r = await r
        if r:
            return r
        await asyncio.sleep(step)
    raise TimeoutError("没有等到")


@pytest.fixture
def raw_stub(tmp_path):
    return stub_raw(tmp_path)


@pytest.fixture(autouse=True)
def _restore_environ():
    """每个测试完了把环境变量原样放回去(复审:check_cuda 直接写 os.environ 的 CUDA_VISIBLE_DEVICES,
    monkeypatch.delenv 在变量本来没有时什么都不记,漏到后面的测试,后面起的工作进程都只看得到 1 号卡)。
    os.environ 本身不换(子进程要从它拿环境),只在测试后改回原来的那些键和值。"""
    before = dict(os.environ)
    yield
    for k in set(os.environ) - set(before):
        del os.environ[k]
    for k, v in before.items():
        if os.environ.get(k) != v:
            os.environ[k] = v


# ---- 真模型的测试(重的):默认不跑,AAC_SPEECH_REAL_MODELS=1 才跑;模型目录不在也跳过 ----
import os  # noqa: E402

MODELS = Path("/home/eavision/Projects/AAC/asr-bench/models")
FIRERED_DIR = Path(os.environ.get("AAC_TEST_FIRERED_DIR") or
                   MODELS / "fire-red-asr2-int8" / "sherpa-onnx-fire-red-asr2-zh_en-int8-2026-02-26")
XASR_DIR = MODELS / "x-asr-zh-en-int8" / "sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03"
QWEN17_DIR = MODELS / "qwen3-asr-1.7b-q8"
FW_SMALL_DIR = MODELS / "fw-small"
REAL = os.environ.get("AAC_SPEECH_REAL_MODELS") == "1"


def real_model(path: Path, *modules: str):
    """真模型测试的标记:要 AAC_SPEECH_REAL_MODELS=1、模型目录在、这些包装着。"""
    import importlib.util
    missing = [m for m in modules if importlib.util.find_spec(m) is None]
    return pytest.mark.skipif(not REAL or not Path(path).is_dir() or bool(missing),
                              reason="真模型的测试:要 AAC_SPEECH_REAL_MODELS=1、模型目录和 " + ",".join(modules))


def letters(text: str) -> str:
    """只留字母和汉字、小写:比对公开样本里的那一句时不管标点、空格、大小写。"""
    return "".join(ch for ch in (text or "").lower() if ch.isalnum())


def jfk_pcm() -> bytes:
    import wave
    with wave.open(str(JFK), "rb") as wf:
        assert (wf.getframerate(), wf.getnchannels(), wf.getsampwidth()) == (16000, 1, 2)
        return wf.readframes(wf.getnframes())
