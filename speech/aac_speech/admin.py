"""aac-speech 的命令(docs/speech-service-design.md 12.4):只在节点那台机器上敲,没有走网络的管理接口。

    aac-speech serve [--config speech.toml]           跑服务(常驻服务的单元里就是这一条)
    aac-speech status                                 问正在跑的本机节点:排着多少、引擎、工作进程(只有数字)
    aac-speech enrol --local [--name 名字]            本机登记:钥匙进 data/clients.json,节点码写进 data/local-enrol.code。
                                                      只印那个文件的路径,不印钥匙也不印 token;15 分钟作废
    aac-speech selftest [--canary] [--require-gpu]    在临时目录里起一个一次性的节点自测;--canary 是 6.3 的金丝雀(含 kill -9)。
                                                      要显卡的引擎没卡、显存不够时记成 notChecked(--require-gpu 才算没过)
    aac-speech bench [--engine 名字] [--sample x.wav] [--reps N] [--seconds N] [--long-sample public|synthetic] [--temp]
                                                      量速度:公开样本一句一句地交,合成的声音拼一段长的
    aac-speech models verify                          把 models.lock 里每个文件的 SHA-256 算一遍

设置文件:--config,或者环境变量 AAC_SPEECH_CONFIG,或者当前目录下的 speech.toml。
远程登记(节点码、TLS、握手)、clients list|revoke、tls renew、models fetch、logs、restart、rollback 是以后的(S1、S7)。
"""
from __future__ import annotations

import argparse
import asyncio
import json
import sys
import tomllib
from pathlib import Path

from . import config as config_mod
from . import log


def _cfg(args):
    path = Path(args.config) if args.config else config_mod.default_path()
    return config_mod.load(path)


def _raw(cfg) -> dict:
    with open(cfg.path, "rb") as f:
        return tomllib.load(f)


def cmd_serve(args) -> int:
    from .server import serve
    cfg = _cfg(args)
    log.setup(cfg.service.log_file)

    def ready(port: int) -> None:
        if args.ready_stdout:
            print(f"READY {port}", flush=True)

    try:
        asyncio.run(serve(cfg, ready=ready))
    except KeyboardInterrupt:
        pass
    return 0


def _local_url_key(cfg) -> tuple[str, str | None]:
    from .clients import ClientStore
    return f"http://{cfg.service.listen}", ClientStore(cfg.data_dir).local_key()


def cmd_status(args) -> int:
    from .localclient import LocalClient
    cfg = _cfg(args)
    url, key = _local_url_key(cfg)
    if not key:
        print("还没有本机登记(aac-speech enrol --local)", file=sys.stderr)
        return 2

    async def go():
        async with LocalClient(url, key=key) as c:
            return (await c.status()).data, (await c.capabilities()).data
    try:
        st, caps = asyncio.run(go())
    except OSError:
        print(f"连不上 {url}:服务没有在跑?", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps({"status": st, "capabilities": caps}, ensure_ascii=False, indent=1))
        return 0
    q = st["queue"]
    print(f"aac-speech {st['version']}  在跑 {st['upS']} 秒  排着 live {q['live']} / fresh {q['fresh']} / bulk {q['bulk']}"
          f"({q['audioSec']} 秒音频)  在算 {st['running']}  做完 {st['jobsDone']}")
    if st["paused"]:
        print("停着的档:" + ", ".join(f"{k}({v})" for k, v in st["paused"].items()))
    for e in st["engines"]:
        print(f"  引擎 {e['key'] or e['id']}  {'能用' if e['available'] else '不能用'}"
              f"{'' if e['ok'] else '(' + str(e['reason']) + ')'}  装着:{','.join(e['loadedIn']) or '没有'}"
              f"  干活时的实时率 {e['workRtf'] if e['workRtf'] is not None else '-'}")
    for w in st["workers"]:
        print(f"  工作进程 {w['family']}-{w['role']}  {w['state']}  pid {w['pid']}  重起过 {w['restarts']} 次")
    return 0


def cmd_enrol(args) -> int:
    from .clients import ClientStore, instance_id
    if not args.local:
        print("远程登记(节点码、TLS、握手)还没有做(S1);现在只有 enrol --local", file=sys.stderr)
        return 2
    cfg = _cfg(args)
    cfg.data_dir.mkdir(parents=True, exist_ok=True)
    store = ClientStore(cfg.data_dir)
    path = store.enrol_local(args.name or "this-pc", f"http://{cfg.service.listen}", instance_id(cfg.data_dir),
                             cfg.limits.enrol_claim_s)
    print(path)
    return 0


def cmd_selftest(args) -> int:
    from . import selftest
    cfg = _cfg(args)
    rep = selftest.run(_raw(cfg), cfg.base_dir, cfg.data_dir, canary=args.canary, keep_dir=args.keep,
                       require_gpu=args.require_gpu)
    print(json.dumps(rep, ensure_ascii=False, indent=1))
    return 0 if rep["ok"] else 1


