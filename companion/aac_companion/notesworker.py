"""前门里替每个成员写笔记的后台任务(NOTE-11;notewriter.py 是规则,这里是接线)。

- **什么时候**:手机交来转写、笔记或者忘掉的时间段之后约 1 分钟(等这一批交完),另外每 15 分钟看一遍
  (最后一段要静了 5 分钟才写,当天的摘要最多 3 小时重写一次,这些要靠定时再来看)。
- **看哪几天**:归档里记着的"有新东西的那几天"(dirty_days),新的在前;一天看完、什么都跟上了才划掉。
- **问模型**:本机的模型服务(AAC_COMPANION_MODEL_UPSTREAM),每次调用经排队的"写笔记"那一档(HH-5),
  有人在等的提问和刚录的转写排在前面。模型名用 AAC_COMPANION_NOTES_MODEL,没设就用模型服务列出的第一个。
- **这个人允不允许**(NOTE-13 / HH-6):手机在 hello 里带来"允不允许远程模型写笔记"。电脑上的模型默认算本人自己的模型
  (自己机器上、自己网络里的),不受这个开关限制;模型其实是外面的服务时设 AAC_COMPANION_MODEL_REMOTE=1,
  那就只给允许了的人写。
- **会思考的模型**(如 vLLM 上的 ornith-35b:思考过程在 message.reasoning,答复在 message.content):不加限制时它常把
  max_tokens 全花在思考上,答复是空的、finish_reason 是 length。所以写笔记和日摘要的请求
  max_tokens 默认 8192(AAC_COMPANION_NOTES_MAX_TOKENS),并带 "thinking_token_budget"(默认 3000,
  AAC_COMPANION_NOTES_THINKING_BUDGET;0 / off = 不带这个字段)。还是用完了 token 时,笔记写手关掉思考
  ("chat_template_kwargs": {"enable_thinking": false})再问那一段一次(notewriter.py)。
- **模型服务不认这些字段**(回 400 / 422):去掉再问一次;去掉之后问成了,就记住(这个进程活着的时候、对这个模型服务)
  以后不再带。没问成就不记(400 也可能是别的原因,比如提示太长)。
- **模型服务收下了却不理**(vLLM 对不认识的字段就是这样,回 200):也看得出来、也记住 ——
  带了思考上限,答复却是空的、用完了 token、生成的比上限多出一截 → 上限不起作用,以后不带,第一次问照以前用 4096;
  关了思考重问,答复里却还有思考、或者还是空着用完了 token → 开关不起作用,以后用完了 token 不再重问。
  这样不理这些字段的模型服务最多白花一两次大请求,不会每段都多问一次、把排队的工作线程占两倍久。
- 日志只有数量、用时和原因;没有转写、笔记的内容。每次调用一行:哪一路、max_tokens、思考上限、结束原因、
  提示 / 生成 / 思考的 token 数、用时、答复和思考的字数、是不是关了思考重问的。
- **电脑自己回答**(server.py 的 /v1/ask;ask_call):也用这一套(2026-12-13 起)。max_tokens、思考上限、等多久按
  replylimits.py 的表:网页来问是"网页"那一路,手机设备来问是"打字"那一路(网页的一半);问题分普通 / 难两档,
  每次调用还按模型的上下文长度收一下。答复空着就用完了 token:关掉思考、同样的 max_tokens 再问一次(只一次;
  不收开关的服务不去掉开关再问,那样只是把同一个问题再问一遍)。思考上限不起作用时 max_tokens 收到"上限 + 4096"。
  模型服务收不收、理不理这些字段,写笔记和提问记在一起(同一个模型服务)。
- **上下文长度**(收一收要用):从 /v1/models 的 max_model_len 读。设了 AAC_COMPANION_NOTES_MODEL 也去读(找同名的那个),
  没读到的话 10 分钟后再试。模型服务因为放不下回 400、报错里说了上下文长度时,也记下来,提问按它收一收再问一次。
"""
from __future__ import annotations

import asyncio
import json
import logging
import math
import os
import threading
import time
import urllib.error
import urllib.request

