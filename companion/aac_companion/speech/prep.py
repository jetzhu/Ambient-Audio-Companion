"""归档重转的准备:从手机的句子时间算出要交给节点的段,解 Opus,调音量,切成 ≤ 30 秒,打包成作业(计划 B.3、C8、C9、C12;
reports/Re-pass padding study.md 第 5 节)。

**一句一段**(CUT_VERSION = "sent-2"):
1. 只看**有字的**句子(手机的 text 或者已有的重转不空)。句子 [s, e] 往前放宽 padBeforeMs、往后放宽 padAfterMs(默认都是
   2000),但 `padCap = "midpoint"` 时不越过和有字的邻句之间空隙的中点:段和段不重叠,每段的字正好对一句(FireRed 经 sherpa
   没有时间戳,合起来的分不回去)。手机的句子大多首尾相接,所以多数地方放宽是 0;只有真的有空隙的地方才放。
2. 和"不转"的时间(忘掉的时间段、AAC 自己说话的时间 + 300 毫秒)重叠的句子不转(留手机的字);邻句的放宽在它的边上停住。
3. **跨切片接上**(carry-in):这条采集的第一句从 0 开始、同一部手机的上一条采集正好在这里结束时,这一句的音频 =
   上一条采集从它最后一句结束到末尾那一截 + 这一条的 [0, 句尾 + 放宽];上一条采集的最后一句因此不往后放宽(next_carries)。
4. 每段解码后把响度(250 毫秒一格的 RMS 的 p90)调到 levelDbfs(−20 dBFS),最多放大 maxGainDb(50 dB),削顶在 ±1.0。
5. 长于 30 秒的段在最安静的地方切开(engine.split_items),字接回这一句(join_texts)。
6. 节点的作业每个 ≤ 90 秒音频、≤ 6 MiB(8.1)。

**解码**:PyAV(前门的虚拟环境里本来就有,requirements.txt 写明了),从内存里的字节解,一次从头到尾;只留落在要的窗口里的
样本(16 kHz、单声道、16 位)。一次只解一小截(≤ 5 分钟的音频,C8),好让排队里有人在等的提问不用等一整条两小时的采集;
容器在几次之间留着,不从头再解。不写临时文件。

这里只有时间和数;手机的字只在 Sentence.text 里带着(给 sanity 数数),不进日志。
"""
from __future__ import annotations

import hashlib
import io
import json
import math
import sys
import threading
import warnings
from array import array
from dataclasses import dataclass, field

from ..engine import split_items

try:                                    # Python 3.12 有 audioop(C 写的,快);3.13 拿掉了,就用下面的慢办法
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", DeprecationWarning)
        import audioop  # type: ignore[import-not-found]
except ImportError:                     # pragma: no cover
    audioop = None  # type: ignore[assignment]

CUT_VERSION = "sent-2"
RATE = 16_000
BYTES_PER_MS = 32
MAX_ITEM_MS = 30_000
MIN_ITEM_MS = 300                       # 短于这个的不转(多是手机那里长度是 0 的句子,又接不上上一条采集)
JOB_MAX_MS = 90_000
JOB_MAX_BYTES = 6 << 20
PART_BYTES = 32 << 20                   # 一次准备的音频最多这么多(C9);多的分几次,解码接着往后走
DECODE_STEP_MS = 5 * 60_000             # 一次工作线程里的任务最多解这么多音频(C8)
BAND_MS = 250
AAC_TAIL_MS = 300                       # AAC 说完以后多躲 300 毫秒(8.3)


@dataclass
class Sentence:
    start_ms: int
    end_ms: int
    text: str = field(default="", repr=False)    # 手机的字:只给 sanity 数数,不进日志


@dataclass
class Prev:
    """上一条采集(同一部手机、正好接在这一条前面):跨切片接上用。"""
    cid: str
    audio_sha256: str
    duration_ms: int
    tail_start_ms: int                  # 它最后一句结束的地方(没有句子就是 0)
    avoid: list = field(default_factory=list)


@dataclass
class RepassInput:
    cid: str
    device_id: str | None
    capture_start_ms: int
    duration_ms: int
    audio_sha256: str | None
    day: str
    first_seen_at: int
    spans_hash: str
    sentences: list                     # [Sentence] 有字的,按时间
    avoid: list                         # [(a, b, kind)] 相对这条采集;kind = "forgotten" | "aac"
    prev: Prev | None = None
    next_carries: bool = False          # 下一条采集会把这条的尾巴接过去:最后一句不往后放宽


