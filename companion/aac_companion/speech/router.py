"""挑节点和引擎,入口把关,节点的几种状态(docs/speech-service-design.md 7.4、7.5、8.6、8.7、9.7;S4)。

**这一版**:只用先验表排名(参照集是 S8),只有本机节点(S7 才有远程的),一切请求都按 `live` 交给节点
(手机在等应答;节点用电池时会停 fresh、bulk,live 照做,所以不能照请求里的 `priority`,见 docs 第 22 节)。

节点的状态:
- `available`(在):上一次看它是好的。
- `busy`(忙):我们在它那里的 live 作业到了它的上限,或者它刚回过 429(Retry-After 还没到)。请求在前门等位子;到时限还没等到(还没交给节点)回 429 + Retry-After,不算引擎超时。
- `paused`(停着):它说 live 这一档停着(现在的节点不会这样;留给 S5)。
- `absent`(不在):连着 3 次看不到它。不当候选;每 30 秒起、翻倍到 5 分钟再看一次;有人来转写、而且上次看已经过了 1 秒,当场再看一次
  (节点重启以后马上就能用上)。
- `rejected`(钥匙不认):它回 401/403。不当候选;5 分钟再看一次;重新登记(名单文件变了)就从头算。
- `unknown`:还没看过。来转写时当场看。

只有自测过了(`selfTest: ok`)、测过不落盘(`diskClean: verified`)、不是占位引擎的才当候选;占位引擎只在 AAC_COMPANION_SPEECH_TEST=1 时才用,而且排最后。
慢**不会**变成 503:估的时间超过门槛就挑估得最快的那个。没有能用的引擎就是 503(Unavailable,带 reason),绝不回占位的字。
节点对某个引擎回 503(比如工作进程正在重启):那个引擎一会儿不挑(最多 30 秒;几秒后再看节点,看到节点好好的就解开)。

计数器加轮询,不用 asyncio.Semaphore:FastAPI 的 TestClient 不开 lifespan 时每个请求一个新的事件循环和线程,绑在一个循环上的锁会坏。
`data/speech/state.json`(0600):前门看到的节点状态,给 `aac speech status` 读。只有数字、代码、引擎名。
"""
from __future__ import annotations

import asyncio
import functools
import hashlib
import json
import logging
import math
import os
import threading
import time
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path

from aac_speech_proto.messages import split_engine_key

from ..archive import _write_private
from ..engine import join_texts, split_items
from .client import (BadResult, EngineUnavailable, JobFailed, NodeBusy, NodeRejected, SealRequired, SpeechClient,
                     TooLarge, Transport, UnknownEngine)
from .nodes import NodeBook, NodeRecord, may_send_unsealed
from .quality import FAMILY_PRIOR, UNKNOWN_Q as _UNKNOWN_Q, prior_q

log = logging.getLogger("aac.speech")

# ---- 先验(7.4;q 小的好):目录里发表过的对话错误率 / 100,没有的按家族猜(quality.py,计划 B.8)。
# data/speech/policy.json 的 {"prior": {...}} 可以改 ----
PRIOR = FAMILY_PRIOR      # 老名字(aac speech status 还在用)
UNKNOWN_Q = _UNKNOWN_Q    # 没在表里的引擎
TEST_Q = 9.0              # 占位引擎:只在 AAC_COMPANION_SPEECH_TEST=1 时才进候选,而且排最后
TIE = 0.05                # q 差不到 5% 算一样好,再比估的时间

# ---- 时限和上限 ----
LIVE_DEADLINE_S = 120.0   # 一次转写最多等多久(手机那头 180 秒)
MAX_ITEM_S = 30           # 一段最长(节点的 max_item_sec)
FAST_S = 3.0              # 7.5 的"估计 3 秒内能回";长的按 0.25 × 音频秒数放宽
PER_PERSON = 4            # 每个成员同时最多几段在等(9.7)
TOTAL = 16                # 整台电脑
FAILS_ABSENT = 3
BACKOFF_MIN_S, BACKOFF_MAX_S = 30.0, 300.0
REJECTED_RETRY_S = 300.0
REPROBE_ON_REQUEST_S = 1.0       # 节点不在时,有人来转写就当场再看(回环上连不上只要几毫秒);最多一秒一次
BAD_ENGINE_S = 30.0              # 节点说某个引擎不能用(503)以后,最多这么久不挑它;看节点看到它好好的就提早解开
BAD_ENGINE_REPROBE_S = 5.0       # ……并且这么久以后再看一次节点(工作进程重启通常几秒)
ACTIVE_PROBE_S, IDLE_PROBE_S, ACTIVE_WINDOW_S = 60.0, 600.0, 600.0
ENGINES_EVERY_S = 300.0          # 节点的 /v1/engines 多久重拿一次(能力变了就马上拿;K4)
STATE_EVERY_S = 10.0
SLOT_POLL_S = 0.02
DEFAULT_RTF = 0.2

