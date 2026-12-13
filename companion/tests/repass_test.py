"""电脑的归档重转(S5 的一部分;docs/speech-service-design.md §23):切法、音量、查结果、合并、账、工作、命令。
用假节点(tests/fake_speech_node.py,说真的线上格式)和合成的 Ogg/Opus 音频(PyAV 现编);不起真的语音服务、不碰 8790、
不碰 companion/data。
跑法:
    cd companion
    .venv/bin/python -m tests.repass_test
"""
from __future__ import annotations

import asyncio
import hashlib
import io
import json
import logging
import math
import os
import shutil
import struct
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
try:
    sys.stdout.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

from tests.fake_speech_node import FR_KEY, FakeNode, engine  # noqa: E402

from aac_companion.archive import Archive, Archives, day_key, speech_load_days  # noqa: E402
from aac_companion.household import Registry  # noqa: E402
from aac_companion.speech import prep, quality, sanity  # noqa: E402
from aac_companion.speech.nodes import NodeBook, NodeRecord  # noqa: E402
from aac_companion.speech.policy import Policy, PolicyError  # noqa: E402
from aac_companion.speech.repass import RepassWorker  # noqa: E402
from aac_companion.speech.router import SpeechService  # noqa: E402
from aac_companion.workqueue import WorkQueue  # noqa: E402

passed = 0
_dirs: list[Path] = []
FR = "fireredasr2-aed-int8"
CANARY = "金丝雀暗号七七"                # 手机的字里有它:日志、状态文件里都不许出现
PC_CANARY = "电脑听到的话"               # 假节点回的字里有它


def sanity_codes() -> set[str]:
    return {"too_fast", "repeat", "empty", "collapse", "collapse_short", "en_runon"}


def check(what: str, ok: bool) -> None:
    global passed
    if not ok:
        print(f"  ✗ {what}")
        raise SystemExit(1)
    passed += 1
    print(f"  ok  {what}")


def tmpdir() -> Path:
    d = Path(tempfile.mkdtemp(prefix="aac-repass-"))
    _dirs.append(d)
    return d


class LogTrap(logging.Handler):
    def __init__(self):
        super().__init__(logging.DEBUG)
        self.lines: list[str] = []

    def emit(self, record):
        self.lines.append(record.getMessage())


# ---------------------------------------------------------------- 合成音频
def opus(seconds: float, bursts: list[tuple[float, float]], amp: float = 0.01) -> bytes:
    """seconds 秒的 Ogg/Opus(16 kHz 单声道):bursts 里的时间段是一个 440 Hz 的音(amp 大约 −40 dBFS 一档),别的地方静音。"""
    import av
    n = int(seconds * 16000)
    pcm = bytearray(n * 2)
    for a, b in bursts:
        for i in range(int(a * 16000), min(n, int(b * 16000))):
            struct.pack_into("<h", pcm, i * 2, int(32767 * amp * math.sin(2 * math.pi * 440 * i / 16000)))
    buf = io.BytesIO()
    out = av.open(buf, mode="w", format="ogg")
    st = out.add_stream("libopus", rate=16000)
    st.layout = "mono"
    frame_n = 960
    pts = 0
    for i in range(0, n, frame_n):
        chunk = bytes(pcm[i * 2:(i + frame_n) * 2])
        if len(chunk) < frame_n * 2:
            chunk += bytes(frame_n * 2 - len(chunk))
        f = av.AudioFrame(format="s16", layout="mono", samples=frame_n)
        f.planes[0].update(chunk)
        f.sample_rate = 16000
        f.pts = pts
        pts += frame_n
        for p in st.encode(f):
            out.mux(p)
    for p in st.encode(None):
        out.mux(p)
    out.close()
    return buf.getvalue()


def rms_ms(pcm: bytes) -> tuple[int, float]:
    """(毫秒, RMS)"""
    import audioop
    return len(pcm) // 32, float(audioop.rms(pcm, 2)) if pcm else 0.0


# ---------------------------------------------------------------- 纯函数
def test_cut() -> None:
    print("切法(只有时间):放宽、到中点为止、首尾相接、跨切片接上、躲开")
    sp = [(0, 4000), (4000, 9000), (15000, 18000)]
    b = prep.plan_spans(sp, 30000, 2000, 2000, "midpoint")
    check("首尾相接的两句:不往对方那边放", b[0] == (0, 4000) and b[1][0] == 4000)
    check("有空档(9 秒到 15 秒):各放 2 秒,不过中点", b[1] == (4000, 11000) and b[2] == (13000, 20000))
    b = prep.plan_spans([(1000, 2000), (2500, 3000)], 30000, 2000, 2000, "midpoint")
    check("空档只有 0.5 秒:放到中点", b == [(0, 2250), (2250, 5000)])
    b = prep.plan_spans(sp, 30000, 2000, 2000, "midpoint", next_carries=True)
    check("下一条采集会把尾巴接过去:最后一句不往后放", b[2][1] == 18000)
    b = prep.plan_spans([(28000, 29500)], 30000, 2000, 2000, "none")
    check("不出采集的头尾", b == [(26000, 30000)])
    b = prep.plan_spans(sp, 30000, 2000, 2000, "midpoint", stops=[(10000, 12000)])
    check("放宽停在不转的时间的边上", b[1][1] == 10000 and b[2][0] == 13000)

    p = Policy(tmpdir()).cut_params()
    check("默认:前后 2000 毫秒、中点、不合并、跨切片接上、−20 dBFS、最多 +50 dB",
          p["padBeforeMs"] == 2000 and p["padAfterMs"] == 2000 and p["padCap"] == "midpoint" and p["merge"] == "none"
          and p["carryIn"] and p["carryInMaxMs"] == 0 and p["levelDbfs"] == -20.0 and p["maxGainDb"] == 50.0)
    S = prep.Sentence
    inp = prep.RepassInput("c2", "d", 0, 20000, "x" * 64, "2026-12-12", 0, "h",
                           [S(0, 4000, "一"), S(6000, 8000, "二"), S(10000, 10100, "短"), S(12000, 16000, "三")],
                           [(5500, 9000, "aac")],
                           prev=prep.Prev("c1", "y" * 64, 20000, 15000, []))
    plan = prep.cut_items(inp, p)
    starts = [it.start_ms for it in plan.items]
    check("AAC 说话那段里的句子不转;短句照样单独一段(放宽以后够长)", starts == [0, 10000, 12000]
          and plan.skipped["aac_only"] == 1 and plan.items[1].lo == 9000 and plan.items[1].hi == 11050)
    tiny = prep.RepassInput("c9", "d", 0, 100, "x" * 64, "2026-12-12", 0, "h", [S(0, 0, "零")], [])
    check("放宽以后还不到 300 毫秒的不转", prep.cut_items(tiny, p).skipped["too_short"] == 1)
    check("第一句从 0 开始、上一条接得上:带上上一条最后一句以后的整截", plan.items[0].carry == (15000, 20000)
          and plan.prev_window == (15000, 20000) and plan.items[0].ms == 5000 + plan.items[0].hi)
    check("要交的毫秒 = 窗口 + 接过来的那截", plan.speech_ms == sum(b - a for a, b in plan.windows) + 5000)
    p2 = dict(p, carryInMaxMs=3000)
    check("carryInMaxMs:只拿最后那几秒", prep.cut_items(inp, p2).items[0].carry == (17000, 20000))
    inp.prev.avoid = [(16000, 18000, "forgotten")]
    check("上一条里忘掉的时间:只拿它后面的", prep.cut_items(inp, p).items[0].carry == (18000, 20000))
    inp.prev = None
    check("没有上一条:不接", prep.cut_items(inp, p).items[0].carry is None)
    check("切法的数进 work_key", prep.params_hash(p) != prep.params_hash(dict(p, padBeforeMs=1000)))


