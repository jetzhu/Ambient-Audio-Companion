"""网页上那两条线要的小时数(计划 D.2):最近 7 个整天,一家每天录了多少小时、照重转的切法要交出去多少小时的人声。

- 只读明文的时间列(采集的起止、转写段的起止),不解密、不碰音频;所以没字的句子也算进去(偏多一点)。
- 人声 = 每条采集照 prep.plan_spans 放宽(到空档的一半为止)、加上跨切片接上的那一段,每条采集分开算的和
  (重转就是这么交的,两部手机同一时间录的算两遍);另给一个"一个人所有采集合起来"的数,页面上做参考。
- 只算重转管着的成员(policy 的 members);电脑上没有音频、又是 3 天以前的采集不算(重转转不了它们)。
- 整天 = 今天以前的;家里最早的录音不到 7 天就按它的年纪除(至少 1 天;最早那一天只录了一部分的不算);
  一个整天都没有 → days 0(页面不画线)。
- 10 分钟缓存(按切法的数、管着哪些成员分开);算好的也写进 data/speech/load.json(0600,只有数),给 aac speech repass estimate。
"""
from __future__ import annotations

import json
import logging
import threading
import time

from ..archive import DAY_START_HOUR, _write_private, day_key
from .policy import Policy
from .prep import params_hash

log = logging.getLogger("aac.speech.stats")

WINDOW_DAYS = 7
CACHE_S = 600.0
DAY_MS = 86_400_000
H = 3_600_000
AUDIO_WAIT_MS = 3 * DAY_MS          # 这么久以前的采集电脑上还没有音频:当它不会来了,不算
FIRST_DAY_SLACK_MS = 3_600_000      # 家里最早的那一天:第一条采集在凌晨 4 点后一小时以内才算整天

_cache: dict = {}
_lock = threading.Lock()


def _policy(data_dir):
    try:
        return Policy.load(data_dir)
    except Exception:  # noqa: BLE001  设置坏了也给页面一个数
        return None


def _params(data_dir, pad_ms: int | None, pol=None) -> dict:
    """切法:策略里的(Policy.cut_params(),和重转真正切的一样);pad_ms 给了就只把前后放宽换成它(命令行估别的放宽用)。"""
    pol = pol if pol is not None else _policy(data_dir)
    if pol is not None:
        p = pol.cut_params()
    else:
        from .policy import DEFAULT_REPASS
        r = DEFAULT_REPASS
        p = {"padBeforeMs": r["padMs"], "padAfterMs": r["padMs"], "padCap": r["padCap"], "carryIn": r["carryIn"],
             "carryInGapMs": r["carryInGapMs"], "carryInMaxMs": r["carryInMaxMs"]}
    if pad_ms is not None:
        p["padBeforeMs"] = p["padAfterMs"] = int(pad_ms)
    return p


def _members(registry, pol) -> list[str]:
    """重转管着的成员(policy 的 members;没有设置时都算)。"""
    try:
        registry.refresh()
    except Exception:  # noqa: BLE001
        pass
    return [pid for pid in list(registry.people) if pol is None or pol.member_on(pid)]


