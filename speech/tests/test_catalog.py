"""引擎目录(aac_speech_proto/catalog.json):读得进来,每一项自洽(适配器、设置、清单、类),
拿目录里的样子写一个 speech.toml 读得进来,而且引擎键跟这台电脑的设置(speech.toml.example)一样。"""
from __future__ import annotations

import tomllib

import pytest

from aac_speech import config as config_mod
from aac_speech.models import load_lock
from aac_speech_proto import catalog
from aac_speech_proto.messages import engine_key
from aac_speech_worker.engines import faster_whisper, sherpa_onnx, textfix
from conftest import LOCK, SPEECH

CAT = catalog.load()
LOCKED = load_lock(LOCK)


def test_loads_and_basic_lookups():
    assert CAT.schema == 1 and len(CAT.ids()) == len(set(CAT.ids())) >= 10
    assert CAT.default_repass() == "fireredasr2-aed-int8"
    v, src = CAT.conv_error("fireredasr2-aed-int8")
    assert v == pytest.approx(11.11) and src in CAT.sources
    assert CAT.conv_error("nope") == (None, None)
    assert all(r.get("selectable") is False for r in CAT.references)
    with pytest.raises(ValueError):
        catalog.parse({"schema": 2, "engines": []})


@pytest.mark.parametrize("e", CAT.entries, ids=lambda e: e["id"])
def test_entry_is_consistent(e):
    assert set(e) >= {"id", "family", "adapter", "runtime", "device", "precision", "gpuRequired", "lock", "built",
                      "worker", "decode", "convError", "rtfRef"}
    assert config_mod._NAME.match(e["id"])
    assert e["gpuRequired"] == e["device"].startswith("cuda")
    w = e["worker"]
    assert config_mod._NAME.match(w["family"]) and isinstance(w["live"], bool)
    assert not (e["gpuRequired"] and w["live"])                   # 大模型、显卡的都不起 live 进程
    src = e["convError"].get("source")
    assert src is None or src in CAT.sources
    assert e["convError"].get("value") is not None or e["convError"].get("alt")       # 没有数就写另外的说法
    pp = e["decode"].get("postprocess")
    assert pp is None or pp in textfix.RULES
    if not e["built"]:
        assert e["adapter"] in config_mod.PLANNED_ADAPTERS
        return
    assert e["adapter"] in config_mod.ADAPTERS
    if e["adapter"] == "sherpa_onnx":
        kind = e["decode"].get("model_type", "sense_voice")
        allowed = set(sherpa_onnx.TYPES[kind]["decode"]) | set(sherpa_onnx.NOT_CTOR)
        assert set(e["decode"]) <= allowed
        assert e["runtime"] == "onnx"
    if e["adapter"] == "faster_whisper":
        assert set(e["decode"]) <= set(faster_whisper.DECODE_KEYS)
        assert e["precision"] in faster_whisper.COMPUTE and e["runtime"] == "ct2"
    if e["device"] == "cpu":
        assert e["lock"] in LOCKED, "CPU 的、做好了的引擎要在 models.lock 里"


def test_one_device_kind_per_worker_family():
    fams: dict[str, set] = {}
    for e in CAT.entries:
        fams.setdefault(e["worker"]["family"], set()).add((e["runtime"], e["device"].split(":")[0]))
    assert all(len(v) == 1 for v in fams.values())


def toml_from_catalog(ids, tmp_path) -> dict:
    """照目录里的样子写一个 speech.toml(CPU 的那几个)。"""
    raw: dict = {"service": {"listen": "127.0.0.1:0", "data_dir": str(tmp_path / "d")}, "workers": {},
                 "engines": {"asr": {}}}
    for i in ids:
        e = CAT.get(i)
        w = e["worker"]
        raw["workers"][w["family"]] = {"runtime": e["runtime"], "live": w["live"], "recycle_rss_mb": w["recycleRssMb"]}
        raw["engines"]["asr"][i] = {"adapter": e["adapter"], "worker": w["family"], "model": str(tmp_path / i),
                                     "lock": e["lock"], "device": e["device"], "precision": e["precision"],
                                     "decode": dict(e["decode"])}
    return raw


def test_cpu_entries_make_a_valid_config(tmp_path):
    ids = [e["id"] for e in CAT.entries if e["built"] and e["device"] == "cpu"]
    cfg = config_mod.from_dict(toml_from_catalog(ids, tmp_path), tmp_path)
    assert set(cfg.engines) == set(ids)
    assert cfg.venv_of("onnx-fire") == "onnx" and cfg.venv_of("ct2-whisper-small") == "ct2"


def test_gpu_entries_refused_until_their_runtime_exists(tmp_path):
    raw = toml_from_catalog(["whisper-large-v3-cuda"], tmp_path)
    with pytest.raises(config_mod.ConfigError, match="ct2-cuda"):
        config_mod.from_dict(raw, tmp_path)
    raw = toml_from_catalog(["qwen3-asr-1.7b-cuda"], tmp_path)
    with pytest.raises(config_mod.ConfigError, match="下一轮"):
        config_mod.from_dict(raw, tmp_path)


def test_example_matches_catalog_keys(tmp_path):
    """speech.toml.example 里 FireRed、SenseVoice 的设置和目录里的一样 → 引擎键一样(归档里 pc/<编号> 对得上)。"""
    d = tomllib.loads((SPEECH / "speech.toml.example").read_text(encoding="utf-8"))
    for name in ("fireredasr2-aed-int8", "sensevoice-small"):
        ex = d["engines"]["asr"][name]
        e = CAT.get(name)
        assert ex["decode"] == e["decode"] and ex["precision"] == e["precision"] and ex["lock"] == e["lock"]
        assert ex["worker"] == e["worker"]["family"]
        sha = LOCKED[e["lock"]].main_sha256
        assert engine_key(name, sha, ex["precision"], ex["decode"]) == engine_key(name, sha, e["precision"], e["decode"])
    assert d["workers"]["onnx-fire"]["live"] is False
