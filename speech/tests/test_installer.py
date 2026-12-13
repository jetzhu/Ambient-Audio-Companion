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