REASONS = ("speech_off", "no_nodes", "node_unreachable", "node_rejected", "no_engine", "engine_error", "timeout", "node_error")
DETAIL = {
    "speech_off": "speech is switched off on this computer",
    "no_nodes": "no speech node is set up on this computer",
    "node_unreachable": "the speech node is not running or cannot be reached",
    "node_rejected": "the speech node does not accept this computer's key; enrol it again",
    "no_engine": "the speech node has no usable engine",
    "engine_error": "the speech engine failed on this audio",
    "timeout": "the speech engine did not finish in time",
    "node_error": "the speech node answered something unexpected",
}


class Unavailable(Exception):
    """没有能用的引擎 → 503 engine_unavailable(reason 是 REASONS 里的一个)。"""

    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


class Busy(Exception):
    """入口排满了,或者节点一直说忙 → 429 + Retry-After。"""

    def __init__(self, retry_after: int):
        super().__init__(f"busy {retry_after}")
        self.retry_after = retry_after


@dataclass
class Transcript:
    text: str
    lang: str
    engine: str          # 引擎 id(sensevoice-small)
    engine_key: str      # 引擎键(sensevoice-small@c71f0ce00bec+int8+1a2b)


@dataclass
class Engine:
    id: str
    key: str
    q: float
    rtf: float
    langs: list[str]
    max_item_s: int
    available: bool
    test: bool
    disk_clean: str


@dataclass
class NodeState:
    rec: NodeRecord
    state: str = "unknown"
    since: float = field(default_factory=time.time)
    reason: str | None = None
    fails: int = 0
    last_probe: float = 0.0            # time.monotonic()
    next_probe: float = 0.0
    last_ok_at: int | None = None      # 毫秒(给人看)
    caps: dict | None = None
    caps_hash: str = ""
    paused: dict = field(default_factory=dict)
    live_inflight: int = 0
    inflight_s: float = 0.0            # 我们在它那里 live 作业的音频秒数
    busy_until: float = 0.0
    probing: bool = False
    cancelled_all: bool = False
    bad_engines: dict = field(default_factory=dict)   # 引擎键 → 到什么时候(time.monotonic())之前不挑它
    engines_report: dict | None = None                # 节点的 /v1/engines(目录里每个引擎在这台节点上的样子;只有编号和数)
    engines_at: float = 0.0
    engines_hash: str = ""

    @property
    def live_limit(self) -> int:
        try:
            return max(1, int(((self.caps or {}).get("limits") or {}).get("maxLive") or 4))
        except (TypeError, ValueError):
            return 4

    def set_state(self, state: str, reason: str | None = None) -> None:
        if state != self.state:
            self.state = state
            self.since = time.time()
        self.reason = reason


def _now_ms() -> int:
    return int(time.time() * 1000)


def _lang_ok(lang: str, langs: list) -> bool:
    if lang in ("", "auto"):
        return True
    want = lang.split("-")[0].lower()
    return any(isinstance(x, str) and x.split("-")[0].lower() == want for x in langs or [])


class Admission:
    """入口把关:每个成员同时最多 PER_PERSON 段、整台电脑最多 TOTAL 段在等。只是计数(线程锁),和事件循环无关。"""

    def __init__(self, per_person: int = PER_PERSON, total: int = TOTAL, on_busy=None):
        self.per_person = per_person
        self.total = total
        self.on_busy = on_busy         # 排满了回 429 时叫一下(算进 aac speech status 的"429 N 次")
        self._lock = threading.Lock()
        self._by: dict[str, int] = {}
        self._n = 0
        self.avg_s = 2.0               # 最近的转写平均多久(估 Retry-After)

    def retry_after(self) -> int:
        return max(1, math.ceil(self.avg_s))

    @contextmanager
    def admit(self, person: str):
        with self._lock:
            full = self._n >= self.total or self._by.get(person, 0) >= self.per_person
            if not full:
                self._n += 1
                self._by[person] = self._by.get(person, 0) + 1
        if full:
            if self.on_busy is not None:
                self.on_busy()
            raise Busy(self.retry_after())
        try:
            yield
        finally:
            with self._lock:
                self._n -= 1
                self._by[person] -= 1
                if not self._by[person]:
                    del self._by[person]

    def note(self, seconds: float) -> None:
        self.avg_s = 0.8 * self.avg_s + 0.2 * max(0.1, seconds)


