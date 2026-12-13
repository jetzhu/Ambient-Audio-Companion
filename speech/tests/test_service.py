"""管事的进程加真的工作进程(占位引擎):接口、认人、幂等、取消、墓碑、上限、插队、电池、时限、工作进程崩了。"""
from __future__ import annotations

import asyncio
import json
import os
import signal
import time

import aiohttp
import pytest

from aac_speech_proto import frames as fr
from aac_speech_proto.asr import build_asr_body
from aac_speech_proto.messages import new_job_id
from conftest import pcm, run_service, stub_raw, wait_for


async def stub_key(c) -> str:
    caps = (await c.capabilities()).data
    return next(e["key"] for e in caps["asr"] if e["id"] == "stub")


async def raw_post(c, path, body=b"", headers=None):
    async with aiohttp.ClientSession() as s:
        async with s.post(c.base + path, data=body, headers=headers or {}) as r:
            return r.status, r.headers, await r.read()


def test_health_caps_status(tmp_path):
    async def fn(svc, c):
        async with aiohttp.ClientSession() as s:
            async with s.get(c.base + "/health") as r:            # 不要 token,只说在不在
                assert r.status == 200 and await r.json() == {"ok": True, "proto": 1}
        caps = (await c.capabilities()).data
        assert caps["proto"] == 1 and "asr.batch" in caps["features"]
        assert caps["seal"] == {"required": False, "available": False, "unsealed": True, "spool": False}
        e = caps["asr"][0]
        assert e["id"] == "stub" and e["test"] is True and e["selfTest"] == "ok" and e["diskClean"] == "unverified"
        assert e["key"].startswith("stub@none+fp32+")
        st = (await c.status()).data
        assert st["queue"] == {"live": 0, "fresh": 0, "bulk": 0, "audioSec": 0.0}
        assert st["workers"][0]["state"] == "ready" and st["workers"][0]["pid"]
        assert st["guard"]["noCore"] is True
        eng = st["engines"][0]
        assert eng["loaded"] is True and eng["loadedIn"] == ["main"]          # 5.4 的 loaded,另有 loadedIn
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_auth_and_unsealed_rules(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        jid = new_job_id()
        body = build_asr_body(fr.UNSEALED, jid, k, [pcm(0.2)])
        h = {"X-AAC-Job": jid, "X-AAC-Seal": "none"}
        st, _, _ = await raw_post(c, "/v1/asr/jobs", body, h)
        assert st == 401                                                     # 没有 token
        st, _, _ = await raw_post(c, "/v1/asr/jobs", body, {**h, "Authorization": "Bearer nope"})
        assert st == 401
        st, _, b = await raw_post(c, "/v1/asr/jobs", body, {"X-AAC-Job": jid, "Authorization": f"Bearer {c.token}"})
        assert st == 501 and json.loads(b)["error"] == "sealing_unavailable"     # 封着的:S1 以前不收
        st, _, _ = await raw_post(c, "/v1/session", b"{}", {"Authorization": f"Bearer {c.token}"})
        assert st == 501
        # 不是本机登记的电脑:即使从 127.0.0.1 来,也不收不封的请求(6.7)
        from aac_speech.clients import ClientStore
        from aac_speech_proto.messages import http_token_of
        store = ClientStore(svc.cfg.data_dir)
        rows = store._read_raw()
        from aac_speech_proto.messages import client_id_of, new_node_key
        rk = new_node_key()
        rows.append({"id": client_id_of(rk), "name": "remote", "key": rk, "wrap": "file-v1", "local": False,
                     "created": 0, "claimBy": None, "claimed": True})
        store._write_raw(rows)
        st, _, b = await raw_post(c, "/v1/asr/jobs", body, {**h, "Authorization": f"Bearer {http_token_of(rk)}"})
        assert st == 403 and json.loads(b)["error"] == "unsealed_not_allowed"
        assert svc.auth_failures >= 1
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_unsealed_refused_when_not_allowed(tmp_path):
    raw = stub_raw(tmp_path)
    raw["service"]["allow_unsealed"] = False

    async def fn(svc, c):
        k = await stub_key(c)
        _, r = await c.submit(k, [pcm(0.2)])
        assert r.status == 403 and r.data["error"] == "unsealed_not_allowed"
    run_service(raw, tmp_path, fn)


def test_job_result_idempotent_conflict_drop(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        jid = new_job_id()
        body = build_asr_body(fr.UNSEALED, jid, k, [pcm(1.0), pcm(0.5, 2)], priority="fresh",
                              content={"lang": "en", "context": {"hotwords": ["李工"]}})
        _, r = await c.submit(k, [], job_id=jid, body=body, wait=20)
        assert r.status == 200
        res = r.data["result"]
        assert res["engine"] == k and res["test"] is True
        assert [it["n"] for it in res["items"]] == [0, 1]
        assert all(it["text"] == "" and it["stub"] is True and it["error"] is None for it in res["items"])
        assert res["timing"]["audioMs"] == 1500 and res["timing"]["cryptoMs"] == 0
        done = svc.jobs.done_count
        # 原样重发:同一个作业,不算第二遍,回同一份字节
        _, r2 = await c.submit(k, [], job_id=jid, body=body, wait=5)
        assert r2.status == 200 and r2.data == r.data and svc.jobs.done_count == done
        # 同一个编号,不一样的请求体
        other = build_asr_body(fr.UNSEALED, jid, k, [pcm(1.0, 3)])
        _, r3 = await c.submit(k, [], job_id=jid, body=other)
        assert r3.status == 409
        # 重取得到同一份
        r4 = await c.job(jid, wait=0)
        assert r4.status == 200 and r4.data == r.data
        # 下一个作业的调度头里说"收好了":丢掉结果,编号进墓碑
        _, r5 = await c.submit(k, [], body=build_asr_body(fr.UNSEALED, (j2 := new_job_id()), k, [pcm(0.1)], drop=[jid]),
                               job_id=j2, wait=10)
        assert r5.status == 200
        assert (await c.job(jid, wait=0)).status == 410
        _, r6 = await c.submit(k, [], job_id=jid, body=body)
        assert r6.status == 410 and r6.data["error"] == "job_gone"
        assert (await c.job(new_job_id(), wait=0)).status == 404
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_bad_requests(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        _, r = await c.submit("nope@none+fp32+0000", [pcm(0.1)])
        assert r.status == 422 and r.data["error"] == "unknown_engine"
        _, r = await c.submit(k, [pcm(31)])
        assert r.status == 413
        jid = new_job_id()
        body = build_asr_body(fr.UNSEALED, jid, k, [pcm(0.5)])
        _, r = await c.submit(k, [], job_id=jid, body=body[:-10])
        assert r.status == 400 and r.data["error"] == "bad_frame"                 # 被截断
        w = fr.FrameWriter(fr.UNSEALED, bytes.fromhex(jid), fr.DIR_C2N)
        _, r = await c.submit(k, [], job_id=jid, body=w.frame(fr.AUDIO, b"\0\0", last=True))
        assert r.status == 400                                                       # 调度头不在最前面
        h = json.dumps({"engine": k, "items": [{"n": 0, "bytes": 4}]}).encode()
        w = fr.FrameWriter(fr.UNSEALED, bytes.fromhex(jid), fr.DIR_C2N)
        _, r = await c.submit(k, [], job_id=jid, body=w.frame(fr.HEAD, h) + w.frame(fr.AUDIO, b"\0" * 6, last=True))
        assert r.status == 400                                                       # 音频和调度头说的长度不一样
        st, _, _ = await raw_post(c, "/v1/asr/jobs", b"x", {"Authorization": f"Bearer {c.token}", "X-AAC-Seal": "none",
                                                              "X-AAC-Job": "zz"})
        assert st == 400
        # 一个都没收下
        assert svc.jobs.jobs == {}
    run_service(stub_raw(tmp_path, max_item_sec=30, max_job_mb=1), tmp_path, fn)


def test_cancel_and_tombstone(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        jid, r = await c.submit(k, [pcm(0.2)] * 5, content={"stub": {"delayMs": 400}}, wait=0.2)
        assert r.status == 202 and r.data["state"] in ("queued", "running")
        rc = await c.control({"op": "cancel", "jobs": [jid]})
        assert rc.status == 200 and rc.data == {"ok": True, "cancelled": 1}
        g = await c.job(jid, wait=0)
        assert g.status == 200 and g.data["state"] == "cancelled"
        _, again = await c.submit(k, [pcm(0.2)], job_id=jid)
        assert again.status == 410
        # 管理指令的编号用过一次就进墓碑:原样重放回 410
        cid = new_job_id()
        assert (await c.control({"op": "cancel", "all": True}, job_id=cid)).status == 200
        assert (await c.control({"op": "cancel", "all": True}, job_id=cid)).status == 410
        # 取消全部
        ids = [(await c.submit(k, [pcm(0.2)] * 3, content={"stub": {"delayMs": 300}}, wait=0))[0] for _ in range(3)]
        rc = await c.control({"op": "cancel", "all": True})
        assert rc.data["cancelled"] == 3
        for j in ids:
            assert (await c.job(j, wait=0)).data["state"] == "cancelled"
        # 先取消、后才来的编号也不收
        future = new_job_id()
        await c.control({"op": "cancel", "jobs": [future]})
        _, r = await c.submit(k, [pcm(0.1)], job_id=future)
        assert r.status == 410
        # 只封着才能做的指令,不封的这一版说做不了
        assert (await c.control({"op": "rotate", "key": "x"})).status == 422
        await wait_for(lambda: not any(w.busy for w in svc.workers))
        assert all(len(j.audio) == 0 for j in svc.jobs.jobs.values())
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_busy_limits(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        for _ in range(2):
            _, r = await c.submit(k, [pcm(0.1)] * 4, content={"stub": {"delayMs": 500}}, wait=0)
            assert r.status == 202
        _, r = await c.submit(k, [pcm(0.1)], wait=0)
        assert r.status == 429 and int(r.headers["Retry-After"]) >= 2 and r.data["error"] == "busy"
        _, r = await c.submit(k, [pcm(0.1)], priority="live", wait=10)                 # live 另算
        assert r.status == 200
        await c.control({"op": "cancel", "all": True})
    run_service(stub_raw(tmp_path, max_inflight=2), tmp_path, fn)


def test_live_preempts_bulk(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        bulk_id, _ = await c.submit(k, [pcm(0.1)] * 8, priority="bulk", content={"stub": {"delayMs": 300}}, wait=0.4)
        t0 = time.monotonic()
        _, r = await c.submit(k, [pcm(0.1)], priority="live", wait=10)
        took = time.monotonic() - t0
        assert r.status == 200
        assert took < 1.5                                     # 最多等手上那一段(0.3 秒),不等整个大批量(2.4 秒)
        b = await c.job(bulk_id, wait=0)
        assert b.status == 202 and b.data["state"] == "running"
        assert (await c.job(bulk_id, wait=20)).status == 200
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_live_worker_takes_live_only(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        st = (await c.status()).data
        assert sorted(w["role"] for w in st["workers"]) == ["live", "main"]
        bulk_id, _ = await c.submit(k, [pcm(0.1)] * 3, priority="bulk", content={"stub": {"delayMs": 2000}}, wait=0.3)
        t0 = time.monotonic()
        _, r = await c.submit(k, [pcm(0.1)], priority="live", wait=10)
        assert r.status == 200 and time.monotonic() - t0 < 1.0       # 常驻的 live 工作进程马上做
        await c.control({"op": "cancel", "jobs": [bulk_id]})
    run_service(stub_raw(tmp_path, live_worker="on"), tmp_path, fn)


def test_battery_pauses_fresh_and_bulk(tmp_path):
    power = {"battery": True}

    async def fn(svc, c):
        k = await stub_key(c)
        st = (await c.status()).data
        assert st["paused"] == {"fresh": "battery", "bulk": "battery"}
        jid, r = await c.submit(k, [pcm(0.1)], priority="bulk", wait=0.5)
        assert r.status == 202 and r.data["state"] == "queued"
        _, r = await c.submit(k, [pcm(0.1)], priority="live", wait=10)          # live 照做
        assert r.status == 200
        power["battery"] = False
        svc._battery_at = 0                                                    # 不等 15 秒的缓存
        assert (await c.job(jid, wait=10)).status == 200
        assert (await c.status()).data["paused"] == {}
    run_service(stub_raw(tmp_path), tmp_path, fn, power=lambda: power["battery"])


def test_live_quiet_holds_bulk(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        _, r = await c.submit(k, [pcm(0.1)], priority="live", wait=10)
        assert r.status == 200
        jid, r = await c.submit(k, [pcm(0.1)], priority="bulk", wait=0.5)
        assert r.data["state"] == "queued" and (await c.status()).data["liveQuiet"] is True
        assert (await c.job(jid, wait=10)).status == 200                      # 安静期过了接着做
    run_service(stub_raw(tmp_path, live_quiet_s=2), tmp_path, fn)


def test_timeout_kills_worker_and_fails_job(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        pid0 = (await c.status()).data["workers"][0]["pid"]
        jid, r = await c.submit(k, [pcm(0.5)], content={"stub": {"hang": True}}, wait=15)
        assert r.status == 200 and r.data == {"job": jid, "state": "failed", "error": "timeout"}
        st = await wait_for(lambda: _ready_pid(c, pid0), 30)
        assert st != pid0
        _, r = await c.submit(k, [pcm(0.1)], wait=10)
        assert r.status == 200
    run_service(stub_raw(tmp_path, timeout_base_s=1.0, timeout_factor=0.0), tmp_path, fn)


async def _ready_pid(c, old):
    for w in (await c.status()).data["workers"]:
        if w["state"] == "ready" and w["pid"] != old:
            return w["pid"]
    return None


@pytest.mark.skipif(os.name != "posix", reason="kill -9 和退出码 -9")
def test_worker_kill9_mid_job(tmp_path):
    """作业算到一半 kill -9 工作进程:作业 engine_error,探活照答,工作进程被重起,之后照常。"""
    async def fn(svc, c):
        k = await stub_key(c)
        pid = (await c.status()).data["workers"][0]["pid"]
        jid, _ = await c.submit(k, [pcm(0.2)] * 2, content={"stub": {"delayMs": 3000}}, wait=0.5)
        os.kill(pid, signal.SIGKILL)
        r = await c.job(jid, wait=10)
        assert r.status == 200 and r.data["state"] == "failed" and r.data["error"] == "engine_error"
        assert (await c.health()).status == 200
        # 重起期间新的作业要么 503,要么排上
        new_pid = await wait_for(lambda: _ready_pid(c, pid), 30)
        st = (await c.status()).data
        assert st["workers"][0]["restarts"] >= 1 and st["workers"][0]["lastExit"] in (-9, 137)
        _, r = await c.submit(k, [pcm(0.2)], wait=10)
        assert r.status == 200
        assert new_pid != pid
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_crash_injection_repeated_backoff(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        for _ in range(2):
            pid = (await c.status()).data["workers"][0]["pid"]
            _, r = await c.submit(k, [pcm(0.1)], content={"stub": {"crash": True}}, wait=10)
            assert r.data.get("error") == "engine_error"
            await wait_for(lambda: _ready_pid(c, pid), 30)
        _, r = await c.submit(k, [pcm(0.1)], content={"stub": {"error": True}}, wait=10)
        assert r.data == {"job": r.data["job"], "state": "failed", "error": "engine_error"}
        _, r = await c.submit(k, [pcm(0.1)], wait=10)
        assert r.status == 200
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_engine_unavailable_while_worker_down(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        svc.restarter.close()                        # 不让它重起,看"不在"时的应答
        w = svc.workers[0]
        w.kill()
        await wait_for(lambda: w.state == "dead")
        _, r = await c.submit(k, [pcm(0.1)])
        assert r.status == 503 and r.data["error"] == "engine_unavailable"
        assert (await c.status()).status == 200
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_queued_ttl_expires(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        jid, r = await c.submit(k, [pcm(0.1)], wait=0)                 # 用电池:bulk 停着,排着不动
        await asyncio.sleep(2.5)
        g = await c.job(jid, wait=0)
        assert g.data["state"] == "expired"
    run_service(stub_raw(tmp_path, queued_ttl_s=1), tmp_path, fn, power=lambda: True)


def test_warm_and_bench(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        r = await c.control({"op": "warm", "kind": "asr", "engine": k, "holdS": 30})
        assert r.status == 200 and r.data["ok"] is True
        assert (await c.control({"op": "warm", "engine": "x@none+fp32+0000"})).status == 422
        r = await c.control({"op": "bench", "kind": "asr", "engine": k, "seconds": 10, "sample": "synthetic"})
        bid = r.data["bench"]

        async def done():
            b = (await c.get(f"/v1/bench/{bid}")).data
            return b if b["state"] != "running" else None
        b = await wait_for(done, 30)
        res = b["result"]
        assert b["state"] == "done" and res["engine"] == k and res["audioSec"] == 10.0 and res["sample"] == "synthetic"
        assert (svc.cfg.data_dir / "bench" / "stub.json").exists()
        # 量速度的作业不算在这台电脑的名下,也不出现在排队的数里
        assert (await c.status()).data["queue"]["bulk"] == 0
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_no_content_in_logs_or_status(tmp_path):
    secret = "绝密的热词 SECRETWORD 42"
    logf = tmp_path / "svc.log"

    async def fn(svc, c):
        k = await stub_key(c)
        _, r = await c.submit(k, [pcm(0.3)], content={"lang": "zh", "context": {"hotwords": [secret]},
                                                      "stub": {"echo": True, "print": True}}, wait=10)
        assert r.data["result"]["items"][0]["text"] == secret          # echo:内容只在结果里
        # print:引擎把它打印到标准输出、标准错误(含直接写描述符 1、2)。作业照样成(没写进回话的管道)
        jid, _ = await c.submit(k, [pcm(0.3)], content={"context": {"hotwords": [secret]}, "stub": {"error": True}}, wait=10)
        st = json.dumps((await c.status()).data, ensure_ascii=False)
        caps = json.dumps((await c.capabilities()).data, ensure_ascii=False)
        assert "SECRETWORD" not in st and "SECRETWORD" not in caps
        from aac_speech import log
        log.event("probe", text=secret, ok="fine")                     # 就算有人把内容交给日志,也写不进去
    run_service(stub_raw(tmp_path), tmp_path, fn, log_file=logf)
    text = logf.read_text(encoding="utf-8")
    assert "job_in" in text and "job_done" in text and "job_failed" in text
    assert "SECRETWORD" not in text and "绝密" not in text
    assert "text=<redacted>" in text
    for p in (tmp_path / "data").rglob("*"):
        if p.is_file():
            assert b"SECRETWORD" not in p.read_bytes()
