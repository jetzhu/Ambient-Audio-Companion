"""管事的进程和工作进程之间的消息(docs/speech-service-design.md 7.1)。

一条消息 = 头的长度(4,大端)| 负载的长度(4,大端)| JSON 头 | 原始字节(PCM)。
走的是一对匿名管道(工作进程的标准输入和它启动时另开的一个输出描述符):只在内存里,不是文件,不经 TCP。
Linux 和 Windows 上都是同一套。
"""
from __future__ import annotations

import json
import struct
from typing import BinaryIO

LEN = struct.Struct(">II")
MAX_HEAD = 1 << 20
MAX_PAYLOAD = 64 << 20


class PipeError(Exception):
    pass


def pack(head: dict, payload: bytes | bytearray | memoryview = b"") -> list:
    """返回要写的几块(不拼成一整块,省一次大拷贝)。"""
    hb = json.dumps(head, separators=(",", ":"), ensure_ascii=False).encode()
    if len(hb) > MAX_HEAD or len(payload) > MAX_PAYLOAD:
        raise PipeError("消息太大")
    return [LEN.pack(len(hb), len(payload)), hb, payload]


def write_sync(f: BinaryIO, head: dict, payload: bytes | bytearray | memoryview = b"") -> None:
    for part in pack(head, payload):
        if len(part):
            f.write(part)
    f.flush()


def _read_exact(f: BinaryIO, n: int, into: bytearray | None = None) -> bytes | bytearray:
    buf = into if into is not None else bytearray(n)
    mv = memoryview(buf)
    got = 0
    while got < n:
        k = f.readinto(mv[got:n])  # type: ignore[attr-defined]
        if not k:
            raise EOFError
        got += k
    return buf


def read_sync(f: BinaryIO) -> tuple[dict, bytearray]:
    """读一条。负载放在 bytearray 里,用完能填零。"""
    hl, pl = LEN.unpack(bytes(_read_exact(f, LEN.size)))
    if hl > MAX_HEAD or pl > MAX_PAYLOAD:
        raise PipeError("消息太大")
    head = json.loads(bytes(_read_exact(f, hl)))
    payload = bytearray(pl)
    if pl:
        _read_exact(f, pl, payload)
    return head, payload


async def read_async(reader) -> tuple[dict, bytearray]:
    """asyncio.StreamReader 版。"""
    hl, pl = LEN.unpack(await reader.readexactly(LEN.size))
    if hl > MAX_HEAD or pl > MAX_PAYLOAD:
        raise PipeError("消息太大")
    head = json.loads(await reader.readexactly(hl))
    payload = bytearray(await reader.readexactly(pl)) if pl else bytearray()
    return head, payload
