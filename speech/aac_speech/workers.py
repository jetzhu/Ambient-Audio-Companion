"""起工作进程、看着它们(docs/speech-service-design.md 7.1、8.6、13.3)。

- 一类运行库(`worker = "onnx"` 这种)一个工作进程;没有显卡时(`live_worker = "auto"`)每一类另起一个只做 live 的常驻进程(8.6)。
- 和工作进程之间是它的标准输入和标准输出两根匿名管道:只在内存里,不是文件,不经 TCP;Linux 和 Windows 一样。
  工作进程的标准错误默认接到空设备(引擎的库打印的东西可能含内容,13.2)。
- 每个工作进程的 `TMPDIR` 指到运行目录下它自己的一个子目录(只有自己能进),启动、重起时清空(6.3 的兜底)。
  这个子目录是链接(别人放进来的)就不跟过去,删掉链接重建;工作进程用 `python -P` 起,当前目录不进 `sys.path`。
- **时限到了要杀的工作进程**先记成 `killing`:派活只给 `ready` 的,所以排在后面的作业不会交给一个正在被杀的进程
  (复审:原来杀了以后它还是 `ready`,下一批交过去,无辜的作业跟着 engine_error)。
- **工作进程死了**:它手上那一批的作业记成 engine_error,管事的进程照常答探活;隔一会儿重起它(0.5 秒起,每次翻倍,最长 30 秒;
  活过 60 秒的,下一次从头算)。重起期间它带的引擎回 503 engine_unavailable。
- **内存涨大了换一个**(`recycle_rss_mb`):做完手上那一批,管事的进程发 `exit`,等它退,再起一个新的。
  这不是出错:不记 worker_died、不走重起的退避,`recycles` 加一;换的这几秒里 `recycling` 为真,它的引擎照样收作业。
"""
from __future__ import annotations

import asyncio
import itertools
import os
import shutil
import sys
import time
from pathlib import Path

from aac_speech_proto import pipe

from . import log
from .config import PACKAGE_ROOT

STARTING, READY, KILLING, DEAD = "starting", "ready", "killing", "dead"


class WorkerDied(Exception):
    pass


