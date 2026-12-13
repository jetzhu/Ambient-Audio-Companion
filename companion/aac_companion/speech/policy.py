"""这台电脑的语音设置:data/speech/policy.json(计划 B.7;C15 锁着改;P1 网页能改哪几项)。

    {"format": 2,
     "prior": {},                                    S4 的先验表覆盖(router.py 按修改时间重读)
     "repass": {"enabled": false, "engine": null, "node": null,
                "padMs": 2000, "padBeforeMs": null, "padAfterMs": null, "padCap": "midpoint", "merge": "none",
                "carryIn": true, "carryInGapMs": 2000, "carryInMaxMs": 0,
                "levelDbfs": -20, "maxGainDb": 50,
                "hoursPerDay": 10, "bulkDaysPerDay": 5, "overlap": "all", "members": "all", "days": null,
                "paused": false, "setAt": …, "setBy": "cli" | "web:<编号前 8 位>"},
     "live": {"engine": "auto"},
     "admins": ["<成员编号>"],
     "nodes": {"<节点编号>": {"hoursPerDay": 24}}}

**切法的几个数(放宽、封顶、合并、跨切片接上、音量)的默认值来自 reports/Re-pass padding study.md(2026-12-13,jet 的归档
12-08 到 12-12,只看时间和数)**:
- `padMs = 2000`,前后一样(`padBeforeMs`/`padAfterMs` 是空的就用 padMs),能设 0–3000。手机的句子大多首尾相接(87.5 % 的
  句尾正好是下一句的句头),所以放宽只在有空隙的地方起作用;在有人声越过句子边上的地方,2 秒够到声音结束的约三分之二,1 秒约一半。
- `padCap = "midpoint"`:放宽到和**有字的**邻句之间空隙的中点为止,段和段不重叠(一段对一句,FireRed 经 sherpa 没有时间戳,
  合起来的分不回去)。`"none"` = 不封顶、可以重叠:研究里重叠只是把邻句的字重复一遍(1.7 % → 10.6 % → 17.6 %),丢的字不变,
  不推荐,只留着做比较。
- `merge = "none"`:不把短句和小空隙合成一段(空隙要么是 0 要么 ≥ 2.4 秒;合起来的长段更容易整段"塌"成三个字母)。
  这一版只认 "none"。
- `carryIn = true`:手机在切片换手时把跨过去的那一句整句记在新切片里、开头夹成 0(RecordingService.writeLiveSegment)。
  一条采集的第一句从 0 开始、同一部手机的上一条采集正好在这里结束(差不到 `carryInGapMs` = 2 秒)时,这一句的音频 =
  上一条采集从它最后一句结束到末尾那一截 + 这一条的 [0, 句尾 + 放宽];上一条的最后一句因此不往后放宽。
  `carryInMaxMs = 0` = 不限长(整截都拿;长的照样在最安静处切成 ≤ 30 秒的几段,字接回这一句)。
- `levelDbfs = -20`、`maxGainDb = 50`:每段解码前把 250 毫秒一格的响度的 p90 调到 −20 dBFS,最多放大 50 dB(远场的轻声
  FireRed 常常只回一串固定的三个字母,调了以后 36 句里从 7 句降到 2 句)。

别的:
- 出厂(没有文件):`repass.enabled = false`、`engine = null` —— 别人的电脑上什么都不发生,直到有人选了引擎。
- `node: null` = 任何能用的、有这个引擎的节点(本机的先);S7 以前只能是空的或本机节点(R5)。
- `hoursPerDay` 0.5–24(§18 #19):本机节点每天给重转多少小时;`bulkDaysPerDay`:每天最多新开几天的旧日子(7.6、C6,
  限住每天要重写几天的笔记)。`overlap`:`"all"`(两部手机录同一刻,各转各的,B.11);`"best"` 留着。
- `members`:`"all"` 或者成员编号的列表(C11 先拿一个人试);`days`:空的 = 不限,数字 = 只转最近这么多天(试一天)。
- `paused`:`aac speech repass pause|resume`。
- `live.engine`:`"auto"` 或者一个有 live 工作进程的引擎(B.8)。
- `admins`:能在网页上改这几项的成员(D.1)。只在电脑上用命令改。
- `Policy.load()` 读不了、或者哪一项不对:那一项用默认的,一行日志(只有异常的类型名)。
- `Policy.update(data_dir, fn, by)`:`fcntl.flock` 锁住 data/speech/policy.lock,重读,`fn` 只改它要改的几项,验过以后整个换掉
  (先写临时文件再改名,0600)。网页和命令行在两个进程里改也不会互相盖掉(C15)。
文件里只有设置和成员编号,没有任何记录内容。
"""
from __future__ import annotations

import copy
import json
import logging
import math
import os
import time
from contextlib import contextmanager
from pathlib import Path

