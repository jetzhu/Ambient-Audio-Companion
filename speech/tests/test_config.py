"""speech.toml:读得对,不许的组合在启动前就挡掉(6.7、12.4)。"""
from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

import pytest

from conftest import SPEECH, stub_raw


def test_example_loads(tmp_path):
    from aac_speech.config import load
    text = (SPEECH / "speech.toml.example").read_text()
    p = tmp_path / "speech.toml"
    p.write_text(text)
    cfg = load(p)
    assert cfg.service.host == "127.0.0.1" and cfg.service.port == 8790
    assert cfg.service.allow_unsealed is True
    assert cfg.limits.threads == 2
    e = cfg.engines["sensevoice-small"]
    assert e.adapter == "sherpa_onnx" and e.worker == "onnx" and e.precision == "int8"
    assert e.decode == {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"}
    assert cfg.data_dir == tmp_path / "data"
    assert "onnx" in cfg.workers


@pytest.mark.parametrize("listen,ok", [
    ("127.0.0.1:0", True), ("[::1]:8790", True), ("127.0.0.2:8790", True),
    ("0.0.0.0:8790", False), ("localhost:8790", False), ("10.0.3.7:8790", False), ("[::]:8790", False),
])
def test_loopback_only(tmp_path, listen, ok):
    from aac_speech.config import ConfigError, from_dict
    raw = stub_raw(tmp_path)
    raw["service"]["listen"] = listen
    for unsealed in (True, False):
        raw["service"]["allow_unsealed"] = unsealed
        if ok:
            from_dict(raw, tmp_path)
        else:
            with pytest.raises(ConfigError):
                from_dict(raw, tmp_path)


def test_unsealed_needs_loopback_message(tmp_path):
    from aac_speech.config import ConfigError, from_dict
    raw = stub_raw(tmp_path)
    raw["service"].update(listen="0.0.0.0:8790", allow_unsealed=True)
    with pytest.raises(ConfigError, match="allow_unsealed"):
        from_dict(raw, tmp_path)


@pytest.mark.parametrize("patch", [
    {"spool": {"enabled": True}},
    {"service": {"tls": True}},
    {"service": {"listen": "127.0.0.1:0", "nonsense": 1}},
    {"limits": {"live_worker": "maybe"}},
    {"limits": {"max_inflight": 0}},
    {"limits": {"max_inflight": "4"}},                    # 写成字符串的数:ConfigError,不是一串回溯
    {"limits": {"fresh_on_battery": 1}},
    {"limits": {"timeout_base_s": "30"}},
    {"limits": {"queue_mb": 4, "max_job_mb": 8}},          # 最大的作业永远 429
    {"limits": {"max_job_mb": 65, "queue_mb": 256}},       # 一批放不进一条管道消息
    {"limits": {"timeout_base_s": -1.0}},
    {"limits": {"result_ttl_s": 0}},
    {"limits": {"queued_ttl_s": -5}},
    {"limits": {"timeout_factor": -1.0}},
    {"engines": {"asr": {"x": {"adapter": "whisper_cpp", "worker": "ct2", "model": "m"}}}},
    {"engines": {"asr": {"x": {"adapter": "torch_native", "worker": "torch", "model": "m"}}}},   # 下一轮的适配器
    {"engines": {"asr": {"x": {"adapter": "sherpa_onnx", "worker": "onnx"}}}},
    {"engines": {"tts": {"k": {"adapter": "sherpa_onnx"}}}},
])
def test_rejected(tmp_path, patch):
    from aac_speech.config import ConfigError, from_dict
    raw = stub_raw(tmp_path)
    for k, v in patch.items():
        raw.setdefault(k, {}).update(v)
    with pytest.raises(ConfigError):
        from_dict(raw, tmp_path)


def test_threads_auto_and_relative_paths(tmp_path):
    from aac_speech.config import from_dict
    raw = stub_raw(tmp_path, threads=0)
    raw["service"]["data_dir"] = "d"
    raw["engines"]["asr"]["sv"] = {"adapter": "sherpa_onnx", "worker": "onnx", "model": "models/sv"}
    cfg = from_dict(raw, tmp_path)
    assert cfg.limits.threads >= 1
    assert cfg.data_dir == tmp_path / "d"
    assert cfg.engines["sv"].model == tmp_path / "models" / "sv"
    assert cfg.engines["sv"].threads == cfg.limits.threads
    assert cfg.engines["stub"].test is True


def test_service_refuses_to_start_on_non_loopback(tmp_path):
    """allow_unsealed = true 又听 0.0.0.0:服务起不来,也不开端口。"""
    p = tmp_path / "speech.toml"
    p.write_text('[service]\nlisten = "0.0.0.0:0"\nallow_unsealed = true\n'
                 '[engines.asr.stub]\nadapter = "stub"\nworker = "stub"\n')
    env = dict(os.environ, PYTHONPATH=str(SPEECH))
    r = subprocess.run([sys.executable, "-m", "aac_speech", "--config", str(p), "serve", "--ready-stdout"],
                       capture_output=True, text=True, env=env, timeout=60)
    assert r.returncode == 2
    assert "READY" not in r.stdout
    assert "allow_unsealed" in r.stderr
    assert not (tmp_path / "data").exists()


def test_limits_ints_accepted_for_floats(tmp_path):
    from aac_speech.config import from_dict
    raw = stub_raw(tmp_path, timeout_base_s=5, timeout_factor=0)
    cfg = from_dict(raw, tmp_path)
    assert cfg.limits.timeout_base_s == 5 and cfg.limits.timeout_factor == 0


# ---- 一个模型一个服务(计划 A.1、C.5、C14) ----
def _sv(**extra) -> dict:
    e = {"adapter": "sherpa_onnx", "worker": "onnx", "model": "m", "lock": "sensevoice-small-int8",
         "decode": {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"}}
    e.update(extra)
    return e


def test_worker_runtime_live_recycle(tmp_path):
    from aac_speech.config import from_dict
    raw = stub_raw(tmp_path)
    raw["workers"] = {"onnx-fire": {"runtime": "onnx", "live": False, "recycle_rss_mb": 3500}}
    raw["engines"]["asr"]["f"] = _sv(worker="onnx-fire")
    raw["engines"]["asr"]["w"] = {"adapter": "faster_whisper", "worker": "ct2-small", "model": "m", "lock": "x"}
    cfg = from_dict(raw, tmp_path)
    w = cfg.workers["onnx-fire"]
    assert (w.runtime, w.live, w.recycle_rss_mb) == ("onnx", False, 3500)
    assert cfg.venv_of("onnx-fire") == "onnx" and cfg.runtime_of("ct2-small") == "ct2-small"
    assert cfg.workers["stub"].live is True and cfg.workers["stub"].recycle_rss_mb == 0


@pytest.mark.parametrize("workers,engine", [
    ({"Bad Name": {}}, None),
    ({"onnx": {"live": "no"}}, None),
    ({"onnx": {"recycle_rss_mb": -1}}, None),
    ({"onnx": {"runtime": "../x"}}, None),
    (None, {"files": {"model": "/etc/passwd"}}),
    (None, {"files": {"model": "../m.onnx"}}),
    (None, {"files": {"model": 3}}),
    (None, {"device": "gpu"}),
    (None, {"device": "cuda:x"}),
    (None, {"vram_estimate_mb": -5}),
    (None, {"decode": {"postprocess": "nope"}}),
    (None, {"adapter": "openai_audio"}),
])
def test_engine_and_worker_rejected(tmp_path, workers, engine):
    from aac_speech.config import ConfigError, from_dict
    raw = stub_raw(tmp_path)
    if workers:
        raw["workers"] = workers
    raw["engines"]["asr"]["e"] = _sv(**(engine or {}))
    with pytest.raises(ConfigError):
        from_dict(raw, tmp_path)


def test_one_device_per_family_and_cuda_needs_requirements(tmp_path):
    from aac_speech.config import ConfigError, from_dict
    raw = stub_raw(tmp_path)
    raw["engines"]["asr"]["a"] = _sv()
    raw["engines"]["asr"]["b"] = _sv(device="cuda:0")
    with pytest.raises(ConfigError, match="一种设备"):
        from_dict(raw, tmp_path)
    raw["engines"]["asr"]["b"]["worker"] = "onnx-gpu"
    with pytest.raises(ConfigError, match="onnx-gpu-cuda"):   # 不写 runtime = 类名;没有 onnx-gpu-cuda.txt
        from_dict(raw, tmp_path)
    raw["workers"] = {"onnx-gpu": {"runtime": "onnx"}}
    cfg = from_dict(raw, tmp_path)                       # onnx-cuda.txt 在:读得进
    assert cfg.venv_of("onnx-gpu") == "onnx-cuda" and cfg.device_kind_of("onnx-gpu") == "cuda"
    assert cfg.venv_of("onnx") == "onnx"
    raw["engines"]["asr"]["w"] = {"adapter": "faster_whisper", "worker": "ct2-gpu", "model": "m", "device": "cuda:0"}
    raw["workers"]["ct2-gpu"] = {"runtime": "ct2"}
    with pytest.raises(ConfigError, match="ct2-cuda"):    # 显卡的 ct2 是下一轮的
        from_dict(raw, tmp_path)


def test_files_go_into_the_key_only_when_written(tmp_path):
    """C14:写了 files 的引擎,文件名进引擎键;没写的(SenseVoice)引擎键跟原来一样。"""
    from aac_speech.config import from_dict
    from aac_speech_proto.messages import engine_key
    raw = stub_raw(tmp_path)
    raw["engines"]["asr"]["sensevoice-small"] = _sv()
    raw["engines"]["asr"]["q"] = _sv(files={"decoder": "decoder.q8a4g4.onnx"}, decode={"model_type": "qwen3_asr"})
    cfg = from_dict(raw, tmp_path)
    sv = cfg.engines["sensevoice-small"]
    assert sv.key_settings == sv.decode
    k = engine_key("sensevoice-small", "c71f0ce00bec" + "0" * 52, "int8", sv.key_settings)
    assert k.endswith("+int8+cc08")                        # 这台电脑常驻节点上的那个键
    q = cfg.engines["q"]
    assert q.key_settings["files"] == {"decoder": "decoder.q8a4g4.onnx"}
    assert engine_key("q", "a" * 64, "int8", q.key_settings) != engine_key("q", "a" * 64, "int8", q.decode)
