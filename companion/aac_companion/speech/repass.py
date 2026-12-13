"""电脑的归档重转(S5 的一部分;计划 B.6,带 C1–C16 的改法;切法见 prep.py 和 reports/Re-pass padding study.md)。

前门里一个 asyncio 任务。一轮:
1. 读设置(policy.py)。没开、没选引擎 → `off`;`aac speech repass pause` → `paused`。
2. 预算:今天(凌晨 4 点换天)节点给重转算了多少(节点回的 timing.inferMs 加起来)≥ hoursPerDay → `budget`,等明天。
3. 钉住的引擎在哪个能用的节点上(router.repass_target):没有 → `engine_unavailable`(**不换别的引擎**,§G #5);
   节点用电池、这一档停着 → `paused_battery`。最近 1000 段里可疑的超过 5 % → `suspicious_rate`(jet 看过以后
   `aac speech repass resume`)。
4. 成员轮流,一人一轮一条采集(B.6 第 4 步);只用 archives.open_existing(从不替人建归档,C5);被 drop_person 挡住的人跳过。
   每个人里的顺序:今天、昨天的先,再往前一天一天(新的一天先)。文字到电脑超过 24 小时的采集按天开批(C6),
   每天最多新开 bulkDaysPerDay 个(repass.json 里记着)。
5. 一条采集:标 running → 准备(repass_input、cut_items)→ 一小截一小截解码(每次 ≤ 5 分钟的音频,经排队的 "speech" 这个人,
   今天昨天的按 FRESH、别的按 BULK,C8)→ 调音量、切成 ≤ 30 秒 → 作业(≤ 90 秒)交给节点,最多 2 个同时在节点上 →
   sanity 每句查 → write_pc_segments(事务里再查一遍,连同每句真正用了的音频:放宽的、接过来的)。每个作业回来就把节点算的
   毫秒记进预算(后面失败了也算)。解码器和准备好的 PCM 不管怎么结束(做完、出错、被取消)都清零(尽力:能改的缓冲清零,
   改不了的 bytes 副本放掉)。
6. 出错:节点不在、引擎一会儿不能用 → 回到 pending,同一条连着第 2 次起算失败一次(一条把节点弄倒的采集不会一直重来);
   节点停了这一档、音频换了 → 回到 pending(不算失败);引擎出错、结果不对、意外的异常(比如音频坏了)→ 失败一次(1 分钟起
   翻倍,6 次 failed);归档关了、人没了 → 扔掉。

`work_key = sha256(采集, 音频, 上一条采集的音频, 引擎键, CUT_VERSION, 切法的数, spans_hash)` 的前 16 位(C1):做完的同一个
work_key 不再做;手机改了句子(spans_hash 变)会回到 pending 重做。

钩子(server.py 接):`drop_person(pid)`(抹掉归档前、名单上没了这个人时)、`cancel_captures(pid, cids)`(忘掉以后;
归档的 on_forget 叫它)、`kick()`(音频收齐、网页改了设置)。

命令(`aac speech repass redo|retry|revert|resume|align`,在另一个进程里敲):写进 data/speech/commands/,这里一轮拿一次,
做完写 `<编号>.done.json`(只有数)。要解密、要改检索索引的事只在前门里做。

文件(都是 0600,只有数、日期、引擎名、成员编号):data/speech/repass.json(今天的预算、开了几个批、可疑的记录)、
data/speech/repass-status.json(给 aac speech repass status)。日志(aac.speech.repass):事件、编号前 8 位、数、毫秒、
字节、错误代码、异常的类型名。**没有一个字的内容**。
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import random
import time
from pathlib import Path

from aac_speech_proto.messages import BULK as NODE_BULK, FRESH as NODE_FRESH, new_job_id

from ..archive import ArchiveClosed, _write_private, day_key
from ..engine import join_texts
from ..workqueue import BULK, FRESH, Busy as QueueBusy
from . import prep, sanity
from .client import (BadResult, EngineUnavailable, JobFailed, NodeAbsent, NodeBusy, NodeRejected, SealRequired, SpeechClient,
                     SpeechError, TooLarge, Transport, UnknownEngine)
from .policy import Policy

log = logging.getLogger("aac.speech.repass")

QUEUE_PERSON = "speech"          # 排队里的名字(8.6):解码不占任何成员的 8 个位子
INFLIGHT = 2                     # 同时在节点上的作业(一个在算、一个排着,节点不空等)
ROUND_IDLE_S = 60.0
SUSPICIOUS_WINDOW = 1000
SUSPICIOUS_MAX = 0.05
SUSPICIOUS_MIN_N = 100
PAUSE_CHECK_S = 10.0
ABSENT_MAX = 2                   # 同一条采集连着这么多次节点不在、引擎不能用,起算失败一次
COMMAND_OPS = ("redo", "retry", "revert", "resume", "align")


def _why_text(codes: list[str]) -> str:
    """可疑原因的代码和次数,接在日志的「可疑 N」后面:(collapse_short=2,en_runon=1);没有就空。"""
    if not codes:
        return ""
    c: dict[str, int] = {}
    for x in codes:
        c[x] = c.get(x, 0) + 1
    return "(" + ",".join(f"{k}={v}" for k, v in sorted(c.items())) + ")"

class _Stop(Exception):
    """这一条先不做了(节点停了这一档、音频换了):回到 pending,不算失败。code 是代码。"""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


def _now_ms() -> int:
    return int(time.time() * 1000)


class Budget:
    """今天节点给重转算了多少、开了几个批、每个引擎最近 1000 段的可疑记录。data/speech/repass.json。"""

    def __init__(self, path: Path):
        self.path = path
        self.d = {"day": "", "usedMs": 0, "jobs": 0, "items": 0, "batchesOpened": 0, "marked": 0, "suspicious": {}, "why": {}}
        try:
            v = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(v, dict):
                self.d.update({k: v[k] for k in self.d if k in v})
        except (OSError, ValueError):
            pass

    def roll(self, today: str) -> None:
        if self.d["day"] != today:
            self.d.update({"day": today, "usedMs": 0, "jobs": 0, "items": 0, "batchesOpened": 0, "marked": 0})

    def add(self, infer_ms: int, jobs: int, items: int) -> None:
        self.d["usedMs"] += int(infer_ms)
        self.d["jobs"] += jobs
        self.d["items"] += items

    def flag(self, engine: str, flags: list[bool]) -> None:
        s = (self.d["suspicious"].get(engine) or "") + "".join("1" if f else "0" for f in flags)
        self.d["suspicious"][engine] = s[-SUSPICIOUS_WINDOW:]

    def note_why(self, engine: str, codes: list[str]) -> None:
        """可疑的原因(sanity 的代码)按引擎累计,只有代码和次数;resume 不清它,好看出是哪一条卡住的。"""
        w = self.d["why"].setdefault(engine, {})
        for c in codes:
            w[c] = int(w.get(c, 0)) + 1

    def why(self, engine: str) -> dict:
        return dict(self.d["why"].get(engine) or {})

    def share(self, engine: str) -> tuple[float, int]:
        s = self.d["suspicious"].get(engine) or ""
        return (s.count("1") / len(s) if s else 0.0), len(s)

    def reset_suspicious(self, engine: str | None = None) -> None:
        if engine:
            self.d["suspicious"].pop(engine, None)
        else:
            self.d["suspicious"] = {}

    def save(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
            _write_private(self.path, json.dumps(self.d) + "\n")
        except OSError as e:
            log.warning("写 repass.json 失败(%s)", type(e).__name__)


class RepassWorker:
    def __init__(self, archives, registry, queue, speech, data_dir, notes_kick=None, clock=_now_ms):
        self.archives = archives
        self.registry = registry
        self.queue = queue
        self.speech = speech
        self.data_dir = Path(data_dir)
        self.notes_kick = notes_kick
        self.clock = clock
        self.state = "off"
        self.reason: str | None = None
        self.blocked: set[str] = set()
        self.budget = Budget(self.data_dir / "speech" / "repass.json")
        self._task: asyncio.Task | None = None
        self._cap_task: asyncio.Task | None = None
        self._current: tuple[str, str, str | None] | None = None    # (成员, 采集, 接过来的上一条采集)
        self._jobs: dict[str, tuple] = {}        # 作业编号 → (成员, 采集, 接过来的上一条采集, 节点记录)
        self._absent: dict[str, int] = {}        # 采集 → 连着几次节点不在、引擎不能用(ABSENT_MAX)
        self._wake: asyncio.Event | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self._rr = 0
        self._policy_cache: tuple | None = None
        self.started = False

    # ---------------------------------------------------------------- 设置
    def policy(self) -> Policy:
        p = self.data_dir / "speech" / "policy.json"
        try:
            st = p.stat()
            stamp = (st.st_mtime_ns, st.st_size)
        except OSError:
            stamp = None
        if self._policy_cache is None or self._policy_cache[0] != stamp:
            self._policy_cache = (stamp, Policy.load(self.data_dir))
        return self._policy_cache[1]

    def awaits(self, pid: str) -> bool:
        """归档的 lines_between 问:这个人的笔记要不要等重转(开着、选了引擎、管着这个人)。"""
        try:
            pol = self.policy()
        except Exception:  # noqa: BLE001
            return False
        r = pol.repass
        return bool(r["enabled"] and r["engine"] and pol.member_on(pid))

    def today(self) -> str:
        return day_key(self.clock(), None)

    # ---------------------------------------------------------------- 起、停、叫醒
    async def start(self) -> None:
        self._loop = asyncio.get_running_loop()
        self._wake = asyncio.Event()
        self.archives.on_audio = lambda pid, cid: self.kick()
        self.archives.on_forget = self._on_forget
        self.archives.repass_awaits = self.awaits
        try:
            n = await asyncio.to_thread(self._reset_running)
            if n:
                log.info("重转:前门起来,上次在做的 %d 条回到 pending", n)
        except Exception as e:  # noqa: BLE001
            log.warning("重转:起来时理账出错(%s)", type(e).__name__)
        self._task = asyncio.create_task(self._run())
        self.started = True

    def _reset_running(self) -> int:
        n = 0
        self.registry.refresh()
        for pid in list(self.registry.people):
            a = self.archives.open_existing(pid)
            if a is not None:
                n += a.repass_reset_running()
        return n

    async def stop(self) -> None:
        for t in (self._cap_task, self._task):
            if t is not None and not t.done():
                t.cancel()
                try:
                    await t
                except (asyncio.CancelledError, Exception):  # noqa: BLE001
                    pass
        self._task = self._cap_task = None
        self.started = False

    def kick(self) -> None:
        """有新音频、设置改了:马上看一轮。哪个线程里叫都行。"""
        if self._loop is None or self._wake is None:
            return
        try:
            self._loop.call_soon_threadsafe(self._wake.set)
        except RuntimeError:
            pass

    def _on_forget(self, pid: str, cids: list[str]) -> None:
        """归档的忘掉做完了(另一个线程里叫):这几条在做的扔掉。"""
        if self._loop is None:
            return
        try:
            self._loop.call_soon_threadsafe(lambda: asyncio.ensure_future(self.cancel_captures(pid, cids)))
        except RuntimeError:
            pass

    async def drop_person(self, pid: str) -> None:
        """抹掉归档以前、名单上没了这个人:挡住这个人,在做的取消(节点上的作业也取消),准备好的音频扔掉(C5)。"""
        self.blocked.add(pid)
        await self._cancel_where(lambda p, c: p == pid)
        log.info("重转:成员 %s 的活都停了(抹掉或者移走)", pid[:8])

    def unblock(self, pid: str) -> None:
        self.blocked.discard(pid)

    async def cancel_captures(self, pid: str, cids) -> None:
        want = set(cids)
        await self._cancel_where(lambda p, c: p == pid and c in want)

    async def _cancel_where(self, pred) -> None:
        """pred(成员, 采集):在做的采集、或者它接过来音频的上一条采集对上了,就停。"""
        def hit(p, c, pc):
            return pred(p, c) or (pc is not None and pred(p, pc))
        jobs = [(j, rec) for j, (p, c, pc, rec) in list(self._jobs.items()) if hit(p, c, pc)]
        cur = self._current
        if cur is not None and hit(*cur) and self._cap_task is not None and not self._cap_task.done():
            self._cap_task.cancel()
            try:
                await self._cap_task
            except (asyncio.CancelledError, Exception):  # noqa: BLE001
                pass
        for j, rec in jobs:                              # 节点那边也取消(任务的 finally 一般已经取消过了;多一次不要紧)
            await SpeechClient(rec, allow_test=self.speech.router.allow_test).cancel([j])
            self._jobs.pop(j, None)

    # ---------------------------------------------------------------- 进度(网页、命令行)
    def progress(self, pid: str) -> dict:
        """这个人的进度(B.10 加 state、todayBudgetUsedH、speechMsPending)。只有数和日期。在线程里叫。"""
        a = self.archives.open_existing(pid)
        if a is None:
            return {}
        p = a.repass_progress()
        try:
            p["speechMsPending"] = a.pending_speech_ms(self.policy().cut_params())
        except Exception:  # noqa: BLE001
            p["speechMsPending"] = 0
        p["state"] = self.state if self.policy().member_on(pid) else "not_member"
        p["reason"] = self.reason
        p["todayBudgetUsedH"] = round(self.budget.d["usedMs"] / 3_600_000, 2) if self.budget.d["day"] == self.today() else 0.0
        return p

    def pending_ms_all(self) -> int:
        """全家(重转管着的成员)还没转的人声毫秒(网页算"还要几天":每天的小时数是全家共用的)。在线程里叫。"""
        pol = self.policy()
        p = pol.cut_params()
        n = 0
        for pid in list(self.registry.people):
            if not pol.member_on(pid):
                continue
            a = self.archives.open_existing(pid)
            if a is None:
                continue
            try:
                n += a.pending_speech_ms(p)
            except Exception:  # noqa: BLE001
                pass
        return n

    def _write_status(self, pol: Policy) -> None:
        people = {}
        for pid in list(self.registry.people):
            try:
                pr = self.progress(pid)
            except Exception:  # noqa: BLE001
                pr = {}
            if pr:
                people[pid] = pr
        eng = pol.repass.get("engine")
        share, n = self.budget.share(eng) if eng else (0.0, 0)
        d = {"at": self.clock(), "state": self.state, "reason": self.reason, "engine": eng, "enabled": pol.repass["enabled"],
             "budget": {"day": self.budget.d["day"], "usedMs": self.budget.d["usedMs"], "jobs": self.budget.d["jobs"],
                        "items": self.budget.d["items"], "batchesOpened": self.budget.d["batchesOpened"],
                        "hoursPerDay": pol.repass["hoursPerDay"]},
             "suspicious": {"share": round(share, 4), "items": n, "why": self.budget.why(eng) if eng else {}}, "people": people}
        try:
            (self.data_dir / "speech").mkdir(parents=True, exist_ok=True, mode=0o700)
            _write_private(self.data_dir / "speech" / "repass-status.json", json.dumps(d) + "\n")
        except OSError as e:
            log.warning("写 repass-status.json 失败(%s)", type(e).__name__)

    def _set(self, state: str, reason: str | None = None) -> None:
        if state != self.state:
            log.info("重转:%s%s", state, f"({reason})" if reason else "")
        self.state, self.reason = state, reason

    # ---------------------------------------------------------------- 主循环
    async def _run(self) -> None:
        last_status, last_state = 0.0, None
        while True:
            did = False
            pol = None
            try:
                pol = self.policy()
                did = await self.round(pol)
            except asyncio.CancelledError:
                raise
            except Exception as e:  # noqa: BLE001  一轮出错不能让前门停下
                log.warning("重转这一轮出错(%s)", type(e).__name__)
                self._set("error", type(e).__name__)
            every = 30 if did else 300
            if pol is not None and (time.monotonic() - last_status > every or self.state != last_state):
                last_status, last_state = time.monotonic(), self.state
                try:
                    await asyncio.to_thread(self._write_status, pol)
                except Exception:  # noqa: BLE001
                    pass
            if did:
                await asyncio.sleep(0)
                continue
            self._wake.clear()
            try:
                await asyncio.wait_for(self._wake.wait(), ROUND_IDLE_S)
            except asyncio.TimeoutError:
                pass

    async def round(self, pol: Policy) -> bool:
        """做一条采集就回 True;没得做(关着、等着、做完了)回 False。"""
        await self._commands(pol)
        r = pol.repass
        today = self.today()
        self.budget.roll(today)
        if not r["enabled"] or not r["engine"]:
            self._set("off")
            return False
        if r["paused"]:
            self._set("paused")
            return False
        if self.budget.d["usedMs"] >= r["hoursPerDay"] * 3_600_000:
            self._set("budget")
            return False
        share, n = self.budget.share(r["engine"])
        self.speech.router.suspicious_share[r["engine"]] = round(share, 4)
        if n >= SUSPICIOUS_MIN_N and share > SUSPICIOUS_MAX:
            self._set("suspicious_rate", r["engine"])
            return False
        ns, key, _rtf, _mis, why = self.speech.router.repass_target(r["engine"], r["node"], NODE_FRESH)
        if ns is None and why != "paused_battery":
            self._set(why or "engine_unavailable")
            return False
        self.registry.refresh()
        people = [p for p in self.registry.people if p not in self.blocked and pol.member_on(p)]
        if not people:
            self._set("idle")
            return False
        since = None
        if r.get("days"):
            since = day_key(self.clock() - int(r["days"]) * 86_400_000, None)
        paused_seen = False
        for k in range(len(people)):
            pid = people[(self._rr + k) % len(people)]
            arch = await asyncio.to_thread(self.archives.open_existing, pid)
            if arch is None:
                continue
            try:
                cand = await asyncio.to_thread(self._next_for, arch, pol, since)
            except ArchiveClosed:
                continue
            if cand is None:
                continue
            lane = NODE_FRESH if cand["lane"] == "fresh" else NODE_BULK
            ns, key, rtf, mis, why = self.speech.router.repass_target(r["engine"], r["node"], lane)
            if ns is None:
                if why == "paused_battery":
                    paused_seen = True
                    continue
                self._set(why or "engine_unavailable")
                return False
            self._rr = (self._rr + k + 1) % max(1, len(people))
            if pid in self.blocked:                      # 找下一条的时候这个人被抹掉、移走了(drop_person 那时还没东西可停)
                continue
            self._set("running")
            self._current = (pid, cand["cid"], None)
            self._cap_task = asyncio.ensure_future(self._capture(pid, arch, cand, pol, ns, key, rtf, mis, lane))
            try:
                await self._cap_task
            except asyncio.CancelledError:
                if self._task is not None and self._task.cancelling():
                    raise
                log.info("重转:%s 的采集 %s 停了(抹掉、忘掉或者移走)", pid[:8], cand["cid"][:8])
            finally:
                self._current = None
                self._cap_task = None
            return True
        self._set("paused_battery" if paused_seen else "idle")
        return False

    def _next_for(self, arch, pol: Policy, since: str | None) -> dict | None:
        """(线程里)这个人下一条:先理一下开着的批和撤回以后排着要标的日子。"""
        now = self.clock()
        arch.repass_housekeeping(now)
        tz = arch.latest_tz()
        today = day_key(now, tz)
        yesterday = day_key(now - 86_400_000, tz)
        quota = max(0, int(pol.repass["bulkDaysPerDay"]) - self.budget.d["batchesOpened"] - self.budget.d["marked"])
        if quota:
            m = arch.repass_mark_queued_days(quota)
            if m:
                self.budget.d["marked"] += m
                self.budget.save()
        allow = int(pol.repass["bulkDaysPerDay"]) - self.budget.d["batchesOpened"] - self.budget.d["marked"] > 0
        rows = arch.repass_next(now, today, yesterday, limit=1, allow_new_batch=allow, since_day=since)
        if not rows:
            return None
        c = rows[0]
        if c["needsBatch"]:
            r = arch.repass_open_batch(c["day"], now)
            if r["opened"]:
                self.budget.d["batchesOpened"] += 1
                self.budget.save()
        c["lane"] = "fresh" if c["day"] in (today, yesterday) else "bulk"
        return c

    # ---------------------------------------------------------------- 一条采集
    async def _capture(self, pid, arch, cand, pol: Policy, ns, key, rtf, max_item_s, lane) -> None:
        cid = cand["cid"]
        qprio = FRESH if lane == NODE_FRESH else BULK
        t0 = time.monotonic()
        owned: list = []                 # 这条采集准备的解码器、PCM:不管怎么结束(做完、出错、被取消)都在 finally 里清掉
        stat = {"infer": 0, "jobs": 0, "items": 0}
        engine_id = key.split("@")[0]
        try:
            if pid in self.blocked:
                return
            if not await asyncio.to_thread(arch.repass_mark_running, cid, lane):
                return
            params = pol.cut_params()
            inp = await asyncio.to_thread(arch.repass_input, cid, params["carryInGapMs"] if params["carryIn"] else 0)
            if inp is None:
                return
            if not inp.sentences:
                await asyncio.to_thread(arch.repass_mark_skipped, cid, "no_text")
                return
            if not inp.audio_sha256:
                await asyncio.to_thread(arch.repass_mark_pending, cid, "no_audio")
                return
            plan = prep.cut_items(inp, params)
            prev_ref = (inp.prev.cid, inp.prev.audio_sha256) if inp.prev is not None and plan.prev_window else None
            self._current = (pid, cid, prev_ref[0] if prev_ref else None)    # 忘掉上一条采集时这一条也要停(接过来的音频)
            wk = hashlib.sha256(json.dumps([cid, inp.audio_sha256, prev_ref[1] if prev_ref else None,
                                            key, prep.CUT_VERSION, prep.params_hash(params), inp.spans_hash]).encode()).hexdigest()[:16]
            results: list[dict] = []
            suspicious = 0
            flags: list[bool] = []
            whys: list[str] = []
            if plan.items:
                texts = await self._transcribe(pid, arch, inp, plan, ns, key, rtf, max_item_s, lane, qprio, params, owned, stat)
                for i, it in enumerate(plan.items):
                    if i not in texts:
                        continue
                    text = join_texts(texts[i])
                    why = sanity.check(text, it.text, it.ms / 1000)
                    flags.append(why is not None)
                    if why is not None:
                        suspicious += 1
                        whys.append(why)
                        continue
                    results.append({"startMs": it.start_ms, "endMs": it.end_ms, "text": text, "lo": it.lo, "hi": it.hi,
                                    "carry": list(it.carry) if it.carry else None})
            if flags:
                self.budget.flag(engine_id, flags)
            if whys:
                self.budget.note_why(engine_id, whys)
            if pid in self.blocked or pid not in self.registry.people:
                return
            if await asyncio.to_thread(self.archives.open_existing, pid) is not arch:
                return
            wr = await asyncio.to_thread(arch.write_pc_segments, cid, inp.audio_sha256, inp.spans_hash, results,
                                         engine_id, key, ns.rec.id, wk, plan.speech_ms, suspicious, self.clock(), prev_ref)
            self._absent.pop(cid, None)
            log.info("重转 %s/%s:%s,句 %d、段 %d、作业 %d、改 %d、留 %d、扔 %d、可疑 %d%s、跳过 %s、音频 %d ms、节点 %d ms、用时 %d ms",
                     pid[:8], cid[:8], wr["outcome"], len(inp.sentences), stat["items"], stat["jobs"], wr["changed"], wr["kept"],
                     wr["dropped"], suspicious, _why_text(whys), ",".join(f"{k}={v}" for k, v in plan.skipped.items() if v) or "0", plan.speech_ms,
                     stat["infer"], int((time.monotonic() - t0) * 1000))
            if wr["changed"] and self.notes_kick is not None:
                self.notes_kick()
        except asyncio.CancelledError:
            await asyncio.shield(asyncio.to_thread(self._safe, arch.repass_mark_pending, cid, "cancelled"))
            raise
        except ArchiveClosed:
            return
        except (NodeAbsent, EngineUnavailable, NodeBusy, SealRequired, Transport, NodeRejected, _Stop) as e:
            code = getattr(e, "code", type(e).__name__)
            # 节点不在、引擎一会儿不能用:一次不算失败;同一条采集连着第 ABSENT_MAX 次起算失败一次(退避,6 次 failed),
            # 免得一条把节点弄倒(比如内存不够被杀掉)的采集一直重来、挡着别的
            again = isinstance(e, (NodeAbsent, EngineUnavailable, Transport))
            n = self._absent.get(cid, 0) + 1 if again else 0
            if again:
                if len(self._absent) > 1000:
                    self._absent.clear()
                self._absent[cid] = n
            if again and n >= ABSENT_MAX:
                st = await asyncio.to_thread(self._safe, arch.repass_mark_failed, cid, code, self.clock())
                log.info("重转 %s/%s:又一次 %s(连着 %d 次),算失败一次,现在 %s", pid[:8], cid[:8], code, n, st)
            else:
                log.info("重转 %s/%s:先放回去(%s)", pid[:8], cid[:8], code)
                await asyncio.to_thread(self._safe, arch.repass_mark_pending, cid, code)
            if isinstance(e, EngineUnavailable):
                ns.bad_engines[key] = time.monotonic() + 30
            if isinstance(e, NodeRejected):
                ns.set_state("rejected", "node_rejected")
            if isinstance(e, (NodeAbsent, Transport)):
                self.speech.router._failed(ns, code)
        except (JobFailed, BadResult, TooLarge, UnknownEngine) as e:
            code = getattr(e, "code", type(e).__name__)
            st = await asyncio.to_thread(self._safe, arch.repass_mark_failed, cid, code, self.clock())
            log.info("重转 %s/%s:没成(%s),现在 %s", pid[:8], cid[:8], code, st)
        except Exception as e:  # noqa: BLE001  音频坏了(解不开)、别的意外:失败一次(退避,6 次 failed),不留在 running
            st = await asyncio.to_thread(self._safe, arch.repass_mark_failed, cid, type(e).__name__[:40], self.clock())
            log.warning("重转 %s/%s:意外出错(%s),现在 %s", pid[:8], cid[:8], type(e).__name__, st)
        finally:
            self.budget.save()
            for x in owned:
                if isinstance(x, prep.WindowDecoder):
                    x.wipe()                     # 工作线程里还在解的,它解完自己清(prep.WindowDecoder.wipe)
                else:
                    prep.zero(x)

    @staticmethod
    def _safe(fn, *a):
        try:
            return fn(*a)
        except ArchiveClosed:
            return "closed"
        except Exception as e:  # noqa: BLE001
            log.info("重转记账出错(%s)", type(e).__name__)
            return "error"

    async def _q(self, prio: int, fn):
        """经排队(8.6;C8):排满了等一会儿再交,不算失败。"""
        while True:
            try:
                return await self.queue.run(QUEUE_PERSON, prio, fn)
            except QueueBusy as b:
                await asyncio.sleep(min(30, max(1, b.retry_after)))

    async def _transcribe(self, pid, arch, inp, plan, ns, key, rtf, max_item_s, lane, qprio, params, owned: list, stat: dict):
        """解码、调音量、切段、交作业。返回 {第几句: [字, …]}。解码器和准备好的 PCM 一造出来就放进 owned
        (_capture 的 finally 清掉它们,被取消、出错也清);节点算的毫秒每个作业回来就记进预算(stat 里也记一份给日志)。"""
        prev_dec = None

        def open_self():
            if pid in self.blocked:
                raise _Stop("blocked")
            data = arch.audio(inp.cid)
            if data is None or hashlib.sha256(data).hexdigest() != inp.audio_sha256:
                raise _Stop("new_audio")
            d = prep.WindowDecoder(bytearray(data), plan.windows)
            owned.append(d)
            return d

        dec = await self._q(qprio, open_self)
        if plan.prev_window is not None:
            def open_prev():
                data = arch.audio(inp.prev.cid)
                if data is None or hashlib.sha256(data).hexdigest() != inp.prev.audio_sha256:
                    raise _Stop("prev_audio")
                d = prep.WindowDecoder(bytearray(data), [plan.prev_window])
                owned.append(d)
                return d
            prev_dec = await self._q(qprio, open_prev)
            while not prev_dec.done:
                await self._q(qprio, lambda: prev_dec.step(prep.DECODE_STEP_MS))
        texts: dict[int, list] = {}
        index = {id(it): i for i, it in enumerate(plan.items)}
        parts = prep.parts_of(plan.items)
        for pi, part in enumerate(parts):
            part_end = max(it.hi for it in part)
            while not dec.done and dec.pos * 1000 // prep.RATE < part_end:
                await self._q(qprio, lambda: dec.step(prep.DECODE_STEP_MS, until_ms=part_end))

            def build(part=part):
                out = []
                for it in part:
                    pcm = bytearray()
                    owned.append(pcm)
                    if it.carry and prev_dec is not None:
                        pcm += prev_dec.pcm(*it.carry)
                    if it.hi > it.lo:
                        pcm += dec.pcm(it.lo, it.hi)
                    if len(pcm) < prep.MIN_ITEM_MS * prep.BYTES_PER_MS:
                        prep.zero(pcm)
                        continue
                    pcm2, _gain = prep.normalize(pcm, params["levelDbfs"], params["maxGainDb"])
                    owned.append(pcm2)
                    pcs = prep.pieces_of(index[id(it)], pcm2, max_item_s)
                    owned.extend(p.pcm for p in pcs)
                    out += pcs
                return out
            pieces = await self._q(qprio, build)
            if pi + 1 < len(parts):                      # 下一份要的最早的地方以前的窗口都清掉(C9)
                dec.drop_before(min(it.lo for it in parts[pi + 1]))
            stat["items"] += len(pieces)
            got = await self._run_jobs(pid, inp.cid, pieces, ns, key, rtf, lane, stat,
                                       inp.prev.cid if inp.prev is not None and plan.prev_window else None)
            for (i, k), t in sorted(got.items()):
                texts.setdefault(i, []).append(t)
        return texts

    async def _run_jobs(self, pid, cid, pieces, ns, key, rtf, lane, stat: dict, prev_cid: str | None = None):
        """把这些段打成作业交给节点,最多 INFLIGHT 个同时在节点上;节点停了这一档就都撤回来(B1)。
        每个作业回来马上把节点算的毫秒记进今天的预算(后面的作业失败了,前面算的也算数)。"""
        jobs = prep.pack_jobs(pieces)
        got: dict[tuple, str] = {}
        client = SpeechClient(ns.rec, allow_test=self.speech.router.allow_test)
        sem = asyncio.Semaphore(INFLIGHT)

        async def one(job):
            async with sem:
                if (ns.paused or {}).get(lane):
                    raise _Stop("paused_battery")
                if pid in self.blocked:
                    raise _Stop("blocked")
                jid = new_job_id()
                self._jobs[jid] = (pid, cid, prev_cid, ns.rec)

                def accepted(job=job):
                    for p in job:
                        prep.zero(p.pcm)
                try:
                    r = await client.run_job(key, [bytes(p.pcm) for p in job], {"lang": "auto"}, lane, rtf or 1.0,
                                             job_id=jid, on_accepted=accepted)
                finally:
                    self._jobs.pop(jid, None)
                    for p in job:
                        prep.zero(p.pcm)
                self.budget.add(r["inferMs"], 1, len(job))
                stat["infer"] += r["inferMs"]
                stat["jobs"] += 1
                for n, p in enumerate(job):
                    got[(p.item, p.k)] = r["items"][n]["text"]

        tasks = [asyncio.ensure_future(one(j)) for j in jobs]
        try:
            pending = set(tasks)
            while pending:
                done, pending = await asyncio.wait(pending, timeout=PAUSE_CHECK_S, return_when=asyncio.FIRST_EXCEPTION)
                for t in done:
                    if t.exception() is not None:
                        raise t.exception()
                if pending and (ns.paused or {}).get(lane):
                    raise _Stop("paused_battery")
        finally:
            for t in tasks:
                if not t.done():
                    t.cancel()
            for t in tasks:
                try:
                    await t
                except (asyncio.CancelledError, Exception):  # noqa: BLE001
                    pass
            for p in pieces:
                prep.zero(p.pcm)
        return got

    # ---------------------------------------------------------------- 命令(aac speech repass …)
    def _cmd_dir(self) -> Path:
        return self.data_dir / "speech" / "commands"

    async def _commands(self, pol: Policy) -> None:
        d = self._cmd_dir()
        try:
            files = sorted(f for f in d.glob("*.json") if not f.name.endswith(".done.json"))
        except OSError:
            return
        for f in files:
            try:
                cmd = json.loads(f.read_text(encoding="utf-8"))
                cid = str(cmd.get("id") or f.stem)[:40]
                op = cmd.get("op")
                res = await self._command(op, cmd.get("args") or {}, pol) if op in COMMAND_OPS else {"error": "unknown_op"}
            except Exception as e:  # noqa: BLE001
                cid, res = f.stem[:40], {"error": type(e).__name__}
            try:
                _write_private(d / f"{cid}.done.json", json.dumps({"id": cid, "result": res, "at": self.clock()}) + "\n")
                f.unlink()
            except OSError:
                pass

    async def _command(self, op: str, args: dict, pol: Policy) -> dict:
        self.registry.refresh()
        people = [p for p in self.registry.people if args.get("member") in (None, p)]
        out: dict = {"op": op, "people": {}}
        if op == "resume":
            self.budget.reset_suspicious(args.get("engine"))
            self.budget.save()
            return {"op": op, "ok": True}
        for pid in people:
            a = await asyncio.to_thread(self.archives.open_existing, pid)
            if a is None:
                continue
            if op == "retry":
                n = await asyncio.to_thread(a.repass_retry)
            elif op == "redo":
                since = day_key(self.clock() - int(args["days"]) * 86_400_000, None) if args.get("days") else None
                n = await asyncio.to_thread(a.repass_redo, args.get("engine"), since)
            elif op == "revert":
                if not args.get("engine"):
                    return {"error": "engine"}
                cur = self._current
                await self.cancel_captures(pid, [cur[1]] if cur and cur[0] == pid else [])
                n = await asyncio.to_thread(a.repass_revert, args["engine"], self.clock())
            elif op == "align":
                n = await self._align(pid, a, int(args.get("sample") or 20))
            else:
                n = None
            out["people"][pid] = n
        self.kick()
        log.info("重转命令 %s 做完", op)
        return out

    async def _align(self, pid, arch, sample: int) -> dict:
        """C11:随便挑几条有音频的采集,看手机句子里面和外面的音量差,在 −2…+2 秒、每 50 毫秒挪一下,哪个偏移差最大。
        只有偏移和比值。"""
        cids = await asyncio.to_thread(lambda: [r[0] for r in arch.db.execute(
            "SELECT capture_id FROM asr_state WHERE audio_sha256 IS NOT NULL").fetchall()])
        random.shuffle(cids)
        best = []
        for cid in cids[: max(1, min(100, sample))]:
            inp = await asyncio.to_thread(arch.repass_input, cid, 0)
            if inp is None or not inp.sentences or not inp.audio_sha256:
                continue

            def go(inp=inp):
                data = arch.audio(inp.cid)
                if data is None:
                    return None
                d = prep.decode_all(bytearray(data), [(0, max(inp.duration_ms, 1) + 5000)])
                try:
                    return prep.align_offset(d.bufs[0], [(s.start_ms, s.end_ms) for s in inp.sentences])
                finally:
                    d.wipe()
            r = await self._q(BULK, go)
            if r is not None:
                best.append(r)
        if not best:
            return {"captures": 0}
        offs = sorted(b[0] for b in best)
        ratios = sorted(b[1] for b in best)
        return {"captures": len(best), "medianOffsetMs": offs[len(offs) // 2], "offsetsMs": offs,
                "medianContrast": round(ratios[len(ratios) // 2], 2)}
