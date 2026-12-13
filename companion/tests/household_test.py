"""几个人共用一台电脑,第 1 段(身份和排队):成员和设备、每台设备一把钥匙、前门、直连转给前门、旧配置迁移、排队。

跑法:
    cd companion
    .venv/bin/python tests/household_test.py

全在临时目录里,不碰 companion/data。整条链路那一节在本机回环上起:真的碰头点(meeting-point/)、假模型服务、
前门(真的 HTTPS)、直连服务、扮手机的客户端。
"""
from __future__ import annotations

import asyncio
import json
import os
import socket
import sys
import tempfile
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aiohttp import web  # noqa: E402

from aac_companion.household import (LEGACY_LINK, LEGACY_TOKEN, Registry, device_id_of,  # noqa: E402
                                     http_token_of)
from aac_companion.workqueue import BULK, FRESH, LIVE, Busy, WorkQueue  # noqa: E402

# 固定的测试钥匙(字节 0..31),和直连测试同一个;推出来的值手机端的单元测试也用(两头必须一样)
KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
KEY_DEVICE_ID = "d553386e1af0100fd3200b5617100552"
KEY_HTTP_TOKEN = "v36Ma36TYt8ilWiyx_gcKf-mnCjAkwry8m4LV_TP_3M"

passed = 0


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def raises(fn, exc=ValueError) -> bool:
    try:
        fn()
    except exc:
        return True
    return False


def tmpdir() -> Path:
    return Path(tempfile.mkdtemp(prefix="aac-household-"))


# ---------------------------------------------------------------- 钥匙推出来的东西

def test_keys() -> None:
    print("设备钥匙")
    check("设备 id 是固定的推导(和手机端同一组样本)", device_id_of(KEY) == KEY_DEVICE_ID)
    check("HTTPS 上的 token 是固定的推导(和手机端同一组样本)", http_token_of(KEY) == KEY_HTTP_TOKEN)
    check("token 和设备 id 不是一回事(标签不同)", KEY_HTTP_TOKEN != KEY_DEVICE_ID and len(KEY_HTTP_TOKEN) == 43)
    check("太短的钥匙不收", raises(lambda: device_id_of("AAECAw")))


# ---------------------------------------------------------------- 名单

def test_registry() -> None:
    print("成员和设备名单")
    d = tmpdir()
    (d / "paired.json").write_text(json.dumps({"devices": [
        {"token": "old-pin-token", "device_name": "旧手机", "paired_at_iso": "2026-12-01T00:00:00+00:00"}]}))
    (d / "link_secret.txt").write_text(KEY + "\n")
    reg = Registry(d, computer_name="测试电脑")
    check("升级:自动建一个成员,名字取电脑的名字", [p.name for p in reg.people.values()] == ["测试电脑"])
    kinds = sorted(x.kind for x in reg.devices.values())
    check("升级:PIN 配对的 token 和共用的直连密钥都成了他名下的旧式设备", kinds == [LEGACY_LINK, LEGACY_TOKEN])
    check("旧的 PIN token 照旧认", reg.device_by_token("old-pin-token") is not None)
    check("共用直连密钥那台的设备 id 和手机算的一样", KEY_DEVICE_ID in reg.devices)
    check("共用直连密钥那台在 HTTPS 上也认(从钥匙推出来的 token)", reg.device_by_token(KEY_HTTP_TOKEN) is not None)
    check("名单文件只有自己能读",
          all((d / n).stat().st_mode & 0o077 == 0 for n in ("people.json", "devices.json")))
    again = Registry(d, computer_name="别的名字")
    check("第二次打开不再迁移(还是一个成员)", len(again.people) == 1)

    mom = reg.add_person("妈妈")
    check("同名的成员不能加两次", raises(lambda: reg.add_person("妈妈")))
    phone, key = reg.add_device(mom.id, "妈妈的手机")
    check("新设备的 id 从它的钥匙推出来", phone.id == device_id_of(key))
    who = reg.device_by_token(http_token_of(key))
    check("按 token 认出设备和成员", who is not None and who[0].id == phone.id and who[1].name == "妈妈")
    check("不认识的 token 不认", reg.device_by_token("x" * 43) is None and reg.device_by_token(None) is None)

    other = Registry(d)          # 另一个进程(比如正在跑的前门)
    check("另一个进程也认这台新设备", other.device_by_token(http_token_of(key)) is not None)
    time.sleep(0.01)
    reg.revoke_device(phone.id)
    check("作废以后:另一个进程马上也不认了(按文件修改时间重读)", other.device_by_token(http_token_of(key)) is None)
    check("……按 id 也不认", other.device_by_id(phone.id) is None)
    check("作废的设备不在碰头点上等着", phone.id not in [x.id for x in other.link_devices()])

    kid, kid_key = reg.add_device(reg.add_person("孩子").id, "孩子的手机")
    p, n = reg.remove_person(kid.person)
    check("去掉一个成员:这个成员的设备一起作废", n == 1 and reg.device_by_token(http_token_of(kid_key)) is None)
    check("……别人的设备不受影响", reg.device_by_token("old-pin-token") is not None)
    check("按名字或编号找成员", reg.find_person("妈妈") is not None and reg.find_person(mom.id[:6]) is not None
          and reg.find_person("不存在") is None)

    fresh = Registry(tmpdir(), computer_name="新电脑")
    check("没有旧配置也建一个成员(只有一部手机的人升级以后没有感觉)",
          len(fresh.people) == 1 and not fresh.devices)