from . import replylimits as rl
from .notewriter import ModelError, NoteWriter, Reply
from .workqueue import NOTES, Busy

log = logging.getLogger("aac.notes")

KICK_DELAY_S = 60
ROUND_S = 15 * 60
SECTIONS_PER_ROUND = 20          # 一个人一轮最多问几段(多的下一轮接着写)
CALL_TIMEOUT_S = 300             # 一次调用最少等这么久(下面按 max_tokens 往上加)
# 实测(2026-12-13,jet 的 vLLM 上的 ornith-35b,编的 520 行、1.5 万 token 的段):一个请求单独跑时每秒生成约 165 个 token,
# 带思考上限 3000 一次 20 秒;几个长请求同时跑时慢到每秒 30~60 个。按每秒 30 个算,8192 个 token 要 273 秒,
# 加上读提示的时间,默认还是约 5 分钟。把 max_tokens 调大了,等的时间跟着加长。
SLOW_TOKENS_PER_S = 30
NOTES_MAX_TOKENS = 8192
NOTES_THINKING_BUDGET = 3000
FALLBACK_MAX_TOKENS = 4096       # 写笔记:思考上限不起作用时第一次问用这么多(同以前)。提问的上限在 replylimits.py
MIN_RETRY_S = 10                 # 提问:剩下的时间不到这么多秒就不再关了思考重问
BUDGET_SLACK = 512               # 答复空着、生成的比思考上限多出这么多还多:上限没起作用(起作用时思考到上限就收尾作答)
MODELS_RETRY_S = 600             # 设了模型名、/v1/models 里没读到上下文长度时,隔这么久再去读
ERROR_PEEK_BYTES = 16_384        # 模型服务回 400 时最多看这么多字节(只为找里面的上下文长度)

BUDGET_FIELD = "thinking_token_budget"            # vLLM 认的:思考最多花这么多 token,到了就收尾作答
SWITCH_FIELD = "chat_template_kwargs"             # vLLM / Qwen 一类认的:{"enable_thinking": false} 关掉思考
REJECTED_CODES = (400, 422)                       # 模型服务不收请求里的某个字段时常回的码(vLLM 400,用 pydantic 严格校验的 422)


def _env_int(name: str, default: int | None, lo: int, hi: int, off_ok: bool = False) -> int | None:
    """读一个整数设置:没设用默认;off_ok 时 0 / off / no / false / none 表示不要(None);写错了用默认并记一行。"""
    raw = (os.environ.get(name) or "").strip().lower()
    if not raw:
        return default
    if off_ok and raw in ("0", "off", "no", "false", "none"):
        return None
    try:
        v = int(raw)
    except ValueError:
        v = None
    if v is None or not lo <= v <= hi:
        log.warning("写笔记:%s 不是 %d 到 %d 之间的整数,用默认值 %s", name, lo, hi, default)
        return default
    return v


class _Rejected(Exception):
    """模型服务回了 REJECTED_CODES 里的码。context_limit:回 400 时报错里说的上下文长度(只取这个数),没有为 None。"""

    def __init__(self, code: int, context_limit: int | None = None):
        super().__init__(code)
        self.code = code
        self.context_limit = context_limit


class _TooLong(ModelError):
    """模型服务回 400 说放不下(提示 + max_tokens 超过了上下文长度)。不是字段的事,别去掉字段再问。"""

    def __init__(self, limit: int):
        super().__init__("模型服务回 400(放不下)")
        self.limit = limit


