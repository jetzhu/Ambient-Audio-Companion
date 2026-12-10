"""前门(HH-4,docs/household-design.md 第 4 节):设备发来的一切都先进这里,先认出是哪台设备、哪个成员,再往后走。

    /health                     不用钥匙;不说有谁
    /v1/pair                    PIN 配对:在开窗时指定的成员名下加一台设备,发下这台设备的钥匙和 token
    /v1/whoami                  这台电脑叫什么、你是谁(手机设置页上写明"已连到 X,身份:Y")
    /v1/transcribe(-translate)  转写,经排队(workqueue.py)
    /v1/chat/completions 等     转给本机的模型服务(AAC_COMPANION_MODEL_UPSTREAM);模型服务只听本机,前面站着前门

**"是谁"只从钥匙来(HH-3)**,两种认法,结果一样:
- HTTPS 上的 bearer token(从设备钥匙推出来的,household.http_token_of);
- 直连服务转来的请求:直连服务已经按钥匙认出了设备,经本机转过来时带上 `X-AAC-Link-Auth`(只有这台电脑上的进程知道的
  一串字,data/frontdoor-link.txt)和 `X-AAC-Device`。只认从本机来的、带对了那串字的;直连服务转发前会去掉手机带来的同名头。
请求里没有、也不接受"我是某某""查某某的归档"的字段。

镜像手机端 CloudSttProvider 接口(见 protocol/sync-protocol.md)。
"""
from __future__ import annotations

import asyncio
import hmac
import ipaddress
import logging
import os
import stat
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import unquote

import aiohttp
from fastapi import Depends, FastAPI, Header, Request
from fastapi.responses import JSONResponse, StreamingResponse

from . import PROTOCOL_VERSION, __version__
from .config import Config
from .discovery import Advertiser
from .engine import BadWav, build_engine
from .household import Device, Person, Registry
from .pairing import DEFAULT_WINDOW_S, PairOutcome, PairingStore
from .workqueue import FRESH, LIVE, BULK, Busy, WorkQueue

log = logging.getLogger("aac.server")

LINK_AUTH_HEADER = "x-aac-link-auth"
LINK_DEVICE_HEADER = "x-aac-device"
# 转给模型服务的路径(OpenAI 兼容接口里这几样);别的路径一律不转
MODEL_PATHS = ("/v1/chat/completions", "/v1/completions", "/v1/models", "/v1/embeddings")
MODEL_REQUEST_HEADERS = {"content-type", "accept"}
MODEL_RESPONSE_HEADERS = {"content-type"}
MODEL_TIMEOUT_S = 330
MAX_MODEL_BODY = 2 * 1024 * 1024
PRIORITY_PARAM = {"live": LIVE, "fresh": FRESH, "bulk": BULK}


class _Unauthorized(Exception):
    """鉴权失败 → 由 exception handler 统一成 401 JSON。"""


def _err(status: int, code: str, detail: str | None = None, headers: dict | None = None) -> JSONResponse:
    body = {"error": code}
    if detail:
        body["detail"] = detail
    return JSONResponse(status_code=status, content=body, headers=headers)


def load_or_create_link_auth(data_dir: Path) -> str:
    """直连服务和前门之间的那串字(只有自己能读)。两个进程谁先用到谁建。"""
    path = data_dir / "frontdoor-link.txt"
    if path.exists():
        return path.read_text().strip()
    data_dir.mkdir(parents=True, exist_ok=True)
    value = os.urandom(32).hex()
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, stat.S_IRUSR | stat.S_IWUSR)
    except FileExistsError:                        # 另一个进程刚建好
        return path.read_text().strip()
    with os.fdopen(fd, "w") as f:
        f.write(value + "\n")
    return value


def _loopback(host: str | None) -> bool:
    try:
        return host is not None and ipaddress.ip_address(host).is_loopback
    except ValueError:
        return host == "testclient"                # FastAPI TestClient 的"来访地址"


def model_path_ok(path: str) -> bool:
    """只转规范化过的、在名单里的路径(和直连服务的 check_path 一个思路)。"""
    if not path.startswith("/") or "\\" in path or "%" in path or "//" in path or ".." in path:
        return False
    decoded = unquote(path)
    return any(decoded == p or decoded.startswith(p + "/") for p in MODEL_PATHS)


