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
from . import passkey as pk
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
                "requests": reqs, "code": code,
                "confirmWith": {"phoneCode": True, "writtenCode": auth.codes_left(s.pid) > 0,
                                "passkey": bool(auth.passkey_ids(s.pid, pk.rp_id_for((request.headers.get("host") or "").lower()) or ""))}}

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
                "passkeys": len(d.get("passkeys") or {}),
                "log": [e for e in d["log"] if e["event"].startswith(("signin", "code", "paused", "signout", "passkey", "phone", "stepup"))][-20:]}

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
