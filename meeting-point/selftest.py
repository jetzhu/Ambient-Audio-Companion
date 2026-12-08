"""碰头点自检:在本机回环上起一个真的碰头点,把每一条规则和上限都走一遍。

  python meeting-point/selftest.py      (需要 aiohttp;scripts/dev.sh companion-test 和 check 会跑它)
"""
from __future__ import annotations

import asyncio
import contextlib
import io
import logging
import sys
import tempfile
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


async def serve(behind_proxy: bool, clock: Clock, cancel_on_disconnect: bool = True,
                invites: "mp.InviteBook | None" = None) -> tuple[web.AppRunner, str, mp.MeetingPoint]:
    app = mp.make_app(behind_proxy, clock, invites)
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


CODE_A = "aacinv1." + "A" * 24        # 自检用的邀请码(不是真的)
CODE_B = "aacinv1." + "B" * 24
SECRETS_IN_TESTS = [CODE_A, CODE_B]   # 加上后面临时生成的:日志里一个都不能出现


def bearer(code: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {code}"}


async def ws_status(http: aiohttp.ClientSession, url: str, code: str | None) -> int:
    """连一次中继,返回握手的状态码(101 = 接上了,随后关掉)。"""
    try:
        ws = await http.ws_connect(url, headers=bearer(code) if code else {})
    except aiohttp.WSServerHandshakeError as exc:
        return exc.status
    await ws.close()
    return 101


async def invites_gate(http: aiohttp.ClientSession) -> None:
    """带邀请码运行:信箱和中继都只认有效的邀请码。"""
    runner, url, point = await serve(False, Clock(), invites=mp.InviteBook.of({"jet": CODE_A, "朋友": CODE_B}))
    try:
        async with http.get(f"{url}/healthz") as r:
            check("带邀请码运行:healthz 不要邀请码", r.status == 200)
        async with http.post(f"{url}/m/{T1}", data=b"x") as r:
            check("没带邀请码放信 -> 401", r.status == 401)
        for name, header in (("格式不对的", {"Authorization": "Bearer hello"}), ("不认识的", bearer("aacinv1." + "Z" * 24)),
                             ("不是 Bearer 的", {"Authorization": CODE_A})):
            async with http.get(f"{url}/m/{T1}", headers=header) as r:
                check(f"{name}邀请码 -> 401", r.status == 401)
        async with http.post(f"{url}/m/{T1}", data=b"sealed", headers=bearer(CODE_A)) as r:
            check("带有效邀请码放信 -> 204", r.status == 204)
        async with http.get(f"{url}/m/{T1}", headers=bearer(CODE_B)) as r:
            check("另一个有效邀请码取得到(邀请码不分信箱,信箱由配对密钥定)", r.status == 200 and await r.read() == b"sealed")
        check("中继:没带邀请码 -> 401", await ws_status(http, f"{url}/r/{T1}?role=listen", None) == 401)
        check("中继:role 不认识 -> 404", await ws_status(http, f"{url}/r/{T1}?role=watch", CODE_A) == 404)
        check("中继:没有电脑端在等 -> 404", await ws_status(http, f"{url}/r/{T1}?role=dial", CODE_A) == 404)
        check("没有有效邀请码的请求记了数", point.counts.get("no_invite", 0) >= 5)
    finally:
        await runner.cleanup()


async def relay_pipe(http: aiohttp.ClientSession) -> None:
    """中继:对接、原样搬运、各种上限。"""
    saved = (mp.TUNNEL_IDLE_S, mp.TUNNEL_MAX_BYTES, mp.MAX_TUNNELS_PER_INVITE, mp.RELAY_DAILY_BYTES)
    book = mp.InviteBook.of({"jet": CODE_A, "朋友": CODE_B})
    runner, url, point = await serve(False, Clock(), invites=book)
    listen, dial = f"{url}/r/{T1}?role=listen", f"{url}/r/{T1}?role=dial"

    async def pair(code_pc: str = CODE_A, code_phone: str = CODE_A):
        pc = await http.ws_connect(listen, headers=bearer(code_pc))
        await asyncio.sleep(0.05)
        phone = await http.ws_connect(dial, headers=bearer(code_phone))
        return pc, phone

    async def closed(ws, within: float = 2.0) -> bool:
        try:
            msg = await ws.receive(timeout=within)
        except asyncio.TimeoutError:
            return False
        return msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSING, aiohttp.WSMsgType.CLOSED)

    try:
        pc, phone = await pair()
        await phone.send_bytes(b"hello-from-phone")
        await pc.send_bytes(b"hello-from-pc")
        got_pc, got_phone = await pc.receive(timeout=2), await phone.receive(timeout=2)
        check("中继:两个方向的消息原样到达", got_pc.data == b"hello-from-phone" and got_phone.data == b"hello-from-pc")
        big = bytes(range(256)) * 200                      # 51200 字节,接近一条消息的上限
        await phone.send_bytes(big)
        check("中继:大消息原样到达", (await pc.receive(timeout=2)).data == big)
        check("中继:对接着的时候名额记着", point.tunnels == 1 and book.by_hash[mp.invite_hash(CODE_A)].tunnels == 1)
        await phone.close()
        check("中继:手机走了,电脑端那条也断开", await closed(pc))
        await pc.close()
        await asyncio.sleep(0.1)
        check("中继:断开以后名额还回去,不留等待者", point.tunnels == 0 and not point.listeners
              and all(i.tunnels == 0 and i.listeners == 0 for i in book.by_hash.values()))

        pc, phone = await pair()
        await phone.send_str("not binary")
        check("中继:不是二进制的消息 -> 两边断开", await closed(pc) and await closed(phone))
        await pc.close(); await phone.close()

        pc = await http.ws_connect(listen, headers=bearer(CODE_A))
        await pc.send_bytes(b"too early")
        check("中继:电脑端还没对接上就说话 -> 断开", await closed(pc))
        await pc.close()
        await asyncio.sleep(0.1)
        check("……之后这个信箱名下没有人在等", await ws_status(http, dial, CODE_A) == 404)

        pcs = [await http.ws_connect(listen, headers=bearer(CODE_A)) for _ in range(mp.MAX_LISTENERS_PER_TOPIC)]
        check("中继:一个信箱名下等着的电脑端超过上限 -> 429", await ws_status(http, listen, CODE_A) == 429)
        phones = [await http.ws_connect(dial, headers=bearer(CODE_A)) for _ in range(mp.MAX_TUNNELS_PER_INVITE)]
        check("中继:等着的几条各接一个手机", point.tunnels == mp.MAX_TUNNELS_PER_INVITE and not point.listeners)
        for i, ph in enumerate(phones):
            await ph.send_bytes(bytes([i]))
        firsts = sorted([(await pc_.receive(timeout=2)).data[0] for pc_ in pcs])
        check("中继:每一对各走各的,不串", firsts == list(range(len(phones))), str(firsts))
        for w in pcs + phones:
            await w.close()
        await asyncio.sleep(0.1)

        mp.MAX_TUNNELS_PER_INVITE = 1
        pc1, phone1 = await pair()
        pc2 = await http.ws_connect(listen, headers=bearer(CODE_A))
        await asyncio.sleep(0.05)
        check("中继:一个邀请码同时对接的对数超过上限 -> 429", await ws_status(http, dial, CODE_A) == 429)
        check("……被拒时,等着的那条电脑端连接留着", len(point.listeners.get(T1, ())) == 1 and not pc2.closed)
        await phone1.close(); await pc1.close()
        await asyncio.sleep(0.1)
        phone2 = await http.ws_connect(dial, headers=bearer(CODE_A))
        await phone2.send_bytes(b"second")
        check("……名额空出来以后,接上的就是刚才留着的那条", (await pc2.receive(timeout=2)).data == b"second")
        await phone2.close(); await pc2.close()
        mp.MAX_TUNNELS_PER_INVITE = saved[2]

        mp.TUNNEL_IDLE_S = 0.4
        pc, phone = await pair()
        t0 = time.monotonic()
        idle_closed = await closed(pc, within=3) and await closed(phone, within=3)
        check("中继:闲太久 -> 两边断开", idle_closed and time.monotonic() - t0 < 2.5)
        await pc.close(); await phone.close()
        mp.TUNNEL_IDLE_S = saved[0]

        mp.TUNNEL_MAX_BYTES = 1000
        pc, phone = await pair()
        await phone.send_bytes(b"x" * 600)
        await pc.receive(timeout=2)
        await pc.send_bytes(b"y" * 600)                    # 两个方向合计超过 1000
        check("中继:一对连接搬的字节超过上限 -> 断开", await closed(phone) and point.counts.get("relay_cut") == 1)
        await pc.close(); await phone.close()
        mp.TUNNEL_MAX_BYTES = saved[1]

        # "朋友"今天已经用到只差 500 字节;"jet"还有富余
        friend, jet = book.by_hash[mp.invite_hash(CODE_B)], book.by_hash[mp.invite_hash(CODE_A)]
        mp.RELAY_DAILY_BYTES = jet.day_bytes + 1_000_000
        friend.day, friend.day_bytes = mp.MeetingPoint._today(), mp.RELAY_DAILY_BYTES - 500
        pc, phone = await pair(CODE_B, CODE_B)
        await phone.send_bytes(b"z" * 600)
        check("中继:一个邀请码当天的额度用完 -> 断开", await closed(pc))
        await pc.close(); await phone.close()
        await asyncio.sleep(0.1)
        pc = await http.ws_connect(listen, headers=bearer(CODE_B))
        await asyncio.sleep(0.05)
        check("……当天不能再对接 -> 429", await ws_status(http, dial, CODE_B) == 429)
        await pc.close()
        await asyncio.sleep(0.1)
        pc, phone = await pair(CODE_A, CODE_A)
        await phone.send_bytes(b"ok")
        check("……别的邀请码不受影响", (await pc.receive(timeout=2)).data == b"ok")
        await pc.close(); await phone.close()
        mp.RELAY_DAILY_BYTES = saved[3]

        line = point.summary() or ""
        check("每小时的计数里,中继按邀请码的名字分开,只有次数和字节数",
              "中继[jet]" in line and "中继[朋友]" in line and "aacinv1" not in line, line)
    finally:
        mp.TUNNEL_IDLE_S, mp.TUNNEL_MAX_BYTES, mp.MAX_TUNNELS_PER_INVITE, mp.RELAY_DAILY_BYTES = saved
        await runner.cleanup()


