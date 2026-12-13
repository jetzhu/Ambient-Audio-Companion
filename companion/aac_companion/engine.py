"""WAV 的检查和切段;转写交给语音服务(speech/router.py)。占位引擎只作为语音服务的测试适配器存在(9.7)。

- read_pcm16:手机交来的 WAV 必须是 16 kHz、单声道、16 位 PCM(手机的 WavEncoder 就是这样),不是就 BadWav(→ 415)。
- split_items:节点一段最多收 30 秒(max_item_sec);长的在声音最小的地方切开(只用标准库)。
- join_texts:几段的字接回去;接缝两边有一边是中日韩文字就不加空格,否则加一个。
"""
from __future__ import annotations

import io
import sys
import wave
from array import array

RATE = 16_000
BYTES_PER_SEC = RATE * 2
FRAME = 320                 # 20 ms
SEARCH_S = 2.0              # 在上限前面这么长里找最安静的地方
MIN_PIECE = RATE // 5       # 0.2 秒(样本数)


class BadWav(ValueError):
    """body 不是能收的 WAV(→ 415)。"""


def wav_duration_ms(wav_bytes: bytes) -> int:
    try:
        with wave.open(io.BytesIO(wav_bytes), "rb") as w:
            frames = w.getnframes()
            rate = w.getframerate() or RATE
            return int(frames * 1000 / rate)
    except (wave.Error, EOFError) as e:
        raise BadWav(str(e)) from e


def read_pcm16(wav_bytes: bytes) -> tuple[bytes, int]:
    """返回 (PCM 字节, 时长毫秒)。不是 16 kHz 单声道 16 位的 WAV 抛 BadWav。"""
    try:
        with wave.open(io.BytesIO(wav_bytes), "rb") as w:
            if w.getnchannels() != 1 or w.getsampwidth() != 2 or w.getframerate() != RATE:
                raise BadWav("need 16 kHz mono 16-bit WAV")
            pcm = w.readframes(w.getnframes())
    except (wave.Error, EOFError) as e:
        raise BadWav(str(e) or "not a WAV") from e
    pcm = pcm[: len(pcm) - len(pcm) % 2]
    return pcm, len(pcm) * 1000 // BYTES_PER_SEC


def _samples(pcm: bytes) -> array:
    a = array("h")
    a.frombytes(pcm[: len(pcm) - len(pcm) % 2])
    if sys.byteorder == "big":
        a.byteswap()
    return a


def split_items(pcm: bytes, max_s: float) -> list[bytes]:
    """切成每段最多 max_s 秒。每一刀切在上限前 2 秒里最安静的那 20 毫秒的中间(每帧隔 4 个样本取绝对值求和);
    除了本来就很短的一整段,不切出短于 0.2 秒的段。"""
    max_n = int(max_s * RATE)
    n = len(pcm) // 2
    if n <= max_n:
        return [pcm[: n * 2]]
    a = _samples(pcm)
    cuts = []
    start = 0
    while n - start > max_n:
        limit = start + max_n
        lo = max(start + MIN_PIECE, limit - int(SEARCH_S * RATE))
        best, best_e = limit, None
        f = limit - FRAME
        while f >= lo:                                    # 从后往前:一样安静时取靠后的(段长些)
            e = sum(abs(x) for x in a[f:f + FRAME:4])
            if best_e is None or e < best_e:
                best, best_e = f + FRAME // 2, e
            f -= FRAME
        cut = best
        if n - cut < MIN_PIECE:                           # 剩下的太短:往前挪,让最后一段有 0.2 秒
            cut = max(start + MIN_PIECE, n - MIN_PIECE)
        cuts.append(cut)
        start = cut
    out, prev = [], 0
    for c in cuts + [n]:
        out.append(pcm[prev * 2: c * 2])
        prev = c
    return out


def _cjk(ch: str) -> bool:
    o = ord(ch)
    return (0x2E80 <= o <= 0x9FFF or 0xAC00 <= o <= 0xD7AF or 0xF900 <= o <= 0xFAFF or 0xFE30 <= o <= 0xFE4F
            or 0xFF00 <= o <= 0xFFEF or 0x20000 <= o <= 0x2FA1F)


def join_texts(parts: list[str]) -> str:
    out = ""
    for p in (x.strip() for x in parts if isinstance(x, str)):
        if not p:
            continue
        if out and not (_cjk(out[-1]) or _cjk(p[0])):
            out += " "
        out += p
    return out
