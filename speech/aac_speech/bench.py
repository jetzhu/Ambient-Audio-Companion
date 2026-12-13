"""量速度(docs/speech-service-design.md 5.7):经过服务本身量,不是直接调库。

两样:
1. **公开样本一句一句地交**(jfk.wav 这种,11 秒):每句一个 live 作业,等到结果。报两个实时率:
   引擎自己的(工作进程里推理的时间 ÷ 音频时长)和从请求到结果的(含 HTTP、帧、管道、排队)。
   只报这句的字里有没有预期的那一截(真假),不印字。
2. **合成的声音拼成一段长的**(或公开样本拼的:`--long-sample public`),走服务的 `bench` 指令,结果记进 data/bench/。
   FireRed、Qwen 这种在合成的声音上几乎不出字,算得比真话快,量它们要用 `public`。
默认连正在跑的本机节点;连不上或者带 `--temp` 时在临时目录里起一个一次性的节点。
"""
from __future__ import annotations

import asyncio
import time
import wave
from pathlib import Path

from aac_speech_proto.messages import BYTES_PER_SEC

from .localclient import LocalClient


def read_wav16k(p: Path) -> bytes:
    with wave.open(str(p), "rb") as wf:
        if wf.getframerate() != 16000 or wf.getnchannels() != 1 or wf.getsampwidth() != 2:
            raise ValueError("要 16 kHz 单声道 16 位的 WAV")
        return wf.readframes(wf.getnframes())


async def run(url: str, key: str, engine: str | None, sample: Path | None, expect: str | None, reps: int,
              synth_seconds: int, long_sample: str = "synthetic") -> dict:
    out: dict = {}
    async with LocalClient(url, key=key) as c:
        caps = (await c.capabilities()).data
        cands = [e for e in caps["asr"] if not e["test"] and (engine is None or engine in (e["id"], e["key"]))]
        if not cands:
            return {"error": "no_engine"}
        for e in cands:
            res: dict = {"engine": e["key"]}
            if sample:
                pcm = read_wav16k(sample)
                audio_s = len(pcm) / BYTES_PER_SEC
                await c.control({"op": "warm", "kind": "asr", "engine": e["key"], "holdS": 120})
                infer_ms, wall, hit = 0, 0.0, True
                for _ in range(reps):
                    t = time.monotonic()
                    _, r = await c.submit(e["key"], [pcm], priority="live", wait=60)
                    wall += time.monotonic() - t
                    if r.status != 200:
                        return {"error": f"http_{r.status}"}
                    item = r.data["result"]["items"][0]
                    infer_ms += r.data["result"]["timing"]["inferMs"]
                    if expect:
                        hit = hit and expect.lower() in (item["text"] or "").lower()
                res["sample"] = {"audioSec": round(audio_s, 2), "reps": reps,
                                 "engineRtf": round(infer_ms / 1000 / (audio_s * reps), 4),
                                 "serviceRtf": round(wall / (audio_s * reps), 4),
                                 "expectedPhraseFound": hit if expect else None}
            if synth_seconds:
                r = await c.control({"op": "bench", "kind": "asr", "engine": e["key"], "seconds": synth_seconds,
                                     "sample": long_sample})
                bid = r.data.get("bench")
                t0 = time.monotonic()
                while time.monotonic() - t0 < 3600:
                    b = (await c.get(f"/v1/bench/{bid}")).data
                    if b.get("state") != "running":
                        break
                    await asyncio.sleep(0.5)
                res["synthetic" if long_sample == "synthetic" else "long"] = b.get("result") or {"error": b.get("error")}
            out[e["id"]] = res
    return out