try:
    import fcntl
except ImportError:                     # Windows:不锁(这台电脑上只有一个前门、命令很少同时改)
    fcntl = None  # type: ignore[assignment]

log = logging.getLogger("aac.speech.policy")

FORMAT = 2
PAD_RANGE = (0, 3000)
HOURS_RANGE = (0.5, 24.0)
CAPS = ("midpoint", "none")
MERGES = ("none",)
OVERLAPS = ("all", "best")

DEFAULT_REPASS = {
    "enabled": False, "engine": None, "node": None,
    "padMs": 2000, "padBeforeMs": None, "padAfterMs": None, "padCap": "midpoint", "merge": "none",
    "carryIn": True, "carryInGapMs": 2000, "carryInMaxMs": 0,
    "levelDbfs": -20.0, "maxGainDb": 50.0,
    "hoursPerDay": 10.0, "bulkDaysPerDay": 5, "overlap": "all", "members": "all", "days": None,
    "paused": False, "setAt": None, "setBy": None,
}
DEFAULT_LIVE = {"engine": "auto"}


def _is_num(v) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def _engine_id(v) -> bool:
    return isinstance(v, str) and 1 <= len(v) <= 64 and all(c.isalnum() or c in "._-" for c in v)


# 每一项:(能不能收, 收下来怎么存)
def _int_in(lo, hi):
    return (lambda v: _is_num(v) and int(v) == v and lo <= v <= hi), int


def _float_in(lo, hi):
    return (lambda v: _is_num(v) and lo <= v <= hi), float


def _opt(check_conv):
    ok, conv = check_conv
    return (lambda v: v is None or ok(v)), (lambda v: None if v is None else conv(v))


CHECKS = {
    "enabled": ((lambda v: isinstance(v, bool)), bool),
    "engine": ((lambda v: v is None or _engine_id(v)), lambda v: v),
    "node": ((lambda v: v is None or (isinstance(v, str) and 1 <= len(v) <= 64 and v.isalnum())), lambda v: v),
    "padMs": _int_in(*PAD_RANGE),
    "padBeforeMs": _opt(_int_in(*PAD_RANGE)),
    "padAfterMs": _opt(_int_in(*PAD_RANGE)),
    "padCap": ((lambda v: v in CAPS), str),
    "merge": ((lambda v: v in MERGES), str),
    "carryIn": ((lambda v: isinstance(v, bool)), bool),
    "carryInGapMs": _int_in(0, 10_000),
    "carryInMaxMs": _int_in(0, 3_600_000),
    "levelDbfs": _float_in(-40.0, -6.0),
    "maxGainDb": _float_in(0.0, 60.0),
    "hoursPerDay": _float_in(*HOURS_RANGE),
    "bulkDaysPerDay": _int_in(1, 60),
    "overlap": ((lambda v: v in OVERLAPS), str),
    "members": ((lambda v: v == "all" or (isinstance(v, list) and len(v) <= 64 and all(isinstance(x, str) and 1 <= len(x) <= 64
                                                                                       for x in v))), lambda v: v if v == "all" else list(v)),
    "days": _opt(_int_in(1, 3650)),
    "paused": ((lambda v: isinstance(v, bool)), bool),
    "setAt": ((lambda v: v is None or _is_num(v)), lambda v: None if v is None else int(v)),
    "setBy": ((lambda v: v is None or (isinstance(v, str) and len(v) <= 40)), lambda v: v),
}


class PolicyError(ValueError):
    """改的值不对(给命令行的一句话:哪一项)。"""


def path_of(data_dir) -> Path:
    return Path(data_dir) / "speech" / "policy.json"