def compute(archives, registry, pad_ms: int | None, now_ms: int) -> dict:
    """不看缓存,算一遍。只有数和日期。只算重转管着的成员;电脑上没有音频、开始在 AUDIO_WAIT_MS 以前的采集不算
    (重转转不了;更近的还在等音频)。"""
    pol = _policy(archives.data_dir)
    p = _params(archives.data_dir, pad_ms, pol)
    per_day: dict[str, dict] = {}
    first = None                                   # 家里最早的那条采集:(开始, 它自己的时区)
    tz = None
    arcs = []
    for pid in _members(registry, pol):
        a = archives.open_existing(pid)
        if a is None:
            continue
        arcs.append(a)
        tz = tz or a.latest_tz()
    today = day_key(now_ms, tz)
    since = now_ms - (WINDOW_DAYS + 2) * DAY_MS
    for a in arcs:
        try:
            with a.lock:
                row = a.db.execute("SELECT start_ms, time_zone FROM captures ORDER BY start_ms LIMIT 1").fetchone()
            if row and row[0] is not None and (first is None or row[0] < first[0]):
                first = (int(row[0]), row[1])
            days = a.speech_load(since, now_ms, p, audio_before=now_ms - AUDIO_WAIT_MS)
        except Exception as e:  # noqa: BLE001
            log.info("算小时数时一个归档出错(%s)", type(e).__name__)
            continue
        for d, v in days.items():
            t = per_day.setdefault(d, {"recordedMs": 0, "speechMs": 0, "unionMs": 0})
            for k in t:
                t[k] += int(v.get(k) or 0)
    # 最近 7 个整天(今天不算)。家里最早的那一天只录了一部分(第一条采集离那天凌晨 4 点超过 FIRST_DAY_SLACK_MS)也不算,
    # 不然拿半天的录音除一整天,每天的小时数偏少、线往右挪
    first_day = None
    if first is not None:
        first_day = day_key(first[0], first[1])
        day_start = _day_start_ms(first[0], first[1])
        if first[0] - day_start > FIRST_DAY_SLACK_MS:
            first_day = day_key(day_start + DAY_MS + 3_600_000, first[1])     # 从第二天算起
    full = []
    for k in range(1, WINDOW_DAYS + 1):
        d = day_key(now_ms - k * DAY_MS, tz)
        if d >= today:
            continue
        if first_day is not None and d < first_day:
            break
        if d not in full:
            full.append(d)
    n = len(full) if first_day is not None else 0
    tot = {"recordedMs": 0, "speechMs": 0, "unionMs": 0}
    mx = {"recorded": 0.0, "speech": 0.0}
    for d in full:
        v = per_day.get(d) or {}
        for k in tot:
            tot[k] += int(v.get(k) or 0)
        mx["recorded"] = max(mx["recorded"], round((v.get("recordedMs") or 0) / H, 2))
        mx["speech"] = max(mx["speech"], round((v.get("speechMs") or 0) / H, 2))
    if n and tot["recordedMs"] <= 0:
        n = 0
    div = max(1, n)
    return {"days": n, "recordedHoursPerDay": round(tot["recordedMs"] / H / div, 3) if n else 0.0,
            "speechHoursPerDay": round(tot["speechMs"] / H / div, 3) if n else 0.0,
            "speechUnionHoursPerDay": round(tot["unionMs"] / H / div, 3) if n else 0.0,
            "maxDay": mx, "padMs": p["padBeforeMs"], "computedAt": now_ms}


def _day_start_ms(ms: int, tz: str | None) -> int:
    """ms 所在那一天(凌晨 4 点换天)开始的时刻。"""
    from datetime import datetime, timedelta
    from zoneinfo import ZoneInfo
    try:
        zone = ZoneInfo(tz) if tz else None
    except Exception:  # noqa: BLE001
        zone = None
    t = datetime.fromtimestamp(ms / 1000, tz=zone) if zone else datetime.fromtimestamp(ms / 1000).astimezone()
    s = (t - timedelta(hours=DAY_START_HOUR)).replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(hours=DAY_START_HOUR)
    return int(s.timestamp() * 1000)


def load_stats(archives, registry, pad_ms: int | None = None, now_ms: int | None = None) -> dict:
    """网页用(web.py speech_hours,pad_ms 不给:照策略的切法):10 分钟缓存,按切法的数和管着哪些成员分开存。"""
    now_ms = now_ms or int(time.time() * 1000)
    pol = _policy(archives.data_dir)
    p = _params(archives.data_dir, pad_ms, pol)
    key = (str(archives.data_dir), params_hash(p), tuple(sorted(_members(registry, pol))))
    with _lock:
        hit = _cache.get(key)
        if hit is not None and time.monotonic() - hit[0] < CACHE_S:
            return hit[1]
    out = compute(archives, registry, pad_ms, now_ms)
    with _lock:
        _cache[key] = (time.monotonic(), out)
    try:
        d = archives.data_dir / "speech"
        d.mkdir(parents=True, exist_ok=True, mode=0o700)
        _write_private(d / "load.json", json.dumps(out) + "\n")
    except OSError as e:
        log.info("写 load.json 失败(%s)", type(e).__name__)
    return out


def clear_cache() -> None:
    with _lock:
        _cache.clear()
