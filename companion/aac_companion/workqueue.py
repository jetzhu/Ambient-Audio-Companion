"""一台电脑的算力大家轮着用(HH-5,docs/household-design.md 第 8 节)。

- 一个队列,四档优先级:有人在等的 < 刚录下的 < 写笔记 / 页面 < 大批量(数字小的先做)。
- 同一档里**按成员轮流**,不是按设备,也不是先到先得:有两部手机的人不占两份。
- 有上限:排满了就说"过会儿再来"([Busy],前门回 429 + Retry-After)。对手机来说这不是失败,音频在转写出来之前本来就留着。
- 不打断正在跑的任务;做完一个先看有没有更高档的在等。任务在一个工作线程里一个一个做(转写引擎不能并发)。
- 统计只有数量和时间,没有内容。
"""
from __future__ import annotations

import asyncio
import time
from collections import OrderedDict, deque
from dataclasses import dataclass, field
from typing import Any, Callable

LIVE = 0        # 有人在等的:提问、屏幕亮着时的实时转写
FRESH = 1       # 刚录下的音频的转写
NOTES = 2       # 写笔记、写页面
BULK = 3        # 大批量重转、建索引
PRIORITIES = (LIVE, FRESH, NOTES, BULK)
NAMES = {LIVE: "live", FRESH: "fresh", NOTES: "notes", BULK: "bulk"}


class Busy(Exception):
    """排满了。retry_after:大概多少秒以后再来。"""

    def __init__(self, retry_after: int):
        super().__init__(f"busy, retry in {retry_after}s")
        self.retry_after = retry_after


@dataclass
class _Job:
    person: str
    priority: int
    fn: Callable[[], Any]
    future: asyncio.Future
    queued_at: float = field(default_factory=time.monotonic)


class WorkQueue:
    def __init__(self, max_waiting: int = 32, max_per_person: int = 8):
        self.max_waiting = max_waiting
        self.max_per_person = max_per_person
        # 每一档:成员 → 这个成员的任务(先来先做);OrderedDict 的顺序就是轮到谁的顺序
        self._lanes: dict[int, OrderedDict[str, deque[_Job]]] = {p: OrderedDict() for p in PRIORITIES}
        self._wake: asyncio.Event | None = None
        self._worker: asyncio.Task | None = None
        self._avg_s = 2.0                 # 一个任务平均要多久(估 Retry-After 用)
        self.running: _Job | None = None
        self.done = 0

    # ---- 交任务 ----
    async def run(self, person: str, priority: int, fn: Callable[[], Any]) -> Any:
        """把 fn(同步函数,在工作线程里跑)排进去,等它做完,返回它的结果(或者抛它的异常)。排满了抛 [Busy]。"""
        if priority not in PRIORITIES:
            raise ValueError("没有这一档")
        waiting = self.waiting()
        mine = sum(len(lane.get(person, ())) for lane in self._lanes.values())
        if waiting >= self.max_waiting or mine >= self.max_per_person:
            raise Busy(self.retry_after(waiting))
        loop = asyncio.get_running_loop()
        job = _Job(person, priority, fn, loop.create_future())
        self._lanes[priority].setdefault(person, deque()).append(job)
        self._ensure_worker()
        self._wake.set()
        return await job.future

    def retry_after(self, waiting: int | None = None) -> int:
        n = self.waiting() if waiting is None else waiting
        return max(2, min(300, int(self._avg_s * (n + 1)) + 1))

    def waiting(self) -> int:
        return sum(len(q) for lane in self._lanes.values() for q in lane.values())

    def stats(self) -> dict:
        """每档、每个成员排着几个;最老的等了多久。只有数字。"""
        now = time.monotonic()
        out = {}
        for p, lane in self._lanes.items():
            for person, q in lane.items():
                if q:
                    out.setdefault(person, {})[NAMES[p]] = {"waiting": len(q), "oldest_s": round(now - q[0].queued_at, 1)}
        return {"waiting": self.waiting(), "running": self.running is not None, "done": self.done, "by_person": out}

    # ---- 挑下一个 ----
    def _next(self) -> _Job | None:
        """最高一档里,轮到的那个成员最早的任务;这个成员随后排到这一档的末尾。"""
        for p in PRIORITIES:
            lane = self._lanes[p]
            for person in list(lane.keys()):
                q = lane[person]
                if not q:
                    del lane[person]
                    continue
                job = q.popleft()
                lane.move_to_end(person)          # 轮流:下一次先轮别人
                if not q:
                    del lane[person]
                return job
        return None

    def _ensure_worker(self) -> None:
        # 跟着当前的事件循环走(服务里只有一个;测试里不开 lifespan 的 TestClient 每个请求一个新循环)
        loop = asyncio.get_running_loop()
        if getattr(self, "_loop", None) is not loop:
            self._loop = loop
            self._wake = asyncio.Event()
            self._worker = None
        if self._wake is None:
            self._wake = asyncio.Event()
        if self._worker is None or self._worker.done():
            self._worker = asyncio.ensure_future(self._work())

    async def _work(self) -> None:
        while True:
            job = self._next()
            if job is None:
                self._wake.clear()
                await self._wake.wait()
                continue
            if job.future.cancelled():            # 等的人走了(手机断开):不做了
                continue
            self.running = job
            t0 = time.monotonic()
            try:
                result = await asyncio.to_thread(job.fn)
            except Exception as exc:  # noqa: BLE001 —— 任务自己的错交给等它的人
                if not job.future.done():
                    job.future.set_exception(exc)
            else:
                if not job.future.done():
                    job.future.set_result(result)
            finally:
                self.running = None
                self.done += 1
                self._avg_s = 0.8 * self._avg_s + 0.2 * (time.monotonic() - t0)

    async def close(self) -> None:
        if self._worker is not None:
            self._worker.cancel()
            try:
                await self._worker
            except asyncio.CancelledError:
                pass
