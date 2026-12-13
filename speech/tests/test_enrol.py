"""本机登记(4.2):只印文件路径,文件 0600,15 分钟作废;token 从钥匙推出来,只管认人。"""
from __future__ import annotations

import json
import os
import stat
import subprocess
import sys
import time

import pytest

from aac_speech_proto.messages import http_token_of, unb64u
from conftest import SPEECH


def _cfg(tmp_path, claim_s=900):
    p = tmp_path / "speech.toml"
    p.write_text(f'[service]\nlisten = "127.0.0.1:0"\n[limits]\nenrol_claim_s = {claim_s}\n'
                 '[engines.asr.stub]\nadapter = "stub"\nworker = "stub"\n')
    return p


def _cli(*args):
    env = dict(os.environ, PYTHONPATH=str(SPEECH))
    return subprocess.run([sys.executable, "-m", "aac_speech", *args], capture_output=True, text=True, env=env, timeout=60)


def test_enrol_local_prints_only_path(tmp_path):
    cfg = _cfg(tmp_path)
    r = _cli("--config", str(cfg), "enrol", "--local", "--name", "jet 的笔记本")
    assert r.returncode == 0, r.stderr
    out = r.stdout.strip()
    code_path = tmp_path / "data" / "local-enrol.code"
    assert out == str(code_path)
    code = code_path.read_text().strip()
    assert code.startswith("aacspeech1.")
    d = json.loads(unb64u(code[len("aacspeech1."):]))
    assert d["local"] is True and d["u"] == ["http://127.0.0.1:0"] and d["claimBy"] > time.time() * 1000
    key = d["k"]
    # 屏幕上没有钥匙,也没有 token
    assert key not in r.stdout + r.stderr and http_token_of(key) not in r.stdout + r.stderr
    if os.name == "posix":
        for p in (code_path, tmp_path / "data" / "clients.json"):
            assert stat.S_IMODE(p.stat().st_mode) == 0o600
    clients = json.loads((tmp_path / "data" / "clients.json").read_text())["clients"]
    assert clients[0]["local"] is True and clients[0]["claimed"] is False and clients[0]["name"] == "jet 的笔记本"


def test_remote_enrol_not_yet(tmp_path):
    r = _cli("--config", str(_cfg(tmp_path)), "enrol")
    assert r.returncode == 2


def test_claim_and_expiry(tmp_path):
    from aac_speech.clients import ClientStore
    store = ClientStore(tmp_path / "data")
    p = store.enrol_local("a", "http://127.0.0.1:1", "iid", claim_s=1)
    key = json.loads(unb64u(p.read_text().strip()[len("aacspeech1."):]))["k"]
    c = store.by_token(http_token_of(key))
    assert c is not None and c.local and not c.claimed
    assert store.by_token(http_token_of(key) + "x") is None
    # 没人用的:到期以后记录和文件一起作废
    time.sleep(1.1)
    assert store.prune() == [c.id]
    assert not p.exists() and store.by_token(http_token_of(key)) is None
    # 用过(认领了)的:到期只删文件,记录留着
    p = store.enrol_local("b", "http://127.0.0.1:1", "iid", claim_s=1)
    key = json.loads(unb64u(p.read_text().strip()[len("aacspeech1."):]))["k"]
    store.mark_claimed(store.by_token(http_token_of(key)).id)
    time.sleep(1.1)
    assert store.prune() == []
    assert not p.exists() and store.by_token(http_token_of(key)) is not None


def test_first_request_claims(tmp_path):
    from conftest import run_service, stub_raw
    from aac_speech.clients import ClientStore
    from aac_speech.localclient import LocalClient

    raw = stub_raw(tmp_path)

    async def fn(svc, c):
        store = ClientStore(svc.cfg.data_dir)
        p = store.enrol_local("x", f"http://127.0.0.1:{svc.port}", svc.iid, 900)
        key = json.loads(unb64u(p.read_text().strip()[len("aacspeech1."):]))["k"]
        async with LocalClient(c.base, key=key) as c2:
            assert (await c2.status()).status == 200
        rows = json.loads((svc.cfg.data_dir / "clients.json").read_text())["clients"]
        assert next(r for r in rows if r["name"] == "x")["claimed"] is True
    run_service(raw, tmp_path, fn)


@pytest.mark.skipif(os.name != "posix", reason="kill -9 / 文件权限只在 posix 上测")
def test_status_cli_against_running_node(tmp_path):
    """status 命令找本机登记的钥匙,问正在跑的节点;印的只有数字和引擎名。"""
    from aac_speech.tempnode import TempNode
    from conftest import stub_raw
    raw = stub_raw(tmp_path)
    with TempNode(raw, tmp_path) as node:
        cfgp = tmp_path / "cli.toml"
        cfgp.write_text(f'[service]\nlisten = "127.0.0.1:{node.port}"\ndata_dir = "{node.data_dir}"\n'
                        '[engines.asr.stub]\nadapter = "stub"\nworker = "stub"\n')
        r = _cli("--config", str(cfgp), "status")
        assert r.returncode == 0, r.stderr
        assert "工作进程 stub-main" in r.stdout and "ready" in r.stdout
        r = _cli("--config", str(cfgp), "status", "--json")
        assert json.loads(r.stdout)["status"]["proto"] == 1