class WorkerHandle:
    def __init__(self, family: str, role: str, python: str, specs: list[dict], runtime_dir: Path,
                 threads: int, engine_output: str, init_timeout_s: float = 300.0):
        self.family = family
        self.role = role                     # main | live
        self.python = python or sys.executable
        self.specs = specs
        self.tmpdir = runtime_dir / f"{family}-{role}"
        self.threads = threads
        self.engine_output = engine_output
        self.init_timeout_s = init_timeout_s
        self.state = DEAD
        self.proc: asyncio.subprocess.Process | None = None
        self.pid: int | None = None
        self.report: dict = {}                # init 时每个引擎的自测结果
        self.loaded: dict[str, bool] = {}
        self.busy = False
        self.restarts = 0
        self.start_failures = 0               # 连着起不来几次(起来了就清零)
        self.started_at = 0.0
        self.last_exit: int | None = None
        self._pending: dict[int, asyncio.Future] = {}
        self._rid = itertools.count(1)
        self._reader: asyncio.Task | None = None
        self._write_lock = asyncio.Lock()
        self.on_death = None                  # 回调:管事的进程安排重起
        self.recycle_rss_mb = 0               # 0 = 不管
        self.recycle_wanted = False
        self.recycling = False
        self.recycles = 0
        self.rss_mb: float | None = None      # 最近一次回话里报的常驻内存

    @property
    def label(self) -> str:
        return f"{self.family}-{self.role}"

    def engine_names(self) -> set[str]:
        return {n for n, r in self.report.items() if r.get("ok")}

    def _env(self) -> dict:
        env = dict(os.environ)
        pp = str(PACKAGE_ROOT)
        env["PYTHONPATH"] = pp + (os.pathsep + env["PYTHONPATH"] if env.get("PYTHONPATH") else "")
        env["TMPDIR"] = env["TMP"] = env["TEMP"] = str(self.tmpdir)
        env["OMP_NUM_THREADS"] = str(self.threads)
        env["AAC_SPEECH_ENGINE_OUTPUT"] = self.engine_output
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        from .guard import OFFLINE_ENV
        env.update(OFFLINE_ENV)
        return env

    def _clean_tmp(self) -> None:
        """清空、重建自己的临时目录。是链接就只删链接(不跟过去);新建时不许它已经在(0700)。"""
        remove_tree(self.tmpdir)
        self.tmpdir.parent.mkdir(parents=True, exist_ok=True)
        self.tmpdir.mkdir(mode=0o700)

    def begin_kill(self) -> None:
        """时限到了:先不再派活给它,再杀。它的读循环看到管道断了才走 _died,由那里安排重起。"""
        if self.state == READY:
            self.state = KILLING
        self.kill()

    async def start(self) -> None:
        self.state = STARTING
        stderr = None if self.engine_output == "keep" else asyncio.subprocess.DEVNULL
        try:
            self._clean_tmp()
            self.proc = await asyncio.create_subprocess_exec(
                self.python, "-u", "-P", "-m", "aac_speech_worker", "--family", self.family, "--role", self.role,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=stderr,
                env=self._env(), cwd=str(self.tmpdir))
        except OSError as e:
            self.state = DEAD
            log.warn("worker_spawn_failed", worker=self.label, exc=e)
            raise WorkerDied("spawn") from None
        self.pid = self.proc.pid
        self.started_at = time.monotonic()
        self._reader = asyncio.create_task(self._read_loop())
        try:
            rep = await self.call({"op": "init", "engines": self.specs, "selftest": True}, timeout=self.init_timeout_s,
                                  expect="ready")
        except (WorkerDied, asyncio.TimeoutError):
            self.kill()
            self.state = DEAD
            raise WorkerDied("init")
        self.report = rep.get("engines", {})
        self.recycle_wanted = False
        self.loaded = {n: bool(r.get("loaded")) for n, r in self.report.items()}
        self.guard = rep.get("guard", {})
        self.state = READY
        log.event("worker_ready", worker=self.label, pid=self.pid,
                  engines=len(self.engine_names()), failed=len(self.report) - len(self.engine_names()))

    async def _read_loop(self) -> None:
        assert self.proc and self.proc.stdout
        try:
            while True:
                head, _payload = await pipe.read_async(self.proc.stdout)
                rid = head.get("rid", 0) if head.get("op") != "ready" else 0
                fut = self._pending.pop(rid, None)
                if fut and not fut.done():
                    fut.set_result(head)
        except (asyncio.IncompleteReadError, ConnectionError, pipe.PipeError, ValueError, OSError):
            pass
        except asyncio.CancelledError:
            return
        await self._died()

    async def _died(self) -> None:
        was = self.state
        self.state = DEAD
        self.busy = False
        code = None
        if self.proc:
            try:
                code = await asyncio.wait_for(self.proc.wait(), 5)
            except asyncio.TimeoutError:
                self.kill()
        self.last_exit = code
        pending, self._pending = self._pending, {}
        for fut in pending.values():
            if not fut.done():
                fut.set_exception(WorkerDied("died"))
        if was != DEAD:
            if not self.recycling:
                log.warn("worker_died", worker=self.label, pid=self.pid, code=code)
            remove_tree(self.tmpdir)
        if was in (READY, KILLING) and self.on_death and not self.recycling:   # 启动途中死的,由起它的那一方安排重起
            self.on_death(self)

    async def call(self, head: dict, payload=b"", timeout: float | None = None, expect: str | None = None) -> dict:
        if self.proc is None or self.proc.stdin is None or (self.state == DEAD and head.get("op") != "init"):
            raise WorkerDied("not running")
        rid = 0 if head.get("op") == "init" else next(self._rid)
        head = dict(head, rid=rid)
        parts = pipe.pack(head, payload)       # 太大、编不成 UTF-8 的在这里就抛(PipeError、ValueError),一个字节都没写
        fut = asyncio.get_running_loop().create_future()
        self._pending[rid] = fut
        try:
            async with self._write_lock:
                for part in parts:
                    if len(part):
                        self.proc.stdin.write(part)
                await self.proc.stdin.drain()
        except (ConnectionError, OSError):
            self._pending.pop(rid, None)
            raise WorkerDied("pipe")
        except BaseException:
            self._pending.pop(rid, None)
            raise
        try:
            return await asyncio.wait_for(fut, timeout)
        finally:
            self._pending.pop(rid, None)

    async def recycle(self) -> None:
        """让它自己退(`exit`),等它退干净,再起一个新的。起不来抛 WorkerDied(由管事的进程走重起的老路)。
        管事的进程在决定换的那一刻(一批做完的同一步里)就已经记上 recycling,派活不会再选它,所以这时它手上没有作业;
        这里再记一次只是保险。"""
        self.recycling = True
        try:
            if self.proc and self.proc.stdin and self.proc.returncode is None:
                try:
                    parts = pipe.pack({"op": "exit", "rid": 0})
                    async with self._write_lock:
                        for part in parts:
                            if len(part):
                                self.proc.stdin.write(part)
                        await self.proc.stdin.drain()
                except (ConnectionError, OSError):
                    pass
                try:
                    await asyncio.wait_for(self.proc.wait(), 15)
                except asyncio.TimeoutError:
                    self.kill()
                    await asyncio.wait_for(self.proc.wait(), 5)
            if self._reader and not self._reader.done():
                await asyncio.wait({self._reader}, timeout=5)
            self.recycles += 1
            await self.start()
        finally:
            self.recycling = False

    def kill(self) -> None:
        if self.proc and self.proc.returncode is None:
            try:
                self.proc.kill()
            except ProcessLookupError:
                pass

    async def stop(self) -> None:
        self.on_death = None
        self.state = DEAD
        if self.proc and self.proc.returncode is None:
            try:
                if self.proc.stdin:
                    self.proc.stdin.close()
                await asyncio.wait_for(self.proc.wait(), 3)
            except (asyncio.TimeoutError, OSError):
                self.kill()
                try:
                    await asyncio.wait_for(self.proc.wait(), 3)
                except asyncio.TimeoutError:
                    pass
        if self._reader:
            self._reader.cancel()
        remove_tree(self.tmpdir)