def test_level_sanity_quality() -> None:
    print("音量、查结果、谁好")
    import audioop
    tone = bytearray()
    for i in range(16000 * 2):
        tone += struct.pack("<h", int(300 * math.sin(2 * math.pi * 440 * i / 16000)))
    lv = prep.level_db(tone)
    out, g = prep.normalize(bytearray(tone), -20.0, 50.0)
    check("轻声(约 −43 dBFS)调到 −20", lv < -40 and abs(prep.level_db(out) + 20) < 1.0 and g > 20)
    out2, g2 = prep.normalize(bytearray(tone), -20.0, 10.0)
    check("最多放大 maxGainDb", g2 == 10.0)
    quiet = bytearray(struct.pack("<h", 1) * 16000)
    _o, g3 = prep.normalize(quiet, -20.0, 50.0)
    check("几乎没声音的:放大也封顶 50 dB", g3 == 50.0)
    loud = bytearray(audioop.mul(bytes(tone), 2, 100.0))
    out4, g4 = prep.normalize(loud, -20.0, 50.0)
    check("太响的调下来", g4 < 0 and abs(prep.level_db(out4) + 20) < 1.5)
    check("原来那块清零", not any(loud))

    check("好的结果:没问题", sanity.check("今天下午三点开会", "今天下午三点开会", 3.0) is None)
    check("塌成三个字母(phone ≥ 8 字、≥ 1.5 秒):collapse_short",
          sanity.check("abc", "今天下午三点在会议室开会", 2.0) == "collapse_short")
    check("太快:too_fast", sanity.check("一" * 40, "今天", 2.0) == "too_fast")
    check("一直重复:repeat", sanity.check("对对对对" * 6, "对对对对" * 6, 20.0) == "repeat")
    check("长句只剩一点:collapse", sanity.check("今天", "今天下午三点在会议室开会说一下预算", 5.0) == "collapse")
    check("空的、手机也几乎没字:不算可疑(也不写空的)", sanity.check("", "嗯", 2.0) is None)

    check("FireRed 的 q 从目录(对话错误率 / 100)", abs(quality.prior_q(FR) - 0.1111) < 1e-3)
    st = {"qwenText": "电脑", "qwenEngine": f"pc/{FR}", "qwenAt": 1000}
    check("存着 FireRed、来的是手机的 SenseVoice:留存着的", quality.pick(st, {"qwenText": "x", "qwenEngine": "qwen-local",
                                                                          "qwenAt": 2000}) == "stored")
    check("存着 SenseVoice、来的是 FireRed:换", quality.pick({"qwenText": "x", "qwenEngine": "pc/sensevoice-small", "qwenAt": 1},
                                                             {"qwenText": "y", "qwenEngine": f"pc/{FR}", "qwenAt": 0})
          == "incoming")
    check("差不多好(5 % 以内):新的赢", quality.pick(st, {"qwenText": "y", "qwenEngine": f"pc/{FR}", "qwenAt": 2000}) == "incoming")
    check("知道的比不知道的好", quality.pick(st, {"qwenText": "y", "qwenEngine": "pc/somebody-new", "qwenAt": 9}) == "stored")


def test_policy() -> None:
    print("设置:默认、锁着改、验")
    d = tmpdir()
    p = Policy.load(d)
    check("出厂:关着、没选引擎", not p.repass["enabled"] and p.repass["engine"] is None and p.live["engine"] == "auto")

    def on(q):
        q.repass.update(enabled=True, engine=FR, padMs=1500)
        return q
    Policy.update(d, on, by="cli")
    p = Policy.load(d)
    check("改了、记下谁改的", p.repass["enabled"] and p.repass["padMs"] == 1500 and p.repass["setBy"] == "cli"
          and p.pad_before() == 1500)
    check("文件 0600", (os.stat(d / "speech" / "policy.json").st_mode & 0o777) == 0o600)
    for bad in ({"padMs": 5000}, {"merge": "short"}, {"enabled": True, "engine": None}, {"levelDbfs": 0}):
        try:
            Policy.update(d, lambda q, bad=bad: (q.repass.update(bad), q)[1])
            ok = False
        except PolicyError:
            ok = True
        check(f"不收 {sorted(bad)}", ok and Policy.load(d).repass["padMs"] == 1500)
    Policy.update(d, lambda q: (q.repass.update(padBeforeMs=500), q)[1])
    p = Policy.load(d)
    check("前后可以分开设", p.pad_before() == 500 and p.pad_after() == 1500)