# ---------------------------------------------------------------- 排队

async def test_queue() -> None:
    print("排队")
    q = WorkQueue(max_waiting=6, max_per_person=3)
    order: list[str] = []
    gate = threading.Event()

    def job(name, wait=False):
        def run():
            if wait:
                gate.wait(5)
            order.append(name)
            return name
        return run

    # 先占住工作线程,好让后面的都排着
    first = asyncio.ensure_future(q.run("a", BULK, job("a-block", wait=True)))
    await asyncio.sleep(0.05)
    tasks = [asyncio.ensure_future(q.run("a", FRESH, job(f"a{i}"))) for i in range(3)]
    await asyncio.sleep(0)
    tasks.append(asyncio.ensure_future(q.run("b", FRESH, job("b0"))))
    await asyncio.sleep(0)
    tasks.append(asyncio.ensure_future(q.run("b", LIVE, job("b-live"))))
    await asyncio.sleep(0.05)
    check("排着的数字对", q.waiting() == 5 and q.stats()["by_person"]["a"]["fresh"]["waiting"] == 3)
    try:
        await q.run("a", BULK, job("too-many"))
        busy = None
    except Busy as exc:
        busy = exc
    check("一个人排太多:说过会儿再来,带着大概的秒数", busy is not None and busy.retry_after >= 2)
    gate.set()
    await asyncio.gather(first, *tasks)
    check("有人等着的(live)先做;同一档里按成员轮流,不是先到先得",
          order == ["a-block", "b-live", "a0", "b0", "a1", "a2"])

    def boom():
        raise RuntimeError("坏了")
    try:
        await q.run("a", FRESH, boom)
        err = None
    except RuntimeError as exc:
        err = exc
    check("任务自己的错交给等它的人,队列照常", err is not None and await q.run("a", FRESH, job("ok")) == "ok")
    await q.close()


# ---------------------------------------------------------------- 前门(进程内)

class FakeModel:
    """假模型服务(在自己的线程里跑):把用户的话答回来,并记下收到了哪些头。"""

    def __init__(self):
        self.headers: list[dict] = []
        self.url = ""
        self._ready = threading.Event()
        threading.Thread(target=self._run, daemon=True).start()
        self._ready.wait(5)

    def _run(self):
        async def chat(request: web.Request) -> web.Response:
            self.headers.append({k.lower(): v for k, v in request.headers.items()})
            body = await request.json()
            return web.json_response({"choices": [{"message": {"content": "收到:" + body["messages"][-1]["content"]}}]})

        async def main():
            app = web.Application()
            app.router.add_post("/v1/chat/completions", chat)
            app.router.add_get("/admin", lambda r: web.Response(text="不该被看到"))
            runner = web.AppRunner(app, access_log=None)
            await runner.setup()
            site = web.TCPSite(runner, "127.0.0.1", 0)
            await site.start()
            self.url = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}"
            self._ready.set()
            await asyncio.Event().wait()

        asyncio.run(main())


