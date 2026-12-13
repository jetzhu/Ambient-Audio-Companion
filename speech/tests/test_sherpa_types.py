"""sherpa-onnx 适配器的每种模型(表 TYPES):用一个假的 sherpa_onnx 包,看构造函数拿到的文件、设置对不对,
切开、接起来、整理、语言、出错的样子。真模型的(FireRed、X-ASR、Qwen 1.7B)在 test_real_models.py。"""
from __future__ import annotations

import sys
import types

import numpy as np
import pytest

from aac_speech_worker.engines import make
from aac_speech_worker.engines.base import EngineError
from aac_speech_worker.engines.sherpa_onnx import TYPES


class FakeResult:
    def __init__(self, text, lang=""):
        self.text, self.lang = text, lang


class FakeStream:
    def __init__(self, rec):
        self.rec, self.a, self.result = rec, None, None

    def accept_waveform(self, rate, a):
        assert rate == 16000
        self.a = np.asarray(a)


class FakeRec:
    calls: list = []
    fail_batch = False
    bad_len = None

    def __init__(self, ctor, kw):
        self.ctor, self.kw = ctor, kw
        FakeRec.calls.append((ctor, kw))

    def create_stream(self):
        return FakeStream(self)

    def _text(self, s):
        n = len(s.a)
        if FakeRec.bad_len is not None and n == FakeRec.bad_len:
            raise RuntimeError("坏的一段")
        return FakeResult(self.kw.get("_say", "HELLO WORLD") if n else "")

    def decode_streams(self, ss):
        if FakeRec.fail_batch:
            raise RuntimeError("一起算出错")
        for s in ss:
            s.result = self._text(s)

    def decode_stream(self, s):
        s.result = self._text(s)


def _ctor(name):
    def f(**kw):
        return FakeRec(name, kw)
    return staticmethod(f)


@pytest.fixture
def fake_sherpa(monkeypatch):
    mod = types.ModuleType("sherpa_onnx")
    mod.OfflineRecognizer = type("OfflineRecognizer", (), {t["ctor"]: _ctor(t["ctor"]) for t in TYPES.values()})
    monkeypatch.setitem(sys.modules, "sherpa_onnx", mod)
    FakeRec.calls, FakeRec.fail_batch, FakeRec.bad_len = [], False, None
    return mod


def model_dir(tmp_path, kind, files=None):
    d = tmp_path / kind
    for name in (files or TYPES[kind]["files"]).values():
        p = d / name
        if "." in name:
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(b"x")
        else:
            p.mkdir(parents=True, exist_ok=True)           # tokenizer/、Qwen3-0.6B/ 是目录
    return d


def engine(tmp_path, kind, decode=None, files=None, device="cpu", threads=2):
    d = model_dir(tmp_path, kind, files)
    dec = {"model_type": kind}
    dec.update(decode or {})
    spec = {"name": kind, "adapter": "sherpa_onnx", "model": str(d), "threads": threads, "device": device, "decode": dec}
    if files:
        spec["files"] = files
    return make(spec), d


@pytest.mark.parametrize("kind", ["fire_red_asr", "transducer", "paraformer", "funasr_nano", "qwen3_asr"])
def test_each_type_builds_with_its_files(fake_sherpa, tmp_path, kind):
    e, d = engine(tmp_path, kind)
    e.ensure_loaded()
    ctor, kw = FakeRec.calls[-1]
    assert ctor == TYPES[kind]["ctor"]
    for arg, name in TYPES[kind]["files"].items():
        assert kw[arg] == str(d / name)
    assert kw["num_threads"] == 2 and kw["provider"] == "cpu" and kw["debug"] is False
    info = e.info()
    assert info["modelType"] == kind and info["maxItemSec"] == TYPES[kind]["info"]["maxItemSec"]


def test_decode_settings_reach_the_ctor(fake_sherpa, tmp_path):
    e, _ = engine(tmp_path, "qwen3_asr", {"max_total_len": 1024, "max_new_tokens": 512})
    e.ensure_loaded()
    kw = FakeRec.calls[-1][1]
    assert kw["max_total_len"] == 1024 and kw["max_new_tokens"] == 512
    assert "model_type" not in kw and "postprocess" not in kw
    e, _ = engine(tmp_path, "transducer", {"decoding_method": "modified_beam_search", "max_active_paths": 4,
                                            "postprocess": "xasr-punct-1"})
    e.ensure_loaded()
    kw = FakeRec.calls[-1][1]
    assert kw["decoding_method"] == "modified_beam_search" and kw["max_active_paths"] == 4