def remove_tree(p: Path) -> None:
    """删一个目录;它是链接(或者别的不是目录的东西)就只删它本身,不跟过去。"""
    try:
        if p.is_symlink() or (p.exists() and not p.is_dir()):
            p.unlink()
            return
    except OSError:
        pass
    shutil.rmtree(p, ignore_errors=True)


class Restarter:
    """死了的工作进程隔一会儿重起;间隔 0.5 秒起翻倍,最长 30 秒,活过 60 秒的从头算。"""

    def __init__(self, on_ready, on_fail=None):
        self.on_ready = on_ready
        self.on_fail = on_fail                # 又一次没起来(管事的进程看要不要让排着的作业别再等)
        self._tasks: set[asyncio.Task] = set()
        self.closed = False

    def schedule(self, w: WorkerHandle) -> None:
        if self.closed:
            return
        lived = time.monotonic() - w.started_at
        if lived > 60:
            w.restarts = 0
        delay = min(30.0, 0.5 * (2 ** w.restarts))
        w.restarts += 1
        t = asyncio.get_running_loop().create_task(self._later(w, delay))
        self._tasks.add(t)
        t.add_done_callback(self._tasks.discard)

    async def _later(self, w: WorkerHandle, delay: float) -> None:
        await asyncio.sleep(delay)
        if self.closed:
            return
        try:
            await w.start()
        except WorkerDied:
            w.start_failures += 1
            if self.closed:
                return
            if self.on_fail:
                self.on_fail(w)
            self.schedule(w)
            return
        w.start_failures = 0
        self.on_ready(w)

    def close(self) -> None:
        self.closed = True
        for t in list(self._tasks):
            t.cancel()