def cmd_bench(args) -> int:
    from . import bench
    from .tempnode import TempNode
    cfg = _cfg(args)
    sample = Path(args.sample) if args.sample else cfg.service.bench_sample
    url, key = _local_url_key(cfg)
    node = None
    if args.temp or not key or not _reachable(url, key):
        node = TempNode(_raw(cfg), cfg.base_dir)
        node.start()
        url, key = node.url, node.key
    try:
        res = asyncio.run(bench.run(url, key, args.engine, sample, args.expect, args.reps, args.seconds, args.long_sample))
    finally:
        if node:
            node.cleanup()
    res["via"] = "temp-node" if node else "running-node"
    print(json.dumps(res, ensure_ascii=False, indent=1))
    return 0 if "error" not in res else 1


def _reachable(url: str, key: str) -> bool:
    from .localclient import LocalClient

    async def go():
        async with LocalClient(url, key=key) as c:
            return (await c.status()).status == 200
    try:
        return asyncio.run(go())
    except OSError:
        return False


def cmd_models(args) -> int:
    """按这一版的清单把模型文件的散列都算一遍;对上的记下大小和修改时间,启动时拿来对(models.py)。"""
    from .clients import write_private
    from .models import STAMPS, full_check, load_lock, load_stamps, model_dir_for, stamp_of
    cfg = _cfg(args)
    lock = load_lock(cfg.service.models_lock)
    bad = 0
    stamps = load_stamps(cfg.data_dir)
    changed = False
    dirs = {e.lock or e.name: e.model for e in cfg.engines.values() if e.model}
    for mid, m in lock.items():
        d = dirs.get(mid)
        if d is None:
            print(f"{mid}: 没有配(跳过)")
            continue
        d = model_dir_for(m, d)
        res = full_check(m, d)
        for name, r in res.items():
            print(f"{mid}/{name}: {r}")
            bad += r != "ok"
        if all(r == "ok" for r in res.values()):
            st = stamp_of(m, d)
            if stamps.get(str(d.resolve())) != st:
                stamps[str(d.resolve())] = st
                changed = True
    if changed:
        try:
            write_private(cfg.data_dir / STAMPS, json.dumps(stamps, indent=1))
        except OSError:
            pass
    return 1 if bad else 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="aac-speech", description="AAC 语音服务(本机节点)")
    ap.add_argument("--config", help="speech.toml 的路径")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("serve")
    p.add_argument("--ready-stdout", action="store_true", help="开始收请求以后在标准输出印一行 READY <端口>")
    p.set_defaults(fn=cmd_serve)
    p = sub.add_parser("status")
    p.add_argument("--json", action="store_true")
    p.set_defaults(fn=cmd_status)
    p = sub.add_parser("enrol")
    p.add_argument("--local", action="store_true")
    p.add_argument("--name")
    p.set_defaults(fn=cmd_enrol)
    p = sub.add_parser("selftest")
    p.add_argument("--canary", action="store_true")
    p.add_argument("--keep", action="store_true", help="留下临时目录(调试用)")
    p.add_argument("--require-gpu", action="store_true",
                   help="要显卡的引擎因为没卡、显存不够装不上也算没过(默认记成 notChecked,不挡安装、升级)")
    p.set_defaults(fn=cmd_selftest)
    p = sub.add_parser("bench")
    p.add_argument("--engine")
    p.add_argument("--sample", help="16 kHz 单声道的公开样本;默认是设置里的 bench_sample")
    p.add_argument("--expect", help="样本里应该出现的一截字(只报有没有,不印字)")
    p.add_argument("--reps", type=int, default=5)
    p.add_argument("--seconds", type=int, default=60, help="合成的声音拼多长;0 = 不量")
    p.add_argument("--long-sample", choices=("synthetic", "public"), default="public",
                   help="拼长的那一段用公开样本(默认;没配样本时节点退到合成的)还是合成的声音。"
                        "FireRed、Qwen、Whisper 在合成的声音上几乎不出字,量出来偏快,节点不拿它排序")
    p.add_argument("--temp", action="store_true", help="不连正在跑的节点,起一个一次性的")
    p.set_defaults(fn=cmd_bench)
    p = sub.add_parser("models")
    msub = p.add_subparsers(dest="mcmd", required=True)
    v = msub.add_parser("verify")
    v.set_defaults(fn=cmd_models)
    # --config 也可以放在子命令后面
    for sp in list(sub.choices.values()) + [v]:
        sp.add_argument("--config", dest="config", default=argparse.SUPPRESS)
    args = ap.parse_args(argv)
    try:
        return args.fn(args)
    except config_mod.ConfigError as e:
        print(f"设置不对:{e}", file=sys.stderr)
        return 2
