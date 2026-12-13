"""内存里的队列:三档、按电脑轮流、上限、墓碑、过期(5.3、5.5、8.6)。不起进程。"""
from __future__ import annotations

import pytest

from aac_speech.jobs import Busy, Job, JobTable
from aac_speech_proto.messages import CANCELLED, DONE, EXPIRED, FAILED, new_job_id

E = "stub@none+fp32+0000"


def mk(client="a", pri="bulk", n_items=1, nbytes=3200, engine=E) -> Job:
    items, off = [], 0
    for i in range(n_items):
        items.append({"n": i, "bytes": nbytes, "ms": nbytes // 32, "off": off})
        off += nbytes
    return Job(client=client, id=new_job_id(), priority=pri, engine=engine, engine_name="stub", items=items,
               audio=bytearray(b"\x07" * off), content={"context": {"hotwords": ["x"]}}, body_hash=b"h")


def table(**kw) -> JobTable:
    args = dict(max_inflight=4, max_live=2, queue_bytes=1 << 20, tombstones_max=1000)
    args.update(kw)
    return JobTable(**args)


def take(t: JobTable, pris=("live", "fresh", "bulk")):
    pick = t.next_batch({E}, pris, 1)
    if pick is None:
        return None
    job, batch = pick
    job.next_item += len(batch)
    return job


def test_priority_order():
    t = table()
    b, f, l = mk(pri="bulk"), mk(pri="fresh"), mk(pri="live")
    for j in (b, f, l):
        t.add(j)
    assert [take(t) for _ in range(3)] == [l, f, b]
    assert take(t) is None


def test_live_preempts_between_items():
    """大批量的作业做到一半来了 live:下一段先做 live。"""
    t = table()
    b = mk(pri="bulk", n_items=3)
    t.add(b)
    assert take(t) is b
    l = mk(pri="live")
    t.add(l)
    assert take(t) is l
    assert take(t) is b and take(t) is b and take(t) is None


def test_round_robin_between_clients():
    t = table()
    a1, a2, b1 = mk("a"), mk("a"), mk("b")
    for j in (a1, a2, b1):
        t.add(j)
    order = [take(t) for _ in range(3)]
    assert order[0] is a1 and order[1] is b1 and order[2] is a2


def test_paused_priorities_and_engine_filter():
    t = table()
    b = mk(pri="bulk")
    other = mk(pri="live", engine="other@none+fp32+0000")
    t.add(b)
    t.add(other)
    assert t.next_batch({E}, ("live",), 1) is None          # 只许 live 时大批量不动;别的引擎的 live 不归它
    assert t.next_batch({E}, ("live", "fresh", "bulk"), 1)[0] is b


def test_one_batch_in_flight_per_job():
    t = table()
    j = mk(n_items=3)
    t.add(j)
    job, batch = t.next_batch({E}, ("bulk",), 2)
    assert [it["n"] for it in batch] == [0, 1]
    job.in_flight = 2
    job.next_item = 2
    assert t.next_batch({E}, ("bulk",), 2) is None


def test_limits():
    t = table(max_inflight=2, max_live=1, queue_bytes=10000)
    t.add(mk("a"))
    t.add(mk("a"))
    with pytest.raises(Busy) as ei:
        t.check_room("a", "bulk", 100)
    assert ei.value.retry_after >= 2
    t.check_room("b", "bulk", 100)                        # 别的电脑不受影响
    t.check_room("a", "live", 100)                        # live 另算
    t.add(mk("a", pri="live"))
    with pytest.raises(Busy):
        t.check_room("a", "live", 100)
    with pytest.raises(Busy):
        t.check_room("b", "bulk", 10000)                  # 排着的字节数满了


def test_finish_wipes_and_tombstones():
    t = table()
    j = mk()
    audio = j.audio
    t.add(j)
    t.finish(j, FAILED, "engine_error")
    assert audio == bytearray(len(audio)) or len(audio) == 0
    assert j.content == {} and len(j.audio) == 0
    assert t.get("a", j.id) is None
    assert t.tomb("a", j.id) == (FAILED, "engine_error")


def test_done_kept_until_dropped_or_expired():
    t = table()
    j = mk()
    t.add(j)
    j.result_bytes = b"r"
    t.finish(j, DONE)
    assert t.get("a", j.id) is j and j.result_bytes == b"r"
    assert t.drop("a", j.id)
    assert t.get("a", j.id) is None and t.tomb("a", j.id)[0] == "dropped"
    j2 = mk()
    t.add(j2)
    t.finish(j2, DONE)
    import time
    assert t.expire(time.monotonic() + 1000, result_ttl_s=900, queued_ttl_s=10 ** 9) == [j2]
    assert t.tomb("a", j2.id)[0] == EXPIRED


def test_queued_expiry_and_cancel_all():
    import time
    t = table()
    a, b, c = mk("a"), mk("a"), mk("b")
    for j in (a, b, c):
        t.add(j)
    assert t.expire(time.monotonic() + 7200, 900, 3600) == [a, b, c]
    t = table()
    a, b, c = mk("a"), mk("a"), mk("b")
    for j in (a, b, c):
        t.add(j)
    assert t.cancel_all("a") == 2
    assert t.tomb("a", a.id) == (CANCELLED, "cancelled") and t.get("b", c.id) is c


def test_tombstone_cap():
    t = table(tombstones_max=3)
    ids = []
    for _ in range(5):
        j = mk()
        t.add(j)
        t.finish(j, FAILED, "x")
        ids.append(j.id)
    assert t.tomb("a", ids[0]) is None and t.tomb("a", ids[-1]) is not None
    assert len(t.tombs["a"]) == 3


def test_counts_have_no_content():
    t = table()
    t.add(mk(pri="live"))
    t.add(mk(pri="bulk", n_items=2))
    c = t.counts()
    assert c["queue"]["live"] == 1 and c["queue"]["bulk"] == 1 and c["running"] == 0
    assert set(c["queue"]) == {"live", "fresh", "bulk", "audioSec"}


def test_polls_keep_queued_jobs_alive():
    """8.7:排着的不计时,只要电脑还在问;电脑不来问、也没有进展,queued_ttl 后过期。"""
    import time
    t = table()
    a, b = mk("a"), mk("a")
    t.add(a)
    t.add(b)
    now = time.monotonic()
    a.last_seen = now + 3000                     # 电脑一直在问 a
    assert t.expire(now + 3700, 900, 3600) == [b]
    assert t.get("a", a.id) is a
    # 算到一半、在等下一段的(暂停了)也一样;交出去的那一批在算时不归这里管
    c = mk("b", n_items=2)
    t.add(c)
    c.state, c.next_item, c.in_flight = "running", 1, 1
    assert t.expire(now + 99999, 900, 3600) == [a]
    c.in_flight = 0
    assert t.expire(now + 99999, 900, 3600) == [c]


def test_reservations_count_against_limits():
    t = table(max_inflight=2, queue_bytes=10000)
    r1 = t.reserve("a", "bulk", 3000)
    r2 = t.reserve("a", "fresh", 3000)
    with pytest.raises(Busy):
        t.reserve("a", "bulk", 10)                # 位子都占了(请求体还在读的也算)
    t.reserve("b", "bulk", 3000)
    with pytest.raises(Busy):
        t.reserve("c", "live", 2000)              # 字节也占了
    t.release(r1)
    t.release(r2)
    t.release(None)
    assert t.reserve("a", "bulk", 3000)


def test_internal_jobs_do_not_use_client_queue_bytes():
    t = table(queue_bytes=10000)
    j = mk("__node__", nbytes=9000)
    j.internal = True
    t.add(j)
    t.check_room("a", "bulk", 9000)               # 量速度的作业不占电脑的 queue_mb
    assert t.client_bytes() == 0 and t.queued_bytes() == 9000


def test_cancel_all_moves_epoch():
    t = table()
    e0 = t.cancel_epoch("a")
    t.cancel_all("a")
    assert t.cancel_epoch("a") == e0 + 1 and t.cancel_epoch("b") == 0
