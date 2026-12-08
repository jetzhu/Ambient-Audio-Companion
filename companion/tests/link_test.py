"""直连(aac_companion/link)的测试:不出本机,不需要真的碰头点 / STUN / 模型服务。

1. 封信、直连码、路径检查、公网地址这些纯逻辑。封信用的样本和手机端单元测试(LinkProtocolTest.kt)是同一组:
   两边任何一边改了格式,有一边的测试就会失败。
2. 整条链路:一个假的碰头点 + 一个假的模型服务 + 直连服务 + 一个扮手机的客户端(aiortc),都在本机回环上,
   真的建一条 WebRTC 数据通道,发一个 chat 请求,看应答。

跑法:
    cd companion
    .venv/bin/python -m tests.link_test
"""
from __future__ import annotations

import asyncio
import json
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

try:
    from aiohttp import web
    from aiortc import RTCPeerConnection, RTCSessionDescription
except ImportError as exc:  # 没装直连的依赖:说清楚,不算失败
    print(f"跳过直连测试:没有装 {exc.name}(pip install -r requirements.txt)")
    sys.exit(0)

from aac_companion.link import dcproto as P
from aac_companion.link import linkcode
from aac_companion.link.netutil import advertise_public_address, candidate_summary, stun_reported_private
from aac_companion.link.sealing import Pairing, SealError
from aac_companion.link.service import LinkService, LinkSettings, check_path, load_or_create_secret, load_settings

# 固定的测试密钥(字节 0..31),不是任何真实配对的密钥
SECRET = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
OFFER_TOPIC = "86fa1aa7f1d909956680a1b492650d8cf8428ba5"
SID = "00112233445566778899aabbccddeeff"
ANSWER_TOPIC = "869aeed6abb72fe7d00b7751087badab08b6c77b"
TS = 1796700000.0
ANSWER_BLOB = bytes.fromhex(
    "01013c6ba228e8ba9793daaeb9e9c49e12db32e313fa76c04621144f7c45bf5dd2e236ba77a1c83784bcc5a375678f8916b4f4"
    "1207827775a9bde5022c323691b4a9ae782ae39838bc009205ab7922df8a072503e421b2d63e26896ee5924251561d80dd8f"
    "a82a9b99ed85b87bc9f720399490b1054079d2190111fd770c54902a260b70d71e8111a1ceb44aa3a7fe97ad81490515904f"
    "9ace97dc8a30186b2d4f71dcbd5b3b85818dba920816791006974046a8"
)
TOKEN = "test-token"

passed = 0


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        raise AssertionError(what)
    passed += 1
    print(f"  ok  {what}")


def raises(fn, exc=SealError) -> bool:
    try:
        fn()
    except exc:
        return True
    return False


