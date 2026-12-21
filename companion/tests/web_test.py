"""网页访问(web.py、webauth.py;HH-15 到 HH-21):手机设凭据、口令 + 验证器登录、抄写码一次性、试错上限、
会话(到时、登出、所有浏览器都登出、作废浏览器、关掉网页访问)、Host / Origin / X-AAC 检查、只看和问的接口、成员之间分开;
邮件验证码(设邮箱要先确认、登录时发码、一次性、发信上限、错满 5 次重来、信里没有记录内容);
通行密钥(手机给码才能加、来源 / RP / 本人验证 / 签名 / 计数 / 重放都核、手机上删、关掉网页访问就用不了;用软件钥匙模拟)。
模型是假的,不连真的模型服务;发信用本机的假邮件服务(tests/smtp_sink.py),什么都不往外发。

跑法:cd companion && .venv/bin/python -m tests.web_test
全在临时目录里,不碰 companion/data。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from aac_companion import webauth as wa  # noqa: E402
from tests.recordtools_test import T0, capture, item, note  # noqa: E402

passed = 0
HOST = "localhost:8770"


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def b64(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def auth_of(password: str, salt: str, kdf: dict) -> str:
    """和网页(app.js)、手机算法一样:PBKDF2 → HMAC(…, "aac-web-login")。"""
    key = hashlib.pbkdf2_hmac("sha256", password.encode(), base64.urlsafe_b64decode(salt + "=" * (-len(salt) % 4)), kdf["iter"], 32)
    return b64(hmac.new(key, b"aac-web-login", hashlib.sha256).digest())


def test_units() -> None:
    print("凭据的小件")
    c = wa.new_code()
    check("新抄写码:5 组 4 个字符,校验位对", len(c) == 24 and c.count("-") == 4 and wa.normalize_code(c) is not None)
    check("抄的时候写小写、空格、O/I/L 也认", wa.normalize_code(c.lower().replace("-", " ").replace("0", "o").replace("1", "l")) == c.replace("-", ""))
    bad = c[:-1] + ("0" if c[-1] != "0" else "1")
    check("抄错一个字符:校验位不对", wa.normalize_code(bad) is None)
    # RFC 6238 附录 B:密钥 "12345678901234567890",T=59 → 94287082(取后 6 位)
    secret = base64.b32encode(b"12345678901234567890").decode()
    check("TOTP 和 RFC 6238 的例子一致", wa.totp_at(secret, 59 // 30) == "287082" and wa.totp_at(secret, 1111111109 // 30) == "081804")
    check("浏览器名", wa.browser_name("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/131.0 Safari/537.36") == "Chrome · Linux")

    clock = [1_000_000.0]
    a = wa.WebAuth(Path(tempfile.mkdtemp(prefix="aac-wa-")), now=lambda: clock[0])
    check("没错过:不用等", a.wait_s("p:x") == 0)
    a.failed("p:x")
    check("错 1 次:等 3 秒", 3 <= a.wait_s("p:x") <= 4)
    a.failed("p:x")
    check("再错:6 秒", 6 <= a.wait_s("p:x") <= 7)
    check("节奏:3、6、12、24、48、96、120、120", [wa.pause_after(n) for n in range(1, 9)] == [3, 6, 12, 24, 48, 96, 120, 120])
    for _ in range(30):
        a.failed("p:x")
    check("最多 120 秒", 119 <= a.wait_s("p:x") <= 121)
    clock[0] += 121
    check("等够了就能再试", a.wait_s("p:x") == 0)
    a.succeeded("p:x")
    check("对了一次就清零", a.wait_s("p:x") == 0)

    a.save("p1", a.load("p1"))
    raw = (a.dir / "p1.sealed").read_text()
    check("凭据文件是封着的、只有自己能读", "enabled" not in raw and oct((a.dir / "p1.sealed").stat().st_mode)[-3:] == "600")
    secret = a.totp_start("p1")
    check("验证器:码不对就不启用", not a.totp_confirm("p1", "000000") or wa.totp_at(secret, int(clock[0] // 30)) == "000000")
    check("验证器:码对了才启用", a.totp_confirm("p1", wa.totp_at(secret, int(clock[0] // 30))))
    a.set_enabled("p1", True)
    check("同一个动态码不收两次", not a.check_totp("p1", wa.totp_at(secret, int(clock[0] // 30))))
    clock[0] += 30
    check("下一个 30 秒的码收", a.check_totp("p1", wa.totp_at(secret, int(clock[0] // 30))))


def test_web() -> None:
    print("网页")
    from fastapi.testclient import TestClient

    from aac_companion import notesworker
    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.web import create_web_app

    from aac_companion.notewriter import Reply
    web_paths = []

    def fake_call(self, model, system, user, path, hard, deadline=None):
        web_paths.append(path)
        return Reply(json.dumps({"answer": "研发预算五十万 [S1]", "found": True}, ensure_ascii=False), f"pc/{model}")

    notesworker.NotesWorker.ask_call = fake_call
    notesworker.NotesWorker._model_name = lambda self: "fake-model"
    os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = "http://127.0.0.1:9"
    os.environ["AAC_COMPANION_NOTES"] = "0"
    os.environ.pop("AAC_COMPANION_MODEL_REMOTE", None)

    d = Path(tempfile.mkdtemp(prefix="aac-web-"))
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    M = {"Authorization": f"Bearer {http_token_of(mk)}"}
    D = {"Authorization": f"Bearer {http_token_of(dk)}"}
    PW = "correct horse battery staple"

    with TestClient(create_app(load(d), registry=reg)) as c:
        # ---- 妈妈在手机上设 ----
        c.post("/v1/sync/hello", headers=M, json={"settings": {"archive": "full"}})
        c.post("/v1/sync/captures", headers=M, json={"captures": [capture("c1", T0, ["研发预算五十万", "市场三十万"])]})
        c.post("/v1/sync/records", headers=M, json={"notes": [note("n1", T0, T0 + 20_000, "预算会", "定了预算",
                                                                 [item("i1", "decision", "研发五十万", T0)])], "pages": [], "links": []})
        st = c.post("/v1/web/status", headers=M).json()
        check("一开始网页访问是关着的", st["enabled"] is False and st["password"] is False)
        check("状态里带着网页登录用的名字", st.get("person") == "妈妈")
        salt = b64(os.urandom(16))
        verifier = hashlib.sha256(base64.urlsafe_b64decode(auth_of(PW, salt, wa.KDF) + "==")).hexdigest()
        codes = [wa.new_code() for _ in range(wa.CODES)]
        st = c.post("/v1/web/set", headers=M, json={
            "enabled": True, "password": {"salt": salt, "kdf": wa.KDF, "verifier": verifier},
            "codes": [wa.code_hash(wa.normalize_code(x)) for x in codes]}).json()
        check("手机设了口令和 10 个抄写码、打开了网页访问", st["enabled"] and st["password"] and st["codesLeft"] == 10)
        check("轮数不够的 KDF 不收", c.post("/v1/web/set", headers=M, json={"password": {"salt": salt, "kdf": {"name": "pbkdf2-sha256", "iter": 1000},
                                                                                       "verifier": verifier}}).status_code == 400)
        secret = c.post("/v1/web/totp/start", headers=M).json()["secret"]
        ok = c.post("/v1/web/totp/confirm", headers=M, json={"code": wa.totp_at(secret, int(time.time() // 30))}).json()["ok"]
        check("手机上启用了验证器", ok and c.post("/v1/web/status", headers=M).json()["totp"])

        web = create_web_app(c.app, 8770)
        w = TestClient(web, base_url=f"http://{HOST}")
        X = {"X-AAC": "1"}

        # ---- 外面的请求 ----
        check("别的 Host 不认(防 DNS rebinding)", TestClient(web, base_url="http://evil.example:8770").get("/").status_code == 421)
        check("POST 不带 X-AAC 不收", w.post("/api/login/start", json={"name": "妈妈"}).status_code == 403)
        check("别的网站的 Origin 不收", w.post("/api/login/start", json={"name": "妈妈"}, headers={**X, "Origin": "http://evil.example"}).status_code == 403)
        page = w.get("/")
        check("页面:不缓存、CSP 只许本机脚本、不许嵌", page.status_code == 200 and page.headers["cache-control"] == "no-store"
              and "script-src 'self'" in page.headers["content-security-policy"] and page.headers["x-frame-options"] == "DENY")
        check("没登录看不到东西", w.get("/api/me").status_code == 401 and w.post("/api/ask", headers=X, json={"question": "x"}).status_code == 401)

        # ---- 名字不对、口令不对:一样的回答 ----
        p_mom = w.post("/api/login/start", headers=X, json={"name": "妈妈"}).json()
        p_who = w.post("/api/login/start", headers=X, json={"name": "不存在的人"}).json()
        check("名字不对也给一个盐(固定的假盐),看不出成员在不在", p_mom["salt"] == salt and p_who["salt"] != salt
              and p_who == w.post("/api/login/start", headers=X, json={"name": "不存在的人"}).json() and p_who["kdf"] == wa.KDF)
        r1 = w.post("/api/login/password", headers=X, json={"name": "妈妈", "auth": auth_of("wrong", salt, wa.KDF)})
        c.app.state.webauth._fails.clear()          # 同一个地址 3 秒内不能再试;这里只比回答的样子
        r2 = w.post("/api/login/password", headers=X, json={"name": "不存在的人", "auth": "x"})
        check("口令不对和名字不对回的一样", r1.status_code == r2.status_code == 401 and r1.json() == r2.json())
        c.app.state.webauth._fails.clear()          # 试错节奏另有测试;这里接着测别的

        # ---- 口令 + 验证器 ----
        r = w.post("/api/login/password", headers=X, json={"name": "妈妈", "auth": auth_of(PW, salt, wa.KDF)})
        check("口令对了:要第二道验证", r.status_code == 200 and r.json()["factors"] == ["totp"] and "set-cookie" not in r.headers)
        pend = r.json()["pending"]
        check("动态码不对:不登录", w.post("/api/login/second", headers=X, json={"pending": pend, "totp": "000001"}).status_code == 401)
        c.app.state.webauth._fails.clear()          # 试错节奏另有测试;这里接着测别的
        step = int(time.time() // 30) + 1          # 确认时用掉了这一步,登录用下一步(前后各容一步)
        r = w.post("/api/login/second", headers=X, json={"pending": pend, "totp": wa.totp_at(secret, step)})
        check("动态码对了:登录,发会话和浏览器 cookie", r.status_code == 200 and "aac_s" in w.cookies and "aac_b" in w.cookies)
        cookie_attrs = r.headers.get_list("set-cookie") if hasattr(r.headers, "get_list") else [r.headers["set-cookie"]]
        check("cookie 脚本读不到、别的网站带不过来", all("HttpOnly" in x and "SameSite=strict" in x for x in cookie_attrs))
        me = w.get("/api/me").json()
        check("/api/me:名字、电脑、浏览器、抄写码还剩几个", me["name"] == "妈妈" and me["computer"] and me["codesLeft"] == 10
              and me["hasArchive"] and any(e["event"] == "signin_new_browser" for e in me["log"]))
        st = c.post("/v1/web/status", headers=M).json()
        check("手机上看得到新浏览器和登录记录", len(st["browsers"]) == 1 and st["log"][-1]["event"] == "signin_new_browser")

        # ---- 只看和问 ----
        r = w.post("/api/ask", headers=X, json={"question": "研发预算"})
        check("提问:回答带出处", r.status_code == 200 and r.json()["citations"][0]["text"] == "研发预算五十万")
        check("网页来问:走网页那一路(上限是手机打字的两倍)", web_paths and set(web_paths) == {"web"})
        day = w.post("/api/days", headers=X, json={"month": "2025-12"}).json()
        check("这个月哪几天有笔记", day["days"] == [{"day": "2025-12-09", "notes": 1, "digest": False}])
        dd = w.post("/api/day", headers=X, json={"day": "2025-12-09"}).json()
        check("一天的笔记和条目", dd["notes"][0]["title"] == "预算会" and dd["notes"][0]["items"][0]["text"] == "研发五十万")
        ar = w.post("/api/around", headers=X, json={"atMs": T0}).json()
        check("出处前后的原话;没有音频就说没有", [s["text"] for s in ar["sentences"]] == ["研发预算五十万", "市场三十万"] and ar["audio"] is None)
        check("没有改记录、忘掉、导出的接口", all(w.post(p, headers=X, json={}).status_code in (404, 405)
                                                for p in ("/api/forget", "/api/erase", "/api/export", "/api/settings")))

        # ---- 爸爸:没设网页访问 ----
        r = w.post("/api/login/code", headers=X, json={"name": "爸爸", "code": codes[0]})
        check("妈妈的抄写码登不进爸爸", r.status_code == 401)
        c.app.state.webauth._fails.clear()          # 试错节奏另有测试;这里接着测别的

        # ---- 抄写码:一次性 ----
        w2 = TestClient(web, base_url=f"http://{HOST}")
        r = w2.post("/api/login/code", headers=X, json={"name": "妈妈", "code": codes[1].lower()})
        check("抄写码登录(不要第二道验证)", r.status_code == 200 and r.json()["codesLeft"] == 9)
        w3 = TestClient(web, base_url=f"http://{HOST}")
        check("同一个抄写码不能再用", w3.post("/api/login/code", headers=X, json={"name": "妈妈", "code": codes[1]}).status_code == 401)
        c.app.state.webauth._fails.clear()          # 试错节奏另有测试;这里接着测别的
        check("第二个浏览器单独登记", len(c.post("/v1/web/status", headers=M).json()["browsers"]) == 2)

        # ---- 作废浏览器、所有浏览器都登出 ----
        bids = [b["id"] for b in c.post("/v1/web/status", headers=M).json()["browsers"]]
        c.post("/v1/web/browsers/revoke", headers=M, json={"id": bids[1]})
        check("手机上作废第二个浏览器:它的会话马上失效", w2.get("/api/me").status_code == 401 and w.get("/api/me").status_code == 200)
        w.post("/api/logout-all", headers=X)
        check("所有浏览器都登出", w.get("/api/me").status_code == 401)

        # ---- 试错上限 ----
        w4 = TestClient(web, base_url=f"http://{HOST}")
        c.app.state.webauth._fails.clear()
        r = w4.post("/api/login/code", headers=X, json={"name": "妈妈", "code": wa.new_code()})
        check("错一次:401,说要等 3 秒", r.status_code == 401 and r.json().get("retryAfter") in (3, 4))
        r = w4.post("/api/login/code", headers=X, json={"name": "妈妈", "code": codes[2]})
        check("3 秒之内再来:连对的也不收(码也没被用掉)", r.status_code == 429 and r.json()["retryAfter"] > 0
              and c.app.state.webauth.codes_left(mom.id) == 9)
        c.app.state.webauth._fails.clear()

        # ---- 经 Tailscale(tailscale serve 在本机加 https 再转过来)----
        from aac_companion.web import server_config
        check("网页那个口不让 uvicorn 自己改转发头", server_config(web, 8770).proxy_headers is False)
        from aac_companion.web import page_addresses
        os.environ["AAC_COMPANION_WEB_HOSTS"] = "pc.example.ts.net:8770, other.example.ts.net:443"
        check("给手机的网页地址:本机的,加经 Tailscale 的 https", page_addresses(8770) == [
            "http://localhost:8770", "https://pc.example.ts.net:8770", "https://other.example.ts.net"] and page_addresses(0) == [])
        check("手机的状态里带网页地址", c.post("/v1/web/status", headers=M).json()["addresses"][1] == "https://pc.example.ts.net:8770")
        os.environ.pop("AAC_COMPANION_WEB_HOSTS")
        os.environ["AAC_COMPANION_WEB_HOSTS"] = "pc.example.ts.net:8770"
        tweb = create_web_app(c.app, 8770)
        os.environ.pop("AAC_COMPANION_WEB_HOSTS")
        TSO = "https://pc.example.ts.net:8770"
        FWD = {"X-AAC": "1", "Origin": TSO, "X-Forwarded-Proto": "https", "X-Forwarded-For": "100.64.0.7"}
        ts = TestClient(tweb, base_url=TSO, client=("127.0.0.1", 40000))
        check("经 Tailscale:https 的同源 POST 收", ts.post("/api/login/start", headers=FWD, json={"name": "妈妈"}).status_code == 200)
        check("经 Tailscale:当成 http 的来源不收", ts.post("/api/login/start", headers={**FWD, "Origin": "http://pc.example.ts.net:8770"},
                                                         json={"name": "妈妈"}).status_code == 403)
        check("不是本机发来的 X-Forwarded-Proto 不认", TestClient(tweb, base_url=TSO, client=("100.64.0.9", 40000)).post(
            "/api/login/start", headers=FWD, json={"name": "妈妈"}).status_code == 403)
        check("经 Tailscale 来的名字没写进设置:不认", TestClient(web, base_url=TSO, client=("127.0.0.1", 40000)).get("/").status_code == 421)
        r = ts.post("/api/login/code", headers=FWD, json={"name": "妈妈", "code": codes[9]})
        ck = r.headers.get_list("set-cookie") if hasattr(r.headers, "get_list") else [r.headers.get("set-cookie", "")]
        check("经 Tailscale 登录:cookie 只走 https", r.status_code == 200 and ck and all("secure" in x.lower() for x in ck))
        log_src = json.dumps(c.post("/v1/web/status", headers=M).json()["log"], ensure_ascii=False)
        check("登录记录里是 Tailscale 那头设备的地址", "100.64.0.7" in log_src)
        ts.post("/api/logout", headers=FWD)
        c.app.state.webauth._fails.clear()

        # ---- 关掉网页访问;会话到时 ----
        w5 = TestClient(web, base_url=f"http://{HOST}")
        w5.post("/api/login/code", headers=X, json={"name": "妈妈", "code": codes[3]})
        check("又登进来了", w5.get("/api/me").status_code == 200)
        for s in web.state.sessions.values():
            s.last -= 16 * 60
        check("15 分钟不动:登出", w5.get("/api/me").status_code == 401)
        w6 = TestClient(web, base_url=f"http://{HOST}")
        w6.post("/api/login/code", headers=X, json={"name": "妈妈", "code": codes[4]})
        c.post("/v1/web/set", headers=M, json={"enabled": False})
        check("手机上关掉网页访问:会话失效,抄写码也不收", w6.get("/api/me").status_code == 401
              and TestClient(web, base_url=f"http://{HOST}").post("/api/login/code", headers=X, json={"name": "妈妈", "code": codes[5]}).status_code == 401)

        # ---- 浏览器不能改凭据;只有手机能 ----
        check("爸爸的手机改不了妈妈的(只改得到自己的)", c.post("/v1/web/status", headers=D).json()["password"] is False)
        log_text = json.dumps(c.post("/v1/web/status", headers=M).json()["log"], ensure_ascii=False)
        check("登录记录里没有口令和码", PW not in log_text and codes[1] not in log_text and codes[1].replace("-", "") not in log_text)


def test_email() -> None:
    print("邮件验证码")
    from fastapi.testclient import TestClient

    from aac_companion import mailer as ml
    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.web import create_web_app
    from tests.smtp_sink import SmtpSink

    # ---- 配置检查 ----
    try:
        ml.check_config({"host": "smtp.example.org", "security": "none", "sender": "a@example.org"})
        check("不加密只许发给本机的发信服务", False)
    except ValueError:
        check("不加密只许发给本机的发信服务", True)
    c1 = ml.check_config({"host": "smtp.example.org", "security": "ssl", "user": "me@example.org"})
    check("端口按加密方式给默认值,发件人默认是登录名", c1["port"] == 465 and c1["sender"] == "me@example.org")
    check("邮箱地址检查", ml.valid_address("a.b+c@mail.example.org") and not ml.valid_address("a@b")
          and not ml.valid_address("a b@example.org") and not ml.valid_address("x@example.org\nBcc: y@example.org"))
    check("网页上只显示遮住的地址", ml.mask_address("jet@example.org") == "j***@example.org")

    d = Path(tempfile.mkdtemp(prefix="aac-mail-"))
    reg = Registry(d, computer_name="测试电脑")
    mom = reg.add_person("妈妈")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    M = {"Authorization": f"Bearer {http_token_of(mk)}"}
    PW = "correct horse battery staple"
    X = {"X-AAC": "1"}

    with SmtpSink() as sink, TestClient(create_app(load(d), registry=reg)) as c:
        auth = c.app.state.webauth
        salt = b64(os.urandom(16))
        verifier = hashlib.sha256(base64.urlsafe_b64decode(auth_of(PW, salt, wa.KDF) + "==")).hexdigest()
        c.post("/v1/web/set", headers=M, json={"enabled": True, "password": {"salt": salt, "kdf": wa.KDF, "verifier": verifier}})
        st = c.post("/v1/web/status", headers=M).json()
        check("主人没配发信账户:手机上看得出来,设不了邮箱", st["mailConfigured"] is False
              and c.post("/v1/web/email/start", headers=M, json={"address": "mom@example.org"}).json()["error"] == "no_mail")

        auth.mailer.save({"host": "127.0.0.1", "port": sink.port, "security": "none", "sender": "aac@example.org"})
        check("发信账户封着存(文件里看不到服务器地址),只有主人能读",
              b"127.0.0.1" not in (d / "mail.sealed").read_bytes() and oct((d / "mail.sealed").stat().st_mode & 0o777) == "0o600")
        check("配好以后手机上看得到", c.post("/v1/web/status", headers=M).json()["mailConfigured"] is True)

        # ---- 手机上设邮箱:先确认 ----
        check("地址不对不收", c.post("/v1/web/email/start", headers=M, json={"address": "not an address"}).json()["error"] == "bad_address")
        auth._sent.clear()
        r = c.post("/v1/web/email/start", headers=M, json={"address": "mom@example.org"}).json()
        check("发了确认信,收件人对", r["ok"] and sink.messages[-1][0] == ["mom@example.org"])
        body = sink.body()
        code = "".join(ch for ch in body.split("确认码:")[1].split("\n")[0] if ch.isdigit())
        check("确认信里有 8 位码", len(code) == 8)
        check("还没确认:邮箱没设上,第二道里没有邮件", c.post("/v1/web/status", headers=M).json()["email"] is None
              and c.post("/v1/web/status", headers=M).json()["emailPending"] == "mom@example.org")
        check("30 秒内不能再发一封", c.post("/v1/web/email/start", headers=M, json={"address": "mom@example.org"}).json()["error"] == "wait")
        wrong = "00000000" if code != "00000000" else "11111111"
        check("确认码不对:不设", c.post("/v1/web/email/confirm", headers=M, json={"code": wrong}).json()["result"] == "wrong")
        r = c.post("/v1/web/email/confirm", headers=M, json={"code": code[:4] + " " + code[4:]}).json()
        check("确认码对了(带空格也行):设好了", r["ok"] and c.post("/v1/web/status", headers=M).json()["email"] == "mom@example.org")
        check("确认码只能用一次", c.post("/v1/web/email/confirm", headers=M, json={"code": code}).json()["result"] == "expired")

        # ---- 网页登录:口令 + 邮件验证码 ----
        web = create_web_app(c.app, 8770)
        w = TestClient(web, base_url=f"http://{HOST}")
        r = w.post("/api/login/password", headers=X, json={"name": "妈妈", "auth": auth_of(PW, salt, wa.KDF)}).json()
        check("口令对了:第二道可以用邮件,只给遮住的地址", r["factors"] == ["email"] and r["emailTo"] == "m***@example.org")
        pend = r["pending"]
        check("没要过码就填:不收", w.post("/api/login/second", headers=X, json={"pending": pend, "email": "12345678"}).status_code == 401)
        auth._fails.clear()
        auth._sent.clear()
        n = len(sink.messages)
        r = w.post("/api/login/email", headers=X, json={"pending": pend})
        check("发了登录验证码的信", r.status_code == 200 and r.json()["to"] == "m***@example.org" and len(sink.messages) == n + 1)
        body = sink.body()
        code = "".join(ch for ch in body.split("验证码:")[1].split("\n")[0] if ch.isdigit())
        check("信里有码、电脑名、浏览器;没有任何记录内容", len(code) == 8 and f"「{c.app.state.computer_name}」" in body and "Chrome" not in body and "研发" not in body)
        check("马上再要一封:要等", w.post("/api/login/email", headers=X, json={"pending": pend}).status_code == 429)
        r = w.post("/api/login/second", headers=X, json={"pending": pend, "email": "00000000" if code != "00000000" else "11111111"})
        check("码不对:401,要等 3 秒,这次登录还在(不用重输口令)", r.status_code == 401 and r.json().get("retryAfter") in (3, 4)
              and not r.json().get("restart"))
        auth._fails.clear()
        r = w.post("/api/login/second", headers=X, json={"pending": pend, "email": code})
        check("码对了:登录", r.status_code == 200 and w.get("/api/me").status_code == 200)
        log = c.post("/v1/web/status", headers=M).json()["log"]
        check("登录记录:发了码、口令 + 邮件登录", any(e["event"] == "email_code_sent" for e in log)
              and log[-1]["method"] == "password+email")
        check("日志和记录里没有码和地址以外的东西", code not in json.dumps(log))

        # ---- 一次性;错满 5 次从口令重来 ----
        w2 = TestClient(web, base_url=f"http://{HOST}")
        pend2 = w2.post("/api/login/password", headers=X, json={"name": "妈妈", "auth": auth_of(PW, salt, wa.KDF)}).json()["pending"]
        check("用过的邮件码换一次登录就不收", w2.post("/api/login/second", headers=X, json={"pending": pend2, "email": code}).status_code == 401)
        last = None
        for _ in range(4):
            auth._fails.clear()
            last = w2.post("/api/login/second", headers=X, json={"pending": pend2, "email": "99999999"})
        check("同一次登录错满 5 次:要从口令重来", last.json().get("restart") is True)
        auth._fails.clear()
        check("重来以前的那次登录作废了", w2.post("/api/login/email", headers=X, json={"pending": pend2}).status_code == 401)

        # ---- 发不出去;去掉邮箱;去掉发信账户 ----
        auth._sent.clear()
        sink.refuse.add("mom@example.org")
        pend3 = w2.post("/api/login/password", headers=X, json={"name": "妈妈", "auth": auth_of(PW, salt, wa.KDF)}).json()["pending"]
        check("信发不出去:说发不出去", w2.post("/api/login/email", headers=X, json={"pending": pend3}).status_code == 502)
        sink.refuse.clear()
        auth.mailer.clear()
        check("主人去掉发信账户:第二道里没有邮件了", auth.second_factors(mom.id) == [])
        auth.mailer.save({"host": "127.0.0.1", "port": sink.port, "security": "none", "sender": "aac@example.org"})
        c.post("/v1/web/email/remove", headers=M)
        check("手机上去掉邮箱", c.post("/v1/web/status", headers=M).json()["email"] is None and auth.second_factors(mom.id) == [])


class SoftKey:
    """测试用的软件通行密钥:照 WebAuthn 的格式做 authenticatorData、clientDataJSON、签名。"""

    def __init__(self, kind: str = "es256", count: int = 0):
        from cryptography.hazmat.primitives.asymmetric import ec, ed25519
        self.kind = kind
        self.key = ec.generate_private_key(ec.SECP256R1()) if kind == "es256" else ed25519.Ed25519PrivateKey.generate()
        self.cred_id = os.urandom(32)
        self.count = count
        self.user = None

    def spki(self) -> bytes:
        from cryptography.hazmat.primitives import serialization
        return self.key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)

    def alg(self) -> int:
        return -7 if self.kind == "es256" else -8

    def cose(self) -> bytes:
        from cryptography.hazmat.primitives import serialization
        if self.kind == "es256":
            n = self.key.public_key().public_numbers()
            return (b"\xa5\x01\x02\x03\x26\x20\x01\x21\x58\x20" + n.x.to_bytes(32, "big")
                    + b"\x22\x58\x20" + n.y.to_bytes(32, "big"))
        raw = self.key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        return b"\xa4\x01\x01\x03\x27\x20\x06\x21\x58\x20" + raw

    @staticmethod
    def client_data(typ: str, challenge: str, origin: str) -> bytes:
        return json.dumps({"type": typ, "challenge": challenge, "origin": origin, "crossOrigin": False}).encode()

    def auth_data(self, rp_id: str, flags: int, attested: bool, cose: bytes | None = None) -> bytes:
        import struct
        b = hashlib.sha256(rp_id.encode()).digest() + bytes([flags | (0x40 if attested else 0)]) + struct.pack(">I", self.count)
        if attested:
            b += bytes(16) + struct.pack(">H", len(self.cred_id)) + self.cred_id + (cose if cose is not None else self.cose())
        return b

    def create(self, opts: dict, origin: str = f"http://{HOST}", flags: int = 0x05, cose: bytes | None = None) -> dict:
        pub = opts["publicKey"]
        self.user = pub["user"]["id"]
        return {"challengeId": opts["challengeId"], "id": b64(self.cred_id),
                "clientDataJSON": b64(self.client_data("webauthn.create", pub["challenge"], origin)),
                "authenticatorData": b64(self.auth_data(pub["rp"]["id"], flags, True, cose)),
                "publicKey": b64(self.spki()), "alg": self.alg(), "prf": True}

    def get(self, opts: dict, origin: str = f"http://{HOST}", flags: int = 0x05, bump: int = 1) -> dict:
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import ec
        pub = opts["publicKey"]
        self.count += bump if self.count or bump > 1 else 0
        cd = self.client_data("webauthn.get", pub["challenge"], origin)
        ad = self.auth_data(pub["rpId"], flags, False)
        msg = ad + hashlib.sha256(cd).digest()
        sig = self.key.sign(msg, ec.ECDSA(hashes.SHA256())) if self.kind == "es256" else self.key.sign(msg)
        return {"challengeId": opts["challengeId"], "id": b64(self.cred_id), "clientDataJSON": b64(cd),
                "authenticatorData": b64(ad), "signature": b64(sig), "userHandle": self.user}


def test_passkey() -> None:
    print("通行密钥")
    from fastapi.testclient import TestClient

    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec

    from aac_companion import passkey as pk
    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.web import create_web_app

    check("RP ID:localhost 去掉端口;IP 地址不行;Tailscale 名字照用",
          pk.rp_id_for("localhost:8770") == "localhost" and pk.rp_id_for("127.0.0.1:8770") is None
          and pk.rp_id_for("[::1]:8770") is None and pk.rp_id_for("aac.example.ts.net") == "aac.example.ts.net")

    d = Path(tempfile.mkdtemp(prefix="aac-pk-"))
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    M = {"Authorization": f"Bearer {http_token_of(mk)}"}
    D = {"Authorization": f"Bearer {http_token_of(dk)}"}
    X = {"X-AAC": "1"}

    with TestClient(create_app(load(d), registry=reg)) as c:
        auth = c.app.state.webauth
        codes = [wa.new_code() for _ in range(wa.CODES)]
        c.post("/v1/web/set", headers=M, json={"enabled": True, "codes": [wa.code_hash(wa.normalize_code(x)) for x in codes]})
        dcodes = [wa.new_code() for _ in range(wa.CODES)]
        c.post("/v1/web/set", headers=D, json={"enabled": True, "codes": [wa.code_hash(wa.normalize_code(x)) for x in dcodes]})
        web = create_web_app(c.app, 8770)

        def signed_in(code: str, host: str = HOST) -> TestClient:
            w = TestClient(web, base_url=f"http://{host}")
            assert w.post("/api/login/code", headers=X, json={"name": "爸爸" if code in dcodes else "妈妈", "code": code}).status_code == 200
            return w

        w = signed_in(codes[0])
        check("没从手机拿码:加不了", w.post("/api/passkey/register/options", headers=X, json={"code": "12345678"}).json()["error"] == "code_expired")
        auth._fails.clear()
        r = c.post("/v1/web/passkey/start", headers=M).json()
        enrol = r["code"]
        check("手机拿到 8 位加钥匙码,状态里看得到它什么时候过期",
              len(enrol) == 8 and c.post("/v1/web/status", headers=M).json()["passkeyEnrolUntil"] > time.time() * 1000)
        wrong = "00000000" if enrol != "00000000" else "11111111"
        r = w.post("/api/passkey/register/options", headers=X, json={"code": wrong})
        check("码不对:不给,要等", r.status_code == 400 and r.json()["error"] == "code_wrong" and r.json()["retryAfter"] >= 3)
        auth._fails.clear()
        check("没登录:不给", TestClient(web, base_url=f"http://{HOST}").post("/api/passkey/register/options", headers=X,
                                                                          json={"code": enrol}).status_code == 401)
        opts = w.post("/api/passkey/register/options", headers=X, json={"code": enrol}).json()
        pub = opts["publicKey"]
        check("建钥匙的参数:RP 是 localhost、要本人验证、要存在设备里、证明是 none、user.id 不是成员编号",
              pub["rp"]["id"] == "localhost" and pub["authenticatorSelection"]["userVerification"] == "required"
              and pub["authenticatorSelection"]["residentKey"] == "required" and pub["attestation"] == "none"
              and pub["user"]["name"] == "妈妈" and pub["user"]["id"] != mom.id and pk.unb64u(pub["user"]["id"]) != mom.id.encode())

        k = SoftKey()
        bad = k.create(opts, origin="http://evil.example:8770")
        check("来源不对:不加", w.post("/api/passkey/register", headers=X, json={**bad, "code": enrol}).json()["error"] == "bad_passkey")
        opts = w.post("/api/passkey/register/options", headers=X, json={"code": enrol}).json()
        check("参数对、码对:加上", w.post("/api/passkey/register", headers=X, json={**k.create(opts), "code": enrol}).status_code == 200)
        st = c.post("/v1/web/status", headers=M).json()
        check("加上了:手机上看得到,在 localhost 上,码用掉了", len(st["passkeys"]) == 1 and st["passkeys"][0]["rpId"] == "localhost"
              and st["passkeys"][0]["prf"] is True and st["passkeyEnrolUntil"] is None)
        check("同一个挑战再交一次:不收", w.post("/api/passkey/register", headers=X, json={**k.create(opts), "code": enrol}).status_code == 400)
        check("码用过了:再要参数不给", w.post("/api/passkey/register/options", headers=X, json={"code": enrol}).json()["error"] == "code_expired")
        auth._fails.clear()

        enrol2 = c.post("/v1/web/passkey/start", headers=M).json()["code"]
        k_other = SoftKey()
        opts = w.post("/api/passkey/register/options", headers=X, json={"code": enrol2}).json()
        check("交上来的公钥不是 authenticatorData 里那把:不加",
              w.post("/api/passkey/register", headers=X, json={**k_other.create(opts, cose=SoftKey().cose()), "code": enrol2}).json()["error"] == "bad_passkey")
        opts = w.post("/api/passkey/register/options", headers=X, json={"code": enrol2}).json()
        check("没有本人验证(UV):不加", w.post("/api/passkey/register", headers=X, json={**k_other.create(opts, flags=0x01), "code": enrol2}).json()["error"] == "bad_passkey")
        opts = w.post("/api/passkey/register/options", headers=X, json={"code": enrol2}).json()
        ed = SoftKey("ed25519")
        check("Ed25519 的钥匙也收", w.post("/api/passkey/register", headers=X, json={**ed.create(opts), "code": enrol2}).status_code == 200)
        enrol_x = c.post("/v1/web/passkey/start", headers=M).json()["code"]
        ex = w.post("/api/passkey/register/options", headers=X, json={"code": enrol_x}).json()["publicKey"]["excludeCredentials"]
        check("已有的两把会排除(同一个设备不会加第二把)", sorted(e["id"] for e in ex) == sorted([b64(k.cred_id), b64(ed.cred_id)]))
        c.post("/v1/web/passkey/cancel", headers=M)
        check("手机上取消加钥匙码:码作废", w.post("/api/passkey/register/options", headers=X, json={"code": enrol_x}).json()["error"] == "code_expired")
        auth._fails.clear()

        # ---- 用通行密钥登录 ----
        b = TestClient(web, base_url=f"http://{HOST}")
        o = b.post("/api/passkey/login/options", headers=X).json()
        check("登录参数:不点名(allowCredentials 空,看不出有哪些人)、要本人验证",
              o["publicKey"]["allowCredentials"] == [] and o["publicKey"]["userVerification"] == "required" and o["publicKey"]["rpId"] == "localhost")
        r = b.post("/api/passkey/login", headers=X, json=k.get(o))
        check("通行密钥登录:不要口令和第二道", r.status_code == 200 and b.get("/api/me").json()["name"] == "妈妈")
        log = c.post("/v1/web/status", headers=M).json()["log"]
        check("登录记录写的是通行密钥;手机上看得到最后用的时间",
              any(e["event"].startswith("signin") and e["method"] == "passkey" for e in log)
              and c.post("/v1/web/status", headers=M).json()["passkeys"][0]["lastUsed"])
        check("同一个登录应答再交一次(重放):不收", TestClient(web, base_url=f"http://{HOST}").post("/api/passkey/login", headers=X, json=k.get(o)).status_code == 401)
        auth._fails.clear()
        b2 = TestClient(web, base_url=f"http://{HOST}")
        o = b2.post("/api/passkey/login/options", headers=X).json()
        check("Ed25519 的钥匙登录", b2.post("/api/passkey/login", headers=X, json=ed.get(o)).status_code == 200)
        o = b2.post("/api/passkey/login/options", headers=X).json()
        r = b2.post("/api/passkey/login", headers=X, json=k.get(o, flags=0x01))
        check("没有本人验证:登录不成功,要等 3 秒", r.status_code == 401 and r.json()["retryAfter"] >= 3)
        auth._fails.clear()
        o = b2.post("/api/passkey/login/options", headers=X).json()
        check("别的来源签的:不收", b2.post("/api/passkey/login", headers=X, json=k.get(o, origin="https://evil.example")).status_code == 401)
        auth._fails.clear()
        o = b2.post("/api/passkey/login/options", headers=X).json()
        forged = k.get(o)
        forged["signature"] = b64(SoftKey().key.sign(b"x", ec.ECDSA(hashes.SHA256())))
        check("签名不对:不收", b2.post("/api/passkey/login", headers=X, json=forged).status_code == 401)
        auth._fails.clear()
        o = b2.post("/api/passkey/login/options", headers=X).json()
        check("user.id 对不上:不收", b2.post("/api/passkey/login", headers=X, json={**k.get(o), "userHandle": b64(os.urandom(16))}).status_code == 401)
        auth._fails.clear()

        # 签名计数往回走:当成被复制了
        enrol3 = c.post("/v1/web/passkey/start", headers=M).json()["code"]
        kc = SoftKey(count=5)
        opts = w.post("/api/passkey/register/options", headers=X, json={"code": enrol3}).json()
        w.post("/api/passkey/register", headers=X, json={**kc.create(opts), "code": enrol3})
        o = b2.post("/api/passkey/login/options", headers=X).json()
        check("签名计数往上走:收", b2.post("/api/passkey/login", headers=X, json=kc.get(o)).status_code == 200)
        kc.count -= 2
        o = b2.post("/api/passkey/login/options", headers=X).json()
        check("签名计数没往上走(可能被复制了):不收", b2.post("/api/passkey/login", headers=X, json=kc.get(o, bump=0)).status_code == 401)
        auth._fails.clear()

        check("127.0.0.1 上没有通行密钥", TestClient(web, base_url="http://127.0.0.1:8770").post("/api/passkey/login/options", headers=X).json()["error"] == "no_passkey_here")
        check("爸爸的手机删不了妈妈的钥匙", c.post("/v1/web/passkey/remove", headers=D,
                                                   json={"id": c.post("/v1/web/status", headers=M).json()["passkeys"][0]["id"]}).json()["ok"] is False)
        kid = [p["id"] for p in c.post("/v1/web/status", headers=M).json()["passkeys"]][0]
        check("妈妈在手机上删一把", c.post("/v1/web/passkey/remove", headers=M, json={"id": kid}).json()["ok"]
              and len(c.post("/v1/web/status", headers=M).json()["passkeys"]) == 2)
        o = b2.post("/api/passkey/login/options", headers=X).json()
        check("删掉的钥匙登录不了", b2.post("/api/passkey/login", headers=X, json=k.get(o)).status_code == 401)
        auth._fails.clear()
        c.post("/v1/web/set", headers=M, json={"enabled": False})
        o = b2.post("/api/passkey/login/options", headers=X).json()
        check("关掉网页访问:通行密钥也登录不了", b2.post("/api/passkey/login", headers=X, json=ed.get(o)).status_code == 401)
        auth._fails.clear()
        check("凭据文件是封着的:里面看不到明文的名字",
              "妈妈".encode() not in (d / "web" / f"{mom.id}.sealed").read_bytes())


def test_phones() -> None:
    """网页上加手机(HH-22):门票只许申请、数字比对、再过一道才批、设备码封给那部手机、方式一的二维码。"""
    print("网页上加手机")
    from cryptography.hazmat.primitives import serialization as ser
    from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
    from fastapi.testclient import TestClient

    from aac_companion import phone_pairing as pp
    from aac_companion.config import load
    from aac_companion.household import KIND_TICKET, Registry, http_token_of
    from aac_companion.link import linkcode
    from aac_companion.server import create_app
    from aac_companion.web import create_web_app

    # 和手机那头(PairCryptoTest.kt)对同一组样本
    pub0, np0, nc0 = bytes(range(32)), bytes(range(100, 116)), bytes(range(200, 216))
    check("承诺和数字:和手机一样的样本", pp.commitment(pub0, np0).hex() ==
          "db28044a818f6898d4a2ac217b6557892bd89578641a79b1f42d14ccbe602064" and pp.number(pub0, np0, nc0) == "508995")
    seven = X25519PrivateKey.from_private_bytes(bytes([7] * 32))
    check("封起来的设备码:手机那头的样本拆得开", pp.open_sealed(
        {"epk": "2pTaa98Yoc3M_4wwtb0f-wz56bS6V9TYXLk3aLCtUxM", "nonce": "ZL17XDqKTnCbmEn5",
         "ct": "ppfGjt3hKlu8V5kJoiPL6g8Gi38q6PNCLsI5irCTfvrNMA"}, seven) == "aaclink2.test-code")

    os.environ["AAC_LINK_MAILBOX"] = "https://mp.example.org/aac-mailbox"
    os.environ["AAC_COMPANION_NOTES"] = "0"
    d = Path(tempfile.mkdtemp(prefix="aac-phones-"))
    reg = Registry(d, computer_name="测试电脑")
    mom, dad = reg.add_person("妈妈"), reg.add_person("爸爸")
    _, mk = reg.add_device(mom.id, "妈妈的手机")
    _, dk = reg.add_device(dad.id, "爸爸的手机")
    M = {"Authorization": f"Bearer {http_token_of(mk)}"}
    salt = b64(os.urandom(16))
    PW = "correct horse battery staple"
    verifier = hashlib.sha256(base64.urlsafe_b64decode(auth_of(PW, salt, wa.KDF) + "==")).hexdigest()
    codes = [wa.new_code() for _ in range(wa.CODES)]
    X = {"X-AAC": "1"}

    def phone_keys():
        priv = X25519PrivateKey.generate()
        return priv, priv.public_key().public_bytes(ser.Encoding.Raw, ser.PublicFormat.Raw), os.urandom(16)

    with TestClient(create_app(load(d), registry=reg)) as c:
        c.post("/v1/web/set", headers=M, json={"enabled": True, "password": {"salt": salt, "kdf": wa.KDF, "verifier": verifier},
                                               "codes": [wa.code_hash(wa.normalize_code(x)) for x in codes]})
        web = create_web_app(c.app, 8770)
        w = TestClient(web, base_url=f"http://{HOST}")
        check("登录", w.post("/api/login/code", headers=X, json={"name": "妈妈", "code": codes[0]}).status_code == 200)
        ph = w.get("/api/phones").json()
        check("「手机」页:列出自己的手机,一开始没过那一道", [x["name"] for x in ph["phones"]] == ["妈妈的手机"] and ph["stepupLeft"] == 0)
        check("没登录看不到", TestClient(web, base_url=f"http://{HOST}").get("/api/phones").status_code == 401)

        # ---- 方式二:门票 ----
        r = w.post("/api/phones/ticket", headers=X).json()
        check("开门票:给二维码(SVG)", r["qr"].startswith("data:image/svg+xml") and r["until"] > time.time() * 1000)
        tk = [x for x in reg.devices.values() if x.kind == KIND_TICKET and x.active]
        check("门票是名单里的一台临时设备", len(tk) == 1 and tk[0].person == mom.id)
        T = {"Authorization": f"Bearer {http_token_of(tk[0].key)}"}
        check("门票问不了别的:whoami 403", c.get("/v1/whoami", headers=T).status_code == 403)
        check("……同步也不行", c.post("/v1/sync/hello", headers=T, json={}).status_code == 403)
        check("正经设备走不了申请的口", c.post("/v1/pair/commit", headers=M, json={}).status_code == 403)

        priv, pub, n_p = phone_keys()
        r1 = c.post("/v1/pair/commit", headers=T, json={"name": "妈妈的新手机", "model": "Pixel 8",
                                                         "commit": pp.b64(pp.commitment(pub, n_p))}).json()
        bad = c.post("/v1/pair/reveal", headers=T, json={"requestId": r1["requestId"], "pub": pp.b64(pub), "np": pp.b64(os.urandom(16))})
        check("亮出来的和承诺的对不上:不收", bad.status_code == 400)
        r1 = c.post("/v1/pair/commit", headers=T, json={"name": "妈妈的新手机", "model": "Pixel 8",
                                                         "commit": pp.b64(pp.commitment(pub, n_p))}).json()
        rv = c.post("/v1/pair/reveal", headers=T, json={"requestId": r1["requestId"], "pub": pp.b64(pub), "np": pp.b64(n_p)}).json()
        mine = pp.number(pub, n_p, pp.unb64(r1["nc"]))
        check("两边算出同一个数字,带着电脑和成员的名字", rv["number"] == mine and rv["person"] == "妈妈" and rv["computer"])
        # 拍到门票的人也来申请
        _, epub, enp = phone_keys()
        r2 = c.post("/v1/pair/commit", headers=T, json={"name": "别人", "model": "X", "commit": pp.b64(pp.commitment(epub, enp))}).json()
        rv2 = c.post("/v1/pair/reveal", headers=T, json={"requestId": r2["requestId"], "pub": pp.b64(epub), "np": pp.b64(enp)}).json()
        reqs = w.get("/api/phones").json()["requests"]
        check("网页上列出申请:名字、型号、数字", {x["number"] for x in reqs} == {mine, rv2["number"]} and len(reqs) == 2)
        check("没批之前:手机等着", c.post("/v1/pair/result", headers=T, json={"requestId": r1["requestId"]}).json()["state"] == "waiting")

        check("没再过一道:批不了", w.post("/api/phones/approve", headers=X, json={"requestId": r1["requestId"]}).json()["error"] == "stepup_needed")
        check("再过一道:错的抄写码不收", w.post("/api/phones/confirm", headers=X, json={"method": "code", "code": wa.new_code()}).status_code == 401)
        web.state.auth._fails.clear()
        ok = w.post("/api/phones/confirm", headers=X, json={"method": "code", "code": codes[1]}).json()
        check("再过一道:抄写码(用掉一个)", ok["ok"] and ok["stepupLeft"] > 200 and ok["codesLeft"] == 8)
        check("拒绝别人的申请", w.post("/api/phones/reject", headers=X, json={"requestId": r2["requestId"]}).json()["ok"])
        check("被拒的那部手机知道", c.post("/v1/pair/result", headers=T, json={"requestId": r2["requestId"]}).json()["state"] == "rejected")
        ap = w.post("/api/phones/approve", headers=X, json={"requestId": r1["requestId"]}).json()
        check("批准", ap.get("ok") and ap["name"] == "妈妈的新手机")
        res = c.post("/v1/pair/result", headers=T, json={"requestId": r1["requestId"]}).json()
        code = pp.open_sealed(res["sealed"], priv)
        key = linkcode.parse(code)["s"]
        check("手机拿到封着的设备码,用自己的钥匙拆开", res["state"] == "approved" and code.startswith("aaclink2.")
              and "p" not in linkcode.parse(code))
        newdev = next(x for x in reg.devices.values() if x.name == "妈妈的新手机")
        check("新设备算在妈妈名下,等着第一次连上来", newdev.person == mom.id and newdev.claim_by is not None)
        check("批过一个以后门票不再收申请", c.post("/v1/pair/commit", headers=T, json={"name": "x", "model": "",
              "commit": pp.b64(os.urandom(32))}).status_code == 409)
        N = {"Authorization": f"Bearer {http_token_of(key + '=' * (-len(key) % 4))}"}
        check("新手机用新钥匙连上来", c.get("/v1/whoami", headers=N).json()["person"] == "妈妈")
        reg.refresh(force=True)
        check("……连上以后门票作废", not reg.devices[tk[0].id].active)
        log_ev = [e["event"] for e in c.post("/v1/web/status", headers=M).json()["log"]]
        check("登录记录里有「加了手机」", "phone_added" in log_ev and "stepup" in log_ev)
        page_ev = [e["event"] for e in w.get("/api/me").json()["log"]]
        check("网页的登录记录里也看得到", "phone_added" in page_ev and "stepup" in page_ev)

        # ---- 方式一:网页上直接显示设备码 ----
        q = w.post("/api/phones/code", headers=X, json={"name": "妈妈的手机"}).json()
        check("方式一:同名的自动加编号,给二维码", q["name"] == "妈妈的手机 (2)" and q["qr"].startswith("data:image/svg+xml"))
        check("……网页上显示在等", w.get("/api/phones").json()["code"]["state"] == "waiting")
        w.post("/api/phones/cancel", headers=X)
        reg.refresh(force=True)
        check("取消:这个码作废", not next(x for x in reg.devices.values() if x.name == "妈妈的手机 (2)").active)
        for sess in web.state.sessions.values():
            sess.stepup_until = 0
        check("过了 5 分钟要再过一道", w.post("/api/phones/code", headers=X, json={"name": "x"}).json()["error"] == "stepup_needed")

        # ---- 爸爸的会话碰不到妈妈的申请 ----
        r = w.post("/api/phones/ticket", headers=X).json()
        tk2 = [x for x in reg.devices.values() if x.kind == KIND_TICKET and x.active][0]
        T2 = {"Authorization": f"Bearer {http_token_of(tk2.key)}"}
        _, p3, n3 = phone_keys()
        r3 = c.post("/v1/pair/commit", headers=T2, json={"name": "z", "model": "", "commit": pp.b64(pp.commitment(p3, n3))}).json()
        c.post("/v1/pair/reveal", headers=T2, json={"requestId": r3["requestId"], "pub": pp.b64(p3), "np": pp.b64(n3)})
        dad_codes = [wa.new_code() for _ in range(wa.CODES)]
        D = {"Authorization": f"Bearer {http_token_of(dk)}"}
        c.post("/v1/web/set", headers=D, json={"enabled": True, "password": {"salt": salt, "kdf": wa.KDF, "verifier": verifier},
                                               "codes": [wa.code_hash(wa.normalize_code(x)) for x in dad_codes]})
        wd = TestClient(web, base_url=f"http://{HOST}")
        wd.post("/api/login/code", headers=X, json={"name": "爸爸", "code": dad_codes[0]})
        wd.post("/api/phones/confirm", headers=X, json={"method": "code", "code": dad_codes[1]})
        check("爸爸批不了妈妈那边的申请", wd.post("/api/phones/approve", headers=X, json={"requestId": r3["requestId"]}).status_code == 409)
        w.post("/api/logout", headers=X)
        reg.refresh(force=True)
        check("妈妈登出:开着的门票作废", not reg.devices[tk2.id].active)
    os.environ.pop("AAC_LINK_MAILBOX", None)


def test_around_two_phones() -> None:
    """同一个人两台手机同时在录(一台在国内、设上海时区,一台在美国、设洛杉矶时区):
    "前后的原话"只列说这句话的那台手机的话、放那台手机的录音;网页的时区不跟着哪台刚传上来跳。"""
    print("前后的原话:两台手机同时在录")
    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.web import WebSession, create_web_app

    os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = "http://127.0.0.1:9"
    os.environ["AAC_COMPANION_NOTES"] = "0"
    os.environ.pop("AAC_COMPANION_MODEL_REMOTE", None)

    class Auth:                                  # 登录另有测试;这里直接给一个登录好的会话
        def enabled(self, pid): return True
        def gen(self, pid): return 0
        def browser_valid(self, pid, bid): return True
        def load(self, pid): return {"browsers": {"b": {"name": "t"}}, "codes": [], "log": [], "passkeys": {}}

    d = Path(tempfile.mkdtemp(prefix="aac-web-around-"))
    reg = Registry(d, computer_name="测试电脑")
    gm = reg.add_person("奶奶")
    _, ka = reg.add_device(gm.id, "国内的手机")
    _, kb = reg.add_device(gm.id, "美国的手机")
    A = {"Authorization": f"Bearer {http_token_of(ka)}"}
    B = {"Authorization": f"Bearer {http_token_of(kb)}"}
    S = 210_000                                  # 一片 3.5 分钟

    def cap(cid, start, dur, tz, starts, tag, has_audio=True):
        segs = [{"startMs": t, "endMs": t + 4_000, "text": f"{tag}{t // 1000}", "language": "zh", "engine": "sherpa"} for t in starts]
        return {"id": cid, "startTime": start, "endTime": start + dur, "durationMs": dur, "timeZone": tz,
                "sampleRate": 16000, "bitrateBps": 64000, "hasAudio": has_audio, "segments": segs}

    def upload(h, cid, blob):
        sha = hashlib.sha256(blob).hexdigest()
        r = c.post(f"/v1/sync/audio?capture={cid}&offset=0&total={len(blob)}&sha256={sha}", headers=h, content=blob)
        assert r.status_code == 200, r.text

    every10 = list(range(0, S, 10_000))
    with TestClient(create_app(load(d), registry=reg)) as c:
        for h in (A, B):
            c.post("/v1/sync/hello", headers=h, json={"settings": {"archive": "full"}})
        # 国内这台:三片首尾相接,都有音频;第二片开头还有一段长度为 0、没有音频的录音(手机上偶尔会有),话往后拖了 30 秒
        ca = [cap(f"a{k}", T0 + k * S, S, "Asia/Shanghai", every10, f"甲{k}-") for k in range(3)]
        ca.append(cap("az", T0 + S, 0, "Asia/Shanghai", [0, 15_000, 30_000], "甲零-", has_audio=False))
        # 美国这台:跟国内这台错开、晚 105 秒开始;第二片的音频还没传上来;最后又录了一小段(最新的一段录音是它的)
        cb = [cap("b1", T0 + 105_000, S, "America/Los_Angeles", every10, "乙1-"),
              cap("b2", T0 + 105_000 + S, S, "America/Los_Angeles", every10, "乙2-"),
              cap("b3", T0 + 3 * S + 60_000, 10_000, "America/Los_Angeles", [0], "乙3-")]
        assert c.post("/v1/sync/captures", headers=A, json={"captures": ca}).status_code == 200
        assert c.post("/v1/sync/captures", headers=B, json={"captures": cb}).status_code == 200
        blobs = {cid: os.urandom(3000) for cid in ("a0", "a1", "a2", "b1", "b3")}
        for cid, blob in blobs.items():
            upload(A if cid.startswith("a") else B, cid, blob)

        web = create_web_app(c.app, 8770, auth=Auth())
        web.state.sessions["sid"] = WebSession(gm.id, "b", 0, False)
        w = TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "sid"})
        X = {"X-AAC": "1"}

        def around(at):
            return w.post("/api/around", headers=X, json={"atMs": at}).json()

        def who(r):
            return {s["text"][0] for s in r["sentences"]}

        check("网页时区:录得最多的那台手机的(上海),不是最新一段录音的(洛杉矶)",w.get("/api/me").json()["tz"] == "Asia/Shanghai")

        # 算网页时区要拿归档的锁;别的线程占着锁(建索引、手机大批上传)时,只有这个请求等,事件循环不能跟着卡住
        import threading
        arch0 = c.app.state.archives.get(gm.id)
        with TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "sid"}) as wl:   # 同一个事件循环
            for name, call in (("/api/me", lambda: wl.get("/api/me")),
                               ("/api/days", lambda: wl.post("/api/days", headers=X, json={"month": "2025-12"})),
                               ("/api/day", lambda: wl.post("/api/day", headers=X, json={"day": "2025-12-09"}))):
                held, res = threading.Event(), {}

                def hold():
                    with arch0.lock:
                        held.set()
                        time.sleep(1.0)
                holder = threading.Thread(target=hold)
                holder.start()
                held.wait()
                req = threading.Thread(target=lambda: res.update(r=call()))
                req.start()
                time.sleep(0.2)
                t0 = time.monotonic()
                page_ok = wl.get("/").status_code == 200
                dt = time.monotonic() - t0
                req.join()
                holder.join()
                check(f"{name} 等归档的锁时,别的请求照样马上回({dt:.2f} 秒)", page_ok and dt < 0.5 and res["r"].status_code == 200)

        # 日摘要按录音时的时区分日子;主人定了别的时区,这一天就对不上:回摘要用的时区,网页标出来
        from aac_companion.timeresolve import today
        dkey = today(T0, "Asia/Shanghai").isoformat()
        arch0.put_records([], [{"id": "dg1", "kind": "day", "pageKey": dkey, "title": dkey, "body": "摘要", "startMs": T0,
                                "endMs": T0 + 60_000, "updatedAt": 1}], [])
        dd = w.post("/api/day", headers=X, json={"day": dkey}).json()
        check("网页时区和录音的一样:摘要不用标", dd["digest"] == "摘要" and dd["digestTz"] is None)
        arch0.set_tz_setting("Europe/London")
        dd = w.post("/api/day", headers=X, json={"day": dkey}).json()
        check("主人定了别的时区:说出摘要按哪个时区分的日子", dd["digest"] == "摘要" and dd["digestTz"] == "Asia/Shanghai"
              and w.get("/api/me").json()["tz"] == "Europe/London")
        arch0.set_tz_setting(None)

        at = T0 + 150_000                        # 国内这台第 0 片里的一句;美国那台第 1 片也盖着这一刻,而且开始得晚
        r = around(at)
        check("引国内那台的一句:放国内那台的录音、从那一刻开始",
              r["audio"] == {"capture": "a0", "offsetS": 150.0} and r["cited"] == f"a0:150000")
        check("只列国内那台的话,另一台的只给句数", who(r) == {"甲"} and r["otherPhones"] > 0
              and [s["startMs"] for s in r["sentences"]] == sorted(s["startMs"] for s in r["sentences"]))
        r = around(T0 + S + 140_000)             # 国内第 1 片;美国第 2 片盖着、开始得晚,但它的音频还没传上来
        check("另一台手机那段没有音频:照样放这台的", r["audio"] == {"capture": "a1", "offsetS": 140.0} and who(r) == {"甲"})
        r = around(T0 + S)                       # 正好在接缝上,也是那段长度为 0 的录音的开头
        check("接缝上、长度为 0 的录音开头:放接着的那片", r["audio"] == {"capture": "a1", "offsetS": 0.0} and who(r) == {"甲"})
        r = around(T0 + 105_000 + 50_000)        # 美国那台第 1 片里的一句(国内那台最近的一句差 5 秒)
        check("引美国那台的一句:放它的录音、只列它的话",
              r["audio"] == {"capture": "b1", "offsetS": 50.0} and who(r) == {"乙"} and r["cited"] == "b1:50000")
        got = w.get("/api/audio/b1", headers={"Range": "bytes=10-"})
        check("录音支持分段取(浏览器播放、拖动要用)", got.status_code == 206 and got.content == blobs["b1"][10:]
              and got.headers["content-range"] == f"bytes 10-2999/3000" and got.headers["content-type"] == "audio/ogg")

        # 放不出来的几种:回 404 / 410(不是 500),日志里一行,只有状态、原因的类名、编号前 8 位
        import logging
        lines: list[str] = []

        class Grab(logging.Handler):
            def emit(self, rec): lines.append(rec.getMessage())
        grab = Grab(level=logging.WARNING)
        logging.getLogger("aac.web").addHandler(grab)
        try:
            long_ids = ["c0ffee01-aaaa-4bbb-8ccc-000000000001", "c0ffee02-aaaa-4bbb-8ccc-000000000002"]
            assert c.post("/v1/sync/captures", headers=A, json={"captures": [
                cap(cid, T0 + 4 * S + k * S, S, "Asia/Shanghai", [0, 10_000], "甲丙-") for k, cid in enumerate(long_ids)]}).status_code == 200
            for cid in long_ids:
                upload(A, cid, os.urandom(3000))
            arch = c.app.state.archives.get(gm.id)
            path_of = {cid: arch.root / arch.db.execute("SELECT audio_path FROM captures WHERE id=?", (cid,)).fetchone()[0]
                       for cid in long_ids}
            path_of[long_ids[0]].unlink()                          # 记着有音频,文件不在了
            raw = bytearray(path_of[long_ids[1]].read_bytes())     # 文件在,坏了一个字节:解不开
            raw[40] ^= 0xFF
            path_of[long_ids[1]].write_bytes(bytes(raw))

            def one(url, client=w, **kw):
                del lines[:]
                return client.get(url, **kw).status_code, list(lines)

            st_, got_ = one(f"/api/audio/{long_ids[0]}")
            check("文件不在了:404,日志一行(状态、类名、编号前 8 位)",
                  st_ == 404 and got_ == ["听录音失败:404 FileNotFoundError(c0ffee01)"])
            st_, got_ = one(f"/api/audio/{long_ids[1]}", headers={"Range": "bytes=0-0"})
            check("解不开:410,日志一行", st_ == 410 and got_ == ["听录音失败:410 InvalidTag(c0ffee02)"])
            st_, got_ = one("/api/audio/b2")
            check("还没传上来的:404 NoAudio", st_ == 404 and got_ == ["听录音失败:404 NoAudio(b2)"])
            st_, got_ = one("/api/audio/" + "x" * 65)
            check("编号不像样:404,日志里不带它", st_ == 404 and got_ == ["听录音失败:404 BadId(-)"])
            st_, got_ = one(f"/api/audio/{long_ids[0]}", TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "nope"}))
            check("没登录:401,不记(谁都能发,记了能拿来刷日志)", st_ == 401 and got_ == [])
            st_, got_ = one("/api/audio/a0")
            check("放得出来的:不记", st_ == 200 and got_ == [])
            check("日志里没有完整编号、路径、话", not any(long_ids[0] in x or long_ids[1] in x or "people" in x or "甲" in x
                                                    for x in lines))
        finally:
            logging.getLogger("aac.web").removeHandler(grab)
        # 前门里网页那个口按 warning 起 uvicorn:aac.web 的 warning 还得出得去(进 journal)
        from aac_companion.web import server_config
        server_config(web, 0)                      # uvicorn.Config 在这里配日志
        lg, root = logging.getLogger("aac.web"), logging.getLogger()
        root.addHandler(grab)                      # 前门的 basicConfig 把处理器装在根上
        try:
            del lines[:]
            lg.warning("试一行")
            check("uvicorn 设成 warning 以后 aac.web 的 warning 照样到根上的处理器(进 journal)",
                  lines == ["试一行"] and not lg.disabled)
        finally:
            root.removeHandler(grab)


def test_audio_ogg_fix() -> None:
    """手机写的 Ogg 页时间是"包开始"(Firefox 不放):/api/audio 给出去的是改成"包结束"的(oggfix.py),
    分段取跟改好的那份对得上;存着的文件和 sha256 不动;最近听的几段在内存里放一会儿,分段请求不再解密、改一遍。"""
    print("听录音:Ogg 页时间改对、分段取、缓存")
    import hashlib

    from fastapi.testclient import TestClient

    from aac_companion import oggfix
    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.web import WebSession, create_web_app
    from tests.oggfix_test import pages_of, phone_file

    os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = "http://127.0.0.1:9"
    os.environ["AAC_COMPANION_NOTES"] = "0"
    os.environ.pop("AAC_COMPANION_MODEL_REMOTE", None)

    class Auth:
        def enabled(self, pid): return True
        def gen(self, pid): return 0
        def browser_valid(self, pid, bid): return True
        def load(self, pid): return {"browsers": {"b": {"name": "t"}}, "codes": [], "log": [], "passkeys": {}}

    d = Path(tempfile.mkdtemp(prefix="aac-web-ogg-"))
    reg = Registry(d, computer_name="测试电脑")
    gm = reg.add_person("奶奶")
    _, k = reg.add_device(gm.id, "手机")
    H = {"Authorization": f"Bearer {http_token_of(k)}"}
    S = 60_000
    phone = phone_file(3000, start_stamped=True, seed=11)        # 60 秒,手机那样"包开始"
    good = phone_file(3000, start_stamped=False, seed=12)        # 本来就对的
    junk = os.urandom(4000)                                      # 不是 Ogg 的
    blobs = {"p1": phone, "p2": good, "p3": junk, "p4": phone_file(500, start_stamped=True, seed=13)}

    with TestClient(create_app(load(d), registry=reg)) as c:
        c.post("/v1/sync/hello", headers=H, json={"settings": {"archive": "full"}})
        caps = [{"id": cid, "startTime": T0 + i * S, "endTime": T0 + (i + 1) * S, "durationMs": S, "timeZone": "Asia/Shanghai",
                 "sampleRate": 16000, "bitrateBps": 64000, "hasAudio": True,
                 "segments": [{"startMs": 0, "endMs": 4_000, "text": "一句", "language": "zh", "engine": "sherpa"}]}
                for i, cid in enumerate(blobs)]
        assert c.post("/v1/sync/captures", headers=H, json={"captures": caps}).status_code == 200
        for cid, blob in blobs.items():
            sha = hashlib.sha256(blob).hexdigest()
            r = c.post(f"/v1/sync/audio?capture={cid}&offset=0&total={len(blob)}&sha256={sha}", headers=H, content=blob)
            assert r.status_code == 200, r.text
        arch = c.app.state.archives.get(gm.id)
        web = create_web_app(c.app, 8770, auth=Auth())
        web.state.sessions["sid"] = WebSession(gm.id, "b", 0, False)
        w = TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "sid"})
        cache = web.state.audio_cache

        loads: list[str] = []
        real_audio = arch.audio

        def counted(cid):
            loads.append(cid)
            return real_audio(cid)
        arch.audio = counted

        fixed = oggfix.fix_granules(phone)
        got = w.get("/api/audio/p1")
        check("手机那样的文件:给出去的是改好的(长度不变、每页 CRC 都对、第一个音频页 granule 960)",
              got.status_code == 200 and got.content == fixed and got.content != phone and len(got.content) == len(phone)
              and all(p["crc_ok"] for p in pages_of(got.content)) and pages_of(got.content)[2]["gran"] == 960
              and got.headers["content-type"] == "audio/ogg")
        check("存着的那份没动:解出来还是手机传的,sha256 还是手机的",
              real_audio("p1") == phone and arch.audio_sha256("p1") == hashlib.sha256(phone).hexdigest())
        n = len(fixed)
        for rng, (a_, b_) in (("bytes=100-4999", (100, 4999)), ("bytes=5000-", (5000, n - 1)), ("bytes=-500", (n - 500, n - 1)),
                              (f"bytes=0-{n + 100}", (0, n - 1))):
            r = w.get("/api/audio/p1", headers={"Range": rng})
            check(f"分段取 {rng}:就是改好的那份的这一段", r.status_code == 206 and r.content == fixed[a_:b_ + 1]
                  and r.headers["content-range"] == f"bytes {a_}-{b_}/{n}")
        r = w.get("/api/audio/p1", headers={"Range": f"bytes={n}-"})
        check("分段取超出末尾:416,总长是改好的那份的", r.status_code == 416 and r.headers["content-range"] == f"bytes */{n}")
        check("一次打开好几个分段请求:只解密、改了一次(其余从缓存拿)", loads == ["p1"] and cache.misses == 1 and cache.hits == 5)

        g = w.get("/api/audio/p2")
        check("本来就对的文件:原样给", g.content == good)
        j = w.get("/api/audio/p3", headers={"Range": "bytes=10-19"})
        check("不是 Ogg 的:原样给(分段也是)", j.status_code == 206 and j.content == junk[10:20])
        w.get("/api/audio/p4")
        check("缓存最多 4 段:还都在", len(cache.items) == 4)
        loads.clear()
        w.get("/api/audio/p1", headers={"Range": "bytes=0-9"})
        check("缓存里有的:不再解密", loads == [])

        t = [time.monotonic()]
        cache.clock = lambda: t[0]
        cache.items = {key: (t[0], blob) for key, (_, blob) in cache.items.items()}
        t[0] += cache.ttl_s + 1
        r = w.get("/api/audio/p1", headers={"Range": "bytes=0-9"})
        check("放了 5 分钟以上的:扔掉,重新解密、改", loads == ["p1"] and r.content == fixed[:10] and len(cache.items) == 1)

        # 第五段:最早用的那段挤出去
        loads.clear()
        for cid in ("p2", "p3", "p4"):
            w.get(f"/api/audio/{cid}")
        caps5 = [{"id": "p5", "startTime": T0 + 10 * S, "endTime": T0 + 11 * S, "durationMs": S, "timeZone": "Asia/Shanghai",
                  "sampleRate": 16000, "bitrateBps": 64000, "hasAudio": True, "segments": []}]
        assert c.post("/v1/sync/captures", headers=H, json={"captures": caps5}).status_code == 200
        b5 = phone_file(100, start_stamped=True, seed=14)
        c.post(f"/v1/sync/audio?capture=p5&offset=0&total={len(b5)}&sha256={hashlib.sha256(b5).hexdigest()}", headers=H, content=b5)
        w.get("/api/audio/p5")
        check("满 4 段再来一段:最早用的(p1)挤出去", len(cache.items) == 4 and not any(k_[1] == "p1" for k_ in cache.items))

        # 忘掉了:sha256 没了,缓存里那份跟着扔,回 404(不能再从内存里放出来)
        res = arch.forget([{"id": "fg-p5", "startMs": T0 + 10 * S, "endMs": T0 + 11 * S, "createdAt": 1}])
        r = w.get("/api/audio/p5", headers={"Range": "bytes=0-9"})
        check("忘掉的那段:404,缓存里的也扔了", res == ["fg-p5"] and r.status_code == 404
              and not any(k_[1] == "p5" for k_ in cache.items))

        # 忘掉经前门(手机同步):不等下一次有人听,这个人缓存着的录音马上全扔
        check("前门的 state 上挂着同一个缓存", c.app.state.audio_cache is cache)
        w.get("/api/audio/p2")
        w.get("/api/audio/p3")
        n_before = sum(1 for k_ in cache.items if k_[0] == gm.id)
        r = c.post("/v1/sync/forget", headers=H,
                   json={"spans": [{"id": "fg-p4", "startMs": T0 + 3 * S, "endMs": T0 + 4 * S, "createdAt": 2}]})
        check("经前门忘掉一段:没有人再听,缓存里这个人的录音也马上没了",
              r.status_code == 200 and n_before >= 2 and not any(k_[0] == gm.id for k_ in cache.items))
        w.get("/api/audio/p2")
        check("没忘掉的照样能听(重新解密、放进缓存)", any(k_[1] == "p2" for k_ in cache.items))

        before = cache.hits
        w2 = TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "nope"})
        check("没登录:401,碰不到缓存", w2.get("/api/audio/p2").status_code == 401 and cache.hits == before)
        # 另一个成员问同一个录音编号:缓存按成员分开,拿不到奶奶的
        gp = reg.add_person("爷爷")
        _, kg = reg.add_device(gp.id, "爷爷的手机")
        c.post("/v1/sync/hello", headers={"Authorization": f"Bearer {http_token_of(kg)}"}, json={"settings": {"archive": "full"}})
        web.state.sessions["sid2"] = WebSession(gp.id, "b", 0, False)
        w3 = TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "sid2"})
        check("另一个成员问奶奶缓存着的录音编号:404,拿不到", w3.get("/api/audio/p2").status_code == 404 and cache.hits == before)
        arch.audio = real_audio

        # 抹掉归档经前门:缓存里这个人的马上扔,别人的不动
        cache.put(gp.id, "x1", "s" * 64, b"grandpa")
        w.get("/api/audio/p2")
        r = c.post("/v1/archive/erase", headers=H, json={"confirm": "erase-my-archive"})
        check("抹掉归档:这个人缓存着的录音马上没了,别的成员的还在",
              r.status_code == 200 and not any(k_[0] == gm.id for k_ in cache.items)
              and any(k_[0] == gp.id for k_ in cache.items))

    # 到点的不靠下一次请求:事件循环上的定时器扫掉
    import asyncio

    from aac_companion.web import AudioCache

    async def timed() -> tuple[bool, bool, bool, int]:
        ac = AudioCache(ttl_s=0.5)
        ac.put("p", "c", "s" * 64, b"x" * 10)
        armed = ac._timer is not None
        await asyncio.sleep(1.3)                          # 定时器 1 秒一扫;放的时长 0.5 秒
        gone = not ac.items
        idle = ac._timer is None                          # 扔空了:定时器停了,不空转
        ac.put("p", "c", "s" * 64, b"y")
        ac.put("p", "d", "t" * 64, b"z")
        ac.put("q", "c", "u" * 64, b"w")
        n = ac.drop("p")
        return armed, gone, idle, n * 10 + len(ac.items)
    armed, gone, idle, n = asyncio.run(timed())
    check("放进去就定了扫的定时器;到点没人听也扔掉;扔空了定时器停", armed and gone and idle)
    check("drop(成员):只扔这个人的", n == 21)
    ac = AudioCache()
    ac.put("p", "c", "s" * 64, b"x")
    check("不在事件循环里(比如命令行):照样能放,不定定时器", ac._timer is None and len(ac.items) == 1)


def test_around_bounds() -> None:
    """around 找"盖住这一刻的录音"只往回看 LONGEST_CAPTURE_MS(走索引);接缝上、长切片里照样找得到。"""
    print("前后的原话:找录音只看有限的一段")
    import hashlib

    from aac_companion.archive import LONGEST_CAPTURE_MS, Archive

    d = Path(tempfile.mkdtemp(prefix="aac-around-"))
    a = Archive(d, "p")

    def cap(cid, start, dur, starts):
        return {"id": cid, "startTime": start, "endTime": start + dur, "durationMs": dur, "timeZone": "Asia/Shanghai",
                "sampleRate": 16000, "bitrateBps": 24000, "hasAudio": True,
                "segments": [{"startMs": t, "endMs": t + 3_000, "text": f"句{cid}{t}", "language": "zh", "engine": "sherpa"}
                             for t in starts]}
    long_ms = LONGEST_CAPTURE_MS - 60_000                       # 差一分钟一小时的长切片
    caps = [cap("s1", T0, 180_000, [0, 170_000]), cap("s2", T0 + 180_000, 180_000, [0, 90_000]),
            cap("L", T0 + 3_600_000, long_ms, [0, long_ms - 30_000])]
    a.put_captures("dev1", caps)
    for c in caps:
        blob = os.urandom(500)
        a.put_audio_chunk(c["id"], 0, len(blob), hashlib.sha256(blob).hexdigest(), blob)
    r = a.around(T0 + 180_000)
    check("接缝上:放后一段,从 0 秒", r["audio"] == {"capture": "s2", "offsetS": 0.0} and r["cited"] == "s2:0")
    r = a.around(T0 + 179_999)
    check("接缝前 1 毫秒:放前一段", r["audio"]["capture"] == "s1")
    r = a.around(T0 + 3_600_000 + long_ms - 30_000)
    check("长切片的末尾(开始在 59 分钟前):照样找到", r["audio"] == {"capture": "L", "offsetS": (long_ms - 30_000) / 1000})
    r = a.around(T0 + 3_600_000 + long_ms + 600_000)
    check("录音都过了的时刻:没有音频", r["audio"] is None)
    # 空白段(留着是为了分段,笔记一段的开头可能就是它)不当"引的那句",也不拿它定是哪台手机
    TB = T0 + 20 * 3_600_000
    blank = lambda cid, start, segs: {"id": cid, "startTime": start, "endTime": start + 60_000, "durationMs": 60_000,
                                      "timeZone": "Asia/Shanghai", "sampleRate": 16000, "bitrateBps": 24000, "hasAudio": True,
                                      "segments": [{"startMs": t0, "endMs": t1, "text": tx, "language": "zh", "engine": "sherpa"}
                                                   for t0, t1, tx in segs]}
    a.put_captures("dev1", [blank("capA", TB, [(0, 400, ""), (600, 3_000, "你好今天开会")])])
    r = a.around(TB)
    check("最近的是空白段:引的是它后面那句(列表里有、能加粗)", r["cited"] == "capA:600"
          and [x["ref"] for x in r["sentences"]] == ["capA:600"])
    TC = TB + 3_600_000
    a.put_captures("dev1", [blank("capP", TC - 1_000, [(1_600, 4_000, "预算定了五十万")])])        # 话在 TC+600
    a.put_captures("dev2", [blank("capQ", TC, [(0, 300, "  "), (20_000, 22_000, "另一台的话")])])  # 空白段正好在 TC
    for cid in ("capA", "capP", "capQ"):
        blob = os.urandom(300)
        a.put_audio_chunk(cid, 0, len(blob), hashlib.sha256(blob).hexdigest(), blob)
    r = a.around(TC)
    check("另一台手机的空白段正好在这一刻:还是挑说话的那台", r["cited"] == "capP:1600" and r["audio"]["capture"] == "capP"
          and [x["text"] for x in r["sentences"]] == ["预算定了五十万"] and r["otherPhones"] == 1)
    a.put_captures("dev2", [blank("capR", TC + 7_200_000, [(0, 300, ""), (60_000, 61_000, "")])])
    r = a.around(TC + 7_200_000 + 30_000)
    check("附近只有空白段:没有引的那句、不列空白", r["cited"] is None and r["sentences"] == []
          and r["audio"] is None)   # capR 没传音频
    plan = " ".join(str(x) for x in a.db.execute(
        "EXPLAIN QUERY PLAN SELECT id, device_id, start_ms, end_ms FROM captures WHERE start_ms BETWEEN ? AND ? AND end_ms>=? "
        "AND audio_path IS NOT NULL ORDER BY start_ms DESC LIMIT 64", (1, 2, 2)).fetchall())
    check("找盖住这一刻的录音走 captures_start 索引(不扫整张表)", "SEARCH" in plan and "captures_start" in plan)
    a.close()


def test_around_nav() -> None:
    """出处框的"前一段 / 后一段":同一台手机紧挨着的录音(两台手机同时在录也不串),中间隔了多久、到头了、
    长度为 0 / 没话没声音的跳过、只能看自己的归档。"""
    print("前后的原话:前一段 / 后一段")
    import threading

    from fastapi.testclient import TestClient

    from aac_companion.config import load
    from aac_companion.household import Registry, http_token_of
    from aac_companion.server import create_app
    from aac_companion.web import WebSession, create_web_app

    os.environ["AAC_COMPANION_MODEL_UPSTREAM"] = "http://127.0.0.1:9"
    os.environ["AAC_COMPANION_NOTES"] = "0"
    os.environ.pop("AAC_COMPANION_MODEL_REMOTE", None)

    class Auth:
        def enabled(self, pid): return True
        def gen(self, pid): return 0
        def browser_valid(self, pid, bid): return True
        def load(self, pid): return {"browsers": {"b": {"name": "t"}}, "codes": [], "log": [], "passkeys": {}}

    d = Path(tempfile.mkdtemp(prefix="aac-web-nav-"))
    reg = Registry(d, computer_name="测试电脑")
    gm = reg.add_person("奶奶")
    da, ka = reg.add_device(gm.id, "国内的手机")
    db_, kb = reg.add_device(gm.id, "美国的手机")
    A = {"Authorization": f"Bearer {http_token_of(ka)}"}
    B = {"Authorization": f"Bearer {http_token_of(kb)}"}
    S = 210_000
    GAP = 25 * 60_000

    def cap(cid, start, dur, starts, tag, has_audio=True, text=None):
        segs = [{"startMs": t, "endMs": t + 4_000, "text": text if text is not None else f"{tag}{t // 1000}", "language": "zh",
                 "engine": "sherpa"} for t in starts]
        return {"id": cid, "startTime": start, "endTime": start + dur, "durationMs": dur, "timeZone": "Asia/Shanghai",
                "sampleRate": 16000, "bitrateBps": 64000, "hasAudio": has_audio, "segments": segs}

    every10 = list(range(0, S, 10_000))
    # 国内这台:a0、a1 首尾相接;a1 开头一段长度为 0、没音频的 az(话在 a1 里,翻页跳过);
    # a1 后面一段没话没音频的 ae、一段只有空白段的 ab(都跳过);隔 25 分钟 a2;几小时后 a3(音频没传上来,文字在:要停);
    # 再过几小时 an(没音频、一句话,前后都没别的录音盖着)
    A2 = T0 + 2 * S + GAP
    A3 = T0 + 5 * 3_600_000
    AN = T0 + 10 * 3_600_000
    ca = [cap("a0", T0, S, every10, "甲0-"), cap("a1", T0 + S, S, every10, "甲1-"),
          cap("az", T0 + S, 0, [0, 15_000, 30_000], "甲零-", has_audio=False),
          cap("ae", T0 + 2 * S + 60_000, 60_000, [], "", has_audio=False),
          cap("ab", T0 + 2 * S + 130_000, 60_000, [0, 20_000], "", has_audio=False, text="  "),
          cap("a2", A2, S, every10, "甲2-"), cap("a3", A3, 60_000, [0, 30_000], "甲3-", has_audio=False),
          cap("an", AN, 60_000, [0], "甲n-", has_audio=False)]
    # 美国这台:和国内这台错开 105 秒、同时在录
    cb = [cap("b1", T0 + 105_000, S, every10, "乙1-"), cap("b2", T0 + 105_000 + S, S, every10, "乙2-")]
    with TestClient(create_app(load(d), registry=reg)) as c:
        for h in (A, B):
            c.post("/v1/sync/hello", headers=h, json={"settings": {"archive": "full"}})
        assert c.post("/v1/sync/captures", headers=A, json={"captures": ca}).status_code == 200
        assert c.post("/v1/sync/captures", headers=B, json={"captures": cb}).status_code == 200
        for cid in ("a0", "a1", "a2", "b1", "b2"):
            blob = os.urandom(2000)
            sha = hashlib.sha256(blob).hexdigest()
            r = c.post(f"/v1/sync/audio?capture={cid}&offset=0&total={len(blob)}&sha256={sha}",
                       headers=A if cid.startswith("a") else B, content=blob)
            assert r.status_code == 200, r.text

        web = create_web_app(c.app, 8770, auth=Auth())
        web.state.sessions["sid"] = WebSession(gm.id, "b", 0, False)
        w = TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "sid"})
        X = {"X-AAC": "1"}

        def post(o):
            return w.post("/api/around", headers=X, json=o)

        def step(cid, dr):
            return post({"captureId": cid, "dir": dr}).json()

        def who(r):
            return {s["text"][0] for s in r["sentences"]}

        def span(cid):
            x = next(x for x in ca + cb if x["id"] == cid)
            return {"id": cid, "startMs": x["startTime"], "endMs": x["endTime"], "hasAudio": cid in ("a0", "a1", "a2", "b1", "b2")}

        r = post({"atMs": T0 + 150_000}).json()
        check("打开:现在这段是 a0(起止、有音频),前面没有(第一段),后面是 a1",
              r["capture"] == span("a0") and r["prev"] is None and r["next"] == span("a1") and r["cited"] == "a0:150000")
        pa = r["phone"]
        check("认手机用的是 8 位哈希,不是设备编号", isinstance(pa, str) and len(pa) == 8 and pa not in da.id
              and da.id[:8] != pa and all(ch in "0123456789abcdef" for ch in pa))
        r1 = step("a0", "next")
        sm = [s["startMs"] for s in r1["sentences"]]
        check("后一段:a1,从 0 秒放,没有引的那句", r1["capture"] == span("a1") and r1["audio"] == {"capture": "a1", "offsetS": 0.0}
              and r1["cited"] is None and r1["phone"] == pa)
        check("后一段的话:只有这台手机的,a1 前后各 30 秒(含 a0 末尾、长度为 0 那段的话),按时间",
              who(r1) == {"甲"} and min(sm) >= T0 + S - 30_000 and max(sm) <= T0 + 2 * S + 30_000 and sm == sorted(sm)
              and any(s["text"].startswith("甲0-") for s in r1["sentences"]) and any(s["text"].startswith("甲零-") for s in r1["sentences"])
              and sum(s["ref"].startswith("a1:") for s in r1["sentences"]) == len(every10))
        check("另一台手机同一段时间的只给句数", r1["otherPhones"] > 0)
        check("a1 的前一段是 a0;后一段跳过没话没音频的、只有空白段的,是隔了 25 分钟的 a2",
              r1["prev"] == span("a0") and r1["next"] == span("a2") and r1["next"]["startMs"] - r1["capture"]["endMs"] == GAP)
        r2 = step("a1", "next")
        check("再往后:a2,前一段 a1(跳过 ab、ae),后一段 a3(没音频但有话:停)",
              r2["capture"] == span("a2") and r2["prev"] == span("a1") and r2["next"] == span("a3") and who(r2) == {"甲"}
              and r2["otherPhones"] == 0)
        r3 = step("a2", "next")
        check("a3 没音频:audio 为空,文字照列", r3["capture"] == span("a3") and r3["audio"] is None
              and [s["text"] for s in r3["sentences"]] == ["甲3-0", "甲3-30"] and r3["next"] == {**span("an"), "hasAudio": False})
        rn = step("a3", "next")
        check("最后一段:后面没有了", rn["capture"]["id"] == "an" and rn["next"] is None and rn["prev"]["id"] == "a3")
        e = post({"captureId": "an", "dir": "next"})
        check("最后一段再往后:404 no_more", e.status_code == 404 and e.json()["error"] == "no_more")
        e = post({"captureId": "a0", "dir": "prev"})
        check("第一段再往前:404 no_more", e.status_code == 404 and e.json()["error"] == "no_more")
        check("往前:a2 → a1(跳过 ab、ae、az),a1 → a0", step("a2", "prev")["capture"] == span("a1")
              and step("a1", "prev")["capture"] == span("a0"))
        check("从长度为 0 的 az 往前、往后:a0 / a2(和 a1 一样排在同一时刻、编号在后)",
              step("az", "prev")["capture"]["id"] == "a1" and step("az", "next")["capture"]["id"] == "a2")

        # 另一台手机:自己一条链,不串到国内这台
        rb = post({"atMs": T0 + 105_000 + 50_000}).json()
        check("引美国那台:现在这段 b1,后一段 b2,前面没有;phone 和国内那台不一样",
              rb["capture"] == span("b1") and rb["next"] == span("b2") and rb["prev"] is None and rb["phone"] != pa)
        rb2 = step("b1", "next")
        check("美国那台的后一段:b2,只列它的话", rb2["capture"] == span("b2") and who(rb2) == {"乙"} and rb2["otherPhones"] > 0
              and rb2["next"] is None)
        check("美国那台最后一段:不会翻到国内那台", post({"captureId": "b2", "dir": "next"}).status_code == 404)

        # 这一刻没有录音盖着:按时刻 + phone 翻
        rg = post({"atMs": AN + 20_000}).json()
        check("这一刻没有录音盖着(离最近一句 20 秒):现在这段为空,前一段是 an,后面没有",
              rg["capture"] is None and rg["audio"] is None and rg["phone"] == pa and rg["prev"]["id"] == "an" and rg["next"] is None)
        rp = post({"atMs": AN + 20_000, "phone": pa, "dir": "prev"}).json()
        check("按时刻 + phone 往前:an", rp["capture"]["id"] == "an" and rp["audio"] is None)
        mid = T0 + 2 * S + 110_000                   # a1 和 a2 中间(ae 在它前面,ab 在它后面)
        check("按时刻 + phone:往后 a2、往前 a1(没话没音频的跳过)",
              post({"atMs": mid, "phone": pa, "dir": "next"}).json()["capture"]["id"] == "a2"
              and post({"atMs": mid, "phone": pa, "dir": "prev"}).json()["capture"]["id"] == "a1")
        rq = post({"atMs": T0 + 60 * 3_600_000}).json()
        check("附近一句话都没有:没有 phone、没有前后", rq["phone"] is None and rq["prev"] is None and rq["next"] is None
              and rq["capture"] is None and rq["sentences"] == [])

        # 不对的请求
        bad = {"dir 不对": ({"captureId": "a0", "dir": "up"}, 400, "bad_dir"),
               "录音编号有怪字": ({"captureId": "a0/../x", "dir": "next"}, 400, "bad_capture"),
               "录音编号太长": ({"captureId": "a" * 65, "dir": "next"}, 400, "bad_capture"),
               "没有 phone": ({"atMs": T0, "dir": "next"}, 400, "bad_phone"),
               "时刻不是数": ({"atMs": "x", "phone": pa, "dir": "next"}, 400, "bad_time"),
               "时刻太大": ({"atMs": 10 ** 30, "phone": pa, "dir": "next"}, 400, "bad_time"),
               "没有这段录音": ({"captureId": "nope", "dir": "next"}, 404, "no_capture"),
               "没有这台手机": ({"atMs": T0, "phone": "00000000", "dir": "next"}, 404, "no_phone")}
        for what, (o, code, why) in bad.items():
            e = post(o)
            check(f"{what}:{code} {why}", e.status_code == code and e.json().get("error") == why)

        # 只能看自己的归档
        w0 = TestClient(web, base_url=f"http://{HOST}")
        check("没登录:401", w0.post("/api/around", headers=X, json={"captureId": "a0", "dir": "next"}).status_code == 401)
        gp = reg.add_person("爷爷")
        _, kg = reg.add_device(gp.id, "爷爷的手机")
        c.post("/v1/sync/hello", headers={"Authorization": f"Bearer {http_token_of(kg)}"}, json={"settings": {"archive": "full"}})
        web.state.sessions["sid2"] = WebSession(gp.id, "b", 0, False)
        w3 = TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "sid2"})
        e1 = w3.post("/api/around", headers=X, json={"captureId": "a0", "dir": "next"})
        e2 = w3.post("/api/around", headers=X, json={"atMs": T0, "phone": pa, "dir": "next"})
        check("另一个成员拿奶奶的录音编号、手机:404,看不到", e1.status_code == 404 and e1.json()["error"] == "no_capture"
              and e2.status_code == 404 and e2.json()["error"] == "no_phone")

        # 翻页在线程里做:归档的锁被占着时,别的请求照样马上回
        arch = c.app.state.archives.get(gm.id)
        with TestClient(web, base_url=f"http://{HOST}", cookies={"aac_s": "sid"}) as wl:
            held, res = threading.Event(), {}

            def hold():
                with arch.lock:
                    held.set()
                    time.sleep(1.0)
            holder = threading.Thread(target=hold)
            holder.start()
            held.wait()
            req = threading.Thread(target=lambda: res.update(r=wl.post("/api/around", headers=X, json={"captureId": "a0", "dir": "next"})))
            req.start()
            time.sleep(0.2)
            t0 = time.monotonic()
            page_ok = wl.get("/").status_code == 200
            dt = time.monotonic() - t0
            req.join()
            holder.join()
            check(f"翻页等归档的锁时,别的请求照样马上回({dt:.2f} 秒)", page_ok and dt < 0.5 and res["r"].status_code == 200)

        plans = []
        for q, args in (("SELECT id, start_ms, end_ms, audio_path IS NOT NULL FROM captures WHERE device_id IS ? AND start_ms <= ? "
                         "AND (start_ms < ? OR id < ?) ORDER BY start_ms DESC, id DESC LIMIT ?", ("d", 1, 1, "x", 64)),
                        ("SELECT id, start_ms, end_ms, audio_path IS NOT NULL FROM captures WHERE device_id IS ? AND start_ms >= ? "
                         "ORDER BY start_ms, id LIMIT ?", ("d", 1, 64)),
                        ("SELECT MIN(device_id) FROM captures WHERE device_id > ?", ("d",))):
            plans.append(" ".join(str(x) for x in arch.db.execute("EXPLAIN QUERY PLAN " + q, args).fetchall()))
        check("找前一段 / 后一段、认手机都走 captures_dev_start 索引(不扫表、不另外排序)",
              all("captures_dev_start" in p and "SEARCH" in p and "TEMP B-TREE" not in p for p in plans))

        # 连着一大串空的(没话没音频)也找得到后面那段,只是不会无限地找
        from aac_companion import archive as archmod
        filler = [cap(f"f{k:04d}", A3 + 120_000 + k * 1_000, 500, [], "", has_audio=False) for k in range(archmod.AROUND_SCAN_BATCH * 2 + 5)]
        arch.put_captures(da.id, filler)
        check("a3 后面隔着 130 多段空的:后一段还是 an", step("a3", "next")["capture"]["id"] == "an"
              and step("an", "prev")["capture"]["id"] == "a3")


def main() -> None:
    test_units()
    test_around_two_phones()
    test_audio_ogg_fix()
    test_around_bounds()
    test_around_nav()
    test_web()
    test_email()
    test_passkey()
    test_phones()
    print(f"✅ 网页访问测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
