"""手机录的 Ogg/Opus 改页时间(oggfix.py):"包开始"的改成"包结束"、CRC 重算对,别的文件一个字节都不动。

文件全在测试里拼出来(假的 Opus 包,只有 TOC 字节是真的样子),不用 ffmpeg,不碰 companion/data。
CRC 用这里自己的查表算法(多项式 0x04C11DB7、不反转、初值 0)另外核一遍,不信被测模块里的那个。

跑法:cd companion && .venv/bin/python -m tests.oggfix_test
"""
from __future__ import annotations

import os
import random
import struct
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion import oggfix  # noqa: E402

passed = 0


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


# ---- 独立的 CRC(查表、一字节一字节)和拼 Ogg 的小件

def _table() -> list[int]:
    t = []
    for i in range(256):
        r = i << 24
        for _ in range(8):
            r = ((r << 1) ^ 0x04C11DB7) & 0xFFFFFFFF if r & 0x80000000 else (r << 1) & 0xFFFFFFFF
        t.append(r)
    return t


TABLE = _table()


def ref_crc(data: bytes) -> int:
    c = 0
    for x in data:
        c = ((c << 8) & 0xFFFFFFFF) ^ TABLE[((c >> 24) & 0xFF) ^ x]
    return c


SERIAL = 0x1234ABCD
HEAD = b"OpusHead" + struct.pack("<BBHIhB", 1, 1, 104, 16000, 0, 0)       # 和手机的一样:预跳 104、16 kHz、单声道
TAGS = b"OpusTags" + struct.pack("<I", 7) + b"libopus" + struct.pack("<I", 0)


def page(flags: int, granule: int, seq: int, lacing: list[int], body: bytes) -> bytes:
    assert sum(lacing) == len(body)
    raw = b"OggS" + struct.pack("<BBqIII", 0, flags, granule, SERIAL, seq, 0) + bytes([len(lacing)]) + bytes(lacing) + body
    return raw[:22] + struct.pack("<I", ref_crc(raw)) + raw[26:]


