"""AAC 碰头点:手机和电脑互相找到对方用的"信箱",外加两边打不通洞时用的"中继"。跑在一台有公网地址的机器上。

  POST /m/<信箱名>             放一封(正文是密封好的字节,不超过 MAX_BLOB)   -> 204
  GET  /m/<信箱名>?wait=<秒>   取最早的一封;没有就最多等这么久               -> 200 正文 | 204
  GET  /r/<信箱名>?role=listen|dial   中继(WebSocket):电脑端 listen 等着,手机 dial 进来,两条连接对接起来
  GET  /healthz                                                           -> 200 "ok"

信箱:替两边各保管一封信,最多 60 秒。信是用配对密钥密封的,碰头点打不开也改不了;
信箱名是从配对密钥算出来的 32 到 64 位十六进制,碰头点猜不出、也列不出别人的信箱。

中继:一边的网络不让 UDP 通过时,手机和电脑之间的流量经这里转一道。两头自己先做密钥协商再加密,
碰头点只是原样搬运密文,看不到内容,也没有密钥。它占的是这台机器的带宽,所以每一项都有上限。

邀请码:带 --invites 运行时,/m/ 和 /r/ 都要在请求头里带一个有效的邀请码(Authorization: Bearer aacinv1.…)。
没有账号、没有邮箱:邀请码是这台碰头点的主人发给朋友的一串随机字,碰头点只存它的哈希和主人起的名字,
可以单独作废。邀请码管的是"谁可以用这个碰头点";"哪部手机连哪台电脑"仍然由各自的配对密钥决定。
不带 --invites 时(开发、自检用):信箱对谁都开放,中继关闭。

不留记录:
- 信只在内存里,取走一次就没了,不写磁盘。等信的一方中途断开的话,信留给下一个来取的。
- 日志里不记来访者的地址、不记信箱名、不记内容,只有每小时一行的计数;
  其中中继的流量按邀请码的名字分开记(主人要知道谁在用带宽,才能作废滥用的那个)。

限制:
- 每封信 MAX_BLOB 字节,每个信箱 MAX_PER_TOPIC 封,同时最多 MAX_TOPICS 个信箱,信留 TTL_S 秒。
- 同时挂着等信的请求最多 MAX_WAITERS 个,每个来访地址最多 MAX_WAITS_PER_CLIENT 个。
- 每个来访地址的请求次数:最多连发 RATE_BURST 次,之后每秒补 RATE_PER_S 次。超了答 429。
- 中继:同时最多 MAX_TUNNELS 对,每个邀请码 MAX_TUNNELS_PER_INVITE 对;每对最多 TUNNEL_MAX_BYTES 字节,
  闲 TUNNEL_IDLE_S 秒就断;每个邀请码每天最多 RELAY_DAILY_BYTES 字节。

依赖只有 aiohttp。
  python meetingpoint.py serve --host 127.0.0.1 --port 8787 --behind-proxy --invites invites.json
  python meetingpoint.py invite --file invites.json add <名字> | list | revoke <编号或名字>
前面有反向代理(HTTPS 在代理上)时加 --behind-proxy:来访地址取代理写的 X-Forwarded-For。
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import hashlib
import json
import logging
import os
import re
import sys
import time
from collections import deque
from pathlib import Path
from typing import Callable

from aiohttp import WSCloseCode, WSMsgType, web

MAX_BLOB = 16 * 1024          # 每封信的字节数(一份带候选地址的 SDP 是 1 到 3 kB)
TTL_S = 60                    # 没人取的信留多久
MAX_PER_TOPIC = 4             # 每个信箱里最多几封
MAX_TOPICS = 256              # 同时有信的信箱最多几个(最坏情况占 16 MB 内存)
MAX_WAIT_S = 30               # 一次最多等多久
MAX_WAITERS = 128             # 同时挂着等信的请求
MAX_WAITS_PER_CLIENT = 8      # ……其中每个来访地址最多几个
RATE_BURST = 60               # 每个来访地址最多连发几次请求
RATE_PER_S = 2.0              # 之后每秒补几次
MAX_CLIENTS = 4096            # 记多少个来访地址的额度(只在内存里;满了先丢最久没来的)
SUMMARY_EVERY_S = 3600        # 多久写一行计数
TOPIC_RE = re.compile(r"^[0-9a-f]{32,64}$")

# 中继。它搬的是别人的流量,占的是这台机器的带宽,所以卡得紧,而且只给带邀请码的人用。
MAX_TUNNELS = 16                      # 同时对接着的"手机-电脑"对数
MAX_TUNNELS_PER_INVITE = 4            # ……其中每个邀请码最多几对
MAX_LISTENERS = 64                    # 同时等着手机的电脑端连接
MAX_LISTENERS_PER_TOPIC = 4           # ……每个信箱名下最多几条
MAX_LISTENERS_PER_INVITE = 8          # ……每个邀请码最多几条
TUNNEL_IDLE_S = 120                   # 对接着但这么久没有消息,就断开
TUNNEL_MAX_MSG = 64 * 1024            # 一条 WebSocket 消息最多多少字节
TUNNEL_MAX_BYTES = 64 * 1024 * 1024   # 一对连接两个方向合计最多搬多少
RELAY_DAILY_BYTES = 1024 * 1024 * 1024    # 一个邀请码一天(UTC)最多搬多少

INVITE_PREFIX = "aacinv1."
INVITE_RE = re.compile(r"^aacinv1\.[A-Za-z0-9_-]{16,64}$")
INVITES_RECHECK_S = 1.0               # 邀请码文件多久看一次有没有改过

log = logging.getLogger("meeting-point")


# ---------------------------------------------------------------- 邀请码

class Invite:
    """一个邀请码在这台碰头点上的记录。码本身不存,只存哈希。"""
    __slots__ = ("id", "hash", "label", "created", "revoked", "listeners", "tunnels", "day", "day_bytes",
                 "hour_bytes", "hour_tunnels")

    def __init__(self, digest: str, label: str, created: str, revoked: str | None) -> None:
        self.id = digest[:8]
        self.hash = digest
        self.label = label
        self.created = created
        self.revoked = revoked
        self.listeners = 0          # 这个邀请码现在有几条电脑端连接在等
        self.tunnels = 0            # ……有几对正对接着
        self.day = ""               # day_bytes 记的是哪一天(UTC)
        self.day_bytes = 0
        self.hour_bytes = 0         # 给每小时那行计数用
        self.hour_tunnels = 0

    def spend(self, n: int, today: str) -> bool:
        """记上搬过的 n 个字节;当天的额度用完了返回 False。"""
        if self.day != today:
            self.day, self.day_bytes = today, 0
        self.day_bytes += n
        self.hour_bytes += n
        return self.day_bytes <= RELAY_DAILY_BYTES

    def over_budget(self, today: str) -> bool:
        return self.day == today and self.day_bytes >= RELAY_DAILY_BYTES


def invite_hash(code: str) -> str:
    return hashlib.sha256(code.encode()).hexdigest()


def new_invite_code() -> str:
    return INVITE_PREFIX + base64.urlsafe_b64encode(os.urandom(18)).decode().rstrip("=")


def read_invites_file(path: Path) -> list[dict]:
    try:
        data = json.loads(path.read_text())
    except FileNotFoundError:
        return []
    rows = data.get("invites") if isinstance(data, dict) else None
    return [r for r in rows if isinstance(r, dict) and isinstance(r.get("hash"), str)] if isinstance(rows, list) else []


def write_invites_file(path: Path, rows: list[dict]) -> None:
    """整份重写:先写到旁边的临时文件(只有自己能读),再换名,正在运行的服务不会读到半份。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump({"invites": rows}, f, ensure_ascii=False, indent=1)
        f.write("\n")
    os.replace(tmp, path)