def test_decoder() -> None:
    print("解码(PyAV,内存里):一截一截往后,窗口对得上时间")
    data = opus(20.0, [(2.0, 4.0), (12.0, 15.0)])
    d = prep.WindowDecoder(bytearray(data), [(1000, 5000), (11000, 16000)])
    d.step(3000)
    check("一次最多解 step_ms", not d.done and 2900 <= d.decoded_ms <= 3200)
    while not d.step(5000):
        pass
    a = bytes(d.pcm(1000, 5000))
    ms, _ = rms_ms(a)
    check("窗口的长度对", 3990 <= ms <= 4000)
    on = rms_ms(bytes(d.pcm(2200, 3800)))[1]
    off = rms_ms(bytes(d.pcm(1000, 1800)))[1]
    on2 = rms_ms(bytes(d.pcm(12200, 14800)))[1]
    check("有声音的地方对得上(偏差 < 200 毫秒)", on > 20 * max(1.0, off) and on2 > 20 * max(1.0, off))
    try:
        d.pcm(5000, 6000)
        ok = False
    except KeyError:
        ok = True
    check("窗口外的不给", ok)
    d.wipe()
    check("清掉以后什么都不留", all(not b for b in d.bufs))
    src = bytearray(data)
    d2 = prep.WindowDecoder(src, [(0, 20000)])
    d2.step(3000)
    check("PyAV 直接读那一块 bytearray(不先整份复制)", isinstance(d2._reader, prep._MemReader) and d2._reader._buf is src)
    d2._mu.acquire()                                # 像工作线程正在 step() 里
    d2.wipe()
    check("正在解的时候叫清掉:先不动 PyAV,记下要清", not d2.wiped and d2._wipe_req and d2._container is not None)
    d2._mu.release()
    check("那一次解完自己清:容器关上,整份 Ogg 和 PCM 都清零", d2.step(3000) and d2.wiped and d2._container is None
          and not any(src) and all(not b for b in d2.bufs))
    r = prep.align_offset(bytes(prep.decode_all(bytearray(data), [(0, 20000)]).bufs[0]), [(2000, 4000), (12000, 15000)])
    check("对一对(C11):偏移在 ±100 毫秒里", r is not None and abs(r[0]) <= 100 and r[1] > 5)


# ---------------------------------------------------------------- 归档里的账
T_DAY = 86_400_000


def cap(cid: str, start: int, dur_ms: int, sents, has_audio=True, qwen=None) -> dict:
    segs = []
    for a, b, t in sents:
        s = {"startMs": a, "endMs": b, "text": t, "language": "zh", "engine": "sherpa"}
        if qwen and t:
            s.update(qwen)
        segs.append(s)
    return {"id": cid, "startTime": start, "endTime": start + dur_ms, "durationMs": dur_ms, "timeZone": "Asia/Shanghai",
            "sampleRate": 16000, "bitrateBps": 24000, "hasAudio": has_audio, "segments": segs}


def upload(a: Archive, cid: str, data: bytes) -> None:
    sha = hashlib.sha256(data).hexdigest()
    r = a.put_audio_chunk(cid, 0, len(data), sha, data)
    assert r.get("done"), r


def ledger(a: Archive, cid: str) -> dict:
    with a.lock:
        row = a.db.execute("SELECT state, skip_reason, audio_sha256 IS NOT NULL, batch_day, attempts, engine_id, written, kept, "
                           "suspicious FROM asr_state WHERE capture_id=?", (cid,)).fetchone()
    if row is None:
        return {}
    return dict(zip(("state", "skip", "audio", "batch", "attempts", "engine", "written", "kept", "suspicious"), row))


