"""集成:经过服务(管事的进程 → 管道 → onnx 工作进程)用 SenseVoice-Small int8 转 jfk.wav(公开的)。
模型目录不在就跳过。"""
from __future__ import annotations

import asyncio
import os
import wave

import pytest

from conftest import JFK, LOCK, SENSEVOICE_DIR

pytestmark = pytest.mark.skipif(not (SENSEVOICE_DIR / "model.int8.onnx").exists() or not JFK.exists(),
                                reason="没有 SenseVoice 模型或 jfk.wav")

try:
    import sherpa_onnx  # noqa: F401
    HAVE_SHERPA = True
except ImportError:
    HAVE_SHERPA = False


def sv_raw(tmp, live="off") -> dict:
    return {"service": {"listen": "127.0.0.1:0", "models_lock": str(LOCK), "bench_sample": str(JFK)},
            "limits": {"live_worker": live, "threads": 2, "live_quiet_s": 0},
            "engines": {"asr": {"sensevoice-small": {
                "adapter": "sherpa_onnx", "worker": "onnx", "model": str(SENSEVOICE_DIR), "lock": "sensevoice-small-int8",
                "device": "cpu", "precision": "int8", "threads": 2,
                "decode": {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"},
                "rtf_estimate": 0.15}}}}


def jfk_pcm() -> bytes:
    with wave.open(str(JFK), "rb") as wf:
        assert (wf.getframerate(), wf.getnchannels(), wf.getsampwidth()) == (16000, 1, 2)
        return wf.readframes(wf.getnframes())


@pytest.mark.skipif(not HAVE_SHERPA, reason="这个环境里没有 sherpa-onnx")
def test_jfk_through_service(tmp_path):
    from aac_speech.localclient import LocalClient
    from aac_speech.tempnode import TempNode

    async def go(node):
        async with LocalClient(node.url, key=node.key) as c:
            caps = (await c.capabilities()).data
            e = next(x for x in caps["asr"] if x["id"] == "sensevoice-small")
            assert e["key"].startswith("sensevoice-small@c71f0ce00bec+int8+")
            assert e["family"] == "onnx" and e["test"] is False and e["itn"] is True
            pcm = jfk_pcm()
            _, r = await c.submit(e["key"], [pcm, pcm[: 16000 * 2 * 4]], priority="live", wait=60)
            assert r.status == 200
            res = r.data["result"]
            text = res["items"][0]["text"].lower()
            assert "ask not what your country can do" in text
            assert res["items"][0]["lang"] == "en" and res["items"][1]["error"] is None
            assert res["timing"]["audioMs"] == 15000 and res["timing"]["inferMs"] > 0
            return res["timing"]

    with TempNode(sv_raw(tmp_path), tmp_path) as node:
        timing = asyncio.run(go(node))
        log = node.log_path.read_text(encoding="utf-8")
        assert "job_done" in log and "country" not in log.lower()
    print(f"\nSenseVoice via service: inferMs={timing['inferMs']} audioMs={timing['audioMs']} "
          f"rtf={timing['inferMs'] / timing['audioMs']:.4f}")


def test_models_lock_matches_files():
    from aac_speech.models import full_check, load_lock, quick_check
    m = load_lock(LOCK)["sensevoice-small-int8"]
    assert quick_check(m, SENSEVOICE_DIR) is None
    assert full_check(m, SENSEVOICE_DIR) == {"model.int8.onnx": "ok", "tokens.txt": "ok"}


@pytest.mark.skipif(not HAVE_SHERPA or os.name != "posix", reason="要 sherpa-onnx 和 kill -9")
def test_canary_with_sensevoice(tmp_path):
    """6.3 的自测在真引擎上:kill -9 onnx 工作进程、kill -9 整个服务;转出来的字和金丝雀都不许落盘。"""
    from aac_speech import selftest
    rep = selftest.run(sv_raw(tmp_path), tmp_path, tmp_path / "realdata", canary=True)
    assert rep["canaryHits"] == 0, rep["hitPlaces"]
    assert all(v is True for k, v in rep["checks"].items() if k != "orphanWorkers"), rep["checks"]
    assert rep["checks"]["orphanWorkers"] == 0
    (key, e), = [(k, v) for k, v in rep["engines"].items() if v["name"] == "sensevoice-small"]
    assert e["selfTest"] == "ok" and e["diskClean"] == "verified"


@pytest.mark.skipif(not HAVE_SHERPA, reason="这个环境里没有 sherpa-onnx")
def test_bench_cli(tmp_path):
    """bench 命令经过一次性的节点量:jfk 一句一句地交,合成的声音拼一段。只印数字。"""
    import json
    import subprocess
    import sys
    from conftest import SPEECH
    from aac_speech.tempnode import to_toml
    p = tmp_path / "speech.toml"
    raw = sv_raw(tmp_path)
    raw["service"]["data_dir"] = str(tmp_path / "data")
    p.write_text(to_toml(raw))
    env = dict(os.environ, PYTHONPATH=str(SPEECH))
    r = subprocess.run([sys.executable, "-m", "aac_speech", "--config", str(p), "bench", "--temp", "--reps", "3",
                        "--seconds", "20", "--expect", "ask not what your country can do"],
                       capture_output=True, text=True, env=env, timeout=600)
    assert r.returncode == 0, r.stderr
    d = json.loads(r.stdout)
    s = d["sensevoice-small"]
    assert s["sample"]["expectedPhraseFound"] is True
    # 长段默认用公开样本拼(复审:合成的声音量 FireRed、Qwen 偏快);没配样本时节点退到合成的,记的也是 synthetic
    assert 0 < s["sample"]["engineRtf"] < 1 and 0 < s["long"]["rtf"] < 2
    assert s["long"]["sample"] == ("public" if raw["service"].get("bench_sample") else "synthetic")
    assert "country" not in r.stdout.lower()
    print(f"\nbench: {json.dumps(s)}")
