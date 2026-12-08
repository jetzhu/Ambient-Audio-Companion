"""碰头点自检:在本机回环上起一个真的碰头点,把每一条规则和上限都走一遍。

  python meeting-point/selftest.py      (需要 aiohttp;scripts/dev.sh companion-test 和 check 会跑它)
"""
from __future__ import annotations

import asyncio
import logging
import sys
import time
from pathlib import Path

import aiohttp
from aiohttp import web

sys.path.insert(0, str(Path(__file__).resolve().parent))
import meetingpoint as mp  # noqa: E402

FAILED: list[str] = []
COUNT = 0
T1 = "a" * 40
T2 = "b" * 40


def check(name: str, ok: bool, detail: str = "") -> None:
    global COUNT
    COUNT += 1
    if not ok:
        FAILED.append(name)
    print(f"  {'ok  ' if ok else 'FAIL'} {name}{'  ' + detail if detail and not ok else ''}")


class Clock:
    """可以拨的钟:过期和补额度不用真的等。"""
    def __init__(self) -> None:
        self.shift = 0.0

    def __call__(self) -> float:
        return time.monotonic() + self.shift


async def serve(behind_proxy: bool, clock: Clock, cancel_on_disconnect: bool = True) -> tuple[web.AppRunner, str, mp.MeetingPoint]:
    app = mp.make_app(behind_proxy, clock)
    runner = web.AppRunner(app, access_log=None, handler_cancellation=cancel_on_disconnect)   # 和 main() 里一样
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    return runner, f"http://127.0.0.1:{port}", app["point"]


async def basics(http: aiohttp.ClientSession) -> None:
    clock = Clock()
    runner, url, point = await serve(False, clock)
    try:
        async with http.get(f"{url}/healthz") as r:
            check("healthz 答 ok", r.status == 200 and await r.text() == "ok")
            check("不报 Python / aiohttp 的版本", r.headers.get("Server") == "aac-meeting-point")
        async with http.post(f"{url}/m/{T1}", data=b"sealed-1") as r:
            check("放信 -> 204", r.status == 204)
        async with http.get(f"{url}/m/{T2}") as r:
            check("别的信箱取不到", r.status == 204)
        async with http.get(f"{url}/m/{T1}") as r:
            check("取信 -> 200,内容原样", r.status == 200 and await r.read() == b"sealed-1")
        async with http.get(f"{url}/m/{T1}") as r:
            check("一封信只交出一次", r.status == 204)

        async def late_post() -> None:
            await asyncio.sleep(0.2)
            async with http.post(f"{url}/m/{T1}", data=b"sealed-2"):
                pass

        t0 = time.monotonic()
        poster = asyncio.ensure_future(late_post())
        async with http.get(f"{url}/m/{T1}", params={"wait": "5"}) as r:
            took = time.monotonic() - t0
            check("等信的人在信到的那一刻拿到", r.status == 200 and await r.read() == b"sealed-2" and took < 2, f"{took:.2f}s")
        await poster
        t0 = time.monotonic()
        async with http.get(f"{url}/m/{T1}", params={"wait": "1"}) as r:
            took = time.monotonic() - t0
            check("没有信:等满时间答 204", r.status == 204 and 0.8 < took < 3, f"{took:.2f}s")

        for bad in ("short", "A" * 40, "g" * 40, "a" * 65, "a" * 39 + "/x"):
            async with http.post(f"{url}/m/{bad}", data=b"x") as r:
                if r.status != 404:
                    check(f"不合规的信箱名 {bad[:8]}… -> 404", False, str(r.status))
                    break
        else:
            check("不合规的信箱名 -> 404", True)
        async with http.post(f"{url}/m/{T1}", data=b"") as r:
            check("空信 -> 400", r.status == 400)
        async with http.post(f"{url}/m/{T1}", data=b"x" * (mp.MAX_BLOB + 1)) as r:
            check("太大的信 -> 413", r.status == 413)
        async with http.post(f"{url}/m/{T1}", data=b"x" * mp.MAX_BLOB) as r:
            check("刚好到上限的信收下", r.status == 204)
        async with http.get(f"{url}/m/{T1}", params={"wait": "abc"}) as r:
            check("wait 不是数字 -> 400", r.status == 400)
        for path in ("/", "/r/" + T1, "/m/", "/m/" + T1 + "/extra", "/stats"):
            async with http.get(f"{url}{path}") as r:
                if r.status != 404:
                    check(f"别的路径 {path} -> 404", False, str(r.status))
                    break
        else:
            check("别的路径一律 404(没有中继,没有管理页面)", True)
        async with http.put(f"{url}/m/{T1}", data=b"x") as r:
            check("别的方法不收", r.status == 405)

        # 单个信箱的上限(上面已经留了一封 MAX_BLOB 的)
        statuses = []
        for _ in range(mp.MAX_PER_TOPIC):
            async with http.post(f"{url}/m/{T1}", data=b"y") as r:
                statuses.append(r.status)
        check("一个信箱最多留 MAX_PER_TOPIC 封,多的 429", statuses == [204] * (mp.MAX_PER_TOPIC - 1) + [429], str(statuses))

        # 过期
        clock.shift += mp.TTL_S + 1
        async with http.get(f"{url}/m/{T1}") as r:
            check("过了 TTL 的信没了", r.status == 204 and not point.queues)
    finally:
        await runner.cleanup()