@dataclass
class Item:
    start_ms: int                       # 这一句(写回去的键:(start_ms, end_ms))
    end_ms: int
    lo: int                             # 这条采集里要的那一截
    hi: int
    carry: tuple | None = None          # 上一条采集里接过来的那一截 (a, b)
    text: str = field(default="", repr=False)

    @property
    def ms(self) -> int:
        return (self.hi - self.lo) + ((self.carry[1] - self.carry[0]) if self.carry else 0)


@dataclass
class CutPlan:
    items: list
    windows: list                       # 这条采集里要解的窗口(合并过的)
    prev_window: tuple | None
    speech_ms: int
    skipped: dict


def spans_hash(spans) -> str:
    """有字的句子的 (startMs, endMs) 列表的散列:手机改了句子就重做(ledger 的 spans_hash)。"""
    return hashlib.sha256(json.dumps(sorted([int(a), int(b)] for a, b in spans)).encode()).hexdigest()[:16]


def params_hash(p: dict) -> str:
    return hashlib.sha256(json.dumps(p, sort_keys=True).encode()).hexdigest()[:12]


def merge(windows) -> list[tuple[int, int]]:
    out: list[list[int]] = []
    for a, b in sorted((int(a), int(b)) for a, b in windows if b > a):
        if out and a <= out[-1][1]:
            out[-1][1] = max(out[-1][1], b)
        else:
            out.append([a, b])
    return [(a, b) for a, b in out]