def test_funasr_language_auto(fake_sherpa, tmp_path):
    e, _ = engine(tmp_path, "funasr_nano", {"language": "auto", "itn": True})
    e.ensure_loaded()
    assert FakeRec.calls[-1][1]["language"] == "" and FakeRec.calls[-1][1]["itn"] is True


def test_unknown_decode_key_refused(fake_sherpa, tmp_path):
    e, _ = engine(tmp_path, "fire_red_asr", {"beam": 4})
    with pytest.raises(EngineError) as ex:
        e.ensure_loaded()
    assert str(ex.value) == "unknown_decode_setting"


def test_unknown_type_and_rule(fake_sherpa, tmp_path):
    e = make({"name": "x", "adapter": "sherpa_onnx", "model": str(tmp_path), "decode": {"model_type": "whisper"}})
    with pytest.raises(EngineError, match="unsupported_model"):
        e.ensure_loaded()
    e, _ = engine(tmp_path, "fire_red_asr", {"postprocess": "nope"})
    with pytest.raises(EngineError, match="unknown_postprocess"):
        e.ensure_loaded()


def test_missing_file_and_files_override(fake_sherpa, tmp_path):
    files = {"encoder": "enc.onnx", "decoder": "dec.onnx", "tokens": "tok.txt"}
    e, d = engine(tmp_path, "fire_red_asr", files=files)
    e.ensure_loaded()
    assert FakeRec.calls[-1][1]["encoder"] == str(d / "enc.onnx")
    (d / "tok.txt").unlink()
    e2 = make({"name": "f2", "adapter": "sherpa_onnx", "model": str(d), "files": files,
               "decode": {"model_type": "fire_red_asr"}})
    with pytest.raises(EngineError, match="model_missing"):
        e2.ensure_loaded()


def test_firered_split_join_case_lang(fake_sherpa, tmp_path):
    e, _ = engine(tmp_path, "fire_red_asr", {"postprocess": "en-case-1"})
    e.ensure_loaded()
    a65 = np.zeros(65 * 16000, np.float32)
    a5 = np.zeros(5 * 16000, np.float32)
    out = e.transcribe([a65, a5, np.zeros(0, np.float32)], {})
    assert out[0]["text"] == "Hello world hello world"      # 65 秒切成两块,接起来,整理成小写
    assert out[0]["lang"] == "en" and out[1]["text"] == "Hello world" and out[2]["text"] == ""
    assert out[2]["error"] is None


def test_batch_failure_isolates_bad_item(fake_sherpa, tmp_path):
    e, _ = engine(tmp_path, "paraformer")
    e.ensure_loaded()
    FakeRec.fail_batch, FakeRec.bad_len = True, 3 * 16000
    out = e.transcribe([np.zeros(2 * 16000, np.float32), np.zeros(3 * 16000, np.float32)], {})
    assert out[0]["text"] == "HELLO WORLD" and out[0]["error"] is None
    assert out[1]["error"] == "decode"


def test_cuda_refused_without_gpu(fake_sherpa, tmp_path, monkeypatch):
    from aac_speech import hw
    monkeypatch.setattr(hw, "gpus", lambda: [])
    e, _ = engine(tmp_path, "fire_red_asr", device="cuda:0")
    with pytest.raises(EngineError, match="no_gpu"):
        e.ensure_loaded()
    assert FakeRec.calls == []                              # 不悄悄退回 CPU


def cuda_build(fake_sherpa, tmp_path, monkeypatch, version="2.0.4+cuda12.cudnn9.onnxruntime1.28.2", core=None,
               provider_lib=True):
    """假的显卡版 sherpa-onnx:包的版本、另装的 sherpa-onnx-core 的版本、包目录里有没有 CUDA provider 库。"""
    from aac_speech_worker.engines import sherpa_onnx as so
    pkg = tmp_path / "site" / "sherpa_onnx"
    (pkg / "lib").mkdir(parents=True, exist_ok=True)
    (pkg / "__init__.py").write_text("")
    if provider_lib:
        (pkg / "lib" / "libonnxruntime_providers_cuda.so").write_bytes(b"x")
    fake_sherpa.__file__ = str(pkg / "__init__.py")
    vers = {"sherpa-onnx": version, "sherpa-onnx-core": core}
    monkeypatch.setattr(so, "_dist_version", lambda name: vers.get(name))