def test_ledger() -> None:
    print("账(asr_state)、写回去、合并、忘掉、撤回")
    d = tmpdir()
    a = Archive(d, "p1")
    now = int(time.time() * 1000)
    t0 = now - 3 * 3_600_000
    heard = []
    a.on_audio = lambda pid, cid: heard.append(cid)
    a.put_captures("dev1", [cap("c1", t0, 20_000, [(0, 4000, CANARY + "第一句话"), (6000, 9000, "第二句"), (12000, 12500, "")])])
    check("文字到了:pending,等音频", ledger(a, "c1")["state"] == "pending" and not ledger(a, "c1")["audio"])
    check("进度:等音频 1 条", a.repass_progress()["captures"]["waitingAudio"] == 1)
    upload(a, "c1", b"\x01" * 1000)
    check("音频收齐:叫一声、账上记下音频", heard == ["c1"] and ledger(a, "c1")["audio"])
    inp = a.repass_input("c1", 2000)
    check("准备:只有有字的句子、时间对", [(s.start_ms, s.end_ms) for s in inp.sentences] == [(0, 4000), (6000, 9000)]
          and inp.duration_ms == 20_000 and inp.prev is None)
    sha = inp.audio_sha256
    r = a.write_pc_segments("c1", sha, inp.spans_hash, [{"startMs": 0, "endMs": 4000, "text": PC_CANARY + "一"},
                                                        {"startMs": 6000, "endMs": 9000, "text": "二"}],
                            FR, FR_KEY, "node1", "wk1", 9000, 0, now)
    segs = a.segments("c1")
    check("写回去:改了 2 句,手机的字不动,电脑的在 qwenText", r["outcome"] == "done" and r["changed"] == 2
          and segs[0]["text"].startswith(CANARY) and segs[0]["qwenText"].startswith(PC_CANARY)
          and segs[0]["qwenEngine"] == f"pc/{FR}" and ledger(a, "c1")["state"] == "done")
    check("文字刚到(< 24 小时):这一天马上要重写笔记", any(x[0] == day_key(t0, "Asia/Shanghai") for x in a.dirty_days()))

    # 手机再交一次,带着自己(手机上的模型)的 qwenText:电脑的更好,留着
    a.put_captures("dev1", [cap("c1", t0, 20_000, [(0, 4000, CANARY + "第一句话"), (6000, 9000, "第二句"), (12000, 12500, "")],
                                qwen={"qwenText": "手机模型的字", "qwenEngine": "qwen-local", "qwenAt": now + 5})])
    segs = a.segments("c1")
    check("手机再交一次(它的 q 差一点):电脑的留着", segs[0]["qwenText"].startswith(PC_CANARY) and ledger(a, "c1")["state"] == "done")

    # 手机改了一句的时间:回到 pending;旧结果写不进去(C2)
    a.put_captures("dev1", [cap("c1", t0, 20_000, [(0, 4000, CANARY + "第一句话"), (6000, 9500, "第二句改了")])])
    check("句子的时间改了:回到 pending", ledger(a, "c1")["state"] == "pending")
    segs = a.segments("c1")
    check("同一个 startMs、句尾改了:旧句子的电脑字不带过去;没改的那句照留", not segs[1].get("qwenText")
          and not segs[1].get("pcWin") and segs[0]["qwenText"].startswith(PC_CANARY) and segs[0]["pcWin"])
    a.repass_mark_running("c1", "fresh")
    r = a.write_pc_segments("c1", sha, inp.spans_hash, [{"startMs": 6000, "endMs": 9000, "text": "旧的"}], FR, FR_KEY, "n", "wk",
                            1, 0, now)
    check("旧的切法写不进去(C2):这一句跳过、回到 pending", r["moved"] == 1 and r["changed"] == 0 and ledger(a, "c1")["state"] == "pending")

    # 换了音频
    a.repass_mark_running("c1", "fresh")
    r = a.write_pc_segments("c1", "f" * 64, a.repass_input("c1").spans_hash, [], FR, FR_KEY, "n", "wk", 1, 0, now)
    check("音频换过:不写,回到 pending", r["outcome"] == "new_audio" and ledger(a, "c1")["state"] == "pending")

    # 失败:退避,6 次 failed,retry
    for _ in range(5):
        a.repass_mark_running("c1", "fresh")
        st = a.repass_mark_failed("c1", "engine_error", now)
        a.db.execute("UPDATE asr_state SET next_try_at=NULL WHERE capture_id='c1'")
    check("失败 5 次:还在 pending(等一会儿再试)", st == "pending" and ledger(a, "c1")["attempts"] == 5)
    a.repass_mark_running("c1", "fresh")
    check("第 6 次:failed", a.repass_mark_failed("c1", "engine_error", now) == "failed")
    check("retry:回到 pending、次数清零", a.repass_retry() == 1 and ledger(a, "c1")["attempts"] == 0)

    # 撤回:有 prev 的放回去
    a.repass_mark_running("c1", "fresh")
    inp = a.repass_input("c1")
    a.write_pc_segments("c1", sha, inp.spans_hash, [{"startMs": 0, "endMs": 4000, "text": "火红一"}], "fireredasr2-llm",
                        "fireredasr2-llm@x", "n", "wk2", 1, 0, now + 10)
    segs = a.segments("c1")
    check("换别的引擎(更好):写上,上一份记在 prev(只在加密的正文里)", segs[0]["qwenText"] == "火红一")
    res = a.repass_revert("fireredasr2-llm", now)
    segs = a.segments("c1")
    check("revert:放回上一份", res["sentences"] == 1 and segs[0]["qwenText"].startswith(PC_CANARY)
          and segs[0]["qwenEngine"] == f"pc/{FR}" and "prev" not in segs[0])
    res = a.repass_revert(FR, now)
    segs = a.segments("c1")
    check("revert 没有上一份的:三样清空,剩手机的字", not segs[0].get("qwenText") and segs[0]["text"].startswith(CANARY))
    check("revert 以后要标的日子排着(由工作按份额标)", a.repass_mark_queued_days(5) == 1)

    # 忘掉
    a.forget([{"id": "f1", "startMs": t0 + 5000, "endMs": t0 + 10_000}])
    check("忘掉碰到的采集:skipped(forgotten),音频没了", ledger(a, "c1")["state"] == "skipped" and ledger(a, "c1")["skip"] == "forgotten"
          and not ledger(a, "c1")["audio"])

    # 音频不会来的:不一直"等音频"
    a.put_captures("dev1", [cap("c9", t0 + 40_000, 10_000, [(0, 3000, "没音频")], has_audio=False)])
    check("手机说没有音频:skipped(no_audio),不算等音频", ledger(a, "c9")["state"] == "skipped" and ledger(a, "c9")["skip"] == "no_audio")
    a.put_captures("dev1", [cap("c9", t0 + 40_000, 10_000, [(0, 3000, "没音频")], has_audio=True)])
    check("手机后来又有音频了:回到 pending 等着", ledger(a, "c9")["state"] == "pending")
    a.put_captures("dev1", [cap("c10", t0 + 8_000, 20_000, [(12_000, 15_000, "碰到忘掉的")])])
    check("碰到忘掉的时间段(音频永远不收):skipped(forgotten)", ledger(a, "c10")["state"] == "skipped"
          and ledger(a, "c10")["skip"] == "forgotten")

    # 晚到的音频(C16)
    a.put_captures("dev1", [cap("c3", t0 + 60_000, 10_000, [(0, 3000, "晚到")])])
    a.repass_mark_skipped("c3", "no_audio")
    upload(a, "c3", b"\x02" * 500)
    check("音频晚到:skipped(no_audio) 回到 pending", ledger(a, "c3")["state"] == "pending")

    # 笔记等不等
    a.ledger_awaits = lambda: True
    lines = a.lines_between(t0 + 60_000, t0 + 70_000)
    check("重转开着、文字刚到、有音频:笔记先等着", lines and lines[0]["awaiting"])
    a.ledger_awaits = lambda: False
    check("重转关着:笔记不等", not a.lines_between(t0 + 60_000, t0 + 70_000)[0]["awaiting"])

    # 批(C6)
    old = now - 5 * T_DAY
    a.put_captures("dev1", [cap("c4", old, 10_000, [(0, 3000, "旧的一天")]), cap("c5", old + 60_000, 10_000, [(0, 3000, "旧的二")])])
    for c in ("c4", "c5"):
        upload(a, c, c.encode() * 100)
    a.db.execute("UPDATE asr_state SET first_seen_at=? WHERE capture_id IN ('c4','c5')", (old,))
    today, yest = day_key(now, "Asia/Shanghai"), day_key(now - T_DAY, "Asia/Shanghai")
    nx = a.repass_next(now, today, yest, limit=5)
    check("今天、昨天的先,旧的一天要开批", [r["cid"] for r in nx][0] == "c3" and nx[1]["needsBatch"])
    check("不许开新批时旧的不给", [r["cid"] for r in a.repass_next(now, today, yest, limit=5, allow_new_batch=False)] == ["c3"])
    od = day_key(old, "Asia/Shanghai")
    r = a.repass_open_batch(od, now)
    check("开批:两条都记上", r == {"opened": True, "n": 2})
    a.dirty_days()
    with a.lock:
        a.db.execute("DELETE FROM dirty_days")
    for c in ("c4", "c5"):
        a.repass_mark_running(c, "bulk")
        i = a.repass_input(c)
        a.write_pc_segments(c, i.audio_sha256, i.spans_hash, [{"startMs": 0, "endMs": 3000, "text": "电脑的"}], FR, FR_KEY,
                            "n", "w", 3000, 0, now)
        if c == "c4":
            check("批没做完:那一天还不标", od not in [x[0] for x in a.dirty_days()])
    check("批做完:那一天标一次,批关上", od in [x[0] for x in a.dirty_days()] and a.repass_progress()["batches"] == 0)

    # 估人声
    p = Policy(d).cut_params()
    with a.lock:
        days = speech_load_days(a.db, old - T_DAY, now + 1, p)
    check("估人声(只读时间列):每天都有、不超过录的", all(0 < v["speechMs"] <= v["recordedMs"] for v in days.values()))
    a.close()


