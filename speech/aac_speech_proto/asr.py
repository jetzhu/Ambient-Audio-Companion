"""转写作业的请求体和结果,两头共用(docs/speech-service-design.md 5.5、5.9)。

请求体:(封着时先有钥匙帧)调度头 → 内容 → 音频若干帧(最后一帧带"最后"标记)。
调度头里只有档、引擎键、几段各多长;语言提示、热词在内容帧里。两份里都没有成员、采集、日期。
"""
from __future__ import annotations

import json

from . import frames as fr
from .messages import AUDIO_CODEC, AUDIO_RATE, BYTES_PER_SEC, job_bytes


def build_asr_body(sealer: fr.Sealer, job_id: str, engine: str, items: list[bytes | bytearray | memoryview],
                   priority: str = "bulk", content: dict | None = None, timestamps: str = "none",
                   drop: list[str] | None = None) -> bytes:
    w = fr.FrameWriter(sealer, job_bytes(job_id), fr.DIR_C2N)
    head = {"task": "asr", "priority": priority, "engine": engine, "timestamps": timestamps,
            "audio": {"codec": AUDIO_CODEC, "rate": AUDIO_RATE, "channels": 1},
            "items": [{"n": i, "ms": len(p) * 1000 // BYTES_PER_SEC, "bytes": len(p)} for i, p in enumerate(items)],
            "drop": list(drop or [])}
    parts = [w.frame(fr.HEAD, json.dumps(head).encode())]
    parts.append(w.frame(fr.CONTENT, json.dumps(content or {"lang": "auto"}, ensure_ascii=False).encode()))
    pcm = b"".join(bytes(p) for p in items)
    parts.extend(w.audio_frames(pcm, last=True))
    return b"".join(parts)


def build_command(sealer: fr.Sealer, job_id: str, cmd: dict) -> bytes:
    w = fr.FrameWriter(sealer, job_bytes(job_id), fr.DIR_C2N)
    return w.frame(fr.COMMAND, json.dumps(cmd).encode(), last=True)


def parse_result(sealer: fr.Sealer, job_id: str, body: bytes) -> dict:
    """节点回来的结果:必须是一帧、带"最后"标记的结果帧。不是的一律当传输错误(5.1)。"""
    frames = fr.read_all(sealer, job_bytes(job_id), fr.DIR_N2C, body, fr.MAX_LEN + fr.HEADER.size)
    if len(frames) != 1 or frames[0].kind != fr.RESULT:
        raise fr.FrameError("result")
    d = json.loads(frames[0].payload)
    if not isinstance(d, dict):
        raise fr.FrameError("result")
    return d