def lace(n: int) -> list[int]:
    return [255] * (n // 255) + [n % 255]


def pkt(toc: int, size: int, rng: random.Random, frames_byte: int | None = None) -> bytes:
    """一个假 Opus 包:TOC 是真的,后面是随机字节。code 3 要第二个字节(帧数)。"""
    head = bytes([toc]) + (bytes([frames_byte]) if frames_byte is not None else b"")
    return head + bytes(rng.getrandbits(8) for _ in range(size - len(head)))


def phone_file(n: int, start_stamped: bool, seed: int = 1, eos: bool = False, size: int = 170) -> bytes:
    """手机那样:OpusHead、OpusTags 各一页,然后每页一个 20 ms 包(TOC 0xb8 = CELT 20 ms 单帧)。"""
    rng = random.Random(seed)
    out = [page(0x02, 0, 0, lace(len(HEAD)), HEAD), page(0, 0, 1, lace(len(TAGS)), TAGS)]
    for k in range(n):
        p = pkt(0xB8, size + rng.randrange(-20, 20), rng)
        g = (k if start_stamped else k + 1) * 960
        out.append(page(0x04 if eos and k == n - 1 else 0, g, 2 + k, lace(len(p)), p))
    return b"".join(out)


def pages_of(b: bytes) -> list[dict]:
    """逐页读出来(给测试核对用,自己的读法)。"""
    out, i = [], 0
    while i + 27 <= len(b) and b[i:i + 4] == b"OggS":
        flags = b[i + 5]
        gran, serial, seq, crc = struct.unpack_from("<qIII", b, i + 6)
        nseg = b[i + 26]
        end = i + 27 + nseg + sum(b[i + 27:i + 27 + nseg])
        if end > len(b):
            break                                 # 不全的一页
        zero = b[i:i + 22] + b"\0\0\0\0" + b[i + 26:end]
        out.append({"off": i, "end": end, "flags": flags, "gran": gran, "seq": seq, "crc_ok": ref_crc(zero) == crc})
        i = end
    return out


def same_but_granule_crc(a: bytes, b: bytes) -> bool:
    """两份只有各页的 granule 和 CRC 不一样(长度、页头别的字段、内容都一样)。"""
    if len(a) != len(b):
        return False
    pa = pages_of(a)
    for p in pa:
        o, e = p["off"], p["end"]
        if a[o:o + 6] != b[o:o + 6] or a[o + 14:o + 22] != b[o + 14:o + 22] or a[o + 26:e] != b[o + 26:e]:
            return False
    return pa[-1]["end"] == len(a) or a[pa[-1]["end"]:] == b[pa[-1]["end"]:]


# ---- 测试

def test_crc_and_toc() -> None:
    print("CRC 和 TOC")
    rng = random.Random(5)
    ok = all(oggfix.ogg_crc(d) == ref_crc(d) for d in [b"", b"\0", b"OggS", bytes(range(256))] +
             [bytes(rng.getrandbits(8) for _ in range(rng.randrange(1, 400))) for _ in range(50)])
    check("快的 CRC(借 zlib)和查表算的一样", ok)
    s = oggfix.opus_samples
    check("TOC:CELT 20 ms 单帧 960、SILK 60 ms 2880、混合 10 ms 480、CELT 2.5 ms 120",
          s(b"\xb8") == 960 and s(bytes([(3 << 3)])) == 2880 and s(bytes([(12 << 3)])) == 480 and s(bytes([(16 << 3)])) == 120)
    check("TOC:code 1/2 两帧、code 3 按第二个字节的帧数", s(bytes([0xB8 | 1])) == 1920 and s(bytes([0xB8 | 2])) == 1920
          and s(bytes([0xB8 | 3, 5])) == 4800)
    check("看不懂的包:空的、code 3 缺帧数、0 帧、超过 120 ms", s(b"") is None and s(bytes([0xB8 | 3])) is None
          and s(bytes([0xB8 | 3, 0])) is None and s(bytes([0x18 | 3, 3])) is None)


def test_phone_shape() -> None:
    print("手机写的文件(每页一个包,granule = 包开始)")
    src = phone_file(200, start_stamped=True)
    out = oggfix.fix_granules(src)
    ps = pages_of(out)
    check("第一个音频页 granule 0 → 960,往后每页加 960,最后一页 = 总样本数",
          [p["gran"] for p in ps[2:5]] == [960, 1920, 2880] and ps[-1]["gran"] == 200 * 960)
    check("头两页(OpusHead、OpusTags)granule 还是 0", ps[0]["gran"] == 0 and ps[1]["gran"] == 0)
    check("每页的 CRC 都对(另外算的)", all(p["crc_ok"] for p in ps) and len(ps) == 202)
    check("只改了 granule 和 CRC:长度、序号、内容都一样", same_but_granule_crc(src, out))
    check("改好的和手机要是按 RFC 写会写出来的一模一样", out == phone_file(200, start_stamped=False))
    check("改好的再改一遍:原样(同一个对象)", oggfix.fix_granules(out) is out)

    eos = phone_file(50, start_stamped=True, eos=True)
    pe = pages_of(oggfix.fix_granules(eos))
    check("最后一页带 EOS:也改,EOS 留着", pe[-1]["gran"] == 50 * 960 and pe[-1]["flags"] == 0x04 and pe[-1]["crc_ok"])

    cut = phone_file(30, start_stamped=True)
    cut = cut[:len(cut) - 60]                     # 录到一半被打断:最后一页只写了一半
    fixed = oggfix.fix_granules(cut)
    pc = pages_of(fixed)
    check("最后一页不全:完整的页照改,剩下的半页一个字节不动",
          len(fixed) == len(cut) and pc[-1]["gran"] == 29 * 960 and all(p["crc_ok"] for p in pc)
          and fixed[pc[-1]["end"]:] == cut[pc[-1]["end"]:])

    bad = bytearray(phone_file(20, start_stamped=True))
    p5 = pages_of(bytes(bad))[5]
    bad[p5["end"] - 1] ^= 0xFF                    # 一页内容坏了一个字节:CRC 对不上
    fixed = oggfix.fix_granules(bytes(bad))
    check("本来就坏了的页:原样留着(不替它把 CRC 算对),别的页照改",
          fixed[p5["off"]:p5["end"]] == bytes(bad[p5["off"]:p5["end"]]) and pages_of(fixed)[6]["gran"] == 5 * 960)


def test_correct_unchanged() -> None:
    print("本来就对的、不是 Ogg/Opus 的:原样")
    good = phone_file(100, start_stamped=False)
    check("包结束时间的文件:同一个对象", oggfix.fix_granules(good) is good)
    junk = os.urandom(5000)
    check("随机字节:原样", oggfix.fix_granules(junk) is junk)
    for name, b in [("空的", b""), ("只有 OggS", b"OggS"), ("页头不全", phone_file(3, True)[:20]),
                    ("WAV", b"RIFF" + os.urandom(100))]:
        check(f"{name}:原样", oggfix.fix_granules(b) is b)
    vorbis = page(0x02, 0, 0, lace(30), b"\x01vorbis" + bytes(23)) + page(0, 0, 1, [5], b"\x03vorb")
    check("别的 Ogg(Vorbis):原样", oggfix.fix_granules(vorbis) is vorbis)
    one = phone_file(1, start_stamped=True, eos=True)
    check("只有一页音频、带 EOS:granule 小可能是合法的截尾,不碰", oggfix.fix_granules(one) is one)
    two = phone_file(5, True)
    other = bytearray(two)
    struct.pack_into("<I", other, pages_of(two)[3]["off"] + 14, SERIAL + 1)  # 中间一页换了流号
    other = bytes(other)
    check("混着别的流:不碰", oggfix.fix_granules(other) is other)
    back = bytearray(phone_file(6, True))
    p4 = pages_of(bytes(back))[4]
    struct.pack_into("<q", back, p4["off"] + 6, 0)    # 时间往回走
    back = bytes(back)
    check("时间往回走:不是认得的那种,不碰", oggfix.fix_granules(back) is back)


def test_multi_and_continued() -> None:
    print("一页好几个包、一个包跨好几页:不是手机写的样子,原样给;OpusTags 跨页的照改")
    rng = random.Random(9)
    tags = b"OpusTags" + struct.pack("<I", 7) + b"libopus" + struct.pack("<I", 1) + struct.pack("<I", 400) + b"x" * 400
    # 一页几个包,每个时长不同:20 ms 单帧(960)、code 1 两帧 20 ms(1920)、code 3 三帧 10 ms(1440)
    a = [pkt(0xB8, 100, rng), pkt(0xB8 | 1, 120, rng), pkt(0xB0 | 3, 90, rng, 3)]     # 0xB0 = CELT 10 ms
    n_a = [960, 1920, 1440]

    def tag_pages() -> list[bytes]:
        tl = lace(len(tags))                                  # OpusTags 分两页:第一页不完(granule -1 由 RFC 规定)
        return [page(0x02, 0, 0, lace(len(HEAD)), HEAD), page(0, -1, 1, tl[:1], tags[:255]), page(0x01, 0, 2, tl[1:], tags[255:])]

    def multi(stamp: str) -> bytes:
        """页 3 放 a 的三个包,页 4 再放 a 的三个包。stamp:end = 按 RFC(最后一个包结束);
        first = 第一个包开始;last = 最后一个包开始(两种"包开始"的猜法,改哪种都可能改错)"""
        pages, t = tag_pages(), 0
        for seq in (3, 4):
            g = {"end": t + sum(n_a), "first": t, "last": t + n_a[0] + n_a[1]}[stamp]
            pages.append(page(0, g, seq, sum((lace(len(x)) for x in a), []), b"".join(a)))
            t += sum(n_a)
        return b"".join(pages)

    for stamp in ("first", "last", "end"):
        src = multi(stamp)
        check(f"一页三个包(granule = {stamp}):原样(同一个对象),不猜是哪个包的开始", oggfix.fix_granules(src) is src)

    # 一个包跨三页:前两页上没有包完成(granule -1)
    big = pkt(0xB8, 600, rng)
    pg = [page(0x02, 0, 0, lace(len(HEAD)), HEAD), page(0, 0, 1, lace(len(TAGS)), TAGS),
          page(0, 0, 2, lace(100), pkt(0xB8, 100, rng)),
          page(0, -1, 3, [255], big[:255]), page(0x01, -1, 4, [255], big[255:510]), page(0x01, 960, 5, [90], big[510:]),
          page(0, 1920, 6, lace(100), pkt(0xB8, 100, rng))]
    span = b"".join(pg)
    check("包跨页的:原样(同一个对象)", oggfix.fix_granules(span) is span)

    # 一个包正好 255 字节(lacing 255 后面跟 0):还是一个完整的包,照改
    one = [pkt(0xB8, 255, rng), pkt(0xB8, 100, rng), pkt(0xB8, 510, rng)]

    def p255(stamp_end: bool) -> bytes:
        pages = tag_pages()
        for k, x in enumerate(one):
            pages.append(page(0, (k + stamp_end) * 960, 3 + k, lace(len(x)), x))   # lace:正好 255 的倍数后面跟一个 0
        return b"".join(pages)
    src, want = p255(False), p255(True)
    out = oggfix.fix_granules(src)
    check("正好 255、510 字节的包、跨页的 OpusTags:改成包结束", out == want)
    check("改出来的每页 CRC 都对,OpusTags 第一页的 -1 没动",
          all(p["crc_ok"] for p in pages_of(out)) and pages_of(out)[1]["gran"] == -1)
    check("本来就对的这种文件:同一个对象", oggfix.fix_granules(want) is want)


def test_speed() -> None:
    print("速度")
    src = phone_file(11000, start_stamped=True, seed=3, size=190)   # 和手机差不多:3 分半、约 2 MB、一万多页
    t = time.perf_counter()
    out = oggfix.fix_granules(src)
    dt = time.perf_counter() - t
    t = time.perf_counter()
    oggfix.fix_granules(out)
    dt2 = time.perf_counter() - t
    print(f"      {len(src) / 1e6:.2f} MB、{len(pages_of(src))} 页:改 {dt * 1000:.0f} ms,认出本来就对 {dt2 * 1000:.0f} ms")
    check("2 MB 的手机文件不到 1 秒改完", len(src) > 2_000_000 and dt < 1.0 and out != src)


def main() -> None:
    test_crc_and_toc()
    test_phone_shape()
    test_correct_unchanged()
    test_multi_and_continued()
    test_speed()
    print(f"✅ Ogg 页时间测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
