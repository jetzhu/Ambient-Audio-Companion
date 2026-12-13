"""在一个临时目录里起一个一次性的节点(自测、量速度、测试用)。

它是一个单独的进程(`python -m aac_speech serve`),所以可以对它整个 `kill -9`(第 14 节的金丝雀要这么做)。
监听 127.0.0.1 上系统给的端口,不碰 8790;数据目录、运行目录、日志都在临时目录里;
名单里放一条现生成的本机记录,钥匙只在这个进程的内存里和临时目录的 clients.json 里,用完整个目录删掉。
管事的进程的 `TMPDIR` 也指到这个临时目录下面,所以金丝雀只用搜这一个目录。
它是量东西用的一次性节点,不看这台电脑是不是在用电池:fresh、bulk 照做,live 之后也不让路
(复审:原来拔了电源时金丝雀的 bulk 作业一直排着,install.sh 换不上新版本)。
"""
from __future__ import annotations

import copy
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from .clients import ClientStore
from .config import PACKAGE_ROOT


def _toml_value(v) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, (int, float)):
        return repr(v)
    if isinstance(v, (str, Path)):
        s = str(v).replace("\\", "\\\\").replace('"', '\\"')
        return f'"{s}"'
    if isinstance(v, list):
        return "[" + ", ".join(_toml_value(x) for x in v) + "]"
    if isinstance(v, dict):
        return "{ " + ", ".join(f'"{k}" = {_toml_value(x)}' for k, x in v.items()) + " }"
    raise TypeError(type(v).__name__)


def to_toml(d: dict) -> str:
    """够用的 TOML 写法:顶层只放表,表里的表(engines.asr.<名字> 这种)按点号展开。"""
    lines: list[str] = []

    def table(prefix: str, t: dict) -> None:
        scalars = {k: v for k, v in t.items() if not (isinstance(v, dict) and _is_table(k, v, prefix))}
        subs = {k: v for k, v in t.items() if k not in scalars}
        if scalars or not subs:
            lines.append(f"[{prefix}]")
            for k, v in scalars.items():
                lines.append(f'"{k}" = {_toml_value(v)}')
            lines.append("")
        for k, v in subs.items():
            table(f'{prefix}."{k}"' if "." in k or "-" in k else f"{prefix}.{k}", v)

    for k, v in d.items():
        table(k, v)
    return "\n".join(lines)


def _is_table(k: str, v: dict, prefix: str) -> bool:
    # decode = {...}、files = {...} 是行内表(一个值),别的字典是子表
    return k not in ("decode", "files")


class TempNode:
    def __init__(self, raw: dict, base_dir: Path, workdir: Path | None = None, python: str | None = None):
        self.workdir = Path(workdir or tempfile.mkdtemp(prefix="aac-speech-node-"))
        self.own_workdir = workdir is None
        self.raw = copy.deepcopy(raw)
        svc = self.raw.setdefault("service", {})
        svc["listen"] = "127.0.0.1:0"
        svc["allow_unsealed"] = True
        svc["data_dir"] = str(self.workdir / "data")
        svc["runtime_dir"] = str(self.workdir / "run")
        svc["log_file"] = str(self.workdir / "service.log")
        lim = self.raw.setdefault("limits", {})
        lim["fresh_on_battery"] = True
        lim["bulk_on_battery"] = True
        lim["live_quiet_s"] = 0
        # 相对路径按原来的设置文件所在的目录解开
        for k in ("models_lock", "bench_sample"):
            if svc.get(k) and not Path(os.path.expanduser(str(svc[k]))).is_absolute():
                svc[k] = str((Path(base_dir) / svc[k]).resolve())
        for e in ((self.raw.get("engines") or {}).get("asr") or {}).values():
            if e.get("model") and not Path(os.path.expanduser(str(e["model"]))).is_absolute():
                e["model"] = str((Path(base_dir) / e["model"]).resolve())
        for w in (self.raw.get("workers") or {}).values():
            if w.get("python") and not Path(os.path.expanduser(str(w["python"]))).is_absolute():
                w["python"] = str((Path(base_dir) / w["python"]).resolve())
        self.cfg_path = self.workdir / "speech.toml"
        self.cfg_path.write_text(to_toml(self.raw), encoding="utf-8")
        self.data_dir = self.workdir / "data"
        self.key = ClientStore(self.data_dir).add_ephemeral_local("tempnode")
        self.python = python or sys.executable
        self.proc: subprocess.Popen | None = None
        self.port = 0

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.port}"

    @property
    def log_path(self) -> Path:
        return self.workdir / "service.log"

    def start(self, timeout: float = 300) -> None:
        env = dict(os.environ)
        env["PYTHONPATH"] = str(PACKAGE_ROOT) + (os.pathsep + env["PYTHONPATH"] if env.get("PYTHONPATH") else "")
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        tmp = self.workdir / "tmp"
        tmp.mkdir(mode=0o700, exist_ok=True)
        env["TMPDIR"] = env["TMP"] = env["TEMP"] = str(tmp)
        err = open(self.workdir / "service.stderr", "ab")
        self.proc = subprocess.Popen([self.python, "-u", "-P", "-m", "aac_speech", "serve", "--config", str(self.cfg_path),
                                      "--ready-stdout"], stdout=subprocess.PIPE, stderr=err, stdin=subprocess.DEVNULL,
                                     env=env, cwd=str(self.workdir))
        err.close()
        t0 = time.monotonic()
        assert self.proc.stdout
        line = b""
        while time.monotonic() - t0 < timeout:
            line = self.proc.stdout.readline()
            if line.startswith(b"READY "):
                self.port = int(line.split()[1])
                return
            if not line and self.proc.poll() is not None:
                break
        raise RuntimeError("临时节点没有起来")

    def kill9(self) -> None:
        if self.proc and self.proc.poll() is None:
            if hasattr(signal, "SIGKILL"):
                os.kill(self.proc.pid, signal.SIGKILL)
            else:
                self.proc.kill()
            self.proc.wait(10)

    def stop(self) -> None:
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(30)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(10)
        if self.proc and self.proc.stdout:
            self.proc.stdout.close()

    def cleanup(self) -> None:
        self.stop()
        if self.own_workdir:
            shutil.rmtree(self.workdir, ignore_errors=True)

    def __enter__(self):
        self.start()
        return self

    def __exit__(self, *a):
        self.cleanup()
