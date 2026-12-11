"""网页访问(web.py、webauth.py;HH-15 到 HH-21):手机设凭据、口令 + 验证器登录、抄写码一次性、试错上限、
会话(到时、登出、所有浏览器都登出、作废浏览器、关掉网页访问)、Host / Origin / X-AAC 检查、只看和问的接口、成员之间分开。
模型是假的,不连真的模型服务。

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

    def fake_call(self, model, system, user):
        return json.dumps({"answer": "研发预算五十万 [S1]", "found": True}, ensure_ascii=False), f"pc/{model}"

    notesworker.NotesWorker._call = fake_call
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


def main() -> None:
    test_units()
    test_web()
    print(f"✅ 网页访问测试全部通过({passed} 项)")


if __name__ == "__main__":
    main()
