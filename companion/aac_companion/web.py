"""网页访问(HH-15 到 HH-21,docs/household-design.md 13.4):手机不在身边时,在浏览器里提问、按天翻笔记、看出处、听录音。

- **只在本机监听**(默认 127.0.0.1:8770,AAC_COMPANION_WEB_PORT;0 = 不开)。经 Tailscale 来的由 `tailscale serve`
  转到这个口,它的名字要写进 AAC_COMPANION_WEB_HOSTS;别的 Host 一律不认(防 DNS rebinding)。
- **登录**:口令(浏览器里先算好 auth,电脑见不到口令)+ 第二道验证(验证器动态码,或者发到本人邮箱的 8 位码);
  或者一个抄写码(一次性,不要第二道);或者一把通行密钥(每次本人验证,不要第二道,passkey.py)。
  第二道填错了不用重输口令(同一次登录最多错 5 次),试错节奏照算。
- **加通行密钥**:要已经登录着,还要手机上给的 8 位加钥匙码(webauth.py)。网页上别的凭据都改不了。
  名字不对、口令不对、码不对,一律"登录不成功"。试错有上限(webauth.py)。
- **会话**:cookie 里一个随机号,服务器内存里记着;15 分钟不动、或者满 8 小时就失效;"所有浏览器都登出"、作废浏览器、
  关掉网页访问,都让已有的会话失效。重启以后都要重新登录。
- **只看和问**:没有改设置、忘掉、抹掉、导出、管理的接口。两个例外,都要在再确认(STEPUP_S,5 分钟)以内:
  加手机(上面),和**语音**:管理员(policy.json 的 admins;没设 admins 而这台电脑只有一个成员时就是这个人)可以改电脑的
  重转引擎、开关重转、放宽的毫秒数(padMs)、每天的小时数(hoursPerDay)、实时引擎,可以叫节点量一次速度。这些都不把数据
  送出这台电脑,所以经 Tailscale 来的也可以。**只能在电脑上用命令改的**:重转用哪个节点(repass.node)、管理员名单、
  哪些成员重转(members)、重做(redo)、撤回(revert)。别的设置照旧不能在网页上改。每次改都记进本人的登录记录,
  并给每个管理员发信(设了邮箱、配了发信账户的)。家里一共录了多少小时这类数(两条线)只给管理员看。
- 每个响应:不缓存、不带来源、不许被嵌进别的页面、脚本和样式只能来自本机(CSP)。改状态的请求要带 X-AAC 头,
  Origin 要是自己(加上 SameSite=Strict 的 cookie,别的网站带不过来)。
- 日志里只有成员编号的开头、事件和数量;没有问题、回答、口令、码。
"""
from __future__ import annotations

import asyncio
import dataclasses
import importlib
import inspect
import logging
import math
import os
import secrets
import time
import uuid
from dataclasses import dataclass, field
from datetime import date, timedelta
from pathlib import Path

from cryptography.exceptions import InvalidTag
from fastapi import FastAPI, Request
from fastapi.responses import FileResponse, JSONResponse, Response

from . import oggfix
from . import recordtools as rt
from . import timeresolve as tr
from . import passkey as pk
from .replylimits import PATH_WEB
from .mailer import MailError, mask_address
from .webauth import EMAIL_VALID_S, PAUSE_MAX_S, WebAuth, browser_name, clean_email_code, code_mail, email_code_hash, new_email_code, pause_after

log = logging.getLogger("aac.web")

