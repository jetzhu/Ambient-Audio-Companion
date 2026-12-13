"""`aac speech …`(docs/speech-service-design.md 4.2、12.4、13.1;S4 只有本机节点)。只在这台电脑上敲,没有走网络的管理接口。

    aac speech nodes add-local [--code-file 文件] [--name 名字] [--address http://127.0.0.1:端口]
    aac speech nodes list
    aac speech nodes set <节点> [--enabled yes|no] [--address http://127.0.0.1:端口] [--seal auto|off]
    aac speech nodes remove <节点> [--yes]
    aac speech status [--json]
    aac speech bench [<节点>] [--engine 引擎] [--seconds N] [--sample public|synthetic]
    aac speech engines [--json]                                  目录里的引擎,每个节点上的样子(实时率、能不能用)
    aac speech policy show [--json]
    aac speech policy set <项>=<值> …                             repass.engine=fireredasr2-aed-int8 repass.enabled=true …
    aac speech admins list|add <成员>|remove <成员>              能在网页上改语音设置的成员
    aac speech repass status [--json]                            进度(前门写的 repass-status.json)
    aac speech repass estimate [--pad 毫秒] [--days N]           照切法估每天要交多少小时的人声(只读时间列)
    aac speech repass pause|resume
    aac speech repass retry | redo [--engine 引擎] [--days N] | revert --engine 引擎 [--yes] | align [--member 成员] [--sample N]

这些命令在自己的进程里跑:改的是 data/speech-nodes.sealed、data/speech/policy.json(前门按修改时间重读),要问节点的自己去问。
要解密、要改归档的(repass retry/redo/revert/align)写进 data/speech/commands/,前门里的重转工作一轮拿一次,做完写
`<编号>.done.json`;命令等最多 --wait 秒把结果印出来(前门没在跑就一直放着,下次起来做)。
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
from .quality import UNKNOWN_Q, prior_q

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
        for e in caps.get("asr") or []:
            if not isinstance(e, dict):
                continue
            sp = e.get("speed") or {}
            rtf = sp.get("workRtf") if sp.get("workRtf") is not None else sp.get("rtf")
            dc = {"verified": "测过", "unverified": "没测过", "failed": "没过"}.get(e.get("diskClean"), str(e.get("diskClean")))
            use = "前门在用" if e.get("key") in used else ("占位引擎,不用" if e.get("test") else "前门不用")
            _say(f"  {e.get('key')}  先验 {prior_q(e.get('id'), UNKNOWN_Q):.2f}  不落盘:{dc}  干活时实时率 {rtf if rtf is not None else '-'}"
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
            engines = sorted((e for e in engines if not e.get("test")), key=lambda e: prior_q(e.get("id"), UNKNOWN_Q))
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


# ---- engines ----

def cmd_engines(args, book: NodeBook) -> int:
    from aac_speech_proto import catalog as cat_mod
    try:
        cat = cat_mod.load()
    except Exception as e:  # noqa: BLE001
        cat = None
        _say(f"引擎目录读不了({type(e).__name__})")

    async def go():
        out = []
        for n in book.nodes():
            c = SpeechClient(n)
            try:
                rep = await c.get_json("/v1/engines")
                out.append((n, rep, None))
            except SpeechError as e:
                out.append((n, None, e.code))
        return out
    looks = asyncio.run(go())
    if args.json:
        print(json.dumps({"catalogUpdated": cat.updated if cat else None,
                          "nodes": [{"id": n.id, "name": n.name, "error": err, "engines": (rep or {}).get("engines")}
                                    for n, rep, err in looks]}, ensure_ascii=False, indent=1))
        return 0
    for n, rep, err in looks:
        if err:
            _say(f"{n.name}:连不上({err})")
            continue
        _say(f"{n.name}:")
        for r in (rep or {}).get("engines") or []:
            if not isinstance(r, dict):
                continue
            rtf = r.get("rtf") if isinstance(r.get("rtf"), dict) else {}
            ce = (cat.get(r.get("id")) or {}).get("convError") if cat else None
            ce_v = ce.get("value") if isinstance(ce, dict) else None
            _say(f"  {r.get('id')}  {r.get('state')}{'(' + str(r.get('reason')) + ')' if r.get('reason') else ''}"
                 f"  实时率 {rtf.get('value', '-')}({rtf.get('source', '-')})  对话错误率 {ce_v if ce_v is not None else '-'} %"
                 f"  {'有 live 工作进程' if r.get('liveWorker') else '没有 live 工作进程'}")
    return 0


# ---- policy / admins ----

def _parse_value(v: str):
    low = v.strip().lower()
    if low in ("true", "yes", "on"):
        return True
    if low in ("false", "no", "off"):
        return False
    if low in ("null", "none", ""):
        return None
    try:
        return int(v)
    except ValueError:
        pass
    try:
        return float(v)
    except ValueError:
        pass
    if "," in v:
        return [x.strip() for x in v.split(",") if x.strip()]
    return v


def cmd_policy(args, data_dir: Path) -> int:
    from .policy import CHECKS, Policy, PolicyError
    if args.pcmd == "show":
        p = Policy.load(data_dir)
        d = p.to_json()
        if args.json:
            print(json.dumps(d, ensure_ascii=False, indent=1))
            return 0
        r = d["repass"]
        _say(f"重转:{'开' if r['enabled'] else '关'},引擎 {r['engine'] or '没选'},节点 {r['node'] or '任何(本机的先)'},"
             f"每天 {r['hoursPerDay']} 小时,每天最多新开 {r['bulkDaysPerDay']} 天的旧日子{',暂停着' if r['paused'] else ''}")
        _say(f"  切法:前 {p.pad_before()} / 后 {p.pad_after()} 毫秒,封顶 {r['padCap']},合并 {r['merge']},"
             f"跨切片接上 {'开' if r['carryIn'] else '关'}(间隙 < {r['carryInGapMs']} 毫秒,最长 {r['carryInMaxMs'] or '不限'}),"
             f"音量调到 {r['levelDbfs']} dBFS(最多 +{r['maxGainDb']} dB)")
        _say(f"  成员 {r['members'] if r['members'] == 'all' else ', '.join(m[:8] for m in r['members'])},"
             f"天数 {r['days'] or '不限'};上次改:{_fmt_ms(r['setAt'])} {r['setBy'] or ''}")
        _say(f"实时:{d['live']['engine']};管理员 {len(d['admins'])} 个")
        return 0
    changes = []
    for kv in args.items:
        if "=" not in kv:
            return _err(f"要写成 项=值:{kv}")
        k, v = kv.split("=", 1)
        sect, _, key = k.partition(".")
        if sect == "repass" and key in CHECKS and key not in ("setAt", "setBy"):
            changes.append((sect, key, _parse_value(v)))
        elif sect == "live" and key == "engine":
            changes.append((sect, key, v.strip()))
        else:
            return _err(f"不认得 {k}(能改 repass.<项>、live.engine)")

    def fn(p):
        for sect, key, v in changes:
            if sect == "repass":
                if key == "members" and isinstance(v, str) and v != "all":
                    v = [v]
                p.repass[key] = v
            else:
                p.live[key] = v
        return p
    try:
        Policy.update(data_dir, fn, by="cli")
    except PolicyError as e:
        return _err(f"不对:{e}")
    _say("存好了(前门下一轮就用)")
    return 0


def _people(data_dir: Path) -> list[dict]:
    try:
        return [p for p in json.loads((data_dir / "people.json").read_text(encoding="utf-8")).get("people") or []
                if isinstance(p, dict)]
    except (OSError, ValueError, AttributeError):
        return []


def _find_member(data_dir: Path, q: str) -> dict | None:
    ps = _people(data_dir)
    hit = [p for p in ps if p.get("id") == q or p.get("name") == q]
    hit = hit or [p for p in ps if str(p.get("id") or "").startswith(q)]
    return hit[0] if len(hit) == 1 else None


def cmd_admins(args, data_dir: Path) -> int:
    from .policy import Policy
    if args.acmd == "list":
        p = Policy.load(data_dir)
        names = {p_.get("id"): p_.get("name") for p_ in _people(data_dir)}
        if not p.admins:
            _say("没有设管理员(只有一个成员时网页上就是他;两个以上要在这里设)")
        for a in p.admins:
            _say(f"  {names.get(a, '(名单上没有了)')}  {a[:8]}")
        return 0
    m = _find_member(data_dir, args.member)
    if m is None:
        return _err("没有这个成员(或者有好几个对得上)")

    def fn(p):
        if args.acmd == "add" and m["id"] not in p.admins:
            p.admins.append(m["id"])
        if args.acmd == "remove":
            p.admins = [a for a in p.admins if a != m["id"]]
        return p
    Policy.update(data_dir, fn, by="cli")
    _say("存好了")
    return 0


# ---- repass ----

def _send_command(data_dir: Path, op: str, args_: dict, wait_s: float) -> dict | None:
    from ..archive import _write_private
    d = data_dir / "speech" / "commands"
    d.mkdir(parents=True, exist_ok=True, mode=0o700)
    cid = f"{int(time.time() * 1000)}-{os.urandom(3).hex()}"
    _write_private(d / f"{cid}.json", json.dumps({"id": cid, "op": op, "args": args_}) + "\n")
    done = d / f"{cid}.done.json"
    t0 = time.monotonic()
    while time.monotonic() - t0 < wait_s:
        if done.exists():
            try:
                r = json.loads(done.read_text(encoding="utf-8"))
                done.unlink()
                return r.get("result")
            except (OSError, ValueError):
                pass
        time.sleep(0.5)
    return None


def cmd_repass(args, data_dir: Path) -> int:
    from .policy import Policy
    if args.rcmd in ("pause", "resume"):
        def fn(p):
            p.repass["paused"] = args.rcmd == "pause"
            return p
        Policy.update(data_dir, fn, by="cli")
        if args.rcmd == "resume":                 # 可疑太多停下来的也一起放开(jet 看过了)
            _send_command(data_dir, "resume", {}, 0)
        _say("暂停了" if args.rcmd == "pause" else "接着做")
        return 0
    if args.rcmd == "status":
        try:
            st = json.loads((data_dir / "speech" / "repass-status.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return _err("前门还没写过重转的状态(没在跑,或者语音关着)")
        if args.json:
            print(json.dumps(st, ensure_ascii=False, indent=1))
            return 0
        b = st.get("budget") or {}
        _say(f"重转:{st.get('state')}{'(' + str(st.get('reason')) + ')' if st.get('reason') else ''},引擎 {st.get('engine') or '没选'};"
             f"今天 {b.get('day')} 用了 {round((b.get('usedMs') or 0) / 3_600_000, 2)}/{b.get('hoursPerDay')} 小时,"
             f"作业 {b.get('jobs', 0)} 个、段 {b.get('items', 0)} 个,新开了 {b.get('batchesOpened', 0)} 天;"
             f"可疑 {round(100 * (st.get('suspicious') or {}).get('share', 0), 1)} %(最近 {(st.get('suspicious') or {}).get('items', 0)} 段"
             f"{';原因 ' + ','.join(f'{k}={v}' for k, v in sorted(((st.get('suspicious') or {}).get('why') or {}).items())) if ((st.get('suspicious') or {}).get('why')) else ''});"
             f"这份是 {_ago(st.get('at'))} 写的")
        names = {p.get("id"): p.get("name") for p in _people(data_dir)}
        for pid, pr in (st.get("people") or {}).items():
            c, d = pr.get("captures") or {}, pr.get("days") or {}
            _say(f"  {names.get(pid, pid[:8])}:采集 做完 {c.get('done', 0)}、等着 {c.get('pending', 0)}、在做 {c.get('running', 0)}、"
                 f"没成 {c.get('failed', 0)}、跳过 {c.get('skipped', 0)}、等音频 {c.get('waitingAudio', 0)};"
                 f"天 做完 {d.get('done', 0)}、做了一部分 {d.get('partial', 0)}、没做 {d.get('pending', 0)};"
                 f"人声 做完 {round((pr.get('speechMsDone') or 0) / 3_600_000, 2)} 小时、还有 {round((pr.get('speechMsPending') or 0) / 3_600_000, 2)};"
                 f"改了 {pr.get('changed', 0)} 句、留着手机的 {pr.get('kept', 0)}、可疑 {pr.get('suspicious', 0)};"
                 f"最新做完 {pr.get('newestDoneDay') or '-'}、最早没做 {pr.get('oldestPendingDay') or '-'}")
        return 0
    if args.rcmd == "estimate":
        return cmd_estimate(args, data_dir)
    if args.rcmd == "revert" and not args.engine:
        return _err("要说撤回哪个引擎写的(--engine)")
    if args.rcmd == "revert" and not args.yes:
        return _err(f"会把 {args.engine} 写的电脑转写都撤回(有上一份的放回上一份)。确定的话加 --yes")
    a = {}
    if getattr(args, "engine", None):
        a["engine"] = args.engine
    if getattr(args, "days", None):
        a["days"] = args.days
    if getattr(args, "member", None):
        m = _find_member(data_dir, args.member)
        if m is None:
            return _err("没有这个成员")
        a["member"] = m["id"]
    if getattr(args, "sample", None):
        a["sample"] = args.sample
    r = _send_command(data_dir, args.rcmd, a, args.wait)
    if r is None:
        _say("交给前门了(它没在 --wait 秒里做完;前门没在跑的话下次起来做)")
        return 0
    _say(json.dumps(r, ensure_ascii=False))
    return 0 if not (isinstance(r, dict) and r.get("error")) else 1


def cmd_estimate(args, data_dir: Path) -> int:
    """只读打开每个人的归档(明文的时间列),照现在的切法估每天要交多少小时。不解密,不写。"""
    import sqlite3

    from ..archive import Archives, speech_load_days
    from .policy import Policy
    pol = Policy.load(data_dir)
    p = pol.cut_params()
    if args.pad is not None:
        p["padBeforeMs"] = p["padAfterMs"] = int(args.pad)
    archives = Archives(data_dir)
    now = int(time.time() * 1000)
    since = now - args.days * 86_400_000
    days: dict = {}
    for person in _people(data_dir):
        pid = str(person.get("id") or "")
        if not pid or not archives.exists(pid):
            continue
        path = archives.data_dir / "people" / pid / "records.sqlite"
        if not path.exists():
            continue
        db = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
        try:
            for d, v in speech_load_days(db, since, now, p).items():
                t = days.setdefault(d, {"recordedMs": 0, "speechMs": 0, "unionMs": 0})
                for k in t:
                    t[k] += v[k]
        finally:
            db.close()
    rtf = None
    try:
        from aac_speech_proto import catalog as cat_mod
        e = cat_mod.load().get(pol.repass["engine"] or "") if pol.repass["engine"] else None
        r = (e or {}).get("rtfRef") if isinstance(e, dict) else None
        rtf = r.get("value") if isinstance(r, dict) else (r if isinstance(r, (int, float)) else None)
    except Exception:  # noqa: BLE001
        pass
    H = 3_600_000
    _say(f"切法:前 {p['padBeforeMs']} / 后 {p['padAfterMs']} 毫秒,封顶 {p['padCap']},跨切片接上 {'开' if p['carryIn'] else '关'}")
    tot = {"recordedMs": 0, "speechMs": 0}
    for d in sorted(days):
        v = days[d]
        tot["recordedMs"] += v["recordedMs"]
        tot["speechMs"] += v["speechMs"]
        node_h = f",节点约 {v['speechMs'] / H * rtf:.1f} 小时(实时率 {rtf})" if rtf else ""
        _say(f"  {d}:录了 {v['recordedMs'] / H:.2f} 小时,要交 {v['speechMs'] / H:.2f} 小时(合起来 {v['unionMs'] / H:.2f}){node_h}")
    if days:
        _say(f"合计:录了 {tot['recordedMs'] / H:.2f} 小时,要交 {tot['speechMs'] / H:.2f} 小时")
    else:
        _say("这些天没有录音")
    return 0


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
    p = sub.add_parser("engines")
    p.add_argument("--json", action="store_true")
    pp = sub.add_parser("policy")
    ps = pp.add_subparsers(dest="pcmd", required=True)
    p = ps.add_parser("show")
    p.add_argument("--json", action="store_true")
    p = ps.add_parser("set")
    p.add_argument("items", nargs="+")
    pa = sub.add_parser("admins")
    pas = pa.add_subparsers(dest="acmd", required=True)
    pas.add_parser("list")
    for c in ("add", "remove"):
        pas.add_parser(c).add_argument("member")
    pr = sub.add_parser("repass")
    prs = pr.add_subparsers(dest="rcmd", required=True)
    p = prs.add_parser("status")
    p.add_argument("--json", action="store_true")
    p = prs.add_parser("estimate")
    p.add_argument("--pad", type=int)
    p.add_argument("--days", type=int, default=7)
    prs.add_parser("pause")
    prs.add_parser("resume")
    for c in ("retry", "redo", "revert", "align"):
        p = prs.add_parser(c)
        p.add_argument("--wait", type=float, default=30.0)
        if c in ("redo", "revert"):
            p.add_argument("--engine")
        if c == "redo":
            p.add_argument("--days", type=int)
        if c == "revert":
            p.add_argument("--yes", action="store_true")
        if c == "align":
            p.add_argument("--member")
            p.add_argument("--sample", type=int, default=20)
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
    if args.cmd == "engines":
        return cmd_engines(args, book)
    if args.cmd == "policy":
        return cmd_policy(args, data_dir)
    if args.cmd == "admins":
        return cmd_admins(args, data_dir)
    if args.cmd == "repass":
        return cmd_repass(args, data_dir)
    return 2
