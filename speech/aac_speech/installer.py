"""install.sh 的帮手(docs/speech-service-design.md 12.2、12.5)。只用标准库:装的时候虚拟环境还没有,用系统的 python 跑。

    python -P -m aac_speech.installer version   --src DIR
    python -P -m aac_speech.installer write-config --example X --out Y [--listen 127.0.0.1:8790] [--name this-pc]
    python -P -m aac_speech.installer families  --config speech.toml --src DIR
    python -P -m aac_speech.installer req-flags --req requirements/onnx-cuda.txt
    python -P -m aac_speech.installer models    --config speech.toml --lock models.lock [--src [名字=]DIR …]
    python -P -m aac_speech.installer models-prune --config speech.toml --lock A/models.lock [--lock B/models.lock …]
    python -P -m aac_speech.installer config-check --release releases/<版本> --config speech.toml

- `version`:版本号 = `__version__` 加代码的散列(前 10 位)。同一份代码装两次是同一个版本目录;改了一行就是新版本。
- `write-config`:从 speech.toml.example 生成装好以后用的 speech.toml(0600,已经有了就不动)。
  路径都写成相对于 speech.toml 的:`data/`、`models/<清单里的名字>`、`samples/jfk.wav`;
  `models_lock` 不写,用每一版自己代码里的那份(升级时新版用新清单核模型)。
- `families`:要建哪几个虚拟环境、各用 requirements/ 下哪个文件。**一套依赖(runtime)加一种设备一个**,不是一类工作进程一个:
  `onnx` 和 `onnx-fire` 两类都是 runtime onnx、CPU,共用 `venvs/onnx`(不再装一遍 sherpa-onnx)。只算真引擎(占位引擎跟管事的
  进程同一个 python)。印 `<虚拟环境名>\t<依赖文件>`。
- `req-flags`:依赖文件开头的 `# aac: require-hashes` → 印出 `--require-hashes`(onnx-cuda.txt:不在 PyPI 上的轮子按直接地址
  加散列装,别的包也都要钉死版本和散列,浮动的依赖装不上而不是悄悄装新的);`# aac: find-links <https 地址>` → 印出
  `--find-links` 和地址(现在没有文件用它;只认 https)。install.sh 交给 uv/pip;这一步出错 install.sh 就停。
- `models`:按清单核模型目录(每个文件的 SHA-256 都算);不对、又给了 `--src`,就从那里把清单里列的文件拷进来,边拷边算散列,
  对上了才换进去。**不下载任何东西**(12.5)。只印文件名和对不对,不印别的。
  `--src` 可以给好几次:`名字=DIR`(名字是 models.lock 里的那一项或者引擎名)只给那一项用,光写 `DIR` 的给别的所有项用。
  只拷 speech.toml 里真配了的引擎用的那几项。文件名里有 `/` 的(Qwen 的 tokenizer/…)拷进子目录。
  拷进 `models/<名字>/<这一项的散列前 12 位>/`,不碰别的版本用的子目录(复审:原来拷进共用的 `models/<名字>/`,
  升级时在自测之前就把现用那一版的模型换掉了)。核过的记下每个文件的大小和修改时间(`data/models-verified.json`)。
  `--lock-missing-ok`(rollback 用):speech.toml 里有、那一版清单里没有的引擎只提一句(那一版起来时这个引擎不装,别的照常),
  不算对不上。
- `models-prune`:删掉 `models/<名字>/` 下面哪一份清单都不再用的那些版本子目录(install.sh 删旧版本以后调)。
- `config-check`:用**那一版自己的代码和 python**(`<版本>/venvs/supervisor/bin/python`,`PYTHONPATH=<版本>/code`)读一遍
  speech.toml(复审:speech.toml 所有版本共用,新版本的设置(`[workers.onnx-fire]` 的 runtime、live、recycle_rss_mb 这种)
  旧版本读不懂,退回以后、或者升级没过而服务重起以后就起不来)。读得懂回 0;读不懂回 1,一块一块地试,
  印出那一版不认的是哪几块(`[workers.onnx-fire]`、`[engines.asr.<名字>]`)和它的原话;那一版跑不起来回 2。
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


DATA_FILES = ("aac_speech_proto/catalog.json",)


def code_files(src: Path) -> list[Path]:
    """进一个版本的文件:三个包里的 .py、引擎目录 catalog.json、requirements/*.txt、models.lock。"""
    out = []
    for d in CODE_DIRS:
        out += [p for p in (src / d).rglob("*.py") if "__pycache__" not in p.parts]
    out += [src / f for f in DATA_FILES if (src / f).is_file()]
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


def requirements_for(src: Path, runtime: str, device: str) -> Path | None:
    """一套依赖用哪个 requirements 文件:先找 <runtime>-<设备>.txt(onnx-cpu.txt),CPU 再找 <runtime>.txt。
    显卡只认 <runtime>-cuda.txt(不能拿 CPU 的那份顶)。"""
    dev = device.split(":", 1)[0] or "cpu"
    cands = [src / "requirements" / f"{runtime}-{dev}.txt"]
    if dev == "cpu":
        cands.append(src / "requirements" / f"{runtime}.txt")
    for cand in cands:
        if cand.is_file():
            return cand
    return None


def cmd_families(a) -> int:
    cfg = _load(a.config)
    src = Path(a.src)
    seen: dict[str, Path] = {}
    for fam in sorted({e.worker for e in cfg.engines.values() if not e.is_stub}):
        venv = cfg.venv_of(fam)
        req = requirements_for(src, cfg.runtime_of(fam), cfg.device_kind_of(fam))
        if req is None:
            names = ", ".join(sorted(e.name for e in cfg.engines.values() if e.worker == fam))
            print(f"引擎 {names}:工作进程 {fam}(runtime {cfg.runtime_of(fam)},{cfg.device_kind_of(fam)})"
                  "没有对应的 requirements 文件", file=sys.stderr)
            return 2
        seen[venv] = req
    for venv, req in seen.items():
        print(f"{venv}\t{req}")
    return 0


def find_links(req: Path) -> list[str]:
    """依赖文件开头那几行注释里的 `# aac: find-links <https 地址>`。别的协议不认。"""
    out = []
    for line in req.read_text(encoding="utf-8").splitlines():
        m = re.match(r"^#\s*aac:\s*find-links\s+(\S+)\s*$", line)
        if m:
            url = m.group(1)
            if not url.startswith("https://"):
                raise ValueError("find-links 只许 https")
            out.append(url)
    return out


def require_hashes(req: Path) -> bool:
    return any(re.match(r"^#\s*aac:\s*require-hashes\s*$", line)
               for line in req.read_text(encoding="utf-8").splitlines())


def cmd_req_flags(a) -> int:
    try:
        urls = find_links(Path(a.req))
        hashes = require_hashes(Path(a.req))
    except (OSError, ValueError) as e:
        print(f"{a.req}:{e}", file=sys.stderr)
        return 2
    if hashes:
        print("--require-hashes")
    for u in urls:
        print("--find-links")
        print(u)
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


def parse_sources(values: list[str] | None) -> tuple[Path | None, dict[str, Path]]:
    """`--src` 的几种写法:`名字=DIR`(给这一项)、光写 `DIR`(给别的所有项;最多一个)。
    名字只许清单里那种名字(字母、数字、. _ -),所以带 `=` 的目录路径(没有名字在前)照样当成目录。"""
    default: Path | None = None
    named: dict[str, Path] = {}
    for v in values or []:
        m = re.match(r"^([A-Za-z0-9][A-Za-z0-9_.\-]*)=(.+)$", v)
        if m and "/" not in m.group(1):
            named[m.group(1)] = Path(m.group(2))
        else:
            if default is not None:
                raise ValueError("光写目录的 --model-src 只能有一个;别的写成 名字=目录")
            default = Path(v)
    return default, named


def cmd_models(a) -> int:
    from .clients import write_private
    from .models import STAMPS, full_check, load_lock, load_stamps, stamp_of, versioned_dir
    cfg = _load(a.config)
    lock = load_lock(Path(a.lock))
    try:
        default_src, named_src = parse_sources(a.src)
    except ValueError as e:
        print(str(e), file=sys.stderr)
        return 2
    bad = 0
    stamps = load_stamps(cfg.data_dir)
    stamps_changed = False
    done: set[str] = set()
    used_names: set[str] = set()
    for e in cfg.engines.values():
        if e.is_stub or e.model is None:
            continue
        mid = e.lock or e.name
        if mid in done:                       # 两个引擎用同一份模型(X-ASR 的 greedy 和 beam):核一次
            continue
        done.add(mid)
        src = named_src.get(mid) or named_src.get(e.name) or default_src
        used_names.update(k for k in (mid, e.name) if k in named_src)
        m = lock.get(mid)
        if m is None:
            if a.lock_missing_ok:
                print(f"{mid}: 那一版的清单里没有这一项:那一版起来时引擎 {e.name} 不装(not_in_models_lock),别的照常",
                      file=sys.stderr)
                continue
            print(f"{mid}: 清单里没有这一项", file=sys.stderr)
            bad += 1
            continue
        if not m.verified:
            print(f"{mid}: 清单里这一项还没有散列(没下载过),不装", file=sys.stderr)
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
                dest = d / f.name
                dest.parent.mkdir(mode=0o700, parents=True, exist_ok=True)     # tokenizer/… 这种子目录
                tmp = dest.parent / f".incoming-{dest.name}"
                got = _copy_hashed(s, tmp)
                if got != f.sha256 or tmp.stat().st_size != f.size:
                    tmp.unlink()
                    res[f.name] = "src-sha256-mismatch"
                    continue
                os.replace(tmp, dest)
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
    for n in sorted(set(named_src) - used_names):
        print(f"--model-src {n}=…:speech.toml 里没有引擎用这一项,没拷", file=sys.stderr)
    if bad:
        print("模型没有对上清单" + ("" if (default_src or named_src) else
                                   ";用 --model-src [名字=]目录 指有这些文件的目录(不会去下载)"), file=sys.stderr)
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


# 在那一版自己的 python 里跑(-c),只用那一版的 aac_speech.config(from_dict、ConfigError 这两样一直都有)。
# 一块一块地试:[service]、[limits] 各自试;每个 [workers.<类>] 单独试;每个 [engines.asr.<名字>] 带上它那一类试
# (那一类自己就不认的,只说那一类)。印的只有块的名字和那一版的原话(原话里只有设置的名字,没有内容)。
CONFIG_CHECK = r"""
import sys, tomllib
from pathlib import Path
from aac_speech.config import ConfigError, from_dict
p = Path(sys.argv[1]).resolve()
try:
    d = tomllib.loads(p.read_text(encoding="utf-8"))
except (OSError, ValueError) as e:
    print("读不了设置文件:" + type(e).__name__)
    sys.exit(2)
def tries(part):
    try:
        from_dict(part, p.parent, p)
        return None
    except ConfigError as e:
        return str(e)
    except Exception as e:
        return "出错:" + type(e).__name__
whole = tries(d)
if whole is None:
    sys.exit(0)
print("  整个文件:" + whole)
svc = {"service": d.get("service") or {}}
bad = []
for name in ("service", "limits", "spool"):
    if name not in d:
        continue
    m = tries(svc if name == "service" else {**svc, name: d[name]})
    if m:
        bad.append(f"[{name}]")
        print(f"  [{name}]:{m}")
bad_workers = set()
for fam, w in (d.get("workers") or {}).items():
    m = tries({**svc, "workers": {fam: w}})
    if m:
        bad_workers.add(fam)
        bad.append(f"[workers.{fam}]")
        print(f"  [workers.{fam}]:{m}")
for kind, es in (d.get("engines") or {}).items():
    if not isinstance(es, dict):
        continue
    for n, e in es.items():
        fam = e.get("worker") if isinstance(e, dict) else None
        if fam in bad_workers:
            bad.append(f"[engines.{kind}.{n}]")
            print(f"  [engines.{kind}.{n}]:用的是那一版不认的 [workers.{fam}]")
            continue
        ws = {fam: d["workers"][fam]} if fam in (d.get("workers") or {}) else {}
        m = tries({**svc, "workers": ws, "engines": {kind: {n: e}}})
        if m:
            bad.append(f"[engines.{kind}.{n}]")
            print(f"  [engines.{kind}.{n}]:{m}")
if bad:
    print("BLOCKS " + " ".join(bad))
sys.exit(1)
"""


def cmd_config_check(a) -> int:
    """用那一版自己的代码读 speech.toml(见上面的 CONFIG_CHECK)。"""
    import subprocess
    rel = Path(a.release)
    py = rel / "venvs" / "supervisor" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    code = rel / "code"
    if a.python:
        py = Path(a.python)
    if not py.exists() or not (code / "aac_speech" / "config.py").is_file():
        print(f"{rel}:没有这一版的代码或者 python,查不了", file=sys.stderr)
        return 2
    env = {k: v for k, v in os.environ.items() if k not in ("PYTHONPATH", "PYTHONHOME")}
    env.update(PYTHONPATH=str(code), PYTHONDONTWRITEBYTECODE="1")
    try:
        r = subprocess.run([str(py), "-P", "-c", CONFIG_CHECK, str(Path(a.config).resolve())], env=env,
                           capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.SubprocessError) as e:
        print(f"{rel}:那一版的 python 跑不起来({type(e).__name__})", file=sys.stderr)
        return 2
    out = r.stdout
    if r.returncode not in (0, 1):
        print(f"{rel}:那一版读设置时出错了(退出码 {r.returncode})", file=sys.stderr)
        return 2
    if r.returncode == 1:
        print(f"那一版({rel.name})读不懂现在的 speech.toml:", file=sys.stderr)
        for line in out.splitlines():
            print(line if not line.startswith("BLOCKS ") else
                  "  那一版不认的块:" + line[len("BLOCKS "):], file=sys.stderr)
    return r.returncode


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
    p = sub.add_parser("req-flags")
    p.add_argument("--req", required=True)
    p.set_defaults(fn=cmd_req_flags)
    p = sub.add_parser("models")
    p.add_argument("--config", required=True)
    p.add_argument("--lock", required=True)
    p.add_argument("--src", action="append", help="[名字=]目录;可以给好几次")
    p.add_argument("--lock-missing-ok", action="store_true", help="清单里没有的引擎只提一句(rollback 用)")
    p.set_defaults(fn=cmd_models)
    p = sub.add_parser("config-check")
    p.add_argument("--release", required=True)
    p.add_argument("--config", required=True)
    p.add_argument("--python", help="不用 <版本>/venvs/supervisor 的 python(测试用)")
    p.set_defaults(fn=cmd_config_check)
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