def create_app(cfg: Config, force_pair_window: bool = False, pair_person: str | None = None,
               registry: Registry | None = None) -> FastAPI:
    registry = registry or Registry(cfg.data_dir, computer_name=cfg.name)
    link_auth = load_or_create_link_auth(cfg.data_dir)
    pairing = PairingStore(pin_override=cfg.pin)
    engine = build_engine(cfg.engine, cfg.model, cfg.compute_type)
    advertiser = Advertiser(cfg.name, cfg.port, engine.id, cfg.instance_id)
    queue = WorkQueue()
    model_upstream = (os.environ.get("AAC_COMPANION_MODEL_UPSTREAM") or "").strip().rstrip("/") or None
    model_key = (os.environ.get("AAC_COMPANION_MODEL_KEY") or "").strip() or None
    http: dict[str, aiohttp.ClientSession] = {}

    # 配对窗口:首启(还没有任何设备)自动开 / --pair 强制开。配上的设备归谁:
    # 指定了就是指定的那个成员;只有一个成员时就是这个成员;有几个成员又没指定,就不开(不能猜)。
    banner = None
    if force_pair_window or not any(d.active for d in registry.devices.values()):
        person = registry.find_person(pair_person) if pair_person else (
            next(iter(registry.people.values())) if len(registry.people) == 1 else None)
        if person is None:
            banner = "有几个成员,开配对窗口要指定配给谁:--pair <成员>" if not pair_person else f"没有叫 {pair_person} 的成员"
        else:
            pin = pairing.open_window(DEFAULT_WINDOW_S, person.id)
            banner = f"🔓 配对窗口已开 {DEFAULT_WINDOW_S / 60:.0f} 分钟,配给「{person.name}」  PIN: {pin}"

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        log.info("=" * 52)
        log.info(" AAC companion '%s'  v%s  protocol=%d", cfg.name, __version__, PROTOCOL_VERSION)
        log.info(" 引擎:%s   成员 %d 个,有效设备 %d 台", engine.id, len(registry.people),
                 sum(1 for d in registry.devices.values() if d.active))
        log.info(" 实例 ID: %s   (手机配对界面显示前 6 位 %s 供核对)", cfg.instance_id, cfg.instance_id[:6])
        log.info(" TLS 自签证书指纹: %s…", cfg.cert_fp[:12])
        log.info(" 模型:%s", f"转给 {model_upstream}" if model_upstream else "没有配(AAC_COMPANION_MODEL_UPSTREAM),模型请求回 503")
        log.info(" %s", banner or "🔒 配对窗口关着。要配新设备:devices add(设备码),或者带 --pair <成员> 重启")
        log.info("=" * 52)
        # 只听本机时(常驻服务的默认:只让直连服务进来)不在局域网上广播自己
        announce = not _loopback(cfg.host)
        if announce:
            await advertiser.start()
        try:
            yield
        finally:
            if announce:
                await advertiser.stop()
            await queue.close()
            if "s" in http:
                await http["s"].close()

    app = FastAPI(title="AAC PC Companion", version=__version__, lifespan=lifespan)

    # ---- 认人 ----
    def caller(request: Request, authorization: str | None = Header(default=None)) -> tuple[Device, Person]:
        h = request.headers
        if LINK_AUTH_HEADER in h:
            client = request.client.host if request.client else None
            if not _loopback(client) or not hmac.compare_digest(h[LINK_AUTH_HEADER].encode(), link_auth.encode()):
                log.warning("有人带着直连服务的头来,但不是从本机来的、或者那串字不对:不认")
                raise _Unauthorized()
            found = registry.device_by_id(h.get(LINK_DEVICE_HEADER))
        else:
            token = authorization[7:].strip() if authorization and authorization.lower().startswith("bearer ") else None
            found = registry.device_by_token(token)
        if found is None:
            raise _Unauthorized()
        try:
            registry.mark_seen(found[0].id)
        except OSError:
            pass
        return found

    # ---- 端点 ----
    @app.get("/health")
    def health():
        return {
            "service": "aac-companion",
            "version": __version__,
            "protocol": PROTOCOL_VERSION,
            "engine": engine.id,
            "ready": engine.ready(),
            "id": cfg.instance_id,
            "cert_fp": cfg.cert_fp,
        }

    @app.post("/v1/pair")
    async def pair(request: Request):
        try:
            body = await request.json()
        except (ValueError, TypeError):
            return _err(400, "bad_request", "expected JSON body")
        await asyncio.sleep(0.3)  # 拖慢暴力尝试(不阻塞事件循环)
        device_name = str(body.get("device_name", "手机"))[:60]
        outcome = pairing.attempt_pair(str(body.get("pin", "")))
        if outcome is PairOutcome.OK:
            person = registry.people.get(pairing.person or "")
            if person is None:
                return _err(409, "no_person", "the person this window was opened for is gone")
            device, key = registry.add_device(person.id, device_name)
            log.info("已配对新设备:%s(归「%s」)", device.name, person.name)
            return {
                "token": device.http_token(), "device_key": key, "device_id": device.id,
                "companion_name": cfg.name, "person": person.name, "protocol": PROTOCOL_VERSION,
                "id": cfg.instance_id, "cert_fp": cfg.cert_fp,
            }
        if outcome is PairOutcome.CLOSED:
            log.info("拒绝配对:窗口未开")
            return _err(403, "pairing_closed", "pairing window is closed; reopen on the PC")
        if outcome is PairOutcome.LOCKED:
            wait = int(pairing.lock_remaining_s()) + 1
            log.info("拒绝配对:暴力锁定中,剩 %ds", wait)
            return _err(429, "locked", f"retry in {wait}s", headers={"Retry-After": str(wait)})
        log.info("配对 PIN 错误")
        return _err(401, "bad_pin")

    @app.api_route("/v1/whoami", methods=["GET", "POST"])     # 手机经直连只发 POST
    def whoami(who: tuple[Device, Person] = Depends(caller)):
        device, person = who
        return {"computer": cfg.name, "id": cfg.instance_id, "person": person.name,
                "device": device.name, "device_id": device.id, "legacy_key": device.legacy}

    async def _transcribe(request: Request, who: tuple[Device, Person], lang: str, priority: str | None):
        wav = await request.body()
        prio = PRIORITY_PARAM.get(priority or "fresh", FRESH)
        try:
            return wav, await queue.run(who[1].id, prio, lambda: engine.transcribe(wav, lang))
        except Busy as busy:
            return wav, busy

    @app.post("/v1/transcribe")
    async def transcribe(request: Request, lang: str = "auto", priority: str | None = None,
                         who: tuple[Device, Person] = Depends(caller)):
        wav, r = await _transcribe(request, who, lang, priority)
        if isinstance(r, Busy):
            return _err(429, "busy", "the computer is busy", headers={"Retry-After": str(r.retry_after)})
        if isinstance(r, BadWav):
            return _err(415, "bad_wav", str(r))
        log.info("/v1/transcribe  %d bytes  lang=%s → %dms  text[%d]", len(wav), lang, r.duration_ms, len(r.text))
        return {"text": r.text, "lang": r.lang, "duration_ms": r.duration_ms, "engine": engine.id}

    @app.post("/v1/transcribe-translate")
    async def transcribe_translate(request: Request, lang: str = "auto", target: str | None = None,
                                   priority: str | None = None, who: tuple[Device, Person] = Depends(caller)):
        wav, r = await _transcribe(request, who, lang, priority)
        if isinstance(r, Busy):
            return _err(429, "busy", "the computer is busy", headers={"Retry-After": str(r.retry_after)})
        log.info("/v1/transcribe-translate  %d bytes  lang=%s target=%s → %dms", len(wav), lang, target, r.duration_ms)
        # POC:companion 暂无本地翻译引擎 → translated=null,手机端再走文本翻译(同 DashScope 档语义)
        return {"original": r.text, "translated": None, "lang": r.lang, "engine": engine.id}

    @app.exception_handler(BadWav)
    async def _bad_wav(_request: Request, exc: BadWav):
        return _err(415, "bad_wav", str(exc))

    @app.api_route("/v1/{rest:path}", methods=["GET", "POST"])
    async def model_proxy(request: Request, rest: str, who: tuple[Device, Person] = Depends(caller)):
        """转给本机的模型服务。设备带来的 Authorization 不往后传(那是设备的钥匙,不是模型的 key)。"""
        path = request.url.path
        if not model_path_ok(path):
            return _err(404, "not_found")
        if model_upstream is None:
            return _err(503, "no_model", "no model service is configured on this computer")
        body = await request.body()
        if len(body) > MAX_MODEL_BODY:
            return _err(413, "too_large")
        headers = {k: v for k, v in request.headers.items() if k.lower() in MODEL_REQUEST_HEADERS}
        if model_key:
            headers["authorization"] = f"Bearer {model_key}"
        if "s" not in http or http["s"].closed:
            http["s"] = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=MODEL_TIMEOUT_S, connect=10))
        url = model_upstream + path + (f"?{request.url.query}" if request.url.query else "")
        try:
            resp = await http["s"].request(request.method, url, data=body or None, headers=headers, allow_redirects=False)
        except Exception as exc:  # noqa: BLE001
            log.info("模型服务连不上:%s", type(exc).__name__)
            return _err(502, "model_unreachable", type(exc).__name__)
        out_headers = {k: v for k, v in resp.headers.items() if k.lower() in MODEL_RESPONSE_HEADERS}
        # 日志里只有路径、大小、谁(设备名),没有内容
        log.info("模型 %s %s -> %d,请求 %d 字节(%s)", request.method, path, resp.status, len(body), who[0].name)

        async def stream():
            try:
                async for chunk in resp.content.iter_any():  # 流式应答收到多少转多少
                    yield chunk
            finally:
                resp.release()

        return StreamingResponse(stream(), status_code=resp.status, headers=out_headers)

    @app.exception_handler(_Unauthorized)
    async def _unauth_handler(_request: Request, _exc: _Unauthorized):
        return _err(401, "unauthorized", "missing, invalid or revoked device key")

    app.state.registry = registry
    app.state.queue = queue
    app.state.pairing = pairing
    return app
