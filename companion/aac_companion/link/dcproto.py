"""直连上跑的那层小协议 `dc-http/1`:把一次 HTTP 请求 / 应答拆成数据通道里的若干条消息。

一条有序、可靠的数据通道。每条消息:

    类型(1 字节) | 请求号 rid(4 字节,大端) | 内容

整条不超过 CHUNK(16 KiB:各家 WebRTC 实现都收得下的保守大小)。长的内容分成多条 *_BODY。

    手机 -> 电脑   REQ_HEAD   JSON {"method", "path", "headers": {..}}
                   REQ_BODY   原始字节           (0..n 条)
                   REQ_END    空
                   REQ_CANCEL 空                 (手机不等了:电脑停下这个请求、断开到上游的连接;2026-12-14 起。
                                                  老的电脑不认识它,照旧忽略;没有应答)
    电脑 -> 手机   RES_HEAD   JSON {"status", "headers": {..}}
                   RES_BODY   原始字节           (0..n 条,收到多少转多少,所以流式应答也行)
                   RES_END    空
                   RES_ERROR  JSON {"error"}     (出错时代替上面三种)

同一条连接上可以同时有几个请求,靠 rid 区分。手机端是 DcHttp.kt。
"""
from __future__ import annotations

import json
import struct

CHUNK = 16 * 1024
HEADER = 5
MAX_PAYLOAD = CHUNK - HEADER

REQ_HEAD, REQ_BODY, REQ_END, REQ_CANCEL = 0x01, 0x02, 0x03, 0x04
RES_HEAD, RES_BODY, RES_END, RES_ERROR = 0x11, 0x12, 0x13, 0x1F

LABEL = "dc-http/1"


def frame(mtype: int, rid: int, payload: bytes = b"") -> bytes:
    return struct.pack(">BI", mtype, rid) + payload


def frame_json(mtype: int, rid: int, obj) -> bytes:
    return frame(mtype, rid, json.dumps(obj, separators=(",", ":")).encode())


def parse(message) -> tuple[int, int, bytes]:
    if not isinstance(message, (bytes, bytearray)) or len(message) < HEADER:
        raise ValueError("太短,或者不是二进制消息")
    mtype, rid = struct.unpack(">BI", message[:HEADER])
    return mtype, rid, bytes(message[HEADER:])


def chunks(body: bytes, size: int = MAX_PAYLOAD):
    for i in range(0, len(body), size):
        yield body[i : i + size]
