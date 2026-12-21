"""把手机录的 Ogg/Opus 的页时间改对,让 Firefox 也能放(网页「这一刻前后」听录音用)。

手机用 Android 的 MediaMuxer(MUXER_OUTPUT_OGG,app/.../audio/OpusEncoder.kt)写 Ogg:每个音频页的 granule position
记的是这页那个包**开始**的时间(第一个音频页是 0),RFC 7845 要的是这页最后一个完整包**结束**的时间。第一个音频页的
granule 比这页的样本数还小,等于说录音从负的时间开始,Firefox 认为文件坏了(MEDIA_ERR_SRC_NOT_SUPPORTED,
NS_ERROR_DOM_MEDIA_METADATA_ERR),一点都不放;Edge / Chrome 不在乎。

fix_granules(data):认出这种文件,就给每个音频页的 granule 加上这页那个包的样本数(48 kHz 计,按 Opus 的 TOC 字节算,
RFC 6716 3.1),再重算这页的 CRC;别的文件(本来就对的、不是 Ogg/Opus 的、看不懂的)原样还回去(同一个对象)。
只认手机实际写出来的样子:每个音频页正好一个完整的包、没有跨页的包。一页几个包时"包开始"指的是哪个包(第一个还是最后一个)
没见过真文件,猜错了时长和拖动就都不对,所以这种文件原样给。
只在内存里改,存着的文件和它的 sha256 不动(手机同步要比对)。纯 Python,不解码音频。
"""
from __future__ import annotations

import struct
import zlib

_HDR = struct.Struct("<4sBBqIIIB")          # capture, version, flags, granule, serial, seq, crc, nseg
_GRAN = struct.Struct("<q")
_CRC = struct.Struct("<I")
_CONT, _BOS, _EOS = 0x01, 0x02, 0x04

# Ogg 的 CRC:多项式 0x04C11DB7、不反转、初值 0、不异或。zlib.crc32 是同一个多项式的反转版(0xEDB88320):
# 每个字节先把位倒过来,用初值 0、不异或的 zlib 算,结果再整个倒过来,就是 Ogg 的 CRC(C 里算,比 Python 一字节一字节快得多)
_REV8 = bytes(int(f"{i:08b}"[::-1], 2) for i in range(256))


def _rev32(x: int) -> int:
    return int(f"{x:032b}"[::-1], 2)


def ogg_crc(data: bytes | bytearray | memoryview) -> int:
    """一页的 CRC(算的时候 CRC 那 4 个字节要是 0)。"""
    raw = zlib.crc32(bytes(data).translate(_REV8), 0xFFFFFFFF) ^ 0xFFFFFFFF
    return _rev32(raw)


# Opus 一帧多少样本(48 kHz),按 TOC 的配置号(高 5 位):0-11 SILK 10/20/40/60 ms,12-15 混合 10/20 ms,16-31 CELT 2.5/5/10/20 ms
_FRAME = [480, 960, 1920, 2880] * 3 + [480, 960] * 2 + [120, 240, 480, 960] * 4


def opus_samples(first: bytes) -> int | None:
    """一个 Opus 包的样本数(48 kHz)。first 是包的前两个字节(或更少)。看不懂的包回 None。"""
    if not first:
        return None                          # 空包:RFC 6716 里不合法,不猜
    toc = first[0]
    code = toc & 3
    if code == 0:
        n = 1
    elif code in (1, 2):
        n = 2
    else:
        if len(first) < 2:
            return None
        n = first[1] & 0x3F
        if n == 0:
            return None
    total = _FRAME[toc >> 3] * n
    return total if total <= 5760 else None  # 一个包最多 120 ms


class _Page:
    __slots__ = ("off", "end", "flags", "granule", "serial", "crc_ok", "done")

    def __init__(self, off, end, flags, granule, serial, crc_ok, done):
        self.off, self.end, self.flags, self.granule, self.serial = off, end, flags, granule, serial
        self.crc_ok, self.done = crc_ok, done   # done:这页上完成的包,每个是它的前两个字节


