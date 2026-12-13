"""节点上的作业:内存里的队列、三档、插队、上限、墓碑(docs/speech-service-design.md 5.3、5.5、8.6、8.7)。

- 作业记在(哪台电脑,作业编号)名下。编号是电脑随机生成的,同时是幂等键:
  同一个编号、一字节不差的请求体再来一遍 = 同一个作业(不算第二遍);请求体不一样 = 409 job_conflict。
- **三档**:live > fresh > bulk;同一档里按电脑轮流,同一台电脑先来先做。
- **能插队**:作业是一段一段(话段)交给工作进程的;每交一段之前重新挑,所以 live 最多等手上那一段算完。
- **上限**:fresh + bulk 每台电脑最多 `max_inflight` 个在这里(排着的和在算的);live 另算 `max_live`;
  排着的 PCM 一共不超过 `queue_mb`。超了回 429 + Retry-After,电脑当"忙",不算失败。
  调度头一核过就**先占上位子和字节**(`reserve`),请求体读完收下或者不收时放掉:同一台电脑同时开很多个上传,
  也只有占得到位子的那几个能分配缓冲区。节点自己起的作业(量速度)不占电脑的 `queue_mb`。
- **过期**:排着的(和算到一半、在等下一段的)作业,电脑不来问、也没有进展,`queued_ttl_s` 后过期;
  电脑每来问一次(长轮询、原样重发)就重新算(8.7:排着的不计时,只要电脑还在问)。
- **墓碑**:一个作业有了结局(做完被收走、取消、过期、失败)就从表里拿掉,编号留在墓碑上。
  带着墓碑上的编号再来的请求一律 410 job_gone,不解开、不算。不封的这一版没有会话,墓碑记到服务重启(每台电脑最多 `tombstones_max` 个)。
- 内容(音频、语言提示、热词)只在这张表的内存里;作业一有结局,音频的缓冲区当场填零、放掉。
"""
from __future__ import annotations

import asyncio
import itertools
import time
from collections import OrderedDict
from dataclasses import dataclass, field

from aac_speech_proto.messages import (BULK, BYTES_PER_SEC, CANCELLED, DONE, EXPIRED, FAILED, FINAL_STATES, FRESH, LIVE,
                                       PRIORITIES, QUEUED, RUNNING)

_seq = itertools.count()


class Busy(Exception):
    def __init__(self, retry_after: int):
        super().__init__("busy")
        self.retry_after = retry_after


@dataclass
class Job:
    client: str
    id: str
    priority: str
    engine: str                     # 引擎键
    engine_name: str
    items: list[dict]               # [{n, bytes, ms, off}]
    audio: bytearray                # 首尾相接的 PCM(s16le);有结局时填零
    content: dict                   # 语言提示、热词(只在内存里)
    body_hash: bytes
    timestamps: str = "none"
    state: str = QUEUED
    error: str | None = None
    created: float = field(default_factory=time.monotonic)
    last_seen: float = field(default_factory=time.monotonic)   # 电脑最近一次来问、或者最近一次有进展
    started: float | None = None
    finished: float | None = None
    next_item: int = 0              # 下一段从哪儿交
    in_flight: int = 0              # 交出去还没回来的段数
    results: dict = field(default_factory=dict)       # n → 这一段的结果
    infer_ms: int = 0
    result_bytes: bytes | None = None                  # 做完以后封好(不封时是明文帧)的那一份;重取时给同一份
    seq: int = field(default_factory=lambda: next(_seq))
    changed: asyncio.Event = field(default_factory=asyncio.Event)
    internal: bool = False          # 量速度这种节点自己起的作业

    @property
    def audio_bytes(self) -> int:
        return len(self.audio)

    @property
    def audio_s(self) -> float:
        return sum(it["bytes"] for it in self.items) / BYTES_PER_SEC

    @property
    def runnable(self) -> bool:
        return self.state in (QUEUED, RUNNING) and self.next_item < len(self.items) and self.in_flight == 0

    def touch(self) -> None:
        """叫醒等着这个作业的长轮询。"""
        self.last_seen = time.monotonic()
        self.changed.set()
        self.changed = asyncio.Event()

    def wipe(self) -> None:
        """有结局了:音频填零放掉,内容(热词)和算到一半的那些段的字放掉。"""
        if self.audio:
            self.audio[:] = bytes(len(self.audio))
        self.audio = bytearray()
        self.content = {}
        self.results = {}