async def limits(http: aiohttp.ClientSession) -> None:
    clock = Clock()
    runner, url, point = await serve(True, clock)

    def via(addr: str) -> dict[str, str]:
        return {"X-Forwarded-For": addr}

    try:
        # 每个来访地址的请求额度
        statuses = []
        for _ in range(mp.RATE_BURST + 1):
            async with http.get(f"{url}/m/{T1}", headers=via("198.51.100.7")) as r:
                statuses.append(r.status)
                retry = r.headers.get("Retry-After")
        check("连发超过 RATE_BURST 次 -> 429,带 Retry-After",
              statuses == [204] * mp.RATE_BURST + [429] and retry is not None and int(retry) >= 1, str(statuses[-3:]))
        async with http.get(f"{url}/m/{T1}", headers=via("198.51.100.8")) as r:
            check("别的来访地址不受影响", r.status == 204)
        async with http.get(f"{url}/m/{T1}", headers=via("198.51.100.8, 198.51.100.7")) as r:
            check("只认代理写的最后一段 X-Forwarded-For", r.status == 429)
        async with http.get(f"{url}/m/{T1}", headers=via("198.51.100.7, 198.51.100.9")) as r:
            check("排在前面的 X-Forwarded-For(来访者自己能写的)不看", r.status == 204)
        async with http.get(f"{url}/healthz", headers=via("198.51.100.7")) as r:
            check("healthz 不占额度", r.status == 200)
        clock.shift += 10
        async with http.get(f"{url}/m/{T1}", headers=via("198.51.100.7")) as r:
            check("过一会儿额度补回来", r.status == 204)

        # 每个来访地址同时等信的个数
        clock.shift += 600
        waits = [asyncio.ensure_future(http.get(f"{url}/m/{T2}", params={"wait": "3"}, headers=via("198.51.100.20")))
                 for _ in range(mp.MAX_WAITS_PER_CLIENT)]
        await asyncio.sleep(0.3)
        async with http.get(f"{url}/m/{T2}", params={"wait": "3"}, headers=via("198.51.100.20")) as r:
            check("一个来访地址同时等信超过 MAX_WAITS_PER_CLIENT -> 429", r.status == 429)
        async with http.get(f"{url}/m/{T2}", headers=via("198.51.100.20")) as r:
            check("……但不等的请求照常", r.status == 204)
        async with http.post(f"{url}/m/{T2}", data=b"z", headers=via("198.51.100.21")) as r:
            pass
        done = [await w for w in waits]
        got = sorted(r.status for r in done)
        for r in done:
            r.release()
        check("等信的人里只有一个拿到这封信", got == [200] + [204] * (mp.MAX_WAITS_PER_CLIENT - 1), str(got))
        check("等完以后不再占名额", all(c.waits == 0 for c in point.clients.values()) and not point.waiters)

        # 信箱总数的上限:占满以后别人放信得 503,60 秒后恢复
        clock.shift += 600
        full = None
        for i in range(mp.MAX_TOPICS + 1):
            async with http.post(f"{url}/m/{i:040x}", data=b"junk", headers=via(f"203.0.113.{i % 250}")) as r:
                if r.status != 204:
                    full = (i, r.status)
                    break
        check("信箱占满 -> 503", full == (mp.MAX_TOPICS, 503), str(full))
        clock.shift += mp.TTL_S + 1
        async with http.post(f"{url}/m/{T1}", data=b"after", headers=via("198.51.100.30")) as r:
            check("占满的信箱 60 秒后自己空出来", r.status == 204 and len(point.queues) == 1)

        # 记来访地址的表有上限
        clock.shift += 600
        for i in range(mp.MAX_CLIENTS + 50):
            point._client(_FakeRequest(f"c{i}"))
        check("记来访地址的表不会无限长", len(point.clients) <= mp.MAX_CLIENTS)

        line = point.summary()
        check("每小时的计数只有数字", line is not None and "放信" in line and "198.51" not in line and "203.0" not in line, str(line))
        check("计数写过就清零", point.summary() is None)
    finally:
        await runner.cleanup()


