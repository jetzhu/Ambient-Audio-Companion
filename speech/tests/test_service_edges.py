"""复审找到的那些边角(2026-12-12):时限杀进程时的竞争、上传途中取消、各种没接住的错、占位子、过期、
引擎不在时排着的作业、先占端口、运行目录、别人家的日志。每一条都是先能复现、改了以后才过的。"""
from __future__ import annotations

import asyncio
import gc
import json
import os
import socket
import stat
import time

import pytest

from aac_speech_proto import frames as fr
from aac_speech_proto.asr import build_asr_body
from aac_speech_proto.messages import new_job_id
from conftest import pcm, run_service, stub_raw, wait_for


async def stub_key(c) -> str:
    caps = (await c.capabilities()).data
    return next(e["key"] for e in caps["asr"] if e["id"] == "stub")


async def slow_post(c, jid: str, body: bytes, cut: int, pause: float, wait: float = 5):
    """分两截发一个作业:先发 cut 字节,停 pause 秒,再发剩下的。"""
    async def gen():
        yield body[:cut]
        await asyncio.sleep(pause)
        yield body[cut:]
    h = c._h({"X-AAC-Job": jid, "Content-Type": fr.CONTENT_TYPE})
    async with c._s.post(f"{c.base}/v1/asr/jobs?wait={wait}", data=gen(), headers=h) as r:
        return r.status, await r.read()


def test_timeout_does_not_fail_the_job_queued_behind(tmp_path):
    """时限到了杀工作进程:排在后面的作业不许交给这个正在被杀的进程(原来它跟着 engine_error)。"""
    async def fn(svc, c):
        k = await stub_key(c)
        t1 = asyncio.create_task(c.submit(k, [pcm(0.5)], content={"stub": {"hang": True}}, wait=15))
        await asyncio.sleep(0.2)
        t2 = asyncio.create_task(c.submit(k, [pcm(0.5)], wait=20))
        r1, r2 = (await t1)[1], (await t2)[1]
        assert r1.data.get("state") == "failed" and r1.data.get("error") == "timeout"
        if r2.status == 202:
            r2 = await c.until_done(r2.data["job"], r2, 20)
        assert r2.status == 200 and r2.data["state"] == "done", r2.data
    run_service(stub_raw(tmp_path, timeout_base_s=1.0, timeout_factor=0.0), tmp_path, fn)