def test_carry_load() -> None:
    print("跨切片接上:估的人声和准备的一样")
    d = tmpdir()
    a = Archive(d, "p1")
    t0 = int(time.time() * 1000) - 3_600_000
    a.put_captures("dev1", [cap("k1", t0, 20_000, [(2000, 15000, "上一条的最后一句")]),
                            cap("k2", t0 + 20_000, 20_000, [(0, 4000, "跨过来的一句"), (8000, 10000, "后面一句")]),
                            cap("k3", t0 + 20_000, 20_000, [(0, 4000, "另一部手机")])])
    with a.lock:
        a.db.execute("UPDATE captures SET device_id='dev2' WHERE id='k3'")
    for c in ("k1", "k2", "k3"):
        upload(a, c, c.encode() * 50)
    i2 = a.repass_input("k2", 2000)
    i1 = a.repass_input("k1", 2000)
    i3 = a.repass_input("k3", 2000)
    check("同一部手机、正好接上:有上一条,尾巴从它最后一句结束起", i2.prev is not None and i2.prev.cid == "k1"
          and i2.prev.tail_start_ms == 15000)
    check("上一条知道尾巴会被接走", i1.next_carries and i1.prev is None)
    check("别的手机的不接", i3.prev is None)
    p = Policy(d).cut_params()
    plan1, plan2 = prep.cut_items(i1, p), prep.cut_items(i2, p)
    check("上一条的最后一句不往后放", plan1.items[-1].hi == 15000)
    with a.lock:
        rows = __import__("aac_companion.archive", fromlist=["x"]).speech_load_rows(a.db, None, None, p)
    check("估的和准备的一样(每条采集)", rows["k1"]["speechMs"] == plan1.speech_ms and rows["k2"]["speechMs"] == plan2.speech_ms)

    # 下一条不会真的接走尾巴的(第一句没字、没音频):这一条最后一句照常往后放
    a.put_captures("dev1", [cap("k5", t0 + 100_000, 20_000, [(2000, 15000, "后面没人接")]),
                            cap("k6", t0 + 120_000, 20_000, [(0, 4000, ""), (8000, 10000, "第一句没字")]),
                            cap("k7", t0 + 200_000, 20_000, [(2000, 15000, "后面那条没音频")]),
                            cap("k8", t0 + 220_000, 20_000, [(0, 4000, "没音频的下一条")])])
    for c in ("k5", "k6", "k7"):
        upload(a, c, c.encode() * 50)
    check("下一条从 0 开始的那句没字:不接,最后一句照常放宽", not a.repass_input("k5", 2000).next_carries
          and prep.cut_items(a.repass_input("k5", 2000), p).items[-1].hi == 17000)
    check("下一条没音频:不接", not a.repass_input("k7", 2000).next_carries)

    # 电脑写的字记着用了哪几截音频;忘掉上一条采集的尾巴(句子自己没碰到)也把这一句的电脑字拿掉
    now = int(time.time() * 1000)
    it = next(x for x in plan2.items if x.start_ms == 0)
    res = [{"startMs": 0, "endMs": 4000, "text": PC_CANARY + "跨", "lo": it.lo, "hi": it.hi, "carry": list(it.carry)}]
    a.repass_mark_running("k2", "fresh")
    bad = a.write_pc_segments("k2", i2.audio_sha256, i2.spans_hash, res, FR, FR_KEY, "n", "wk", 1, 0, now, ("k1", "0" * 64))
    check("接过来的那条采集音频换了:这一句不写", bad["dropped"] == 1 and bad["changed"] == 0)
    a.repass_mark_running("k2", "fresh")
    ok = a.write_pc_segments("k2", i2.audio_sha256, i2.spans_hash, res, FR, FR_KEY, "n", "wk", 1, 0, now, ("k1", i2.prev.audio_sha256))
    s0 = a.segments("k2")[0]
    check("写了,记着用了两截:上一条的尾巴、这一条的开头", ok["changed"] == 1 and len(s0["pcWin"]) == 2
          and s0["pcWin"][1] == [t0 + 15000, t0 + 20000] and ledger(a, "k2")["state"] == "done")
    forgot = []
    a.on_forget = lambda pid, cids: forgot.extend(cids)
    a.forget([{"id": "fk", "startMs": t0 + 16_000, "endMs": t0 + 17_000}])
    s0 = a.segments("k2")[0]
    check("忘掉上一条尾巴里的一段:这一句(起止没碰到)的电脑字拿掉,剩手机的;这一条回到 pending、在做的要停",
          not s0.get("qwenText") and not s0.get("pcWin") and s0["text"] == "跨过来的一句" and ledger(a, "k2")["state"] == "pending"
          and "k2" in forgot and "k1" in forgot)
    with a.lock:
        env = a.db.execute("SELECT pc_lo_abs FROM segments WHERE capture_id='k2' AND start_ms=0").fetchone()[0]
    check("明文列也清了", env is None)
    a.close()


