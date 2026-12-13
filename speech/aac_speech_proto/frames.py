"""帧:内容(音频、文字、热词、结果)都装在这里面(docs/speech-service-design.md 5.3)。

    帧   = kind(1) | flags(1) | len(4,大端) | 负载(len 字节)
    flags 第 0 位 = 这个方向的最后一帧(少了它 = 被截断,整个作业不收)
    flags 第 1 位 = 负载是明文(不封)。这一位是这一版加的(5.3 只定了第 0 位):
                    收的一方按"这次是不是封着的"核对它,封着的请求里出现明文帧、不封的请求里出现没标明文的帧,都当成坏帧。
                    封着的时候 flags 在 aad 里,所以这一位改不了。
    len 最大 1 MiB + 16。**先看 len,再分配内存**;超了整个请求或应答不收。

封不封由"加密器"(Sealer)决定。这一版只有 NullSealer(不封,本机节点用,6.7);
S1 加上 AES-256-GCM 的那一个以后,写帧、读帧的代码不变。帧号 n 是这个作业这个方向上第几个封着的帧,不在线上传。
"""
from __future__ import annotations

import struct
from dataclasses import dataclass
from typing import Iterator, Protocol

# ---- kind ----
KEY = 0x00         # 包着的作业钥匙(S1;不封的时候不许有)
HEAD = 0x01        # 调度头(JSON,没有内容)
AUDIO = 0x02       # 音频(PCM)
END = 0x03         # 流式转写里"说完了"
CONTENT = 0x04     # 内容(JSON:语言提示、热词、要念的字)
COMMAND = 0x05     # 管理指令(JSON,5.9)
RESULT = 0x11      # 结果(JSON)
TTS_AUDIO = 0x12   # 合成出的音频
EVENT = 0x13       # 流式里的中间结果
KINDS = {KEY, HEAD, AUDIO, END, CONTENT, COMMAND, RESULT, TTS_AUDIO, EVENT}

# ---- flags ----
FLAG_LAST = 0x01
FLAG_PLAIN = 0x02
_KNOWN_FLAGS = FLAG_LAST | FLAG_PLAIN

# ---- 方向(nonce 和 aad 里用) ----
DIR_C2N = 0x01     # 电脑 → 节点
DIR_N2C = 0x02     # 节点 → 电脑

HEADER = struct.Struct(">BBI")
MAX_PLAIN = 1 << 20            # 一帧的明文最多 1 MiB
MAX_LEN = MAX_PLAIN + 16       # 线上的 len 最大值(封着时末尾 16 字节校验)
CONTENT_TYPE = "application/aac-frames"


class FrameError(Exception):
    """帧不对、被截断、长度超限、明文和封着对不上。对外一律是 400 bad_frame;消息里不带任何内容。"""

    code = "bad_frame"


class Sealer(Protocol):
    """加密器。sealed = False 的是"什么都不做"的那一个。"""

    sealed: bool

    def seal(self, job: bytes, direction: int, kind: int, flags: int, n: int, plain: bytes) -> bytes: ...

    def open(self, job: bytes, direction: int, kind: int, flags: int, n: int, payload: bytes) -> bytes: ...


class NullSealer:
    """不封(只有本机登记的节点,6.7):负载就是明文,没有校验,没有钥匙帧。"""

    sealed = False

    def seal(self, job, direction, kind, flags, n, plain):
        return bytes(plain)

    def open(self, job, direction, kind, flags, n, payload):
        return payload


UNSEALED = NullSealer()


@dataclass
class Frame:
    kind: int
    flags: int
    payload: bytes          # 已经解开的明文(不封时就是线上那份)

    @property
    def last(self) -> bool:
        return bool(self.flags & FLAG_LAST)