class InviteBook:
    """有效的邀请码。从文件来的话,文件改了会自己重新读(发码、作废都不用重启服务)。"""

    def __init__(self, path: Path | None = None, now: Callable[[], float] = time.monotonic) -> None:
        self.path = path
        self.now = now
        self.by_hash: dict[str, Invite] = {}
        self._stamp: tuple[float, int] | None = None
        self._checked = float("-inf")
        self.generation = 0                 # 每重新读一次文件加一;碰头点靠它知道"名单变了,该去断开被作废的连接了"
        self.reload_if_changed()

    @classmethod
    def of(cls, codes: dict[str, str]) -> "InviteBook":
        """直接给一组 名字 -> 邀请码(自检用,不碰文件)。"""
        book = cls(None)
        for label, code in codes.items():
            book.by_hash[invite_hash(code)] = Invite(invite_hash(code), label, "", None)
        return book

    def reload_if_changed(self, force: bool = False) -> None:
        """文件变了就重新读。来一个请求看一次(最多每秒一次);碰头点另有一个每秒一次的定时检查(force),
        所以没有任何请求进来的时候,作废也会在一两秒内生效。"""
        if self.path is None:
            return
        now = self.now()
        if not force and now - self._checked < INVITES_RECHECK_S:
            return
        self._checked = now
        try:
            st = self.path.stat()
            stamp = (st.st_mtime, st.st_size)
        except OSError:
            stamp = (0.0, -1)
        if stamp == self._stamp:
            return
        self._stamp = stamp
        try:
            rows = read_invites_file(self.path)
        except (OSError, ValueError) as exc:
            log.warning("邀请码文件读不了(%s),沿用上一次读到的", type(exc).__name__)
            return
        seen = set()
        for row in rows:
            digest = row["hash"]
            seen.add(digest)
            revoked = row.get("revoked") or None
            old = self.by_hash.get(digest)
            if old is None:
                self.by_hash[digest] = Invite(digest, str(row.get("label", "")), str(row.get("created", "")), revoked)
            else:                       # 就地改:正对接着的连接手里拿的是同一个对象,作废马上对它们生效
                old.label, old.revoked = str(row.get("label", "")), revoked
        for digest, inv in list(self.by_hash.items()):
            if digest not in seen:      # 从文件里删掉的,当作废处理
                inv.revoked = inv.revoked or "removed"
                if inv.listeners == 0 and inv.tunnels == 0:
                    del self.by_hash[digest]
        self.generation += 1
        log.info("邀请码:有效 %d 个", sum(1 for i in self.by_hash.values() if not i.revoked))

    def check(self, request: web.Request) -> Invite | None:
        self.reload_if_changed()
        header = request.headers.get("Authorization", "")
        if not header.startswith("Bearer "):
            return None
        code = header[7:].strip()
        if not INVITE_RE.match(code):
            return None
        inv = self.by_hash.get(invite_hash(code))
        return inv if inv is not None and not inv.revoked else None


