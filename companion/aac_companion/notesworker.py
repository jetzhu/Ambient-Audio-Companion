"""前门里替每个成员写笔记的后台任务(NOTE-11;notewriter.py 是规则,这里是接线)。

- **什么时候**:手机交来转写、笔记或者忘掉的时间段之后约 1 分钟(等这一批交完),另外每 15 分钟看一遍
  (最后一段要静了 5 分钟才写,当天的摘要最多 3 小时重写一次,这些要靠定时再来看)。
- **看哪几天**:归档里记着的"有新东西的那几天"(dirty_days),新的在前;一天看完、什么都跟上了才划掉。
- **问模型**:本机的模型服务(AAC_COMPANION_MODEL_UPSTREAM),每次调用经排队的"写笔记"那一档(HH-5),
  有人在等的提问和刚录的转写排在前面。模型名用 AAC_COMPANION_NOTES_MODEL,没设就用模型服务列出的第一个。
- **这个人允不允许**(NOTE-13 / HH-6):手机在 hello 里带来"允不允许远程模型写笔记"。电脑上的模型默认算本人自己的模型
  (自己机器上、自己网络里的),不受这个开关限制;模型其实是外面的服务时设 AAC_COMPANION_MODEL_REMOTE=1,
  那就只给允许了的人写。
- 日志只有数量、用时和原因;没有转写、笔记的内容。
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import time
import urllib.error
import urllib.request

from .notewriter import ModelError, NoteWriter
from .workqueue import NOTES, Busy

log = logging.getLogger("aac.notes")

KICK_DELAY_S = 60
ROUND_S = 15 * 60
SECTIONS_PER_ROUND = 20          # 一个人一轮最多问几段(多的下一轮接着写)
CALL_TIMEOUT_S = 300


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
        log.info("写笔记:开着(模型 %s,%s)", self.model or "用模型服务列出的第一个",
                 "外面的服务:只给允许远程模型的人写" if self.remote else "本人自己的模型")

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

        def ask(system: str, user: str) -> tuple[str, str]:
            fut = asyncio.run_coroutine_threadsafe(self.queue.run(person_id, NOTES, lambda: self._call(model, system, user)), loop)
            try:
                return fut.result(timeout=CALL_TIMEOUT_S + 60)
            except Busy:
                raise ModelError("排队排满了")

        writer = NoteWriter(archive, ask)
        budget = SECTIONS_PER_ROUND
        for day, since in days:
            rep, plan = await asyncio.to_thread(writer.run_day, day, budget)
            if rep.calls:
                log.info("写笔记(%s)%s:写了 %d 条、不值得记 %d 段、没写成 %d 段、跳过 %d 段;日摘要 %s;还剩 %d 段%s",
                         label, day, rep.written, rep.empty, rep.failed, rep.kept, rep.digest, rep.remaining,
                         f";停下:{rep.stopped_by}" if rep.stopped_by else "")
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
        if self.model:
            return self.model
        try:
            req = urllib.request.Request(self.upstream + "/v1/models", headers=self._headers())
            with urllib.request.urlopen(req, timeout=10) as r:
                data = json.loads(r.read())
            ids = [m.get("id") for m in data.get("data") or [] if m.get("id")]
            return ids[0] if ids else None
        except Exception:  # noqa: BLE001
            return None

    def _call(self, model: str, system: str, user: str) -> tuple[str, str]:
        """在排队的工作线程里跑:问一次模型,返回(正文, 谁答的)。"""
        body = json.dumps({"model": model, "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
                           "max_tokens": 4096, "temperature": 0.2}).encode()
        req = urllib.request.Request(self.upstream + "/v1/chat/completions", data=body, headers=self._headers(), method="POST")
        try:
            with urllib.request.urlopen(req, timeout=CALL_TIMEOUT_S) as r:
                data = json.loads(r.read())
        except urllib.error.HTTPError as e:
            raise ModelError(f"模型服务回 {e.code}")
        except Exception as e:  # noqa: BLE001
            raise ModelError(f"模型服务连不上:{type(e).__name__}")
        try:
            text = data["choices"][0]["message"]["content"] or ""
        except (KeyError, IndexError, TypeError):
            raise ModelError("模型服务的应答格式不对")
        return text, f"pc/{model}"