IDLE_S = 15 * 60
MAX_S = 8 * 3600
PENDING_S = 10 * 60                  # 口令对了以后,第二道验证要在 10 分钟内过(邮件码也是 10 分钟)
SECOND_TRIES = 5
STEPUP_S = 5 * 60                    # 加手机前再过一道,管 5 分钟
WEB_CODE_S = 10 * 60                 # 网页上显示的设备码(方式一)10 分钟内要用上
CHALLENGE_S = 3 * 60                 # 通行密钥的挑战:浏览器那边最多等 2 分钟,这里留 3 分钟
SESSION_COOKIE = "aac_s"
BROWSER_COOKIE = "aac_b"
UI = Path(__file__).resolve().parent / "webui"
HEADERS = {
    "Cache-Control": "no-store",
    "Pragma": "no-cache",
    "Referrer-Policy": "no-referrer",
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Cross-Origin-Opener-Policy": "same-origin",
    "Permissions-Policy": "camera=(), microphone=(), geolocation=()",
    # media-src blob::出处框把预取好的后一段录音放在页面内存里(URL.createObjectURL),从那儿放;blob: 只有本页的脚本造得出来
    "Content-Security-Policy": ("default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                                "media-src 'self' blob:; connect-src 'self'; form-action 'none'; frame-ancestors 'none'; base-uri 'none'"),
}


@dataclass
class WebSession:
    pid: str
    bid: str
    gen: int
    secure: bool
    created: float = field(default_factory=time.monotonic)
    last: float = field(default_factory=time.monotonic)
    stepup_until: float = 0.0           # 加手机前再过的那一道,到这个时候(monotonic)为止有效


@dataclass
class Pending:
    pid: str
    source: str
    at: float = field(default_factory=time.monotonic)
    tries: int = 0
    email_hash: str | None = None        # 发出去的邮件码的散列(码本身不留)
    email_at: float = 0.0


@dataclass
class Challenge:
    kind: str                            # login / register
    challenge: bytes
    rp_id: str
    origin: str
    source: str
    sid: str | None = None               # register:发起的那个会话
    at: float = field(default_factory=time.monotonic)


class AudioCache:
    """最近听的几段录音(解密并改好页时间以后的,oggfix.py),只在内存里、只放几分钟。
    浏览器打开一段录音要发好几个分段请求(先探头、再取后面、拖动),每个都解密、改一遍太费;放一会儿就扔。
    钥匙是 (成员, 录音编号, 存着的音频的 sha256):换了音频、忘掉了(sha256 没了)就对不上,旧的跟着扔掉。
    "几分钟"不靠下一次有人听录音:放进去以后事件循环上有个定时器隔一会儿扫一遍,到点的扔掉,扔空了定时器就停。
    忘掉一段、抹掉归档、成员没了时前门(server.py)叫 drop() 马上扔这个人的,不等到点。
    事件循环里用(不跨线程),不用锁。"""

    def __init__(self, entries: int = 4, ttl_s: float = 300.0, max_bytes: int = 64 << 20):
        self.entries, self.ttl_s, self.max_bytes = entries, ttl_s, max_bytes
        self.clock = time.monotonic
        self.items: dict[tuple[str, str, str], tuple[float, bytes]] = {}   # 按放进去(用到)的先后
        self.hits = self.misses = 0
        self._timer: asyncio.TimerHandle | None = None
        self._loop: asyncio.AbstractEventLoop | None = None

    def _expire(self) -> None:
        now = self.clock()
        for k in [k for k, (at, _) in self.items.items() if now - at > self.ttl_s]:
            del self.items[k]

    def _arm(self) -> None:
        """缓存里还有东西、又没有定时器:定一个(扫的间隔是放的时长的 1/5,最多多放一分钟)。不在事件循环里就不定。"""
        if not self.items:
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        if self._timer is not None and self._loop is loop:
            return                                  # 这个循环上已经定了(换了循环——只在测试里——旧的那个不会再响)
        self._loop = loop
        self._timer = loop.call_later(max(1.0, self.ttl_s / 5), self._tick)

    def _tick(self) -> None:
        self._timer = None
        self._expire()
        self._arm()

    def drop(self, pid: str, cid: str | None = None) -> int:
        """扔掉这个成员缓存着的录音(给了 cid 只扔那一段)。回扔了几段。"""
        gone = [k for k in self.items if k[0] == pid and (cid is None or k[1] == cid)]
        for k in gone:
            del self.items[k]
        return len(gone)

    def get(self, pid: str, cid: str, sha: str | None) -> bytes | None:
        self._expire()
        for k in [k for k in self.items if k[0] == pid and k[1] == cid and k[2] != sha]:
            del self.items[k]                       # 音频换了 / 忘掉了:旧的不留
        got = self.items.pop((pid, cid, sha), None) if sha else None
        if got is None:
            self.misses += 1
            return None
        self.hits += 1
        self.items[(pid, cid, sha)] = (self.clock(), got[1])   # 用到了:挪到最后、重新计时
        return got[1]

    def put(self, pid: str, cid: str, sha: str | None, blob: bytes) -> None:
        self._expire()
        if not sha or len(blob) > self.max_bytes:
            return
        self.items.pop((pid, cid, sha), None)
        self.items[(pid, cid, sha)] = (self.clock(), blob)
        while len(self.items) > self.entries or sum(len(b) for _, b in self.items.values()) > self.max_bytes:
            del self.items[next(iter(self.items))]
        self._arm()


def server_config(app, port: int):
    """网页那个口的 uvicorn 设置。proxy_headers 要关:uvicorn 默认信本机来的 X-Forwarded-*,会先把来源地址
    和 https 改掉,下面 _secure / source_of 就看不出是 tailscale serve 转来的(经 Tailscale 的 POST 都会被当成跨站拒掉)。
    这两个头只由这里自己认,而且只认来自 127.0.0.1 的。"""
    import uvicorn
    return uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning", lifespan="off", proxy_headers=False)


def page_addresses(port: int) -> list[str]:
    """给手机看的网页地址:本机那个,加上设置里经 Tailscale 的名字(tailscale serve 加的 https)。端口 0 = 网页关着。"""
    if port <= 0:
        return []
    out = [f"http://localhost:{port}"]
    for h in (os.environ.get("AAC_COMPANION_WEB_HOSTS") or "").split(","):
        h = h.strip().lower()
        if h:
            out.append(f"https://{h.removesuffix(':443')}")
    return out


def allowed_hosts(port: int) -> set[str]:
    hosts = {f"localhost:{port}", f"127.0.0.1:{port}"}
    for h in (os.environ.get("AAC_COMPANION_WEB_HOSTS") or "").split(","):
        if h.strip():
            hosts.add(h.strip().lower())
    return hosts


# ---------------------------------------------------------------- 语音:引擎表和两条线(计划 D.2、D.3;R1–R4)
# 页面上只有编号、数和引擎名;没有一个字的记录内容。
SPEECH_PAD_MS = (0, 3000)             # 放宽的毫秒数,能设的范围(B.7)
SPEECH_HOURS = (0.5, 24.0)            # 本机节点每天给重转的小时数(B.7;§18 #19)
DEFAULT_PAD_MS = 2000
DEFAULT_HOURS = 10.0
REMOTE_HOURS = 24.0                   # 别的机器上的节点没设就按一整天(E.1;每个节点自己的预算做好以前不用)
BENCH_S = (10, 300)                   # 叫节点量速度:量多少秒的音频
BENCH_SAMPLE = "public"               # 用公开的样本量(FireRed、Qwen、Whisper 在合成声音上量的数不可信)
RTF_SOURCES = ("work", "bench", "catalog-same-cpu", "catalog-other", "none")
WEB_POLICY_KEYS = {"repass": {"engine", "enabled", "padMs", "hoursPerDay"}, "live": {"engine"}}   # 网页能改的(P1)
CLI_ONLY_KEYS = {"repass": {"node", "members", "bulkDaysPerDay", "overlap"}}                        # 只能在电脑上改的


def _num(v) -> float | None:
    """是个有限的数就给 float,别的(None、布尔、字符串、NaN)给 None。"""
    if isinstance(v, bool) or not isinstance(v, (int, float)):
        return None
    return float(v) if math.isfinite(v) else None


def speech_lines(hours: dict | None, budget_h: float) -> dict | None:
    """两条线(D.2):「100% 处理」= B / 每天录的小时(在它以下的引擎每天录下的全部都转得完);「只转人声」= B / 每天
    人声加放宽的小时(手机有字的句子前后放宽、合并以后,每部手机分开算:重转真正交出去的)。B = 这个节点每天给的小时。
    最近 7 天里没有一整天的录音 → None(页面上说「至少要一天的录音」)。"""
    if not isinstance(hours, dict):
        return None
    rec = _num(hours.get("recordedHoursPerDay"))
    sp = _num(hours.get("speechHoursPerDay")) or 0.0
    days = _num(hours.get("days"))
    if not rec or rec <= 0 or (days is not None and days <= 0):
        return None
    md = hours.get("maxDay") if isinstance(hours.get("maxDay"), dict) else {}
    union = _num(hours.get("speechUnionHoursPerDay"))
    rec, sp = round(rec, 2) or rec, round(sp, 2)        # 线按页面上显示的小时数算(两者对得上;小时数很小时差一点)
    return {"days": int(days) if days is not None else None, "recordedHoursPerDay": round(rec, 2),
            "speechHoursPerDay": round(sp, 2), "speechUnionHoursPerDay": round(union, 2) if union is not None else None,
            "maxDay": {"recorded": _num(md.get("recorded")), "speech": _num(md.get("speech"))},
            "budgetHoursPerDay": budget_h, "rtfAll": round(budget_h / rec, 3),
            "rtfSpeech": round(budget_h / sp, 3) if sp > 0 else None,
            "padMs": hours.get("padMs"), "computedAt": hours.get("computedAt")}


def speech_zone(rtf: float | None, lines: dict | None, budget_h: float | None = None) -> tuple[str | None, float | None]:
    """这个实时率每天转得完多少(D.2):all = 录下的全部;speech = 有人声的部分全部;partial = 有人声的约 share。
    budget_h 是这一行那个节点的 B(不给就用 lines 里的)。不知道实时率、没有线 → (None, None)。"""
    if rtf is None or not lines:
        return None, None
    b = budget_h if budget_h is not None else lines["budgetHoursPerDay"]
    rec, sp = lines["recordedHoursPerDay"], lines["speechHoursPerDay"]
    if rtf * rec <= b:
        return "all", 1.0
    if sp <= 0 or rtf * sp <= b:
        return "speech", 1.0
    return "partial", round(min(1.0, b / (sp * rtf)), 3)


def norm_engine_row(row: dict, cat_entry: dict | None, node_cpu: str | None = None) -> dict:
    """路由器给的一行(router.engines_view(),字段跟着节点的 /v1/engines)补上目录里的名字、错误率、内存、许可,
    排序用的实时率和出处按 R1:这台量的(work、bench)> 目录里同型号 CPU 上量的 > 别的机器上的 > 没有。"""
    e = cat_entry or {}
    out = {"node": row.get("node"), "id": str(row.get("id") or ""), "name": row.get("name") or e.get("name") or row.get("id"),
           "family": row.get("family") or e.get("family"), "device": row.get("device") or e.get("device"),
           "configured": bool(row.get("configured")), "state": row.get("state") or "unknown", "reason": row.get("reason"),
           "liveWorker": bool(row.get("liveWorker"))}
    out["gpu"] = bool(row.get("gpuRequired") if row.get("gpuRequired") is not None else e.get("gpuRequired")) \
        or str(out["device"] or "").startswith("cuda")
    if isinstance(row.get("usable"), bool):
        out["usable"] = row["usable"]
    else:
        out["usable"] = out["state"] == "ok" and row.get("diskClean") in (None, "verified") and not row.get("test")
    # 实时率:节点给的 {"value", "source", …} 或者平铺的 rtf + rtfKind/rtfSource
    value, source, threads, host = None, None, None, None
    r = row.get("rtf")
    if isinstance(r, dict):
        value, source, threads, host = _num(r.get("value")), r.get("source"), r.get("threads"), r.get("host")
    elif _num(r) is not None:
        value = _num(r)
        source = row.get("rtfSource") or {"work": "work", "bench": "bench"}.get(row.get("rtfKind") or "", "work")
    if value is None and isinstance(row.get("speed"), dict) and _num(row["speed"].get("rtf")) is not None:
        value, source = _num(row["speed"]["rtf"]), row["speed"].get("rtfKind") or "bench"
        threads = row["speed"].get("threads")
    ref = row.get("rtfRef") if isinstance(row.get("rtfRef"), dict) else (e.get("rtfRef") or None)
    if value is None and isinstance(ref, dict) and _num(ref.get("value")) is not None:
        value, threads, host = _num(ref["value"]), ref.get("threads"), ref.get("host")
        same = bool(host) and bool(node_cpu) and str(host).lower() in str(node_cpu).lower()
        source = "catalog-same-cpu" if same else "catalog-other"
    out["rtf"] = value
    out["rtfSource"] = source if source in RTF_SOURCES and value is not None else "none"
    out["rtfThreads"], out["rtfHost"] = threads, host
    out["rtfRef"] = {k: ref.get(k) for k in ("value", "host", "threads", "kind")} if isinstance(ref, dict) else None
    ce = e.get("convError") if isinstance(e.get("convError"), dict) else {}
    out["convError"] = _num(row.get("convError")) if _num(row.get("convError")) is not None else _num(ce.get("value"))
    out["convErrorSource"] = row.get("convErrorSource") or ce.get("source")
    out["convErrorAlt"] = row.get("convErrorAlt") or ce.get("alt")
    out["csCer"] = _num(row.get("csCer")) if row.get("csCer") is not None else _num(e.get("csCer"))
    out["enConvWer"] = _num(row.get("enConvWer")) if row.get("enConvWer") is not None else _num(e.get("enConvWer"))
    speed = row.get("speed") if isinstance(row.get("speed"), dict) else {}
    out["ramMb"] = _num(row.get("ramMb")) or _num(speed.get("peakRssMb")) or _num(e.get("ramMb"))
    out["vramMb"] = e.get("vramMb")
    out["licence"] = row.get("licence") or e.get("licence")
    out["suspiciousShare"] = _num(row.get("suspiciousShare"))
    out["notes"] = [str(x) for x in (e.get("notes") or [])][:6]
    return out


def sort_engine_rows(rows: list[dict]) -> list[dict]:
    """一张表、按实时率从小到大(R1);没有实时率的(没有显卡的电脑上要显卡的)放最后,按对话错误率排。"""
    def key(r):
        if r.get("rtf") is not None:
            return (0, r["rtf"], r.get("name") or "")
        ce = r.get("convError")
        return (1, ce if ce is not None else math.inf, r.get("name") or "")
    return sorted(rows, key=key)


def _plain(x):
    """策略对象 → 普通的 dict / list(dataclass、带 to_json 的、dict 都行)。"""
    if dataclasses.is_dataclass(x) and not isinstance(x, type):
        return dataclasses.asdict(x)
    if hasattr(x, "to_json") and callable(x.to_json):
        return x.to_json()
    return x


def _g(d: dict, camel: str, default=None):
    """B.7 的 JSON 用驼峰;dataclass 可能是下划线。两种都认。"""
    if not isinstance(d, dict):
        return default
    if camel in d:
        return d[camel]
    snake = "".join("_" + c.lower() if c.isupper() else c for c in camel)
    return d.get(snake, default)


def policy_view(pol) -> dict:
    """policy.json(B.7)→ 页面要的那几项。没有文件或者读不了:重转关着、没选引擎(B.7 的出厂默认)。"""
    if pol is None:
        return {"repass": {"enabled": False, "engine": None, "node": None, "padMs": DEFAULT_PAD_MS,
                           "hoursPerDay": DEFAULT_HOURS, "setAt": None, "setBy": None},
                "live": {"engine": "auto"}, "admins": [], "nodes": {}}
    if isinstance(pol, dict):
        rp, lv, adm, nodes = pol.get("repass"), pol.get("live"), pol.get("admins"), pol.get("nodes")
    else:
        rp, lv, adm, nodes = (_plain(getattr(pol, "repass", None)), _plain(getattr(pol, "live", None)),
                              getattr(pol, "admins", None), _plain(getattr(pol, "nodes", None)))
    rp, lv = _plain(rp) or {}, _plain(lv) or {}
    pad, hours = _num(_g(rp, "padMs")), _num(_g(rp, "hoursPerDay"))
    return {"repass": {"enabled": bool(_g(rp, "enabled", False)), "engine": _g(rp, "engine"), "node": _g(rp, "node"),
                       "padMs": int(pad) if pad is not None else DEFAULT_PAD_MS,
                       "hoursPerDay": hours if hours is not None else DEFAULT_HOURS,
                       "setAt": _g(rp, "setAt"), "setBy": _g(rp, "setBy")},
            "live": {"engine": _g(lv, "engine") or "auto"},
            "admins": [str(a) for a in (adm or []) if isinstance(a, str)],
            "nodes": nodes if isinstance(nodes, dict) else {}}


def _policy_module():
    """policy.py(B.7,另一位一起在写):找不到就 None,页面只读、改不了。"""
    try:
        return importlib.import_module("aac_companion.speech.policy")
    except ImportError:
        return None


def _apply_changes(p, changes: dict):
    """把网页这次改的几项写进刚重新读出来的策略(C15:只动改了的键)。p 是 dict 或者带 repass/live 的对象。"""
    for sect, kv in changes.items():
        if isinstance(p, dict):
            tgt = p.setdefault(sect, {})
        else:
            tgt = getattr(p, sect)
        for k, v in kv.items():
            if isinstance(tgt, dict):
                tgt[k] = v
            else:
                snake = "".join("_" + c.lower() if c.isupper() else c for c in k)
                setattr(tgt, snake if hasattr(tgt, snake) else k, v)
    return p


def policy_update(data_dir: Path, changes: dict, by: str):
    """经 policy.py 的 Policy.update(锁住、重读、只改这几项、整个换掉;C15)写进去。返回改完的策略。"""
    pm = _policy_module()
    if pm is None:
        raise RuntimeError("policy_missing")
    fn = lambda p: _apply_changes(p, changes)  # noqa: E731
    upd = inspect.getattr_static(pm.Policy, "update", None) if hasattr(pm, "Policy") else None
    if isinstance(upd, (classmethod, staticmethod)):
        res = pm.Policy.update(data_dir, fn, by=by)
    elif upd is not None:
        res = pm.Policy.load(data_dir).update(fn, by=by)
    elif hasattr(pm, "update"):
        res = pm.update(data_dir, fn, by=by)
    else:
        raise RuntimeError("policy_missing")
    return res if res is not None else pm.Policy.load(data_dir)


def create_web_app(main_app: FastAPI, port: int, auth: WebAuth | None = None) -> FastAPI:
    st = main_app.state
    registry, archives = st.registry, st.archives
    auth = auth or st.webauth
    hosts = allowed_hosts(port)
    sessions: dict[str, WebSession] = {}
    pending: dict[str, Pending] = {}
    challenges: dict[str, Challenge] = {}
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    app.state.sessions = sessions
    app.state.auth = auth
    # 前门(server.py)忘掉 / 抹掉时要马上扔缓存着的录音:挂在前门的 state 上
    audio_cache = app.state.audio_cache = st.audio_cache = AudioCache()

    def err(status: int, code: str, extra: dict | None = None) -> JSONResponse:
        return JSONResponse({"error": code, **(extra or {})}, status_code=status)

    @app.middleware("http")
    async def guard(request: Request, call_next):
        host = (request.headers.get("host") or "").lower()
        if host not in hosts:
            return Response("unknown host", status_code=421, headers=HEADERS)
        if request.method != "GET":
            origin = request.headers.get("origin")
            scheme = "https" if _secure(request) else "http"
            if request.headers.get("x-aac") != "1" or (origin is not None and origin.lower() != f"{scheme}://{host}"):
                return Response("forbidden", status_code=403, headers=HEADERS)
        resp = await call_next(request)
        for k, v in HEADERS.items():
            resp.headers.setdefault(k, v)
        return resp

    def _secure(request: Request) -> bool:
        # tailscale serve 转过来的是 https;它在本机,X-Forwarded-Proto 只认来自本机的
        return request.headers.get("x-forwarded-proto") == "https" and (request.client and request.client.host == "127.0.0.1")

    def source_of(request: Request) -> str:
        fwd = request.headers.get("x-forwarded-for") if request.client and request.client.host == "127.0.0.1" else None
        return (fwd.split(",")[0].strip() if fwd else (request.client.host if request.client else "?"))[:64]

    def person_by_name(name: str):
        registry.refresh()
        hit = [p for p in registry.people.values() if p.name == name]
        return hit[0] if len(hit) == 1 else None

    def current(request: Request) -> WebSession | None:
        sid = request.cookies.get(SESSION_COOKIE)
        s = sessions.get(sid or "")
        if s is None:
            return None
        now = time.monotonic()
        if (now - s.last > IDLE_S or now - s.created > MAX_S or s.pid not in registry.people
                or not auth.enabled(s.pid) or auth.gen(s.pid) != s.gen or not auth.browser_valid(s.pid, s.bid)):
            sessions.pop(sid, None)
            return None
        s.last = now
        return s

    def start_session(request: Request, pid: str, method: str) -> JSONResponse:
        ua = request.headers.get("user-agent") or ""
        bid, cookie, new = auth.browser_for(pid, request.cookies.get(BROWSER_COOKIE), ua)
        secure = _secure(request)
        sid = secrets.token_urlsafe(32)
        sessions[sid] = WebSession(pid, bid, auth.gen(pid), secure)
        name = auth.load(pid)["browsers"][bid]["name"]
        auth.record(pid, "signin_new_browser" if new else "signin", method, name, source_of(request))
        log.info("网页登录(%s):%s%s", pid[:8], method, ",新浏览器" if new else "")
        resp = JSONResponse({"ok": True, "codesLeft": auth.codes_left(pid)})
        resp.set_cookie(SESSION_COOKIE, sid, httponly=True, samesite="strict", secure=secure, path="/")
        if cookie:
            resp.set_cookie(BROWSER_COOKIE, cookie, max_age=400 * 86400, httponly=True, samesite="strict", secure=secure, path="/")
        return resp

    def too_many(pid: str | None, request: Request) -> JSONResponse | None:
        keys = [f"ip:{source_of(request)}"] + ([f"p:{pid}"] if pid else [])
        w = auth.wait_s(*keys)
        return err(429, "paused", {"retryAfter": w}) if w else None

    def failed(pid: str | None, request: Request, method: str) -> JSONResponse:
        """记下一次试错,答 401,带上下一次要等几秒(网页上按钮就灰这么久)。"""
        keys = [f"ip:{source_of(request)}"] + ([f"p:{pid}"] if pid else [])
        auth.failed(*keys)
        if pid:
            auth.record(pid, "signin_failed", method, None, source_of(request))
            if auth.fails(f"p:{pid}") >= 1 and pause_after(auth.fails(f"p:{pid}")) == PAUSE_MAX_S > pause_after(auth.fails(f"p:{pid}") - 1):
                auth.record(pid, "paused", method, None, source_of(request))      # 刚到 120 秒那一档时记一笔
        return err(401, "signin_failed", {"retryAfter": auth.wait_s(*keys)})

    async def body(request: Request) -> dict:
        try:
            o = await request.json()
            return o if isinstance(o, dict) else {}
        except Exception:  # noqa: BLE001
            return {}

    # ---------------------------------------------------------------- 页面
    @app.get("/")
    async def index():
        return FileResponse(UI / "index.html", media_type="text/html; charset=utf-8")

    @app.get("/favicon.ico")
    async def favicon():
        return Response(status_code=204)          # 浏览器自己会要;没有图标,别让控制台报 404

    @app.get("/static/{name}")
    async def static(name: str):
        if name not in ("app.js", "app.css"):
            return Response(status_code=404)
        return FileResponse(UI / name, media_type="text/javascript; charset=utf-8" if name.endswith(".js") else "text/css; charset=utf-8")

    # ---------------------------------------------------------------- 登录
    @app.post("/api/login/start")
    async def login_start(request: Request):
        o = await body(request)
        name = str(o.get("name") or "").strip()[:64]
        p = person_by_name(name)
        return await asyncio.to_thread(auth.login_params, p.id if p else None, name)

    @app.post("/api/login/password")
    async def login_password(request: Request):
        o = await body(request)
        p = person_by_name(str(o.get("name") or "").strip()[:64])
        pid = p.id if p else None
        if (r := too_many(pid, request)) is not None:
            return r
        ok = pid is not None and await asyncio.to_thread(auth.check_password, pid, str(o.get("auth") or "")[:200])
        if not ok:
            return failed(pid, request, "password")
        factors = auth.second_factors(pid)
        if not factors:
            auth.record(pid, "signin_failed", "password_no_second_factor", None, source_of(request))
            return err(403, "no_second_factor")
        token = secrets.token_urlsafe(24)
        pending[token] = Pending(pid, source_of(request))
        out = {"next": "second", "pending": token, "factors": factors}
        if "email" in factors:
            out["emailTo"] = mask_address(auth.email_of(pid) or "")
        return out

    def pending_of(request: Request, token: str) -> Pending | None:
        now = time.monotonic()
        for k in [k for k, v in pending.items() if now - v.at > PENDING_S]:
            pending.pop(k, None)
        pe = pending.get(token)
        return pe if pe is not None and pe.source == source_of(request) else None

    @app.post("/api/login/email")
    async def login_email(request: Request):
        """口令对了以后:把 8 位码发到本人设好的邮箱。30 秒一封、一小时 10 封(按人算)。"""
        o = await body(request)
        pe = pending_of(request, str(o.get("pending") or ""))
        if pe is None:
            return err(401, "signin_failed")
        to = auth.email_of(pe.pid)
        if "email" not in auth.second_factors(pe.pid) or not to:
            return err(400, "no_email")
        if w := auth.send_wait_s(pe.pid):
            return err(429, "wait_mail", {"retryAfter": w})
        code = new_email_code()
        pe.email_hash, pe.email_at = email_code_hash(code), time.monotonic()
        auth.note_sent(pe.pid)
        bname = browser_name(request.headers.get("user-agent") or "")
        subject, text = code_mail("signin", code, getattr(st, "computer_name", "") or "", bname, source_of(request))
        try:
            await asyncio.to_thread(auth.mailer.send, to, subject, text)
        except MailError as e:
            pe.email_hash = None
            log.warning("登录验证码的信没发出去(%s):%s", pe.pid[:8], e)
            return err(502, "mail_failed")
        auth.record(pe.pid, "email_code_sent", "email", bname, source_of(request))
        log.info("发了登录验证码的信(%s)", pe.pid[:8])
        return {"ok": True, "to": mask_address(to), "resendAfter": auth.send_wait_s(pe.pid)}

    @app.post("/api/login/second")
    async def login_second(request: Request):
        o = await body(request)
        token = str(o.get("pending") or "")
        pe = pending_of(request, token)
        if pe is None:
            return err(401, "signin_failed")
        if (r := too_many(pe.pid, request)) is not None:
            return r
        if o.get("email") is not None:
            method = "email"
            c = clean_email_code(str(o.get("email"))[:20])
            ok = (pe.email_hash is not None and c is not None and time.monotonic() - pe.email_at <= EMAIL_VALID_S
                  and secrets.compare_digest(email_code_hash(c), pe.email_hash) and "email" in auth.second_factors(pe.pid))
            if ok:
                pe.email_hash = None              # 一次性
        else:
            method = "totp"
            ok = await asyncio.to_thread(auth.check_totp, pe.pid, str(o.get("totp") or "")[:12])
        if not ok:
            pe.tries += 1
            if pe.tries >= SECOND_TRIES:          # 同一次登录错满 5 次:要从口令重来
                pending.pop(token, None)
            r = failed(pe.pid, request, method)
            if pe.tries >= SECOND_TRIES:
                r = err(401, "signin_failed", {"retryAfter": auth.wait_s(f"p:{pe.pid}", f"ip:{source_of(request)}"), "restart": True})
            return r
        pending.pop(token, None)
        auth.succeeded(f"p:{pe.pid}", f"ip:{source_of(request)}")
        return start_session(request, pe.pid, f"password+{method}")

    @app.post("/api/login/code")
    async def login_code(request: Request):
        o = await body(request)
        p = person_by_name(str(o.get("name") or "").strip()[:64])
        pid = p.id if p else None
        if (r := too_many(pid, request)) is not None:
            return r
        ok = pid is not None and await asyncio.to_thread(auth.use_code, pid, str(o.get("code") or "")[:64])
        if not ok:
            return failed(pid, request, "code")
        auth.succeeded(f"p:{pid}", f"ip:{source_of(request)}")
        auth.record(pid, "code_used", "code", None, source_of(request))
        return start_session(request, pid, "code")

    # ---------------------------------------------------------------- 通行密钥
    def new_challenge(request: Request, kind: str, sid: str | None = None) -> tuple[str, Challenge] | None:
        host = (request.headers.get("host") or "").lower()
        rp_id = pk.rp_id_for(host)
        if rp_id is None:
            return None
        now = time.monotonic()
        for k in [k for k, v in challenges.items() if now - v.at > CHALLENGE_S]:
            challenges.pop(k, None)
        if len(challenges) > 200:                      # 有人狂要挑战:丢掉最老的
            for k in sorted(challenges, key=lambda k: challenges[k].at)[:100]:
                challenges.pop(k, None)
        cid = secrets.token_urlsafe(18)
        ch = Challenge(kind, os.urandom(32), rp_id, f"{'https' if _secure(request) else 'http'}://{host}", source_of(request), sid)
        challenges[cid] = ch
        return cid, ch

    def take_challenge(request: Request, cid: str, kind: str) -> Challenge | None:
        ch = challenges.pop(cid, None)
        if ch is None or ch.kind != kind or time.monotonic() - ch.at > CHALLENGE_S or ch.source != source_of(request):
            return None
        host = (request.headers.get("host") or "").lower()
        return ch if pk.rp_id_for(host) == ch.rp_id else None

    @app.post("/api/passkey/login/options")
    async def passkey_login_options(request: Request):
        if (r := too_many(None, request)) is not None:
            return r
        got = new_challenge(request, "login")
        if got is None:
            return err(400, "no_passkey_here")
        cid, ch = got
        return {"challengeId": cid, "publicKey": {"challenge": pk.b64u(ch.challenge), "rpId": ch.rp_id,
                                                  "timeout": pk.TIMEOUT_MS, "userVerification": "required", "allowCredentials": []}}

    @app.post("/api/passkey/login")
    async def passkey_login(request: Request):
        o = await body(request)
        ch = take_challenge(request, str(o.get("challengeId") or "")[:64], "login")
        if ch is None:
            return err(401, "signin_failed")
        if (r := too_many(None, request)) is not None:
            return r
        hit = await asyncio.to_thread(auth.find_passkey, str(o.get("id") or "")[:1400])
        pid = hit[0] if hit else None
        if pid is not None and (r := too_many(pid, request)) is not None:
            return r
        try:
            if hit is None:
                raise pk.PasskeyError("unknown credential")
            pid, kid, rec, user = hit
            if rec["rpId"] != ch.rp_id or pid not in registry.people or not auth.enabled(pid):
                raise pk.PasskeyError("not usable here")
            uh = o.get("userHandle")
            if uh and not secrets.compare_digest(str(uh), user):
                raise pk.PasskeyError("user handle mismatch")
            count = pk.verify_assertion(rp_id=ch.rp_id, origin=ch.origin, challenge=ch.challenge,
                                        client_data=pk.unb64u(str(o.get("clientDataJSON") or "")),
                                        auth_data=pk.unb64u(str(o.get("authenticatorData") or "")),
                                        signature=pk.unb64u(str(o.get("signature") or "")), stored=rec)
        except pk.PasskeyError as e:
            log.info("通行密钥登录不成功:%s", e)
            return failed(pid, request, "passkey")
        await asyncio.to_thread(auth.passkey_used, pid, kid, count)
        auth.succeeded(f"p:{pid}", f"ip:{source_of(request)}")
        return start_session(request, pid, "passkey")

    @app.post("/api/passkey/register/options")
    async def passkey_register_options(request: Request):
        """已登录 + 手机上给的加钥匙码 → 给浏览器建钥匙的参数。码这时候只核对,钥匙真加上了才用掉。"""
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if (r := too_many(s.pid, request)) is not None:
            return r
        o = await body(request)
        res = await asyncio.to_thread(auth.passkey_enrol_check, s.pid, str(o.get("code") or "")[:20])
        if res != "ok":
            keys = [f"ip:{source_of(request)}", f"p:{s.pid}"]
            auth.failed(*keys)
            return err(400, f"code_{res}", {"retryAfter": auth.wait_s(*keys)})
        got = new_challenge(request, "register", request.cookies.get(SESSION_COOKIE))
        if got is None:
            return err(400, "no_passkey_here")
        cid, ch = got
        name = registry.people[s.pid].name
        existing = await asyncio.to_thread(auth.passkey_ids, s.pid, ch.rp_id)
        return {"challengeId": cid, "publicKey": {
            "challenge": pk.b64u(ch.challenge),
            "rp": {"id": ch.rp_id, "name": f"AAC · {st.computer_name}"},
            "user": {"id": await asyncio.to_thread(auth.passkey_user, s.pid), "name": name,
                     "displayName": f"{name} · AAC {st.computer_name}"},
            "pubKeyCredParams": [{"type": "public-key", "alg": a} for a in pk.ALGS],
            "timeout": pk.TIMEOUT_MS, "attestation": "none",
            "authenticatorSelection": {"residentKey": "required", "requireResidentKey": True, "userVerification": "required"},
            "excludeCredentials": [{"type": "public-key", "id": c} for c in existing]}}

    @app.post("/api/passkey/register")
    async def passkey_register(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        o = await body(request)
        ch = take_challenge(request, str(o.get("challengeId") or "")[:64], "register")
        if ch is None or ch.sid != request.cookies.get(SESSION_COOKIE):
            return err(400, "expired")
        try:
            rec = pk.verify_registration(rp_id=ch.rp_id, origin=ch.origin, challenge=ch.challenge,
                                         client_data=pk.unb64u(str(o.get("clientDataJSON") or "")),
                                         auth_data=pk.unb64u(str(o.get("authenticatorData") or "")),
                                         cred_id=pk.unb64u(str(o.get("id") or "")[:1400]),
                                         spki=pk.unb64u(str(o.get("publicKey") or "")[:2000]), alg=int(o.get("alg") or 0))
        except (pk.PasskeyError, ValueError) as e:
            log.info("加通行密钥不成功:%s", e)
            return err(400, "bad_passkey")
        if await asyncio.to_thread(auth.passkey_enrol_check, s.pid, str(o.get("code") or "")[:20], True) != "ok":
            return err(400, "code_expired")
        bname = browser_name(request.headers.get("user-agent") or "")
        try:
            kid = await asyncio.to_thread(auth.passkey_add, s.pid, rec, bname, ch.rp_id, o.get("prf") is True)
        except ValueError as e:
            return err(400, "too_many" if "many" in str(e) else "already_added")
        log.info("加了通行密钥(%s):%s", s.pid[:8], ch.rp_id)
        return {"ok": True, "id": kid}

    # ---------------------------------------------------------------- 加手机(HH-22,13.5)
    from . import phone_pairing as pp
    from .household import KIND_TICKET
    phone_pairs = st.phone_pairs
    web_codes: dict[str, str] = {}                     # 成员 → 网页上(方式一)发的、还没用上的设备 id

    def stepup_left(s: WebSession) -> int:
        return max(0, int(s.stepup_until - time.monotonic()))

    def qr_uri(code: str) -> str:
        import segno
        return segno.make(code, error="l", boost_error=False, micro=False).svg_data_uri(scale=5, border=4)

    def close_pending(pid: str) -> None:
        """这个人开着的门票和没用上的码一律作废(新开一个、取消、登出时)。"""
        t = phone_pairs.ticket_of(pid)
        if t is not None:
            phone_pairs.drop(t.device_id)
            registry.revoke_device(t.device_id)
        dev = web_codes.pop(pid, None)
        if dev and dev in registry.devices and registry.devices[dev].claim_by is not None:
            registry.revoke_device(dev)
        for gone in phone_pairs.expired_tickets():
            registry.revoke_device(gone)

    def unique_name(pid: str, name: str) -> str:
        name = (name or "").strip()[:40] or "手机"
        taken = {d.name for d in registry.devices.values() if d.active}
        out, n = name, 2
        while out in taken:
            out, n = f"{name} ({n})", n + 1
        return out

    def tell_owner(pid: str, device_name: str, how: str, request: Request) -> None:
        """加上了:记进登录记录(手机上能看到),设了邮箱的再发一封信。信里只有名字、电脑、时间、来源。"""
        auth.record(pid, "phone_added", how, device_name, source_of(request))
        addr = auth.email_of(pid)
        if addr and auth.mailer.configured():
            body_ = (f"「{device_name}」刚从网页加到了你在电脑「{st.computer_name}」上的名下({how})。"
                     f"不是你加的:在手机上 设置 → 我的电脑 → 网页访问 里登出所有浏览器,并请电脑的主人运行 aac devices revoke \"{device_name}\"。\n\n"
                     f"\"{device_name}\" was just added to your account on the computer \"{st.computer_name}\" from the web page. "
                     f"If this wasn't you, sign out all browsers on your phone and ask the computer's owner to revoke it.")
            try:
                auth.mailer.send(addr, "AAC:加了一部手机 / A phone was added", body_)
            except Exception as e:  # noqa: BLE001
                log.info("加手机的通知信没发出去:%s", type(e).__name__)

    @app.get("/api/phones")
    async def phones(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        for gone in phone_pairs.expired_tickets():
            registry.revoke_device(gone)
        seen = registry.last_seen()
        out = [{"id": d.id[:8], "name": d.name, "created": d.created,
                "lastSeen": seen.get(d.id) or None, "waiting": d.claim_by is not None}
               for d in registry.phones_of(s.pid)]
        t = phone_pairs.ticket_of(s.pid)
        reqs = [{"id": r.id, "name": r.name, "model": r.model, "number": r.number, "state": r.state}
                for r in (t.requests.values() if t else []) if r.number is not None]   # 还没亮出数字的不列
        code = None
        dev = registry.devices.get(web_codes.get(s.pid, ""))
        if dev is not None:
            code = {"name": dev.name, "state": "claimed" if dev.claim_by is None and dev.revoked is None
                    else ("expired" if not dev.active else "waiting"),
                    "until": int(dev.claim_by * 1000) if dev.claim_by else None}
        return {"phones": out, "stepupLeft": stepup_left(s),
                "ticket": {"until": int(t.until * 1000), "done": t.done} if t else None,
                "requests": reqs, "code": code, "confirmWith": confirm_with(s.pid, request)}

    def confirm_with(pid: str, request: Request) -> dict:
        """再确认一次能用哪几种(加手机、改语音设置共用一套)。"""
        return {"phoneCode": True, "writtenCode": auth.codes_left(pid) > 0,
                "passkey": bool(auth.passkey_ids(pid, pk.rp_id_for((request.headers.get("host") or "").lower()) or ""))}

    @app.post("/api/phones/confirm")
    async def phones_confirm(request: Request):
        """加手机前再过一道:手机上给的确认码,或者一个抄写码。通行密钥走下面那两个口。"""
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if (r := too_many(s.pid, request)) is not None:
            return r
        o = await body(request)
        method, code = str(o.get("method") or ""), str(o.get("code") or "")[:40]
        if method == "phone":
            ok = await asyncio.to_thread(auth.passkey_enrol_check, s.pid, code, True) == "ok"
        elif method == "code":
            ok = await asyncio.to_thread(auth.use_code, s.pid, code)
        else:
            return err(400, "bad_method")
        if not ok:
            return failed(s.pid, request, f"stepup_{method}")
        auth.succeeded(f"p:{s.pid}", f"ip:{source_of(request)}")
        s.stepup_until = time.monotonic() + STEPUP_S
        auth.record(s.pid, "stepup", method, None, source_of(request))
        return {"ok": True, "stepupLeft": stepup_left(s), "codesLeft": auth.codes_left(s.pid)}

    @app.post("/api/phones/confirm/passkey/options")
    async def phones_confirm_pk_options(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        got = new_challenge(request, "stepup", request.cookies.get(SESSION_COOKIE))
        if got is None:
            return err(400, "no_passkey_here")
        cid, ch = got
        ids = await asyncio.to_thread(auth.passkey_ids, s.pid, ch.rp_id)
        if not ids:
            return err(400, "no_passkey_here")
        return {"challengeId": cid, "publicKey": {"challenge": pk.b64u(ch.challenge), "rpId": ch.rp_id, "timeout": pk.TIMEOUT_MS,
                                                  "userVerification": "required",
                                                  "allowCredentials": [{"type": "public-key", "id": c} for c in ids]}}

    @app.post("/api/phones/confirm/passkey")
    async def phones_confirm_pk(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        o = await body(request)
        ch = take_challenge(request, str(o.get("challengeId") or "")[:64], "stepup")
        if ch is None or ch.sid != request.cookies.get(SESSION_COOKIE):
            return err(400, "expired")
        hit = await asyncio.to_thread(auth.find_passkey, str(o.get("id") or "")[:1400])
        try:
            if hit is None or hit[0] != s.pid or hit[2]["rpId"] != ch.rp_id:
                raise pk.PasskeyError("not this person's passkey here")
            count = pk.verify_assertion(rp_id=ch.rp_id, origin=ch.origin, challenge=ch.challenge,
                                        client_data=pk.unb64u(str(o.get("clientDataJSON") or "")),
                                        auth_data=pk.unb64u(str(o.get("authenticatorData") or "")),
                                        signature=pk.unb64u(str(o.get("signature") or "")), stored=hit[2])
        except pk.PasskeyError as e:
            log.info("加手机前的通行密钥确认不成功:%s", e)
            return failed(s.pid, request, "stepup_passkey")
        await asyncio.to_thread(auth.passkey_used, s.pid, hit[1], count)
        s.stepup_until = time.monotonic() + STEPUP_S
        auth.record(s.pid, "stepup", "passkey", None, source_of(request))
        return {"ok": True, "stepupLeft": stepup_left(s)}

    def make_code_or_none(key: str, ticket: bool = False) -> str | None:
        try:
            return st.make_code(key, ticket)
        except ValueError as e:                        # 碰头点没配(前门没读到 link.env)
            log.warning("做不了设备码:%s", e)
            return None

    @app.post("/api/phones/ticket")
    async def phones_ticket(request: Request):
        """方式二:开一张申请门票。门票本身不是钥匙,批准时才要再过一道。"""
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        close_pending(s.pid)
        dev, key = registry.add_ticket(s.pid, pp.TICKET_S)
        code = make_code_or_none(key, ticket=True)
        if code is None:
            registry.revoke_device(dev.id)
            return err(503, "no_link_settings")
        phone_pairs.open(s.pid, dev.id, dev.claim_by)
        log.info("网页上开了一张加手机的门票(%s)", s.pid[:8])
        return {"qr": qr_uri(code), "until": int(dev.claim_by * 1000)}

    @app.post("/api/phones/approve")
    async def phones_approve(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if stepup_left(s) <= 0:
            return err(403, "stepup_needed")
        o = await body(request)
        made: list = []

        def code_for(r):
            dev, key = registry.add_device(s.pid, unique_name(s.pid, r.name), claim_within_s=WEB_CODE_S)
            code = make_code_or_none(key)
            if code is None:
                registry.revoke_device(dev.id)
                raise ValueError("no_link_settings")
            made.append(dev)
            return code, dev.id
        try:
            r = phone_pairs.approve(s.pid, str(o.get("requestId") or "")[:40], code_for)
        except ValueError as e:
            return err(409 if str(e) in ("not_ready", "no_request") else 503, str(e))
        tell_owner(s.pid, made[0].name, f"request {r.model}".strip(), request)
        log.info("网页上批准了一部手机(%s)", s.pid[:8])
        return {"ok": True, "name": made[0].name}

    @app.post("/api/phones/reject")
    async def phones_reject(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        o = await body(request)
        try:
            phone_pairs.reject(s.pid, str(o.get("requestId") or "")[:40])
        except ValueError:
            return err(404, "no_request")
        return {"ok": True}

    @app.post("/api/phones/code")
    async def phones_code(request: Request):
        """方式一:直接显示设备码的二维码(要先再过一道;10 分钟、用一次)。"""
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if stepup_left(s) <= 0:
            return err(403, "stepup_needed")
        o = await body(request)
        close_pending(s.pid)
        dev, key = registry.add_device(s.pid, unique_name(s.pid, str(o.get("name") or "")), claim_within_s=WEB_CODE_S)
        code = make_code_or_none(key)
        if code is None:
            registry.revoke_device(dev.id)
            return err(503, "no_link_settings")
        web_codes[s.pid] = dev.id
        tell_owner(s.pid, dev.name, "qr", request)
        log.info("网页上显示了一个设备码(%s)", s.pid[:8])
        return {"qr": qr_uri(code), "until": int(dev.claim_by * 1000), "name": dev.name}

    @app.post("/api/phones/cancel")
    async def phones_cancel(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        close_pending(s.pid)
        return {"ok": True}

    @app.post("/api/logout")
    async def logout(request: Request):
        gone = sessions.pop(request.cookies.get(SESSION_COOKIE) or "", None)
        if gone is not None:
            close_pending(gone.pid)                        # 登出:开着的门票、没用上的码一起作废
        resp = JSONResponse({"ok": True})
        resp.delete_cookie(SESSION_COOKIE, path="/")
        return resp

    @app.post("/api/logout-all")
    async def logout_all(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        await asyncio.to_thread(auth.signout_all, s.pid, "web")
        for k in [k for k, v in sessions.items() if v.pid == s.pid]:
            sessions.pop(k, None)
        resp = JSONResponse({"ok": True})
        resp.delete_cookie(SESSION_COOKIE, path="/")
        return resp

    # ---------------------------------------------------------------- 登录以后
    def tz_of(pid: str) -> str:
        # 主人定的(aac people tz),没定就是录得最多的那台手机的,再没有就是最新一段录音的(archive.person_tz);
        # 两台手机时区不同也不跟着哪台刚传上来来回跳。
        # 它要拿归档的锁(建索引、手机大批上传时会占好几秒):只在 asyncio.to_thread 里调,别在事件循环上直接调,
        # 不然前门(手机同步、直连、别的成员)跟着一起卡住
        if archives.exists(pid):
            tz, _ = archives.get(pid).person_tz()
            if tz:
                return tz
        return "Asia/Shanghai"

    @app.get("/api/me")
    async def me(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        d, tz = await asyncio.to_thread(lambda: (auth.load(s.pid), tz_of(s.pid)))
        return {"name": registry.people[s.pid].name, "computer": st.computer_name,
                "browser": d["browsers"][s.bid]["name"], "codesLeft": len(d["codes"]),
                "hasArchive": archives.exists(s.pid), "tz": tz, "idleS": IDLE_S,
                "passkeys": len(d.get("passkeys") or {}),
                "log": [e for e in d["log"] if e["event"].startswith(("signin", "code", "paused", "signout", "passkey", "phone", "stepup", "speech"))][-20:]}

    @app.post("/api/ask")
    async def ask(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        o = await body(request)
        q = str(o.get("question") or "").strip()[:1000]
        if not q:
            return err(400, "empty")
        conv = str(o.get("conversation") or "") or uuid.uuid4().hex
        if not conv.replace("-", "").isalnum() or len(conv) > 64:
            return err(400, "bad_conversation")
        tz = await asyncio.to_thread(tz_of, s.pid)
        status, r = await st.run_ask(registry.people[s.pid], q, f"web-{s.bid}-{conv}"[:64], tz, PATH_WEB)
        if status != 200:
            return err(status, r["error"])
        r["conversation"] = conv
        return r

    @app.post("/api/days")
    async def days(request: Request):
        """一个月里哪几天有笔记、有没有日摘要。"""
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if not archives.exists(s.pid):
            return {"days": []}
        o = await body(request)
        tz = await asyncio.to_thread(tz_of, s.pid)
        try:
            first = date.fromisoformat(str(o.get("month") or "")[:7] + "-01")
        except ValueError:
            first = tr.today(int(time.time() * 1000), tz).replace(day=1)
        last = (first.replace(day=28) + timedelta(days=4)).replace(day=1) - timedelta(days=1)
        a = archives.get(s.pid)

        def work():
            f, t = tr.to_millis(first, last, tz)
            out: dict[str, dict] = {}
            for n in a.notes_overlapping(f, t):
                k = tr.today(n["startMs"], tz).isoformat()
                out.setdefault(k, {"day": k, "notes": 0, "digest": False})["notes"] += 1
            d = first
            while d <= last:
                if a.page("day", d.isoformat()):
                    out.setdefault(d.isoformat(), {"day": d.isoformat(), "notes": 0, "digest": False})["digest"] = True
                d += timedelta(days=1)
            return sorted(out.values(), key=lambda x: x["day"])
        return {"month": first.isoformat()[:7], "days": await asyncio.to_thread(work)}

    @app.post("/api/day")
    async def day(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if not archives.exists(s.pid):
            return {"digest": None, "notes": []}
        o = await body(request)
        try:
            d = date.fromisoformat(str(o.get("day") or "")[:10])
        except ValueError:
            return err(400, "bad_day")
        a = archives.get(s.pid)

        def work():
            tz = tz_of(s.pid)
            f, t = tr.to_millis(d, d, tz)
            notes = [n for n in a.notes_overlapping(f, t) if f <= n["startMs"] < t]
            page = a.page("day", d.isoformat())
            # 日摘要是按录音时手机的时区分的日子写的(notewriter 按每句录音自己的时区分天);笔记这里按网页的时区分。
            # 主人用 people tz 定了别的时区时两边的"这一天"对不上:把摘要那天用的时区给网页,让它标出来
            ptz = a.tz_at(int(page["startMs"])) if page and isinstance(page.get("startMs"), int) else None
            return {"day": d.isoformat(), "digest": (page or {}).get("body"),
                    "digestTz": ptz if ptz and ptz != tz else None, "notes": [
                {"id": n["id"], "title": n.get("title") or "", "summary": n.get("summary") or "", "startMs": n["startMs"],
                 "endMs": n["endMs"], "items": [{"kind": i.get("kind"), "text": i.get("text") or "", "atMs": i.get("atMs"),
                                                 "owner": i.get("owner"), "due": i.get("due"), "done": bool(i.get("done"))}
                                                for i in n.get("items") or [] if not i.get("dismissed")]}
                for n in notes]}
        return await asyncio.to_thread(work)

    @app.post("/api/around")
    async def around(request: Request):
        """出处那一刻前后 3 分钟的原话,和能不能听。
        带 dir("prev" | "next")时是框里的"前一段 / 后一段":{captureId, dir} 或 {atMs, phone, dir},
        回同一台手机紧挨着的那段录音(样子一样;archive.step)。只在登录的这个人自己的归档里找。"""
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if not archives.exists(s.pid):
            return err(404, "no_archive")
        o = await body(request)
        direction = o.get("dir")
        if direction is not None:
            if direction not in ("prev", "next"):
                return err(400, "bad_dir")
            cid, at, phone = o.get("captureId"), None, None
            if cid is not None:
                if not isinstance(cid, str) or not (1 <= len(cid) <= 64 and all(c.isalnum() or c in "-_" for c in cid)):
                    return err(400, "bad_capture")
            else:
                phone = o.get("phone")
                if not isinstance(phone, str) or not (1 <= len(phone) <= 16 and phone.isalnum()):
                    return err(400, "bad_phone")
                try:
                    at = int(o.get("atMs"))
                except (TypeError, ValueError):
                    return err(400, "bad_time")
                if not -2**53 <= at <= 2**53:     # 太大的数 SQLite 放不下(会成 500)
                    return err(400, "bad_time")
            a = archives.get(s.pid)
            try:
                return await asyncio.to_thread(a.step, direction, cid, at, phone)
            except LookupError as e:          # no_capture | no_phone | no_more
                return err(404, str(e.args[0]))
        try:
            at = int(o.get("atMs"))
        except (TypeError, ValueError):
            return err(400, "bad_time")
        a = archives.get(s.pid)

        # 只给说这句话的那台手机的话和录音(同一个人两台手机同时录时不掺在一起;archive.around)
        return await asyncio.to_thread(a.around, at, 3 * 60_000)

    @app.get("/api/audio/{capture_id}")
    async def audio(capture_id: str, request: Request):
        ok_id = capture_id.replace("-", "").isalnum() and len(capture_id) <= 64

        def failed(status: int, why: str) -> Response:
            # 放不出来时日志里留一行(网页上只看到放不了):只有状态、原因的类名和录音编号的前 8 位,没有内容、没有路径。
            # 只有登录了的人走得到这里
            log.warning("听录音失败:%d %s(%s)", status, why, capture_id[:8] if ok_id else "-")
            return Response(status_code=status)

        s = current(request)
        if s is None:
            # 没登录的不记:不是录音的毛病(网页自己会回登录页),而且谁都能发,记了就能拿它刷日志、把真的警告挤掉
            return err(401, "signed_out")
        if not ok_id:
            return failed(404, "BadId")
        if not archives.exists(s.pid):
            return failed(404, "NoArchive")
        a = archives.get(s.pid)
        sha = await asyncio.to_thread(a.audio_sha256, capture_id)
        blob = audio_cache.get(s.pid, capture_id, sha)
        if blob is None:
            def load() -> bytes | None:
                raw = a.audio(capture_id)
                # 手机写的 Ogg 页时间是"包开始",Firefox 不认、一点都不放:给浏览器的这份改成"包结束"(oggfix.py)。
                # 只改给出去的这份;存着的文件和它的 sha256 不动(手机同步要比对)。长度不变,分段取照旧
                return None if raw is None else oggfix.fix_granules(raw)
            try:
                blob = await asyncio.to_thread(load)
            except OSError as e:                 # 记着有音频、文件却不在了(或者读不了)
                return failed(404, type(e).__name__)
            except (InvalidTag, ValueError) as e:     # 文件在、解不开(坏了,或者不是这把钥匙加密的):不会再好了
                return failed(410, type(e).__name__)
            if blob is None:
                return failed(404, "NoAudio")
            audio_cache.put(s.pid, capture_id, sha, blob)
        total = len(blob)
        rng = request.headers.get("range") or ""
        if rng.startswith("bytes="):
            a_, _, b_ = rng[6:].split(",")[0].partition("-")
            try:
                start = int(a_) if a_ else max(0, total - int(b_))
                end = min(total - 1, int(b_)) if a_ and b_ else total - 1
            except ValueError:
                start, end = 0, total - 1
            if start >= total or start > end:
                return Response(status_code=416, headers={"Content-Range": f"bytes */{total}"})
            return Response(blob[start:end + 1], status_code=206, media_type="audio/ogg",
                            headers={"Content-Range": f"bytes {start}-{end}/{total}", "Accept-Ranges": "bytes"})
        return Response(blob, media_type="audio/ogg", headers={"Accept-Ranges": "bytes"})

    # ---------------------------------------------------------------- 语音(计划 D):引擎表、两条线、重转进度、管理员改设置
    data_dir = Path(archives.data_dir)
    benches: dict[str, dict] = {}                      # 量速度的编号 → {node, at, seconds, done}

    def speech_router():
        return getattr(getattr(st, "speech", None), "router", None)

    def speech_policy():
        pm = _policy_module()
        if pm is None:
            return None
        try:
            return pm.Policy.load(data_dir)
        except Exception as e:  # noqa: BLE001  读不了就按出厂默认(关着),页面照样能看
            log.warning("语音策略读不了(%s)", type(e).__name__)
            return None

    def speech_admins(pv: dict) -> tuple[list[str], bool]:
        """(管理员的成员编号, 要不要提示在电脑上设)。没设 admins、这台电脑只有一个成员:就是这个人(R3,还是要再确认)。"""
        registry.refresh()
        listed = [a for a in pv["admins"] if a in registry.people]
        if listed:
            return listed, False
        if len(registry.people) == 1:
            return list(registry.people), False
        return [], True

    def node_budget(pv: dict, n: dict) -> float:
        """这个节点每天给重转的小时。重转工作现在只有一个预算(repass.hoursPerDay,所有节点加起来;repass.py round),
        每个节点自己的预算(policy 的 nodes.<id>.hoursPerDay、别的机器默认 REMOTE_HOURS)有了以后再用,
        免得页面说转得完、工作却在 hoursPerDay 停下。"""
        return pv["repass"]["hoursPerDay"]

    def speech_nodes(pv: dict) -> list[dict]:
        """登记过的语音节点:编号、名字、本机不本机、状态、哪几档停着(用电池)、硬件。只有编号和数。"""
        router = speech_router()
        if router is None:
            return []
        view = getattr(router, "nodes_view", None)
        try:
            if callable(view):
                raw = [dict(n) for n in view() or []]
            else:
                raw = []
                for ns in router._sync():
                    eng = getattr(ns, "engines", None)
                    hw = getattr(ns, "hardware", None) or (eng.get("hardware") if isinstance(eng, dict) else None)
                    raw.append({"id": ns.rec.id, "name": ns.rec.name, "local": bool(ns.rec.local), "state": ns.state,
                                "paused": sorted(k for k, v in (ns.paused or {}).items() if v), "hardware": hw})
        except Exception as e:  # noqa: BLE001
            log.warning("语音节点的样子拿不到(%s)", type(e).__name__)
            return []
        out = []
        for n in raw:
            hw = n.get("hardware") if isinstance(n.get("hardware"), dict) else None
            paused = n.get("paused")
            if isinstance(paused, dict):
                paused = sorted(k for k, v in paused.items() if v)
            row = {"id": str(n.get("id") or ""), "name": str(n.get("name") or ""), "local": bool(n.get("local")),
                   "state": n.get("state") or "unknown", "paused": [str(p) for p in paused or []],
                   "hardware": {k: hw.get(k) for k in ("cpu", "threads", "ramGb", "gpus")} if hw else None}
            row["budgetHoursPerDay"] = node_budget(pv, row)
            out.append(row)
        return out

    def speech_catalog():
        try:
            from . import speech as _speech_pkg  # noqa: F401  让 aac_speech_proto 可以 import(仓库里那一份)
            from aac_speech_proto import catalog as cm
            return cm.load()
        except Exception as e:  # noqa: BLE001
            log.warning("引擎目录读不了(%s)", type(e).__name__)
            return None

    def speech_engine_rows(nodes: list[dict], cat) -> list[dict]:
        """路由器从节点拿到的引擎表(router.engines_view(),不现查节点);还没有的话只列目录,都不能选。"""
        router = speech_router()
        raw: list[dict] = []
        fn = getattr(router, "engines_view", None)
        if callable(fn):
            try:
                raw = [dict(r) for r in fn() or [] if isinstance(r, dict) and r.get("id")]
            except Exception as e:  # noqa: BLE001
                log.warning("引擎表拿不到(%s)", type(e).__name__)
        cpu_of = {n["id"]: (n.get("hardware") or {}).get("cpu") for n in nodes}
        if raw:
            return [norm_engine_row(r, cat.get(r["id"]) if cat else None, cpu_of.get(r.get("node"))) for r in raw]
        state = "not_probed" if nodes else "no_node"
        local_cpu = next((c for n in nodes if n.get("local") for c in [cpu_of.get(n["id"])]), None)
        return [norm_engine_row({"id": e["id"], "state": state, "usable": False}, e, local_cpu) for e in (cat.entries if cat else [])]

    def speech_hours() -> dict | None:
        """最近 7 个整天的录音和人声小时(stats.py,D.2;它自己缓存 10 分钟)。照策略里的切法算(和重转真正切的一样)。只有数。"""
        try:
            sm = importlib.import_module("aac_companion.speech.stats")
        except ImportError:
            return None
        try:
            return sm.load_stats(archives, registry, None, int(time.time() * 1000))
        except Exception as e:  # noqa: BLE001
            log.warning("算两条线的小时数出错(%s)", type(e).__name__)
            return None

    def speech_progress(pid: str, pv: dict, rows: list[dict], hours: dict | None) -> dict | None:
        """这个人自己的重转进度(B.10 加 state、todayBudgetUsedH)。只有数和日期。
        etaDays 是整台电脑的:全家还没转的人声 × 钉住的引擎的实时率 ÷ 每天净转得掉的小时(B − 每天新录的人声 × 实时率;
        B 全家、两部手机共用)。净转得掉的 ≤ 0 → etaDays 空、keepsUp false(照这个预算追不上)。"""
        if not archives.exists(pid):
            return None
        rp = getattr(st, "repass", None)
        if rp is None or not callable(getattr(rp, "progress", None)):
            return {"state": "off" if not pv["repass"]["enabled"] else "not_running"}
        try:
            p = rp.progress(pid) or {}
        except Exception as e:  # noqa: BLE001
            log.warning("重转进度拿不到(%s)", type(e).__name__)
            return {"state": "unknown"}
        ints = lambda d: {str(k): int(v) for k, v in (d or {}).items() if _num(v) is not None} if isinstance(d, dict) else {}  # noqa: E731
        day = lambda v: v if isinstance(v, str) and len(v) == 10 and v.replace("-", "").isdigit() else None  # noqa: E731
        done_h = (_num(p.get("speechMsDone")) or 0) / 3_600_000
        pend_h = (_num(p.get("speechMsPending")) or 0) / 3_600_000
        all_h = pend_h
        fn = getattr(rp, "pending_ms_all", None)
        if callable(fn):
            try:
                all_h = max(pend_h, (_num(fn()) or 0) / 3_600_000)
            except Exception as e:  # noqa: BLE001
                log.info("全家还没转的小时拿不到(%s)", type(e).__name__)
        pin = next((r for r in rows if r["pinned"]["repass"] and r["rtf"] is not None), None)
        b = pv["repass"]["hoursPerDay"] if pin else None
        inflow = _num(hours.get("speechHoursPerDay")) if isinstance(hours, dict) and _num(hours.get("days")) else None
        eta = keeps = None
        if all_h <= 0:
            eta = 0
        elif pin and b:
            net = b - (inflow or 0.0) * pin["rtf"]
            keeps = net > 0
            eta = math.ceil(all_h * pin["rtf"] / net) if net > 0 else None
        reason = p.get("reason")
        reason = reason if isinstance(reason, str) and 0 < len(reason) <= 40 and reason.replace("_", "").isalnum() else None
        return {"state": str(p.get("state") or "unknown"), "reason": reason, "captures": ints(p.get("captures")),
                "days": ints(p.get("days")),
                "speechHoursDone": round(done_h, 2), "speechHoursPending": round(pend_h, 2), "etaDays": eta, "keepsUp": keeps,
                "etaScope": "computer",
                "todayBudgetUsedH": round(_num(p.get("todayBudgetUsedH")) or 0, 2),
                "newestDoneDay": day(p.get("newestDoneDay")), "oldestPendingDay": day(p.get("oldestPendingDay")),
                "changed": int(_num(p.get("changed")) or 0), "kept": int(_num(p.get("kept")) or 0),
                "suspicious": int(_num(p.get("suspicious")) or 0)}

    def speech_state(s: WebSession, request: Request) -> dict:
        pv = policy_view(speech_policy())
        admins, need_cli = speech_admins(pv)
        admin = s.pid in admins
        nodes = speech_nodes(pv)
        cat = speech_catalog()
        rows = speech_engine_rows(nodes, cat)
        b_local = pv["repass"]["hoursPerDay"]
        lines, why = None, "admins_only"
        hours = speech_hours()                          # 每个人的进度都要它算"还要几天"(只给天数,不给小时)
        if admin:                                       # 一家录了多少小时:只给管理员看(D.1)
            lines = speech_lines(hours, b_local)
            why = None if lines else ("no_full_day" if isinstance(hours, dict) else "unavailable")
        budget_of = {n["id"]: n["budgetHoursPerDay"] for n in nodes}
        rp_eng, rp_node, live_eng = pv["repass"]["engine"], pv["repass"]["node"], pv["live"]["engine"]
        for r in rows:
            r["zone"], r["share"] = speech_zone(r["rtf"], lines, budget_of.get(r["node"], b_local))
            r["pinned"] = {"repass": bool(rp_eng) and r["id"] == rp_eng and rp_node in (None, r["node"]),
                           "live": live_eng != "auto" and r["id"] == live_eng}
        rows = sort_engine_rows(rows)
        refs = []
        for x in (cat.references if cat else []):
            ce = x.get("convError") if isinstance(x.get("convError"), dict) else {}
            refs.append({"id": x.get("id"), "name": x.get("name"), "convError": _num(ce.get("value")),
                         "convErrorSource": ce.get("source"), "convErrorAlt": ce.get("alt"), "selectable": False})
        return {"canChange": admin, "needAdminCli": need_cli, "stepupLeftS": stepup_left(s),
                "confirmWith": confirm_with(s.pid, request), "policyWritable": _policy_module() is not None,
                "policy": {"repass": {k: v for k, v in pv["repass"].items()}, "live": dict(pv["live"])},
                "nodes": nodes, "lines": lines, "linesWhy": why, "engines": rows, "references": refs,
                "sources": dict(cat.sources) if cat else {}, "catalogUpdated": cat.updated if cat else None,
                "progress": speech_progress(s.pid, pv, rows, hours),
                "limits": {"padMs": list(SPEECH_PAD_MS), "hoursPerDay": list(SPEECH_HOURS), "benchS": list(BENCH_S)}}

    @app.get("/api/speech")
    async def speech_get(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        return await asyncio.to_thread(speech_state, s, request)

    def speech_guard(s: WebSession | None) -> tuple[JSONResponse | None, dict | None]:
        """改语音设置、叫节点量速度:已登录、是管理员、再确认还在 5 分钟里。"""
        if s is None:
            return err(401, "signed_out"), None
        pv = policy_view(speech_policy())
        admins, _ = speech_admins(pv)
        if s.pid not in admins:
            return err(403, "not_allowed"), None
        if stepup_left(s) <= 0:
            return err(403, "stepup_needed"), None
        return None, pv

    def tell_admins(pid: str, summary: str, request: Request) -> None:
        """改了语音设置:给每个管理员发一封信(P2;设了邮箱、配了发信账户的)。信里只有名字、电脑、引擎名和数、来源。"""
        if not auth.mailer.configured():
            return
        pv = policy_view(speech_policy())
        who = registry.people[pid].name if pid in registry.people else pid[:8]
        body_ = (f"{who} 刚在网页上改了电脑「{st.computer_name}」的语音设置:{summary}(来源 {source_of(request)})。"
                 f"不是你们改的:在电脑上运行 aac speech policy show 看现在的设置,并请改的人在手机上登出所有浏览器。\n\n"
                 f"{who} just changed the speech settings of the computer \"{st.computer_name}\" from the web page: {summary} "
                 f"(from {source_of(request)}). If this wasn't expected, run aac speech policy show on the computer.")
        for a in speech_admins(pv)[0]:
            addr = auth.email_of(a)
            if not addr:
                continue
            try:
                auth.mailer.send(addr, "AAC:语音设置改了 / Speech settings changed", body_)
            except Exception as e:  # noqa: BLE001
                log.info("改语音设置的通知信没发出去:%s", type(e).__name__)

    @app.post("/api/speech/policy")
    async def speech_policy_set(request: Request):
        s = current(request)
        bad, pv = await asyncio.to_thread(speech_guard, s)
        if bad is not None:
            return bad
        if _policy_module() is None:
            return err(503, "not_ready")
        o = await body(request)
        for sect, v in o.items():
            if sect not in WEB_POLICY_KEYS or not isinstance(v, dict):
                return err(400, "bad_request", {"field": str(sect)[:40]})
            for k in v:
                if k in CLI_ONLY_KEYS.get(sect, ()):
                    return err(400, "cli_only", {"field": f"{sect}.{k}"})       # P1:只能在电脑上改
                if k not in WEB_POLICY_KEYS[sect]:
                    return err(400, "bad_request", {"field": f"{sect}.{str(k)[:40]}"})
        rp, lv = dict(o.get("repass") or {}), dict(o.get("live") or {})
        if not rp and not lv:
            return err(400, "bad_request", {"field": "empty"})
        if "enabled" in rp and not isinstance(rp["enabled"], bool):
            return err(400, "bad_request", {"field": "repass.enabled"})
        if "padMs" in rp:
            v = rp["padMs"]
            if _num(v) is None or int(v) != v or not SPEECH_PAD_MS[0] <= v <= SPEECH_PAD_MS[1]:
                return err(400, "bad_request", {"field": "repass.padMs"})
            rp["padMs"] = int(v)
        if "hoursPerDay" in rp:
            v = _num(rp["hoursPerDay"])
            if v is None or not SPEECH_HOURS[0] <= v <= SPEECH_HOURS[1]:
                return err(400, "bad_request", {"field": "repass.hoursPerDay"})
            rp["hoursPerDay"] = round(v, 2)
        if ("engine" in rp and rp["engine"] is not None and not isinstance(rp["engine"], str)) or \
                ("engine" in lv and not isinstance(lv["engine"], str)):
            return err(400, "bad_request", {"field": "engine"})

        def check_engines():
            nodes = speech_nodes(pv)
            rows = speech_engine_rows(nodes, speech_catalog())
            if rp.get("engine"):
                cand = [r for r in rows if r["id"] == rp["engine"] and pv["repass"]["node"] in (None, r["node"])]
                if not cand:
                    return err(409, "engine_unusable", {"reason": "unknown"})
                if not any(r["usable"] for r in cand):
                    st_ = cand[0]["state"]
                    return err(409, "engine_unusable", {"reason": "not_verified" if st_ == "ok" else st_})
            if lv.get("engine") and lv["engine"] != "auto":
                cand = [r for r in rows if r["id"] == lv["engine"]]
                if not cand:
                    return err(409, "engine_unusable", {"reason": "unknown"})
                if not any(r["usable"] and r["liveWorker"] for r in cand):
                    return err(409, "engine_unusable", {"reason": "no_live_worker" if any(r["usable"] for r in cand)
                                                        else cand[0]["state"]})
            return None
        if (r := await asyncio.to_thread(check_engines)) is not None:
            return r
        if rp.get("enabled", pv["repass"]["enabled"]) and not rp.get("engine", pv["repass"]["engine"]):
            return err(400, "no_engine")                 # 开着重转却没选引擎
        changes = {k: v for k, v in (("repass", rp), ("live", lv)) if v}
        by = f"web:{s.pid[:8]}"
        try:
            newp = await asyncio.to_thread(policy_update, data_dir, changes, by)
        except Exception as e:  # noqa: BLE001
            log.warning("语音设置没存上(%s)", type(e).__name__)
            return err(500, "save_failed")
        summary = ";".join(f"{sect}.{k}={'on' if v is True else 'off' if v is False else v}"
                           for sect, kv in changes.items() for k, v in kv.items())[:160]
        bname = (await asyncio.to_thread(auth.load, s.pid))["browsers"].get(s.bid, {}).get("name")
        auth.record(s.pid, "speech_policy_set", summary, bname, source_of(request))
        await asyncio.to_thread(tell_admins, s.pid, summary, request)
        rpw = getattr(st, "repass", None)
        if rpw is not None and callable(getattr(rpw, "kick", None)):
            try:
                rpw.kick()
            except Exception as e:  # noqa: BLE001
                log.info("叫重转醒来没成(%s)", type(e).__name__)
        log.info("网页上改了语音设置(%s):%s", s.pid[:8], summary)
        nv = policy_view(newp)
        return {"ok": True, "policy": {"repass": nv["repass"], "live": nv["live"]}}

    @app.post("/api/speech/bench")
    async def speech_bench(request: Request):
        """叫节点量一次速度(D.4):用电池时不量(409 on_battery);一个节点同时只量一个。"""
        s = current(request)
        bad, pv = await asyncio.to_thread(speech_guard, s)
        if bad is not None:
            return bad
        router = speech_router()
        if router is None:
            return err(404, "no_node")
        o = await body(request)
        seconds = o.get("seconds", 60)
        if _num(seconds) is None or int(seconds) != seconds or not BENCH_S[0] <= seconds <= BENCH_S[1]:
            return err(400, "bad_request", {"field": "seconds"})
        states = await asyncio.to_thread(router._sync)
        want = str(o.get("node") or "")
        hit = [ns for ns in states if ns.rec.id == want] if want else (states if len(states) == 1 else [])
        if not hit:
            return err(404, "no_node")
        ns = hit[0]
        if (ns.paused or {}).get("bulk"):
            return err(409, "on_battery")
        if ns.state not in ("available", "paused"):
            return err(409, "node_unavailable", {"state": ns.state})
        eid = str(o.get("engine") or "")
        engs = [e for e in (ns.caps or {}).get("asr") or [] if isinstance(e, dict) and e.get("id") == eid and not e.get("test")]
        if not engs or not isinstance(engs[0].get("key"), str):
            return err(409, "engine_unusable", {"reason": "not_configured"})
        now = time.monotonic()
        for b in benches.values():
            if b["node"] == ns.rec.id and not b["done"] and now - b["at"] < b["seconds"] * 2 + 120:
                return err(409, "bench_running")
        from .speech.client import SpeechClient, SpeechError
        try:
            r = await SpeechClient(ns.rec, allow_test=router.allow_test).control(
                {"op": "bench", "kind": "asr", "engine": engs[0]["key"], "seconds": int(seconds), "sample": BENCH_SAMPLE})
        except SpeechError as e:
            return err(502, "node_error", {"code": e.code})
        bid = r.get("bench") if isinstance(r, dict) else None
        if not isinstance(bid, str) or not bid.replace("-", "").isalnum() or len(bid) > 64:
            return err(502, "node_error", {"code": "no_bench"})
        for k in [k for k, b in benches.items() if b["done"] or now - b["at"] > 3600]:
            benches.pop(k, None)
        benches[bid] = {"node": ns.rec.id, "at": now, "seconds": int(seconds), "done": False, "engine": eid}
        log.info("网页上叫节点量速度(%s):%s,%d 秒", s.pid[:8], eid, int(seconds))
        return JSONResponse({"bench": bid}, status_code=202)

    @app.get("/api/speech/bench/{bid}")
    async def speech_bench_result(bid: str, request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        b = benches.get(bid)
        router = speech_router()
        if b is None or router is None:
            return err(404, "no_bench")
        ns = router.nodes.get(b["node"])
        if ns is None:
            return err(404, "no_node")
        from .speech.client import SpeechClient, SpeechError
        try:
            r = await SpeechClient(ns.rec, allow_test=router.allow_test).bench_result(bid)
        except SpeechError as e:
            return err(502, "node_error", {"code": e.code})
        state = str(r.get("state") or "unknown")
        res = r.get("result") if isinstance(r.get("result"), dict) else {}
        if state in ("done", "failed"):
            b["done"] = True
            if state == "done":
                try:
                    await router.probe(ns)                 # 节点存下了新的速度:重看一次,表里马上有
                except Exception as e:  # noqa: BLE001
                    log.info("量完以后重看节点没成(%s)", type(e).__name__)
        return {"state": state, "engine": b["engine"], "rtf": _num(res.get("rtf")), "audioSec": _num(res.get("audioSec")),
                "error": str(r.get("error"))[:40] if r.get("error") else None}

    return app