class Router:
    def __init__(self, book: NodeBook, data_dir: Path, enabled: bool, allow_test: bool,
                 deadline_s: float = LIVE_DEADLINE_S):
        self.book = book
        self.data_dir = Path(data_dir)
        self.enabled = enabled
        self.allow_test = allow_test
        self.deadline_s = deadline_s
        self.nodes: dict[str, NodeState] = {}
        self._lock = threading.Lock()
        self._policy_stamp = None
        self._prior: dict = {}
        self.live_pin: str | None = None
        self.suspicious_share: dict = {}       # 引擎 → 最近 1000 段里可疑的比例(重转工作填;页面上显示)
        self.started_at = _now_ms()
        self.last_request = 0.0            # time.monotonic()
        self.last_repass = 0.0             # 重转上次来挑节点(它在用时节点看得勤一点)
        self.counts = {"ok": 0, "busy429": 0, "unavailable": {}}
        self._state_written = 0.0
        self._state_lock = threading.Lock()

    # ---- 名单和先验表 ----
    def _sync(self) -> list[NodeState]:
        recs = {r.id: r for r in self.book.active()}
        with self._lock:
            for nid in list(self.nodes):
                if nid not in recs:
                    del self.nodes[nid]
            for nid, rec in recs.items():
                ns = self.nodes.get(nid)
                if ns is None:
                    self.nodes[nid] = NodeState(rec=rec)
                elif ns.rec.key != rec.key or ns.rec.addresses != rec.addresses:
                    # 重新登记 / 换了地址:看到的状态从头算。还是同一个对象:在算的作业放位子时(_release)
                    # 放的就是这里的计数,不会留下放不掉的位子
                    ns.rec = rec
                    ns.set_state("unknown")
                    ns.fails, ns.last_probe, ns.next_probe, ns.last_ok_at = 0, 0.0, 0.0, None
                    ns.caps, ns.caps_hash, ns.paused, ns.busy_until = None, "", {}, 0.0
                    ns.bad_engines.clear()
                else:
                    ns.rec = rec
            return list(self.nodes.values())

    def prior(self) -> dict:
        """policy.json 里的先验覆盖(按修改时间重读);同时记下 live.engine(实时引擎钉住的那个,B.8)。"""
        p = self.data_dir / "speech" / "policy.json"
        try:
            st = p.stat()
            stamp = (st.st_mtime_ns, st.st_size)
        except FileNotFoundError:
            stamp = None
        if stamp != self._policy_stamp:
            self._policy_stamp = stamp
            self._prior = {}
            self.live_pin = None
            if stamp is not None:
                try:
                    d = json.loads(p.read_text())
                    for k, v in (d.get("prior") or {}).items():
                        if isinstance(k, str) and isinstance(v, (int, float)) and not isinstance(v, bool):
                            self._prior[k] = float(v)
                    lp = (d.get("live") or {}).get("engine")
                    self.live_pin = lp if isinstance(lp, str) and lp != "auto" else None
                except (OSError, ValueError, AttributeError) as e:
                    log.warning("policy.json 读不了(%s):用内置的先验表", type(e).__name__)
        return self._prior

    # ---- 看节点 ----
    def _client(self, ns: NodeState) -> SpeechClient:
        return SpeechClient(ns.rec, allow_test=self.allow_test)

    async def probe(self, ns: NodeState) -> None:
        """看一次:状态,再能力(节点的管事的进程直接答,不等推理)。同一个节点同时只看一次,别的等它看完。"""
        with self._lock:
            if ns.probing:
                wait = True
            else:
                ns.probing = True
                wait = False
        if wait:
            t0 = time.monotonic()
            while ns.probing and time.monotonic() - t0 < 10:
                await asyncio.sleep(SLOT_POLL_S)
            return
        try:
            await self._probe(ns)
        finally:
            ns.probing = False
            self._write_state()

    async def _probe(self, ns: NodeState) -> None:
        now = time.monotonic()
        ns.last_probe = now
        c = self._client(ns)
        try:
            st = await c.status()
            caps = await c.capabilities()
        except NodeRejected:
            if ns.state != "rejected":
                log.warning("语音节点 %s 不认这台电脑的钥匙(要重新登记)", ns.rec.name)
            ns.set_state("rejected", "node_rejected")
            ns.next_probe = now + REJECTED_RETRY_S
            return
        except SealRequired:
            ns.set_state("rejected", "seal_required")
            ns.next_probe = now + REJECTED_RETRY_S
            return
        except Exception as e:  # noqa: BLE001  Transport 之外的(回的不是 JSON 等)也当看不到
            self._failed(ns, type(e).__name__ if not hasattr(e, "code") else e.code)
            return
        if not isinstance(caps.get("asr"), list):
            self._failed(ns, "bad_capabilities")
            return
        h = hashlib.sha256(json.dumps(caps.get("asr"), sort_keys=True).encode()).hexdigest()[:16]
        # 看到节点好好的:先前说不能用的引擎都解开(工作进程重启以后能力和原来一模一样,不能只在能力变了时才解开)。
        # 还不能用的,节点在能力里标 available: false(排在后面),交上去它再回 503 就再挡一会儿
        ns.bad_engines.clear()
        was = ns.state
        if "engines" in (caps.get("features") or []) and (h != ns.engines_hash or now - ns.engines_at >= ENGINES_EVERY_S
                                                          or ns.engines_report is None):
            try:
                rep = await c.get_json("/v1/engines")
                if isinstance(rep.get("engines"), list):
                    ns.engines_report, ns.engines_at, ns.engines_hash = rep, now, h
            except Exception as e:  # noqa: BLE001  拿不到引擎表不影响转写
                log.info("语音节点 %s 的引擎表拿不到(%s)", ns.rec.name, getattr(e, "code", type(e).__name__))
        ns.caps, ns.caps_hash = caps, h
        ns.paused = st.get("paused") if isinstance(st.get("paused"), dict) else {}
        ns.fails = 0
        ns.last_ok_at = _now_ms()
        if not ns.cancelled_all:
            # 前门刚起来(8.7):它以前交的作业没人等了,叫节点全取消。只做一次,节点恢复时不再做(重起的节点本来就没有作业)
            ns.cancelled_all = True
            await c.cancel(all_jobs=True)
            log.info("语音节点 %s:前门起来后第一次看到它,叫它取消这台电脑以前交的作业", ns.rec.name)
        ns.set_state("paused" if ns.paused.get("live") else "available")
        active = now - self.last_request < ACTIVE_WINDOW_S or now - self.last_repass < ACTIVE_WINDOW_S
        ns.next_probe = now + (ACTIVE_PROBE_S if active else IDLE_PROBE_S)
        if was != ns.state:
            log.info("语音节点 %s:%s(引擎 %d 个)", ns.rec.name, ns.state, len(caps.get("asr") or []))

    def _failed(self, ns: NodeState, code: str) -> None:
        now = time.monotonic()
        ns.fails += 1
        if ns.fails >= FAILS_ABSENT:
            if ns.state != "absent":
                log.warning("语音节点 %s 不在(连着 %d 次看不到,%s)", ns.rec.name, ns.fails, code)
            ns.set_state("absent", "node_unreachable")
            ns.next_probe = now + min(BACKOFF_MAX_S, BACKOFF_MIN_S * 2 ** (ns.fails - FAILS_ABSENT))
        else:
            ns.reason = "node_unreachable"
            ns.next_probe = now + 5.0
        ns.last_probe = now

    async def probe_due(self) -> None:
        now = time.monotonic()
        for ns in self._sync():
            if now >= ns.next_probe:
                await self.probe(ns)

    async def _refresh_for_request(self, states: list[NodeState]) -> None:
        now = time.monotonic()
        for ns in states:
            if ns.state == "unknown" or (ns.state in ("absent",) and now - ns.last_probe >= REPROBE_ON_REQUEST_S) \
                    or (ns.state != "rejected" and ns.fails and now - ns.last_probe >= REPROBE_ON_REQUEST_S) \
                    or (ns.state != "rejected" and ns.bad_engines and now >= ns.next_probe):
                await self.probe(ns)

    # ---- 候选 ----
    def engines_of(self, ns: NodeState, lang: str, live: bool = False) -> list[Engine]:
        caps = ns.caps or {}
        feats = caps.get("features") or []
        seal = caps.get("seal") or {}
        if not ("asr.batch" in feats or "asr.now" in feats):
            return []
        if seal.get("unsealed") is not True or seal.get("required") is True or not may_send_unsealed(ns.rec):
            return []
        overrides = self.prior()
        lim_item = (caps.get("limits") or {}).get("maxItemSec")
        now = time.monotonic()
        out = []
        slow: list[str] = []
        for e in caps.get("asr") or []:
            if not isinstance(e, dict):
                continue
            eid, key = e.get("id"), e.get("key")
            if not isinstance(eid, str) or not isinstance(key, str) or not split_engine_key(key) or not key.startswith(eid + "@"):
                continue
            if e.get("selfTest") != "ok" or e.get("diskClean") != "verified":
                continue
            test = bool(e.get("test"))
            if test and not self.allow_test:
                continue
            if not _lang_ok(lang, e.get("langs") or []):
                continue
            if ns.bad_engines.get(key, 0.0) > now:
                continue
            no_live = live and e.get("liveWorker") is False
            sp = e.get("speed") or {}
            rtf = sp.get("workRtf") or sp.get("rtf") or DEFAULT_RTF
            try:
                rtf = max(0.001, float(rtf))
            except (TypeError, ValueError):
                rtf = DEFAULT_RTF
            # 一段最长:引擎自己说的和节点的上限(limits.maxItemSec,节点按它回 413)取小的
            mis = MAX_ITEM_S
            for v in (e.get("maxItemSec"), lim_item):
                try:
                    if v is not None and not isinstance(v, bool) and int(v) > 0:
                        mis = min(mis, int(v))
                except (TypeError, ValueError, OverflowError):
                    pass
            if no_live:
                slow.append(eid)
            out.append(Engine(id=eid, key=key, q=TEST_Q if test else float(prior_q(eid, UNKNOWN_Q, overrides)), rtf=rtf,
                              langs=list(e.get("langs") or []), max_item_s=max(1, mis),
                              available=e.get("available") is not False, test=test,
                              disk_clean=str(e.get("diskClean"))))
        if live and slow and len(slow) < len(out):
            # 有 live 工作进程的引擎在:没有的(FireRed 这种重的)不给实时转写,不然手机要等在一段 30 秒的 bulk 后面(B.8)。
            # 节点上一个 live 工作进程都没有(配置里关了)时都留着:live 作业照样由主工作进程做
            out = [e for e in out if e.id not in slow]
        return out

    def candidates(self, lang: str, audio_s: float, exclude: set | None = None,
                   healthy_only: bool = False) -> list[tuple[NodeState, Engine, float]]:
        exclude = exclude or set()
        rows = []
        now = time.monotonic()
        with self._lock:
            states = list(self.nodes.values())
        for ns in states:
            if ns.state not in ("available", "paused"):     # 停着的和忙的一样:作业在节点上等(live 现在不会停)
                continue
            if healthy_only and ns.fails:
                continue
            for e in self.engines_of(ns, lang, live=True):
                if e.key in exclude:
                    continue
                est = (audio_s + ns.inflight_s) * e.rtf + (max(0.0, ns.busy_until - now))
                rows.append((ns, e, est))

        def cmp(a, b):
            qa, qb = a[1].q, b[1].q
            if abs(qa - qb) > TIE * max(qa, qb):
                return -1 if qa < qb else 1
            ka = (not a[1].available, a[2], a[0].rec.name)
            kb = (not b[1].available, b[2], b[0].rec.name)
            return (ka > kb) - (ka < kb)

        rows.sort(key=functools.cmp_to_key(cmp))
        self.prior()
        if self.live_pin:                       # 实时引擎钉住了一个、它能用:它排第一(B.8)
            pinned = [r for r in rows if r[1].id == self.live_pin]
            if pinned:
                rows = pinned + [r for r in rows if r[1].id != self.live_pin]
                return rows
        limit = max(FAST_S, 0.25 * audio_s)
        first = next((r for r in rows if r[2] <= limit), None)
        if first is None and rows:
            first = min(rows, key=lambda r: r[2])     # 都慢:挑估得最快的。慢不是 503
        if first is not None:
            rows.remove(first)
            rows.insert(0, first)
        return rows

    def _why_none(self, states: list[NodeState]) -> str:
        if any(ns.state in ("available", "paused") for ns in states):
            return "no_engine"
        if states and all(ns.state == "rejected" for ns in states):
            return "seal_required" if all(ns.reason == "seal_required" for ns in states) else "node_rejected"
        if any(ns.state == "rejected" for ns in states) and not any(ns.state == "absent" or ns.fails for ns in states):
            return "node_rejected"
        return "node_unreachable"

    def summary(self) -> dict:
        """给 /health:现在有人等着转写时会用的引擎;不现查节点。"""
        if not self.enabled:
            return {"engine": "none", "ready": False}
        try:
            rows = self.candidates("auto", 0.0, healthy_only=True)    # 上一次联系失败了的不算
        except Exception:  # noqa: BLE001
            rows = []
        return {"engine": rows[0][1].id, "ready": True} if rows else {"engine": "none", "ready": False}

    # ---- 位子 ----
    async def _slot(self, ns: NodeState, eng: Engine, audio_s: float, deadline: float) -> None:
        while True:
            with self._lock:
                if ns.live_inflight < ns.live_limit and time.monotonic() >= ns.busy_until:
                    ns.live_inflight += 1
                    ns.inflight_s += audio_s
                    return
            now = time.monotonic()
            if now >= deadline:
                # 一直没等到位子:还没交给节点,节点只是忙 → 429 + Retry-After(7.5),不算引擎超时
                with self._lock:
                    wait = max(ns.busy_until - now, ns.inflight_s * eng.rtf / max(1, ns.live_limit), 1.0)
                raise Busy(max(1, min(300, math.ceil(wait))))
            await asyncio.sleep(SLOT_POLL_S)

    def _release(self, ns: NodeState, audio_s: float) -> None:
        with self._lock:
            ns.live_inflight = max(0, ns.live_inflight - 1)
            ns.inflight_s = max(0.0, ns.inflight_s - audio_s)

    # ---- 转写一段 ----
    async def transcribe(self, pcm: bytes, duration_ms: int, lang: str) -> Transcript:
        try:
            t = await self._transcribe(pcm, duration_ms, lang)
        except Unavailable as u:
            with self._lock:
                self.counts["unavailable"][u.reason] = self.counts["unavailable"].get(u.reason, 0) + 1
            self._write_state(throttle=True)
            raise
        except Busy:
            self.note_busy()
            raise
        with self._lock:
            self.counts["ok"] += 1
        self._write_state(throttle=True)
        return t

    async def _transcribe(self, pcm: bytes, duration_ms: int, lang: str) -> Transcript:
        if not self.enabled:
            raise Unavailable("speech_off")
        self.last_request = time.monotonic()
        states = self._sync()
        if self.book.error or not states:
            raise Unavailable("no_nodes")
        await self._refresh_for_request(states)
        audio_s = len(pcm) / 32000
        deadline = time.monotonic() + self.deadline_s
        tried: set[str] = set()
        reason: str | None = None
        busy_retried = unknown_retried = False
        while True:
            cands = self.candidates(lang, audio_s, exclude=tried)
            if not cands or len(tried) >= 2:                  # 最多试两个引擎
                r = reason or self._why_none(states)
                raise Unavailable("no_engine" if r == "seal_required" else r)
            ns, eng, _est = cands[0]
            await self._slot(ns, eng, audio_s, deadline)
            try:
                items = split_items(pcm, eng.max_item_s)
                res = await self._client(ns).run_live(eng.key, items, {"lang": lang or "auto"}, deadline)
            except NodeBusy as b:
                ns.busy_until = time.monotonic() + b.retry_after
                if not busy_retried and deadline - time.monotonic() > b.retry_after + 1:
                    busy_retried = True
                    continue                                  # 等到 Retry-After 再试同一个(_slot 等 busy_until)
                raise Busy(b.retry_after)
            except UnknownEngine:
                if not unknown_retried:
                    unknown_retried = True
                    await self.probe(ns)                      # 能力变了(节点换了引擎):重看一次再挑
                    continue
                tried.add(eng.key)
                reason = "no_engine"
                continue
            except EngineUnavailable:
                # 一会儿不挑它(最多 BAD_ENGINE_S;下次看到节点好好的就解开),几秒后再看一次节点
                now = time.monotonic()
                ns.bad_engines[eng.key] = now + BAD_ENGINE_S
                ns.next_probe = min(ns.next_probe, now + BAD_ENGINE_REPROBE_S)
                tried.add(eng.key)
                reason = "no_engine"
                continue
            except NodeRejected:
                ns.set_state("rejected", "node_rejected")
                ns.next_probe = time.monotonic() + REJECTED_RETRY_S
                log.warning("语音节点 %s 不认这台电脑的钥匙(要重新登记)", ns.rec.name)
                tried.add(eng.key)
                reason = "node_rejected"
                continue
            except SealRequired:
                tried.add(eng.key)
                reason = "no_engine"
                continue
            except Transport as t:
                self._failed(ns, t.code)
                tried.add(eng.key)
                reason = "node_unreachable"
                log.info("语音节点 %s 连不上(%s)", ns.rec.name, t.code)
                continue
            except JobFailed as f:
                raise Unavailable("timeout" if f.code == "timeout" else "engine_error")
            except (BadResult, TooLarge) as e:
                log.warning("语音节点 %s 回的结果不对(%s):不用", ns.rec.name, e.code)
                raise Unavailable("node_error")
            finally:
                self._release(ns, audio_s)
            ns.fails = 0
            order = sorted(res)
            text = join_texts([res[n]["text"] for n in order])
            sizes = [len(p) for p in items]
            by_lang: dict[str, int] = {}
            for n in order:
                if res[n]["lang"]:
                    by_lang[res[n]["lang"]] = by_lang.get(res[n]["lang"], 0) + sizes[n]
            out_lang = max(by_lang, key=by_lang.get) if by_lang else (lang or "auto")
            return Transcript(text=text, lang=out_lang, engine=eng.id, engine_key=eng.key)

    def note_busy(self) -> None:
        """回了一次 429(节点一直忙、等不到位子,或者入口排满了)。"""
        with self._lock:
            self.counts["busy429"] += 1
        self._write_state(throttle=True)

    # ---- 归档重转和网页用的(计划 B.6、B.8、D.3;不现查节点,用上一次看到的) ----
    def repass_target(self, engine_id: str | None, node_id: str | None = None, lane: str = "bulk") -> tuple:
        """(节点, 引擎键, 实时率, 一段最长秒数, 原因)。钉住的引擎在哪个能用的节点上(本机的先);没有就 (None, …, 原因):
        engine_unavailable(**不换别的引擎**:钉住的是 jet 选的,§G #5)、paused_battery(节点用电池,这一档停着)、no_nodes。"""
        self.last_repass = time.monotonic()
        if not engine_id:
            return None, None, None, None, "off"
        if not self.enabled:
            return None, None, None, None, "speech_off"
        states = self._sync()
        if not states:
            return None, None, None, None, "no_nodes"
        paused = False
        for ns in sorted(states, key=lambda n: (not n.rec.local, n.rec.name)):
            if node_id and ns.rec.id != node_id:
                continue
            if ns.state not in ("available", "paused"):
                continue
            for e in self.engines_of(ns, "auto"):
                if e.id != engine_id or e.test:
                    continue
                if (ns.paused or {}).get(lane):
                    paused = True
                    continue
                return ns, e.key, e.rtf, e.max_item_s, None
        return None, None, None, None, "paused_battery" if paused else "engine_unavailable"

    def nodes_view(self) -> list[dict]:
        """网页上的节点:编号、名字、本机不本机、状态、哪几档停着、硬件(只有那几项)。"""
        out = []
        for ns in self._sync():
            hw = (ns.caps or {}).get("hardware") or (ns.engines_report or {}).get("hardware")
            out.append({"id": ns.rec.id, "name": ns.rec.name, "local": bool(ns.rec.local), "state": ns.state,
                        "paused": sorted(k for k, v in (ns.paused or {}).items() if v),
                        "hardware": {k: hw.get(k) for k in ("cpu", "threads", "ramGb", "gpus")} if isinstance(hw, dict) else None})
        return out

    def engines_view(self) -> list[dict]:
        """每个节点上目录里的每个引擎(节点的 /v1/engines;老节点没有它就从 /v1/capabilities 拼),加上节点编号、
        能不能用(usable:状态 ok、测过不落盘、不是占位引擎)、可疑的比例。只有编号和数。"""
        rows = []
        for ns in self._sync():
            # 重转、实时真正会用的(engines_of:封不封、能不能不封着发、一会儿不能用的、语言):页面的 usable 和工作对得上
            fit = {e.id for e in self.engines_of(ns, "auto") if not e.test} if ns.caps else set()
            rep = ns.engines_report if isinstance(ns.engines_report, dict) else None
            caps_by_id = {e.get("id"): e for e in (ns.caps or {}).get("asr") or [] if isinstance(e, dict)}
            if rep is not None:
                src = [dict(r) for r in rep.get("engines") or [] if isinstance(r, dict) and r.get("id")]
            else:
                src = []
                for e in caps_by_id.values():
                    if e.get("test"):
                        continue
                    sp = e.get("speed") or {}
                    rtf = sp.get("workRtf") if sp.get("workRtf") is not None else sp.get("rtf")
                    src.append({"id": e.get("id"), "configured": True, "state": "ok", "reason": None, "device": e.get("device"),
                                "liveWorker": e.get("liveWorker"), "diskClean": e.get("diskClean"), "key": e.get("key"),
                                "rtf": {"value": rtf, "source": sp.get("rtfKind") or ("work" if sp.get("workRtf") is not None
                                                                                       else "bench")} if rtf else None,
                                "speed": {k: sp.get(k) for k in ("peakRssMb", "threads")} if sp else None})
            for r in src:
                cap = caps_by_id.get(r.get("id")) or {}
                r["node"] = ns.rec.id
                ok_node = ns.state in ("available", "paused")
                r["usable"] = bool(ok_node and r.get("state") == "ok" and (r.get("diskClean") or cap.get("diskClean")) == "verified"
                                   and cap.get("selfTest") == "ok" and not cap.get("test") and r.get("id") in fit)
                if r.get("id") in self.suspicious_share:
                    r["suspiciousShare"] = self.suspicious_share[r["id"]]
                rows.append(r)
        return rows

    # ---- state.json ----
    def state(self) -> dict:
        with self._lock:
            nodes = {}
            for nid, ns in self.nodes.items():
                engines = []
                for e in self.engines_of(ns, "auto") if ns.caps else []:
                    engines.append({"id": e.id, "key": e.key, "prior": e.q, "workRtf": e.rtf, "diskClean": e.disk_clean})
                skipped = []
                for e in (ns.caps or {}).get("asr") or []:
                    if isinstance(e, dict) and e.get("key") not in {x["key"] for x in engines}:
                        skipped.append({"id": e.get("id"), "key": e.get("key"), "selfTest": e.get("selfTest"),
                                        "diskClean": e.get("diskClean"), "test": bool(e.get("test"))})
                nodes[nid] = {"name": ns.rec.name, "state": ns.state, "since": int(ns.since * 1000), "reason": ns.reason,
                              "fails": ns.fails, "lastOkAt": ns.last_ok_at, "liveInflight": ns.live_inflight,
                              "liveLimit": ns.live_limit, "engines": engines, "notUsed": skipped}
            return {"at": _now_ms(), "speech": self.enabled, "allowTest": self.allow_test, "startedAt": self.started_at,
                    "nodes": nodes, "counts": json.loads(json.dumps(self.counts))}

    def _write_state(self, throttle: bool = False) -> None:
        now = time.monotonic()
        if throttle and now - self._state_written < STATE_EVERY_S:
            return
        self._state_written = now
        try:
            text = json.dumps(self.state(), ensure_ascii=False) + "\n"
            d = self.data_dir / "speech"
            with self._state_lock:                       # 几个线程(TestClient)一起写时临时文件名一样
                d.mkdir(mode=0o700, parents=True, exist_ok=True)
                os.chmod(d, 0o700)
                _write_private(d / "state.json", text)
        except OSError as e:
            log.warning("写 speech/state.json 失败(%s)", type(e).__name__)


