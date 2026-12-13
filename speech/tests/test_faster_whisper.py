"""faster-whisper 的适配器:假的 faster_whisper / ctranslate2 看参数和出错的样子;真的 fw-small(CPU)要
AAC_SPEECH_REAL_MODELS=1。"""
from __future__ import annotations

import sys
import time
import types

import numpy as np
import pytest

from conftest import FW_SMALL_DIR, jfk_pcm, letters, real_model
from aac_speech_worker.engines import make
from aac_speech_worker.engines.base import EngineError


class FakeWhisper:
    last = None

    def __init__(self, path, **kw):
        self.path, self.kw = path, kw
        FakeWhisper.last = self
        self.calls = []

    def transcribe(self, a, **kw):
        self.calls.append(kw)
        if len(a) == 3 * 16000:
            raise RuntimeError("坏的一段")
        segs = iter([types.SimpleNamespace(text=" Hello there."), types.SimpleNamespace(text=" General Kenobi.")])
        return segs, types.SimpleNamespace(language="en")


@pytest.fixture
def fake_fw(monkeypatch):
    fw = types.ModuleType("faster_whisper")
    fw.WhisperModel = FakeWhisper
    ct2 = types.ModuleType("ctranslate2")
    ct2.n = 0
    ct2.get_cuda_device_count = lambda: ct2.n
    monkeypatch.setitem(sys.modules, "faster_whisper", fw)
    monkeypatch.setitem(sys.modules, "ctranslate2", ct2)
    FakeWhisper.last = None
    return ct2


def fw_engine(tmp_path, decode=None, device="cpu", precision="int8", with_model=True):
    d = tmp_path / "fw"
    d.mkdir(exist_ok=True)
    if with_model:
        (d / "model.bin").write_bytes(b"x")
    return make({"name": "w", "adapter": "faster_whisper", "model": str(d), "threads": 3, "device": device,
                 "precision": precision, "decode": decode or {}})


def test_cpu_args_and_text(fake_fw, tmp_path):
    e = fw_engine(tmp_path, {"beam_size": 2, "language": "en", "initial_prompt": "AAC"})
    e.ensure_loaded()
    m = FakeWhisper.last
    assert m.kw["device"] == "cpu" and m.kw["compute_type"] == "int8" and m.kw["cpu_threads"] == 3
    assert m.kw["local_files_only"] is True and m.kw["num_workers"] == 1
    out = e.transcribe([np.zeros(16000, np.float32), np.zeros(0, np.float32), np.zeros(3 * 16000, np.float32)], {})
    assert out[0]["text"] == "Hello there. General Kenobi." and out[0]["lang"] == "en"
    assert out[1]["text"] == "" and out[1]["error"] is None
    assert out[2]["error"] == "decode"
    kw = m.calls[0]
    assert kw["language"] == "en" and kw["beam_size"] == 2 and kw["vad_filter"] is False
    assert kw["condition_on_previous_text"] is False and kw["initial_prompt"] == "AAC"
    assert e.info()["modelType"] == "whisper"


def test_auto_language(fake_fw, tmp_path):
    e = fw_engine(tmp_path)
    e.ensure_loaded()
    e.transcribe([np.zeros(16000, np.float32)], {})
    assert FakeWhisper.last.calls[0]["language"] is None


@pytest.mark.parametrize("decode,prec,reason", [
    ({"best_of": 3}, "int8", "unknown_decode_setting"),
    ({"postprocess": "nope"}, "int8", "unknown_postprocess"),
    ({}, "q4", "unsupported_precision"),
])
def test_refusals(fake_fw, tmp_path, decode, prec, reason):
    with pytest.raises(EngineError, match=reason):
        fw_engine(tmp_path, decode, precision=prec).ensure_loaded()


def test_missing_model(fake_fw, tmp_path):
    with pytest.raises(EngineError, match="model_missing"):
        fw_engine(tmp_path, with_model=False).ensure_loaded()


def test_cuda_refused_without_gpu(fake_fw, tmp_path):
    with pytest.raises(EngineError, match="no_gpu"):
        fw_engine(tmp_path, device="cuda:0", precision="fp16").ensure_loaded()
    assert FakeWhisper.last is None                          # 不悄悄退回 CPU