class _FakeRequest:
    def __init__(self, remote: str) -> None:
        self.remote = remote
        self.headers: dict[str, str] = {}


async def no_proxy(http: aiohttp.ClientSession) -> None:
    runner, url, point = await serve(False, Clock())
    try:
        for i in range(3):
            async with http.get(f"{url}/m/{T1}", headers={"X-Forwarded-For": f"198.51.100.{i}"}):
                pass
        check("没说在代理后面时不看 X-Forwarded-For", list(point.clients) == ["127.0.0.1"], str(list(point.clients)))
    finally:
        await runner.cleanup()


async def abandoned_wait(http: aiohttp.ClientSession) -> None:
    """等信的一方中途断开(电脑端重启、断网):之后到的信不能交给那条死连接。两种运行方式都要对。"""
    for cancel in (True, False):
        runner, url, point = await serve(False, Clock(), cancel_on_disconnect=cancel)
        how = "断开即结束等待" if cancel else "不靠取消,只靠交信前看连接还在不在"
        try:
            port = int(url.rsplit(":", 1)[1])
            _, writer = await asyncio.open_connection("127.0.0.1", port)
            writer.write(f"GET /m/{T1}?wait=4 HTTP/1.1\r\nHost: x\r\n\r\n".encode())
            await writer.drain()
            await asyncio.sleep(0.3)
            waiting = sum(len(w) for w in point.waiters.values())
            writer.transport.abort()                       # 不打招呼就走
            await asyncio.sleep(0.3)
            if cancel:
                check(f"等信的人断开后不再占名额({how})", waiting == 1 and not point.waiters
                      and all(c.waits == 0 for c in point.clients.values()))
            async with http.post(f"{url}/m/{T1}", data=b"sealed-late") as r:
                assert r.status == 204
            await asyncio.sleep(0.2)
            async with http.get(f"{url}/m/{T1}", params={"wait": "1"}) as r:
                check(f"等信的人走了以后到的信,留给下一个来取的({how})", r.status == 200 and await r.read() == b"sealed-late")
        finally:
            await runner.cleanup()


class _Capture(logging.Handler):
    def __init__(self) -> None:
        super().__init__(logging.DEBUG)
        self.lines: list[str] = []

    def emit(self, record: logging.LogRecord) -> None:
        self.lines.append(record.getMessage())


async def main() -> int:
    capture = _Capture()
    mp.log.addHandler(capture)
    mp.log.setLevel(logging.DEBUG)
    mp.log.propagate = False
    print("碰头点自检")
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=20)) as http:
        await basics(http)
        await limits(http)
        await no_proxy(http)
        await abandoned_wait(http)
    logged = "\n".join(capture.lines)
    check("日志里没有来访地址、信箱名、信的内容(最详细的级别也没有)",
          capture.lines != [] and not any(s in logged for s in ("198.51", "203.0", "127.0.0.1", T1[:8], T2[:8], "sealed", "junk")))
    if FAILED:
        print(f"❌ 碰头点自检:{len(FAILED)} 项没过:{FAILED}")
        return 1
    print(f"✅ 碰头点自检:{COUNT} 项全过")
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
