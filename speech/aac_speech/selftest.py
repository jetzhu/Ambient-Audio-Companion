"""自测和金丝雀(docs/speech-service-design.md 6.3、14):"不落盘"是测出来的,不是说出来的。

`aac-speech selftest`:在临时目录里起一个一次性的节点(同样的引擎和工作进程),每个引擎转一段公开样本或合成的声音。
`aac-speech selftest --canary`:另外
  1. 每个作业的内容帧里放一句不可能自然出现的话(金丝雀),音频里埋一段固定的字节;
  2. 占位引擎用 `echo` 把金丝雀当成"字"回出来,让它走完整条结果的路;真引擎转出来的字也记下来当成要找的东西;
  3. 跑完作业、取消一个作业、**作业算到一半时 kill -9 工作进程**、**再 kill -9 整个服务**、然后重新起来再跑一个;
  4. 在一次性节点的整个目录(数据目录、运行目录、日志、它自己的临时目录)里搜金丝雀(UTF-8、UTF-16、base64 三种样子)、
     埋的那段字节、真引擎转出来的字:**一处都不许有**。搜三次:
     - 普通的作业做完、还没杀任何进程的时候(工作进程的 TMPDIR 这时还在);
     - kill -9 整个服务、工作进程都退了以后、重新起来**之前**(重起会清空 TMPDIR,复审:原来只在重起以后搜,
       工作进程临时目录里留下的东西已经被清掉,永远搜不到);
     - 最后停掉以后。
     系统临时目录只看这次新出现的文件的**名字**里有没有金丝雀,不读内容(那里有这个账号别的程序的文件)。
过了的引擎在 `data/selftest.json` 里记成 `diskClean: verified`(只有数字和引擎键),capabilities 里照着报。
"""
from __future__ import annotations

import asyncio
import base64
import json
import os
import secrets
import tempfile
import time
import wave
from pathlib import Path

from aac_speech_proto.messages import BYTES_PER_SEC

from .clients import now_ms, write_private
from .localclient import LocalClient
from .tempnode import TempNode

STUB_NAME = "selftest-stub"
# 要显卡的引擎在一次性节点里装不上的这两种原因,默认记成"没查"(notChecked),不算没装上(复审):
# - no_gpu:这台机器没有那块卡(节点照样跑别的引擎,设计如此);
# - vram_short:升级时常驻的那个节点还开着、占着同一个模型的显存,一次性节点看到的剩余显存只有一半。
# 带 --require-gpu 才算没装上。没查的引擎 selftest.json 里原来的记录不动(diskClean 照旧),报告里 diskClean 是 not_checked。
GPU_REASONS = ("no_gpu", "vram_short")


def _sample_pcm(raw: dict, base_dir: Path) -> bytes:
    from .server import synthetic_pcm
    p = (raw.get("service") or {}).get("bench_sample")
    if p:
        pp = Path(os.path.expanduser(str(p)))
        pp = pp if pp.is_absolute() else Path(base_dir) / pp
        try:
            with wave.open(str(pp), "rb") as wf:
                if wf.getframerate() == 16000 and wf.getnchannels() == 1 and wf.getsampwidth() == 2:
                    return wf.readframes(wf.getnframes())
        except (OSError, wave.Error):
            pass
    return synthetic_pcm(6.0)


def needles(phrase: str, extra: list[str], marker: bytes) -> list[bytes]:
    """要找的东西:金丝雀的 UTF-8、UTF-16(两种字节序)、base64(三种对齐);埋的字节;真引擎出的字。"""
    out = [phrase.encode("utf-8"), phrase.encode("utf-16-le"), phrase.encode("utf-16-be"), marker]
    raw = phrase.encode()
    for pad in range(3):
        b = base64.b64encode(b"\0" * pad + raw)
        # 去掉受对齐影响的头尾那一组(4 个字符),剩下的是这种对齐下一定会出现的那一截
        core = b[(4 if pad else 0): -4]
        if len(core) >= 8:
            out.append(core)
    for t in extra:
        t = t.strip()
        if len(t) >= 12:
            out.append(t.encode("utf-8"))
    return out