def _pages(b: bytes) -> list[_Page]:
    """从头一页一页地读,读到不成页的地方(截断、乱码)就停;后面的原样留着。"""
    out, i, n = [], 0, len(b)
    cur = None                               # 跨页还没完的包的前两个字节(None = 没有)
    while i + 27 <= n:
        cap, ver, flags, gran, serial, _seq, crc, nseg = _HDR.unpack_from(b, i)
        if cap != b"OggS" or ver != 0:
            break
        body0 = i + 27 + nseg
        if body0 > n:
            break
        lacing = b[i + 27:body0]
        end = body0 + sum(lacing)
        if end > n:
            break
        page = bytearray(b[i:end])
        page[22:26] = b"\0\0\0\0"
        crc_ok = ogg_crc(page) == crc
        if not (flags & _CONT):
            cur = None                       # 不是接着上一页的:上一页没完的包丢了
        done, o = [], body0
        for s in lacing:
            if cur is None:
                cur = b[o:o + min(s, 2)]
            elif len(cur) < 2:
                cur += b[o:o + min(s, 2 - len(cur))]
            o += s
            if s < 255:
                done.append(cur)
                cur = None
        out.append(_Page(i, end, flags, gran, serial, crc_ok, done))
        i = end
    return out


def fix_granules(data: bytes) -> bytes:
    """手机写的"包开始时间"的 Ogg/Opus → "包结束时间"的;别的原样还回去(同一个对象,一个字节都不变)。"""
    try:
        return _fix(data)
    except Exception:  # noqa: BLE001  无论如何不能因为这个放不出来:改不了就给原来的
        return data


def _fix(data: bytes) -> bytes:
    b = bytes(data)
    pages = _pages(b)
    if not pages or not (pages[0].flags & _BOS) or len(pages[0].done) != 1:
        return data
    head = pages[0].off + 27 + b[pages[0].off + 26]
    if b[head:head + 8] != b"OpusHead":
        return data
    serial = pages[0].serial
    if any(p.serial != serial for p in pages) or any(p.flags & _BOS for p in pages[1:]):
        return data                          # 多条流 / 一串接起来的:手机不这么写,不碰

    # 前两个包是 OpusHead、OpusTags;从第三个包开始是音频。每页记下这页那个音频包的样本数
    seen, audio = 0, []                      # audio:(页, 这页那个音频包的样本数)
    for p in pages:
        if seen >= 2:
            if len(p.done) != 1 or p.flags & _CONT:
                return data                  # 一页几个包、或者包跨页:不是手机写的样子,"开始"指哪个包说不准,不碰
            n = opus_samples(p.done[0])
            if n is None:
                return data
            audio.append((p, n))
        elif seen + len(p.done) > 2:
            return data                      # 头和音频包挤在一页上:不合 RFC 7845,不猜
        seen += len(p.done)
    if not audio:
        return data
    first, first_n = audio[0]
    if first.flags & _EOS:
        return data                          # 只有一页音频:granule 小可能是合法的截尾(RFC 7845 4.5)
    if first.granule >= first_n:
        return data                          # 本来就对
    if first.granule < 0:
        return data
    grans = [p.granule for p, _ in audio]
    if any(g < 0 for g in grans) or any(y < x for x, y in zip(grans, grans[1:])):
        return data                          # 时间往回走、或者有 -1:不是我们认得的那种,不碰

    out = bytearray(b)
    for p, n in audio:
        if not p.crc_ok:
            continue                         # 本来就坏的页:浏览器本来就扔,别把它"修好"
        _GRAN.pack_into(out, p.off + 6, p.granule + n)
        out[p.off + 22:p.off + 26] = b"\0\0\0\0"
        _CRC.pack_into(out, p.off + 22, ogg_crc(memoryview(out)[p.off:p.end]))
    return bytes(out)