def test_stats() -> None:
    print("两条线的小时数:只算管着的成员,最早那天只录了一部分的不算整天;还没转的估得出来")
    from aac_companion.speech import stats as sm
    d = tmpdir()
    reg = Registry(d, computer_name="甲")
    pid = next(iter(reg.people))
    archives = Archives(d)
    a = archives.get(pid)
    now = int(time.time() * 1000)
    tz = "Asia/Shanghai"
    from datetime import datetime, timedelta
    from zoneinfo import ZoneInfo
    local = datetime.fromtimestamp(now / 1000, ZoneInfo(tz))
    day0 = (local - timedelta(hours=4)).replace(hour=4, minute=0, second=0, microsecond=0)   # 今天(凌晨 4 点换天)开始
    noon2 = int((day0 - timedelta(days=2) + timedelta(hours=8)).timestamp() * 1000)          # 前天中午:那一天只录了半天
    y = int((day0 - timedelta(days=1) + timedelta(hours=2)).timestamp() * 1000)
    a.put_captures("dev1", [cap("s1", noon2, 3_600_000, [(0, 60_000, "前天")]),
                            cap("s2", y, 3_600_000, [(0, 60_000, "昨天")])])
    for c in ("s1", "s2"):
        upload(a, c, c.encode() * 10)
    out = sm.compute(archives, reg, None, now)
    check("最早那天只录了一部分:不算整天(按 1 天除,不是 2 天)", out["days"] == 1 and abs(out["recordedHoursPerDay"] - 1.0) < 0.01)
    Policy.update(d, lambda q: (q.repass.update({"members": []}), q)[1])
    out = sm.compute(archives, reg, None, now)
    check("重转不管的成员不算", out["days"] == 0 and out["recordedHoursPerDay"] == 0.0)
    p = Policy(d).cut_params()
    n1 = a.pending_speech_ms(p)
    check("还没转的人声估得出来(只读时间、按还没做的那几天)", n1 > 0 and n1 == a.pending_speech_ms(p))
    archives.close()


# ---------------------------------------------------------------- 工作(假节点)
def text_from_audio(n: int, pcm: bytes) -> str:
    """假节点"听":按段长回一串字(每秒 3 个),段里没声音回空的。"""
    ms, r = rms_ms(pcm)
    if r < 50:
        return ""
    return PC_CANARY + "好" * max(1, int(ms / 1000 * 3) - len(PC_CANARY))


def near(got: list[int], want: list[int], tol: int = 60) -> bool:
    return len(got) == len(want) and all(abs(g - w) <= tol for g, w in zip(got, want))


class World:
    def __init__(self, node: FakeNode):
        self.d = tmpdir()
        self.reg = Registry(self.d, computer_name="甲")
        self.pid = next(iter(self.reg.people))
        b = NodeBook(self.d)
        b.add(NodeRecord(id=node.service_id, name="本机", key=node.key, addresses=[node.url], local=True, seal="auto",
                         enabled=True, created_at=int(time.time() * 1000), client_name="this-pc"))
        self.archives = Archives(self.d)
        self.queue = WorkQueue()
        self.speech = SpeechService(self.d, True, False)
        self.kicks = 0
        self.w = RepassWorker(self.archives, self.reg, self.queue, self.speech, self.d, notes_kick=self._kick)
        self.archives.repass_awaits = self.w.awaits
        self.archives.on_forget = self.w._on_forget

    def _kick(self):
        self.kicks += 1

    def policy(self, **kv):
        Policy.update(self.d, lambda q: (q.repass.update(kv), q)[1])

    async def probe(self):
        for ns in self.speech.router._sync():
            await self.speech.router.probe(ns)

    async def round(self) -> bool:
        return await self.w.round(self.w.policy())


def test_worker() -> None:
    print("重转工作:假节点、合成音频、一条一条做")
    node = FakeNode().start()
    node.with_engines = True
    node.engines = [engine(FR, rtf=0.5, live_worker=False), engine("sensevoice-small")]
    node.transcribe_fn = text_from_audio
    trap = LogTrap()
    logging.getLogger().addHandler(trap)
    logging.getLogger().setLevel(logging.INFO)
    try:
        asyncio.run(_worker(node, trap))
    finally:
        logging.getLogger().removeHandler(trap)
        node.stop()