def scan(paths: list[Path], since: float, needles_: list[bytes], max_bytes: int = 64 << 20) -> list[str]:
    """在这些目录里搜;给的是目录时只看 since 之后改过的文件。回找到的地方(只有路径和是第几个,不回内容)。"""
    hits = []
    seen = set()
    for root in paths:
        if not root.exists():
            continue
        files = [root] if root.is_file() else [p for p in root.rglob("*") if p.is_file()]
        for f in files:
            try:
                st = f.stat()
                if f in seen or st.st_size > max_bytes or (root.is_dir() and st.st_mtime < since - 1):
                    continue
                seen.add(f)
                data = f.read_bytes()
            except OSError:
                continue
            for i, n in enumerate(needles_):
                if n and n in data:
                    hits.append(f"{f}#{i}")
    return hits


async def _wait_state(c: LocalClient, pred, timeout: float = 60) -> dict:
    t0 = time.monotonic()
    while time.monotonic() - t0 < timeout:
        s = (await c.status()).data
        if pred(s):
            return s
        await asyncio.sleep(0.2)
    raise TimeoutError("状态没有等到")


def _worker_pid(status: dict, family: str, role: str = "main") -> int | None:
    for w in status.get("workers", []):
        if w["family"] == family and w["role"] == role and w["state"] == "ready":
            return w["pid"]
    return None


def _kill9(pid: int) -> None:
    import signal
    os.kill(pid, getattr(signal, "SIGKILL", signal.SIGTERM))


def _items_for(engine: dict, item_bytes: int, max_items: int) -> int:
    """真引擎的 kill -9 那一步要多少段:按干活时量的实时率,够它算 2 秒以上,至少 6 段(不超过一个作业放得下的)。"""
    sp = engine.get("speed") or {}
    rtf = sp.get("workRtf") or sp.get("rtf") or 0.05
    per_item = item_bytes / BYTES_PER_SEC * max(rtf, 0.001)
    return min(max_items, max(6, int(2.0 / per_item) + 1))