def plan_spans(spans: list[tuple[int, int]], duration_ms: int, pad_before: int, pad_after: int, cap: str = "midpoint",
               next_carries: bool = False, stops: list[tuple[int, int]] | None = None) -> list[tuple[int, int] | None]:
    """每一句的 [lo, hi](不算跨切片接上的那截)。spans 按开始排好;stops = 邻句的放宽到这里停(不转的时间)。
    只用时间:stats.py 估人声小时也用它。"""
    out: list[tuple[int, int] | None] = []
    n = len(spans)
    for i, (s, e) in enumerate(spans):
        e = max(e, s)
        lo, hi = s - pad_before, e + pad_after
        if cap == "midpoint":
            if i > 0:
                lo = max(lo, (spans[i - 1][1] + s) // 2)
            if i + 1 < n:
                hi = min(hi, (e + spans[i + 1][0]) // 2)
        if i == n - 1 and next_carries:
            hi = min(hi, e)
        for a, b in stops or []:
            if e <= a < hi:
                hi = a
            if lo < b <= s:
                lo = b
        lo, hi = max(0, min(lo, s)), min(duration_ms, max(hi, e))
        out.append((lo, hi) if hi > lo else None)
    return out


def cut_items(inp: RepassInput, p: dict) -> CutPlan:
    """手机的句子 → 要转的段(纯函数,只有时间)。p = Policy.cut_params()。"""
    sents = sorted(inp.sentences, key=lambda s: (s.start_ms, s.end_ms))
    skipped = {"aac_only": 0, "forgotten": 0, "too_short": 0}
    keep: list[Sentence] = []
    for s in sents:
        hit = next((k for a, b, k in inp.avoid if s.start_ms < b and a < max(s.end_ms, s.start_ms + 1)), None)
        if hit is not None:
            skipped["aac_only" if hit == "aac" else "forgotten"] += 1
            continue
        keep.append(s)
    # 放宽:邻句按所有有字的句子算(被跳过的也算邻句:它们的时间照样是别人说的话),停在不转的时间的边上
    all_spans = [(s.start_ms, s.end_ms) for s in sents]
    bounds = plan_spans(all_spans, inp.duration_ms, p["padBeforeMs"], p["padAfterMs"], p["padCap"], inp.next_carries,
                        [(a, b) for a, b, _k in inp.avoid])
    by_key = {(s.start_ms, s.end_ms): bounds[i] for i, s in enumerate(sents)}
    items: list[Item] = []
    prev_window = None
    for i, s in enumerate(keep):
        lohi = by_key.get((s.start_ms, s.end_ms))
        carry = None
        if (p.get("carryIn") and inp.prev is not None and s.start_ms == 0 and s is sents[0]
                and inp.prev.tail_start_ms < inp.prev.duration_ms):
            a, b = inp.prev.tail_start_ms, inp.prev.duration_ms
            if p.get("carryInMaxMs"):
                a = max(a, b - int(p["carryInMaxMs"]))
            for x, y, _k in inp.prev.avoid:                 # 上一条里不转的时间:只拿它后面的那截
                if x < b and a < y:
                    a = max(a, y)
            if b - a > 0:
                carry = (a, b)
                prev_window = carry
        lo, hi = lohi if lohi else (s.start_ms, s.start_ms)
        it = Item(s.start_ms, s.end_ms, lo, hi, carry, s.text)
        if it.ms < MIN_ITEM_MS:
            skipped["too_short"] += 1
            continue
        items.append(it)
    windows = merge((it.lo, it.hi) for it in items)
    speech = sum(b - a for a, b in windows) + ((prev_window[1] - prev_window[0]) if prev_window else 0)
    return CutPlan(items, windows, prev_window, speech, skipped)


def parts_of(items: list[Item], part_bytes: int = PART_BYTES) -> list[list[Item]]:
    """按时间分成几次准备,每次的音频 ≤ part_bytes(C9)。"""
    out: list[list[Item]] = []
    cur: list[Item] = []
    size = 0
    for it in items:
        b = it.ms * BYTES_PER_MS
        if cur and size + b > part_bytes:
            out.append(cur)
            cur, size = [], 0
        cur.append(it)
        size += b
    if cur:
        out.append(cur)
    return out


# ---------------------------------------------------------------- 解码
class _MemReader:
    """给 PyAV 的只读文件:直接读那一块 bytearray(不像 io.BytesIO 那样先整份复制一遍),清零的就是 PyAV 读的那一份。"""

    def __init__(self, buf: bytearray):
        self._buf = buf
        self._pos = 0

    def read(self, n: int = -1) -> bytes:
        size = len(self._buf)
        if n is None or n < 0:
            n = size - self._pos
        a = min(size, self._pos)
        b = min(size, a + n)
        self._pos = b
        return bytes(memoryview(self._buf)[a:b])

    def seek(self, off: int, whence: int = 0) -> int:
        base = 0 if whence == 0 else (self._pos if whence == 1 else len(self._buf))
        self._pos = max(0, base + int(off))
        return self._pos

    def tell(self) -> int:
        return self._pos

    def seekable(self) -> bool:
        return True

    def readable(self) -> bool:
        return True

    def close(self) -> None:
        self._buf = bytearray()


class WindowDecoder:
    """从内存里的 Ogg/Opus 解出几个窗口的 PCM(16 kHz、单声道、s16le)。一次 step() 最多往后解 step_ms 的音频。
    step() 在排队的工作线程里跑;wipe() 可以在别的线程里叫(重转被取消时):正在解的那一次做完以后它自己清,
    不在 PyAV 还在读的时候关容器。清零是尽力的:能改的缓冲(收到的整份 Ogg、各窗口的 PCM)清零,
    解码路上的 bytes 副本改不了,只能放掉。"""

    def __init__(self, data: bytes | bytearray, windows: list[tuple[int, int]]):
        self._data = data
        self.windows = list(windows)
        self.bufs = [bytearray() for _ in self.windows]
        self._samples = [(a * RATE // 1000, b * RATE // 1000) for a, b in self.windows]
        self.pos = 0                    # 解出来的样本数
        self.eof = False
        self._gen = None
        self._container = None
        self._reader = None
        self._next = 0                  # 第一个还没解满的窗口
        self._mu = threading.Lock()     # step() 和清掉不同时动 PyAV
        self._wipe_req = False
        self.wiped = False

    @property
    def decoded_ms(self) -> int:
        return self.pos * 1000 // RATE

    @property
    def done(self) -> bool:
        return self.wiped or self.eof or self._next >= len(self.windows)

    def _chunks(self):
        import av                       # 前门的依赖(requirements.txt 的 av);只在要解的时候才 import
        self._reader = _MemReader(self._data) if isinstance(self._data, bytearray) else io.BytesIO(self._data)
        self._container = av.open(self._reader, mode="r")
        stream = self._container.streams.audio[0]
        res = av.AudioResampler(format="s16", layout="mono", rate=RATE)
        for packet in self._container.demux(stream):
            for frame in packet.decode():
                for out in res.resample(frame):
                    yield bytearray(memoryview(out.planes[0])[: out.samples * 2])
        for out in res.resample(None):
            yield bytearray(memoryview(out.planes[0])[: out.samples * 2])

    def step(self, step_ms: int = DECODE_STEP_MS, until_ms: int | None = None) -> bool:
        """往后解,直到多解了 step_ms、或者解到 until_ms、或者要的窗口都满了、或者文件完了。返回是不是都完了。"""
        with self._mu:
            r = self._step(step_ms, until_ms)
        if self._wipe_req and not self.wiped:   # 解的时候有人要清:现在清(放开锁以后再看一次,不漏)
            self.wipe()
        return r

    def _step(self, step_ms: int, until_ms: int | None) -> bool:
        if self.done:
            return True
        if self._wipe_req:
            return True
        if self._gen is None:
            self._gen = self._chunks()
        stop = self.pos + step_ms * RATE // 1000
        if until_ms is not None:
            stop = min(stop, max(self.pos + 1, until_ms * RATE // 1000))
        while self.pos < stop and self._next < len(self.windows):
            try:
                chunk = next(self._gen)
            except StopIteration:
                self.eof = True
                break
            n = len(chunk) // 2
            c0, c1 = self.pos, self.pos + n
            i = self._next
            mv = memoryview(chunk)
            while i < len(self._samples):
                a, b = self._samples[i]
                if a >= c1:
                    break
                if b > c0:
                    x, y = max(a, c0), min(b, c1)
                    self.bufs[i] += mv[(x - c0) * 2:(y - c0) * 2]
                if b <= c1 and i == self._next:
                    self._next += 1
                i += 1
            mv.release()
            zero(chunk)
            self.pos = c1
        if self.done:
            self._close()
        return self.done

    def ready_until_ms(self) -> int:
        """这个时刻以前的窗口都解完了。"""
        return self.windows[self._next][0] if self._next < len(self.windows) and not self.eof else 1 << 62

    def pcm(self, a_ms: int, b_ms: int) -> bytearray:
        """[a, b] 这一截(必须在某个窗口里、已经解过);文件比时间短的地方就短一点。"""
        for (x, y), buf in zip(self.windows, self.bufs):
            if x <= a_ms and b_ms <= y:
                i0 = (a_ms - x) * BYTES_PER_MS
                i1 = (b_ms - x) * BYTES_PER_MS
                return bytearray(memoryview(buf)[i0:i1])
        raise KeyError("window")

    def drop_before(self, ms: int) -> None:
        """结束在 ms 以前的窗口不再要了:清零、放掉。"""
        for i, (x, y) in enumerate(self.windows):
            if y <= ms and self.bufs[i]:
                zero(self.bufs[i])
                self.bufs[i] = bytearray()

    def _close(self) -> None:
        """在锁里(或者没人在解时)调用:关容器,收到的整份 Ogg 清零。"""
        if self._gen is not None:
            try:
                self._gen.close()
            except Exception:  # noqa: BLE001
                pass
            self._gen = None
        if self._container is not None:
            try:
                self._container.close()
            except Exception:  # noqa: BLE001
                pass
            self._container = None
        if self._reader is not None:
            self._reader.close()
            self._reader = None
        if isinstance(self._data, bytearray):
            zero(self._data)
        self._data = b""

    def close(self) -> None:
        with self._mu:
            self._close()

    def wipe(self) -> None:
        """全清:容器关上,整份 Ogg 和各窗口的 PCM 清零。别的线程正在 step() 的话,它做完自己清。"""
        self._wipe_req = True
        if not self._mu.acquire(blocking=False):
            return
        try:
            self._close()
            for b in self.bufs:
                zero(b)
            self.bufs = [bytearray() for _ in self.windows]
            self.wiped = True
        finally:
            self._mu.release()


def zero(buf) -> None:
    """把一块 PCM 清零(bytearray);bytes 改不了,只能放掉。"""
    if isinstance(buf, bytearray) and buf:
        buf[:] = bytes(len(buf))


def decode_all(data: bytes, windows: list[tuple[int, int]]) -> WindowDecoder:
    """测试和命令行用:一口气解完。"""
    d = WindowDecoder(data, windows)
    while not d.step(10 * 60_000):
        pass
    return d


# ---------------------------------------------------------------- 音量
def _rms_bands(pcm) -> list[float]:
    n = BAND_MS * RATE // 1000 * 2
    out = []
    mv = memoryview(pcm)
    for i in range(0, len(pcm) - 1, n):
        chunk = mv[i:min(len(pcm), i + n)]
        chunk = chunk[: len(chunk) - len(chunk) % 2]
        if not len(chunk):
            continue
        if audioop is not None:
            out.append(float(audioop.rms(chunk, 2)))
        else:                                                         # pragma: no cover
            a = _samples(chunk)
            out.append(math.sqrt(sum(x * x for x in a[::2]) / max(1, len(a[::2]))))
    return out


def _samples(b) -> array:
    a = array("h")
    a.frombytes(bytes(b[: len(b) - len(b) % 2]))
    if sys.byteorder == "big":
        a.byteswap()
    return a


def level_db(pcm) -> float | None:
    """250 毫秒一格的 RMS 的 p90,dBFS;全是 0 时 None。"""
    bands = sorted(x for x in _rms_bands(pcm))
    if not bands or bands[-1] <= 0:
        return None
    p90 = bands[min(len(bands) - 1, int(math.ceil(0.9 * len(bands))) - 1)]
    return 20 * math.log10(max(p90, 1e-9) / 32768.0)


def normalize(pcm: bytearray, target_dbfs: float = -20.0, max_gain_db: float = 50.0) -> tuple[bytearray, float]:
    """把响度的 p90 调到 target(最多放大 max_gain_db;太响的也调下来),削顶。返回 (新的 PCM, 用了多少 dB)。
    原来那一块清零。"""
    lv = level_db(pcm)
    if lv is None:
        return pcm, 0.0
    gain = max(-30.0, min(max_gain_db, target_dbfs - lv))
    if abs(gain) < 0.1:
        return pcm, 0.0
    factor = 10 ** (gain / 20)
    if audioop is not None:
        tmp = audioop.mul(pcm, 2, factor)          # bytes:改不了,放掉
        out = bytearray(tmp)
        del tmp
    else:                                                             # pragma: no cover
        a = _samples(pcm)
        for i, x in enumerate(a):
            v = int(round(x * factor))
            a[i] = 32767 if v > 32767 else (-32768 if v < -32768 else v)
        if sys.byteorder == "big":
            a.byteswap()
        out = bytearray(a.tobytes())
    zero(pcm)
    return out, round(gain, 1)


# ---------------------------------------------------------------- 节点的段和作业
@dataclass
class Piece:
    item: int                           # 第几句(CutPlan.items 的下标)
    k: int                              # 这一句的第几截(长的切成几截)
    pcm: bytearray = field(repr=False)


def pieces_of(item_index: int, pcm: bytearray, max_item_s: int) -> list[Piece]:
    if len(pcm) <= max_item_s * RATE * 2:
        return [Piece(item_index, 0, pcm)]
    parts = split_items(pcm, max_item_s)               # 切出来的是 bytearray 的片
    out = [Piece(item_index, k, bytearray(p)) for k, p in enumerate(parts)]
    for p in parts:
        zero(p)
    zero(pcm)
    return out


def pack_jobs(pieces: list[Piece], max_ms: int = JOB_MAX_MS, max_bytes: int = JOB_MAX_BYTES) -> list[list[Piece]]:
    out: list[list[Piece]] = []
    cur: list[Piece] = []
    size = 0
    for p in pieces:
        if cur and (size + len(p.pcm) > max_bytes or (size + len(p.pcm)) // BYTES_PER_MS > max_ms):
            out.append(cur)
            cur, size = [], 0
        cur.append(p)
        size += len(p.pcm)
    if cur:
        out.append(cur)
    return out


# ---------------------------------------------------------------- 对一对手机的句子时间和音频(C11)
ALIGN_FRAME_MS = 50
ALIGN_RANGE_MS = 2000


def align_offset(pcm, spans: list[tuple[int, int]], range_ms: int = ALIGN_RANGE_MS) -> tuple[int, float] | None:
    """手机的句子挪多少毫秒,句子里面和外面的音量差最大:(偏移, 里面的平均 RMS / 外面的)。只有数。
    偏移是 −range…+range、每 50 毫秒一格;正的 = 音频里的声音比手机记的时间晚。"""
    n = ALIGN_FRAME_MS * RATE // 1000 * 2
    rms = []
    for i in range(0, len(pcm) - n + 1, n):
        chunk = bytes(pcm[i:i + n])
        rms.append(float(audioop.rms(chunk, 2)) if audioop is not None else
                   math.sqrt(sum(x * x for x in _samples(chunk)) / (n // 2)))
    if len(rms) < 20 or not spans:
        return None
    pre = [0.0]
    for v in rms:
        pre.append(pre[-1] + v)
    total, frames = pre[-1], len(rms)
    best = None
    for off in range(-range_ms, range_ms + 1, ALIGN_FRAME_MS):
        inside = cnt = 0.0
        last = 0
        for a, b in sorted(spans):
            fa = max(last, max(0, (a + off) // ALIGN_FRAME_MS))
            fb = min(frames, max(fa, (b + off) // ALIGN_FRAME_MS))
            if fb > fa:
                inside += pre[fb] - pre[fa]
                cnt += fb - fa
            last = max(last, fb)
        out_n = frames - cnt
        if cnt < 5 or out_n < 5:
            continue
        ratio = (inside / cnt) / max(1e-6, (total - inside) / out_n)
        if best is None or ratio > best[1]:
            best = (off, ratio)
    return best