# ---------------------------------------------------------------- 来访地址的额度

class _Client:
    """一个来访地址的额度。地址只当字典的键用,不进日志,不写磁盘。"""
    __slots__ = ("tokens", "seen", "waits")

    def __init__(self, now: float) -> None:
        self.tokens = float(RATE_BURST)
        self.seen = now
        self.waits = 0


class MeetingPoint:
    def __init__(self, behind_proxy: bool = False, now: Callable[[], float] = time.monotonic,
                 invites: InviteBook | None = None) -> None:
        self.behind_proxy = behind_proxy
        self.now = now
        self.invites = invites
        self.queues: dict[str, deque[tuple[float, bytes]]] = {}
        self.waiters: dict[str, set[asyncio.Event]] = {}
        self.clients: dict[str, _Client] = {}
        self.counts: dict[str, int] = {}
        self.listeners: dict[str, deque[dict]] = {}    # 信箱名 -> 等着手机的电脑端连接
        self.tunnels = 0
        self.relay_slots: list[dict] = []              # 所有开着的中继连接(等着的和对接上的),作废邀请码时用来找到它们
        self._closing: set[asyncio.Future] = set()

    def _client_key(self, request: web.Request) -> str:
        peer = request.remote or "?"
        if self.behind_proxy and peer in ("127.0.0.1", "::1"):
            # 只信本机代理写的最后一段;来访者自己带来的 X-Forwarded-For 排在前面,不看
            forwarded = request.headers.get("X-Forwarded-For", "").split(",")[-1].strip()
            if forwarded:
                return forwarded
        return peer

    def _client(self, request: web.Request) -> _Client:
        key, now = self._client_key(request), self.now()
        c = self.clients.get(key)
        if c is None:
            if len(self.clients) >= MAX_CLIENTS:
                self._forget_idle_clients(now)
            c = self.clients[key] = _Client(now)
        else:
            c.tokens = min(float(RATE_BURST), c.tokens + (now - c.seen) * RATE_PER_S)
            c.seen = now
        return c

    def _forget_idle_clients(self, now: float) -> None:
        # 额度已经补满、又没有挂着的请求的,忘掉不影响限速
        full_after = RATE_BURST / RATE_PER_S
        for key in [k for k, c in self.clients.items() if c.waits == 0 and now - c.seen > full_after]:
            del self.clients[key]
        if len(self.clients) >= MAX_CLIENTS:      # 还是满的:丢最久没来的四分之一(挂着请求的留下)
            idle = sorted((c.seen, k) for k, c in self.clients.items() if c.waits == 0)
            for _, key in idle[: MAX_CLIENTS // 4]:
                del self.clients[key]

    def _take(self, c: _Client) -> web.Response | None:
        """扣一次额度;不够就给出 429。"""
        if c.tokens < 1.0:
            self._count("rate_limited")
            retry = max(1, int((1.0 - c.tokens) / RATE_PER_S + 0.999))
            return web.Response(status=429, headers={"Retry-After": str(retry)})
        c.tokens -= 1.0
        return None

    def _count(self, what: str, n: int = 1) -> None:
        self.counts[what] = self.counts.get(what, 0) + n

    def _admit(self, request: web.Request) -> tuple[_Client, Invite | None, web.Response | None]:
        """每个 /m/ 和 /r/ 请求先过这里:扣额度,再看邀请码。先扣额度,猜邀请码的人也被限速。"""
        client = self._client(request)
        limited = self._take(client)
        if limited is not None:
            return client, None, limited
        if self.invites is None:
            return client, None, None
        invite = self.invites.check(request)
        if invite is None:
            self._count("no_invite")
            return client, None, web.Response(status=401, headers={"WWW-Authenticate": "Bearer"})
        return client, invite, None

    # ------------------------------------------------------------------ 信箱

    def _expire(self) -> None:
        now = self.now()
        for topic in list(self.queues):
            q = self.queues[topic]
            while q and now - q[0][0] > TTL_S:
                q.popleft()
                self._count("expired")
            if not q:
                del self.queues[topic]

    async def post(self, request: web.Request) -> web.Response:
        topic = request.match_info["topic"]
        if not TOPIC_RE.match(topic):
            return web.Response(status=404)
        _, _, refused = self._admit(request)
        if refused is not None:
            return refused
        if request.content_length is not None and request.content_length > MAX_BLOB:
            return web.Response(status=413)
        try:
            blob = await request.read()            # 整个正文;超过 client_max_size 时 aiohttp 自己会拒
        except web.HTTPRequestEntityTooLarge:
            return web.Response(status=413)
        if not blob or len(blob) > MAX_BLOB:
            return web.Response(status=413 if blob else 400)
        self._expire()
        q = self.queues.get(topic)
        if q is None:
            if len(self.queues) >= MAX_TOPICS:
                self._count("full")
                return web.Response(status=503, headers={"Retry-After": "5"})
            q = self.queues[topic] = deque()
        if len(q) >= MAX_PER_TOPIC:
            self._count("topic_full")
            return web.Response(status=429, headers={"Retry-After": "5"})
        q.append((self.now(), blob))
        for ev in self.waiters.get(topic, ()):
            ev.set()
        self._count("posted")
        log.debug("POST %d 字节", len(blob))
        return web.Response(status=204)

    async def get(self, request: web.Request) -> web.Response:
        topic = request.match_info["topic"]
        if not TOPIC_RE.match(topic):
            return web.Response(status=404)
        try:
            wait = min(float(request.query.get("wait", "0")), MAX_WAIT_S)
        except ValueError:
            return web.Response(status=400)
        if not wait >= 0:                          # 负数和 NaN 都当不等
            wait = 0.0
        client, invite, refused = self._admit(request)
        if refused is not None:
            return refused
        if wait > 0:
            if client.waits >= MAX_WAITS_PER_CLIENT:
                self._count("rate_limited")
                return web.Response(status=429, headers={"Retry-After": "5"})
            if sum(len(w) for w in self.waiters.values()) >= MAX_WAITERS:
                self._count("full")
                return web.Response(status=503, headers={"Retry-After": "5"})
        deadline = self.now() + wait
        ev = asyncio.Event()
        self.waiters.setdefault(topic, set()).add(ev)
        client.waits += 1
        try:
            while True:
                if invite is not None and invite.revoked:      # 等着的时候邀请码被作废了:不再交信
                    self._count("no_invite")
                    return web.Response(status=401, headers={"WWW-Authenticate": "Bearer"})
                self._expire()
                q = self.queues.get(topic)
                if q:
                    if request.transport is None or request.transport.is_closing():
                        # 等信的这一方已经断开了(比如电脑端重启):信留给下一个来取的,不交给一条死连接
                        return web.Response(status=204)
                    _, blob = q.popleft()
                    if not q:
                        del self.queues[topic]
                    self._count("delivered")
                    log.debug("GET  交出 %d 字节", len(blob))
                    return web.Response(body=blob, content_type="application/octet-stream")
                remaining = deadline - self.now()
                if remaining <= 0:
                    return web.Response(status=204)
                ev.clear()
                try:
                    await asyncio.wait_for(ev.wait(), remaining)
                except asyncio.TimeoutError:
                    pass
        finally:
            client.waits -= 1
            waiting = self.waiters.get(topic)
            if waiting is not None:
                waiting.discard(ev)
                if not waiting:
                    del self.waiters[topic]

    # ------------------------------------------------------------------ 中继

    @staticmethod
    def _today() -> str:
        return time.strftime("%Y-%m-%d", time.gmtime())

    async def relay(self, request: web.Request) -> web.StreamResponse:
        topic = request.match_info["topic"]
        role = request.query.get("role")
        if self.invites is None or not TOPIC_RE.match(topic) or role not in ("listen", "dial"):
            return web.Response(status=404)        # 没带 --invites 运行时没有中继
        _, invite, refused = self._admit(request)
        if refused is not None:
            return refused
        assert invite is not None
        if role == "listen":
            return await self._listen(request, topic, invite)
        return await self._dial(request, topic, invite)

    def _forget_if_empty(self, topic: str, waiting: deque) -> None:
        # 只能删"现在登记着的那个队列"。晚结束的处理函数手里拿的可能是旧队列;按名字去删会把后来的等待者一起删掉
        if not waiting and self.listeners.get(topic) is waiting:
            del self.listeners[topic]

    async def _listen(self, request: web.Request, topic: str, invite: Invite) -> web.StreamResponse:
        if len(self.listeners.get(topic, ())) >= MAX_LISTENERS_PER_TOPIC or invite.listeners >= MAX_LISTENERS_PER_INVITE:
            return web.Response(status=429, headers={"Retry-After": "5"})
        if sum(len(w) for w in self.listeners.values()) >= MAX_LISTENERS:
            self._count("full")
            return web.Response(status=503, headers={"Retry-After": "5"})
        ws = web.WebSocketResponse(max_msg_size=TUNNEL_MAX_MSG, heartbeat=20)
        await ws.prepare(request)
        slot = {"ws": ws, "paired": asyncio.Event(), "peer": None, "bytes": 0, "invite": invite, "dialer": None}
        self.relay_slots.append(slot)
        # 队列要在 prepare 之后再取:等 prepare 的时候,这个信箱名下的旧队列可能已经空了、被删掉了,
        # 往一个没人登记着的队列里放,手机就永远找不到这条连接
        waiting = self.listeners.setdefault(topic, deque())
        waiting.append(slot)
        invite.listeners += 1
        first = asyncio.ensure_future(ws.receive())           # 等的时候也要应答 ping
        paired = asyncio.ensure_future(slot["paired"].wait())
        try:
            await asyncio.wait({first, paired}, return_when=asyncio.FIRST_COMPLETED)
            if not slot["paired"].is_set():                   # 电脑端自己走了,或者还没对接上就先说话了
                return ws
            await self._pump(ws, slot["peer"], slot, first)
        finally:
            invite.listeners -= 1
            self.relay_slots.remove(slot)
            for task in (first, paired):
                task.cancel()
            if slot in waiting:
                waiting.remove(slot)
            self._forget_if_empty(topic, waiting)
            if slot["peer"] is not None:
                await slot["peer"].close()
            await ws.close()
        return ws

    async def _dial(self, request: web.Request, topic: str, dialer: Invite) -> web.StreamResponse:
        # 挑一条等着的电脑端连接、检查名额、把名额记上:这一段中间不能有 await,否则两个手机可能挑到同一条
        waiting = self.listeners.get(topic)
        stale, slot, refuse = [], None, None
        while waiting:
            head = waiting[0]
            if head["ws"].closed or head["invite"].revoked:
                stale.append(waiting.popleft())
                continue
            slot = head
            break
        if slot is not None:
            invite: Invite = slot["invite"]                   # 流量记在电脑端用的那个邀请码上
            today = self._today()
            if self.tunnels >= MAX_TUNNELS:
                refuse = 503
            elif invite.tunnels >= MAX_TUNNELS_PER_INVITE or invite.over_budget(today) or dialer.over_budget(today):
                refuse = 429
            else:
                waiting.popleft()
                self.tunnels += 1
                invite.tunnels += 1
        if waiting is not None:
            self._forget_if_empty(topic, waiting)
        for old in stale:                                     # 邀请码已作废的电脑端连接:关掉
            if not old["ws"].closed:
                await old["ws"].close()
        if slot is None:
            return web.Response(status=404)                   # 这个信箱名下没有电脑端在等
        if refuse is not None:                                # 名额或额度不够:电脑端那条连接留着继续等
            self._count("relay_refused")
            return web.Response(status=refuse, headers={"Retry-After": "30"})
        ws = web.WebSocketResponse(max_msg_size=TUNNEL_MAX_MSG, heartbeat=20)
        try:
            await ws.prepare(request)
            invite.hour_tunnels += 1
            self._count("relayed")
            log.debug("中继:对接上一对(现在 %d 对)", self.tunnels)
            slot["peer"], slot["dialer"] = ws, dialer
            slot["paired"].set()
            await self._pump(ws, slot["ws"], slot, None)
        finally:
            self.tunnels -= 1
            invite.tunnels -= 1
            await slot["ws"].close()
            if ws.prepared:
                await ws.close()
        return ws

    async def _pump(self, src: web.WebSocketResponse, dst: web.WebSocketResponse, slot: dict, first) -> None:
        """把 src 来的二进制消息原样交给 dst,直到任一边关闭、闲太久、超过上限,或者邀请码被作废。"""
        invite: Invite = slot["invite"]
        while True:
            try:
                if first is not None:
                    msg, first = await asyncio.wait_for(first, TUNNEL_IDLE_S), None
                else:
                    msg = await src.receive(timeout=TUNNEL_IDLE_S)
            except asyncio.TimeoutError:
                return
            if msg.type != WSMsgType.BINARY or dst.closed or self._slot_revoked(slot):
                return
            slot["bytes"] += len(msg.data)
            if not invite.spend(len(msg.data), self._today()) or slot["bytes"] > TUNNEL_MAX_BYTES:
                self._count("relay_cut")
                return
            await dst.send_bytes(msg.data)

    @staticmethod
    def _slot_revoked(slot: dict) -> bool:
        """电脑端的邀请码、手机的邀请码,有一个被作废,这条中继就不能再用。"""
        return bool(slot["invite"].revoked or (slot["dialer"] is not None and slot["dialer"].revoked))

    def cut_revoked(self) -> int:
        """邀请码名单变了以后:断开用了已作废邀请码的中继连接(等着的和对接上的),叫醒等信的请求让它们各自再查一遍。
        不等消息来才发现:一条闲着的、或者正在搬数据的中继,作废以后一两秒内就断。"""
        cut = 0
        for slot in list(self.relay_slots):
            if not self._slot_revoked(slot):
                continue
            for ws in (slot["ws"], slot["peer"]):
                if ws is not None and not ws.closed:
                    cut += 1
                    task = asyncio.ensure_future(self._close_quietly(ws))
                    self._closing.add(task)
                    task.add_done_callback(self._closing.discard)
        for waiting in self.waiters.values():
            for ev in waiting:
                ev.set()
        if cut:
            self._count("relay_revoked", cut)
        return cut

    @staticmethod
    async def _close_quietly(ws: web.WebSocketResponse) -> None:
        try:
            await ws.close(code=WSCloseCode.POLICY_VIOLATION, message=b"invite revoked")
        except Exception:                                   # 对方已经走了之类:反正是要断的
            pass

    async def watch_invites_forever(self) -> None:
        """每秒看一次邀请码文件。和"来请求时顺便看"不同,这个不靠有人来访。"""
        assert self.invites is not None
        seen = self.invites.generation
        while True:
            await asyncio.sleep(INVITES_RECHECK_S)
            self.invites.reload_if_changed(force=True)
            if self.invites.generation != seen:             # 包括刚才某个请求顺便触发的那次重读
                seen = self.invites.generation
                self.cut_revoked()

    # ------------------------------------------------------------------ 每小时一行计数

    def summary(self) -> str | None:
        """这段时间里发生了什么(只有数字,中继按邀请码的名字分开);什么都没发生就不写。"""
        relay = []
        if self.invites is not None:
            for inv in self.invites.by_hash.values():
                if inv.hour_tunnels or inv.hour_bytes:
                    relay.append(f"中继[{inv.label or inv.id}] {inv.hour_tunnels} 次 {inv.hour_bytes} 字节")
                    inv.hour_tunnels = inv.hour_bytes = 0
        if not self.counts and not relay:
            return None
        names = {"posted": "放信", "delivered": "取走", "expired": "过期没人取", "rate_limited": "超过额度被拒",
                 "full": "满了被拒", "topic_full": "单个信箱满了被拒", "no_invite": "没有有效邀请码被拒",
                 "relayed": "中继对接", "relay_refused": "中继名额或额度用完被拒", "relay_cut": "中继超过上限被断开",
                 "relay_revoked": "邀请码作废断开的连接"}
        parts = [f"{names.get(k, k)} {v}" for k, v in sorted(self.counts.items())] + relay
        self.counts = {}
        return ",".join(parts)

    async def summarise_forever(self) -> None:
        while True:
            await asyncio.sleep(SUMMARY_EVERY_S)
            line = self.summary()
            if line:
                log.info("过去一小时:%s", line)


def make_app(behind_proxy: bool = False, now: Callable[[], float] = time.monotonic,
             invites: InviteBook | None = None) -> web.Application:
    point = MeetingPoint(behind_proxy, now, invites)
    app = web.Application(client_max_size=MAX_BLOB)
    app["point"] = point
    app.router.add_post("/m/{topic}", point.post)
    app.router.add_get("/m/{topic}", point.get)
    app.router.add_get("/r/{topic}", point.relay)

    async def healthz(_: web.Request) -> web.Response:
        return web.Response(text="ok")

    app.router.add_get("/healthz", healthz)

    async def plain_server_header(_: web.Request, response: web.StreamResponse) -> None:
        response.headers["Server"] = "aac-meeting-point"      # 不报 Python / aiohttp 的版本

    app.on_response_prepare.append(plain_server_header)

    async def background(app: web.Application):
        tasks = [asyncio.ensure_future(point.summarise_forever())]
        if invites is not None:
            tasks.append(asyncio.ensure_future(point.watch_invites_forever()))
        yield
        for task in tasks:
            task.cancel()

    app.cleanup_ctx.append(background)
    return app


# ---------------------------------------------------------------- 命令行

def cmd_serve(args: argparse.Namespace) -> None:
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO, format="%(name)s %(message)s")
    logging.getLogger("aiohttp").setLevel(logging.WARNING)
    invites = InviteBook(Path(args.invites)) if args.invites else None
    log.info("碰头点启动:%s:%d%s;%s", args.host, args.port, ",在反向代理后面" if args.behind_proxy else "",
             "信箱和中继都要邀请码" if invites is not None else "没带 --invites:信箱对谁都开放,中继关闭")
    # shutdown_timeout:停下时不等挂着的等信请求(默认会等到它们各自到点,最长 60 秒),重启才快。
    # handler_cancellation:等信的一方断开时马上结束它的等待(默认会继续等下去,到时把信交给一条死连接,信就丢了)。
    web.run_app(make_app(args.behind_proxy, invites=invites), host=args.host, port=args.port, access_log=None,
                print=lambda *_: None, shutdown_timeout=1.0, handler_cancellation=True)