async def _run(node: TempNode, canary: bool, phrase: str, marker: bytes, sample: bytes, report: dict,
               started: float, mid_hits: list[str]) -> list[str]:
    texts: list[str] = []
    async with LocalClient(node.url, key=node.key) as c:
        assert (await c.health()).status == 200
        caps = (await c.capabilities()).data
        engines = [e for e in caps["asr"] if not e["test"]]
        stub = next((e for e in caps["asr"] if e["id"] == STUB_NAME), None)
        # 因为显卡没装上的(这台没有那块卡、显存不够):记下来,run() 里按 require_gpu 决定算不算没装上
        for row in (await c.status()).data.get("engines", []):
            if not row.get("ok") and row.get("reason") in GPU_REASONS:
                report["notChecked"][row["id"]] = {"key": row.get("key"), "reason": row["reason"]}
        content = {"lang": "auto", "context": {"hotwords": [phrase]}}
        half = (len(sample) // 4) * 2
        marked = sample[:half] + marker + sample[half + len(marker):]
        for e in engines:
            _, r = await c.submit(e["key"], [marked], priority="live", content=content, wait=60)
            ok = r.status == 200 and r.data.get("state") == "done" and r.data["result"]["items"][0]["error"] is None
            report["engines"][e["key"]] = {"name": e["id"], "selfTest": "ok" if ok else "failed"}
            if ok:
                texts.append(r.data["result"]["items"][0]["text"])
        if not canary:
            return texts
        checks = report["checks"]
        # ① 占位引擎把金丝雀当成字回出来:证明它真的走完了结果的路;同时让它把金丝雀打印到标准输出、标准错误
        #    (13.2:引擎自己打印的要丢掉;作业还要成,说明没写进回话的管道)
        _, r = await c.submit(stub["key"], [marked], content={**content, "stub": {"echo": True, "print": True}}, wait=30)
        checks["echo"] = r.status == 200 and r.data["result"]["items"][0]["text"] == phrase
        # ② 取消一个算着的作业
        jid, r = await c.submit(stub["key"], [marked] * 3, content={**content, "stub": {"delayMs": 1500}}, wait=0.5)
        rc = await c.control({"op": "cancel", "jobs": [jid]})
        checks["cancel"] = rc.status == 200 and rc.data.get("cancelled") == 1
        await _wait_state(c, lambda s: not any(w["busy"] for w in s["workers"]), 60)
        # 普通的作业做完了、还没杀任何进程:工作进程的 TMPDIR 还在,搜一遍
        mid_hits.extend(scan([node.workdir], started, needles(phrase, texts, marker)))
        # ③ 作业算到一半 kill -9 工作进程(占位引擎的,和每个真引擎的)
        caps = (await c.capabilities()).data              # 这时已经有干活时量的实时率了
        max_items = max(1, caps["limits"]["maxJobBytes"] // max(1, len(marked)))
        for e in [stub] + engines:
            fam_key, fam = e["key"], e["family"]
            e = next((x for x in caps["asr"] if x["key"] == fam_key), e)
            extra = {"stub": {"delayMs": 3000}} if fam_key == stub["key"] else {}
            n = 2 if fam_key == stub["key"] else _items_for(e, len(marked), max_items)
            st = await _wait_state(c, lambda s: _worker_pid(s, fam) is not None
                                   and not any(w["busy"] for w in s["workers"]), 120)
            pid = _worker_pid(st, fam)
            jid, r = await c.submit(fam_key, [marked] * n, content={**content, **extra}, wait=0)
            killed = False
            t0 = time.monotonic()
            while time.monotonic() - t0 < 60:
                d = (await c.job(jid, wait=0)).data
                if d.get("state") == "queued":
                    await asyncio.sleep(0.02)
                    continue
                if d.get("state") == "running" and d.get("itemsDone", 0) < d.get("items", n):
                    _kill9(pid)          # 算到一半:还有没算完的段
                    killed = True
                break                    # 别的(已经做完了)不再等,这一项记成没过
            r = await c.job(jid, wait=30)
            checks[f"workerKill:{fam}"] = killed and r.data.get("state") == "failed" \
                and r.data.get("error") == "engine_error"
            if killed:
                await _wait_state(c, lambda s: (_worker_pid(s, fam) or pid) != pid, 120)
        # ④ 作业在算的时候 kill -9 整个服务
        e0 = engines[0]["key"] if engines else stub["key"]
        await c.submit(e0, [marked] * 4, content=content, wait=0.5)
        await c.submit(stub["key"], [marked] * 2, content={**content, "stub": {"delayMs": 3000}}, wait=0.1)
        st = (await c.status()).data
    worker_pids = [w["pid"] for w in st.get("workers", []) if w.get("pid")]
    node.kill9()
    # 管事的进程没了,工作进程读到管道的头就自己退出
    t0 = time.monotonic()
    while time.monotonic() - t0 < 60 and any(_alive(p) for p in worker_pids):
        await asyncio.sleep(0.2)
    report["checks"]["orphanWorkers"] = sum(1 for p in worker_pids if _alive(p))
    # 重起之前搜:重起会清空工作进程的 TMPDIR,kill -9 之后留下的东西只有这时候看得到
    mid_hits.extend(scan([node.workdir], started, needles(phrase, texts, marker)))
    node.start()
    async with LocalClient(node.url, key=node.key) as c:
        caps = (await c.capabilities()).data
        e0 = next((e["key"] for e in caps["asr"] if not e["test"]), None) or stub["key"]
        _, r = await c.submit(e0, [marked], content=content, wait=60)
        report["checks"]["afterRestart"] = r.status == 200
        if r.status == 200:
            texts.append(r.data["result"]["items"][0]["text"])
    return texts


def _alive(pid: int) -> bool:
    if os.name == "nt":
        return _alive_windows(pid)
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    if os.path.exists(f"/proc/{pid}/stat"):
        try:
            return Path(f"/proc/{pid}/stat").read_text().split()[2] != "Z"
        except (OSError, IndexError):
            return False
    return True


def _alive_windows(pid: int) -> bool:
    """Windows 上 os.kill(pid, 0) 不是探活(0 是 CTRL_C_EVENT):用 OpenProcess + GetExitCodeProcess。"""
    import ctypes
    PROCESS_QUERY_LIMITED_INFORMATION, STILL_ACTIVE = 0x1000, 259
    k32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
    h = k32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not h:
        return False
    try:
        code = ctypes.c_ulong()
        if not k32.GetExitCodeProcess(h, ctypes.byref(code)):
            return False
        return code.value == STILL_ACTIVE
    finally:
        k32.CloseHandle(h)


def scan_names(root: Path, since: float, phrase: str, limit: int = 20000) -> list[str]:
    """系统临时目录:只看这次新出现、新改过的文件的名字,不读内容(里面有这个账号别的程序的文件)。"""
    keys = [w for w in phrase.split() if len(w) >= 8] or [phrase]
    hits = []
    n = 0
    for dirpath, dirnames, filenames in os.walk(root, onerror=lambda e: None):
        for name in filenames + dirnames:
            n += 1
            if n > limit:
                return hits
            if not any(k in name for k in keys):
                continue
            p = Path(dirpath) / name
            try:
                if p.lstat().st_mtime >= since - 1:
                    hits.append(str(p))
            except OSError:
                pass
    return hits


def run(raw: dict, base_dir: Path, data_dir: Path | None, canary: bool, keep_dir: bool = False,
        stub_decode: dict | None = None, require_gpu: bool = False) -> dict:
    """跑一遍;回只有数字和引擎键的报告。canary 跑完且 data_dir 给了时,把结果写进 data_dir/selftest.json。
    stub_decode:给占位引擎的故障注入(只给测试用,比如 `{"leakTmp": True}` 反过来验金丝雀)。
    require_gpu:要显卡的引擎因为没卡、显存不够没装上,也算没装上(默认只记成 notChecked)。"""
    raw = json.loads(json.dumps(raw))
    asr = raw.setdefault("engines", {}).setdefault("asr", {})
    asr[STUB_NAME] = {"adapter": "stub", "worker": "selftest-stub"}
    if stub_decode:
        asr[STUB_NAME]["decode"] = dict(stub_decode)
    phrase = "AACCANARY " + secrets.token_hex(6) + " 金丝雀不许落盘 " + secrets.token_hex(4)
    marker = b"AACSPEECHMARK" + secrets.token_bytes(8) + b"MARK"
    marker += b"\0" * (len(marker) % 2)
    sample = _sample_pcm(raw, base_dir)
    started = time.time()
    node = TempNode(raw, base_dir)
    report: dict = {"engines": {}, "checks": {}, "notChecked": {}, "at": now_ms(), "canary": canary}
    texts: list[str] = []
    mid_hits: list[str] = []
    try:
        node.start()
        texts = asyncio.run(_run(node, canary, phrase, marker, sample, report, started, mid_hits))
    finally:
        node.stop()
    if canary:
        hits = mid_hits + scan([node.workdir], started, needles(phrase, texts, marker))
        hits += scan_names(Path(tempfile.gettempdir()), started, phrase)
        report["canaryHits"] = len(hits)
        report["hitPlaces"] = sorted({h.rsplit("#", 1)[0].replace(str(node.workdir), "<workdir>") for h in hits})
        ok_checks = all(v is True for k, v in report["checks"].items() if k != "orphanWorkers") \
            and report["checks"].get("orphanWorkers", 0) == 0
        for key, e in report["engines"].items():
            e["diskClean"] = "verified" if (e["selfTest"] == "ok" and not hits and ok_checks) else "failed"
    report["audioSec"] = round(len(sample) / BYTES_PER_SEC, 2)
    # 配了而没装上的引擎(模型坏了、库装不上):节点照样起得来,capabilities 里就没有它,上面那一圈根本轮不到它。
    # 这种也算没过,不然 install.sh 会把一个一个引擎都没有的版本当成好的换上去。
    want = sorted(n for n, e in asr.items() if n != STUB_NAME and e.get("adapter") != "stub")
    got = {e["name"] for e in report["engines"].values() if e["selfTest"] == "ok"}
    skipped = set() if require_gpu else set(report["notChecked"])
    report["missingEngines"] = [n for n in want if n not in got and n not in skipped]
    for n, rec in report["notChecked"].items():
        rec["diskClean"] = "not_checked"
    ok = not report["missingEngines"] and all(e["selfTest"] == "ok" for e in report["engines"].values())
    if canary:
        ok = ok and report.get("canaryHits") == 0 and report["checks"].get("orphanWorkers", 0) == 0 \
            and all(v is True for k, v in report["checks"].items() if k != "orphanWorkers")
    report["ok"] = ok
    if not keep_dir:
        node.cleanup()
    else:
        report["workdir"] = str(node.workdir)
    if data_dir is not None:
        old = {}
        try:
            old = json.loads((Path(data_dir) / "selftest.json").read_text())
        except (OSError, ValueError):
            pass
        engines = dict(old.get("engines") or {})
        for key, e in report["engines"].items():
            rec = {"selfTest": e["selfTest"], "at": report["at"]}
            if canary:
                rec["diskClean"] = e["diskClean"]
            elif (engines.get(key) or {}).get("diskClean"):
                rec["diskClean"] = engines[key]["diskClean"]
            engines[key] = rec
        write_private(Path(data_dir) / "selftest.json", json.dumps({"engines": engines}, indent=1))
    return report