def test_cancel_while_uploading(tmp_path):
    """上传途中取消(9.6 忘掉一段时要这样):取消写了墓碑,上传读完以后也不收。"cancel all" 也一样。"""
    async def fn(svc, c):
        k = await stub_key(c)
        jid = new_job_id()
        body = build_asr_body(fr.UNSEALED, jid, k, [pcm(1.0)])
        t = asyncio.create_task(slow_post(c, jid, body, 200, 0.6))
        await asyncio.sleep(0.2)
        assert (await c.control({"op": "cancel", "jobs": [jid]})).status == 200
        st, b = await t
        assert st == 410 and json.loads(b)["error"] == "job_gone"
        assert not any(j.id == jid for j in svc.jobs.jobs.values())

        jid2 = new_job_id()
        body2 = build_asr_body(fr.UNSEALED, jid2, k, [pcm(1.0)])
        t = asyncio.create_task(slow_post(c, jid2, body2, 200, 0.6))
        await asyncio.sleep(0.2)
        assert (await c.control({"op": "cancel", "all": True})).status == 200
        st, b = await t
        assert st == 410
        assert (await c.job(jid2, wait=0)).data["state"] == "cancelled"
        assert svc.jobs.jobs == {} and svc.jobs.client_bytes() == 0     # 占的位子也放掉了
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_bad_content_and_heads_are_400_not_500(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        jid = new_job_id()
        w = fr.FrameWriter(fr.UNSEALED, bytes.fromhex(jid), fr.DIR_C2N)
        a = pcm(0.2)
        head = {"engine": k, "items": [{"n": 0, "bytes": len(a)}]}
        lone = b'{"lang":"auto","context":{"hotwords":["\\ud800AACSECRETHOTWORD"]}}'      # 落单的代理码
        body = w.frame(fr.HEAD, json.dumps(head).encode()) + w.frame(fr.CONTENT, lone) + w.frame(fr.AUDIO, a, last=True)
        _, r = await c.submit(k, [], job_id=jid, body=body)
        assert r.status == 400 and r.data["error"] == "bad_request"
        _, r = await c.submit(k, [pcm(0.1)], content={"context": {"hotwords": ["x" * 200]}})
        assert r.status == 400
        _, r = await c.submit(k, [b""] * 1001)
        assert r.status == 413 and r.data["detail"] == "items"
        jid = new_job_id()
        w = fr.FrameWriter(fr.UNSEALED, bytes.fromhex(jid), fr.DIR_C2N)
        body = w.frame(fr.HEAD, json.dumps({**head, "audio": [1]}).encode()) + w.frame(fr.AUDIO, a, last=True)
        _, r = await c.submit(k, [], job_id=jid, body=body)
        assert r.status == 400 and r.data["error"] == "bad_request"
        for cmd in ({"op": "warm", "engine": k, "holdS": "x"}, {"op": "warm", "engine": k, "holdS": [1]},
                    {"op": "bench", "engine": k, "seconds": None}, {"op": "bench", "engine": k, "seconds": 1e400}):
            r = await c.control(cmd)
            assert r.status == 400 and r.data["error"] == "bad_request", cmd
        r = await c.control({"op": "warm", "engine": ["not", "a", "string"]})
        assert r.status == 422
        assert svc.jobs.jobs == {}
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_unexpected_errors_still_end_the_job(tmp_path, monkeypatch):
    """_run_batch 原来只接时限和工作进程死了:别的错让作业一直"在算",占着位子,音频和热词一直在内存里。"""
    from aac_speech_proto import pipe
    from aac_speech_proto.frames import FrameError

    async def fn(svc, c):
        k = await stub_key(c)
        real_pack = pipe.pack

        def pack(head, payload=b""):
            if head.get("op") == "asr" and head["opts"].get("context", {}).get("hotwords") == ["boom"]:
                raise pipe.PipeError("消息太大")
            return real_pack(head, payload)
        monkeypatch.setattr(pipe, "pack", pack)
        jid, r = await c.submit(k, [pcm(0.2)], content={"context": {"hotwords": ["boom"]}}, wait=5)
        assert r.data == {"job": jid, "state": "failed", "error": "engine_error"}
        w = svc.workers[0]
        assert w._pending == {} and not w.busy and w.state == "ready"      # 工作进程没事,没漏掉等着的 future

        real_complete = svc._complete

        def complete(job, st):
            raise FrameError("一帧太大")
        svc._complete = complete
        jid, r = await c.submit(k, [pcm(0.2)], wait=5)
        assert r.data == {"job": jid, "state": "failed", "error": "engine_error"}
        svc._complete = real_complete
        _, r = await c.submit(k, [pcm(0.2)], wait=5)
        assert r.status == 200
        assert (await c.status()).data["running"] == 0
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_polling_keeps_a_queued_job(tmp_path):
    """8.7:排着的不计时,只要电脑还在问;不来问了才过期。"""
    async def fn(svc, c):
        k = await stub_key(c)
        jid, r = await c.submit(k, [pcm(0.1)], wait=0)          # 用电池:bulk 停着
        t0 = time.monotonic()
        while time.monotonic() - t0 < 3.0:
            r = await c.job(jid, wait=0.5)
            assert r.data["state"] == "queued"
        await asyncio.sleep(2.5)
        assert (await c.job(jid, wait=0)).data["state"] == "expired"
    run_service(stub_raw(tmp_path, queued_ttl_s=1), tmp_path, fn, power=lambda: True)


def test_parallel_uploads_take_slots_at_the_head(tmp_path):
    """上限在调度头到的时候就占上:同一台电脑同时开很多个上传,也只有占得到位子的能分配缓冲区。"""
    async def fn(svc, c):
        k = await stub_key(c)
        posts = []
        for _ in range(4):
            jid = new_job_id()
            posts.append(asyncio.create_task(slow_post(c, jid, build_asr_body(fr.UNSEALED, jid, k, [pcm(0.5)]),
                                                       400, 0.8, wait=0)))
        res = await asyncio.gather(*posts)
        codes = sorted(st for st, _ in res)
        assert codes == [202, 202, 429, 429], codes
        await c.control({"op": "cancel", "all": True})
        assert svc.jobs._reserved == {}
    run_service(stub_raw(tmp_path, max_inflight=2), tmp_path, fn, power=lambda: True)


def test_bench_one_at_a_time_and_outside_client_queue(tmp_path):
    async def fn(svc, c):
        k = await stub_key(c)
        r = await c.control({"op": "bench", "engine": k, "seconds": 60, "sample": "synthetic"})   # 用电池:排着不动
        assert r.status == 200
        r2 = await c.control({"op": "bench", "engine": k, "seconds": 10, "sample": "synthetic"})
        assert r2.status == 429                                   # 同时只量一个
        _, r = await c.submit(k, [pcm(20.0)], wait=0)              # 量速度的 1.9 MB 不占电脑的 queue_mb
        assert r.status == 202
        await c.control({"op": "cancel", "all": True})
    run_service(stub_raw(tmp_path, queue_mb=2, max_job_mb=2), tmp_path, fn, power=lambda: True)


def test_live_still_served_while_main_worker_is_down(tmp_path):
    """8.6:main 工作进程在重起时,live 有自己的常驻工作进程,照做;fresh、bulk 回 503。"""
    async def fn(svc, c):
        k = await stub_key(c)
        svc.restarter.close()
        main = next(w for w in svc.workers if w.role == "main")
        main.kill()
        await wait_for(lambda: main.state == "dead")
        _, r = await c.submit(k, [pcm(0.1)], priority="live", wait=10)
        assert r.status == 200
        _, r = await c.submit(k, [pcm(0.1)], priority="bulk")
        assert r.status == 503
    run_service(stub_raw(tmp_path, live_worker="on"), tmp_path, fn)


def test_queued_jobs_fail_when_the_engine_cannot_come_back(tmp_path):
    """工作进程连着起不来:它的引擎排着的作业马上 engine_error,不让电脑干等一个小时。"""
    async def fn(svc, c):
        k = await stub_key(c)
        jid, r = await c.submit(k, [pcm(0.1)], wait=0)          # 用电池:排着
        assert r.data["state"] == "queued"
        w = svc.workers[0]
        w.python = str(tmp_path / "no-such-python")
        w.kill()
        r = await c.job(jid, wait=15)
        assert r.data == {"job": jid, "state": "failed", "error": "engine_error"}
        assert w.start_failures >= 2
    run_service(stub_raw(tmp_path), tmp_path, fn, power=lambda: True)


@pytest.mark.skipif(os.name != "posix", reason="nice 值")
def test_main_worker_runs_below_live(tmp_path):
    async def fn(svc, c):
        pids = {w.role: w.pid for w in svc.workers}
        assert os.getpriority(os.PRIO_PROCESS, pids["main"]) > os.getpriority(os.PRIO_PROCESS, pids["live"])
    run_service(stub_raw(tmp_path, live_worker="on"), tmp_path, fn)


def test_port_taken_fails_before_starting_workers(tmp_path):
    from aac_speech.config import from_dict
    from aac_speech.server import Service
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    s.listen(1)
    raw = stub_raw(tmp_path)
    raw["service"]["listen"] = f"127.0.0.1:{s.getsockname()[1]}"

    async def main():
        svc = Service(from_dict(raw, tmp_path), power_probe=lambda: False)
        t0 = time.monotonic()
        try:
            with pytest.raises(OSError):
                await svc.start()
            assert svc.workers == [] and time.monotonic() - t0 < 2      # 没先把模型装一遍
        finally:
            await svc.stop()
    try:
        asyncio.run(main())
    finally:
        s.close()


@pytest.mark.skipif(os.name != "posix", reason="链接、属主、权限位")
def test_runtime_dir_rules(tmp_path, monkeypatch):
    from aac_speech.config import from_dict
    from aac_speech.server import RuntimeDirError, Service
    # 设置里的运行目录是个链接:不启动
    real = tmp_path / "real"
    real.mkdir()
    link = tmp_path / "link"
    link.symlink_to(real)
    raw = stub_raw(tmp_path)
    raw["service"]["runtime_dir"] = str(link)
    svc = Service(from_dict(raw, tmp_path))
    with pytest.raises(RuntimeDirError):
        svc._runtime_dir()
    # 没有 XDG_RUNTIME_DIR:名字随机、0700,不是 /tmp/aac-speech-<进程号>
    raw = stub_raw(tmp_path)
    del raw["service"]["runtime_dir"]
    monkeypatch.delenv("XDG_RUNTIME_DIR", raising=False)
    a, b = Service(from_dict(raw, tmp_path))._runtime_dir(), Service(from_dict(raw, tmp_path))._runtime_dir()
    try:
        assert a != b and a.name != f"aac-speech-{os.getpid()}"
        assert stat.S_IMODE(a.stat().st_mode) == 0o700
    finally:
        a.rmdir()
        b.rmdir()


@pytest.mark.skipif(os.name != "posix", reason="链接")
def test_planted_symlink_in_runtime_dir_is_not_followed(tmp_path):
    """别人在运行目录里放一个指向别处的链接冒充工作进程的临时目录:只删链接、重建,不跟过去。"""
    evil = tmp_path / "evil"
    (evil / "aac_speech_worker").mkdir(parents=True)
    planted = evil / "aac_speech_worker" / "__main__.py"
    planted.write_text("raise SystemExit(3)\n")
    rt = tmp_path / "run"
    rt.mkdir(mode=0o700)
    (rt / "stub-main").symlink_to(evil)

    async def fn(svc, c):
        w = svc.workers[0]
        assert w.state == "ready" and not w.tmpdir.is_symlink()
        assert stat.S_IMODE(w.tmpdir.stat().st_mode) == 0o700
        assert planted.exists()                                   # 链接那头的东西没动
        _, r = await c.submit(await stub_key(c), [pcm(0.1)], wait=10)
        assert r.status == 200
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_third_party_logs_have_no_content(tmp_path, capfd):
    """aiohttp 出错时把请求里的一截原始字节写进日志;asyncio 把没人取的异常的 repr 写进日志。
    都要接到只记类型名的出口:日志文件和标准错误里都不许有金丝雀。"""
    canary = "AACCANARYzebraquokka"
    logf = tmp_path / "svc.log"

    async def fn(svc, c):
        k = await stub_key(c)
        jid = new_job_id()
        body = build_asr_body(fr.UNSEALED, jid, k, [pcm(0.5)],
                              content={"lang": "auto", "context": {"hotwords": [canary] * 20}})
        hdr = (f"POST /v1/asr/jobs HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {c.token}\r\n"
               f"X-AAC-Seal: none\r\nX-AAC-Job: {jid}\r\nContent-Type: {fr.CONTENT_TYPE}\r\n"
               "Transfer-Encoding: chunked\r\n\r\n").encode()
        first = body[:60]
        bad = hdr + b"%x\r\n" % len(first) + first + b"\r\nZZZ" + body[60:400] + b"\r\n"   # 块长对不上
        rd, wr = await asyncio.open_connection("127.0.0.1", svc.port)
        wr.write(bad)
        await wr.drain()
        try:
            await asyncio.wait_for(rd.read(300), 5)
        except asyncio.TimeoutError:
            pass
        wr.close()

        async def boom():
            raise ValueError(f"带内容的异常 {canary}")
        t = asyncio.get_running_loop().create_task(boom())
        await asyncio.sleep(0.05)
        del t
        gc.collect()
        await asyncio.sleep(0.05)
        import logging
        logging.getLogger("aiohttp.server").error("raw bytes %s", canary, exc_info=ValueError(canary))
        from aac_speech import log
        assert logging.lastResort is log._handler                # 没有出口的记录也走只记类型名的那个
    run_service(stub_raw(tmp_path), tmp_path, fn, log_file=logf)
    text = logf.read_text(encoding="utf-8")
    out, err = capfd.readouterr()
    assert canary not in text and canary not in err and canary not in out
    assert "loop_error exc=ValueError" in text
    assert "third_party logger=aiohttp.server level=ERROR exc=ValueError" in text