def cmd_invite(args: argparse.Namespace) -> int:
    path = Path(args.file)
    rows = read_invites_file(path)
    today = time.strftime("%Y-%m-%d")
    if args.action == "add":
        label = " ".join(args.label.split())
        if not label or len(label) > 60:
            print("名字要有,而且不超过 60 个字", file=sys.stderr)
            return 2
        code = new_invite_code()
        rows.append({"hash": invite_hash(code), "label": label, "created": today, "revoked": None})
        write_invites_file(path, rows)
        if args.out:
            fd = os.open(args.out, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w") as f:
                f.write(code + "\n")
            print(f"给「{label}」的邀请码已写到 {args.out}(只有你能读)。这里不存它,丢了只能作废重发。")
        else:
            print(f"给「{label}」的邀请码(只显示这一次,这里不存它):\n\n  {code}\n\n"
                  f"对方把它配到电脑端(AAC_LINK_INVITE),重新生成直连码即可;手机不用另外填。")
        return 0
    if args.action == "list":
        if not rows:
            print("还没有邀请码。发一个:invite add <名字>")
            return 0
        for r in rows:
            state = f"已作废({r['revoked']})" if r.get("revoked") else "有效"
            print(f"{r['hash'][:8]}  {r.get('created', ''):10}  {state:16}  {r.get('label', '')}")
        return 0
    if args.action == "revoke":
        key = args.label
        hits = [r for r in rows if r["hash"][:8] == key] or [r for r in rows if r.get("label") == key]
        live = [r for r in hits if not r.get("revoked")]
        if not live:
            print(f"没有找到有效的邀请码:{key}(用 list 看编号和名字)", file=sys.stderr)
            return 1
        if len(live) > 1:
            print(f"有 {len(live)} 个有效的邀请码叫「{key}」,请用编号(list 的第一列)来作废", file=sys.stderr)
            return 1
        live[0]["revoked"] = today
        write_invites_file(path, rows)
        print(f"已作废:{live[0]['hash'][:8]} {live[0].get('label', '')}。正在运行的服务一两秒内生效,正连着的中继会被断开。")
        return 0
    return 2


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="AAC 碰头点")
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("serve", help="运行碰头点")
    s.add_argument("--host", default="127.0.0.1")
    s.add_argument("--port", type=int, default=8787)
    s.add_argument("--behind-proxy", action="store_true",
                   help="前面有本机的反向代理:来访地址取它写的 X-Forwarded-For(只用来限速)")
    s.add_argument("--invites", help="邀请码文件;带上它,信箱和中继都只给有邀请码的人用")
    s.add_argument("--verbose", action="store_true", help="每次放信取信都写一行(只有字节数),排查问题时用")
    i = sub.add_parser("invite", help="发、看、作废邀请码")
    i.add_argument("--file", required=True, help="邀请码文件(和 serve --invites 是同一个)")
    i.add_argument("action", choices=["add", "list", "revoke"])
    i.add_argument("label", nargs="?", default="", help="add:给谁的(自己起的名字);revoke:编号或名字")
    i.add_argument("--out", help="add:把邀请码写到这个文件里,而不是显示出来")
    args = ap.parse_args(argv)
    if args.cmd == "serve":
        cmd_serve(args)
        return 0
    return cmd_invite(args)


if __name__ == "__main__":
    sys.exit(main())