class JobTable:
    def __init__(self, max_inflight: int, max_live: int, queue_bytes: int, tombstones_max: int):
        self.max_inflight = max_inflight
        self.max_live = max_live
        self.queue_bytes_max = queue_bytes
        self.tombstones_max = tombstones_max
        self.jobs: dict[tuple[str, str], Job] = {}
        self.tombs: dict[str, OrderedDict[str, tuple[str, str | None]]] = {}
        self._turn: dict[str, list[str]] = {p: [] for p in PRIORITIES}   # 每一档轮到哪台电脑
        self._reserved: dict[int, tuple[str, str, int]] = {}             # 调度头核过、请求体还在读的:(电脑, 档, 字节)
        self._rid = itertools.count(1)
        self._cancel_epoch: dict[str, int] = {}                          # 每台电脑"取消全部"了几次
        self.done_count = 0
        self.avg_job_s = 5.0

    # ---- 查 ----
    def get(self, client: str, jid: str) -> Job | None:
        return self.jobs.get((client, jid))

    def tomb(self, client: str, jid: str) -> tuple[str, str | None] | None:
        return self.tombs.get(client, {}).get(jid)

    def active(self) -> list[Job]:
        return [j for j in self.jobs.values() if j.state in (QUEUED, RUNNING)]

    def queued_bytes(self) -> int:
        return sum(j.audio_bytes for j in self.active())

    def client_bytes(self) -> int:
        """算 `queue_mb` 用的:电脑交来的(排着的、在算的、占着位子还在读的),不含节点自己起的。"""
        return sum(j.audio_bytes for j in self.active() if not j.internal) + sum(r[2] for r in self._reserved.values())

    def retry_after(self) -> int:
        n = len(self.active())
        return max(2, min(300, int(self.avg_job_s * (n + 1))))

    # ---- 收 ----
    def check_room(self, client: str, priority: str, nbytes: int) -> None:
        """放得下吗;放不下抛 Busy。"""
        pris = [j.priority for j in self.active() if j.client == client and not j.internal]
        pris += [p for (c, p, _n) in self._reserved.values() if c == client]
        if priority == LIVE:
            if sum(1 for p in pris if p == LIVE) >= self.max_live:
                raise Busy(self.retry_after())
        elif sum(1 for p in pris if p != LIVE) >= self.max_inflight:
            raise Busy(self.retry_after())
        if self.client_bytes() + nbytes > self.queue_bytes_max:
            raise Busy(self.retry_after())

    def reserve(self, client: str, priority: str, nbytes: int) -> int:
        """核过 check_room 就占上;回一个号,收下或不收时 release。"""
        self.check_room(client, priority, nbytes)
        rid = next(self._rid)
        self._reserved[rid] = (client, priority, nbytes)
        return rid

    def release(self, rid: int | None) -> None:
        if rid is not None:
            self._reserved.pop(rid, None)

    def cancel_epoch(self, client: str) -> int:
        return self._cancel_epoch.get(client, 0)

    def add(self, job: Job) -> None:
        self.jobs[(job.client, job.id)] = job
        if job.client not in self._turn[job.priority]:
            self._turn[job.priority].append(job.client)

    # ---- 挑下一段 ----
    def next_batch(self, engines: set[str], priorities: tuple[str, ...], batch_items: int) -> tuple[Job, list[dict]] | None:
        """在这些引擎、这些档里,挑下一个要交出去的作业和它的下几段。按档、再按电脑轮流、再按先来后到。"""
        for pri in PRIORITIES:
            if pri not in priorities:
                continue
            cands = [j for j in self.jobs.values() if j.priority == pri and j.engine in engines and j.runnable]
            if not cands:
                continue
            order = self._turn[pri]
            clients_with = {j.client for j in cands}
            pick_client = next((c for c in order if c in clients_with), None) or min(cands, key=lambda j: j.seq).client
            # 轮到的这台电脑挪到队尾
            if pick_client in order:
                order.remove(pick_client)
            order.append(pick_client)
            job = min((j for j in cands if j.client == pick_client), key=lambda j: j.seq)
            batch = job.items[job.next_item: job.next_item + batch_items]
            return job, batch
        return None

    # ---- 结局 ----
    def finish(self, job: Job, state: str, error: str | None = None) -> None:
        """记下结局。done 的作业留在表里等电脑取(到 result_ttl);别的结局直接进墓碑。"""
        if job.state in FINAL_STATES:
            return
        job.state = state
        job.error = error
        job.finished = time.monotonic()
        job.wipe()
        if state == DONE:
            self.done_count += 1
            if job.started:
                self.avg_job_s = 0.8 * self.avg_job_s + 0.2 * max(0.1, job.finished - job.started)
        else:
            job.result_bytes = None
            self._bury(job.client, job.id, state, error)
            self.jobs.pop((job.client, job.id), None)
        job.touch()

    def drop(self, client: str, jid: str, state: str = "dropped") -> bool:
        """结果被电脑收好了(调度头里的 drop),或者 done 的结果过了期:从表里拿掉,留墓碑。"""
        job = self.jobs.get((client, jid))
        if job is None:
            return False
        if job.state not in FINAL_STATES:
            return False                       # drop 只管做完了的;没做完的要取消
        job.result_bytes = None
        self._bury(client, jid, state if job.state == DONE else job.state, job.error)
        self.jobs.pop((client, jid), None)
        job.touch()
        return True

    def cancel(self, client: str, jid: str) -> bool:
        job = self.jobs.get((client, jid))
        if job is None:
            return False
        if job.state == DONE:
            self.drop(client, jid, CANCELLED)
        else:
            self.finish(job, CANCELLED, "cancelled")
        return True

    def cancel_all(self, client: str) -> int:
        """取消这台电脑的全部;还在上传的那些,收下前看到这个数变了,也不收(h_submit)。"""
        self._cancel_epoch[client] = self.cancel_epoch(client) + 1
        n = 0
        for (c, jid) in list(self.jobs):
            if c == client and self.cancel(c, jid):
                n += 1
        return n

    def _bury(self, client: str, jid: str, state: str, error: str | None) -> None:
        t = self.tombs.setdefault(client, OrderedDict())
        t[jid] = (state, error)
        t.move_to_end(jid)
        while len(t) > self.tombstones_max:
            t.popitem(last=False)

    def remember(self, client: str, jid: str, state: str, error: str | None) -> None:
        """记上墓碑,这个编号不许再用:管理指令用过的编号、还没来就被取消的编号、上传途中被取消的编号。
        请求体不对(bad_frame)的不记:那多半是连接断了、被截断,电脑要能用同一个编号重发。"""
        self._bury(client, jid, state, error)

    def expire(self, now: float, result_ttl_s: float, queued_ttl_s: float) -> list[Job]:
        """过期的:done 了没人取的(连结果一起丢)、排着(或者算到一半在等下一段)而电脑不来问也没有进展太久的。
        交给工作进程的那一批(in_flight > 0)不在这里管:它有时限(server._run_batch)。"""
        out = []
        for job in list(self.jobs.values()):
            if job.state == DONE and job.finished and now - job.finished > result_ttl_s:
                self.drop(job.client, job.id, EXPIRED)
                out.append(job)
            elif (job.state == QUEUED or (job.state == RUNNING and job.in_flight == 0)) \
                    and now - job.last_seen > queued_ttl_s:
                self.finish(job, EXPIRED, "expired")
                out.append(job)
        return out

    # ---- 状态(只有数字) ----
    def counts(self) -> dict:
        q = {p: 0 for p in PRIORITIES}
        running = 0
        audio = 0.0
        for j in self.active():
            if j.internal:
                continue
            q[j.priority] += 1
            audio += j.audio_s
            if j.state == RUNNING:
                running += 1
        q["audioSec"] = round(audio, 1)
        return {"queue": q, "running": running}


__all__ = ["Job", "JobTable", "Busy", "LIVE", "FRESH", "BULK", "QUEUED", "RUNNING", "DONE", "FAILED", "CANCELLED", "EXPIRED"]