def test_frontdoor(model: FakeModel) -> None:
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.server import LINK_AUTH_HEADER, LINK_DEVICE_HEADER, create_app

    print("前门")
    d = tmpdir()
    os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = model.url
    cfg = load(d)
    reg = Registry(d, computer_name="测试电脑")
    mom = reg.add_person("妈妈")
    phone, key = reg.add_device(mom.id, "妈妈的手机")
    app = create_app(cfg, registry=reg)
    c = TestClient(app)
    auth = {"Authorization": f"Bearer {http_token_of(key)}"}
    link_auth = (d / "frontdoor-link.txt").read_text().strip()

    r = c.get("/v1/whoami", headers=auth)
    check("whoami:电脑的名字和成员的名字", r.status_code == 200 and r.json()["person"] == "妈妈"
          and r.json()["computer"] == cfg.name and r.json()["legacy_key"] is False)
    check("没带钥匙:401", c.get("/v1/whoami").status_code == 401)
    check("请求里自称是谁不算数(只认钥匙)",
          c.get("/v1/whoami", headers={LINK_DEVICE_HEADER: phone.id}).status_code == 401)

    chat = {"model": "m", "messages": [{"role": "user", "content": "你好"}]}
    r = c.post("/v1/chat/completions", headers=auth, json=chat)
    check("模型请求经前门转给模型服务", r.status_code == 200 and r.json()["choices"][0]["message"]["content"] == "收到:你好")
    check("设备的钥匙不往模型服务传", "authorization" not in model.headers[-1])
    check("名单外的路径不转(404)", c.get("/v1/../admin", headers=auth).status_code in (404, 401)
          and c.get("/v1/admin", headers=auth).status_code == 404)

    # ---- 设备码 15 分钟内要用上 ----
    fresh, fkey = reg.add_device(mom.id, "妈妈的平板", claim_within_s=900)
    check("新发的码:还没人用时也认(在时限里)", reg.device_by_token(http_token_of(fkey)) is not None and fresh.claim_by is not None)
    r = c.get("/v1/whoami", headers={"Authorization": f"Bearer {http_token_of(fkey)}"})
    reg.refresh(force=True)
    check("第一次连上来:不再有时限", r.status_code == 200 and reg.devices[fresh.id].claim_by is None)
    stale, skey = reg.add_device(mom.id, "妈妈的旧手机", claim_within_s=900)
    data = json.loads((d / "devices.json").read_text())
    for x in data["devices"]:
        if x["id"] == stale.id:
            x["claim_by"] = time.time() - 1                 # 假装 15 分钟过去了
    (d / "devices.json").write_text(json.dumps(data))
    reg.refresh(force=True)
    check("到时没人用:前门不认", c.get("/v1/whoami", headers={"Authorization": f"Bearer {http_token_of(skey)}"}).status_code == 401)
    check("……也不在碰头点上替它等着", stale.id not in [x.id for x in reg.link_devices()])
    data["devices"][0]["future_field"] = 1                  # 新版本多写的字段,老版本读得了
    (d / "devices.json").write_text(json.dumps(data))
    check("名单里多了不认识的字段也读得了", Registry(d).device_by_token(http_token_of(key)) is not None)

    from aac_companion import admin
    wait = reg.add_device(mom.id, "等着的手机", claim_within_s=900)[0]
    calls = []

    def fake_sleep(_s):
        calls.append(1)
        if len(calls) == 2:
            Registry(d).mark_claimed(wait.id)                # 另一个进程(前门)认出了它
    check("pair 等到手机连上来", admin.wait_claimed(reg, wait.id, sleep=fake_sleep) == "claimed" and len(calls) == 2)
    gone = reg.add_device(mom.id, "作废的手机", claim_within_s=900)[0]
    Registry(d).revoke_device(gone.id)
    check("pair 等着时码在别处作废了", admin.wait_claimed(reg, gone.id, sleep=lambda _s: None) == "revoked")
    short = reg.add_device(mom.id, "过期的手机", claim_within_s=0.05)[0]
    check("pair 等到时限", admin.wait_claimed(reg, short.id, sleep=lambda _s: time.sleep(0.03)) == "expired")

    import io
    two = Registry(tmpdir(), computer_name="两人电脑")
    a, b = two.add_person("甲"), two.add_person("乙")       # 加上升级时自动建的「两人电脑」,一共 3 个
    check("pair:好几个成员时按数字选", admin.pick_person(two, None, io.StringIO("x\n3\n"), io.StringIO()).id == b.id)
    newp = admin.pick_person(two, None, io.StringIO("n\n丙\n"), io.StringIO())
    check("pair:也能当场加新成员", newp.name == "丙" and two.find_person("丙") is not None)
    one = Registry(tmpdir(), computer_name="一人电脑")      # 只有自动建的那一个
    check("pair:只有一个成员就是 ta,不用问", admin.pick_person(one, None, io.StringIO(""), io.StringIO()).name == "一人电脑")
    check("pair:给了名字就按名字找", admin.pick_person(two, "甲", io.StringIO(""), io.StringIO()).id == a.id)

    via_link = {LINK_AUTH_HEADER: link_auth, LINK_DEVICE_HEADER: phone.id}
    r = c.get("/v1/whoami", headers=via_link)
    check("直连服务转来的(本机、带对了那串字):按它认出的设备算", r.status_code == 200 and r.json()["person"] == "妈妈")
    check("那串字不对:不认", c.get("/v1/whoami", headers={**via_link, LINK_AUTH_HEADER: "0" * 64}).status_code == 401)

    wav = _wav()
    r = c.post("/v1/transcribe", headers=auth, content=wav)
    check("没有语音节点:503 engine_unavailable,不回占位的字",
          r.status_code == 503 and r.json()["error"] == "engine_unavailable" and "text" not in r.json())

    reg.revoke_device(phone.id)
    check("作废以后马上 401(HTTPS 上)", c.get("/v1/whoami", headers=auth).status_code == 401)
    check("……经直连服务转来的也 401", c.get("/v1/whoami", headers=via_link).status_code == 401)

    os.environ.pop("AAC_COMPANION_MODEL_UPSTREAM")
    d2 = tmpdir()
    reg2 = Registry(d2)
    _, key2 = reg2.add_device(next(iter(reg2.people)), "手机")
    c2 = TestClient(create_app(load(d2), registry=reg2))
    r = c2.post("/v1/chat/completions", headers={"Authorization": f"Bearer {http_token_of(key2)}"}, json=chat)
    check("这台电脑没配模型:503 no_model(说清原因)", r.status_code == 503 and r.json()["error"] == "no_model")

    # PIN 配对:配上的是一台登记在成员名下、有自己钥匙的设备
    d3 = tmpdir()
    reg3 = Registry(d3, computer_name="电脑")
    app3 = create_app(load(d3), force_pair_window=True, registry=reg3)
    pin = app3.state.pairing.current_pin()
    r = TestClient(app3).post("/v1/pair", json={"device_name": "新手机", "pin": pin})
    body = r.json()
    check("PIN 配对发下设备钥匙,token 就是从它推出来的",
          r.status_code == 200 and body["token"] == http_token_of(body["device_key"])
          and body["device_id"] == device_id_of(body["device_key"]) and body["person"] == "电脑")