class SpeechService:
    """前门用的那一面:名单、路由器、入口把关、定时看节点。"""

    def __init__(self, data_dir: Path, enabled: bool = True, allow_test: bool = False):
        self.book = NodeBook(data_dir)
        self.router = Router(self.book, data_dir, enabled, allow_test)
        self.admission = Admission(on_busy=self.router.note_busy)
        self._task: asyncio.Task | None = None

    @property
    def enabled(self) -> bool:
        return self.router.enabled

    def nodes_count(self) -> int:
        return len(self.book.active())

    async def start(self) -> None:
        if not self.enabled:
            self.router._write_state()
            return

        async def loop():
            while True:
                try:
                    await self.router.probe_due()
                except Exception as e:  # noqa: BLE001  看节点出错不能让前门停下
                    log.warning("看语音节点出错:%s", type(e).__name__)
                await asyncio.sleep(1.0)

        self._task = asyncio.create_task(loop())

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except (asyncio.CancelledError, Exception):  # noqa: BLE001
                pass
            self._task = None
        self.router._write_state()

    def admit(self, person_id: str):
        return self.admission.admit(person_id)       # 排满了回的 429 由 Admission.on_busy 算进次数

    async def transcribe(self, person_id: str, pcm: bytes, duration_ms: int, lang: str) -> Transcript:
        t0 = time.monotonic()
        try:
            return await self.router.transcribe(pcm, duration_ms, lang)
        finally:
            self.admission.note(time.monotonic() - t0)

    def summary(self) -> dict:
        return self.router.summary()