class NotesWorker:
    def __init__(self, archives, registry, queue, upstream: str | None, key: str | None = None):
        self.archives = archives
        self.registry = registry
        self.queue = queue
        self.upstream = upstream
        self.key = key
        self.model = (os.environ.get("AAC_COMPANION_NOTES_MODEL") or "").strip() or None
        self.remote = (os.environ.get("AAC_COMPANION_MODEL_REMOTE") or "").strip() in ("1", "true", "yes")
        self.enabled = upstream is not None and (os.environ.get("AAC_COMPANION_NOTES") or "1").strip() not in ("0", "false", "no")
        self.max_tokens = _env_int("AAC_COMPANION_NOTES_MAX_TOKENS", NOTES_MAX_TOKENS, 256, 262_144)
        self.thinking_budget = _env_int("AAC_COMPANION_NOTES_THINKING_BUDGET", NOTES_THINKING_BUDGET, 1, 262_144, off_ok=True)
        self.call_timeout_s = _timeout_for(self.max_tokens)
        # 提问(/v1/ask)的上限:网页那两档可以用 AAC_COMPANION_ASK_* 改,打字那一路是网页的一半
        self.ask_limits = rl.pc_table()
        # 模型的上下文长度:列模型时读到的(vLLM 的 /v1/models 带 max_model_len);没读到用 131072
        self.max_model_len: int | None = None
        self._models_tried_at: float | None = None
        # 这个模型服务不收(回 400 / 422)或者不理的字段(一个 NotesWorker 只对一个模型服务;进程活着就记着)
        self._unsupported: set[str] = set()
        self._lock = threading.Lock()
        self._wake: asyncio.Event | None = None
        self._task: asyncio.Task | None = None
        self._kicked_at: float | None = None

    # ---- 对外 ----

    def writes_for(self, person_id: str) -> bool:
        """电脑替这个人写不写笔记(手机据此决定自己还写不写,NOTE-12)。"""
        if not self.enabled or not self.archives.exists(person_id):
            return False
        settings = self.archives.get(person_id).settings()
        if settings.get("archive") == "processing":      # 只处理不留(HH-12):电脑不再积累,手机自己写
            return False
        return not self.remote or bool(settings.get("notesRemoteAllowed"))

    def kick(self):
        """有新东西进来了:约一分钟后看一遍(这一批交完再写,不一条一条追)。"""
        if not self.enabled:
            return
        if self._kicked_at is None:
            self._kicked_at = time.monotonic()
        if self._wake is not None:
            self._wake.set()

    async def start(self):
        if not self.enabled or self._task is not None:
            return
        self._wake = asyncio.Event()
        self._task = asyncio.create_task(self._loop())
        log.info("写笔记:开着(模型 %s,%s;max_tokens %d,思考上限 %s,一次最多等 %d 秒)", self.model or "用模型服务列出的第一个",
                 "外面的服务:只给允许远程模型的人写" if self.remote else "本人自己的模型",
                 self.max_tokens, self.thinking_budget if self.thinking_budget is not None else "不带", self.call_timeout_s)
        if self.thinking_budget is not None and self.thinking_budget >= self.max_tokens:
            log.warning("写笔记:思考上限(%d)不小于 max_tokens(%d),答复可能没有位置", self.thinking_budget, self.max_tokens)

    async def stop(self):
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except (asyncio.CancelledError, Exception):
                pass
            self._task = None

    # ---- 循环 ----

    async def _loop(self):
        await asyncio.sleep(5)
        last_round = 0.0
        while True:
            now = time.monotonic()
            due_kick = self._kicked_at is not None and now - self._kicked_at >= KICK_DELAY_S
            if due_kick or now - last_round >= ROUND_S:
                self._kicked_at = None
                last_round = now
                try:
                    await self.round()
                except asyncio.CancelledError:
                    raise
                except Exception as e:  # noqa: BLE001
                    log.warning("写笔记这一轮出错:%s", type(e).__name__)
            wait = ROUND_S - (time.monotonic() - last_round)
            if self._kicked_at is not None:
                wait = min(wait, KICK_DELAY_S - (time.monotonic() - self._kicked_at))
            self._wake.clear()
            try:
                await asyncio.wait_for(self._wake.wait(), timeout=max(1.0, wait))
            except asyncio.TimeoutError:
                pass

    async def round(self):
        """每个有归档的成员各看一遍。"""
        for person in list(self.registry.people.values()):
            if not self.archives.exists(person.id) or not self.writes_for(person.id):
                continue
            await self.round_for(person.id, person.name)

    async def round_for(self, person_id: str, label: str = ""):
        archive = self.archives.get(person_id)
        days = await asyncio.to_thread(archive.dirty_days)
        if not days:
            return
        loop = asyncio.get_running_loop()
        model = await asyncio.to_thread(self._model_name)
        if model is None:
            log.info("写笔记:模型服务没有列出模型,这一轮不写")
            return

        def ask(system: str, user: str, thinking: bool = True) -> Reply | None:
            fut = asyncio.run_coroutine_threadsafe(
                self.queue.run(person_id, NOTES, lambda: self._note_call(model, system, user, thinking)), loop)
            try:
                # 一次排队里最多两个请求(回 400 / 422 时去掉字段再问);被拒的那个很快就回来
                return fut.result(timeout=self.call_timeout_s + 60)
            except Busy:
                raise ModelError("排队排满了")
            except TimeoutError:
                raise ModelError("模型太久没回")

        writer = NoteWriter(archive, ask)
        budget = SECTIONS_PER_ROUND
        for day, since in days:
            rep, plan = await asyncio.to_thread(writer.run_day, day, budget)
            if rep.calls:
                log.info("写笔记(%s)%s:写了 %d 条、不值得记 %d 段、没写成 %d 段(其中用完 token %d 段)、跳过 %d 段;"
                         "关了思考重问 %d 次;日摘要 %s;还剩 %d 段%s",
                         label, day, rep.written, rep.empty, rep.failed, rep.ran_out, rep.kept, rep.fallbacks, rep.digest,
                         rep.remaining, f";停下:{rep.stopped_by}" if rep.stopped_by else "")
            if rep.caught_up(plan):
                await asyncio.to_thread(archive.clear_dirty, day, since)
            budget -= rep.written + rep.empty + rep.failed
            if rep.stopped_by is not None or budget <= 0:
                break

    # ---- 模型服务 ----

    def _headers(self) -> dict:
        h = {"Content-Type": "application/json"}
        if self.key:
            h["Authorization"] = f"Bearer {self.key}"
        return h

    def _model_name(self) -> str | None:
        """用哪个模型:设了 AAC_COMPANION_NOTES_MODEL 用它,没设用模型服务列出的第一个。
        顺便读上下文长度(max_model_len);设了模型名时也读(找同名的那个),读不到不影响用这个名字。"""
        if self.model:
            if self.max_model_len is None and (self._models_tried_at is None
                                               or time.monotonic() - self._models_tried_at >= MODELS_RETRY_S):
                self._models_tried_at = time.monotonic()
                models = self._list_models() or []
                same = [m for m in models if m["id"] == self.model]
                mml = _count((same or models[:1] or [{}])[0].get("max_model_len"))
                if mml:
                    self.max_model_len = mml
            return self.model
        models = self._list_models()
        if not models:
            return None
        mml = _count(models[0].get("max_model_len"))
        if mml:
            self.max_model_len = mml
        return models[0]["id"]

    def _list_models(self) -> list[dict] | None:
        """GET /v1/models;没问成返回 None"""
        try:
            req = urllib.request.Request(self.upstream + "/v1/models", headers=self._headers())
            with urllib.request.urlopen(req, timeout=10) as r:
                data = json.loads(r.read())
            return [m for m in data.get("data") or [] if isinstance(m, dict) and isinstance(m.get("id"), str) and m["id"]]
        except Exception:  # noqa: BLE001
            return None

    def ask_call(self, model: str, system: str, user: str, path: str, hard: bool, deadline: float | None = None) -> Reply:
        """电脑自己回答(server.py 的 /v1/ask)问一次模型。在排队的工作线程里跑。

        path:replylimits 的 PATH_WEB(网页来问)或 PATH_TYPED(手机设备来问);hard:这一轮算不算难题。
        deadline:time.monotonic() 的时刻,到了就别再等(一次调用和整个提问的时限,server.py 算好的)。
        答复空着就用完了 token:关掉思考、同样的 max_tokens 再问一次;还是空着 → ModelError。"""
        lim = self.ask_limits[(path, rl.tier(hard))]
        what = f"{rl.PATH_NAMES.get(path, path)}·{'难' if hard else '普通'}"

        def plan(mml: int | None) -> tuple[int, int | None, bool]:
            mt, b = rl.clamp(lim.max_tokens, lim.thinking_budget, len(system) + len(user), mml)
            use = b is not None and not self._rejected(BUDGET_FIELD)
            if b is not None and not use:
                # 思考上限不起作用:别让一个思考个没完的请求占满整个 max_tokens,收到"上限 + 留给答复的";用完了就关了思考重问
                mt = min(mt, max(rl.MIN_MAX_TOKENS, b + rl.NO_BUDGET_ANSWER_ROOM))
            return mt, b, use

        max_tokens, budget, use_budget = plan(self.max_model_len)
        extra = {BUDGET_FIELD: budget} if use_budget else {}
        try:
            r = self._complete(model, system, user, max_tokens, extra, what, timeout=_wait_s(deadline, lim.call_s))
        except _TooLong as e:
            # 放不下(上下文长度没读到、按 131072 收的):按模型服务说的长度收一收再问一次;收不小了就算没问成
            again = plan(e.limit)
            if again[0] >= max_tokens:
                raise
            log.info("%s:模型服务说放不下(上下文 %d),max_tokens %d → %d 再问一次", what, e.limit, max_tokens, again[0])
            max_tokens, budget, use_budget = again
            extra = {BUDGET_FIELD: budget} if use_budget else {}
            r = self._complete(model, system, user, max_tokens, extra, what + "(收小了再问)", timeout=_wait_s(deadline, lim.call_s))
        if use_budget and not self._rejected(BUDGET_FIELD) and _ran_past(r, budget, max_tokens):
            self._ignored(BUDGET_FIELD, "思考比上限多出一截")
        if not (r.ran_out and _no_answer(r.text)):
            return r
        if self._rejected(SWITCH_FIELD):
            log.info("%s:答复空着就用完了 token,模型服务关不了思考,不再重问", what)
            raise ModelError("模型想得太久,没来得及回答")
        left = _wait_s(deadline, lim.call_s)
        if left < MIN_RETRY_S:
            raise ModelError("模型想得太久,没来得及回答")
        r = self._complete(model, system, user, max_tokens, {SWITCH_FIELD: {"enable_thinking": False}}, what + "(关了思考重问)",
                           timeout=left, retry_bare=False)
        if not self._rejected(SWITCH_FIELD) and (_shows_thinking(r.text, r.thought_chars) or (r.ran_out and _no_answer(r.text))):
            self._ignored(SWITCH_FIELD, "关了思考还在思考" if _shows_thinking(r.text, r.thought_chars) else "关了思考答复还是空着用完了 token")
        if r.ran_out and _no_answer(r.text):
            raise ModelError("模型想得太久,没来得及回答")
        return r

    def _note_call(self, model: str, system: str, user: str, thinking: bool = True) -> Reply | None:
        """在排队的工作线程里跑:写笔记 / 日摘要问一次模型。

        thinking=True:带思考上限(设了的话,并且模型服务没拒过这个字段)。
        thinking=False:关掉思考再问(笔记写手在答复用完了 token 时用);模型服务拒过这个开关就不问了,返回 None。"""
        if thinking:
            use_budget = self.thinking_budget is not None and not self._rejected(BUDGET_FIELD)
            extra = {BUDGET_FIELD: self.thinking_budget} if use_budget else {}
            # 设了思考上限、它却不起作用(模型服务不收或者不理):照以前用 4096,别让一个思考个没完的请求白占两倍久。
            # 自己设成不带上限的(off),照设的 max_tokens
            max_tokens = self.max_tokens if use_budget or self.thinking_budget is None else min(self.max_tokens, FALLBACK_MAX_TOKENS)
            r = self._complete(model, system, user, max_tokens, extra, "写笔记")
            if (use_budget and not self._rejected(BUDGET_FIELD) and r.ran_out and _no_answer(r.text)
                    and (r.completion_tokens if r.completion_tokens is not None else max_tokens) > self.thinking_budget + BUDGET_SLACK):
                self._ignored(BUDGET_FIELD, "答复空着就用完了 token,生成的比思考上限多")
            return r
        if self._rejected(SWITCH_FIELD):
            log.info("写笔记:模型服务关不了思考,不再重问")
            return None
        r = self._complete(model, system, user, self.max_tokens, {SWITCH_FIELD: {"enable_thinking": False}}, "写笔记(关了思考重问)")
        if not self._rejected(SWITCH_FIELD) and (_shows_thinking(r.text, r.thought_chars) or (r.ran_out and _no_answer(r.text))):
            self._ignored(SWITCH_FIELD, "关了思考还在思考" if _shows_thinking(r.text, r.thought_chars) else "关了思考答复还是空着用完了 token")
        return r

    def _rejected(self, name: str) -> bool:
        """这个字段模型服务不收或者不理(记住了的)"""
        with self._lock:
            return name in self._unsupported

    def _ignored(self, name: str, why: str):
        """模型服务收下了这个字段却不理(回 200):记住,以后不再带(到前门重启)。"""
        with self._lock:
            self._unsupported.add(name)
        log.info("写笔记:模型服务不理 %s(%s),以后不再带", name, why)

    def _complete(self, model: str, system: str, user: str, max_tokens: int, extra: dict, what: str,
                  timeout: float | None = None, retry_bare: bool = True) -> Reply:
        """问一次;回 400 / 422 而请求里带了额外字段时去掉再问一次,问成了就记住不再带。

        timeout:这次最多等几秒(不给就按 max_tokens 算,写笔记用的)。
        retry_bare=False:不去掉再问(提问关了思考重问时:同样的提示刚刚问成过,回 400 / 422 只能是这个开关的事,记住就是)。"""
        try:
            return self._post(model, system, user, max_tokens, extra, what, timeout)
        except _Rejected as e:
            if e.context_limit is not None:
                # 放不下:不是字段的事,别去掉字段再问;记下真的上下文长度(提问的 ask_call 按它收一收再问)
                self.max_model_len = e.context_limit
                raise _TooLong(e.context_limit)
            if not extra:
                raise ModelError(f"模型服务回 {e.code}")
            if not retry_bare:
                with self._lock:
                    self._unsupported.update(extra)
                log.info("%s:模型服务回 %d,以后不再带 %s", what, e.code, "、".join(sorted(extra)))
                raise ModelError(f"模型服务回 {e.code}")
            log.info("%s:模型服务回 %d,去掉 %s 再问一次", what, e.code, "、".join(sorted(extra)))
            try:
                r = self._post(model, system, user, max_tokens, {}, what, timeout)
            except _Rejected as e2:
                raise ModelError(f"模型服务回 {e2.code}")
            with self._lock:
                self._unsupported.update(extra)
            log.info("%s:以后不再带 %s(模型服务不收)", what, "、".join(sorted(extra)))
            return r

    def _post(self, model: str, system: str, user: str, max_tokens: int, extra: dict, what: str,
              timeout: float | None = None) -> Reply:
        body = json.dumps({"model": model, "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
                           "max_tokens": max_tokens, "temperature": 0.2, **extra}).encode()
        req = urllib.request.Request(self.upstream + "/v1/chat/completions", data=body, headers=self._headers(), method="POST")
        t0 = time.monotonic()
        try:
            # 等多久:写笔记按这次的 max_tokens 算;提问按思考上限定的(replylimits.py,由调用的一方给)
            with urllib.request.urlopen(req, timeout=timeout if timeout is not None else _timeout_for(max_tokens)) as r:
                data = json.loads(r.read())
        except urllib.error.HTTPError as e:
            if e.code in REJECTED_CODES:
                limit = None
                if e.code == 400:
                    try:
                        limit = rl.context_limit_in(e.read(ERROR_PEEK_BYTES).decode("utf-8", "replace"))
                    except Exception:  # noqa: BLE001
                        limit = None
                log.info("模型调用(%s):max_tokens %d;模型服务回 %d%s,%.1f 秒", what, max_tokens, e.code,
                         f"(说上下文是 {limit})" if limit else "", time.monotonic() - t0)
                raise _Rejected(e.code, limit)
            raise ModelError(f"模型服务回 {e.code}")
        except Exception as e:  # noqa: BLE001
            raise ModelError(f"模型服务连不上:{type(e).__name__}")
        try:
            choice = data["choices"][0]
            msg = choice["message"]
            text = msg["content"] or ""
        except (KeyError, IndexError, TypeError):
            raise ModelError("模型服务的应答格式不对")
        if not isinstance(text, str):
            raise ModelError("模型服务的应答格式不对")
        finish = choice.get("finish_reason") if isinstance(choice.get("finish_reason"), str) else None
        usage = data.get("usage") if isinstance(data.get("usage"), dict) else {}
        ptok, ctok = _count(usage.get("prompt_tokens")), _count(usage.get("completion_tokens"))
        details = usage.get("completion_tokens_details") if isinstance(usage.get("completion_tokens_details"), dict) else {}
        rtok = _count(details.get("reasoning_tokens"))
        thought = msg.get("reasoning") or msg.get("reasoning_content")
        thought_chars = len(thought) if isinstance(thought, str) else 0
        budget = "关了思考" if SWITCH_FIELD in extra else extra.get(BUDGET_FIELD, "不带")
        # 只有数字:哪一路、上限、结束原因、token 数、用时、字数
        log.info("模型调用(%s):max_tokens %d,思考上限 %s;结束原因 %s,提示 %s / 生成 %s token(思考 %s),%.1f 秒,答复 %d 字、思考 %d 字",
                 what, max_tokens, budget, finish or "无", ptok if ptok is not None else "?", ctok if ctok is not None else "?",
                 rtok if rtok is not None else "?", time.monotonic() - t0, len(text), thought_chars)
        return Reply(text, f"pc/{model}", finish, ctok, thought_chars, rtok)


