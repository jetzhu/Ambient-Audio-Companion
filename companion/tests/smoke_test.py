"""slice 1 冒烟测试:在进程内(FastAPI TestClient)跑完整 HTTP 链路。

不开真端口、不开 mDNS(不进入 lifespan),也不起语音服务:没有语音节点时转写回 503(不回占位的字)。
跑法:
    cd companion
    .venv\\Scripts\\python -m tests.smoke_test     (或 python tests/smoke_test.py)
"""
from __future__ import annotations

import io
import math
import os
import struct
import sys
import wave
from pathlib import Path

# 确保 companion/ 在 import 路径上(支持 `python tests/smoke_test.py` 与 `-m tests.smoke_test` 两种跑法)
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

# Windows 控制台默认 cp1252,打不出中文 → 强制 UTF-8 输出
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass


# 配对和设备写在临时目录里:不碰 companion/data(那里是这台电脑真的配对和设备,常驻的直连服务也在用)
import tempfile
DATA = Path(tempfile.mkdtemp(prefix="aac-smoke-"))


def make_sine_wav(seconds: float = 1.0, freq: float = 440.0, rate: int = 16_000) -> bytes:
    """生成 16k mono PCM16 的 WAV(对齐手机端 WavEncoder)。"""
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        n = int(seconds * rate)
        frames = bytearray()
        for i in range(n):
            v = int(0.3 * 32767 * math.sin(2 * math.pi * freq * i / rate))
            frames += struct.pack("<h", v)
        w.writeframes(bytes(frames))
    return buf.getvalue()


def main() -> int:
    # 固定 PIN,确保可重复
    os.environ["AAC_COMPANION_PIN"] = "000000"

    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.server import create_app

    app = create_app(load(DATA), force_pair_window=True)  # 强制开配对窗口(否则已有配对设备时窗口默认关)
    client = TestClient(app)  # 不用 with → 跳过 lifespan(不起 mDNS)

    wav = make_sine_wav(seconds=2.0)
    ok = True

    def check(name: str, cond: bool, extra: str = "") -> None:
        nonlocal ok
        ok = ok and cond
        print(f"  [{'PASS' if cond else 'FAIL'}] {name} {extra}")

    # 1) health
    r = client.get("/health")
    check("GET /health 200", r.status_code == 200, str(r.json()))
    check("health.engine == none(没有语音节点)", r.json().get("engine") == "none" and r.json().get("ready") is False)
    iid = r.json().get("id")
    check("health.id 非空(实例 ID)", bool(iid), f"id={iid}")
    fp = r.json().get("cert_fp")
    check("health.cert_fp 64 位 hex(自签证书指纹)", isinstance(fp, str) and len(fp) == 64, f"len={len(fp or '')}")

    # 2) 未鉴权访问转写 → 401
    r = client.post("/v1/transcribe", content=wav)
    check("transcribe 无 token → 401", r.status_code == 401, str(r.json()))

    # 3) 错 PIN → 401
    r = client.post("/v1/pair", json={"device_name": "Pixel 6a", "pin": "999999"})
    check("pair 错 PIN → 401", r.status_code == 401)

    # 4) 正确配对 → token
    r = client.post("/v1/pair", json={"device_name": "Pixel 6a", "pin": "000000"})
    check("pair 正确 → 200", r.status_code == 200)
    token = r.json().get("token", "")
    check("拿到 token", bool(token))
    check("pair.id == health.id(配对回带实例 ID)", r.json().get("id") == iid, f"pair.id={r.json().get('id')}")
    auth = {"Authorization": f"Bearer {token}"}

    # 5) 带 token 转写:没有语音节点 → 503 engine_unavailable,绝不回占位的字(9.7)
    r = client.post("/v1/transcribe?lang=auto", content=wav, headers=auth)
    body = r.json()
    check("transcribe 带 token、没有语音节点 → 503", r.status_code == 503, str(body))
    check("error == engine_unavailable,reason == no_nodes", body.get("error") == "engine_unavailable" and body.get("reason") == "no_nodes")
    check("没有 text(不回占位的字)", "text" not in body)

    # 6) 一次调用转写+翻译:同一条路,同样 503
    r = client.post("/v1/transcribe-translate?target=en", content=wav, headers=auth)
    check("transcribe-translate → 503 engine_unavailable", r.status_code == 503 and r.json().get("error") == "engine_unavailable")
    check("没有 original", "original" not in r.json())

    # 7) 坏 WAV → 415
    r = client.post("/v1/transcribe", content=b"not a wav", headers=auth)
    check("坏 WAV → 415", r.status_code == 415, str(r.json()))

    # 8) 暴力锁定:新窗口,连错 5 次 → 第 6 次 429 locked
    app2 = create_app(load(DATA), force_pair_window=True)
    c2 = TestClient(app2)
    codes = [c2.post("/v1/pair", json={"device_name": "x", "pin": "111111"}).status_code for _ in range(5)]
    check("连错 5 次均 401", all(s == 401 for s in codes), str(codes))
    r = c2.post("/v1/pair", json={"device_name": "x", "pin": "111111"})
    check("第 6 次 → 429 locked", r.status_code == 429, str(r.json()))

    # 9) 配对窗口关闭(force=False 且已有配对设备)→ 403 pairing_closed
    app3 = create_app(load(DATA), force_pair_window=False)
    c3 = TestClient(app3)
    r = c3.post("/v1/pair", json={"device_name": "x", "pin": "000000"})
    check("窗口关 → 403 pairing_closed", r.status_code == 403, str(r.json()))

    print("\n" + ("✅ 全部通过" if ok else "❌ 有失败项"))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
