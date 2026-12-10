"""前门(HH-4,docs/household-design.md 第 4 节):设备发来的一切都先进这里,先认出是哪台设备、哪个成员,再往后走。

    /health                     不用钥匙;不说有谁
    /v1/pair                    PIN 配对:在开窗时指定的成员名下加一台设备,发下这台设备的钥匙和 token
    /v1/whoami                  这台电脑叫什么、你是谁(手机设置页上写明"已连到 X,身份:Y")
    /v1/transcribe(-translate)  转写,经排队(workqueue.py)
    /v1/chat/completions 等     转给本机的模型服务(AAC_COMPANION_MODEL_UPSTREAM);模型服务只听本机,前面站着前门
    /v1/sync/…                  手机把记录交给这个成员的归档(archive.py;协议见 protocol/sync-protocol.md §4a)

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
import json
import ipaddress
import logging
import os
import stat
import time
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import unquote

import aiohttp
from fastapi import Depends, FastAPI, Header, Request
from fastapi.responses import JSONResponse, StreamingResponse

from . import PROTOCOL_VERSION, __version__
from . import recordtools
from .archive import ArchiveError, Archives
from .config import Config
from .discovery import Advertiser
from .engine import BadWav, build_engine
from .household import Device, Person, Registry
from .pairing import DEFAULT_WINDOW_S, PairOutcome, PairingStore
from .notesworker import NotesWorker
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
MAX_SYNC_JSON = 4 * 1024 * 1024           # 一批记录(手机一批不到 1 MB;直连那条路本身限 2 MB)
MAX_AUDIO_CHUNK = 2 * 1024 * 1024
SYNC_BATCH = 200                          # 一批最多几条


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
    archives = Archives(cfg.data_dir)
    model_upstream = (os.environ.get("AAC_COMPANION_MODEL_UPSTREAM") or "").strip().rstrip("/") or None
    model_key = (os.environ.get("AAC_COMPANION_MODEL_KEY") or "").strip() or None
    http: dict[str, aiohttp.ClientSession] = {}
    notes_worker = NotesWorker(archives, registry, queue, model_upstream, model_key)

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
        await notes_worker.start()
        try:
            yield
        finally:
            await notes_worker.stop()
            if announce:
                await advertiser.stop()
            await queue.close()
            archives.close()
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

    # ---- 同步:手机把记录交给自己的归档(只能交给钥匙认出的那个成员的,请求里没有"交给谁") ----

    async def _json(request: Request) -> dict:
        body = await request.body()
        if len(body) > MAX_SYNC_JSON:
            raise ArchiveError("too large")
        try:
            obj = json.loads(body or b"{}")
        except ValueError:
            raise ArchiveError("not json")
        if not isinstance(obj, dict):
            raise ArchiveError("not an object")
        return obj

    def _list(obj: dict, key: str) -> list:
        v = obj.get(key) or []
        if not isinstance(v, list) or len(v) > SYNC_BATCH:
            raise ArchiveError(f"{key}: not a list or more than {SYNC_BATCH}")
        if not all(isinstance(x, dict) for x in v):
            raise ArchiveError(f"{key}: items must be objects")
        return v

    @app.post("/v1/sync/hello")
    async def sync_hello(request: Request, who: tuple[Device, Person] = Depends(caller)):
        device, person = who
        body = await request.body()
        settings = {}
        if body.strip():
            obj = await _json(request)
            settings = obj.get("settings") if isinstance(obj.get("settings"), dict) else {}
        archive = archives.get(person.id)
        if settings:
            await asyncio.to_thread(archive.set_settings, settings)       # HH-6:这个人的选择跟着人走
        stats = await asyncio.to_thread(archive.stats)
        return {"archive": 1, "computer": cfg.name, "id": cfg.instance_id, "person": person.name,
                "device_id": device.id, "max_chunk": 1024 * 1024, "batch": SYNC_BATCH, "stats": stats,
                # NOTE-12:电脑替这个人写笔记时,手机只给电脑还没有的那段时间写临时稿
                "notes": {"pc": await asyncio.to_thread(notes_worker.writes_for, person.id)}}

    @app.post("/v1/sync/forget")
    async def sync_forget(request: Request, who: tuple[Device, Person] = Depends(caller)):
        spans = _list(await _json(request), "spans")
        done = await asyncio.to_thread(archives.get(who[1].id).forget, spans)
        log.info("同步:忘掉 %d 段(%s)", len(done), who[0].name)
        notes_worker.kick()
        return {"applied": done}

    @app.post("/v1/sync/captures")
    async def sync_captures(request: Request, who: tuple[Device, Person] = Depends(caller)):
        caps = _list(await _json(request), "captures")
        res = await asyncio.to_thread(archives.get(who[1].id).put_captures, who[0].id, caps)
        log.info("同步:采集 %d 条、转写段 %d 句(%s)", len(caps), sum(len(c.get("segments") or []) for c in caps), who[0].name)
        notes_worker.kick()
        return {"results": [{"id": r.id, "text": r.text, "audio": r.audio} for r in res]}

    @app.post("/v1/sync/audio")
    async def sync_audio(request: Request, capture: str, offset: int, total: int, sha256: str,
                         who: tuple[Device, Person] = Depends(caller)):
        chunk = await request.body()
        if len(chunk) > MAX_AUDIO_CHUNK:
            return _err(413, "too_large")
        r = await asyncio.to_thread(archives.get(who[1].id).put_audio_chunk, capture, offset, total, sha256, chunk)
        if r.get("error") == "offset":
            return JSONResponse(status_code=409, content=r)
        if r.get("error") == "unknown_capture":
            return _err(404, "unknown_capture", "send the capture before its audio")
        if r.get("error") in ("forgotten", "checksum"):
            return JSONResponse(status_code=409 if r["error"] == "checksum" else 410, content=r)
        if r.get("done"):
            log.info("同步:一段音频收齐,%d 字节(%s)", total, who[0].name)
        return r

    @app.post("/v1/sync/records")
    async def sync_records(request: Request, who: tuple[Device, Person] = Depends(caller)):
        obj = await _json(request)
        notes, pages, links = _list(obj, "notes"), _list(obj, "pages"), obj.get("links") or []
        if not isinstance(links, list) or len(links) > 20 * SYNC_BATCH:
            raise ArchiveError("links")
        r = await asyncio.to_thread(archives.get(who[1].id).put_records, notes, pages, links)
        log.info("同步:笔记 %d 条、页面 %d 页(%s)", len(notes), len(pages), who[0].name)
        notes_worker.kick()
        return r

    @app.post("/v1/sync/pull")
    async def sync_pull(request: Request, who: tuple[Device, Person] = Depends(caller)):
        """电脑写的笔记和日摘要回到手机(sync-protocol.md §4c):序号大于 since 的,一次最多 limit 条。"""
        obj = await _json(request)
        since = obj.get("since", 0)
        limit = obj.get("limit", SYNC_BATCH)
        if isinstance(since, bool) or not isinstance(since, int) or since < 0:
            raise ArchiveError("since")
        if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= SYNC_BATCH:
            raise ArchiveError("limit")
        if not archives.exists(who[1].id):
            return {"notes": [], "pages": [], "links": [], "next": since, "more": False}
        r = await asyncio.to_thread(archives.get(who[1].id).changes_since, since, limit)
        if r["notes"] or r["pages"]:
            log.info("同步:手机取走电脑写的笔记 %d 条、页面 %d 页(%s)", len(r["notes"]), len(r["pages"]), who[0].name)
        return r

    # ---- 只读的记录工具(QA-9;sync-protocol.md §4b) ----
    # 手机的问答引擎调它们,在这个成员的全部记录里找材料。只读,绑死在钥匙认出的成员的归档上;
    # 这个成员还没同步过(没有归档)就答 404,不替人建一个空归档。日志只记工具名、条数和用时。

    def _int(obj: dict, key: str, default: int | None = None) -> int:
        v = obj.get(key, default)
        if v is None or isinstance(v, bool):
            raise ArchiveError(key)
        try:
            return int(v)
        except (TypeError, ValueError):
            raise ArchiveError(key)

    async def _tool(request: Request, who, fn):
        if not archives.exists(who[1].id):
            return _err(404, "no_archive", "nothing synced to this computer yet")
        obj = await _json(request)
        t0 = time.monotonic()
        r = await asyncio.to_thread(fn, archives.get(who[1].id), obj)
        if r is None:
            return _err(410, "gone")
        log.info("记录工具 %s:%d 条,%d ms(%s)", request.url.path.rsplit("/", 1)[-1],
                 len(r.get("excerpts") or r.get("sentences") or []), int((time.monotonic() - t0) * 1000), who[0].name)
        return r

    @app.post("/v1/records/search")
    async def records_search(request: Request, who: tuple[Device, Person] = Depends(caller)):
        return await _tool(request, who, lambda a, o: recordtools.search(
            a, str(o.get("query") or "")[:500], str(o.get("mode") or "ANY"), _int(o, "fromMs", 0),
            _int(o, "toMs", 2**62), _int(o, "limit", recordtools.SEARCH_LIMIT)))

    @app.post("/v1/records/notes")
    async def records_notes(request: Request, who: tuple[Device, Person] = Depends(caller)):
        return await _tool(request, who, lambda a, o: recordtools.list_notes(
            a, _int(o, "fromMs", 0), _int(o, "toMs", 2**62), _int(o, "limit", recordtools.NOTES_LIMIT)))

    @app.post("/v1/records/items")
    async def records_items(request: Request, who: tuple[Device, Person] = Depends(caller)):
        return await _tool(request, who, lambda a, o: recordtools.list_items(
            a, o.get("kind"), _int(o, "fromMs", 0), _int(o, "toMs", 2**62), _int(o, "limit", recordtools.ITEMS_LIMIT)))

    @app.post("/v1/records/read")
    async def records_read(request: Request, who: tuple[Device, Person] = Depends(caller)):
        return await _tool(request, who, lambda a, o: recordtools.read(
            a, str(o.get("kind") or ""), str(o.get("ref") or ""), _int(o, "startMs"), _int(o, "endMs")))

    @app.post("/v1/records/day")
    async def records_day(request: Request, who: tuple[Device, Person] = Depends(caller)):
        return await _tool(request, who, lambda a, o: recordtools.read_day(
            a, str(o.get("date") or "")[:10], _int(o, "fromMs"), _int(o, "toMs")))

    @app.post("/v1/records/around")
    async def records_around(request: Request, who: tuple[Device, Person] = Depends(caller)):
        return await _tool(request, who, lambda a, o: recordtools.around(
            a, str(o.get("kind") or ""), str(o.get("ref") or ""), _int(o, "atMs"), _int(o, "windowMs", 3 * 60_000)))

    @app.exception_handler(ArchiveError)
    async def _archive_err(_request: Request, exc: ArchiveError):
        return _err(400, "bad_request", str(exc))

    @app.exception_handler(KeyError)
    async def _missing_field(_request: Request, exc: KeyError):
        return _err(400, "bad_request", f"missing field {exc}")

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
    app.state.archives = archives
    app.state.notes = notes_worker
    return app
