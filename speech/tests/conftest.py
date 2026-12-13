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