def test_pure() -> None:
    print("封信")
    p = Pairing(SECRET, now=lambda: TS + 0.5)
    check("信箱名和手机端一致", p.offer_topic == OFFER_TOPIC and p.answer_topic(SID) == ANSWER_TOPIC)
    opened = p.open("answer", ANSWER_TOPIC, ANSWER_BLOB, expect_sid=SID)
    check("样本打得开", opened["sid"] == SID and "192.0.2.7 3480 typ host" in opened["sdp"])
    check("同一封信第二次不收(重放)", raises(lambda: p.open("answer", ANSWER_TOPIC, ANSWER_BLOB, expect_sid=SID)))
    check("过期的不收", raises(lambda: Pairing(SECRET, now=lambda: TS + 121).open("answer", ANSWER_TOPIC, ANSWER_BLOB)))
    check("放错信箱的不收", raises(lambda: Pairing(SECRET, now=lambda: TS).open("answer", OFFER_TOPIC, ANSWER_BLOB)))
    check("别的连接的回信不收", raises(lambda: Pairing(SECRET, now=lambda: TS).open("answer", ANSWER_TOPIC, ANSWER_BLOB, "ff" * 16)))
    flipped = bytearray(ANSWER_BLOB)
    flipped[-20] ^= 1
    check("被改过的不收", raises(lambda: Pairing(SECRET, now=lambda: TS).open("answer", ANSWER_TOPIC, bytes(flipped))))
    other = Pairing("BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc", now=lambda: TS)
    check("别人的密钥打不开", raises(lambda: other.open("answer", ANSWER_TOPIC, ANSWER_BLOB)))
    a, b = Pairing(SECRET), Pairing(SECRET)
    sid = a.new_sid()
    check("自己封的自己打得开", b.open("offer", b.offer_topic, a.seal("offer", a.offer_topic, sid, "v=0\r\n"))["sid"] == sid)

    print("直连码")
    code = linkcode.make("https://example.org/aac-mailbox/", SECRET, ["stun:example.org:3478"])
    info = linkcode.parse(code)
    check("来回一致", info == {"m": "https://example.org/aac-mailbox", "s": SECRET, "t": ["stun:example.org:3478"]})
    check("开头是 aaclink1.", code.startswith("aaclink1.") and "=" not in code)
    check("太短的密钥不行", raises(lambda: linkcode.make("https://example.org/x", "AAAA", []), SealError))
    check("不是直连码的认得出来", raises(lambda: linkcode.parse("https://example.org"), ValueError))

    print("配对密钥的存取")
    with tempfile.TemporaryDirectory() as d:
        first = load_or_create_secret(Path(d))
        check("第一次生成,之后一直是同一个", load_or_create_secret(Path(d)) == first and len(first) >= 43)
        check("密钥文件只有自己能读", (Path(d) / "link_secret.txt").stat().st_mode & 0o077 == 0)
        check("没配碰头点时说清楚", raises(lambda: load_settings(Path(d), env={}), ValueError))
        s = load_settings(Path(d), env={"AAC_LINK_MAILBOX": "https://example.org/aac-mailbox/", "AAC_LINK_STUN": "stun:a:3478, stun:b:3478"})
        check("从环境变量读配置", s.mailbox == "https://example.org/aac-mailbox" and s.stun == ["stun:a:3478", "stun:b:3478"]
              and s.upstream == "http://127.0.0.1:11434" and s.link_port is None)
        check("直连码里是同一个密钥", linkcode.parse(s.link_code())["s"] == first)

    print("只转发允许的路径")
    allow = ["/v1/"]
    check("正常的路径可以", check_path("/v1/chat/completions", allow) is None and check_path("/v1/models?x=1", allow) is None)
    for bad in ["/admin", "/v1/../admin", "/v1/%2e%2e/admin", "//evil.example/v1/", "http://evil.example/v1/x",
                "/v1/a b", "/v1//x", "/v1/x#y", "/v1\\x", "v1/x", "/v1/%00"]:
        check(f"不可以: {bad}", check_path(bad, allow) is not None)

    print("公网地址")
    sdp = "\r\n".join([
        "v=0",
        "a=candidate:1 1 udp 2130706431 192.168.1.20 3480 typ host",
        "a=candidate:2 1 udp 1694498815 192.168.1.1 3480 typ srflx raddr 192.168.1.20 rport 3480",
        "",
    ])
    check("认得出 STUN 报回来的是内网地址", stun_reported_private(sdp))
    out, summary = advertise_public_address(sdp, "192.168.1.20", "203.0.113.9", 3480)
    check("加上公网地址 + 转发的端口,去掉内网的 STUN 应答",
          "203.0.113.9 3480 typ srflx" in out and "192.168.1.1 3480" not in out
          and summary == {"added": [(3480, "forwarded")], "dropped": 1})
    check("日志用的摘要不带地址", candidate_summary(out) == "host=1 srflx=1")


# ---------------------------------------------------------------- 整条链路(本机回环)

def make_mailbox() -> web.Application:
    """假的碰头点:POST 放一封,GET 取一封(没有就等一会儿)。"""
    boxes: dict[str, asyncio.Queue] = {}

    async def post(request: web.Request) -> web.Response:
        boxes.setdefault(request.match_info["topic"], asyncio.Queue()).put_nowait(await request.read())
        return web.Response(status=204)

    async def get(request: web.Request) -> web.Response:
        q = boxes.setdefault(request.match_info["topic"], asyncio.Queue())
        try:
            blob = await asyncio.wait_for(q.get(), timeout=min(float(request.query.get("wait", "0")), 3))
        except asyncio.TimeoutError:
            return web.Response(status=204)
        return web.Response(body=blob, content_type="application/octet-stream")

    app = web.Application()
    app.router.add_post("/m/{topic}", post)
    app.router.add_get("/m/{topic}", get)
    return app


def make_model() -> web.Application:
    """假的模型服务:要 Bearer token,把用户的话原样答回来。"""
    async def chat(request: web.Request) -> web.Response:
        if request.headers.get("Authorization") != f"Bearer {TOKEN}":
            return web.json_response({"error": "unauthorized"}, status=401)
        body = await request.json()
        said = body["messages"][-1]["content"]
        return web.json_response({"choices": [{"message": {"role": "assistant", "content": f"收到:{said}"}}]})

    async def secret_page(_request: web.Request) -> web.Response:
        return web.Response(text="不该被看到")

    app = web.Application()
    app.router.add_post("/v1/chat/completions", chat)
    app.router.add_get("/admin", secret_page)
    return app


async def serve(app: web.Application) -> tuple[web.AppRunner, str]:
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    return runner, f"http://127.0.0.1:{port}"


