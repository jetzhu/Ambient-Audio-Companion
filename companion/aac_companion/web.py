"""网页访问(HH-15 到 HH-21,docs/household-design.md 13.4):手机不在身边时,在浏览器里提问、按天翻笔记、看出处、听录音。

- **只在本机监听**(默认 127.0.0.1:8770,AAC_COMPANION_WEB_PORT;0 = 不开)。经 Tailscale 来的由 `tailscale serve`
  转到这个口,它的名字要写进 AAC_COMPANION_WEB_HOSTS;别的 Host 一律不认(防 DNS rebinding)。
- **登录**:口令(浏览器里先算好 auth,电脑见不到口令)+ 第二道验证(验证器动态码);或者一个抄写码(一次性,不要第二道)。
  名字不对、口令不对、码不对,一律"登录不成功"。试错有上限(webauth.py)。
- **会话**:cookie 里一个随机号,服务器内存里记着;15 分钟不动、或者满 8 小时就失效;"所有浏览器都登出"、作废浏览器、
  关掉网页访问,都让已有的会话失效。重启以后都要重新登录。
- **只看和问**:没有改设置、忘掉、抹掉、导出、管理的接口。
- 每个响应:不缓存、不带来源、不许被嵌进别的页面、脚本和样式只能来自本机(CSP)。改状态的请求要带 X-AAC 头,
  Origin 要是自己(加上 SameSite=Strict 的 cookie,别的网站带不过来)。
- 日志里只有成员编号的开头、事件和数量;没有问题、回答、口令、码。
"""
from __future__ import annotations

import asyncio
import logging
import os
import secrets
import time
import uuid
from dataclasses import dataclass, field
from datetime import date, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

from fastapi import FastAPI, Request
from fastapi.responses import FileResponse, JSONResponse, Response

from . import recordtools as rt
from . import timeresolve as tr
from .webauth import PAUSE_MAX_S, WebAuth, pause_after

log = logging.getLogger("aac.web")

IDLE_S = 15 * 60
MAX_S = 8 * 3600
PENDING_S = 5 * 60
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
    "Content-Security-Policy": ("default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                                "media-src 'self'; connect-src 'self'; form-action 'none'; frame-ancestors 'none'; base-uri 'none'"),
}


@dataclass
class WebSession:
    pid: str
    bid: str
    gen: int
    secure: bool
    created: float = field(default_factory=time.monotonic)
    last: float = field(default_factory=time.monotonic)


@dataclass
class Pending:
    pid: str
    source: str
    at: float = field(default_factory=time.monotonic)


def allowed_hosts(port: int) -> set[str]:
    hosts = {f"localhost:{port}", f"127.0.0.1:{port}"}
    for h in (os.environ.get("AAC_COMPANION_WEB_HOSTS") or "").split(","):
        if h.strip():
            hosts.add(h.strip().lower())
    return hosts


def create_web_app(main_app: FastAPI, port: int, auth: WebAuth | None = None) -> FastAPI:
    st = main_app.state
    registry, archives = st.registry, st.archives
    auth = auth or st.webauth
    hosts = allowed_hosts(port)
    sessions: dict[str, WebSession] = {}
    pending: dict[str, Pending] = {}
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    app.state.sessions = sessions
    app.state.auth = auth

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
        return {"next": "second", "pending": token, "factors": factors}

    @app.post("/api/login/second")
    async def login_second(request: Request):
        o = await body(request)
        now = time.monotonic()
        for k in [k for k, v in pending.items() if now - v.at > PENDING_S]:
            pending.pop(k, None)
        pe = pending.get(str(o.get("pending") or ""))
        if pe is None or pe.source != source_of(request):
            return err(401, "signin_failed")
        if (r := too_many(pe.pid, request)) is not None:
            return r
        ok = await asyncio.to_thread(auth.check_totp, pe.pid, str(o.get("totp") or "")[:12])
        if not ok:
            return failed(pe.pid, request, "totp")
        pending.pop(str(o.get("pending")), None)
        auth.succeeded(f"p:{pe.pid}", f"ip:{source_of(request)}")
        return start_session(request, pe.pid, "password+totp")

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

    @app.post("/api/logout")
    async def logout(request: Request):
        sessions.pop(request.cookies.get(SESSION_COOKIE) or "", None)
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
        if archives.exists(pid):
            tz = archives.get(pid).latest_tz()
            try:
                ZoneInfo(tz or "")
                return tz
            except Exception:  # noqa: BLE001
                pass
        return "Asia/Shanghai"

    @app.get("/api/me")
    async def me(request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        d = await asyncio.to_thread(auth.load, s.pid)
        return {"name": registry.people[s.pid].name, "computer": st.computer_name,
                "browser": d["browsers"][s.bid]["name"], "codesLeft": len(d["codes"]),
                "hasArchive": archives.exists(s.pid), "tz": tz_of(s.pid), "idleS": IDLE_S,
                "log": [e for e in d["log"] if e["event"].startswith(("signin", "code", "paused", "signout"))][-20:]}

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
        status, r = await st.run_ask(registry.people[s.pid], q, f"web-{s.bid}-{conv}"[:64], tz_of(s.pid))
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
        tz = tz_of(s.pid)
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
        tz = tz_of(s.pid)
        a = archives.get(s.pid)

        def work():
            f, t = tr.to_millis(d, d, tz)
            notes = [n for n in a.notes_overlapping(f, t) if f <= n["startMs"] < t]
            page = a.page("day", d.isoformat())
            return {"day": d.isoformat(), "digest": (page or {}).get("body"), "notes": [
                {"id": n["id"], "title": n.get("title") or "", "summary": n.get("summary") or "", "startMs": n["startMs"],
                 "endMs": n["endMs"], "items": [{"kind": i.get("kind"), "text": i.get("text") or "", "atMs": i.get("atMs"),
                                                 "owner": i.get("owner"), "due": i.get("due"), "done": bool(i.get("done"))}
                                                for i in n.get("items") or [] if not i.get("dismissed")]}
                for n in notes]}
        return await asyncio.to_thread(work)

    @app.post("/api/around")
    async def around(request: Request):
        """出处那一刻前后 3 分钟的原话,和能不能听。"""
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if not archives.exists(s.pid):
            return err(404, "no_archive")
        o = await body(request)
        try:
            at = int(o.get("atMs"))
        except (TypeError, ValueError):
            return err(400, "bad_time")
        a = archives.get(s.pid)

        def work():
            sentences = a.sentences_between(at - 3 * 60_000, at + 3 * 60_000)
            cap = a.capture_at(at)
            audio = {"capture": cap["id"], "offsetS": max(0, (at - cap["startMs"]) / 1000)} if cap and cap["hasAudio"] else None
            return {"sentences": sentences, "audio": audio}
        return await asyncio.to_thread(work)

    @app.get("/api/audio/{capture_id}")
    async def audio(capture_id: str, request: Request):
        s = current(request)
        if s is None:
            return err(401, "signed_out")
        if not archives.exists(s.pid) or not capture_id.replace("-", "").isalnum() or len(capture_id) > 64:
            return Response(status_code=404)
        blob = await asyncio.to_thread(archives.get(s.pid).audio, capture_id)
        if blob is None:
            return Response(status_code=404)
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

    return app