async def _worker(node: FakeNode, trap: LogTrap) -> None:
    W = World(node)
    await W.probe()
    rows = W.speech.router.engines_view()
    fr_row = next((r for r in rows if r["id"] == FR), None)
    check("引擎表(/v1/engines):FireRed 能用、没有 live 工作进程", fr_row is not None and fr_row["usable"]
          and fr_row["liveWorker"] is False)
    check("节点的样子:只有那几项", W.speech.router.nodes_view()[0]["hardware"]["cpu"] == "fake-cpu")
    ns = W.speech.router._sync()[0]
    live = [e.id for e in W.speech.router.engines_of(ns, "auto", live=True)]
    check("实时转写不挑没有 live 工作进程的引擎(B.8)", FR not in live and "sensevoice-small" in live)

    check("出厂:关着,什么都不做", not await W.round() and W.w.state == "off")
    a = W.archives.get(W.pid)
    now = int(time.time() * 1000)
    t0 = now - 2 * 3_600_000
    long_text = CANARY + "今天下午我们一起去看看那个新的地方"
    a.put_captures("dev1", [cap("w1", t0, 20_000, [(2000, 5000, long_text), (9000, 12000, CANARY + "第二句话也挺长的一句"),
                                                   (15000, 17000, CANARY + "第三句")])])
    upload(a, "w1", opus(20.0, [(2.2, 4.8), (9.2, 11.8), (15.2, 16.8)]))
    W.policy(enabled=True, engine="whisper-large-v3")
    check("钉住的引擎节点上没有:engine_unavailable,不换别的(§G #5)", not await W.round() and W.w.state == "engine_unavailable"
          and not node.jobs)
    W.policy(engine=FR)
    check("做一条", await W.round())
    segs = a.segments("w1")
    check("三句都有电脑的字,手机的字不动", all(s.get("qwenEngine") == f"pc/{FR}" and s["qwenText"].startswith(PC_CANARY) for s in segs)
          and all(s["text"].startswith(CANARY) for s in segs))
    lens = sorted(n // 32 for j in node.jobs for n in j["sizes"])
    check("每句一段,前后各放 2 秒(不过中点、不出头尾)", near(lens, [5500, 6500, 7000]))
    check("今天的走 fresh 档", all(j["priority"] == "fresh" for j in node.jobs))
    check("账:done、改了 3 句", ledger(a, "w1")["state"] == "done" and ledger(a, "w1")["written"] == 3)
    check("预算记下节点算的毫秒(timing.inferMs)", W.w.budget.d["usedMs"] > 0 and W.w.budget.d["jobs"] == 1)
    check("叫笔记醒来", W.kicks == 1)
    check("没得做了:idle", not await W.round() and W.w.state == "idle")
    pr = W.w.progress(W.pid)
    check("进度:做完 1 条、一天做完", pr["captures"]["done"] == 1 and pr["days"]["done"] == 1 and pr["speechMsDone"] > 0
          and pr["state"] == "idle")

    # 音量:节点收到的段已经调过音量
    got = []
    node.transcribe_fn = lambda n, pcm: (got.append(prep.level_db(pcm)), text_from_audio(n, pcm))[1]
    a.put_captures("dev1", [cap("w2", t0 + 60_000, 10_000, [(1000, 4000, CANARY + "很轻的声音说的话一句")])])
    upload(a, "w2", opus(10.0, [(1.0, 4.0)], amp=0.003))
    await W.round()
    check("交给节点前调到 −20 dBFS 左右", got and abs(got[0] + 20) < 3)

    # 跨切片接上
    sizes0 = len(node.jobs)
    a.put_captures("dev1", [cap("w3", t0 + 120_000, 10_000, [(1000, 5000, CANARY + "上一条的最后一句话")]),
                            cap("w4", t0 + 130_000, 10_000, [(0, 3000, CANARY + "跨过来的那一句话说完"), (6000, 8000, CANARY + "下一句")])])
    upload(a, "w3", opus(10.0, [(1.0, 5.0), (7.0, 10.0)]))
    upload(a, "w4", opus(10.0, [(0.0, 3.0), (6.0, 8.0)]))
    await W.round()
    await W.round()
    new = [n // 32 for j in node.jobs[sizes0:] for n in j["sizes"]]
    check("上一条的最后一句不往后放(0–5 秒);跨过来的那句 = 上一条 5–10 秒 + 这一条 0–4.5 秒;下一句 4.5–10 秒",
          near(sorted(new), [5000, 5500, 9500]))

    # 塌成几个字母:可疑,不写,留手机的
    node.transcribe_fn = lambda n, pcm: "abc"
    a.put_captures("dev1", [cap("w5", t0 + 200_000, 10_000, [(1000, 5000, CANARY + "这一句挺长的有很多字")])])
    upload(a, "w5", opus(10.0, [(1.0, 5.0)]))
    await W.round()
    s5 = a.segments("w5")[0]
    check("塌了(collapse_short):不写,记成可疑", not s5.get("qwenText") and ledger(a, "w5")["suspicious"] == 1
          and ledger(a, "w5")["state"] == "done")
    whys = [W.w.budget.why(e) for e in W.w.budget.d["why"]]
    flagged = sum(v.count("1") for v in W.w.budget.d["suspicious"].values())
    check("可疑的原因按代码记了数(只有代码和次数,和可疑的段数一样多)", flagged >= 1
          and sum(sum(w.values()) for w in whys) == flagged and all(k in sanity_codes() for w in whys for k in w)
          and all(isinstance(k, str) and isinstance(v, int) for w in whys for k, v in w.items()))
    W.w._write_status(Policy.load(W.d))
    st_why = json.loads((Path(W.d) / "speech" / "repass-status.json").read_text()).get("suspicious", {}).get("why")
    check("状态文件里有可疑原因(只有代码)", isinstance(st_why, dict) and all(CANARY not in k for k in st_why))
    node.transcribe_fn = text_from_audio

    # 旧的一天:开批、走 bulk;节点用电池停了 bulk
    old = now - 4 * T_DAY
    a.put_captures("dev1", [cap("w6", old, 10_000, [(1000, 5000, CANARY + "四天前说的一句话")])])
    upload(a, "w6", opus(10.0, [(1.0, 5.0)]))
    a.db.execute("UPDATE asr_state SET first_seen_at=? WHERE capture_id='w6'", (old,))
    node.paused = {"bulk": True}
    await W.probe()
    check("节点用电池、bulk 停着:paused_battery,不交", not await W.round() and W.w.state == "paused_battery"
          and ledger(a, "w6")["state"] == "pending")
    node.paused = {}
    await W.probe()
    n0 = len(node.jobs)
    await W.round()
    check("插上电:旧的一天走 bulk、开了一个批", node.jobs[-1]["priority"] == "bulk" and len(node.jobs) == n0 + 1
          and W.w.budget.d["batchesOpened"] == 1 and ledger(a, "w6")["state"] == "done")

    # 预算
    W.w.budget.d["usedMs"] = 10 * 3_600_000
    a.put_captures("dev1", [cap("w7", t0 + 300_000, 10_000, [(1000, 5000, CANARY + "预算用完以后的一句")])])
    upload(a, "w7", opus(10.0, [(1.0, 5.0)]))
    check("今天的预算用完:budget", not await W.round() and W.w.state == "budget")
    W.w.budget.d["usedMs"] = 0

    # 节点不在:回到 pending,不算失败
    node.stop()
    try:
        await W.round()
    except Exception:  # noqa: BLE001
        pass
    check("节点不在:回到 pending,不算失败", ledger(a, "w7")["state"] == "pending" and ledger(a, "w7")["attempts"] == 0)
    node.start()
    W.speech.router._sync()[0].fails = 0
    await W.probe()

    # 抹掉:在做的时候停下来,节点上的作业也取消;准备好的音频(解码器)清掉
    made: list = []

    class Tracked(prep.WindowDecoder):
        def __init__(self, *a, **k):
            super().__init__(*a, **k)
            made.append(self)
    orig_dec = prep.WindowDecoder
    prep.WindowDecoder = Tracked
    node.delay_s = 5.0
    t = asyncio.ensure_future(W.round())
    for _ in range(200):
        if any(j["state"] == "running" and j["jid"] in W.w._jobs for j in node.jobs):
            break
        await asyncio.sleep(0.02)
    in_flight = list(W.w._jobs)
    await W.w.drop_person(W.pid)
    await t
    check("抹掉以前:停下在做的,节点上的作业取消了", in_flight and any(c.get("op") == "cancel" and set(in_flight) & set(c.get("jobs") or [])
                                                     for c in node.cancels))
    check("挡住的人不再做", not await W.round())
    prep.WindowDecoder = orig_dec
    check("被取消的那条:解码器都清了(整份 Ogg、各窗口的 PCM)", made and all(m.wiped and not m._data and all(not b for b in m.bufs)
                                                             for m in made))
    W.w.unblock(W.pid)
    node.delay_s = 0.0

    # 找下一条的时候这个人被抹掉了(drop_person 那时还没东西可停):不开始
    n0 = len(node.jobs)
    real_next = W.w._next_for

    def next_then_block(arch, pol, since):
        c = real_next(arch, pol, since)
        W.w.blocked.add(W.pid)
        return c
    W.w._next_for = next_then_block
    await W.round()
    W.w._next_for = real_next
    W.w.unblock(W.pid)
    check("……找到了也不做、不交节点", len(node.jobs) == n0 and ledger(a, "w7")["state"] == "pending")

    # 预算:每个作业回来就记;后面的作业失败了,前面算的也算数
    import aac_companion.speech.repass as rmod
    rmod.INFLIGHT = 1
    a.put_captures("dev1", [cap("w8", t0 + 400_000, 110_000, [(k * 27_000, k * 27_000 + 25_000, CANARY + "长长的一句话" * 3)
                                                             for k in range(4)])])
    upload(a, "w8", opus(110.0, []))
    a.db.execute("UPDATE asr_state SET next_try_at=0 WHERE capture_id='w8'")
    a.db.execute("UPDATE asr_state SET state='skipped' WHERE capture_id='w7'")
    W.w.budget.d["usedMs"] = W.w.budget.d["jobs"] = 0
    node.fail_from = len(node.jobs) + 1
    await W.round()
    node.fail_from = None
    rmod.INFLIGHT = 2
    check("第二个作业失败:第一个算的毫秒记进预算,这条失败一次", W.w.budget.d["usedMs"] > 0 and W.w.budget.d["jobs"] == 1
          and ledger(a, "w8")["state"] == "pending" and ledger(a, "w8")["attempts"] == 1)
    a.db.execute("UPDATE asr_state SET state='skipped' WHERE capture_id='w8'")

    # 引擎一会儿不能用:第一次不算失败;同一条连着第二次起算失败一次
    a.put_captures("dev1", [cap("w9", t0 + 600_000, 10_000, [(1000, 5000, CANARY + "节点老倒的一句")])])
    upload(a, "w9", opus(10.0, [(1.0, 5.0)]))
    ns0 = W.speech.router._sync()[0]
    node.unavail_n = 1
    await W.round()
    st1 = ledger(a, "w9")
    ns0.bad_engines.clear()
    node.unavail_n = 1
    await W.round()
    st2 = ledger(a, "w9")
    ns0.bad_engines.clear()
    check("引擎不能用:第一次回 pending 不算失败,连着第二次算失败一次", st1["state"] == "pending" and st1["attempts"] == 0
          and st2["state"] == "pending" and st2["attempts"] == 1)
    a.db.execute("UPDATE asr_state SET state='skipped' WHERE capture_id='w9'")

    # 音频坏了(解不开):失败一次,不留在 running
    a.put_captures("dev1", [cap("w10", t0 + 700_000, 10_000, [(1000, 5000, CANARY + "坏掉的音频")])])
    upload(a, "w10", opus(10.0, [(1.0, 5.0)])[:300])
    await W.round()
    lw = ledger(a, "w10")
    check("音频解不开:失败一次(退避),不卡在 running", lw["state"] == "pending" and lw["attempts"] == 1)
    a.db.execute("UPDATE asr_state SET state='skipped' WHERE capture_id='w10'")

    # 命令
    cmd_dir = W.d / "speech" / "commands"
    cmd_dir.mkdir(parents=True, exist_ok=True)
    (cmd_dir / "x1.json").write_text(json.dumps({"id": "x1", "op": "revert", "args": {"engine": FR}}))
    await W.w._commands(W.w.policy())
    res = json.loads((cmd_dir / "x1.done.json").read_text())
    check("命令(revert):前门里做,结果只有数", res["result"]["people"][W.pid]["sentences"] >= 3
          and not a.segments("w1")[0].get("qwenText"))

    # 写状态文件、日志里没有字
    W.w._write_status(W.w.policy())
    st = (W.d / "speech" / "repass-status.json").read_text()
    check("状态文件 0600、只有数", (os.stat(W.d / "speech" / "repass-status.json").st_mode & 0o777) == 0o600
          and CANARY not in st and PC_CANARY not in st)
    logs = "\n".join(trap.lines)
    check("日志里没有一个字的内容(手机的、电脑的)", CANARY not in logs and PC_CANARY not in logs and "好好好" not in logs)
    await W.queue.close()
    W.archives.close()


def main() -> None:
    try:
        test_cut()
        test_level_sanity_quality()
        test_policy()
        test_decoder()
        test_ledger()
        test_carry_load()
        test_stats()
        test_worker()
    finally:
        for d in _dirs:
            shutil.rmtree(d, ignore_errors=True)
    print(f"\n全部通过:{passed} 条")


if __name__ == "__main__":
    main()
