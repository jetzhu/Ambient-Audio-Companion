"""金丝雀(6.3、14):跑作业、取消、kill -9 工作进程、kill -9 整个服务、重起,然后在盘上和日志里找:一处都不许有。
这里只用占位引擎;SenseVoice 的那一遍在 test_sensevoice.py。另外测"不往外连"的钩子。"""
from __future__ import annotations

import json
import os
import subprocess
import sys

import pytest

from conftest import SPEECH, stub_raw


@pytest.mark.skipif(os.name != "posix", reason="kill -9")
def test_canary_stub_only(tmp_path):
    from aac_speech import selftest
    raw = stub_raw(tmp_path)
    del raw["service"]["data_dir"], raw["service"]["runtime_dir"]
    rep = selftest.run(raw, tmp_path, tmp_path / "realdata", canary=True)
    assert rep["canaryHits"] == 0, rep["hitPlaces"]
    c = rep["checks"]
    assert c["echo"] is True and c["cancel"] is True and c["afterRestart"] is True
    assert c["workerKill:selftest-stub"] is True
    assert c["orphanWorkers"] == 0
    st = json.loads((tmp_path / "realdata" / "selftest.json").read_text())
    assert all(isinstance(v, dict) for v in st["engines"].values())


@pytest.mark.skipif(os.name != "posix", reason="kill -9")
def test_canary_finds_what_a_worker_leaves_in_its_tmpdir(tmp_path):
    """反过来验金丝雀(复审):占位引擎每段都把热词写进自己的 TMPDIR 不删,金丝雀必须搜得到、必须不过。
    原来只在重起(会清空 TMPDIR)以后才搜,这种永远搜不到。"""
    from aac_speech import selftest
    raw = stub_raw(tmp_path)
    del raw["service"]["data_dir"], raw["service"]["runtime_dir"]
    rep = selftest.run(raw, tmp_path, None, canary=True, stub_decode={"leakTmp": True})
    assert rep["canaryHits"] > 0
    assert any("/run/" in p for p in rep["hitPlaces"]), rep["hitPlaces"]
    assert rep["ok"] is False


def test_tempnode_ignores_battery(tmp_path):
    """一次性节点是量东西用的:拔了电源也照做 fresh、bulk(不然金丝雀卡住,install.sh 换不上新版本)。"""
    from aac_speech.tempnode import TempNode
    node = TempNode(stub_raw(tmp_path, live_quiet_s=20), tmp_path)
    try:
        lim = node.raw["limits"]
        assert lim["fresh_on_battery"] is True and lim["bulk_on_battery"] is True and lim["live_quiet_s"] == 0
    finally:
        node.cleanup()


def test_scan_finds_planted_canary(tmp_path):
    """反过来验一下搜的那一步:故意落一份(UTF-16 和 base64),必须搜得到。"""
    import base64
    import time
    from aac_speech.selftest import needles, scan
    phrase = "AACCANARY deadbeef 金丝雀不许落盘 0001"
    marker = b"AACSPEECHMARK12345678MARK\0"
    t = time.time()
    (tmp_path / "a.log").write_bytes(b"xx" + phrase.encode("utf-16-le") + b"yy")
    (tmp_path / "b.txt").write_bytes(b"q" + base64.b64encode(b"zz" + phrase.encode()) + b"q")
    (tmp_path / "c.bin").write_bytes(b"\0" * 10 + marker)
    (tmp_path / "d.txt").write_text("nothing here")
    hits = scan([tmp_path], t, needles(phrase, ["and so my fellow americans ask not"], marker))
    places = {h.rsplit("#", 1)[0] for h in hits}
    assert places == {str(tmp_path / n) for n in ("a.log", "b.txt", "c.bin")}


def test_no_outbound_hook():
    # 用 RFC 5737 的文档地址(TEST-NET):钩子坏了也不会真的连到谁
    code = (
        "import socket, sys\n"
        "from aac_speech import guard\n"
        "guard.no_outbound()\n"
        "s = socket.socket(); s.settimeout(1)\n"
        "try:\n    s.connect(('192.0.2.1', 9)); print('CONNECTED')\n"
        "except PermissionError: print('BLOCKED')\n"
        "except OSError: print('OSERR')\n"
        "s2 = socket.socket(); s2.settimeout(1)\n"
        "try:\n    s2.connect(('127.0.0.1', 9)); print('LOCAL-OK')\n"
        "except PermissionError: print('LOCAL-BLOCKED')\n"
        "except OSError: print('LOCAL-OK')\n"
        "u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)\n"
        "try:\n    u.sendto(b'x', ('198.51.100.1', 53)); print('SENT')\n"
        "except PermissionError: print('UDP-BLOCKED')\n"
        "for host in ('example.invalid', 'localhost'):\n"
        "    try:\n        socket.getaddrinfo(host, 80); print('RESOLVED')\n"
        "    except PermissionError: print('DNS-BLOCKED')\n"
        "    except OSError: print('DNS-OSERR')\n"
        "try:\n    socket.gethostbyname('example.invalid'); print('RESOLVED')\n"
        "except PermissionError: print('DNS-BLOCKED')\n"
        "except OSError: print('DNS-OSERR')\n"
        "print('LIT-OK' if socket.getaddrinfo('127.0.0.1', 80) else 'LIT-EMPTY')\n"
        "print('BIND-OK' if socket.getaddrinfo(None, 80) else 'BIND-EMPTY')\n"
    )
    env = dict(os.environ, PYTHONPATH=str(SPEECH))
    r = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, env=env, timeout=30)
    assert r.stdout.split() == ["BLOCKED", "LOCAL-OK", "UDP-BLOCKED", "DNS-BLOCKED", "DNS-BLOCKED", "DNS-BLOCKED",
                                "LIT-OK", "BIND-OK"], r.stdout + r.stderr


@pytest.mark.skipif(os.name != "posix", reason="RLIMIT_CORE 只在 POSIX 上有")
def test_harden_process():
    code = ("from aac_speech import guard; import json, resource; d = guard.harden_process();"
            "print(json.dumps([d, resource.getrlimit(resource.RLIMIT_CORE)]))")
    env = dict(os.environ, PYTHONPATH=str(SPEECH))
    r = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, env=env, timeout=30)
    d, core = json.loads(r.stdout)
    assert d["noCore"] is True and core == [0, 0]
    if sys.platform.startswith("linux"):
        assert d["noDump"] is True
