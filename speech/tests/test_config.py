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
    {"engines": {"asr": {"x": {"adapter": "faster_whisper", "worker": "ct2", "model": "m"}}}},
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
