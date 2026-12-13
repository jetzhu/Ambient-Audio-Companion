"""一个模型一个服务(计划 A、C):live = false 的那一类、按引擎的上限、干活时的实时率记盘、selftest.json 改了重读、
内存涨大了换进程、要显卡的引擎在没卡的机器上、显存不够、/v1/engines、live 挡住重转的秒数(C10)。
都用占位引擎(不是转写);要显卡的那几个把 hw.gpus 换成假的。"""
from __future__ import annotations

import asyncio
import json

from aac_speech import hw
from conftest import LOCK, SENSEVOICE_DIR, pcm, run_service, stub_raw, wait_for


def two_families(tmp_path, live_worker="on", **limits):
    raw = stub_raw(tmp_path, live_worker=live_worker, **limits)
    raw["workers"] = {"big": {"live": False}}
    raw["engines"]["asr"]["big"] = {"adapter": "stub", "worker": "big"}
    return raw


async def key_of(c, name):
    caps = (await c.capabilities()).data
    return next(e for e in caps["asr"] if e["id"] == name)


def test_live_false_family_has_only_main(tmp_path):
    async def fn(svc, c):
        roles = sorted((w.family, w.role) for w in svc.workers)
        assert roles == [("big", "main"), ("stub", "live"), ("stub", "main")]
        big = await key_of(c, "big")
        assert big["liveWorker"] is False and (await key_of(c, "stub"))["liveWorker"] is True
        _, r = await c.submit(big["key"], [pcm(0.5)], priority="live", wait=10)    # live 的作业由 main 做
        assert r.status == 200 and r.data["state"] == "done"
    run_service(two_families(tmp_path), tmp_path, fn)


def test_per_engine_item_cap(tmp_path):
    raw = stub_raw(tmp_path)
    raw["engines"]["asr"]["stub"]["decode"] = {"maxItemSec": 2}
    async def fn(svc, c):
        k = (await key_of(c, "stub"))["key"]
        _, r = await c.submit(k, [pcm(1.5), pcm(2.5)], wait=5)
        assert r.status == 413 and r.data["error"] == "too_large"
        _, r = await c.submit(k, [pcm(1.5)], wait=5)
        assert r.status == 200
    run_service(raw, tmp_path, fn)


def test_work_rtf_saved_and_read_back(tmp_path):
    raw = stub_raw(tmp_path)

    async def first(svc, c):
        k = (await key_of(c, "stub"))["key"]
        _, r = await c.submit(k, [pcm(1.2)], content={"stub": {"delayMs": 200}}, wait=10)
        assert r.status == 200
        assert svc.engines["stub"].rtf is not None
        return k, svc.engines["stub"].rtf
    k, rtf = run_service(raw, tmp_path, first)
    rec = json.loads((tmp_path / "data" / "bench" / "stub.work.json").read_text())
    assert rec["engine"] == k and abs(rec["workRtf"] - round(rtf, 4)) < 1e-6
    assert set(rec) == {"engine", "workRtf", "workAudioSec", "threads", "updatedAt"}     # 只有数
    assert oct((tmp_path / "data" / "bench" / "stub.work.json").stat().st_mode & 0o777) == "0o600"

    async def second(svc, c):
        assert abs(svc.engines["stub"].rtf - round(rtf, 4)) < 1e-6
        e = await key_of(c, "stub")
        assert e["speed"]["workRtf"] == round(rtf, 4)
    run_service(raw, tmp_path, second)
    # 换了设置(引擎键变了):旧的数不算
    raw["engines"]["asr"]["stub"]["decode"] = {"maxItemSec": 9}

    async def third(svc, c):
        assert svc.engines["stub"].rtf is None
    run_service(raw, tmp_path, third)


def test_selftest_json_reloaded_while_running(tmp_path):
    async def fn(svc, c):
        e = await key_of(c, "stub")
        assert e["diskClean"] == "unverified"
        p = tmp_path / "data" / "selftest.json"
        p.write_text(json.dumps({"engines": {e["key"]: {"selfTest": "ok", "diskClean": "verified"}}}))

        async def verified():
            return (await key_of(c, "stub"))["diskClean"] == "verified"
        await wait_for(verified, 5)
    run_service(stub_raw(tmp_path), tmp_path, fn)


