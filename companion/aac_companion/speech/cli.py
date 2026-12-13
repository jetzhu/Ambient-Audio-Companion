"""`aac speech …`(docs/speech-service-design.md 4.2、12.4、13.1;S4 只有本机节点)。只在这台电脑上敲,没有走网络的管理接口。

    aac speech nodes add-local [--code-file 文件] [--name 名字] [--address http://127.0.0.1:端口]
    aac speech nodes list
    aac speech nodes set <节点> [--enabled yes|no] [--address http://127.0.0.1:端口] [--seal auto|off]
    aac speech nodes remove <节点> [--yes]
    aac speech status [--json]
    aac speech bench [<节点>] [--engine 引擎] [--seconds N] [--sample public|synthetic]

这些命令在自己的进程里跑:改的是 data/speech-nodes.sealed(前门按修改时间重读),要问节点的自己去问。
**不印钥匙、token、节点码**;输出里只有名字、地址、编号的前几位、引擎名、数字。
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import stat
import sys
import time
from datetime import datetime
from pathlib import Path

from ..config import DATA_DIR
from .client import NodeRejected, SpeechError, SpeechClient, Transport
from .nodes import NodeBook, NodeBookError, NodeCodeError, NodeRecord, loopback_http_url, parse_local_code
from .router import PRIOR, UNKNOWN_Q

STATE_NAMES = {"available": "在", "busy": "忙", "paused": "停着", "absent": "不在", "rejected": "钥匙不认(要重新登记)",
               "unknown": "还没看过"}
UNVERIFIED_HINT = "这个引擎还没测过不落盘,路由器不用它:在节点上跑 aac-speech selftest --canary,然后重起节点"


def _say(*a) -> None:
    print(*a, flush=True)


def _err(msg: str) -> int:
    print(msg, file=sys.stderr, flush=True)
    return 1


def default_code_path() -> Path:
    home = os.environ.get("AAC_SPEECH_HOME")
    if home:
        return Path(home) / "data" / "local-enrol.code"
    return Path.home() / "srv" / "aac-speech" / "data" / "local-enrol.code"


def _fmt_ms(ms: int | None) -> str:
    if not ms:
        return "-"
    return datetime.fromtimestamp(ms / 1000).strftime("%Y-%m-%d %H:%M")


def _ago(ms: int | None) -> str:
    if not ms:
        return "从没看到过"
    s = max(0, int(time.time() - ms / 1000))
    return f"{s} 秒前" if s < 120 else (f"{s // 60} 分钟前" if s < 7200 else f"{s // 3600} 小时前")


def _engines_line(caps: dict) -> list[str]:
    out = []
    for e in caps.get("asr") or []:
        if not isinstance(e, dict):
            continue
        tag = "占位引擎(只给测试,平时不用)" if e.get("test") else ("不落盘:测过" if e.get("diskClean") == "verified" else "不落盘:没测过")
        out.append(f"  {e.get('key')}  自测 {e.get('selfTest')}  {tag}")
        if not e.get("test") and e.get("diskClean") != "verified":
            out.append(f"    {UNVERIFIED_HINT}")
    return out


# ---- nodes add-local ----

async def _claim(rec: NodeRecord) -> dict:
    """第一次认得出的请求就是认领(节点那边记成 claimed);顺便拿能力来核对。"""
    return await SpeechClient(rec).capabilities()


def cmd_add_local(args, book: NodeBook) -> int:
    path = Path(args.code_file) if args.code_file else default_code_path()
    try:
        st = os.lstat(path)
    except FileNotFoundError:
        return _err(f"没有找到节点码 {path}:先在节点上跑 aac-speech enrol --local(或者用 --code-file 指给我)")
    except OSError as e:
        return _err(f"读不了 {path}({type(e).__name__})")
    if not stat.S_ISREG(st.st_mode):
        return _err(f"{path} 不是普通文件(是链接或者目录?):不读")
    if os.name == "posix" and stat.S_IMODE(st.st_mode) & 0o077:
        return _err(f"{path} 别的账号也能读(权限 {oct(stat.S_IMODE(st.st_mode))}):这个码就是钥匙,不用它。"
                    f"在节点上再跑一次 aac-speech enrol --local")
    try:
        code = parse_local_code(path.read_text())
    except NodeCodeError as e:
        return _err(str(e))
    except (OSError, UnicodeDecodeError) as e:
        return _err(f"读不了 {path}({type(e).__name__})")
    addrs = code["u"]
    if args.address:
        a = loopback_http_url(args.address)
        if a is None:
            return _err("本机节点只收回环地址(http://127.0.0.1:端口)")
        addrs = [a]
    rec = NodeRecord(id=code["c"], name=args.name or "", key=code["k"], addresses=addrs, local=True, seal="auto",
                     enabled=True, created_at=int(time.time() * 1000), client_name=code["n"])
    try:
        caps = asyncio.run(_claim(rec))
    except NodeRejected:
        return _err("节点不认这个码(过期或已作废):在节点上再跑一次 aac-speech enrol --local")
    except Transport:
        return _err(f"连不上 {addrs[0]}:节点没在跑(systemctl --user status aac-speech)")
    except SpeechError as e:
        return _err(f"问节点出错({e.code})")
    svc = caps.get("service") or {}
    if svc.get("id") != code["c"]:
        return _err("连上的不是发这个码的节点(地址对吗?):什么都没存")
    if (caps.get("seal") or {}).get("unsealed") is not True:
        return _err("这个节点不收不封的请求(allow_unsealed 没开):什么都没存")
    rec.name = args.name or str(svc.get("name") or "") or "本机"
    try:
        replaced = book.add(rec)
    except NodeBookError as e:
        return _err(str(e))
    try:
        path.unlink()
        gone = True
    except OSError:
        gone = False
    _say(f"{'换掉了原来的那条,' if replaced else ''}接上了语音节点「{rec.name}」(编号 {rec.id[:8]}):{', '.join(addrs)},本机节点,不封")
    if not gone:
        _say(f"节点码 {path} 删不掉(别的账号的?):节点会在 15 分钟到时自己删掉它")
    lines = _engines_line(caps)
    _say("引擎:" if lines else "引擎:没有(节点上一个引擎都没装上?aac-speech status 看看)")
    for ln in lines:
        _say(ln)
    _say("前门几秒内就会用上它(不用重启);aac speech status 看前门看到的样子")
    return 0


# ---- nodes list / set / remove ----

def cmd_list(_args, book: NodeBook) -> int:
    nodes = book.nodes()
    if book.error:
        return _err("节点名单打不开(主密钥换过?文件坏了?)")
    if not nodes:
        _say("还没有登记语音节点(本机的:在节点上 aac-speech enrol --local,再 aac speech nodes add-local)")
        return 0
    for n in nodes:
        _say(f"{n.name}  {n.id[:8]}  {', '.join(n.addresses)}  {'本机' if n.local else '远程'}  封:{n.seal}"
             f"  {'开着' if n.enabled else '关着'}  登记于 {_fmt_ms(n.created_at)}  在节点上叫 {n.client_name or '-'}")
    return 0


def _yes_no(v: str | None) -> bool | None:
    if v is None:
        return None
    if v.lower() in ("yes", "y", "on", "true", "1"):
        return True
    if v.lower() in ("no", "n", "off", "false", "0"):
        return False
    raise NodeBookError("--enabled 只能是 yes 或 no")


def cmd_set(args, book: NodeBook) -> int:
    try:
        rec = book.set(args.node, enabled=_yes_no(args.enabled), address=args.address, seal=args.seal)
    except NodeBookError as e:
        return _err(str(e))
    _say(f"改好了:「{rec.name}」 {', '.join(rec.addresses)}  封:{rec.seal}  {'开着' if rec.enabled else '关着'}")
    return 0


def cmd_remove(args, book: NodeBook) -> int:
    try:
        rec = book.find(args.node)
    except NodeBookError as e:
        return _err(str(e))
    if not args.yes:
        if not sys.stdin.isatty():
            return _err("不在终端里跑:要去掉就带 --yes")
        ans = input(f"从这台电脑的名单里去掉语音节点「{rec.name}」({rec.id[:8]})?输入 yes 确认:").strip()
        if ans != "yes":
            _say("没有去掉")
            return 1
    try:
        book.remove(rec.id)
    except NodeBookError as e:
        return _err(str(e))
    _say(f"去掉了「{rec.name}」。前门几秒内不再用它。")
    _say("节点那边的名单(clients.json)里还记着这台电脑:aac-speech 还没有 clients revoke,"
         "要彻底断开就在节点上删掉那条记录(或者整个重装节点)")
    return 0


# ---- status ----

def _env_switch() -> tuple[bool, str]:
    dest = Path(os.environ.get("AAC_LINK_DEST") or (Path.home() / "srv" / "aac-link"))
    env = dest / "frontdoor.env"
    try:
        for line in env.read_text().splitlines():
            if line.strip().startswith("AAC_COMPANION_SPEECH="):
                v = line.split("=", 1)[1].strip().lower()
                return v not in ("0", "false", "no", "off"), f"{env}"
        return True, f"{env}(没写,默认开)"
    except OSError:
        v = (os.environ.get("AAC_COMPANION_SPEECH") or "").strip().lower()
        return (v not in ("0", "false", "no", "off")) if v else True, "环境变量" if v else "默认"


async def _look(rec: NodeRecord) -> dict:
    c = SpeechClient(rec)
    out: dict = {}
    try:
        out["health"] = await c.health()
        out["status"] = await c.status()
        out["capabilities"] = await c.capabilities()
    except NodeRejected:
        out["error"] = "rejected"
    except SpeechError as e:
        out["error"] = e.code
    return out


def cmd_status(args, book: NodeBook, data_dir: Path) -> int:
    on, src = _env_switch()
    try:
        state = json.loads((data_dir / "speech" / "state.json").read_text())
    except (OSError, ValueError):
        state = None
    nodes = book.nodes()
    looks = {n.id: asyncio.run(_look(n)) for n in nodes}
    archives = _stub_counts(data_dir)
    if args.json:
        out = {"speech": on, "switchFrom": src, "frontdoor": state, "archives": archives, "nodes": []}
        for n in nodes:
            lk = looks[n.id]
            caps = lk.get("capabilities") or {}
            out["nodes"].append({"id": n.id, "name": n.name, "addresses": n.addresses, "local": n.local, "seal": n.seal,
                                 "enabled": n.enabled, "error": lk.get("error"),
                                 "engines": [{k: e.get(k) for k in ("id", "key", "selfTest", "diskClean", "test", "available", "speed")}
                                             for e in caps.get("asr") or [] if isinstance(e, dict)],
                                 "queue": (lk.get("status") or {}).get("queue"), "paused": (lk.get("status") or {}).get("paused")})
        print(json.dumps(out, ensure_ascii=False, indent=1))
        return 0
    _say(f"语音:{'开' if on else '关(转写一律回 503)'}(按 {src})")
    if book.error:
        _say("节点名单打不开(主密钥换过?文件坏了?):前门当成没有节点")
    if not nodes:
        _say("还没有登记语音节点:在节点上 aac-speech enrol --local,15 分钟内再 aac speech nodes add-local")
    fd_nodes = (state or {}).get("nodes") or {}
    for n in nodes:
        lk = looks[n.id]
        fd = fd_nodes.get(n.id) or {}
        caps = lk.get("capabilities") or {}
        if lk.get("error") == "rejected":
            here = "钥匙不认(要重新登记)"
        elif lk.get("error"):
            here = f"不在(现在连不上:{lk['error']})"
        else:
            paused = (lk.get("status") or {}).get("paused") or {}
            here = "在" + (f"(停着的档:{', '.join(f'{k}={v}' for k, v in paused.items())})" if paused else "")
        _say(f"{n.name}({n.client_name or '-'})  {here}  {', '.join(n.addresses)}  加密:关(本机;S1 之前只有不封的路)"
             f"  {'开着' if n.enabled else '关着(aac speech nodes set … --enabled yes)'}  引擎 {len(caps.get('asr') or [])} 个")
        used = {e.get("key") for e in fd.get("engines") or []}
        prior = PRIOR
        for e in caps.get("asr") or []:
            if not isinstance(e, dict):
                continue
            sp = e.get("speed") or {}
            rtf = sp.get("workRtf") if sp.get("workRtf") is not None else sp.get("rtf")
            dc = {"verified": "测过", "unverified": "没测过", "failed": "没过"}.get(e.get("diskClean"), str(e.get("diskClean")))
            use = "前门在用" if e.get("key") in used else ("占位引擎,不用" if e.get("test") else "前门不用")
            _say(f"  {e.get('key')}  先验 {prior.get(e.get('id'), UNKNOWN_Q):.2f}  不落盘:{dc}  干活时实时率 {rtf if rtf is not None else '-'}"
                 f"  live 在算 {fd.get('liveInflight', 0)}/{fd.get('liveLimit', '-')}  {use}")
            if not e.get("test") and e.get("diskClean") != "verified":
                _say(f"    {UNVERIFIED_HINT}")
        if fd:
            _say(f"  前门看它:{STATE_NAMES.get(fd.get('state'), fd.get('state'))}"
                 f"{'(' + str(fd.get('reason')) + ')' if fd.get('reason') and fd.get('state') != 'available' else ''};"
                 f"上次看到它好好的:{_ago(fd.get('lastOkAt'))}")
        else:
            _say("  前门还没看过它(前门没在跑,或者刚登记)")
    if state:
        c = state.get("counts") or {}
        un = c.get("unavailable") or {}
        un_s = "、".join(f"{k} {v}" for k, v in un.items() if v) or "—"
        _say(f"前门自 {_fmt_ms(state.get('startedAt'))} 起:转写 {c.get('ok', 0)} 段,503 {sum(un.values())} 次({un_s}),"
             f"429 {c.get('busy429', 0)} 次;这份数是 {_ago(state.get('at'))} 写的")
        if state.get("allowTest"):
            _say("注意:前门开着 AAC_COMPANION_SPEECH_TEST(许用占位引擎):只给测试")
    for name, st in archives:
        if isinstance(st, dict):
            _say(f"{name}:占位字清了 {st.get('n', 0)} 句({_fmt_ms(st.get('at'))[:10]})")
        elif st is None:
            _say(f"{name}:占位字还没清(前门下次打开这份归档时清)")
        else:
            _say(f"{name}:占位字清没清读不出来(归档正忙或者打不开;等一下再看)")
    return 0


def _stub_counts(data_dir: Path) -> list[tuple[str, dict | None]]:
    """每个有归档的成员的一次性清占位字的结果(只有数字)。只读:不打开归档(打开会做一次性的升级、要写,
    前门正在写同一份时会等锁),只用只读方式看 meta 里的那一行。"""
    from ..archive import Archive, Archives
    out = []
    try:                                          # 只读名单文件(不用 Registry:它在没有名单时会建一份)
        people = json.loads((data_dir / "people.json").read_text(encoding="utf-8")).get("people") or []
    except (OSError, ValueError, AttributeError):
        return out
    archives = Archives(data_dir)
    for p in people:
        pid, name = str(p.get("id") or ""), str(p.get("name") or "")
        if not pid or not archives.exists(pid):
            continue
        out.append((name, Archive.peek_stub_cleaned(data_dir, pid)))
    return out


# ---- bench ----

def cmd_bench(args, book: NodeBook) -> int:
    nodes = [n for n in book.nodes() if n.enabled]
    if args.node:
        try:
            nodes = [book.find(args.node)]
        except NodeBookError as e:
            return _err(str(e))
    if not nodes:
        return _err("没有登记语音节点")
    if len(nodes) > 1:
        return _err("有好几个节点:说是哪一个(aac speech bench <节点>)")
    rec = nodes[0]

    async def go() -> int:
        c = SpeechClient(rec)
        st = await c.status()
        caps = await c.capabilities()
        engines = [e for e in caps.get("asr") or [] if isinstance(e, dict)]
        if args.engine:
            engines = [e for e in engines if e.get("id") == args.engine or e.get("key") == args.engine]
        else:
            engines = sorted((e for e in engines if not e.get("test")), key=lambda e: PRIOR.get(e.get("id"), UNKNOWN_Q))
        if not engines:
            return _err("节点上没有这个引擎" if args.engine else "节点上没有能量的引擎")
        eng = engines[0]
        if (st.get("paused") or {}).get("bulk"):
            return _err("节点在用电池,bulk 停着,量不了(插上电源再量)")
        r = await c.control({"op": "bench", "kind": "asr", "engine": eng.get("key"), "seconds": args.seconds,
                             "sample": args.sample})
        bid = r.get("bench")
        if not isinstance(bid, str):
            return _err("节点没收下这次量速度")
        _say(f"在量 {eng.get('key')}({args.seconds} 秒,{args.sample})…")
        t0 = time.monotonic()
        while time.monotonic() - t0 < args.seconds * 2 + 120:
            await asyncio.sleep(2)
            b = await c.bench_result(bid)
            if b.get("state") == "done":
                res = b.get("result") or {}
                _say("  " + "  ".join(f"{k} {res.get(k)}" for k in ("engine", "audioSec", "rtf", "xRealtime", "loadS",
                                                                     "peakRssMb", "sample")))
                return 0
            if b.get("state") == "failed":
                return _err(f"没量成({b.get('error')})")
        return _err("等太久了,没量完")

    try:
        return asyncio.run(go())
    except NodeRejected:
        return _err("节点不认这台电脑的钥匙(要重新登记)")
    except SpeechError as e:
        return _err(f"连不上节点({e.code})")


# ---- 入口 ----

def main(argv: list[str], data_dir: Path | None = None) -> int:
    data_dir = Path(data_dir or DATA_DIR)
    ap = argparse.ArgumentParser(prog="aac speech", description="电脑这一头的语音服务(节点名单、状态、量速度)")
    sub = ap.add_subparsers(dest="cmd", required=True)
    pn = sub.add_parser("nodes")
    ns = pn.add_subparsers(dest="ncmd", required=True)
    p = ns.add_parser("add-local")
    p.add_argument("--code-file")
    p.add_argument("--name")
    p.add_argument("--address")
    ns.add_parser("list")
    p = ns.add_parser("set")
    p.add_argument("node")
    p.add_argument("--enabled")
    p.add_argument("--address")
    p.add_argument("--seal", choices=("auto", "off", "on"))
    p = ns.add_parser("remove")
    p.add_argument("node")
    p.add_argument("--yes", action="store_true")
    p = sub.add_parser("status")
    p.add_argument("--json", action="store_true")
    p = sub.add_parser("bench")
    p.add_argument("node", nargs="?")
    p.add_argument("--engine")
    p.add_argument("--seconds", type=int, default=30)
    p.add_argument("--sample", choices=("public", "synthetic"), default="public")
    try:
        args = ap.parse_args(argv)
    except SystemExit as e:
        return int(e.code or 0)
    book = NodeBook(data_dir)
    if args.cmd == "nodes":
        return {"add-local": cmd_add_local, "list": cmd_list, "set": cmd_set, "remove": cmd_remove}[args.ncmd](args, book)
    if args.cmd == "status":
        return cmd_status(args, book, data_dir)
    if args.cmd == "bench":
        return cmd_bench(args, book)
    return 2
