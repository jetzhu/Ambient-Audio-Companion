"""太长的一段在最静的地方切开、分开转、再接起来(计划 A.3)。只用 numpy。

FireRedASR2 一次最多吃 60 秒(更长会编出字来,过 200 秒直接出错)。节点平时已经把每段卡在 30 秒(`limits.max_item_sec`),
前门也切到 30 秒以内,所以这一步平时用不上;它在这里是为了以后谁把 `max_item_sec` 调到 60、或者别的调用方,
都不可能把超过上限的一段喂给模型。

切法(和 S4 的 `engine.split_items` 一样的规则):从头开始,每到上限之前的 `look_back_s` 秒里找能量最小的那一个 20 ms 小格,
在那里切;接字时两边有一边是 CJK 字就直接接,不然中间放一个空格。
"""
from __future__ import annotations

from .textfix import is_cjk

RATE = 16000
FRAME = RATE // 50                       # 20 ms


def split_on_silence(a, max_s: float, look_back_s: float = 2.0, rate: int = RATE) -> list:
    """把一个 float32 数组切成每块不超过 max_s 秒的几块(回的是原数组的切片,不拷贝)。"""
    import numpy as np
    n = len(a)
    limit = int(max_s * rate)
    if n <= limit:
        return [a]
    back = max(FRAME, int(look_back_s * rate))
    out = []
    pos = 0
    while n - pos > limit:
        lo = pos + max(limit - back, FRAME)
        hi = pos + limit
        seg = np.asarray(a[lo:hi], dtype=np.float32)
        frames = len(seg) // FRAME
        if frames <= 0:
            cut = hi
        else:
            e = (seg[: frames * FRAME].reshape(frames, FRAME) ** 2).sum(axis=1)
            i = int(e.argmin())
            cut = lo + i * FRAME + FRAME // 2   # 最静那一格的正中间
        out.append(a[pos:cut])
        pos = cut
    out.append(a[pos:])
    return out


def _tight(ch: str) -> bool:
    """CJK 字和全角标点:接缝这边不加空格。"""
    o = ord(ch)
    return is_cjk(ch) or 0x3000 <= o <= 0x303F or 0xFF00 <= o <= 0xFFEF


def join_texts(texts: list[str]) -> str:
    """接起来:接缝两边有一边是 CJK 字就不加空格,不然加一个。空的跳过。"""
    out = ""
    for t in texts:
        t = (t or "").strip()
        if not t:
            continue
        if out and not (_tight(out[-1]) or _tight(t[0])):
            out += " "
        out += t
    return out