def test_rss_recycle(tmp_path, capfd):
    raw = stub_raw(tmp_path)
    raw["workers"] = {"stub": {"recycle_rss_mb": 100}}
    logf = tmp_path / "svc.log"

    async def fn(svc, c):
        w = next(x for x in svc.workers if x.role == "main")
        pid0 = w.pid
        k = (await key_of(c, "stub"))["key"]
        _, r = await c.submit(k, [pcm(0.3)], content={"stub": {"rssMb": 500}}, wait=10)
        assert r.status == 200 and r.data["state"] == "done"
        # 换进程的这几秒里照样收作业(排着等)
        _, r2 = await c.submit(k, [pcm(0.3)], wait=15)
        assert r2.status in (200, 202)
        if r2.status == 202:
            r2 = await c.until_done(r2.data["job"], r2, 15)
        assert r2.data["state"] == "done"
        await wait_for(lambda: w.recycles == 1 and w.state == "ready" and not w.recycling, 10)
        assert w.pid != pid0 and w.restarts == 0
        st = (await c.status()).data
        row = next(x for x in st["workers"] if x["role"] == "main")
        assert row["recycles"] == 1 and row["recycleRssMb"] == 100
        _, r = await c.submit(k, [pcm(0.3)], wait=10)          # 新进程照常干活,内存小了不再换
        assert r.status == 200
        await asyncio.sleep(0.3)
        assert w.recycles == 1
    run_service(raw, tmp_path, fn, log_file=logf)
    log = logf.read_text()
    assert "worker_recycled" in log and "worker_died" not in log


def test_live_hold_is_counted(tmp_path):
    async def fn(svc, c):
        k = (await key_of(c, "stub"))["key"]
        _, r = await c.submit(k, [pcm(0.3)], priority="live", wait=10)
        assert r.status == 200
        _, r = await c.submit(k, [pcm(0.3)], priority="bulk", wait=10)
        if r.status == 202:
            r = await c.until_done(r.data["job"], r, 10)
        assert r.data["state"] == "done"
        st = (await c.status()).data
        assert st["bulkHeldByLiveS"] >= 1.0
    run_service(stub_raw(tmp_path, live_quiet_s=2), tmp_path, fn)


