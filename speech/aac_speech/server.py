"""管事的进程:接口、认人、队列和三档、派活、看着工作进程(docs/speech-service-design.md 5、7.1、8.6、8.7)。

这一版只有不封的路(6.7,第 20 节复 3):
- 只听回环(config.py 挡着);每个请求(除 /health)要 bearer token;
- 内容走帧(aac_speech_proto.frames),请求头 `X-AAC-Seal: none`;不封的请求只收本机登记(`local: true`)的电脑的、
  而且 `allow_unsealed = true`,否则 403 unsealed_not_allowed;
- 封着的请求、握手:501 sealing_unavailable(S1 加上以后,这里换成真的加密器,别的不动)。

探活、能力、状态由这个进程直接答,从不等推理:推理在工作进程里。
日志只有编号、数量、用时、引擎名、错误代码(log.py)。内容(音频、字、热词)只在内存里,有结局就丢。

启动的顺序:先占端口(占不上就马上失败,不先把模型装两遍),再起工作进程,最后才开始收请求。
运行目录(工作进程的 TMPDIR 在它下面)必须是自己的、只有自己能进、不是链接;没有 `$XDG_RUNTIME_DIR` 时
用 `tempfile.mkdtemp`(名字随机、0700),不用猜得到的名字。
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import math
import os
import socket
import stat
import sys
import time
import wave
from dataclasses import dataclass, field
from pathlib import Path

from aiohttp import web

from aac_speech_proto import PROTO
from aac_speech_proto import frames as fr
from aac_speech_proto.messages import (BULK, BYTES_PER_SEC, CANCELLED, DONE, EXPIRED, FAILED, FINAL_STATES, FRESH, LIVE,
                                       PRIORITIES, QUEUED, RUNNING, ERRORS, HeadError, check_asr_head, check_content,
                                       engine_key, error_body, is_job_id, job_bytes, new_job_id, split_engine_key)

from . import __version__, guard, hw, log
from .clients import ClientStore, instance_id, now_ms, write_private
from .config import Config
from .jobs import Busy, Job, JobTable
from .models import load_lock, load_stamps, model_dir_for, quick_check
from .workers import READY, Restarter, WorkerDied, WorkerHandle, remove_tree

BENCH_CLIENT = "__node__"     # 节点自己起的作业(量速度)记在这个名下;它不是任何一台电脑
BENCHES_KEPT = 8              # 量完的结果留几个给 /v1/bench/<id> 查
STRANDED_AFTER = 2            # 工作进程连着几次起不来,就让它的引擎排着的作业别再等(engine_error)


class RuntimeDirError(RuntimeError):
    pass


def check_private_dir(p: Path) -> None:
    """运行目录:必须是目录、不是链接、是自己的;别人能进的权限收回成 0700。不对就不启动。"""
    if os.name != "posix":
        return
    st = os.lstat(p)
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        raise RuntimeDirError("运行目录不是目录(或者是链接)")
    if st.st_uid != os.getuid():
        raise RuntimeDirError("运行目录不是这个账号的")
    if stat.S_IMODE(st.st_mode) & 0o077:
        os.chmod(p, 0o700)


def err(code: str, detail: str = "", headers: dict | None = None) -> web.Response:
    return web.json_response(error_body(code, detail), status=ERRORS.get(code, 400), headers=headers)


@dataclass
class EngineState:
    name: str
    cfg: object
    key: str = ""
    family: str = ""
    ok: bool = False
    reason: str | None = None
    info: dict = field(default_factory=dict)
    load_ms: int = 0
    rtf: float | None = None             # 干活时量出来的实时率(滑动平均)
    rtf_audio_s: float = 0.0
    last_used: float = 0.0
    hold_until: float = 0.0
    speed: dict | None = None            # 最近一次 bench 的结果
    disk_clean: str = "unverified"


class Service:
    def __init__(self, cfg: Config, power_probe=None):
        self.cfg = cfg
        self.lim = cfg.limits
        self.clients = ClientStore(cfg.data_dir)
        self.jobs = JobTable(self.lim.max_inflight, self.lim.max_live, self.lim.queue_mb << 20, self.lim.tombstones_max)
        self.engines: dict[str, EngineState] = {}
        self.by_key: dict[str, EngineState] = {}
        self.workers: list[WorkerHandle] = []
        self.restarter = Restarter(self._worker_ready, self._worker_start_failed)
        self.power_probe = power_probe or hw.on_battery
        self._battery = False
        self._battery_at = 0.0
        self._kick = asyncio.Event()
        self._tasks: list[asyncio.Task] = []
        self._inflight: set[asyncio.Task] = set()
        self._last_live_end = 0.0
        self.started = time.monotonic()
        self.iid = ""
        self.hardware: dict = {}
        self.guard: dict = {}
        self.benches: dict[str, dict] = {}
        self.runner: web.AppRunner | None = None
        self.port: int = 0
        self.auth_failures = 0
        self.max_job_bytes = self.lim.max_job_mb << 20
        self._sock: socket.socket | None = None
        self._rt_parent: Path | None = None       # $XDG_RUNTIME_DIR/aac-speech:停的时候空了就删

    # ================= 启动、停 =================
    def _runtime_dir(self) -> Path:
        """建好、核过的运行目录。设置里写了就用写的;否则 $XDG_RUNTIME_DIR/aac-speech/<进程号>(内存盘);
        都没有时 mkdtemp(名字随机、0700;系统临时目录可能在盘上,记一行警告)。"""
        import tempfile
        if self.cfg.service.runtime_dir:
            rt = self.cfg.service.runtime_dir
            rt.mkdir(mode=0o700, parents=True, exist_ok=True)
            check_private_dir(rt)
            return rt
        xdg = os.environ.get("XDG_RUNTIME_DIR")
        if xdg and Path(xdg).is_dir():
            parent = Path(xdg) / "aac-speech"
            parent.mkdir(mode=0o700, exist_ok=True)
            check_private_dir(parent)
            self._rt_parent = parent
            rt = parent / str(os.getpid())
            rt.mkdir(mode=0o700, exist_ok=True)
            check_private_dir(rt)
            return rt
        log.warn("runtime_dir_not_in_memory")
        return Path(tempfile.mkdtemp(prefix="aac-speech-"))

    def _bind(self) -> socket.socket:
        """先占端口:占不上马上失败(EADDRINUSE),不先起工作进程。POSIX 上开 SO_REUSEADDR 只是让 TIME_WAIT 不挡
        (Linux 上有别人在听时照样占不上);Windows 上用 SO_EXCLUSIVEADDRUSE,不让别人抢。"""
        host, port = self.cfg.service.host, self.cfg.service.port
        s = socket.socket(socket.AF_INET6 if ":" in host else socket.AF_INET, socket.SOCK_STREAM)
        try:
            if os.name == "posix":
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            elif hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
                s.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)  # type: ignore[attr-defined]
            s.bind((host, port))
            s.setblocking(False)
        except OSError:
            s.close()
            raise
        return s

    def _engine_specs(self) -> dict[str, list[dict]]:
        """算每个引擎的引擎键(5.8),并按工作进程分组。模型文件启动时只对大小(和 models verify 时记下的修改时间)。
        模型目录按这一版自己的清单找(`models/<名字>/<散列前 12 位>/`,没有就用写的那个目录)。"""
        lock = {}
        try:
            lock = load_lock(self.cfg.service.models_lock)
        except (OSError, ValueError, KeyError):
            lock = {}
        stamps = load_stamps(self.cfg.data_dir)
        groups: dict[str, list[dict]] = {}
        for name, e in self.cfg.engines.items():
            st = EngineState(name=name, cfg=e, family=e.worker)
            self.engines[name] = st
            model_dir = e.model
            if e.is_stub:
                sha = "none"
            else:
                m = lock.get(e.lock or name)
                if m is None:
                    st.reason = "not_in_models_lock"
                    continue
                model_dir = model_dir_for(m, e.model)  # type: ignore[arg-type]
                try:
                    stamp = stamps.get(str(model_dir.resolve()))
                except OSError:
                    stamp = None
                bad = quick_check(m, model_dir, stamp if isinstance(stamp, dict) else None)
                if bad:
                    st.reason = bad
                    continue
                sha = m.main_sha256
            st.key = engine_key(name, sha, e.precision, e.decode)
            groups.setdefault(e.worker, []).append({
                "name": name, "adapter": e.adapter, "model": str(model_dir) if model_dir else None, "device": e.device,
                "precision": e.precision, "threads": e.threads, "decode": e.decode})
        return groups

    def _load_records(self) -> None:
        """自测(selftest.json)和量速度(bench/)的结果:只有数字,进 capabilities。"""
        try:
            st = json.loads((self.cfg.data_dir / "selftest.json").read_text())
        except (OSError, ValueError):
            st = {}
        for e in self.engines.values():
            rec = (st.get("engines") or {}).get(e.key) or {}
            e.disk_clean = "verified" if rec.get("diskClean") == "verified" else "unverified"
            try:
                e.speed = json.loads((self.cfg.data_dir / "bench" / f"{e.name}.json").read_text())
                if e.speed.get("engine") != e.key:
                    e.speed = None
            except (OSError, ValueError):
                e.speed = None

    async def start(self) -> None:
        """起不来时抛出;调的一方要 stop()(serve 里有 finally),把起了一半的工作进程、运行目录收拾掉。"""
        asyncio.get_running_loop().set_exception_handler(log.loop_exception_handler)
        self.guard = guard.harden_process()
        guard.no_outbound()
        self._sock = self._bind()
        self.port = self._sock.getsockname()[1]
        self.cfg.data_dir.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(self.cfg.data_dir, 0o700)
        except OSError:
            pass
        self.iid = instance_id(self.cfg.data_dir)
        self.hardware = hw.hardware()
        self.clients.prune()
        if self.cfg.service.engine_output == "keep":
            log.warn("ENGINE_OUTPUT_KEPT_MAY_CONTAIN_CONTENT")
        groups = self._engine_specs()
        self._load_records()
        rt = self._runtime_dir()
        self.runtime_dir = rt
        live = self.lim.live_worker == "on" or (self.lim.live_worker == "auto" and not self.hardware.get("gpus"))
        for fam, specs in groups.items():
            roles = ["main"] + (["live"] if live else [])
            for role in roles:
                w = WorkerHandle(fam, role, self.cfg.worker_python(fam), specs, rt, self.lim.threads,
                                 self.cfg.service.engine_output)
                w.on_death = self._worker_died
                self.workers.append(w)
        await asyncio.gather(*(self._first_start(w) for w in self.workers))
        app = self.make_app()
        self.runner = web.AppRunner(app, access_log=None, handle_signals=False)
        await self.runner.setup()
        site = web.SockSite(self.runner, self._sock)
        await site.start()
        self._tasks = [asyncio.create_task(self._scheduler()), asyncio.create_task(self._housekeeping())]
        log.event("start", version=__version__, port=self.port, workers=len(self.workers),
                  engines=sum(1 for e in self.engines.values() if e.ok), noDump=self.guard.get("noDump"))

    async def _first_start(self, w: WorkerHandle) -> None:
        try:
            await w.start()
        except WorkerDied:
            log.warn("worker_start_failed", worker=w.label)
            w.start_failures += 1
            self.restarter.schedule(w)
            return
        self._worker_ready(w)

    def _worker_ready(self, w: WorkerHandle) -> None:
        for name, r in w.report.items():
            st = self.engines.get(name)
            if st is None:
                continue
            if r.get("ok"):
                st.ok = True
                st.reason = None
                st.info = r.get("info") or {}
                st.load_ms = max(st.load_ms, int(r.get("loadMs") or 0))
                self.by_key[st.key] = st
            elif w.role == "main":
                st.ok = False
                st.reason = r.get("reason") or "selftest_failed"
                self.by_key.pop(st.key, None)
        self._fail_stranded()
        self._kick.set()

    def _worker_died(self, w: WorkerHandle) -> None:
        self.restarter.schedule(w)
        self._kick.set()

    def _worker_start_failed(self, w: WorkerHandle) -> None:
        self._fail_stranded()
        self._kick.set()

    def _stranded(self, job: Job) -> bool:
        """这个作业的引擎还有没有指望:装不上了(main 报失败),或者能做它的工作进程都连着起不来。"""
        st = self.engines.get(job.engine_name)
        if st is None or not st.ok:
            return True
        roles = ("main", "live") if job.priority == LIVE else ("main",)
        ws = [w for w in self.workers if w.role in roles and any(sp["name"] == st.name for sp in w.specs)]
        return not ws or all(w.state != READY and w.start_failures >= STRANDED_AFTER for w in ws)

    def _fail_stranded(self) -> None:
        """没有指望的、还没交出去的作业,马上回 engine_error,不让电脑干等到过期(它好退到别的引擎)。"""
        for job in list(self.jobs.active()):
            if job.in_flight == 0 and self._stranded(job):
                self._fail(job, FAILED, "engine_error")

    async def stop(self) -> None:
        self.restarter.close()
        for t in self._tasks:
            t.cancel()
        for t in list(self._inflight):
            t.cancel()
        for job in list(self.jobs.jobs.values()):
            self.jobs.finish(job, CANCELLED, "cancelled")
        if self.runner:
            await self.runner.cleanup()
        if self._sock is not None:                      # 占了端口、还没开始收请求就出错的
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None
        await asyncio.gather(*(w.stop() for w in self.workers), return_exceptions=True)
        if not self.cfg.service.runtime_dir and hasattr(self, "runtime_dir"):
            remove_tree(self.runtime_dir)
            if self._rt_parent is not None:
                try:
                    self._rt_parent.rmdir()              # $XDG_RUNTIME_DIR/aac-speech:空了就删
                except OSError:
                    pass
        log.event("stop")

    # ================= 派活 =================
    def on_battery(self) -> bool:
        now = time.monotonic()
        if now - self._battery_at > 15:
            try:
                self._battery = bool(self.power_probe())
            except Exception:
                self._battery = False
            self._battery_at = now
        return self._battery

    def paused(self) -> dict:
        """哪一档现在不接活、为什么(5.4 的 `paused`,路由器只看这个)。"""
        p = {}
        if self.on_battery():
            if not self.lim.fresh_on_battery:
                p[FRESH] = "battery"
            if not self.lim.bulk_on_battery:
                p[BULK] = "battery"
        return p

    def _live_active(self) -> bool:
        """有人在等:有能做的 live 作业,或者 live 刚做完不久。引擎不在了的 live 作业不算(不让它挡住别的)。"""
        for j in self.jobs.active():
            st = self.engines.get(j.engine_name)
            if j.priority == LIVE and st is not None and self.engine_available(st, LIVE):
                return True
        return time.monotonic() - self._last_live_end < self.lim.live_quiet_s

    def engine_available(self, st: EngineState, priority: str | None = None) -> bool:
        """fresh、bulk 要 main 工作进程在;live 有 main 或者 live 工作进程在就行(main 在重起时 live 照做,8.6)。"""
        roles = ("main", "live") if priority == LIVE else ("main",)
        return st.ok and any(w.state == READY and st.name in w.engine_names() for w in self.workers if w.role in roles)

    async def _scheduler(self) -> None:
        while True:
            try:
                await asyncio.wait_for(self._kick.wait(), 0.5)
            except asyncio.TimeoutError:
                pass
            self._kick.clear()
            try:
                self._dispatch_round()
            except Exception as e:                 # 派活出错不能让整个服务停下
                log.warn("scheduler_error", exc=e)

    def _dispatch_round(self) -> None:
        paused = self.paused()
        live_busy = self._live_active()
        for w in self.workers:
            if w.state != READY or w.busy:
                continue
            if w.role == "live":
                pris: tuple[str, ...] = (LIVE,)
            else:
                pris = (LIVE,) + tuple(p for p in (FRESH, BULK) if p not in paused and not live_busy)
            keys = {self.engines[n].key for n in w.engine_names() if n in self.engines}
            pick = self.jobs.next_batch(keys, pris, self.lim.batch_items)
            if pick is None:
                continue
            job, batch = pick
            w.busy = True
            job.in_flight = len(batch)
            job.next_item += len(batch)
            if job.state == QUEUED:
                job.state = RUNNING
                job.started = time.monotonic()
                job.touch()
            t = asyncio.create_task(self._run_batch(w, job, batch))
            self._inflight.add(t)
            t.add_done_callback(self._inflight.discard)

    def _timeout_for(self, st: EngineState, audio_s: float, loaded: bool) -> float:
        """一批的时限(8.7):30 秒 + 4 ×(人声秒数 × 实时率);这个工作进程里还没装载的,另加装载的时间。"""
        rtf = st.rtf if st.rtf is not None else st.cfg.rtf_estimate  # type: ignore[attr-defined]
        t = self.lim.timeout_base_s + self.lim.timeout_factor * audio_s * max(rtf, 0.01)
        return t if loaded else t + max(10.0, st.load_ms / 1000 * 2)

    async def _run_batch(self, w: WorkerHandle, job: Job, batch: list[dict]) -> None:
        """交一批给工作进程。不管出了什么事,这个作业都要有个结局,工作进程都要放回去(复审:原来只接
        时限和工作进程死了两种,别的错让作业一直"在算",占着位子、音频和热词一直在内存里)。"""
        st = self.engines[job.engine_name]
        payload = bytearray(sum(it["bytes"] for it in batch))
        try:
            await self._run_batch_inner(w, job, st, batch, payload)
        except asyncio.CancelledError:
            raise
        except Exception as e:                      # 编不成管道消息、结果装不下一帧……:只记类型名
            log.warn("batch_error", job=job.id, worker=w.label, exc=e)
            self._fail(job, FAILED, "engine_error")
        finally:
            payload[:] = bytes(len(payload))
            w.busy = False
            st.last_used = time.monotonic()
            if job.priority == LIVE:
                self._last_live_end = time.monotonic()
            self._kick.set()

    async def _run_batch_inner(self, w: WorkerHandle, job: Job, st: EngineState, batch: list[dict],
                               payload: bytearray) -> None:
        if job.state in FINAL_STATES:                  # 还没交出去就被取消了
            return
        off = 0
        for it in batch:
            payload[off:off + it["bytes"]] = job.audio[it["off"]:it["off"] + it["bytes"]]
            off += it["bytes"]
        opts = {"lang": job.content.get("lang", "auto"), "context": job.content.get("context") or {}}
        if st.cfg.is_stub and isinstance(job.content.get("stub"), dict):  # type: ignore[attr-defined]
            opts["stub"] = job.content["stub"]
        head = {"op": "asr", "engine": st.name, "items": [{"n": it["n"], "bytes": it["bytes"]} for it in batch], "opts": opts}
        audio_s = len(payload) / BYTES_PER_SEC
        timeout = self._timeout_for(st, audio_s, bool(w.loaded.get(st.name)))
        st.last_used = time.monotonic()
        try:
            rep = await w.call(head, payload, timeout=timeout)
        except asyncio.TimeoutError:
            log.warn("batch_timeout", job=job.id, worker=w.label, timeoutS=round(timeout, 1))
            w.begin_kill()                             # 推理打断不了,只能杀掉;先记成 killing,不再派活给它
            self._fail(job, FAILED, "timeout")
            return
        except WorkerDied:
            self._fail(job, FAILED, "engine_error")
            return
        finally:
            payload[:] = bytes(len(payload))
        if job.state in FINAL_STATES:                  # 算的时候被取消了:结果不要
            return
        if rep.get("error"):
            log.warn("batch_error", job=job.id, worker=w.label, error=rep.get("error"), reason=rep.get("reason"))
            self._fail(job, FAILED, "engine_error")
            return
        w.loaded[st.name] = True
        infer_ms = int(rep.get("inferMs") or 0)
        job.infer_ms += infer_ms
        if rep.get("loadMs"):
            st.load_ms = max(st.load_ms, int(rep["loadMs"]))
        if audio_s >= 1.0 and infer_ms > 0:
            r = infer_ms / 1000 / audio_s
            st.rtf = r if st.rtf is None else 0.8 * st.rtf + 0.2 * r
            st.rtf_audio_s += audio_s
        for item in rep.get("items") or []:
            job.results[item.get("n")] = item
        job.in_flight = 0
        if len(job.results) >= len(job.items):
            self._complete(job, st)
        else:
            job.touch()

    def _fail(self, job: Job, state: str, error: str) -> None:
        if job.state in FINAL_STATES:
            return
        self.jobs.finish(job, state, error)
        log.warn("job_failed", job=job.id, error=error)

    def _complete(self, job: Job, st: EngineState) -> None:
        items = []
        for it in job.items:
            r = job.results.get(it["n"]) or {}
            d = {"n": it["n"], "text": r.get("text", ""), "lang": r.get("lang"), "segments": r.get("segments") or [],
                 "nbest": r.get("nbest"), "speaker": r.get("speaker"), "error": r.get("error")}
            if r.get("stub"):
                d["stub"] = True
            items.append(d)
        queued_ms = int(((job.started or job.created) - job.created) * 1000)
        audio_ms = sum(it["ms"] for it in job.items)
        result = {"engine": job.engine, "device": st.cfg.device, "items": items,  # type: ignore[attr-defined]
                  "timing": {"queuedMs": queued_ms, "inferMs": job.infer_ms, "audioMs": audio_ms, "cryptoMs": 0}}
        if st.cfg.test:  # type: ignore[attr-defined]
            result["test"] = True
        w = fr.FrameWriter(fr.UNSEALED, job_bytes(job.id), fr.DIR_N2C)
        job.result_bytes = w.frame(fr.RESULT, json.dumps(result, ensure_ascii=False).encode(), last=True)
        job.results = {}
        self.jobs.finish(job, DONE)
        log.event("job_done", job=job.id, engine=job.engine, items=len(items), audioMs=audio_ms, inferMs=job.infer_ms)
        if job.internal:
            self._bench_done(job)

    # ================= 例行的事 =================
    async def _housekeeping(self) -> None:
        tick = 0
        while True:
            await asyncio.sleep(1.0)
            tick += 1
            try:
                for job in self.jobs.expire(time.monotonic(), self.lim.result_ttl_s, self.lim.queued_ttl_s):
                    log.event("job_expired", job=job.id)
                if tick % 10 == 0:
                    for cid in self.clients.prune():
                        log.event("enrol_expired", client=cid[:8])
                    await self._idle_unload()
            except Exception as e:
                log.warn("housekeeping_error", exc=e)

    async def _idle_unload(self) -> None:
        if self.lim.idle_unload_s <= 0:
            return
        now = time.monotonic()
        for st in self.engines.values():
            if not st.ok or now < st.hold_until or now - st.last_used < self.lim.idle_unload_s or st.last_used == 0:
                continue
            for w in self.workers:
                if w.state == READY and not w.busy and w.loaded.get(st.name):
                    try:
                        await w.call({"op": "unload", "engine": st.name}, timeout=30)
                        w.loaded[st.name] = False
                        log.event("engine_unloaded", engine=st.key, worker=w.label)
                    except (WorkerDied, asyncio.TimeoutError):
                        pass

    # ================= HTTP =================
    def make_app(self) -> web.Application:
        app = web.Application(client_max_size=self.max_job_bytes + (1 << 20))
        r = app.router
        r.add_get("/health", self.h_health)
        r.add_get("/v1/capabilities", self.h_capabilities)
        r.add_get("/v1/status", self.h_status)
        r.add_post("/v1/asr/jobs", self.h_submit)
        r.add_get("/v1/asr/jobs/{job}", self.h_get_job)
        r.add_post("/v1/control", self.h_control)
        r.add_get("/v1/bench/{id}", self.h_bench)
        r.add_post("/v1/session", self.h_sealed_only)
        r.add_post("/v1/session/confirm", self.h_sealed_only)
        return app

    def _auth(self, request: web.Request):
        h = request.headers.get("Authorization", "")
        if not h.startswith("Bearer "):
            return None
        c = self.clients.by_token(h[7:].strip())
        if c is None:
            self.auth_failures += 1
            return None
        if not c.claimed:
            self.clients.mark_claimed(c.id)      # 不封的这一版没有握手:第一次认得出的请求就算认领(4.2)
            c.claimed = True
            log.event("client_claimed", client=c.id[:8])
        return c

    def _unsealed_ok(self, request: web.Request, client) -> web.Response | None:
        """不封的请求三条都满足才收(6.7):本机登记、只听回环(启动时查过)、allow_unsealed。"""
        if request.headers.get("X-AAC-Seal", "").lower() != "none":
            return err("sealing_unavailable", "this build accepts unsealed requests only")
        if not client.local or not self.cfg.service.allow_unsealed:
            return err("unsealed_not_allowed")
        return None

    async def h_health(self, request):
        return web.json_response({"ok": True, "proto": PROTO})

    async def h_sealed_only(self, request):
        if self._auth(request) is None:
            return err("unauthorized")
        return err("sealing_unavailable")

    def capabilities(self) -> dict:
        asr = []
        for st in self.engines.values():
            if not st.ok or st.key not in self.by_key:
                continue
            info = dict(st.info)
            info.pop("test", None)
            loaded = any(w.loaded.get(st.name) for w in self.workers if w.state == READY)
            d = {"id": st.name, "key": st.key, "family": st.family, "adapter": st.cfg.adapter, **info,  # type: ignore[attr-defined]
                 "selfTest": "ok", "loaded": loaded, "diskClean": st.disk_clean, "test": bool(st.cfg.test),  # type: ignore[attr-defined]
                 "available": self.engine_available(st)}
            sp = {}
            if st.speed:
                sp = {k: st.speed.get(k) for k in ("xRealtime", "rtf", "audioSec", "threads", "loadS", "peakRssMb", "measuredAt")}
            if st.rtf is not None:
                sp["workRtf"] = round(st.rtf, 4)
                sp["workAudioSec"] = round(st.rtf_audio_s, 1)
            d["speed"] = sp or None
            asr.append(d)
        return {
            "proto": PROTO, "features": ["asr.batch", "asr.now", "bench"],
            "service": {"id": self.iid, "name": self.cfg.service.name, "version": __version__, "os": hw.os_name()},
            "hardware": self.hardware,
            "limits": {"maxInflight": self.lim.max_inflight, "maxLive": self.lim.max_live,
                       "maxItemSec": self.lim.max_item_sec, "maxJobBytes": self.max_job_bytes,
                       "queueBytes": self.lim.queue_mb << 20, "resultTtlS": self.lim.result_ttl_s},
            "seal": {"required": False, "available": False, "unsealed": self.cfg.service.allow_unsealed, "spool": False},
            "asr": asr, "tts": []}

    async def h_capabilities(self, request):
        if self._auth(request) is None:
            return err("unauthorized")
        return web.json_response(self.capabilities())

    def status(self) -> dict:
        now = time.monotonic()
        c = self.jobs.counts()
        engines = []
        for st in self.engines.values():
            loaded = [w.role for w in self.workers if w.state == READY and w.loaded.get(st.name)]
            engines.append({"id": st.name, "key": st.key or None, "ok": st.ok, "reason": st.reason,
                            "available": self.engine_available(st), "loaded": bool(loaded), "loadedIn": loaded,
                            "idleS": int(now - st.last_used) if st.last_used else None,
                            "workRtf": round(st.rtf, 4) if st.rtf is not None else None})
        workers = [{"family": w.family, "role": w.role, "state": w.state, "pid": w.pid, "busy": w.busy,
                    "restarts": w.restarts, "lastExit": w.last_exit} for w in self.workers]
        return {"proto": PROTO, "version": __version__, "python": sys.version.split()[0],
                "queue": c["queue"], "running": c["running"], "paused": self.paused(),
                "liveQuiet": self._live_active(), "engines": engines, "workers": workers,
                "jobsDone": self.jobs.done_count, "tombstones": sum(len(t) for t in self.jobs.tombs.values()),
                "authFailures": self.auth_failures, "guard": self.guard, "upS": int(now - self.started)}

    async def h_status(self, request):
        if self._auth(request) is None:
            return err("unauthorized")
        return web.json_response(self.status())

    # ---- 作业 ----
    def _job_state_response(self, job: Job) -> web.Response:
        if job.state == DONE and job.result_bytes is not None:
            return web.Response(body=job.result_bytes, content_type=fr.CONTENT_TYPE)
        if job.state == QUEUED:
            ahead = [j for j in self.jobs.active() if j.seq < job.seq
                     and PRIORITIES.index(j.priority) <= PRIORITIES.index(job.priority)]
            eta = sum(j.audio_s for j in ahead + [job]) * (self.engines[job.engine_name].rtf or 0.2)
            return web.json_response({"job": job.id, "state": QUEUED, "position": len(ahead), "etaS": int(eta) + 1},
                                     status=202)
        if job.state == RUNNING:
            return web.json_response({"job": job.id, "state": RUNNING,
                                      "runningMs": int((time.monotonic() - (job.started or job.created)) * 1000),
                                      "itemsDone": len(job.results), "items": len(job.items)}, status=202)
        return web.json_response({"job": job.id, "state": job.state, "error": job.error})

    def _tomb_response(self, tomb: tuple[str, str | None], jid: str) -> web.Response:
        state, error = tomb
        if state in (FAILED, CANCELLED, EXPIRED):
            return web.json_response({"job": jid, "state": state, "error": error})
        return err("job_gone")

    async def _wait(self, job: Job, wait_s: float) -> None:
        deadline = time.monotonic() + wait_s
        while job.state not in FINAL_STATES:
            left = deadline - time.monotonic()
            if left <= 0:
                return
            ev = job.changed
            try:
                await asyncio.wait_for(ev.wait(), left)
            except asyncio.TimeoutError:
                return

    @staticmethod
    def _wait_param(request) -> float:
        try:
            return max(0.0, min(60.0, float(request.query.get("wait", "0"))))
        except ValueError:
            return 0.0

    async def h_submit(self, request: web.Request):
        client = self._auth(request)
        if client is None:
            return err("unauthorized")
        bad = self._unsealed_ok(request, client)
        if bad:
            return bad
        jid = request.headers.get("X-AAC-Job", "").lower()
        if not is_job_id(jid):
            return err("bad_request", "X-AAC-Job")
        tomb = self.jobs.tomb(client.id, jid)
        if tomb:
            return err("job_gone")              # 墓碑上的编号:不读、不解开、不算
        cl = request.content_length
        limit = self.max_job_bytes + (64 << 10)
        if cl is not None and cl > limit:
            return err("too_large")
        epoch = self.jobs.cancel_epoch(client.id)      # 读请求体的时候电脑"取消全部"了,这个也不收
        reserved: int | None = None                     # 调度头核过就占上的位子和字节;收下或不收都放掉
        audio: bytearray | None = None
        try:
            # ---- 一帧一帧地读:先看 len 再分配;调度头必须在最前面 ----
            reader = fr.FrameReader(fr.UNSEALED, job_bytes(jid), fr.DIR_C2N, max_total=limit)
            hasher = hashlib.sha256()
            head = None
            content: dict = {}
            filled = 0
            stage = 0                       # 0 = 等调度头,1 = 等内容或音频,2 = 音频
            total = 0
            try:
                async for chunk in request.content.iter_chunked(1 << 16):
                    total += len(chunk)
                    if total > limit:
                        return err("too_large")
                    hasher.update(chunk)
                    for f in reader.feed(chunk):
                        if stage == 0:
                            if f.kind != fr.HEAD:
                                raise fr.FrameError("first")
                            head = check_asr_head(json.loads(f.payload), self.lim.max_item_sec, self.max_job_bytes)
                            if self.jobs.get(client.id, jid) is None:
                                st = self.by_key.get(head["engine"])
                                if st is None:
                                    if split_engine_key(head["engine"]) and any(
                                            e.key == head["engine"] for e in self.engines.values()):
                                        return err("engine_unavailable")
                                    return err("unknown_engine")
                                if not self.engine_available(st, head["priority"]):
                                    return err("engine_unavailable")
                                if head["timestamps"] != "none" and st.info.get("timestamps", "none") in ("none",):
                                    return err("unsupported", "timestamps")
                                try:
                                    reserved = self.jobs.reserve(client.id, head["priority"], head["audioBytes"])
                                except Busy as b:
                                    log.event("busy", client=client.id[:8], priority=head["priority"])
                                    return err("busy", headers={"Retry-After": str(b.retry_after)})
                            audio = bytearray(head["audioBytes"])   # 调度头核过了(也占上了位子),才按它分配
                            stage = 1
                        elif f.kind == fr.CONTENT and stage == 1:
                            content = check_content(json.loads(f.payload)) if f.payload else {}
                            stage = 2
                        elif f.kind == fr.AUDIO and stage in (1, 2):
                            stage = 2
                            n = len(f.payload)
                            if audio is None or filled + n > len(audio):
                                raise fr.FrameError("audio length")
                            audio[filled:filled + n] = f.payload
                            filled += n
                        else:
                            raise fr.FrameError("order")
                reader.finish()
                if head is None or audio is None or filled != len(audio):
                    raise fr.FrameError("audio length")
            except HeadError as e:
                return err(e.code, e.detail)
            except (fr.FrameError, ValueError, UnicodeDecodeError, RecursionError):
                return err("bad_frame")
            body_hash = hasher.digest()

            existing = self.jobs.get(client.id, jid)
            if existing is not None:
                if existing.body_hash != body_hash:
                    return err("job_conflict")
                existing.last_seen = time.monotonic()
                await self._wait(existing, self._wait_param(request))     # 原样重发:同一个作业,不算第二遍
                existing.last_seen = time.monotonic()
                return self._job_state_response(existing)

            # ---- 读请求体的时候可能变了:这个编号被取消了、电脑"取消全部"了、引擎不在了 ----
            if self.jobs.tomb(client.id, jid):
                return err("job_gone")
            if self.jobs.cancel_epoch(client.id) != epoch:
                self.jobs.remember(client.id, jid, CANCELLED, "cancelled")
                return err("job_gone")
            st = self.by_key.get(head["engine"])
            if st is None or not self.engine_available(st, head["priority"]):
                return err("engine_unavailable")
            if reserved is None:                       # 调度头到的时候它还在表里、现在不在了(只有墓碑满了才会这样)
                try:
                    reserved = self.jobs.reserve(client.id, head["priority"], head["audioBytes"])
                except Busy as b:
                    return err("busy", headers={"Retry-After": str(b.retry_after)})

            for d in head["drop"]:
                self.jobs.drop(client.id, d)
            items, off = [], 0
            for it in head["items"]:
                items.append(dict(it, off=off))
                off += it["bytes"]
            job = Job(client=client.id, id=jid, priority=head["priority"], engine=st.key, engine_name=st.name,
                      items=items, audio=audio, content=content, body_hash=body_hash, timestamps=head["timestamps"])
            audio = None                               # 归作业了:有结局时由它填零
            self.jobs.add(job)
        finally:
            self.jobs.release(reserved)
            if audio is not None:                      # 没收下的:填零
                audio[:] = bytes(len(audio))
        log.event("job_in", job=jid, priority=job.priority, engine=st.key, items=len(items),
                  audioMs=sum(it["ms"] for it in items))
        self._kick.set()
        await self._wait(job, self._wait_param(request))
        return self._job_state_response(job)

    async def h_get_job(self, request: web.Request):
        client = self._auth(request)
        if client is None:
            return err("unauthorized")
        bad = self._unsealed_ok(request, client)
        if bad:
            return bad
        jid = request.match_info["job"].lower()
        if not is_job_id(jid):
            return err("bad_request")
        job = self.jobs.get(client.id, jid)
        if job is None:
            tomb = self.jobs.tomb(client.id, jid)
            return self._tomb_response(tomb, jid) if tomb else err("unknown_job")
        job.last_seen = time.monotonic()               # 电脑还在问:排着的不过期(8.7)
        await self._wait(job, self._wait_param(request))
        job.last_seen = time.monotonic()
        if job.state in FINAL_STATES and job.state != DONE:
            return web.json_response({"job": jid, "state": job.state, "error": job.error})
        return self._job_state_response(job)

    # ---- 管理指令(5.9):不封时凭 token;同样走帧,编号用过就进墓碑 ----
    async def h_control(self, request: web.Request):
        client = self._auth(request)
        if client is None:
            return err("unauthorized")
        bad = self._unsealed_ok(request, client)
        if bad:
            return bad
        jid = request.headers.get("X-AAC-Job", "").lower()
        if not is_job_id(jid):
            return err("bad_request", "X-AAC-Job")
        if self.jobs.tomb(client.id, jid) or self.jobs.get(client.id, jid):
            return err("job_gone")
        body = await request.read()
        try:
            frames = fr.read_all(fr.UNSEALED, job_bytes(jid), fr.DIR_C2N, body, 1 << 20)
            if len(frames) != 1 or frames[0].kind != fr.COMMAND:
                raise fr.FrameError("command")
            cmd = json.loads(frames[0].payload)
            if not isinstance(cmd, dict):
                raise fr.FrameError("command")
        except (fr.FrameError, ValueError, UnicodeDecodeError):
            return err("bad_frame")
        self.jobs.remember(client.id, jid, "control", None)
        op = cmd.get("op")
        if op == "cancel":
            if cmd.get("all") is True:
                n = self.jobs.cancel_all(client.id)
            else:
                ids = cmd.get("jobs") or []
                if not isinstance(ids, list) or not all(isinstance(x, str) and is_job_id(x) for x in ids):
                    return err("bad_request", "jobs")
                n = sum(1 for x in ids if self.jobs.cancel(client.id, x))
                for x in ids:            # 还没来过的编号也记上墓碑:取消以后再来的同一个编号不收
                    if not self.jobs.tomb(client.id, x):
                        self.jobs.remember(client.id, x, CANCELLED, "cancelled")
            log.event("cancel", client=client.id[:8], n=n, all=cmd.get("all") is True)
            self._kick.set()
            res = {"ok": True, "cancelled": n}
        elif op == "warm":
            st = self._engine_of(cmd)
            if st is None:
                return err("unknown_engine")
            try:
                hold = max(0, min(3600, int(cmd.get("holdS", 600))))
            except (TypeError, ValueError, OverflowError):
                return err("bad_request", "holdS")
            st.hold_until = time.monotonic() + hold
            st.last_used = time.monotonic()
            loaded = 0
            for w in self.workers:
                if w.state == READY and st.name in w.engine_names() and not w.loaded.get(st.name) and not w.busy:
                    try:
                        await w.call({"op": "load", "engine": st.name}, timeout=300)
                        w.loaded[st.name] = True
                        loaded += 1
                    except (WorkerDied, asyncio.TimeoutError):
                        pass
            res = {"ok": True, "holdS": hold, "loaded": loaded}
        elif op == "bench":
            st = self._engine_of(cmd)
            if st is None:
                return err("unknown_engine")
            try:
                seconds = max(5, min(3600, int(cmd.get("seconds", 60))))
            except (TypeError, ValueError, OverflowError):
                return err("bad_request", "seconds")
            sample = cmd.get("sample", "public")
            if sample not in ("public", "synthetic"):
                return err("bad_request", "sample")
            if any(b["state"] == "running" for b in self.benches.values()):
                return err("busy", "bench running", headers={"Retry-After": "30"})   # 同时只量一个
            bid = self._start_bench(st, seconds, sample)
            res = {"bench": bid}
        elif op in ("rotate", "forget_client", "bye"):
            return err("unsupported", "needs a sealed session (S1)")
        else:
            return err("unsupported", "op")
        w = fr.FrameWriter(fr.UNSEALED, job_bytes(jid), fr.DIR_N2C)
        return web.Response(body=w.frame(fr.RESULT, json.dumps(res).encode(), last=True), content_type=fr.CONTENT_TYPE)

    def _engine_of(self, cmd: dict) -> EngineState | None:
        e = cmd.get("engine")
        if not isinstance(e, str) or cmd.get("kind", "asr") != "asr":
            return None
        return self.by_key.get(e)

    # ---- 量速度(5.7):公开样本或合成的声音,和谁的录音都无关 ----
    def bench_audio(self, seconds: int, kind: str = "public") -> tuple[bytearray, list[int], str]:
        """拼成要的时长;每一段不超过一个样本(或 max_item_sec)。返回 PCM、每段的字节数、用的是哪种声音。
        public = 配置里的公开样本(没配就退到合成的);synthetic = 合成的。"""
        sample = None
        p = self.cfg.service.bench_sample
        if kind == "public" and p and p.exists():
            try:
                with wave.open(str(p), "rb") as wf:
                    if wf.getframerate() == 16000 and wf.getnchannels() == 1 and wf.getsampwidth() == 2:
                        sample = wf.readframes(wf.getnframes())
            except (OSError, wave.Error):
                sample = None
        if sample is None:
            sample = synthetic_pcm(8.0)
        need = seconds * BYTES_PER_SEC
        pcm = bytearray()
        sizes = []
        while len(pcm) < need:
            take = sample[: min(len(sample), need - len(pcm), self.lim.max_item_sec * BYTES_PER_SEC)]
            take = take[: len(take) - len(take) % 2]
            if not take:
                break
            pcm += take
            sizes.append(len(take))
        return pcm, sizes, ("public" if sample is not None and kind == "public" and p else "synthetic")

    def _start_bench(self, st: EngineState, seconds: int, kind: str = "public") -> str:
        bid = new_job_id()
        pcm, sizes, used = self.bench_audio(seconds, kind)
        items, off = [], 0
        for i, b in enumerate(sizes):
            items.append({"n": i, "bytes": b, "ms": b * 1000 // BYTES_PER_SEC, "off": off})
            off += b
        job = Job(client=BENCH_CLIENT, id=bid, priority=BULK, engine=st.key, engine_name=st.name, items=items,
                  audio=pcm, content={"lang": "auto"}, body_hash=b"", internal=True)
        done = [k for k, b in self.benches.items() if b["state"] != "running"]
        for k in done[: max(0, len(done) - BENCHES_KEPT + 1)]:      # 量完的只留最近几个
            self.benches.pop(k, None)
        self.benches[bid] = {"state": "running", "engine": st.key, "audioSec": round(len(pcm) / BYTES_PER_SEC, 1),
                             "t0": time.monotonic(), "sample": used}
        self.jobs.add(job)
        self._kick.set()
        asyncio.get_running_loop().create_task(self._watch_bench(job))
        return bid

    async def _watch_bench(self, job: Job) -> None:
        await self._wait(job, 3600)
        b = self.benches.get(job.id)
        if b and b["state"] == "running" and job.state != DONE:
            b["state"] = "failed"
            b["error"] = job.error or job.state

    def _bench_done(self, job: Job) -> None:
        b = self.benches.get(job.id)
        st = self.engines[job.engine_name]
        if b is None:
            return
        audio_s = sum(it["bytes"] for it in job.items) / BYTES_PER_SEC
        rtf = job.infer_ms / 1000 / audio_s if audio_s else 0.0
        worker = next((w for w in self.workers if w.role == "main" and w.family == st.family), None)
        res = {"engine": st.key, "device": st.cfg.device, "threads": st.cfg.threads,  # type: ignore[attr-defined]
               "loadS": round(st.load_ms / 1000, 2), "audioSec": round(audio_s, 1), "items": len(job.items),
               "rtf": round(rtf, 4), "xRealtime": round(1 / rtf, 1) if rtf else None,
               "wallS": round(time.monotonic() - b["t0"], 2),
               "peakRssMb": hw.peak_rss_mb(worker.pid) if worker and worker.pid else None,
               "hostFp": self.hardware.get("hostFp"), "measuredAt": now_ms(),
               "sample": b.get("sample")}
        b.update(state="done", result=res)
        st.speed = res
        try:
            write_private(self.cfg.data_dir / "bench" / f"{st.name}.json", json.dumps(res))
        except OSError:
            pass
        self.jobs.drop(BENCH_CLIENT, job.id)

    async def h_bench(self, request):
        if self._auth(request) is None:
            return err("unauthorized")
        b = self.benches.get(request.match_info["id"])
        if b is None:
            return err("not_found")
        out = {"state": b["state"]}
        if "result" in b:
            out["result"] = b["result"]
        if "error" in b:
            out["error"] = b["error"]
        return web.json_response(out)


def synthetic_pcm(seconds: float, seed: int = 1) -> bytes:
    """合成的"像说话"的声音:几个共振峰的和,按音节的节奏起伏,带一点噪声。和任何人都无关。"""
    import random
    rnd = random.Random(seed)
    n = int(seconds * 16000)
    out = bytearray(2 * n)
    f0 = 140.0
    for i in range(n):
        t = i / 16000
        env = max(0.0, math.sin(2 * math.pi * 4 * t)) ** 0.5
        f = f0 * (1 + 0.1 * math.sin(2 * math.pi * 0.7 * t))
        v = (math.sin(2 * math.pi * f * t) + 0.5 * math.sin(2 * math.pi * 2.5 * f * t) + 0.3 * math.sin(2 * math.pi * 6 * f * t))
        v = env * v * 5000 + rnd.gauss(0, 150)
        out[2 * i:2 * i + 2] = int(max(-32768, min(32767, v))).to_bytes(2, "little", signed=True)
    return bytes(out)


async def serve(cfg: Config, ready=None, power_probe=None) -> None:
    """跑到收到停止信号为止。ready(port) 在开始收请求以后调一次。"""
    import signal
    svc = Service(cfg, power_probe=power_probe)
    try:
        await svc.start()                    # 起不来(端口被占、运行目录不对……)也要把起了一半的收拾掉
        if ready:
            ready(svc.port)
        stop = asyncio.Event()
        loop = asyncio.get_running_loop()
        for sig in (getattr(signal, "SIGTERM", None), getattr(signal, "SIGINT", None)):
            if sig is None:
                continue
            try:
                loop.add_signal_handler(sig, stop.set)
            except (NotImplementedError, RuntimeError):     # Windows 的事件循环没有这个
                pass
        await stop.wait()
    finally:
        await svc.stop()
