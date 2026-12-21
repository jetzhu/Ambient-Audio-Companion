"""前门(HH-4,docs/household-design.md 第 4 节):设备发来的一切都先进这里,先认出是哪台设备、哪个成员,再往后走。

    /health                     不用钥匙;不说有谁
    /v1/pair                    PIN 配对:在开窗时指定的成员名下加一台设备,发下这台设备的钥匙和 token
    /v1/whoami                  这台电脑叫什么、你是谁(手机设置页上写明"已连到 X,身份:Y")
    /v1/transcribe(-translate)  转写:交给语音服务(speech/router.py),不经排队;没有引擎回 503,不回占位的字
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
import re
import stat
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import unquote
from zoneinfo import ZoneInfo

import aiohttp
from fastapi import Depends, FastAPI, Header, Request
from fastapi.responses import JSONResponse, StreamingResponse

from . import PROTOCOL_VERSION, __version__
from . import recordtools
from . import replylimits as rl
from .ask import VERSION as ASK_VERSION, AskEngine, Sessions as AskSessions
from .archive import LEVELS, ArchiveError, Archives, _id as _archive_id
from .config import Config
from .discovery import Advertiser
from .engine import BadWav, read_pcm16
from .household import KIND_TICKET, Device, Person, Registry
from . import phone_pairing as pp
from .pairing import DEFAULT_WINDOW_S, PairOutcome, PairingStore
from .notesworker import NotesWorker
from .notewriter import ModelError
from .speech.repass import RepassWorker
from .speech.router import DETAIL as SPEECH_DETAIL, Busy as SpeechBusy, SpeechService, Unavailable
from .webauth import WebAuth
from .workqueue import LIVE, Busy, WorkQueue

log = logging.getLogger("aac.server")

LINK_AUTH_HEADER = "x-aac-link-auth"
LINK_DEVICE_HEADER = "x-aac-device"
# 转给模型服务的路径(OpenAI 兼容接口里这几样);别的路径一律不转
MODEL_PATHS = ("/v1/chat/completions", "/v1/completions", "/v1/models", "/v1/embeddings")
MODEL_REQUEST_HEADERS = {"content-type", "accept"}
MODEL_RESPONSE_HEADERS = {"content-type"}
MODEL_TIMEOUT_S = 330                      # 转给模型服务的总时限:不小于手机上最长的一次调用(打字难档 300 秒)再加 30 秒
MAX_MODEL_BODY = 2 * 1024 * 1024
MAX_SYNC_JSON = 4 * 1024 * 1024           # 一批记录(手机一批不到 1 MB;直连那条路本身限 2 MB)
MAX_AUDIO_CHUNK = 2 * 1024 * 1024
PRUNE_EVERY_S = 10                         # 多久看一次名单(主人 people remove 以后关掉那个人的归档)
MAX_TRANSCRIBE_S = 240                     # 一段转写最长几秒(节点一个作业最多 8 MiB ≈ 262 秒)
MAX_TRANSCRIBE_BYTES = MAX_TRANSCRIBE_S * 32000 + 64 * 1024
LANG_RE = re.compile(r"^[A-Za-z-]{1,16}$")
SYNC_BATCH = 200                          # 一批最多几条


class _Unauthorized(Exception):
    """鉴权失败 → 由 exception handler 统一成 401 JSON。"""


class _TicketOnly(Exception):
    """申请门票想走 /v1/pair/… 以外的口 → 403。"""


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


# 一次提问里一轮模型调用、整个提问最多等多久:按路(网页 / 手机设备来问)和档(普通 / 难)定,在 replylimits.py 的表里
# (网页普通档一轮 300 秒、难档 480 秒;以前不分档,一律 180 秒)。

def create_app(cfg: Config, force_pair_window: bool = False, pair_person: str | None = None,
               registry: Registry | None = None) -> FastAPI:
    registry = registry or Registry(cfg.data_dir, computer_name=cfg.name)
    link_auth = load_or_create_link_auth(cfg.data_dir)
    pairing = PairingStore(pin_override=cfg.pin)
    speech = SpeechService(cfg.data_dir, cfg.speech, cfg.speech_test)
    advertiser = Advertiser(cfg.name, cfg.port, "speech" if cfg.speech else "none", cfg.instance_id)
    queue = WorkQueue()
    archives = Archives(cfg.data_dir)
    model_upstream = (os.environ.get("AAC_COMPANION_MODEL_UPSTREAM") or "").strip().rstrip("/") or None
    model_key = (os.environ.get("AAC_COMPANION_MODEL_KEY") or "").strip() or None
    http: dict[str, aiohttp.ClientSession] = {}
    notes_worker = NotesWorker(archives, registry, queue, model_upstream, model_key)
    # 电脑的归档重转(S5;speech/repass.py):语音开着才起;没开、没选引擎时它自己闲着
    repass = RepassWorker(archives, registry, queue, speech, cfg.data_dir, notes_kick=notes_worker.kick)
    ask_sessions = AskSessions()
    webauth = WebAuth(cfg.data_dir)
    phone_pairs = pp.PairBook()

    def _drop_audio(pid: str) -> None:
        """网页那边缓存着的这个人的录音(解密了的,web.AudioCache)马上扔掉:忘掉、抹掉、人没了以后不能还留在内存里。
        网页没开(没有缓存)就什么都不做。"""
        cache = getattr(app.state, "audio_cache", None)
        if cache is not None:
            cache.drop(pid)

    # 前门重启前开的门票:申请簿在内存里,已经没了,门票跟着作废
    for d in list(registry.devices.values()):
        if d.kind == KIND_TICKET and d.revoked is None:
            registry.revoke_device(d.id)

    def make_code(key: str, ticket: bool = False) -> str:
        """给一把设备钥匙做设备码(网页上加手机用)。碰头点等设置从 link.env 来(前门的服务也读它)。"""
        from .link import linkcode
        from .link.service import load_settings
        ls = load_settings(cfg.data_dir)
        return linkcode.make_device_code(ls.mailbox, key, ls.stun_public, ls.invite, ls.stun_own,
                                         cfg.instance_id, cfg.name, pair_ticket=ticket)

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
        log.info(" 成员 %d 个,有效设备 %d 台", len(registry.people), sum(1 for d in registry.devices.values() if d.active))
        if cfg.speech:
            log.info(" 语音:开,节点 %d 个(%s)", speech.nodes_count(),
                     "aac speech status 看详情" if speech.nodes_count() else "还没登记:aac speech nodes add-local")
        else:
            log.info(" 语音:关(AAC_COMPANION_SPEECH=0),转写一律回 503")
        for k in cfg.deprecated:
            log.warning(" %s 已作废(转写交给语音服务,见 docs/speech-service-design.md 9.7),这一项不再起作用", k)
        if cfg.speech_test:
            log.warning(" AAC_COMPANION_SPEECH_TEST=1:许用语音服务的占位引擎 —— 只给测试,常驻服务不许这样开")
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
        await speech.start()
        if cfg.speech:
            await repass.start()
        # 老版本电脑的占位引擎回的字被手机交了回来:每份归档升级后第一次打开时清掉一次(archive.py,9.1)
        try:
            for pid, n in await asyncio.to_thread(_open_existing_archives):
                if n:
                    log.info("清占位字:成员 %s 清了 %d 句", pid[:8], n)
        except Exception as e:  # noqa: BLE001
            log.warning("打开归档清占位字出错:%s", type(e).__name__)

        async def prune_loop():
            while True:
                await asyncio.sleep(PRUNE_EVERY_S)
                try:
                    registry.refresh()
                    for pid in [p for p in list(archives._open) if p not in registry.people]:
                        await repass.drop_person(pid)       # 先停重转,再关归档(C5)
                    for pid in await asyncio.to_thread(archives.prune, set(registry.people)):
                        ask_sessions.drop(pid)
                        _drop_audio(pid)
                        webauth.forget_person(pid)
                        log.info("名单上没有了的成员:关掉了 ta 的归档(编号 %s)", pid[:8])
                except Exception as e:  # noqa: BLE001
                    log.warning("看名单出错:%s", type(e).__name__)

        pruner = asyncio.create_task(prune_loop())
        try:
            yield
        finally:
            pruner.cancel()
            await repass.stop()                     # 先停重转(它用归档、排队和节点),再关别的
            await speech.stop()
            await notes_worker.stop()
            if announce:
                await advertiser.stop()
            await queue.close()
            archives.close()
            if "s" in http:
                await http["s"].close()

    def _open_existing_archives() -> list[tuple[str, int]]:
        """打开名单上每个有归档的成员的归档(打开时做一次性的清理),返回这一次清了几句。"""
        out = []
        for pid in list(registry.people):
            if archives.exists(pid):
                a = archives.get(pid)
                out.append((pid, a.stub_cleaned_now))
        return out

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
        if found[0].kind == KIND_TICKET:
            if not request.url.path.startswith("/v1/pair/"):
                raise _TicketOnly()                       # 门票只能申请,别的一律不认
            return found
        try:
            if found[0].claim_by is not None:
                registry.mark_claimed(found[0].id)        # 设备码第一次被用上:不再到时作废
                log.info("设备第一次连上来了:%s(%s)", found[0].name, found[0].id[:8])
                for t in phone_pairs.tickets_for_device(found[0].id):
                    registry.revoke_device(t)             # 网页上批准的那部手机连上来了:门票不再要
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
            "engine": speech.summary()["engine"],
            "ready": speech.summary()["ready"],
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

    async def _read_wav(request: Request) -> bytes | None:
        """读请求体,最多 MAX_TRANSCRIBE_BYTES;超了返回 None(→ 413)。"""
        try:
            if int(request.headers.get("content-length") or 0) > MAX_TRANSCRIBE_BYTES:
                return None
        except ValueError:
            pass
        buf = bytearray()
        async for chunk in request.stream():
            buf += chunk
            if len(buf) > MAX_TRANSCRIBE_BYTES:
                return None
        return bytes(buf)

    async def _transcribe(request: Request, who: tuple[Device, Person], lang: str, path: str):
        """转写一段(9.7):入口按人头把关,读 WAV,交给语音服务。**不进排队**(queue.run),不占那个工作线程。
        返回 (Transcript, 时长毫秒) 或者一个错误应答。日志只有字节数、秒数、引擎名、用时、字数、错误代码。"""
        lang = lang if LANG_RE.fullmatch(lang or "") else "auto"
        t0 = time.monotonic()
        nbytes = 0
        try:
            with speech.admit(who[1].id):
                wav = await _read_wav(request)
                if wav is None:
                    log.info("%s  太大 → 413", path)
                    return _err(413, "too_large", f"audio longer than {MAX_TRANSCRIBE_S} s")
                nbytes = len(wav)
                pcm, duration_ms = read_pcm16(wav)
                if duration_ms > MAX_TRANSCRIBE_S * 1000:
                    log.info("%s  %d bytes %.1fs → 413", path, nbytes, duration_ms / 1000)
                    return _err(413, "too_large", f"audio longer than {MAX_TRANSCRIBE_S} s")
                t = await speech.transcribe(who[1].id, pcm, duration_ms, lang)
        except SpeechBusy as b:
            log.info("%s  %d bytes → 429 busy", path, nbytes)
            return _err(429, "busy", "the computer is busy", headers={"Retry-After": str(b.retry_after)})
        except Unavailable as u:
            log.info("%s  %d bytes → 503 %s", path, nbytes, u.reason)
            return JSONResponse(status_code=503, content={"error": "engine_unavailable", "reason": u.reason,
                                                          "detail": SPEECH_DETAIL.get(u.reason, "")})
        ms = int((time.monotonic() - t0) * 1000)
        log.info("%s  %d bytes %.1fs → %s %dms len=%d", path, nbytes, duration_ms / 1000, t.engine, ms, len(t.text))
        return t, duration_ms

    @app.post("/v1/transcribe")
    async def transcribe(request: Request, lang: str = "auto", priority: str | None = None,
                         who: tuple[Device, Person] = Depends(caller)):
        # priority 照收(老版本手机会带),不再改变先后:一个等着应答的请求本来就是有人在等(都按 live 交给节点)
        r = await _transcribe(request, who, lang, "/v1/transcribe")
        if not isinstance(r, tuple):
            return r
        t, duration_ms = r
        return {"text": t.text, "lang": t.lang, "duration_ms": duration_ms, "engine": t.engine, "engineKey": t.engine_key}

    @app.post("/v1/transcribe-translate")
    async def transcribe_translate(request: Request, lang: str = "auto", target: str | None = None,
                                   priority: str | None = None, who: tuple[Device, Person] = Depends(caller)):
        r = await _transcribe(request, who, lang, "/v1/transcribe-translate")
        if not isinstance(r, tuple):
            return r
        t, _duration_ms = r
        # 电脑还没有翻译引擎 → translated=null,手机端再走文本翻译(同 DashScope 档语义)
        return {"original": t.text, "translated": None, "lang": t.lang, "engine": t.engine, "engineKey": t.engine_key}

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

    def _no_archive():
        return _err(409, "no_archive", "this computer keeps no archive for you; say hello first")

    def _span_id(sp: dict) -> str:
        try:
            return _archive_id(sp.get("id"))
        except ArchiveError:
            raise ArchiveError("spans: bad id")

    @app.post("/v1/sync/hello")
    async def sync_hello(request: Request, who: tuple[Device, Person] = Depends(caller)):
        device, person = who
        body = await request.body()
        settings = {}
        if body.strip():
            obj = await _json(request)
            settings = obj.get("settings") if isinstance(obj.get("settings"), dict) else {}
        # HH-12:手机说"只处理不留"时不替这个人建归档;已经有的原样留着(换档只管以后)。没说的(老版本 App)按整份归档
        level = settings.get("archive") if settings.get("archive") in LEVELS else "full"
        kept = level == "full" or archives.exists(person.id)
        stats = None
        if kept:
            archive = archives.get(person.id)
            if settings:
                await asyncio.to_thread(archive.set_settings, {**settings, "archive": level})   # HH-6:这个人的选择跟着人走
            stats = await asyncio.to_thread(archive.stats)
        return {"archive": 1, "computer": cfg.name, "id": cfg.instance_id, "person": person.name,
                "device_id": device.id, "max_chunk": 1024 * 1024, "batch": SYNC_BATCH, "stats": stats,
                "level": level, "kept": kept,
                "members": len(registry.people),
                # NOTE-12:电脑替这个人写笔记时,手机只给电脑还没有的那段时间写临时稿
                "notes": {"pc": await asyncio.to_thread(notes_worker.writes_for, person.id)},
                "model": {"remote": notes_worker.remote}}

    @app.post("/v1/archive/erase")
    async def archive_erase(request: Request, who: tuple[Device, Person] = Depends(caller)):
        """HH-12「抹掉我在家里电脑上的归档」:只抹钥匙认出的这个人的;要带 confirm,防误调。做完就答,不排队等以后。"""
        obj = await _json(request)
        if obj.get("confirm") != "erase-my-archive":
            return _err(400, "confirm", "missing confirmation")
        await repass.drop_person(who[1].id)          # 先停这个人的重转(节点上的作业也取消),再抹(C5)
        try:
            stats = await asyncio.to_thread(archives.erase, who[1].id)
        finally:
            repass.unblock(who[1].id)
        ask_sessions.drop(who[1].id)
        _drop_audio(who[1].id)
        if stats is None:
            log.info("抹掉归档:「%s」在这台电脑上没有归档(%s)", who[1].name, who[0].name)
            return {"erased": False, "existed": False}
        log.info("抹掉归档:「%s」的归档已抹掉:采集 %d 条、转写 %d 句、笔记 %d 条、音频 %d 段(%s)",
                 who[1].name, stats["captures"], stats["segments"], stats["notes"], stats["audio"], who[0].name)
        return {"erased": True, "existed": True, "stats": stats}

    @app.post("/v1/sync/forget")
    async def sync_forget(request: Request, who: tuple[Device, Person] = Depends(caller)):
        spans = _list(await _json(request), "spans")
        if not archives.exists(who[1].id):
            # 这台电脑没有这个人的归档(只处理不留,或者抹掉了):没有要删的,记号算照办了
            return {"applied": [_span_id(sp) for sp in spans]}
        done = await asyncio.to_thread(archives.get(who[1].id).forget, spans)
        ask_sessions.drop(who[1].id)
        _drop_audio(who[1].id)
        log.info("同步:忘掉 %d 段(%s)", len(done), who[0].name)
        notes_worker.kick()
        return {"applied": done}

    @app.post("/v1/sync/captures")
    async def sync_captures(request: Request, who: tuple[Device, Person] = Depends(caller)):
        caps = _list(await _json(request), "captures")
        if not archives.exists(who[1].id):
            return _no_archive()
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
        if not archives.exists(who[1].id):
            return _no_archive()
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
        turns = _list(obj, "assistantTurns")
        if not isinstance(links, list) or len(links) > 20 * SYNC_BATCH:
            raise ArchiveError("links")
        if not archives.exists(who[1].id):
            return _no_archive()
        r = await asyncio.to_thread(archives.get(who[1].id).put_records, notes, pages, links, turns)
        log.info("同步:笔记 %d 条、页面 %d 页、AAC 的话 %d 条(%s)", len(notes), len(pages), len(turns), who[0].name)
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

    # ---- 电脑自己回答(QA-9、HH-15;ask.py)----

    async def run_ask(person: Person, question: str, conv: str, tz: str | None, path: str = rl.PATH_TYPED) -> tuple[int, dict]:
        """问一次:返回 (HTTP 状态, 内容)。网页(web.py)也用它,带 path=PATH_WEB;手机设备来问是 PATH_TYPED(网页的一半)。"""
        if not archives.exists(person.id):
            return 409, {"error": "no_archive", "detail": "nothing kept on this computer"}
        if model_upstream is None:
            return 503, {"error": "no_model", "detail": "no model configured on this computer"}
        archive = archives.get(person.id)
        settings = await asyncio.to_thread(archive.settings)
        # QA-3a:提问用"允许云端模型回答"这个开关;老版本的手机没送它,退回写笔记的那个
        allowed = settings.get("askRemoteAllowed", settings.get("notesRemoteAllowed"))
        if notes_worker.remote and not allowed:
            return 503, {"error": "no_model_allowed", "detail": "this person does not allow a remote model"}
        if not tz:
            tz = await asyncio.to_thread(archive.latest_tz)
        try:
            ZoneInfo(tz or "")
        except Exception:  # noqa: BLE001
            tz = "Asia/Shanghai"
        model = await asyncio.to_thread(notes_worker._model_name)
        if model is None:
            return 503, {"error": "no_model", "detail": "the model service lists no model"}
        session = ask_sessions.get(person.id, conv)
        if session.busy:
            return 409, {"error": "busy_conversation", "detail": "this conversation is still answering"}
        loop = asyncio.get_running_loop()
        started = time.monotonic()
        engine: list[AskEngine] = []

        def call(system: str, user: str) -> str:
            # 这一轮的档(AskEngine 每轮之前算好的);整个提问的时限照这次提问里出现过的最高一档
            hard = engine[0].hard
            lim = notes_worker.ask_limits[(path, rl.tier(hard))]
            total = notes_worker.ask_limits[(path, rl.tier(engine[0].hard_seen))].question_s
            left = started + total - time.monotonic()
            if left < 1:
                raise ModelError("这次提问的时间用完了")
            # 一轮最多等这么久,含在电脑的队列里排队;请求本身也不超过这个时刻
            deadline = time.monotonic() + min(lim.call_s, left)
            fut = asyncio.run_coroutine_threadsafe(
                queue.run(person.id, LIVE, lambda: notes_worker.ask_call(model, system, user, path, hard, deadline).text), loop)
            try:
                return fut.result(timeout=max(1.0, deadline - time.monotonic()) + 5)
            except Busy:
                raise ModelError("电脑正忙")
            except TimeoutError:
                raise ModelError("模型太久没回")

        engine.append(AskEngine(archive, tz, call))
        session.busy = True
        try:
            r = await asyncio.to_thread(engine[0].ask, session, question)
        finally:
            session.busy = False
        return 200, {**r, "conversation": conv, "model": f"pc/{model}", "version": ASK_VERSION}

    app.state.run_ask = run_ask
    app.state.webauth = webauth
    app.state.computer_name = cfg.name

    # ---- 网页访问的凭据:本人在手机上设(HH-16;webauth.py)。只收手机,不收浏览器 ----

    def _phone(who) -> bool:
        return who[0].kind == "phone"

    async def _web_status(person: Person) -> dict:
        # 带上网页登录要填的名字(就是这台电脑上的成员名),手机上照着显示
        from .web import page_addresses
        port = int(os.environ.get("AAC_COMPANION_WEB_PORT") or 8770)
        return {**await asyncio.to_thread(webauth.status, person.id), "person": person.name, "addresses": page_addresses(port)}

    @app.post("/v1/web/status")
    async def web_status(who: tuple[Device, Person] = Depends(caller)):
        return await _web_status(who[1])

    @app.post("/v1/web/set")
    async def web_set(request: Request, who: tuple[Device, Person] = Depends(caller)):
        """一次请求可以带几样:enabled、password{salt,kdf,verifier}、codes[散列]。"""
        if not _phone(who):
            return _err(403, "phone_only")
        o = await _json(request)
        pid = who[1].id
        try:
            if isinstance(o.get("password"), dict):
                pw = o["password"]
                await asyncio.to_thread(webauth.set_password, pid, str(pw.get("salt") or ""), dict(pw.get("kdf") or {}),
                                        str(pw.get("verifier") or ""))
            if isinstance(o.get("codes"), list):
                await asyncio.to_thread(webauth.set_codes, pid, [str(h) for h in o["codes"]])
            if isinstance(o.get("enabled"), bool):
                await asyncio.to_thread(webauth.set_enabled, pid, o["enabled"])
        except ValueError as e:
            return _err(400, "bad_request", str(e))
        log.info("网页访问:%s 改了%s", who[0].name, "、".join(k for k in ("password", "codes", "enabled") if k in o))
        return await _web_status(who[1])

    @app.post("/v1/web/totp/start")
    async def web_totp_start(who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        from .webauth import totp_uri
        secret = await asyncio.to_thread(webauth.totp_start, who[1].id)
        return {"secret": secret, "uri": totp_uri(secret, f"{who[1].name}@{cfg.name}")}

    @app.post("/v1/web/totp/confirm")
    async def web_totp_confirm(request: Request, who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        o = await _json(request)
        ok = await asyncio.to_thread(webauth.totp_confirm, who[1].id, str(o.get("code") or "")[:12])
        return {"ok": ok}

    @app.post("/v1/web/totp/remove")
    async def web_totp_remove(who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        await asyncio.to_thread(webauth.totp_remove, who[1].id)
        return {"ok": True}

    # 邮箱:先往这个地址发一个确认码,手机上填对了才算设好。主人没配发信账户时没有这一项。
    @app.post("/v1/web/email/start")
    async def web_email_start(request: Request, who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        from .mailer import MailError
        from .webauth import code_mail
        pid = who[1].id
        if not webauth.mailer.configured():
            return {"ok": False, "error": "no_mail"}
        if w := webauth.send_wait_s(pid):
            return {"ok": False, "error": "wait", "retryAfter": w}
        o = await _json(request)
        try:
            code = await asyncio.to_thread(webauth.email_start, pid, str(o.get("address") or "")[:254])
        except ValueError:
            return {"ok": False, "error": "bad_address"}
        webauth.note_sent(pid)
        subject, text = code_mail("confirm", code, cfg.name)
        try:
            await asyncio.to_thread(webauth.mailer.send, str(o.get("address")).strip(), subject, text)
        except MailError as e:
            log.warning("确认邮箱的信没发出去(%s):%s", pid[:8], e)
            return {"ok": False, "error": f"mail_{e}"}
        log.info("发了确认邮箱的信(%s)", pid[:8])
        return {"ok": True}

    @app.post("/v1/web/email/confirm")
    async def web_email_confirm(request: Request, who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        o = await _json(request)
        r = await asyncio.to_thread(webauth.email_confirm, who[1].id, str(o.get("code") or "")[:20])
        return {"ok": r == "ok", "result": r}

    @app.post("/v1/web/email/remove")
    async def web_email_remove(who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        await asyncio.to_thread(webauth.email_remove, who[1].id)
        return {"ok": True}

    # 通行密钥:只能在浏览器里加,但要手机先给一个加钥匙码(偷到口令的人加不了长久的钥匙);手机上能删
    @app.post("/v1/web/passkey/start")
    async def web_passkey_start(who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        code = await asyncio.to_thread(webauth.passkey_enrol_start, who[1].id)
        return {"ok": True, "code": code}

    @app.post("/v1/web/passkey/cancel")
    async def web_passkey_cancel(who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        await asyncio.to_thread(webauth.passkey_enrol_cancel, who[1].id)
        return {"ok": True}

    @app.post("/v1/web/passkey/remove")
    async def web_passkey_remove(request: Request, who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        o = await _json(request)
        return {"ok": await asyncio.to_thread(webauth.passkey_remove, who[1].id, str(o.get("id") or "")[:32])}

    @app.post("/v1/web/browsers/revoke")
    async def web_browser_revoke(request: Request, who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        o = await _json(request)
        return {"ok": await asyncio.to_thread(webauth.revoke_browser, who[1].id, str(o.get("id") or "")[:32])}

    @app.post("/v1/web/signout-all")
    async def web_signout_all(who: tuple[Device, Person] = Depends(caller)):
        if not _phone(who):
            return _err(403, "phone_only")
        await asyncio.to_thread(webauth.signout_all, who[1].id, "phone")
        return {"ok": True}
    app.state.ask_sessions = ask_sessions

    @app.post("/v1/ask")
    async def ask_ep(request: Request, who: tuple[Device, Person] = Depends(caller)):
        obj = await _json(request)
        question = str(obj.get("question") or "").strip()[:1000]
        if not question:
            return _err(400, "bad_request", "question is empty")
        conv = str(obj.get("conversation") or "") or uuid.uuid4().hex
        if not re.fullmatch(r"[A-Za-z0-9-]{1,64}", conv):
            return _err(400, "bad_request", "bad conversation id")
        tz = obj.get("tz") if isinstance(obj.get("tz"), str) else None
        status, body = await run_ask(who[1], question, conv, tz)
        if status != 200:
            return _err(status, body["error"], body.get("detail"))
        return body

    @app.exception_handler(ArchiveError)
    async def _archive_err(_request: Request, exc: ArchiveError):
        return _err(400, "bad_request", str(exc))

    @app.exception_handler(KeyError)
    async def _missing_field(_request: Request, exc: KeyError):
        return _err(400, "bad_request", f"missing field {exc}")

    # ---- 网页上加手机:新手机拿门票来申请(13.5 方式二)----
    def _ticket(who: tuple[Device, Person]) -> Device:
        if who[0].kind != KIND_TICKET:
            raise _TicketOnly()
        return who[0]

    @app.post("/v1/pair/commit")
    async def pair_commit(request: Request, who: tuple[Device, Person] = Depends(caller)):
        t = _ticket(who)
        o = await _json(request)
        try:
            r = phone_pairs.commit(t.id, str(o.get("name") or "手机").strip() or "手机", str(o.get("model") or "").strip(),
                                   pp.unb64(str(o.get("commit") or "")[:64]))
        except ValueError as e:
            return _err(409 if str(e) == "ticket_closed" else 400, str(e))
        except Exception:  # noqa: BLE001  base64 不对
            return _err(400, "bad_commit")
        log.info("有手机拿门票来申请(%s)", who[1].id[:8])
        return {"requestId": r.id, "nc": pp.b64(r.n_c)}

    @app.post("/v1/pair/reveal")
    async def pair_reveal(request: Request, who: tuple[Device, Person] = Depends(caller)):
        t = _ticket(who)
        o = await _json(request)
        try:
            r = phone_pairs.reveal(t.id, str(o.get("requestId") or "")[:40], pp.unb64(str(o.get("pub") or "")[:64]),
                                   pp.unb64(str(o.get("np") or "")[:40]))
        except ValueError as e:
            return _err(400, str(e))
        except Exception:  # noqa: BLE001
            return _err(400, "bad_reveal")
        return {"number": r.number, "computer": cfg.name, "person": who[1].name}

    @app.post("/v1/pair/result")
    async def pair_result(request: Request, who: tuple[Device, Person] = Depends(caller)):
        t = _ticket(who)
        o = await _json(request)
        r = phone_pairs.result(t.id, str(o.get("requestId") or "")[:40])
        if r is None:
            return {"state": "expired"}
        if r.state == "approved":
            return {"state": "approved", "sealed": r.sealed}
        return {"state": "waiting" if r.state == "ready" else r.state}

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

    @app.exception_handler(_TicketOnly)
    async def _ticket_handler(_request: Request, _exc: _TicketOnly):
        return _err(403, "pair_ticket_only", "this code can only ask to add a phone; approve it on the web page")


    app.state.registry = registry
    app.state.queue = queue
    app.state.speech = speech
    app.state.pairing = pairing
    app.state.phone_pairs = phone_pairs
    app.state.make_code = make_code
    app.state.archives = archives
    app.state.notes = notes_worker
    app.state.repass = repass
    return app
