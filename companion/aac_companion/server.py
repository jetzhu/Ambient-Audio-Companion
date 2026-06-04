"""FastAPI 应用:/health、/v1/pair、/v1/transcribe、/v1/transcribe-translate。

镜像手机端 CloudSttProvider 接口(见 protocol/sync-protocol.md)。
"""
from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from datetime import datetime, timezone

from fastapi import Depends, FastAPI, Header, Request
from fastapi.responses import JSONResponse

from . import PROTOCOL_VERSION, __version__
from .config import Config
from .discovery import Advertiser
from .engine import BadWav, build_engine
from .pairing import DEFAULT_WINDOW_S, PairOutcome, PairingStore

log = logging.getLogger("aac.server")


class _Unauthorized(Exception):
    """鉴权失败 → 由 exception handler 统一成 401 JSON。"""


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def _err(status: int, code: str, detail: str | None = None) -> JSONResponse:
    body = {"error": code}
    if detail:
        body["detail"] = detail
    return JSONResponse(status_code=status, content=body)


def create_app(cfg: Config, force_pair_window: bool = False) -> FastAPI:
    pairing = PairingStore(cfg.data_dir / "paired.json", pin_override=cfg.pin)
    engine = build_engine(cfg.engine, cfg.model, cfg.compute_type)
    advertiser = Advertiser(cfg.name, cfg.port, engine.id, cfg.instance_id)

    # 配对窗口:首启自动开(仅当还没配过任何设备)/ --pair 强制开;否则关闭(需 --pair 再开)。
    # 同步开窗(非 lifespan),让 TestClient 也能配对。
    if force_pair_window or pairing.device_count() == 0:
        pin = pairing.open_window(DEFAULT_WINDOW_S)
        _pair_banner = (True, pin)
    else:
        _pair_banner = (False, None)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        log.info("=" * 52)
        log.info(" AAC companion '%s'  v%s  protocol=%d", cfg.name, __version__, PROTOCOL_VERSION)
        log.info(" 引擎:%s   已配对设备:%d", engine.id, pairing.device_count())
        log.info(" 实例 ID: %s   (手机配对界面显示前 6 位 %s 供核对)", cfg.instance_id, cfg.instance_id[:6])
        log.info(" TLS 自签证书指纹: %s…   (HTTPS;配对时手机 pin)", cfg.cert_fp[:12])
        if _pair_banner[0]:
            log.info(" 🔓 配对窗口已开 %.0f 分钟  PIN: %s   (手机配对时输入;窗口内可配多台)",
                     DEFAULT_WINDOW_S / 60, _pair_banner[1])
        else:
            log.info(" 🔒 配对窗口已关(已有配对设备)。需新配对:带 --pair 重启")
        log.info(" ⚠ 手机连不上?需放行入站端口 %d(管理员 PowerShell):", cfg.port)
        log.info('   New-NetFirewallRule -DisplayName "AAC companion" -Direction Inbound -LocalPort %d -Protocol TCP -Action Allow', cfg.port)
        log.info("=" * 52)
        await advertiser.start()
        try:
            yield
        finally:
            await advertiser.stop()

    app = FastAPI(title="AAC PC Companion", version=__version__, lifespan=lifespan)

    # ---- 鉴权依赖 ----
    def require_token(authorization: str | None = Header(default=None)) -> None:
        token = None
        if authorization and authorization.lower().startswith("bearer "):
            token = authorization[7:].strip()
        if not pairing.is_valid(token):
            # FastAPI 依赖里抛 → 由下方 exception handler 统一成 401 JSON
            raise _Unauthorized()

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
        device_name = str(body.get("device_name", "unknown"))
        outcome, token = pairing.attempt_pair(str(body.get("pin", "")), device_name, _now_iso())
        if outcome is PairOutcome.OK:
            log.info("已配对新设备:%s", device_name)
            return {
                "token": token, "companion_name": cfg.name, "protocol": PROTOCOL_VERSION,
                "id": cfg.instance_id, "cert_fp": cfg.cert_fp,
            }
        if outcome is PairOutcome.CLOSED:
            log.info("拒绝配对:窗口未开(需 --pair 开窗)")
            return _err(403, "pairing_closed", "pairing window is closed; reopen on the PC")
        if outcome is PairOutcome.LOCKED:
            wait = int(pairing.lock_remaining_s()) + 1
            log.info("拒绝配对:暴力锁定中,剩 %ds", wait)
            return JSONResponse(status_code=429, content={"error": "locked", "detail": f"retry in {wait}s"},
                                headers={"Retry-After": str(wait)})
        log.info("配对 PIN 错误")
        return _err(401, "bad_pin")

    @app.post("/v1/transcribe", dependencies=[Depends(require_token)])
    async def transcribe(request: Request, lang: str = "auto"):
        wav = await request.body()
        try:
            r = engine.transcribe(wav, lang)
        except BadWav as e:
            return _err(415, "bad_wav", str(e))
        log.info("/v1/transcribe  %d bytes  lang=%s → %dms  text[%d]", len(wav), lang, r.duration_ms, len(r.text))
        return {"text": r.text, "lang": r.lang, "duration_ms": r.duration_ms, "engine": engine.id}

    @app.post("/v1/transcribe-translate", dependencies=[Depends(require_token)])
    async def transcribe_translate(request: Request, lang: str = "auto", target: str | None = None):
        wav = await request.body()
        try:
            r = engine.transcribe(wav, lang)
        except BadWav as e:
            return _err(415, "bad_wav", str(e))
        log.info("/v1/transcribe-translate  %d bytes  lang=%s target=%s → %dms", len(wav), lang, target, r.duration_ms)
        # POC:companion 暂无本地翻译引擎 → translated=null,手机端再走文本翻译(同 DashScope 档语义)
        return {
            "original": r.text,
            "translated": None,
            "lang": r.lang,
            "engine": engine.id,
        }

    @app.exception_handler(_Unauthorized)
    async def _unauth_handler(_request: Request, _exc: _Unauthorized):
        return _err(401, "unauthorized", "missing or invalid bearer token")

    return app