class Phone:
    """扮手机:和 App 里的 DirectLink.kt 做同样的事。"""

    def __init__(self, code: str, http):
        info = linkcode.parse(code)
        self.mailbox, self.pairing, self.http = info["m"], Pairing(info["s"]), http
        self.pc = RTCPeerConnection()
        self.pending: dict[int, asyncio.Queue] = {}
        self.rid = 0

    async def connect(self) -> None:
        self.dc = self.pc.createDataChannel(P.LABEL, ordered=True)
        opened = asyncio.Event()
        self.dc.on("open", opened.set)

        @self.dc.on("message")
        def on_message(message) -> None:
            mtype, rid, payload = P.parse(message)
            if rid in self.pending:
                self.pending[rid].put_nowait((mtype, payload))

        await self.pc.setLocalDescription(await self.pc.createOffer())
        sid = self.pairing.new_sid()
        topic = self.pairing.offer_topic
        async with self.http.post(f"{self.mailbox}/m/{topic}", data=self.pairing.seal("offer", topic, sid, self.pc.localDescription.sdp)) as r:
            assert r.status == 204
        answer_topic = self.pairing.answer_topic(sid)
        async with self.http.get(f"{self.mailbox}/m/{answer_topic}", params={"wait": "3"}) as r:
            if r.status != 200:
                raise RuntimeError("电脑端没有回应")
            answer = self.pairing.open("answer", answer_topic, await r.read(), expect_sid=sid)
        await self.pc.setRemoteDescription(RTCSessionDescription(sdp=answer["sdp"], type="answer"))
        await asyncio.wait_for(opened.wait(), timeout=10)

    async def request(self, method: str, path: str, headers: dict, body: bytes = b"") -> tuple[int, bytes]:
        self.rid += 1
        rid, q = self.rid, asyncio.Queue()
        self.pending[rid] = q
        self.dc.send(P.frame_json(P.REQ_HEAD, rid, {"method": method, "path": path, "headers": headers}))
        for piece in P.chunks(body):
            self.dc.send(P.frame(P.REQ_BODY, rid, piece))
        self.dc.send(P.frame(P.REQ_END, rid))
        status, out = 0, b""
        while True:
            mtype, payload = await asyncio.wait_for(q.get(), timeout=10)
            if mtype == P.RES_HEAD:
                status = json.loads(payload)["status"]
            elif mtype == P.RES_BODY:
                out += payload
            elif mtype == P.RES_END:
                return status, out
            elif mtype == P.RES_ERROR:
                raise RuntimeError(json.loads(payload)["error"])


async def test_end_to_end() -> None:
    import aiohttp

    print("整条链路(本机回环:假碰头点 + 假模型服务 + 直连服务 + 扮手机的客户端)")
    mailbox_runner, mailbox_url = await serve(make_mailbox())
    model_runner, model_url = await serve(make_model())
    settings = LinkSettings(mailbox=mailbox_url, secret=SECRET, upstream=model_url, ice_skip=[], gather_timeout=1.0)
    service = LinkService(settings)
    service_task = asyncio.ensure_future(service.run())
    await asyncio.wait_for(service.ready.wait(), timeout=5)
    try:
        async with aiohttp.ClientSession() as http:
            phone = Phone(settings.link_code(), http)
            await phone.connect()
            check("数据通道建起来了", phone.dc.readyState == "open")

            chat = json.dumps({"model": "test", "messages": [{"role": "user", "content": "你好"}]}).encode()
            headers = {"content-type": "application/json", "authorization": f"Bearer {TOKEN}"}
            status, body = await phone.request("POST", "/v1/chat/completions", headers, chat)
            check("chat 请求经直连到了模型服务,应答回来了",
                  status == 200 and json.loads(body)["choices"][0]["message"]["content"] == "收到:你好")

            big = json.dumps({"model": "test", "messages": [{"role": "user", "content": "长" * 60_000}]}).encode()
            status, body = await phone.request("POST", "/v1/chat/completions", headers, big)
            check(f"{len(big) // 1024} KB 的请求分片过去、应答分片回来,内容完整",
                  status == 200 and json.loads(body)["choices"][0]["message"]["content"] == "收到:" + "长" * 60_000)

            status, _ = await phone.request("POST", "/v1/chat/completions", {"content-type": "application/json"}, chat)
            check("没带 key:模型服务的 401 原样回来", status == 401)
            status, body = await phone.request("GET", "/admin", {})
            check("/v1/ 之外的路径不转发(403)", status == 403 and b"\xe4\xb8\x8d\xe8\xaf\xa5" not in body)
            status, _ = await phone.request("DELETE", "/v1/models", {})
            check("GET / POST 之外的方法不转发(405)", status == 405)
            status, _ = await phone.request("POST", "/v1/chat/completions", headers, b"x" * (2 * 1024 * 1024 + 1))
            check("太大的请求体不转发(413)", status == 413)

            # 密钥不对的"手机":电脑端打不开它的 offer,不会回应
            wrong = linkcode.make(mailbox_url, "BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc", [])
            stranger = Phone(wrong, http)
            try:
                await stranger.connect()
                refused = False
            except RuntimeError:
                refused = True
            finally:
                await stranger.pc.close()
            check("密钥不对的连不上", refused)

            await phone.pc.close()
            await asyncio.sleep(0.3)
            check("手机断开之后,电脑端把这条连接收掉", len(service.sessions) == 0)
    finally:
        service_task.cancel()
        try:
            await service_task
        except asyncio.CancelledError:
            pass
        await mailbox_runner.cleanup()
        await model_runner.cleanup()


def main() -> None:
    test_pure()
    asyncio.run(test_end_to_end())
    print(f"✅ 直连测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
