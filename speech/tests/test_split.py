"""太长的一段在最静的地方切开(split.py):合成的声音,只用 numpy。"""
from __future__ import annotations

import numpy as np

from aac_speech_worker.engines.split import join_texts, split_on_silence

RATE = 16000


def tone(seconds: float, amp: float = 0.3) -> np.ndarray:
    t = np.arange(int(seconds * RATE), dtype=np.float32) / RATE
    return (amp * np.sin(2 * np.pi * 220 * t)).astype(np.float32)


def test_short_item_untouched():
    a = tone(10)
    (p,), = [split_on_silence(a, 55)]
    assert p is a


def test_cut_inside_the_gap():
    # 70 秒:53.2–54.2 秒是静音(上限 55、往回看 2 秒的那一窗里),要在静音里切
    a = np.concatenate([tone(53.2), np.zeros(int(1.0 * RATE), np.float32), tone(70 - 54.2)])
    pieces = split_on_silence(a, 55.0, look_back_s=2.0)
    assert len(pieces) == 2
    assert all(len(p) <= 55 * RATE for p in pieces)
    cut = len(pieces[0]) / RATE
    assert 53.2 <= cut <= 54.2
    assert sum(len(p) for p in pieces) == len(a)
    assert np.shares_memory(pieces[0], a)                 # 切片,不拷贝


def test_long_item_many_pieces():
    rng = np.random.default_rng(1)
    a = (rng.standard_normal(200 * RATE) * 0.1).astype(np.float32)
    pieces = split_on_silence(a, 55.0)
    assert len(pieces) == 4 and all(len(p) <= 55 * RATE for p in pieces)
    assert sum(len(p) for p in pieces) == len(a)


def test_join_texts():
    assert join_texts(["你好", "世界"]) == "你好世界"
    assert join_texts(["hello", "world"]) == "hello world"
    assert join_texts(["我们用", "GPU"]) == "我们用GPU"
    assert join_texts(["ok", "", "  ", "好的"]) == "ok好的"
    assert join_texts(["你好，", "world"]) == "你好，world"
    assert join_texts([]) == ""
