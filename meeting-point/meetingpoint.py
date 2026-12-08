"""AAC 碰头点:手机和电脑互相找到对方用的"信箱"。跑在一台有公网地址的机器上。

  POST /m/<信箱名>             放一封(正文是密封好的字节,不超过 MAX_BLOB)   -> 204
  GET  /m/<信箱名>?wait=<秒>   取最早的一封;没有就最多等这么久               -> 200 正文 | 204
  GET  /healthz                                                           -> 200 "ok"

它只做这一件事:替两边各保管一封信,最多 60 秒。信是用配对密钥密封的,碰头点打不开也改不了;
信箱名是从配对密钥算出来的 32 到 64 位十六进制,碰头点猜不出、也列不出别人的信箱。
没有账号,没有登录:知道信箱名的人才能放信取信。连上以后的通话内容不经过这里。

不留记录:
- 信只在内存里,取走一次就没了,不写磁盘。等信的一方中途断开的话,信留给下一个来取的。
- 日志里不记来访者的地址、不记信箱名、不记信的内容,只有每小时一行的计数。

限制(这个地址对整个互联网开放,所以每一项都有上限):
- 每封信 MAX_BLOB 字节,每个信箱 MAX_PER_TOPIC 封,同时最多 MAX_TOPICS 个信箱,信留 TTL_S 秒。
- 同时挂着等信的请求最多 MAX_WAITERS 个,每个来访地址最多 MAX_WAITS_PER_CLIENT 个。
- 每个来访地址的请求次数:最多连发 RATE_BURST 次,之后每秒补 RATE_PER_S 次。超了答 429。
陌生人最多能把信箱占满 60 秒(这时别人放信会得到 503),但读不到也伪造不了任何一封信。

依赖只有 aiohttp。运行:
  python meetingpoint.py --host 127.0.0.1 --port 8787 --behind-proxy
前面有反向代理(HTTPS 在代理上)时加 --behind-proxy:来访地址取代理写的 X-Forwarded-For。
"""
from __future__ import annotations

import argparse
import asyncio
import logging
import re
import time
from collections import deque
from typing import Callable

from aiohttp import web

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

log = logging.getLogger("meeting-point")


class _Client:
    """一个来访地址的额度。地址只当字典的键用,不进日志,不写磁盘。"""
    __slots__ = ("tokens", "seen", "waits")

    def __init__(self, now: float) -> None:
        self.tokens = float(RATE_BURST)
        self.seen = now
        self.waits = 0


class MeetingPoint:
    def __init__(self, behind_proxy: bool = False, now: Callable[[], float] = time.monotonic) -> None:
        self.behind_proxy = behind_proxy
        self.now = now
        self.queues: dict[str, deque[tuple[float, bytes]]] = {}
        self.waiters: dict[str, set[asyncio.Event]] = {}
        self.clients: dict[str, _Client] = {}
        self.counts: dict[str, int] = {}

    # ------------------------------------------------------------------ 来访地址和额度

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

    def _count(self, what: str) -> None:
        self.counts[what] = self.counts.get(what, 0) + 1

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
        limited = self._take(self._client(request))
        if limited is not None:
            return limited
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
        client = self._client(request)
        limited = self._take(client)
        if limited is not None:
            return limited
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

    # ------------------------------------------------------------------ 每小时一行计数

    def summary(self) -> str | None:
        """这段时间里发生了什么(只有数字);什么都没发生就不写。"""
        if not self.counts:
            return None
        names = {"posted": "放信", "delivered": "取走", "expired": "过期没人取", "rate_limited": "超过额度被拒",
                 "full": "满了被拒", "topic_full": "单个信箱满了被拒"}
        line = ",".join(f"{names.get(k, k)} {v}" for k, v in sorted(self.counts.items()))
        self.counts = {}
        return line

    async def summarise_forever(self) -> None:
        while True:
            await asyncio.sleep(SUMMARY_EVERY_S)
            line = self.summary()
            if line:
                log.info("过去一小时:%s", line)


def make_app(behind_proxy: bool = False, now: Callable[[], float] = time.monotonic) -> web.Application:
    point = MeetingPoint(behind_proxy, now)
    app = web.Application(client_max_size=MAX_BLOB)
    app["point"] = point
    app.router.add_post("/m/{topic}", point.post)
    app.router.add_get("/m/{topic}", point.get)

    async def healthz(_: web.Request) -> web.Response:
        return web.Response(text="ok")

    app.router.add_get("/healthz", healthz)

    async def plain_server_header(_: web.Request, response: web.StreamResponse) -> None:
        response.headers["Server"] = "aac-meeting-point"      # 不报 Python / aiohttp 的版本

    app.on_response_prepare.append(plain_server_header)

    async def background(app: web.Application):
        task = asyncio.ensure_future(point.summarise_forever())
        yield
        task.cancel()

    app.cleanup_ctx.append(background)
    return app


def main() -> None:
    ap = argparse.ArgumentParser(description="AAC 碰头点")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8787)
    ap.add_argument("--behind-proxy", action="store_true",
                    help="前面有本机的反向代理:来访地址取它写的 X-Forwarded-For(只用来限速)")
    ap.add_argument("--verbose", action="store_true", help="每次放信取信都写一行(只有字节数),排查问题时用")
    args = ap.parse_args()
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO, format="%(name)s %(message)s")
    logging.getLogger("aiohttp").setLevel(logging.WARNING)
    log.info("碰头点启动:%s:%d%s", args.host, args.port, ",在反向代理后面" if args.behind_proxy else "")
    # shutdown_timeout:停下时不等挂着的等信请求(默认会等到它们各自到点,最长 60 秒),重启才快。
    # handler_cancellation:等信的一方断开时马上结束它的等待(默认会继续等下去,到时把信交给一条死连接,信就丢了)。
    web.run_app(make_app(args.behind_proxy), host=args.host, port=args.port, access_log=None, print=lambda *_: None,
                shutdown_timeout=1.0, handler_cancellation=True)


if __name__ == "__main__":
    main()