def _count(v) -> int | None:
    return v if isinstance(v, int) and not isinstance(v, bool) and v >= 0 else None


def _timeout_for(max_tokens: int) -> int:
    """一次调用最多等多久:按每秒 SLOW_TOKENS_PER_S 个 token 再加 30 秒,不少于 CALL_TIMEOUT_S。"""
    return max(CALL_TIMEOUT_S, math.ceil(max_tokens / SLOW_TOKENS_PER_S) + 30)


def _wait_s(deadline: float | None, cap: float) -> float:
    """这次最多等几秒:不超过 cap,也不过 deadline(time.monotonic() 的时刻);时间已经到了 → ModelError。"""
    if deadline is None:
        return cap
    left = deadline - time.monotonic()
    if left < 1:
        raise ModelError("模型太久没回")
    return min(cap, left)


def _ran_past(r: Reply, budget: int, max_tokens: int) -> bool:
    """带了思考上限,思考却明显比上限多(上限不起作用)。

    模型服务报了思考的 token 数就看它;没报时:答复空着就用完了 token、生成的比上限多 BUDGET_SLACK 以上(写笔记的规则),
    或者生成的减去答复的字数(一个字最多算一个 token,往少里算思考)还比上限多 BUDGET_SLACK 以上。"""
    limit = budget + BUDGET_SLACK
    if r.reasoning_tokens is not None:
        return r.reasoning_tokens > limit
    ctok = r.completion_tokens
    if r.ran_out and _no_answer(r.text):
        return (ctok if ctok is not None else max_tokens) > limit
    return ctok is not None and ctok - len(r.text) > limit


def _think_part(text: str) -> str | None:
    """没有解析思考的模型服务把思考写在答复里(<think>……</think>):返回里面那段;不是这样开头的返回 None。"""
    t = text.lstrip()
    if not t.startswith("<think>"):
        return None
    return t[len("<think>"):].split("</think>", 1)[0]


def _no_answer(text: str) -> bool:
    """答复是空的(或者只有一段没写完的 <think>)"""
    inner = _think_part(text)
    return not text.strip() or (inner is not None and "</think>" not in text)


def _shows_thinking(text: str, thought_chars: int) -> bool:
    """答复带着思考(message.reasoning 里有字,或者答复以不空的 <think> 开头)"""
    inner = _think_part(text)
    return thought_chars > 0 or (inner is not None and inner.strip() != "")
