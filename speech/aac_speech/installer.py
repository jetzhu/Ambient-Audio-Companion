"""install.sh 的帮手(docs/speech-service-design.md 12.2、12.5)。只用标准库:装的时候虚拟环境还没有,用系统的 python 跑。

    python -P -m aac_speech.installer version   --src DIR
    python -P -m aac_speech.installer write-config --example X --out Y [--listen 127.0.0.1:8790] [--name this-pc]
    python -P -m aac_speech.installer families  --config speech.toml --src DIR
    python -P -m aac_speech.installer models    --config speech.toml --lock models.lock [--src DIR]
    python -P -m aac_speech.installer models-prune --config speech.toml --lock A/models.lock [--lock B/models.lock …]

- `version`:版本号 = `__version__` 加代码的散列(前 10 位)。同一份代码装两次是同一个版本目录;改了一行就是新版本。
- `write-config`:从 speech.toml.example 生成装好以后用的 speech.toml(0600,已经有了就不动)。
  路径都写成相对于 speech.toml 的:`data/`、`models/<清单里的名字>`、`samples/jfk.wav`;
  `models_lock` 不写,用每一版自己代码里的那份(升级时新版用新清单核模型)。
- `families`:配了哪几类工作进程(只算真引擎,占位引擎跟管事的进程同一个 python),每类用 requirements/ 下哪个文件。
- `models`:按清单核模型目录(每个文件的 SHA-256 都算);不对、又给了 `--src`,就从那里把清单里列的文件拷进来,边拷边算散列,
  对上了才换进去。**不下载任何东西**(12.5)。只印文件名和对不对,不印别的。
  拷进 `models/<名字>/<这一项的散列前 12 位>/`,不碰别的版本用的子目录(复审:原来拷进共用的 `models/<名字>/`,
  升级时在自测之前就把现用那一版的模型换掉了)。核过的记下每个文件的大小和修改时间(`data/models-verified.json`)。
- `models-prune`:删掉 `models/<名字>/` 下面哪一份清单都不再用的那些版本子目录(install.sh 删旧版本以后调)。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import tomllib
from pathlib import Path

CODE_DIRS = ("aac_speech", "aac_speech_proto", "aac_speech_worker")


def code_files(src: Path) -> list[Path]:
    """进一个版本的文件:三个包里的 .py、requirements/*.txt、models.lock。"""
    out = []
    for d in CODE_DIRS:
        out += [p for p in (src / d).rglob("*.py") if "__pycache__" not in p.parts]
    out += sorted((src / "requirements").glob("*.txt"))
    out.append(src / "models.lock")
    return sorted(out)


def cmd_version(a) -> int:
    src = Path(a.src).resolve()
    h = hashlib.sha256()
    for p in code_files(src):
        h.update(p.relative_to(src).as_posix().encode() + b"\0")
        h.update(p.read_bytes())
        h.update(b"\0")
    ns: dict = {}
    exec((src / "aac_speech" / "__init__.py").read_text(encoding="utf-8"), ns)
    print(f"{ns['__version__']}+{h.hexdigest()[:10]}")
    return 0


def _toml_str(s: str) -> str:
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


def render_config(example: str, listen: str | None, name: str | None) -> str:
    """把样例改成装好以后的写法。按行改,注释都留着。"""
    d = tomllib.loads(example)
    asr = (d.get("engines") or {}).get("asr") or {}
    lock_of = {n: (e.get("lock") or n) for n, e in asr.items()}
    out = []
    table = ""
    for line in example.splitlines():
        m = re.match(r"^\s*\[([^\]]+)\]\s*(#.*)?$", line)
        if m:
            table = m.group(1).strip()
        key = re.match(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=", line)
        k = key.group(1) if key else None
        cm = re.search(r'\s(#[^"]*)$', line) if k else None
        comment = "   " + cm.group(1) if cm else ""
        if table == "service" and k == "listen" and listen:
            line = f"listen = {_toml_str(listen)}{comment}"
        elif table == "service" and k == "name" and name:
            line = f"name   = {_toml_str(name)}{comment}"
        elif table == "service" and k == "data_dir":
            line = f'data_dir = "data"{comment}'
        elif table == "service" and k == "models_lock":
            line = "# models_lock 不写:用现用这一版代码里的那份清单(install.sh;升级时新版用新清单核模型)"
        elif table == "service" and k == "bench_sample":
            line = 'bench_sample = "samples/jfk.wav"   # 量速度、自测用的公开样本;install.sh 拷进来的'
        elif table.startswith("engines.asr.") and k == "model":
            eng = table[len("engines.asr."):].strip('"')
            if eng in lock_of:
                line = f"model     = {_toml_str('models/' + lock_of[eng])}   # install.sh 从 --model-src 拷进来,按 models.lock 核过"
        elif table.startswith("workers.") and line.lstrip().startswith("# python"):
            line = "# python 不写 = 用这一版自己的 venvs/<类>/(install.sh 建的)"
        out.append(line)
    return "\n".join(out) + "\n"


def cmd_write_config(a) -> int:
    out = Path(a.out)
    if out.exists():
        print(f"设置文件已经有了,不动:{out}")
        return 0
    text = render_config(Path(a.example).read_text(encoding="utf-8"), a.listen, a.name)
    # 先核一遍:读得懂、只听回环(config.py 的规矩)
    from .config import ConfigError, from_dict
    try:
        from_dict(tomllib.loads(text), out.parent, out)
    except ConfigError as e:
        print(f"生成的设置不对:{e}", file=sys.stderr)
        return 2
    fd = os.open(out, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(text)
    try:
        os.chmod(out, 0o600)
    except OSError:
        pass
    print(f"写了设置文件:{out}(0600)")
    return 0


def _load(cfg_path: str):
    from .config import load
    return load(cfg_path)


def requirements_for(src: Path, family: str, device: str) -> Path | None:
    """一类工作进程用哪个 requirements 文件:先找 <类>-<设备>.txt(onnx-cpu.txt),再找 <类>.txt。"""
    dev = device.split(":", 1)[0] or "cpu"
    for cand in (src / "requirements" / f"{family}-{dev}.txt", src / "requirements" / f"{family}.txt"):
        if cand.is_file():
            return cand
    return None


def cmd_families(a) -> int:
    cfg = _load(a.config)
    src = Path(a.src)
    seen: dict[str, Path] = {}
    for e in cfg.engines.values():
        if e.is_stub:
            continue
        req = requirements_for(src, e.worker, e.device)
        if req is None:
            print(f"引擎 {e.name}:工作进程 {e.worker}({e.device})没有对应的 requirements 文件", file=sys.stderr)
            return 2
        if e.worker in seen and seen[e.worker] != req:
            print(f"工作进程 {e.worker} 配了两种设备,一个虚拟环境装不下", file=sys.stderr)
            return 2
        seen[e.worker] = req
    for fam, req in seen.items():
        print(f"{fam}\t{req}")
    return 0


def _copy_hashed(src: Path, dst: Path) -> str:
    h = hashlib.sha256()
    with open(src, "rb") as fi, open(dst, "wb") as fo:
        for chunk in iter(lambda: fi.read(1 << 20), b""):
            h.update(chunk)
            fo.write(chunk)
        fo.flush()
        os.fsync(fo.fileno())
    return h.hexdigest()


def cmd_models(a) -> int:
    from .clients import write_private
    from .models import STAMPS, full_check, load_lock, load_stamps, stamp_of, versioned_dir
    cfg = _load(a.config)
    lock = load_lock(Path(a.lock))
    src = Path(a.src) if a.src else None
    bad = 0
    stamps = load_stamps(cfg.data_dir)
    stamps_changed = False
    for e in cfg.engines.values():
        if e.is_stub or e.model is None:
            continue
        mid = e.lock or e.name
        m = lock.get(mid)
        if m is None:
            print(f"{mid}: 清单里没有这一项", file=sys.stderr)
            bad += 1
            continue
        base = Path(e.model)
        d = versioned_dir(m, base)
        if d.is_dir():
            res = full_check(m, d)
        else:
            res = full_check(m, base) if base.is_dir() else {f.name: "missing" for f in m.files}
            if all(r == "ok" for r in res.values()):
                d = base                        # 开发时的平铺目录(或者旧的装法)里正好是这一版:就用它,不再拷一份
            else:
                res = {f.name: "missing" for f in m.files}
        todo = [f for f in m.files if res.get(f.name) != "ok"]
        if todo and src is not None:
            d.mkdir(mode=0o700, parents=True, exist_ok=True)
            for p in (base, d):
                try:
                    os.chmod(p, 0o700)
                except OSError:
                    pass
            for f in todo:
                s = src / f.name
                if not s.is_file():
                    res[f.name] = "missing-in-src"
                    continue
                tmp = d / f".incoming-{f.name}"
                got = _copy_hashed(s, tmp)
                if got != f.sha256 or tmp.stat().st_size != f.size:
                    tmp.unlink()
                    res[f.name] = "src-sha256-mismatch"
                    continue
                os.replace(tmp, d / f.name)
                res[f.name] = "copied"
        for name, r in res.items():
            print(f"{mid}/{name}: {r}")
            bad += r not in ("ok", "copied")
        if all(r in ("ok", "copied") for r in res.values()):
            key = str(d.resolve())
            st = stamp_of(m, d)
            if stamps.get(key) != st:
                stamps[key] = st
                stamps_changed = True
    if stamps_changed:
        try:
            write_private(cfg.data_dir / STAMPS, json.dumps(stamps, indent=1))
        except OSError:
            print("没能记下模型文件的修改时间(data/ 写不了);启动时只对大小", file=sys.stderr)
    if bad:
        print("模型没有对上清单" + ("" if src else ";用 --model-src 指一个有这些文件的目录(不会去下载)"), file=sys.stderr)
    return 1 if bad else 0


def cmd_models_prune(a) -> int:
    """删掉哪一份清单都不再用的模型版本子目录。只删名字是 12 位散列的子目录,别的不碰。"""
    from .models import is_version_dir, load_lock
    cfg = _load(a.config)
    locks = [load_lock(Path(p)) for p in a.lock]
    for e in cfg.engines.values():
        if e.is_stub or e.model is None:
            continue
        base = Path(e.model)
        if not base.is_dir():
            continue
        keep = {lk[e.lock or e.name].dir_id for lk in locks if (e.lock or e.name) in lk}
        if not keep:
            continue                              # 哪一份清单都没有这一项:不知道该留哪个,不动
        for sub in sorted(base.iterdir()):
            if is_version_dir(sub) and sub.name not in keep:
                shutil.rmtree(sub)
                print(f"{e.lock or e.name}: 删了不再用的模型 {sub.name}")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="aac_speech.installer")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("version")
    p.add_argument("--src", required=True)
    p.set_defaults(fn=cmd_version)
    p = sub.add_parser("write-config")
    p.add_argument("--example", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--listen")
    p.add_argument("--name")
    p.set_defaults(fn=cmd_write_config)
    p = sub.add_parser("families")
    p.add_argument("--config", required=True)
    p.add_argument("--src", required=True)
    p.set_defaults(fn=cmd_families)
    p = sub.add_parser("models")
    p.add_argument("--config", required=True)
    p.add_argument("--lock", required=True)
    p.add_argument("--src")
    p.set_defaults(fn=cmd_models)
    p = sub.add_parser("models-prune")
    p.add_argument("--config", required=True)
    p.add_argument("--lock", action="append", required=True)
    p.set_defaults(fn=cmd_models_prune)
    a = ap.parse_args(argv)
    from .config import ConfigError
    try:
        return a.fn(a)
    except ConfigError as e:
        print(f"设置不对:{e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