def _wav() -> bytes:
    import io
    import wave
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(b"\x00\x00" * 16000)
    return buf.getvalue()


# ---------------------------------------------------------------- 整条链路:手机 → 直连 → 前门 → 模型

def _free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


async def test_link_to_frontdoor(model: FakeModel) -> None:
    import aiohttp
    import uvicorn

    from aac_companion.config import load
    from aac_companion.link import linkcode
    from aac_companion.link.service import LinkService, LinkSettings
    from aac_companion.server import create_app
    from tests.link_test import Phone, make_mailbox, serve

    print("整条链路:手机 → 直连服务 → 前门 → 模型(本机回环)")
    d = tmpdir()
    os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = model.url
    cfg = load(d)
    reg = Registry(d, computer_name="测试电脑")
    dad = reg.add_person("爸爸")
    mom = reg.add_person("妈妈")
    dad_phone, dad_key = reg.add_device(dad.id, "爸爸的手机")
    mom_phone, mom_key = reg.add_device(mom.id, "妈妈的手机")

    port = _free_port()
    server = uvicorn.Server(uvicorn.Config(create_app(cfg, registry=reg), host="127.0.0.1", port=port,
                                           log_level="warning", ssl_certfile=cfg.cert_file, ssl_keyfile=cfg.key_file))
    server_task = asyncio.ensure_future(server.serve())
    mailbox_runner, mailbox_url = await serve(make_mailbox())
    settings = LinkSettings(mailbox=mailbox_url, secret=None, upstream="http://127.0.0.1:9", ice_skip=[],
                            gather_timeout=1.0, frontdoor=f"https://127.0.0.1:{port}", frontdoor_fp=cfg.cert_fp)
    service = LinkService(settings, registry=reg)
    service_task = asyncio.ensure_future(service.run())
    for _ in range(100):
        if server.started and len(service.links) == 2:
            break
        await asyncio.sleep(0.05)
    try:
        check("直连服务替名单上每台有钥匙的设备等着", set(service.links) == {dad_phone.id, mom_phone.id})

        def code(key):
            return linkcode.make_device_code(mailbox_url, key, [], None, None, cfg.instance_id, cfg.name)

        async with aiohttp.ClientSession() as http:
            mom_dev = Phone(code(mom_key), http)
            await mom_dev.connect()
            status, body = await mom_dev.request("GET", "/v1/whoami", {})
            check("妈妈的手机经直连问「我是谁」:前门认出的是妈妈", status == 200 and json.loads(body)["person"] == "妈妈")
            status, body = await mom_dev.request("GET", "/v1/whoami", {"x-aac-device": dad_phone.id,
                                                                      "authorization": f"Bearer {http_token_of(dad_key)}"})
            check("手机在请求里冒充别的设备、带别人的 token:都不算数,还是妈妈",
                  status == 200 and json.loads(body)["person"] == "妈妈")
            chat = json.dumps({"model": "m", "messages": [{"role": "user", "content": "晚饭吃什么"}]}).encode()
            status, body = await mom_dev.request("POST", "/v1/chat/completions", {"content-type": "application/json"}, chat)
            check("模型请求走通:手机 → 直连 → 前门 → 模型",
                  status == 200 and json.loads(body)["choices"][0]["message"]["content"] == "收到:晚饭吃什么")
            check("模型服务收不到任何设备的钥匙或身份头",
                  not any(k in model.headers[-1] for k in ("authorization", "x-aac-device", "x-aac-link-auth")))

            dad_dev = Phone(code(dad_key), http)
            await dad_dev.connect()
            status, body = await dad_dev.request("GET", "/v1/whoami", {})
            check("同时连着的另一台设备:前门认出的是爸爸", status == 200 and json.loads(body)["person"] == "爸爸")

            reg.revoke_device(mom_phone.id)
            for _ in range(80):
                if mom_phone.id not in service.links and not any(s.link.device_id == mom_phone.id
                                                                 for s in service.sessions.values()):
                    break
                await asyncio.sleep(0.05)
            check("作废妈妈的手机:几秒内直连服务不再替它等着,它正连着的也断开",
                  mom_phone.id not in service.links
                  and not any(s.link.device_id == mom_phone.id for s in service.sessions.values()))
            again = Phone(code(mom_key), http)
            try:
                await again.connect()
                refused = False
            except RuntimeError:
                refused = True
            check("……再连也连不上", refused)
            status, body = await dad_dev.request("GET", "/v1/whoami", {})
            check("……爸爸的手机不受影响", status == 200 and json.loads(body)["person"] == "爸爸")
            for p in (mom_dev, dad_dev, again):
                await p.pc.close()
    finally:
        service_task.cancel()
        try:
            await service_task
        except (asyncio.CancelledError, Exception):
            pass
        server.should_exit = True
        await server_task
        await mailbox_runner.cleanup()
        os.environ.pop("AAC_COMPANION_MODEL_UPSTREAM", None)


def main() -> None:
    test_keys()
    test_registry()
    asyncio.run(test_queue())
    model = FakeModel()
    test_frontdoor(model)
    asyncio.run(test_link_to_frontdoor(model))
    print(f"✅ 共用电脑测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