class Policy:
    """读出来的设置。repass、live 是普通的 dict(键名和文件里一样,驼峰);admins 是成员编号的列表。"""

    def __init__(self, data_dir, d: dict | None = None):
        self.data_dir = Path(data_dir)
        d = d if isinstance(d, dict) else {}
        self.format = FORMAT
        self.prior = {k: float(v) for k, v in (d.get("prior") or {}).items()
                      if isinstance(k, str) and _is_num(v)} if isinstance(d.get("prior"), dict) else {}
        self.repass = self._repass(d.get("repass"))
        lv = d.get("live") if isinstance(d.get("live"), dict) else {}
        eng = lv.get("engine", "auto")
        self.live = {"engine": eng if eng == "auto" or _engine_id(eng) else "auto"}
        adm = d.get("admins")
        self.admins = [a for a in adm if isinstance(a, str) and 1 <= len(a) <= 64] if isinstance(adm, list) else []
        nodes = d.get("nodes") if isinstance(d.get("nodes"), dict) else {}
        self.nodes = {}
        for nid, v in nodes.items():
            if isinstance(nid, str) and isinstance(v, dict):
                h = v.get("hoursPerDay")
                self.nodes[nid] = {"hoursPerDay": float(h)} if _is_num(h) and HOURS_RANGE[0] <= h <= HOURS_RANGE[1] else {}

    @staticmethod
    def _repass(rp) -> dict:
        out = copy.deepcopy(DEFAULT_REPASS)
        if not isinstance(rp, dict):
            return out
        for k, v in rp.items():
            chk = CHECKS.get(k)
            if chk is None:
                continue
            ok, conv = chk
            if ok(v):
                out[k] = conv(v)
            else:
                log.warning("policy.json 的 repass.%s 不对:用默认的", k)
        return out

    # ---- 读 ----
    @classmethod
    def load(cls, data_dir) -> "Policy":
        p = path_of(data_dir)
        try:
            d = json.loads(p.read_text(encoding="utf-8"))
        except FileNotFoundError:
            d = {}
        except (OSError, ValueError) as e:
            log.warning("policy.json 读不了(%s):用出厂的设置", type(e).__name__)
            d = {}
        return cls(data_dir, d)

    def to_json(self) -> dict:
        return {"format": FORMAT, "prior": dict(self.prior), "repass": dict(self.repass), "live": dict(self.live),
                "admins": list(self.admins), "nodes": copy.deepcopy(self.nodes)}

    # ---- 算出来的 ----
    def pad_before(self) -> int:
        v = self.repass.get("padBeforeMs")
        return int(self.repass["padMs"] if v is None else v)

    def pad_after(self) -> int:
        v = self.repass.get("padAfterMs")
        return int(self.repass["padMs"] if v is None else v)

    def member_on(self, pid: str) -> bool:
        m = self.repass.get("members", "all")
        return m == "all" or pid in (m or [])

    def cut_params(self) -> dict:
        """切法的几个数(进 work_key:改了它们,做过的会按新的重做——只在有人叫 redo 时;见 repass.py)。"""
        r = self.repass
        return {"padBeforeMs": self.pad_before(), "padAfterMs": self.pad_after(), "padCap": r["padCap"], "merge": r["merge"],
                "carryIn": bool(r["carryIn"]), "carryInGapMs": int(r["carryInGapMs"]), "carryInMaxMs": int(r["carryInMaxMs"]),
                "levelDbfs": float(r["levelDbfs"]), "maxGainDb": float(r["maxGainDb"])}

    # ---- 写 ----
    def validate(self) -> None:
        for k, v in self.repass.items():
            chk = CHECKS.get(k)
            if chk is not None and not chk[0](v):
                raise PolicyError(f"repass.{k}")
        if self.repass["enabled"] and not self.repass["engine"]:
            raise PolicyError("repass.engine")
        eng = self.live.get("engine")
        if not (eng == "auto" or _engine_id(eng)):
            raise PolicyError("live.engine")
        if not isinstance(self.admins, list) or not all(isinstance(a, str) for a in self.admins):
            raise PolicyError("admins")

    @classmethod
    def update(cls, data_dir, fn, by: str = "cli") -> "Policy":
        """锁住、重读、fn(policy) 改它要改的、验、整个换掉。返回新的。fn 抛的异常原样往外抛,文件不动。"""
        p = path_of(data_dir)
        p.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        with _locked(p.with_name("policy.lock")):
            cur = cls.load(data_dir)
            before = json.dumps(cur.to_json(), sort_keys=True)
            res = fn(cur)
            new = res if isinstance(res, Policy) else cur
            new.repass = {**DEFAULT_REPASS, **new.repass}
            for k in ("padMs", "padBeforeMs", "padAfterMs", "carryInGapMs", "carryInMaxMs", "bulkDaysPerDay", "days"):
                if _is_num(new.repass.get(k)) and int(new.repass[k]) == new.repass[k]:
                    new.repass[k] = int(new.repass[k])
            new.validate()
            if json.dumps(new.to_json(), sort_keys=True) != before:
                new.repass["setAt"] = int(time.time() * 1000)
                new.repass["setBy"] = str(by)[:40]
            _write_private(p, json.dumps(new.to_json(), ensure_ascii=False, indent=1) + "\n")
            return new

    def save(self, by: str = "cli") -> "Policy":
        """整个存下这一份(验过的)。别的进程同时在改时用 update。"""
        mine = self.to_json()

        def put(p: "Policy") -> "Policy":
            q = Policy(self.data_dir, mine)
            return q
        return Policy.update(self.data_dir, put, by)


@contextmanager
def _locked(lock_path: Path):
    fd = os.open(lock_path, os.O_RDWR | os.O_CREAT, 0o600)
    try:
        if fcntl is not None:
            fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        try:
            if fcntl is not None:
                fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)


def _write_private(path: Path, text: str) -> None:
    tmp = path.with_name(path.name + f".tmp{os.getpid()}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, path)
    os.chmod(path, 0o600)