def test_cuda_when_ct2_sees_gpu(fake_fw, tmp_path):
    fake_fw.n = 2
    e = fw_engine(tmp_path, device="cuda:1", precision="int8_fp16")
    e.ensure_loaded()
    m = FakeWhisper.last
    assert m.kw["device"] == "cuda" and m.kw["device_index"] == 1 and m.kw["compute_type"] == "int8_float16"


def test_import_error(monkeypatch, tmp_path):
    monkeypatch.setitem(sys.modules, "faster_whisper", None)
    with pytest.raises(EngineError, match="import_error"):
        fw_engine(tmp_path).ensure_loaded()


@real_model(FW_SMALL_DIR, "faster_whisper")
def test_real_fw_small_cpu():
    e = make({"name": "whisper-small-int8", "adapter": "faster_whisper", "model": str(FW_SMALL_DIR), "threads": 2,
              "device": "cpu", "precision": "int8", "decode": {"beam_size": 5}})
    t = time.monotonic()
    e.ensure_loaded()
    load_s = time.monotonic() - t
    pcm = jfk_pcm()
    t = time.monotonic()
    r = e.transcribe_pcm16([memoryview(pcm)], {})[0]
    dt = time.monotonic() - t
    assert "asknotwhatyourcountrycandoforyou" in letters(r["text"])
    assert r["lang"] == "en" and r["error"] is None
    print(f"\nfw-small cpu 2 threads: load {load_s:.1f}s rtf {dt / (len(pcm) / 32000):.3f}")


def fw_node_raw() -> dict:
    """fw-small 放在自己那一类 ct2 工作进程里(runtime = "ct2"、live = false),像装好以后的样子。"""
    from conftest import JFK, LOCK
    return {"service": {"models_lock": str(LOCK), "bench_sample": str(JFK)},
            "limits": {"live_worker": "on", "threads": 2},
            "workers": {"ct2-whisper-small": {"runtime": "ct2", "live": False}},
            "engines": {"asr": {"whisper-small-int8": {
                "adapter": "faster_whisper", "worker": "ct2-whisper-small", "model": str(FW_SMALL_DIR),
                "lock": "faster-whisper-small", "precision": "int8", "threads": 2,
                "decode": {"beam_size": 5}, "rtf_estimate": 0.5}}}}


@real_model(FW_SMALL_DIR, "faster_whisper")
def test_real_fw_small_in_a_ct2_worker(tmp_path):
    """复审:真的 faster-whisper 原来只在 pytest 这个进程里跑(没有不往外连的钩子、没有 HF_HUB_OFFLINE、标准输出没丢)。
    这里经过一次性节点、在 ct2 那一类工作进程里转 jfk:那一句对、工作进程报了自己的 guard、日志里没有字。"""
    import asyncio
    from aac_speech.localclient import LocalClient
    from aac_speech.tempnode import TempNode

    async def go(node):
        async with LocalClient(node.url, key=node.key) as c:
            caps = (await c.capabilities()).data
            e = next(x for x in caps["asr"] if x["id"] == "whisper-small-int8")
            assert e["family"] == "ct2-whisper-small" and e["liveWorker"] is False
            _, r = await c.submit(e["key"], [jfk_pcm()], priority="fresh", wait=120)
            assert r.status == 200, r.data
            it = r.data["result"]["items"][0]
            assert "asknotwhatyourcountrycandoforyou" in letters(it["text"]) and it["lang"] == "en"
            st = (await c.status()).data
            w = next(x for x in st["workers"] if x["family"] == "ct2-whisper-small")
            assert w["role"] == "main" and w["guard"] and w["guard"].get("noDump") is True
            assert [x["role"] for x in st["workers"] if x["family"] == "ct2-whisper-small"] == ["main"]

    with TempNode(fw_node_raw(), tmp_path) as node:
        asyncio.run(go(node))
        log = node.log_path.read_text(encoding="utf-8")
        assert "job_done" in log and "country" not in log.lower()


@real_model(FW_SMALL_DIR, "faster_whisper")
def test_real_fw_small_canary(tmp_path):
    """金丝雀(含 kill -9 ct2 工作进程、kill -9 整个服务)跑 fw-small:一处都不落、diskClean verified。"""
    from aac_speech import selftest
    rep = selftest.run(fw_node_raw(), tmp_path, tmp_path / "data", canary=True)
    assert rep["ok"] is True, rep
    assert rep["canaryHits"] == 0 and rep["checks"]["workerKill:ct2-whisper-small"] is True
    assert [e["diskClean"] for e in rep["engines"].values()] == ["verified"]