def gpu_engine_raw(tmp_path, **extra):
    raw = stub_raw(tmp_path)
    raw["workers"] = {"gpu": {"runtime": "onnx", "live": False}}
    e = {"adapter": "sherpa_onnx", "worker": "gpu", "model": str(SENSEVOICE_DIR), "lock": "sensevoice-small-int8",
         "device": "cuda:0", "precision": "int8",
         "decode": {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"}}
    e.update(extra)
    raw["engines"]["asr"]["sensevoice-small"] = e
    return raw


def test_gpu_engine_on_a_pc_without_gpu(tmp_path, monkeypatch):
    """没有显卡:要显卡的那个不起工作进程(needs_gpu),别的照常;/v1/engines 里说为什么。"""
    monkeypatch.setattr(hw, "gpus", lambda: [])

    async def fn(svc, c):
        assert sorted(w.family for w in svc.workers) == ["stub"]
        st = svc.engines["sensevoice-small"]
        assert st.reason == "no_gpu" and st.key
        caps = (await c.capabilities()).data
        assert [e["id"] for e in caps["asr"]] == ["stub"]       # capabilities 只列能用的
        rep = (await c.get("/v1/engines")).data
        row = next(r for r in rep["engines"] if r["id"] == "sensevoice-small")
        assert row["configured"] and row["state"] == "needs_gpu" and row["reason"] == "no_gpu"
        assert row["gpuRequired"] is True
        srow = next(e for e in (await c.status()).data["engines"] if e["id"] == "sensevoice-small")
        assert srow["ok"] is False and srow["reason"] == "no_gpu"
        _, r = await c.submit(st.key, [pcm(0.3)], wait=5)
        assert r.status == 503
        _, r = await c.submit((await key_of(c, "stub"))["key"], [pcm(0.3)], wait=5)
        assert r.status == 200
    run_service(gpu_engine_raw(tmp_path), tmp_path, fn)


def test_vram_checked_family_by_family(tmp_path, monkeypatch):
    """两类要显卡的:一类一类地起,起第二类之前重新看显存(假的卡:起了第一类以后只剩 2 GB)。"""
    calls = []

    def fake_gpus():
        calls.append(1)
        free = 5.0 if len(calls) <= 2 else 2.0
        return [{"index": 0, "name": "fake", "vramGb": 8.0, "freeGb": free}]
    monkeypatch.setattr(hw, "gpus", fake_gpus)
    raw = stub_raw(tmp_path)
    raw["workers"] = {"g1": {"live": False}, "g2": {"live": False}}
    raw["engines"]["asr"] = {
        "s1": {"adapter": "stub", "worker": "g1", "device": "cuda:0", "vram_estimate_mb": 3000},
        "s2": {"adapter": "stub", "worker": "g2", "device": "cuda:0", "vram_estimate_mb": 3000},
        "stub": {"adapter": "stub", "worker": "stub"}}

    async def fn(svc, c):
        assert sorted(w.family for w in svc.workers) == ["g1", "stub"]
        assert svc.engines["s1"].ok and svc.engines["s2"].reason == "vram_short"
        _, r = await c.submit(svc.engines["s2"].key, [pcm(0.3)], wait=5)
        assert r.status == 503
    run_service(raw, tmp_path, fn)


def test_vram_adds_up_inside_one_family(tmp_path, monkeypatch):
    monkeypatch.setattr(hw, "gpus", lambda: [{"index": 0, "name": "fake", "vramGb": 8.0, "freeGb": 5.0}])
    raw = stub_raw(tmp_path)
    raw["engines"]["asr"] = {
        "s1": {"adapter": "stub", "worker": "g", "device": "cuda:0", "vram_estimate_mb": 3000},
        "s2": {"adapter": "stub", "worker": "g", "device": "cuda:0", "vram_estimate_mb": 3000}}

    async def fn(svc, c):
        assert svc.engines["s1"].ok and svc.engines["s2"].reason == "vram_short"
    run_service(raw, tmp_path, fn)


def test_engines_endpoint(tmp_path, monkeypatch):
    monkeypatch.setattr(hw, "gpus", lambda: [])
    raw = gpu_engine_raw(tmp_path)          # 配一个模型目录是真路径的引擎(复审:原来只有 /tmp 下面的路径,查 "/home/" 查不出)

    async def fn(svc, c):
        r = await c.get("/v1/engines", headers={"Authorization": "Bearer nope"})
        assert r.status == 401
        rep = (await c.get("/v1/engines")).data
        assert rep["catalog"]["schema"] == 1 and rep["hardware"]["gpus"] == []
        rows = {r["id"]: r for r in rep["engines"]}
        assert "stub" not in rows                              # 占位引擎不列
        fire = rows["fireredasr2-aed-int8"]
        assert fire["configured"] is False and fire["state"] == "not_configured"
        assert fire["rtf"]["value"] == 0.875 and fire["rtf"]["source"] in ("catalog-same-cpu", "catalog-other")
        assert rows["qwen3-asr-1.7b-cuda"]["state"] == "needs_gpu"
        assert rows["whisper-large-v3-cuda"]["state"] == "needs_gpu"
        assert rows["paraformer-zh-large"]["reason"] == "lock_unverified" or \
            rows["paraformer-zh-large"]["state"] == "not_in_models_lock"
        for r in rows.values():
            assert set(r) >= {"id", "configured", "state", "device", "gpuRequired", "liveWorker", "rtf"}
        assert rows["sensevoice-small"]["configured"] is True
        # 不报路径:模型目录、数据目录、运行目录都不许出现在 engines、status、capabilities 里
        texts = [json.dumps(rep, ensure_ascii=False), json.dumps((await c.status()).data, ensure_ascii=False),
                 json.dumps((await c.capabilities()).data, ensure_ascii=False)]
        for text in texts:
            for path in (str(SENSEVOICE_DIR), str(tmp_path), "/home/", "/tmp/"):
                assert path not in text, path
    run_service(raw, tmp_path, fn)


def test_selftest_json_deleted_is_not_reloaded_every_second(tmp_path):
    """复审:跑着时删了 selftest.json,原来每秒都当成"改了",日志里每秒一行 selftest_reloaded。"""
    logf = tmp_path / "svc.log"

    async def fn(svc, c):
        e = await key_of(c, "stub")
        p = tmp_path / "data" / "selftest.json"
        p.write_text(json.dumps({"engines": {e["key"]: {"selfTest": "ok", "diskClean": "verified"}}}))

        async def verified():
            return (await key_of(c, "stub"))["diskClean"] == "verified"
        await wait_for(verified, 5)
        p.unlink()

        async def unverified():
            return (await key_of(c, "stub"))["diskClean"] == "unverified"
        await wait_for(unverified, 5)
        await asyncio.sleep(3.5)
    run_service(stub_raw(tmp_path), tmp_path, fn, log_file=logf)
    assert logf.read_text().count("selftest_reloaded") == 2          # 写了一次、删了一次


def test_recycling_is_marked_before_the_next_dispatch(tmp_path):
    """复审:recycling 原来在 _recycle 这个任务里才记上;派活的那一圈先轮到时,会把下一批交给马上要退的进程。
    现在一批做完、决定换进程的那一刻(同一步里)就是 recycling,派活不会选它。"""
    raw = stub_raw(tmp_path)
    raw["workers"] = {"stub": {"recycle_rss_mb": 100}}

    async def fn(svc, c):
        w = next(x for x in svc.workers if x.role == "main")
        seen = []
        orig = svc._kick.set

        def kick():
            if w.recycle_wanted:
                seen.append(w.recycling)
                # 就在这一刻派一圈:有排着的作业也不许交给它
                busy_before = w.busy
                svc._dispatch_round()
                seen.append(w.busy == busy_before)
            orig()
        svc._kick.set = kick
        k = (await key_of(c, "stub"))["key"]
        _, r = await c.submit(k, [pcm(0.3)], content={"stub": {"rssMb": 500}}, wait=10)
        assert r.status == 200 and r.data["state"] == "done"
        await wait_for(lambda: w.recycles == 1 and w.state == "ready" and not w.recycling, 15)
        svc._kick.set = orig
        assert seen and seen[0] is True and all(seen)
    run_service(raw, tmp_path, fn)


def _service(tmp_path, raw):
    from aac_speech.config import from_dict
    from aac_speech.server import Service
    svc = Service(from_dict(raw, tmp_path))
    svc.hardware = {"gpus": [], "cpu": "test"}
    svc._engine_specs()
    return svc


def test_files_outside_the_lock_refused(tmp_path):
    """复审:files 能指到清单外的文件(没人核过散列),引擎键却还挂着清单的散列。现在不装:file_not_in_lock。"""
    raw = stub_raw(tmp_path)
    sv = {"adapter": "sherpa_onnx", "worker": "onnx", "model": str(SENSEVOICE_DIR), "lock": "sensevoice-small-int8",
          "precision": "int8", "decode": {"use_itn": True, "language": "auto", "decoding_method": "greedy_search"}}
    raw["engines"]["asr"]["sv-ok"] = dict(sv)
    raw["engines"]["asr"]["sv-bad"] = dict(sv, files={"model": "model.fp32.onnx"})
    raw["engines"]["asr"]["fire-bad"] = {"adapter": "sherpa_onnx", "worker": "onnx", "model": str(tmp_path),
                                         "lock": "fireredasr2-aed-int8", "files": {"decoder": "decoder.fp32.onnx"},
                                         "decode": {"model_type": "fire_red_asr"}}
    raw["engines"]["asr"]["qwen-dir"] = {"adapter": "sherpa_onnx", "worker": "onnx", "model": str(tmp_path / "q"),
                                         "lock": "qwen3-asr-1.7b-q8", "decode": {"model_type": "qwen3_asr"}}
    raw["engines"]["asr"]["whisper-bad"] = {"adapter": "faster_whisper", "worker": "ct2", "model": str(tmp_path),
                                            "lock": "faster-whisper-small", "files": {"model": "other.bin"}}
    svc = _service(tmp_path, raw)
    assert svc.engines["sv-bad"].reason == "file_not_in_lock"
    assert svc.engines["fire-bad"].reason == "file_not_in_lock"
    assert svc.engines["whisper-bad"].reason == "file_not_in_lock"
    assert svc.engines["qwen-dir"].reason == "model_missing"          # tokenizer/ 是清单里几个文件的子目录:名字对
    if SENSEVOICE_DIR.is_dir():
        assert svc.engines["sv-ok"].reason is None
    row = next(r for r in svc.engines_report()["engines"] if r["id"] == "sv-bad")
    assert row["state"] == "not_in_models_lock" and row["reason"] == "file_not_in_lock"


def test_synthetic_bench_not_used_for_ordering(tmp_path):
    """复审(R1):FireRed、Qwen、Whisper 在合成的声音上几乎不出字,量的数偏快:不拿来当 rtf 的出处;
    公开样本上量的才算。SenseVoice(每一帧一样多的计算)合成的也算。"""
    raw = stub_raw(tmp_path)
    raw["engines"]["asr"]["fireredasr2-aed-int8"] = {
        "adapter": "sherpa_onnx", "worker": "onnx-fire", "model": str(tmp_path), "lock": "fireredasr2-aed-int8",
        "decode": {"model_type": "fire_red_asr"}}
    raw["engines"]["asr"]["sensevoice-small"] = {
        "adapter": "sherpa_onnx", "worker": "onnx", "model": str(SENSEVOICE_DIR), "lock": "sensevoice-small-int8"}
    raw["engines"]["asr"]["whisper-small-int8"] = {
        "adapter": "faster_whisper", "worker": "ct2", "model": str(tmp_path), "lock": "faster-whisper-small"}
    svc = _service(tmp_path, raw)
    fire, sv, wh = (svc.engines[n] for n in ("fireredasr2-aed-int8", "sensevoice-small", "whisper-small-int8"))
    bench = {"rtf": 0.2, "threads": 2, "audioSec": 60.0, "measuredAt": 1}
    for st in (fire, sv, wh):
        st.speed = dict(bench, sample="synthetic")
    assert svc._measured(fire) is None and svc._measured(wh) is None
    assert svc._measured(sv)["rtfKind"] == "bench"
    entry = svc.catalog.get("fireredasr2-aed-int8")
    eff = svc._effective_rtf(svc._measured(fire), entry)
    assert eff["source"] in ("catalog-same-cpu", "catalog-other") and eff["value"] == entry["rtfRef"]["value"]
    fire.speed = dict(bench)                                         # 没写 sample 的旧记录:按合成的算
    assert svc._measured(fire) is None
    fire.speed = dict(bench, sample="public")
    assert svc._measured(fire)["rtfKind"] == "bench" and svc._measured(fire)["rtf"] == 0.2


def test_bench_records_synthetic_when_public_sample_missing(tmp_path):
    """要了 public,可配的公开样本不在:退到合成的声音,记的也要是 synthetic(原来照样记 public)。"""
    raw = stub_raw(tmp_path)
    raw["service"]["bench_sample"] = str(tmp_path / "no-such.wav")

    async def fn(svc, c):
        k = (await key_of(c, "stub"))["key"]
        r = await c.control({"op": "bench", "kind": "asr", "engine": k, "seconds": 5, "sample": "public"})
        bid = r.data["bench"]

        async def done():
            b = (await c.get(f"/v1/bench/{bid}")).data
            return b if b["state"] != "running" else None
        b = await wait_for(done, 30)
        assert b["state"] == "done" and b["result"]["sample"] == "synthetic"
        assert (await key_of(c, "stub"))["speed"]["sample"] == "synthetic"
    run_service(raw, tmp_path, fn)