def test_cuda_provider_when_gpu_seen(fake_sherpa, tmp_path, monkeypatch):
    from aac_speech import hw
    monkeypatch.setattr(hw, "gpus", lambda: [{"index": 1, "name": "fake", "vramGb": 24, "freeGb": 20}])
    # 先 setenv 再 delenv:变量本来没有时 delenv 什么都不记,测试完了恢复不了(复审);conftest 另有兜底
    for k in ("AAC_SPEECH_CUDA_INDEX", "CUDA_VISIBLE_DEVICES"):
        monkeypatch.setenv(k, "x")
        monkeypatch.delenv(k)
    cuda_build(fake_sherpa, tmp_path, monkeypatch)
    e, _ = engine(tmp_path, "qwen3_asr", device="cuda:1")
    e.ensure_loaded()
    import os
    assert FakeRec.calls[-1][1]["provider"] == "cuda" and os.environ["CUDA_VISIBLE_DEVICES"] == "1"
    e2, _ = engine(tmp_path / "b", "fire_red_asr", device="cuda:0")
    monkeypatch.setattr(hw, "gpus", lambda: [{"index": 0}, {"index": 1}])
    with pytest.raises(EngineError, match="one_gpu_per_worker"):
        e2.ensure_loaded()


def test_sensevoice_default_type_unchanged(fake_sherpa, tmp_path):
    d = tmp_path / "sv"
    d.mkdir()
    for n in ("model.int8.onnx", "tokens.txt"):
        (d / n).write_bytes(b"x")
    e = make({"name": "sv", "adapter": "sherpa_onnx", "model": str(d),
              "decode": {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"}})
    e.ensure_loaded()
    ctor, kw = FakeRec.calls[-1]
    assert ctor == "from_sense_voice" and kw["language"] == "" and kw["use_itn"] is True
    assert e.info()["modelType"] == "sense_voice"


@pytest.mark.parametrize("version,core,lib", [
    ("2.0.4", "2.0.4", True),                                     # PyPI 上的 CPU 版(开发时退回管事的进程的 python)
    ("2.0.4+cuda12.cudnn9.onnxruntime1.28.2", "2.0.4", True),     # 显卡版的包旁边又装了 CPU 版的核心
    ("2.0.4+cuda12.cudnn9.onnxruntime1.28.2", None, False),       # 版本对,可没有 CUDA provider 库
    (None, None, True),                                           # 看不出是哪个包
])
def test_cuda_refused_with_cpu_build(fake_sherpa, tmp_path, monkeypatch, version, core, lib):
    """看得到卡,可装的 sherpa-onnx 不是显卡版:报 runtime_no_cuda,不构造(不让它悄悄退回 CPU,复审)。"""
    from aac_speech import hw
    monkeypatch.setattr(hw, "gpus", lambda: [{"index": 0, "name": "fake", "vramGb": 24, "freeGb": 20}])
    cuda_build(fake_sherpa, tmp_path, monkeypatch, version=version, core=core, provider_lib=lib)
    e, _ = engine(tmp_path, "fire_red_asr", device="cuda:0")
    with pytest.raises(EngineError, match="runtime_no_cuda"):
        e.ensure_loaded()
    assert FakeRec.calls == []


def test_cpu_engine_does_not_need_cuda_build(fake_sherpa, tmp_path, monkeypatch):
    cuda_build(fake_sherpa, tmp_path, monkeypatch, version="2.0.4", core="2.0.4", provider_lib=False)
    e, _ = engine(tmp_path, "fire_red_asr")
    e.ensure_loaded()
    assert FakeRec.calls[-1][1]["provider"] == "cpu"


def test_installed_dev_sherpa_is_not_a_cuda_build():
    """这台电脑开发用的(PyPI 上的 CPU 版):真的包也被认成不是显卡版。"""
    sherpa_onnx = pytest.importorskip("sherpa_onnx")
    from aac_speech_worker.engines.sherpa_onnx import check_cuda_build
    with pytest.raises(EngineError, match="runtime_no_cuda"):
        check_cuda_build(sherpa_onnx)