def run_cli(*argv: str) -> tuple[int, str]:
    out = io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
        code = mp.main(list(argv))
    return code, out.getvalue()


async def invite_file(http: aiohttp.ClientSession) -> None:
    """邀请码文件和命令行:发、看、作废;运行中的服务不用重启就生效。"""
    with tempfile.TemporaryDirectory() as d:
        path, out = Path(d) / "invites.json", Path(d) / "code.txt"
        clock = Clock()
        runner, url, point = await serve(False, clock, invites=mp.InviteBook(path, clock))
        try:
            async with http.post(f"{url}/m/{T1}", data=b"x", headers=bearer(CODE_A)) as r:
                check("邀请码文件还不存在:谁都进不来", r.status == 401)
            rc, text = run_cli("invite", "--file", str(path), "add", "jet 的电脑", "--out", str(out))
            code = out.read_text().strip()
            SECRETS_IN_TESTS.append(code)
            check("发邀请码:写到文件里,屏幕上不显示它", rc == 0 and mp.INVITE_RE.match(code) is not None and code not in text)
            check("……两个文件都只有自己能读", (path.stat().st_mode & 0o077) == 0 and (out.stat().st_mode & 0o077) == 0)
            check("……碰头点的文件里只有哈希和名字,没有邀请码", code not in path.read_text() and "jet 的电脑" in path.read_text())
            rc, shown = run_cli("invite", "--file", str(path), "add", "朋友")
            code2 = next(w for w in shown.split() if w.startswith("aacinv1."))
            SECRETS_IN_TESTS.append(code2)
            check("发邀请码:不给 --out 就显示一次", rc == 0 and mp.INVITE_RE.match(code2) is not None)
            rc, listing = run_cli("invite", "--file", str(path), "list")
            check("list:有名字和状态,没有邀请码", rc == 0 and "jet 的电脑" in listing and "朋友" in listing
                  and listing.count("有效") == 2 and "aacinv1" not in listing)
            clock.shift += 2                                   # 文件每秒最多看一次
            async with http.post(f"{url}/m/{T1}", data=b"x", headers=bearer(code)) as r:
                check("新发的邀请码不用重启服务就能用", r.status == 204)

            listen, dial = f"{url}/r/{T2}?role=listen", f"{url}/r/{T2}?role=dial"
            other_listen, other_dial = f"{url}/r/{T1}?role=listen", f"{url}/r/{T1}?role=dial"

            async def closed_within(ws, seconds: float) -> bool:
                try:
                    msg = await ws.receive(timeout=seconds)
                except asyncio.TimeoutError:
                    return False
                return msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSING, aiohttp.WSMsgType.CLOSED)

            async def long_poll() -> int:
                async with http.get(f"{url}/m/{T2}?wait=20", headers=bearer(code)) as r:
                    return r.status

            pc = await http.ws_connect(listen, headers=bearer(code))
            await asyncio.sleep(0.05)
            phone = await http.ws_connect(dial, headers=bearer(code))
            await phone.send_bytes(b"before")
            relayed = (await pc.receive(timeout=2)).data == b"before"
            spare = await http.ws_connect(listen, headers=bearer(code))            # 电脑端多等着的一条,还没对接
            friend_pc = await http.ws_connect(other_listen, headers=bearer(code2))
            await asyncio.sleep(0.05)
            friend_phone = await http.ws_connect(other_dial, headers=bearer(code2))
            waiting_for_mail = asyncio.ensure_future(long_poll())
            await asyncio.sleep(0.1)
            # 作废。**之后不再发任何请求、任何消息**:服务要自己发现(真实情况就是这样 —— 没有人会来"提醒"它)
            t0 = time.monotonic()
            rc, _ = run_cli("invite", "--file", str(path), "revoke", "jet 的电脑")
            cut = await asyncio.gather(closed_within(pc, 4), closed_within(phone, 4), closed_within(spare, 4))
            check("作废以后:正连着的中继两头都被断开,不用等下一条消息", rc == 0 and relayed and cut[:2] == [True, True], str(cut))
            check("……等着手机的那条电脑端连接也被断开", cut[2])
            check("……都在两三秒之内", time.monotonic() - t0 < 3.5, f"{time.monotonic() - t0:.1f}s")
            try:
                status = await asyncio.wait_for(waiting_for_mail, 4)
            except asyncio.TimeoutError:
                status = -1                                                        # 还在等:没有被叫醒
            check("……正等着信的请求马上结束,答 401", status == 401, str(status))
            await friend_phone.send_bytes(b"still-here")
            check("……别人的邀请码、别人正连着的中继不受影响", (await friend_pc.receive(timeout=2)).data == b"still-here")
            async with http.get(f"{url}/m/{T1}", headers=bearer(code)) as r:
                check("作废以后:信箱进不来", r.status == 401)
            await pc.close(); await phone.close(); await spare.close()
            check("作废以后:不能再来等手机", await ws_status(http, listen, code) == 401)

            # 手机和电脑用的是两个不同的邀请码时:作废手机的那个,这条中继也要断
            rc, _ = run_cli("invite", "--file", str(path), "add", "借出去的手机", "--out", str(out))
            code3 = out.read_text().strip()
            SECRETS_IN_TESTS.append(code3)
            await asyncio.sleep(1.5)                                               # 等服务读到新名单
            lent_pc = await http.ws_connect(listen, headers=bearer(code2))
            await asyncio.sleep(0.05)
            lent_phone = await http.ws_connect(dial, headers=bearer(code3))
            await lent_phone.send_bytes(b"lent")
            lent_ok = (await lent_pc.receive(timeout=2)).data == b"lent"
            run_cli("invite", "--file", str(path), "revoke", "借出去的手机")
            cut = await asyncio.gather(closed_within(lent_pc, 4), closed_within(lent_phone, 4))
            check("作废手机那一头的邀请码:这条中继同样被断开", lent_ok and cut == [True, True], str(cut))
            await friend_phone.send_bytes(b"again")
            check("……朋友那条仍然不受影响", (await friend_pc.receive(timeout=2)).data == b"again")
            for w in (lent_pc, lent_phone, friend_pc, friend_phone):
                await w.close()
            async with http.get(f"{url}/m/{T1}", headers=bearer(code2)) as r:
                check("别人的邀请码不受影响", r.status == 200)
            rc, text = run_cli("invite", "--file", str(path), "revoke", "没有这个人")
            check("作废一个不存在的:报错,文件不变", rc == 1 and run_cli("invite", "--file", str(path), "list")[1].count("有效") == 1)
            check("每小时的计数里有'邀请码作废断开的连接'", "邀请码作废断开的连接 5" in (point.summary() or ""), str(point.counts))
            path.unlink()
            clock.shift += 2
            async with http.get(f"{url}/m/{T1}", headers=bearer(code2)) as r:
                check("邀请码文件没了:谁都进不来(宁可关着)", r.status == 401)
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
        await invites_gate(http)
        await relay_pipe(http)
        await invite_file(http)
    logged = "\n".join(capture.lines)
    check("日志里没有来访地址、信箱名、信的内容、邀请码(最详细的级别也没有)",
          capture.lines != [] and not any(s in logged for s in ["198.51", "203.0", "127.0.0.1", T1[:8], T2[:8], "sealed", "junk",
                                                                 "hello-from", "aacinv1"] + SECRETS_IN_TESTS))
    if FAILED:
        print(f"❌ 碰头点自检:{len(FAILED)} 项没过:{FAILED}")
        return 1
    print(f"✅ 碰头点自检:{COUNT} 项全过")
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