class FrameWriter:
    """按顺序写一个方向上的帧。"""

    def __init__(self, sealer: Sealer, job: bytes, direction: int):
        self.sealer = sealer
        self.job = job
        self.direction = direction
        self._n = 0
        self._closed = False

    def frame(self, kind: int, plain: bytes | bytearray | memoryview, last: bool = False) -> bytes:
        if self._closed:
            raise FrameError("已经写过最后一帧")
        if kind not in KINDS or kind == KEY:
            raise FrameError("不认识的帧")
        if len(plain) > MAX_PLAIN:
            raise FrameError("一帧太大")
        flags = (FLAG_LAST if last else 0) | (0 if self.sealer.sealed else FLAG_PLAIN)
        payload = self.sealer.seal(self.job, self.direction, kind, flags, self._n, plain)
        if self.sealer.sealed:
            self._n += 1
        if len(payload) > MAX_LEN:
            raise FrameError("一帧太大")
        if last:
            self._closed = True
        return HEADER.pack(kind, flags, len(payload)) + payload

    def audio_frames(self, pcm: bytes | bytearray | memoryview, last: bool) -> Iterator[bytes]:
        """把一段 PCM 拆成不超过 1 MiB 的若干帧;last = 最后一帧带"最后"标记。"""
        mv = memoryview(pcm)
        if len(mv) == 0:
            if last:
                yield self.frame(AUDIO, b"", last=True)
            return
        for off in range(0, len(mv), MAX_PLAIN):
            chunk = mv[off:off + MAX_PLAIN]
            yield self.frame(AUDIO, chunk, last=last and off + MAX_PLAIN >= len(mv))


class FrameReader:
    """一块一块喂线上的字节,吐出解开的帧。先看 len 再分配;总字节数有上限;没有"最后一帧"就 finish() 报截断。"""

    def __init__(self, sealer: Sealer, job: bytes, direction: int, max_total: int):
        self.sealer = sealer
        self.job = job
        self.direction = direction
        self.max_total = max_total
        self._buf = bytearray()
        self._need: tuple[int, int, int] | None = None   # 读到了帧头:(kind, flags, len)
        self._n = 0
        self._total = 0
        self.done = False

    def feed(self, data: bytes) -> list[Frame]:
        self._total += len(data)
        if self._total > self.max_total:
            raise FrameError("请求太大")
        if self.done and data:
            raise FrameError("最后一帧之后还有字节")
        self._buf += data
        out: list[Frame] = []
        while True:
            if self._need is None:
                if len(self._buf) < HEADER.size:
                    break
                kind, flags, ln = HEADER.unpack_from(self._buf, 0)
                if ln > MAX_LEN:                 # 先查长度,再谈分配
                    raise FrameError("帧长超限")
                if kind not in KINDS:
                    raise FrameError("不认识的帧")
                if flags & ~_KNOWN_FLAGS:
                    raise FrameError("不认识的标记")
                if bool(flags & FLAG_PLAIN) == self.sealer.sealed:
                    raise FrameError("封不封和这次请求对不上")
                if kind == KEY and not self.sealer.sealed:
                    raise FrameError("不封的请求里不许有钥匙帧")
                del self._buf[:HEADER.size]
                self._need = (kind, flags, ln)
            kind, flags, ln = self._need
            if len(self._buf) < ln:
                break
            payload = bytes(self._buf[:ln])
            del self._buf[:ln]
            self._need = None
            plain = self.sealer.open(self.job, self.direction, kind, flags, self._n, payload)
            if self.sealer.sealed:
                self._n += 1
            fr = Frame(kind, flags, plain)
            out.append(fr)
            if fr.last:
                self.done = True
                if self._buf:
                    raise FrameError("最后一帧之后还有字节")
                break
        return out

    def finish(self) -> None:
        if not self.done or self._buf or self._need is not None:
            raise FrameError("被截断")


def read_all(sealer: Sealer, job: bytes, direction: int, data: bytes, max_total: int) -> list[Frame]:
    """一次读完一整份(应答体这种不大的)。"""
    r = FrameReader(sealer, job, direction, max_total)
    frames = r.feed(data)
    r.finish()
    return frames
