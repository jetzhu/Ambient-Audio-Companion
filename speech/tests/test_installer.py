"""install.sh 的帮手(aac_speech/installer.py)和自测关:装的时候不下载模型、只认对得上清单的文件;
配了而没装上的引擎要让自测不过,不然 install.sh 会把坏的版本换上去(12.5)。
真的跑一遍 install.sh 要建虚拟环境、下包,不放在这里;那一遍的结果记在设计文档第 21 节。"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import stat
import tomllib

import pytest

from aac_speech import installer, selftest
from aac_speech.config import from_dict, release_venv_python
from conftest import LOCK, SPEECH, stub_raw


def _example() -> str:
    return (SPEECH / "speech.toml.example").read_text(encoding="utf-8")


def test_render_config_uses_prefix_relative_paths():
    text = installer.render_config(_example(), "127.0.0.1:45678", "pc-x")
    d = tomllib.loads(text)
    svc = d["service"]
    assert svc["listen"] == "127.0.0.1:45678" and svc["name"] == "pc-x"
    assert svc["data_dir"] == "data" and svc["bench_sample"] == "samples/jfk.wav"
    assert "models_lock" not in svc                         # 用每一版自己代码里的清单
    assert d["engines"]["asr"]["sensevoice-small"]["model"] == "models/sensevoice-small-int8"
    assert "python" not in (d.get("workers") or {}).get("onnx", {})
    cfg = from_dict(d, SPEECH)                               # 读得懂,只听回环
    assert cfg.service.host == "127.0.0.1"
    assert "# 这是这台电脑上的本机节点" in text               # 注释都留着


@pytest.mark.skipif(os.name != "posix", reason="文件权限位只在 POSIX 上有意义")
def test_write_config_0600_refuses_non_loopback_and_never_overwrites(tmp_path):
    out = tmp_path / "speech.toml"
    a = ["write-config", "--example", str(SPEECH / "speech.toml.example"), "--out", str(out)]
    assert installer.main(a + ["--listen", "0.0.0.0:8790"]) == 2
    assert not out.exists()
    assert installer.main(a + ["--listen", "127.0.0.1:45679"]) == 0
    assert stat.S_IMODE(out.stat().st_mode) == 0o600
    out.write_text(out.read_text() + "\n# 自己改过的\n")
    assert installer.main(a + ["--listen", "127.0.0.1:1"]) == 0
    assert "自己改过的" in out.read_text() and "127.0.0.1:45679" in out.read_text()


def test_families_only_real_engines(tmp_path, capsys):
    out = tmp_path / "speech.toml"
    installer.main(["write-config", "--example", str(SPEECH / "speech.toml.example"), "--out", str(out)])
    out.write_text(out.read_text() + '\n[engines.asr.stub]\nadapter = "stub"\nworker = "stub"\n')
    capsys.readouterr()
    assert installer.main(["families", "--config", str(out), "--src", str(SPEECH)]) == 0
    lines = capsys.readouterr().out.strip().splitlines()
    assert lines == [f"onnx\t{SPEECH / 'requirements' / 'onnx-cpu.txt'}"]


def _model_files(tmp_path, name: str, blob: bytes, tokens: bytes = "甲 0\n乙 1\n".encode()):
    """一份假的模型:来源目录和清单。哪个文件的内容不同,这一项的散列(也就是子目录名)就不同。"""
    src = tmp_path / name
    src.mkdir()
    files = {"model.bin": blob, "tokens.txt": tokens}
    lines = []
    for n, b in files.items():
        (src / n).write_bytes(b)
        lines.append(f'  {{ name = "{n}", size = {len(b)}, sha256 = "{hashlib.sha256(b).hexdigest()}" }},')
    lock = tmp_path / f"{name}.lock"
    lock.write_text('[models.m1]\nsource = "test"\nprovenance = "local-only"\nmain = "model.bin"\nfiles = [\n'
                    + "\n".join(lines) + "\n]\n")
    from aac_speech.models import load_lock
    return src, lock, load_lock(lock)["m1"].dir_id


def _fake_model(tmp_path):
    src, lock, sha12 = _model_files(tmp_path, "src", b"\x01\x02" * 5000)
    prefix = tmp_path / "prefix"
    prefix.mkdir()
    cfg = prefix / "speech.toml"
    cfg.write_text('[service]\nlisten = "127.0.0.1:0"\n[engines.asr.e1]\nadapter = "sherpa_onnx"\nworker = "onnx"\n'
                   'model = "models/m1"\nlock = "m1"\n')
    return src, lock, cfg, prefix / "models" / "m1" / sha12


def test_models_copied_from_src_and_checked(tmp_path, capsys):
    src, lock, cfg, dest = _fake_model(tmp_path)
    base = ["models", "--config", str(cfg), "--lock", str(lock)]
    assert installer.main(base) == 1                         # 没有,也不给来源:不下载,报错
    assert installer.main(base + ["--src", str(src)]) == 0
    assert "m1/model.bin: copied" in capsys.readouterr().out
    assert (dest / "model.bin").read_bytes() == (src / "model.bin").read_bytes()   # 拷进带散列的子目录
    assert not list(dest.glob(".incoming-*"))
    assert installer.main(base) == 0                         # 已经对上了
    assert "m1/model.bin: ok" in capsys.readouterr().out
    stamps = json.loads((cfg.parent / "data" / "models-verified.json").read_text())
    assert set(stamps[str(dest.resolve())]) == {"model.bin", "tokens.txt"}     # 核过的记下大小和修改时间


def test_new_model_does_not_touch_the_one_in_use(tmp_path, capsys):
    """复审:升级换了模型时,原来是在自测之前就把共用目录里的文件换掉了。现在拷进新的散列子目录,旧的不动;
    两版都按自己的清单找到自己的那份;哪一版都不用了的,models-prune 才删。"""
    from aac_speech.models import load_lock, model_dir_for, quick_check
    src, lock, cfg, old_dir = _fake_model(tmp_path)
    assert installer.main(["models", "--config", str(cfg), "--lock", str(lock), "--src", str(src)]) == 0
    old_bytes = (old_dir / "model.bin").read_bytes()
    src2, lock2, sha2 = _model_files(tmp_path, "src2", b"\x05\x06" * 6000)
    assert installer.main(["models", "--config", str(cfg), "--lock", str(lock2), "--src", str(src2)]) == 0
    new_dir = old_dir.parent / sha2
    assert (old_dir / "model.bin").read_bytes() == old_bytes and (new_dir / "model.bin").exists()
    m_old, m_new = load_lock(lock)["m1"], load_lock(lock2)["m1"]
    assert model_dir_for(m_old, old_dir.parent) == old_dir and model_dir_for(m_new, old_dir.parent) == new_dir
    assert quick_check(m_old, old_dir) is None and quick_check(m_new, new_dir) is None
    # 退回之前按上一版的清单核:对得上
    assert installer.main(["models", "--config", str(cfg), "--lock", str(lock)]) == 0
    # 两份清单都还在用:都留着;只剩新的:旧的删掉
    capsys.readouterr()
    assert installer.main(["models-prune", "--config", str(cfg), "--lock", str(lock), "--lock", str(lock2)]) == 0
    assert old_dir.exists() and new_dir.exists()
    assert installer.main(["models-prune", "--config", str(cfg), "--lock", str(lock2)]) == 0
    assert not old_dir.exists() and new_dir.exists()
    # 只换了副文件(tokens.txt)也是新目录,不在原地改
    src3, lock3, sha3 = _model_files(tmp_path, "src3", b"\x05\x06" * 6000, tokens="丙 0\n".encode())
    m3 = load_lock(lock3)["m1"]
    assert m3.main_sha256 == m_new.main_sha256 and m3.dir_id != m_new.dir_id
    assert installer.main(["models", "--config", str(cfg), "--lock", str(lock3), "--src", str(src3)]) == 0
    assert (new_dir / "tokens.txt").read_bytes() == "甲 0\n乙 1\n".encode()


def test_quick_check_notices_same_size_change(tmp_path):
    """5.8:启动时对大小和 models verify 时记下的修改时间;大小一样、内容换了的,报 model_changed。"""
    from aac_speech.models import load_lock, load_stamps, quick_check
    src, lock, cfg, dest = _fake_model(tmp_path)
    assert installer.main(["models", "--config", str(cfg), "--lock", str(lock), "--src", str(src)]) == 0
    m = load_lock(lock)["m1"]
    stamp = load_stamps(cfg.parent / "data")[str(dest.resolve())]
    assert quick_check(m, dest, stamp) is None
    p = dest / "model.bin"
    st = p.stat()
    p.write_bytes(b"\x09" * st.st_size)                     # 同样大小,内容不同
    os.utime(p, ns=(st.st_atime_ns, st.st_mtime_ns + 10_000_000))
    assert quick_check(m, dest) is None                       # 只对大小:看不出来
    assert quick_check(m, dest, stamp) == "model_changed"


def test_models_bad_src_not_installed(tmp_path, capsys):
    src, lock, cfg, dest = _fake_model(tmp_path)
    (src / "model.bin").write_bytes(b"\x01\x03" * 5000)       # 大小一样,内容不一样
    assert installer.main(["models", "--config", str(cfg), "--lock", str(lock), "--src", str(src)]) == 1
    assert "m1/model.bin: src-sha256-mismatch" in capsys.readouterr().out
    assert not (dest / "model.bin").exists() and not (dest.exists() and list(dest.glob(".incoming-*")))


def test_version_follows_code(tmp_path, capsys):
    tree = tmp_path / "speech"
    for d in installer.CODE_DIRS + ("requirements",):
        shutil.copytree(SPEECH / d, tree / d, ignore=shutil.ignore_patterns("__pycache__"))
    shutil.copy(LOCK, tree / "models.lock")
    installer.main(["version", "--src", str(tree)])
    installer.main(["version", "--src", str(tree)])
    v1, v2 = capsys.readouterr().out.split()
    assert v1 == v2 and v1.startswith("0.") and "+" in v1
    p = tree / "aac_speech" / "jobs.py"
    p.write_text(p.read_text() + "\n# 改了一行\n")
    installer.main(["version", "--src", str(tree)])
    assert capsys.readouterr().out.strip() != v1


def test_no_release_venv_in_repo_layout():
    assert release_venv_python("onnx") is None               # 仓库里跑:工作进程用管事的进程的 python


def test_selftest_fails_when_configured_engine_does_not_load(tmp_path):
    raw = stub_raw(tmp_path)
    raw["engines"]["asr"]["broken"] = {"adapter": "sherpa_onnx", "worker": "onnx", "lock": "sensevoice-small-int8",
                                       "model": str(tmp_path / "no-such-model")}
    rep = selftest.run(raw, tmp_path, None, canary=False)
    assert rep["missingEngines"] == ["broken"]
    assert rep["ok"] is False


def _fake_gpus(tmp_path, monkeypatch, gpus: list[dict]) -> None:
    """一次性节点是另一个进程,monkeypatch 管不到:放一个 sitecustomize.py 在 PYTHONPATH 上,把 hw.gpus 换成假的卡
    (只在测试里;节点、工作进程都从这个进程的环境起)。"""
    d = tmp_path / "fakegpu"
    d.mkdir()
    (d / "sitecustomize.py").write_text("import json, os\nfrom aac_speech import hw\n"
                                        "_g = json.loads(os.environ['AAC_TEST_FAKE_GPUS'])\nhw.gpus = lambda: _g\n")
    monkeypatch.setenv("PYTHONPATH", str(d) + (os.pathsep + os.environ["PYTHONPATH"] if os.environ.get("PYTHONPATH") else ""))
    monkeypatch.setenv("AAC_TEST_FAKE_GPUS", json.dumps(gpus))


def _gpu_raw(tmp_path):
    from conftest import SENSEVOICE_DIR
    if not SENSEVOICE_DIR.is_dir():
        pytest.skip("没有 SenseVoice 的模型目录")
    raw = stub_raw(tmp_path)
    del raw["service"]["data_dir"], raw["service"]["runtime_dir"]
    raw["workers"] = {"gpu": {"runtime": "onnx", "live": False}}
    raw["engines"]["asr"]["sv-cuda"] = {
        "adapter": "sherpa_onnx", "worker": "gpu", "model": str(SENSEVOICE_DIR), "lock": "sensevoice-small-int8",
        "device": "cuda:0", "precision": "int8", "vram_estimate_mb": 3000,
        "decode": {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"}}
    return raw


@pytest.mark.skipif(os.name != "posix", reason="kill -9")
def test_selftest_canary_passes_when_gpu_engine_has_too_little_vram(tmp_path, monkeypatch):
    """复审:升级时常驻的节点占着显存,一次性节点看到的只剩 1 GB:要显卡的引擎记成没查(vram_short),
    不算没装上,金丝雀照样过(不然每次升级都被挡住);它原来在 selftest.json 里的记录不动。--require-gpu 才算没过。"""
    _fake_gpus(tmp_path, monkeypatch, [{"index": 0, "name": "fake", "vramGb": 8.0, "freeGb": 1.0}])
    data = tmp_path / "realdata"
    data.mkdir()
    old = {"engines": {"sv-cuda-old-key": {"selfTest": "ok", "diskClean": "verified"}}}
    (data / "selftest.json").write_text(json.dumps(old))
    rep = selftest.run(_gpu_raw(tmp_path), tmp_path, data, canary=True)
    assert rep["ok"] is True, rep
    assert rep["missingEngines"] == []
    nc = rep["notChecked"]["sv-cuda"]
    assert nc["reason"] == "vram_short" and nc["diskClean"] == "not_checked" and nc["key"].startswith("sv-cuda@")
    st = json.loads((data / "selftest.json").read_text())
    assert st["engines"]["sv-cuda-old-key"]["diskClean"] == "verified"      # 没查的不动
    assert nc["key"] not in st["engines"]


def test_selftest_gpu_engine_without_gpu(tmp_path, monkeypatch):
    """没有那块卡(no_gpu):默认也是没查、自测照样过;--require-gpu 时算没装上。"""
    _fake_gpus(tmp_path, monkeypatch, [])
    rep = selftest.run(_gpu_raw(tmp_path), tmp_path, None, canary=False)
    assert rep["ok"] is True and rep["notChecked"]["sv-cuda"]["reason"] == "no_gpu"
    rep = selftest.run(_gpu_raw(tmp_path), tmp_path, None, canary=False, require_gpu=True)
    assert rep["ok"] is False and rep["missingEngines"] == ["sv-cuda"]


# ---- 一套依赖一个虚拟环境、--model-src 名字=目录、子目录里的文件(计划 A.6、C.5) ----
def test_families_one_venv_per_runtime_and_device(tmp_path, capsys):
    out = tmp_path / "speech.toml"
    out.write_text('[service]\nlisten = "127.0.0.1:0"\n'
                   '[workers.onnx-fire]\nruntime = "onnx"\nlive = false\n'
                   '[workers.onnx-gpu]\nruntime = "onnx"\n'
                   '[workers.ct2-small]\nruntime = "ct2"\n'
                   '[engines.asr.a]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "m"\n'
                   '[engines.asr.b]\nadapter = "sherpa_onnx"\nworker = "onnx-fire"\nmodel = "m"\n'
                   '[engines.asr.c]\nadapter = "sherpa_onnx"\nworker = "onnx-gpu"\nmodel = "m"\ndevice = "cuda:0"\n'
                   '[engines.asr.d]\nadapter = "faster_whisper"\nworker = "ct2-small"\nmodel = "m"\n')
    assert installer.main(["families", "--config", str(out), "--src", str(SPEECH)]) == 0
    lines = sorted(capsys.readouterr().out.strip().splitlines())
    req = SPEECH / "requirements"
    assert lines == sorted([f"ct2\t{req / 'ct2-cpu.txt'}", f"onnx\t{req / 'onnx-cpu.txt'}",
                            f"onnx-cuda\t{req / 'onnx-cuda.txt'}"])


def test_req_flags(tmp_path, capsys):
    assert installer.main(["req-flags", "--req", str(SPEECH / "requirements" / "onnx-cuda.txt")]) == 0
    assert capsys.readouterr().out.split() == ["--require-hashes"]          # 复审:不再把 k2-fsa 的页当包源
    assert installer.main(["req-flags", "--req", str(SPEECH / "requirements" / "onnx-cpu.txt")]) == 0
    assert capsys.readouterr().out == ""
    fl = tmp_path / "fl.txt"
    fl.write_text("# aac: find-links https://example.invalid/x\nfoo==1\n")
    assert installer.main(["req-flags", "--req", str(fl)]) == 0
    assert capsys.readouterr().out.split() == ["--find-links", "https://example.invalid/x"]
    bad = tmp_path / "bad.txt"
    bad.write_text("# aac: find-links http://example.invalid/x\nfoo==1\n")
    assert installer.main(["req-flags", "--req", str(bad)]) == 2
    assert installer.main(["req-flags", "--req", str(tmp_path / "none.txt")]) == 2


def _req_lines(path):
    """依赖文件里的每一条(续行接起来,注释去掉)。"""
    out, cur = [], ""
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.split(" #", 1)[0] if not line.startswith("#") else ""
        if line.rstrip().endswith("\\"):
            cur += line.rstrip()[:-1] + " "
            continue
        cur += line
        if cur.strip():
            out.append(cur.strip())
        cur = ""
    return out


def test_cuda_requirements_pinned_with_hashes():
    """onnx-cuda.txt:每一条都钉死(== 或直接地址)、都带 sha256;sherpa-onnx 是 k2-fsa 的显卡轮子(+cuda),不是 PyPI 上的。"""
    import re
    lines = _req_lines(SPEECH / "requirements" / "onnx-cuda.txt")
    assert lines
    sherpa = [x for x in lines if x.startswith("sherpa-onnx")]
    assert sherpa and all(" @ https://" in x and "+cuda12" in x and ".whl" in x for x in sherpa)
    for x in lines:
        assert re.search(r"--hash=sha256:[0-9a-f]{64}", x), x
        assert " @ https://" in x or re.match(r"^[A-Za-z0-9_.\-]+==[0-9]", x), x
    assert all("find-links" not in x for x in lines)
    # 版本跟 CPU 那一套同一个
    cpu = (SPEECH / "requirements" / "onnx-cpu.txt").read_text()
    assert "sherpa-onnx==2.0.4" in cpu and all("/2.0.4/sherpa_onnx-2.0.4+" in x for x in sherpa)


# ---- speech.toml 所有版本共用:旧版本读不懂新设置时 rollback 先说清楚(复审) ----
OLD_CONFIG = '''
class ConfigError(ValueError):
    pass


def from_dict(d, base_dir, path=None):
    """装成"旧版本"的 config.py:工作进程只认 python,引擎不认 files。"""
    for fam, w in (d.get("workers") or {}).items():
        bad = sorted(set(w) - {"python"})
        if bad:
            raise ConfigError("不认识的设置:" + ", ".join(bad))
    for n, e in ((d.get("engines") or {}).get("asr") or {}).items():
        bad = sorted(set(e) - {"adapter", "worker", "model", "lock", "device", "precision", "threads", "decode"})
        if bad:
            raise ConfigError("不认识的设置:" + ", ".join(bad))
    return object()
'''


def _old_release(tmp_path):
    rel = tmp_path / "releases" / "0.0.1+old"
    (rel / "code" / "aac_speech").mkdir(parents=True)
    (rel / "code" / "aac_speech" / "__init__.py").write_text("")
    (rel / "code" / "aac_speech" / "config.py").write_text(OLD_CONFIG)
    return rel


def test_config_check_names_blocks_the_old_release_does_not_know(tmp_path, capsys):
    import sys
    rel = _old_release(tmp_path)
    cfg = tmp_path / "speech.toml"
    cfg.write_text('[service]\nlisten = "127.0.0.1:8790"\n'
                   '[workers.onnx]\n'
                   '[workers.onnx-fire]\nruntime = "onnx"\nlive = false\nrecycle_rss_mb = 3500\n'
                   '[engines.asr.sensevoice-small]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "m"\n'
                   '[engines.asr.fireredasr2-aed-int8]\nadapter = "sherpa_onnx"\nworker = "onnx-fire"\nmodel = "m"\n'
                   '[engines.asr.x]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "m"\nfiles = { a = "b" }\n')
    args = ["config-check", "--release", str(rel), "--config", str(cfg), "--python", sys.executable]
    assert installer.main(args) == 1
    err = capsys.readouterr().err
    assert "[workers.onnx-fire]" in err and "live, recycle_rss_mb, runtime" in err
    assert "[engines.asr.fireredasr2-aed-int8]" in err and "[engines.asr.x]" in err
    assert "[engines.asr.sensevoice-small]" not in err and "[workers.onnx]:" not in err
    cfg.write_text('[service]\nlisten = "127.0.0.1:8790"\n[workers.onnx]\n'
                   '[engines.asr.sensevoice-small]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "m"\n')
    assert installer.main(args) == 0
    # 那一版没有代码、没有 python:查不了(2),install.sh 就不退
    assert installer.main(["config-check", "--release", str(tmp_path / "nope"), "--config", str(cfg)]) == 2
    assert installer.main(["config-check", "--release", str(rel), "--config", str(cfg)]) == 2


def test_config_check_with_this_release_reads_the_example(tmp_path, capsys):
    """这一版自己的代码读得懂样例生成的设置(upgrade 没过时拿现用那一版查,这里拿仓库里的代码当"那一版")。"""
    import sys
    rel = tmp_path / "rel"
    rel.mkdir()
    (rel / "code").symlink_to(SPEECH)
    out = tmp_path / "speech.toml"
    assert installer.main(["write-config", "--example", str(SPEECH / "speech.toml.example"), "--out", str(out)]) == 0
    assert installer.main(["config-check", "--release", str(rel), "--config", str(out), "--python", sys.executable]) == 0


def test_models_lock_missing_ok_for_rollback(tmp_path, capsys):
    """rollback:speech.toml 里有、上一版清单里没有的引擎只提一句,不挡退回;别的照样核。"""
    src, lock, cfg, dest = _fake_model(tmp_path)
    text = cfg.read_text() + ('\n[engines.asr.newer]\nadapter = "sherpa_onnx"\nworker = "onnx"\n'
                              'model = "models/newer"\nlock = "not-in-old-lock"\n')
    cfg.write_text(text)
    base = ["models", "--config", str(cfg), "--lock", str(lock), "--src", f"m1={src}"]
    assert installer.main(base) == 1
    capsys.readouterr()
    assert installer.main(base + ["--lock-missing-ok"]) == 0
    err = capsys.readouterr().err
    assert "not-in-old-lock" in err and "不装" in err


def _lock_entry(name: str, files: dict[str, bytes]) -> str:
    lines = [f'  {{ name = "{n}", size = {len(b)}, sha256 = "{hashlib.sha256(b).hexdigest()}" }},'
             for n, b in files.items()]
    return (f'[models.{name}]\nsource = "test"\nprovenance = "local-only"\nmain = "{next(iter(files))}"\nfiles = [\n'
            + "\n".join(lines) + "\n]\n")


def test_models_named_sources_and_subfolders(tmp_path, capsys):
    from aac_speech.models import load_lock
    f1 = {"model.bin": b"\x01" * 3000, "tokens.txt": b"a 0\n"}
    f2 = {"decoder.onnx": b"\x02" * 4000, "tokenizer/vocab.json": b"{}", "tokenizer/merges.txt": b"#\n"}
    lock = tmp_path / "models.lock"
    lock.write_text(_lock_entry("m1", f1) + _lock_entry("m2", f2)
                    + '[models.m3]\nsource = "test"\nprovenance = "unverified"\nfiles = []\n')
    s1, s2 = tmp_path / "s1", tmp_path / "with=sign" / "s2"
    for d, fs in ((s1, f1), (s2, f2)):
        for n, b in fs.items():
            (d / n).parent.mkdir(parents=True, exist_ok=True)
            (d / n).write_bytes(b)
    prefix = tmp_path / "prefix"
    prefix.mkdir()
    cfg = prefix / "speech.toml"
    cfg.write_text('[service]\nlisten = "127.0.0.1:0"\n'
                   '[engines.asr.e1]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "models/m1"\nlock = "m1"\n'
                   '[engines.asr.e1b]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "models/m1"\nlock = "m1"\n'
                   '[engines.asr.e2]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "models/m2"\nlock = "m2"\n')
    base = ["models", "--config", str(cfg), "--lock", str(lock)]
    assert installer.main(base + ["--src", f"m2={s2}", "--src", str(s1), "--src", f"unused={s1}"]) == 0
    cap = capsys.readouterr()
    assert cap.out.count("m1/model.bin: copied") == 1                    # 两个引擎用同一份:核一次
    assert "m2/tokenizer/vocab.json: copied" in cap.out and "unused" in cap.err
    d2 = prefix / "models" / "m2" / load_lock(lock)["m2"].dir_id
    assert (d2 / "tokenizer" / "vocab.json").read_bytes() == b"{}"
    assert not list(d2.rglob(".incoming-*"))
    assert stat.S_IMODE((d2 / "tokenizer").stat().st_mode) == 0o700
    # 一个没写名字的目录、带 = 的目录路径当成目录(名字里不许有 /)
    assert installer.parse_sources([str(s2)]) == (s2, {})
    with pytest.raises(ValueError):
        installer.parse_sources([str(s1), str(s2)])
    # 清单里还没有散列的那一项:不装
    cfg.write_text(cfg.read_text() + '[engines.asr.e3]\nadapter = "sherpa_onnx"\nworker = "onnx"\nmodel = "models/m3"\n'
                   'lock = "m3"\n')
    assert installer.main(base) == 1
    assert "还没有散列" in capsys.readouterr().err


def test_catalog_is_part_of_a_release(tmp_path, capsys):
    files = {p.relative_to(SPEECH).as_posix() for p in installer.code_files(SPEECH)}
    assert "aac_speech_proto/catalog.json" in files and "requirements/ct2-cpu.txt" in files
    tree = tmp_path / "speech"
    for d in installer.CODE_DIRS + ("requirements",):
        shutil.copytree(SPEECH / d, tree / d, ignore=shutil.ignore_patterns("__pycache__"))
    shutil.copy(LOCK, tree / "models.lock")
    installer.main(["version", "--src", str(tree)])
    v1 = capsys.readouterr().out.strip()
    p = tree / "aac_speech_proto" / "catalog.json"
    p.write_text(p.read_text().replace('"schema": 1', '"schema":  1'))
    installer.main(["version", "--src", str(tree)])
    assert capsys.readouterr().out.strip() != v1


def test_lock_loads_all_entries():
    from aac_speech.models import load_lock
    lock = load_lock(LOCK)
    assert {"sensevoice-small-int8", "fireredasr2-aed-int8", "xasr-zh-en-int8", "qwen3-asr-1.7b-q8",
            "faster-whisper-small", "faster-whisper-large-v3-turbo"} <= {k for k, m in lock.items() if m.verified}
    assert not lock["paraformer-zh-int8"].verified and lock["paraformer-zh-int8"].main_sha256 == ""
    assert lock["qwen3-asr-1.7b-q8"].fetch["kind"] == "files"
    assert any("/" in f.name for f in lock["qwen3-asr-1.7b-q8"].files)
