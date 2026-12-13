"""真模型(重的,默认跳过;AAC_SPEECH_REAL_MODELS=1 才跑):FireRedASR2-AED 经过服务、FireRed 长段切开、
X-ASR、Qwen3-ASR-1.7B q8,模型文件对清单。只用公开的 jfk.wav;每个测试只装一个大模型,做完就放掉。
实时率印出来(pytest -s 看得到),不进日志、不落盘。"""
from __future__ import annotations

import asyncio
import gc
import time

import numpy as np
import pytest

from conftest import (FIRERED_DIR, JFK, LOCK, QWEN17_DIR, SENSEVOICE_DIR, XASR_DIR, jfk_pcm, letters,
                      real_model)

PHRASE = "asknotwhatyourcountrycandoforyou"
FIRE_DECODE = {"model_type": "fire_red_asr", "decoding_method": "greedy_search", "postprocess": "en-case-1"}


def fire_raw() -> dict:
    """这台电脑的样子:SenseVoice(main + live)+ FireRed(只有 main)。"""
    return {"service": {"models_lock": str(LOCK), "bench_sample": str(JFK)},
            "limits": {"live_worker": "on", "threads": 2},
            "workers": {"onnx-fire": {"runtime": "onnx", "live": False, "recycle_rss_mb": 3500}},
            "engines": {"asr": {
                "sensevoice-small": {
                    "adapter": "sherpa_onnx", "worker": "onnx", "model": str(SENSEVOICE_DIR),
                    "lock": "sensevoice-small-int8", "precision": "int8", "threads": 2,
                    "decode": {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"}},
                "fireredasr2-aed-int8": {
                    "adapter": "sherpa_onnx", "worker": "onnx-fire", "model": str(FIRERED_DIR),
                    "lock": "fireredasr2-aed-int8", "precision": "int8", "threads": 2, "decode": FIRE_DECODE,
                    "rtf_estimate": 1.0}}}}


def run_engine(spec: dict, pcm: bytes):
    from aac_speech_worker.engines import make
    e = make(spec)
    t = time.monotonic()
    e.ensure_loaded()
    load_s = time.monotonic() - t
    t = time.monotonic()
    r = e.transcribe_pcm16([memoryview(pcm)], {})[0]
    rtf = (time.monotonic() - t) / (len(pcm) / 32000)
    e.unload()
    del e
    gc.collect()
    return r, load_s, rtf


@real_model(FIRERED_DIR, "sherpa_onnx")
def test_firered_lock_full_check():
    from aac_speech.models import full_check, load_lock
    m = load_lock(LOCK)["fireredasr2-aed-int8"]
    assert set(full_check(m, FIRERED_DIR).values()) == {"ok"}


@real_model(FIRERED_DIR, "sherpa_onnx")
def test_firered_through_service(tmp_path):
    """经过服务:capabilities 里 FireRed 没有 live 进程、规则 en-case-1;live 的作业由 main 做;日志里没有字。"""
    from aac_speech.localclient import LocalClient
    from aac_speech.tempnode import TempNode

    async def go(node):
        async with LocalClient(node.url, key=node.key) as c:
            caps = (await c.capabilities()).data
            fire = next(x for x in caps["asr"] if x["id"] == "fireredasr2-aed-int8")
            sv = next(x for x in caps["asr"] if x["id"] == "sensevoice-small")
            assert fire["liveWorker"] is False and sv["liveWorker"] is True
            assert fire["postprocess"] == "en-case-1" and fire["family"] == "onnx-fire"
            assert "engines" in caps["features"]
            st = (await c.status()).data
            roles = sorted((w["family"], w["role"]) for w in st["workers"])
            assert roles == [("onnx", "live"), ("onnx", "main"), ("onnx-fire", "main")]
            assert next(w for w in st["workers"] if w["family"] == "onnx-fire")["recycleRssMb"] == 3500
            pcm = jfk_pcm()
            out = {}
            for pri in ("fresh", "live"):
                _, r = await c.submit(fire["key"], [pcm], priority=pri, wait=120)
                assert r.status == 200, r.data
                res = r.data["result"]
                it = res["items"][0]
                assert PHRASE in letters(it["text"]) and it["lang"] == "en"
                assert not any(w.isupper() and len(w) > 1 for w in it["text"].split())     # en-case-1
                out[pri] = res["timing"]["inferMs"] / res["timing"]["audioMs"]
            _, r = await c.submit(fire["key"], [pcm * 5], priority="bulk", wait=5)          # 55 秒 > 节点的 30 秒
            assert r.status == 413
            eng = (await c.get("/v1/engines")).data
            row = next(x for x in eng["engines"] if x["id"] == "fireredasr2-aed-int8")
            assert row["configured"] and row["state"] == "ok" and row["liveWorker"] is False
            st = (await c.status()).data
            rss = next(w for w in st["workers"] if w["family"] == "onnx-fire")["rssMb"]
            return out, rss

    with TempNode(fire_raw(), tmp_path) as node:
        rtf, rss = asyncio.run(go(node))
        log = node.log_path.read_text(encoding="utf-8")
        assert "job_done" in log and "country" not in log.lower()
    assert rtf["fresh"] < 1.5
    print(f"\nFireRed via service (2 threads): rtf fresh={rtf['fresh']:.3f} live={rtf['live']:.3f} rssMb={rss}")


@real_model(FIRERED_DIR, "sherpa_onnx")
def test_firered_long_item_is_split():
    """60 秒(5 遍 jfk,中间 1 秒静音)> 55 秒:在静处切成两块,接起来,那一句至少出现四遍。"""
    one = np.frombuffer(jfk_pcm(), np.int16)
    gap = np.zeros(16000, np.int16)
    pcm = np.concatenate([np.concatenate([one, gap]) for _ in range(5)]).tobytes()
    assert len(pcm) / 32000 > 55
    r, _, rtf = run_engine({"name": "fire", "adapter": "sherpa_onnx", "model": str(FIRERED_DIR), "threads": 2,
                            "decode": FIRE_DECODE}, pcm)
    assert letters(r["text"]).count(PHRASE) >= 4 and r["lang"] == "en"
    print(f"\nFireRed 60 s split: rtf {rtf:.3f}")


@real_model(XASR_DIR, "sherpa_onnx")
def test_xasr_jfk():
    from aac_speech.models import full_check, load_lock
    assert set(full_check(load_lock(LOCK)["xasr-zh-en-int8"], XASR_DIR).values()) == {"ok"}
    r, load_s, rtf = run_engine({"name": "xasr", "adapter": "sherpa_onnx", "model": str(XASR_DIR), "threads": 2,
                                 "decode": {"model_type": "transducer", "decoding_method": "greedy_search",
                                            "postprocess": "xasr-punct-1"}}, jfk_pcm())
    assert PHRASE in letters(r["text"]) and r["lang"] == "en"
    print(f"\nX-ASR 2 threads: load {load_s:.1f}s rtf {rtf:.3f}")


@real_model(QWEN17_DIR, "sherpa_onnx")
def test_qwen17_q8_jfk():
    from aac_speech.models import load_lock, quick_check
    assert quick_check(load_lock(LOCK)["qwen3-asr-1.7b-q8"], QWEN17_DIR) is None
    r, load_s, rtf = run_engine({"name": "qwen", "adapter": "sherpa_onnx", "model": str(QWEN17_DIR), "threads": 2,
                                 "precision": "q8",
                                 "decode": {"model_type": "qwen3_asr", "max_total_len": 1024, "max_new_tokens": 512}},
                                jfk_pcm())
    assert PHRASE in letters(r["text"]) and r["lang"] == "en"
    print(f"\nQwen3-ASR-1.7B q8 2 threads: load {load_s:.1f}s rtf {rtf:.3f}")
