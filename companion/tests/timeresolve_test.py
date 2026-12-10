"""问题里的时间说法怎么变成日期:和手机端 TimeResolverTest 同一组例子。"今天"是 2026-12-09 周三,上海时间下午 3 点。

跑法:cd companion && .venv/bin/python -m tests.timeresolve_test
"""
from __future__ import annotations

import sys
from datetime import date, datetime
from zoneinfo import ZoneInfo

from aac_companion import timeresolve as tr

TZ = "Asia/Shanghai"
NOW = int(datetime(2026, 12, 9, 15, 0, tzinfo=ZoneInfo(TZ)).timestamp() * 1000)
fails: list[str] = []
count = 0


def check(cond: bool, what: str) -> None:
    global count
    count += 1
    if not cond:
        fails.append(what)
        print("✗", what)


def one(q: str, expect: tuple[str, str] | str, at: int = NOW) -> None:
    spans = tr.resolve(q, at, TZ)
    exp = (expect, expect) if isinstance(expect, str) else expect
    got = (spans[0].start.isoformat(), spans[0].end.isoformat()) if len(spans) == 1 else spans
    check(got == exp, f"「{q}」应为 {exp},得到 {got}")


def main() -> None:
    # 天
    for q, e in [("今天开会说了什么", "2026-12-09"), ("昨天王经理说了什么", "2026-12-08"), ("前天的会", "2026-12-07"),
                 ("大前天", "2026-12-06"), ("三天前说的事", "2026-12-06"), ("10天前", "2026-11-29")]:
        one(q, e)
    # 周
    for q, e in [("这周的待办", ("2026-12-07", "2026-12-09")), ("上周我答应了什么", ("2026-11-30", "2026-12-06")),
                 ("上个星期", ("2026-11-30", "2026-12-06")), ("上上周", ("2026-11-23", "2026-11-29")),
                 ("上周二开的会", "2026-12-01"), ("周二说的", "2026-12-08"), ("星期三", "2026-12-09"),
                 ("礼拜天", "2026-12-06"), ("这周一", "2026-12-07"), ("最近7天", ("2026-12-03", "2026-12-09")),
                 ("最近两周", ("2026-11-26", "2026-12-09"))]:
        one(q, e)
    # 月和日期
    for q, e in [("这个月", ("2026-12-01", "2026-12-09")), ("上个月的预算", ("2026-11-01", "2026-11-30")),
                 ("三月份", ("2026-03-01", "2026-03-31")), ("3月", ("2026-03-01", "2026-03-31")),
                 ("2025年12月", ("2025-12-01", "2025-12-31")), ("3月5日", "2026-03-05"), ("三月五号", "2026-03-05"),
                 ("12月25日", "2025-12-25"), ("5号那天", "2026-12-05"), ("20号", "2026-11-20"),
                 ("三月以来", ("2026-03-01", "2026-12-09")), ("今年", ("2026-01-01", "2026-12-09")),
                 ("去年", ("2025-01-01", "2025-12-31"))]:
        one(q, e)
    # English
    for q, e in [("what did we decide today", "2026-12-09"), ("Yesterday's meeting", "2026-12-08"),
                 ("the day before yesterday", "2026-12-07"), ("what did I promise last week", ("2026-11-30", "2026-12-06")),
                 ("this week", ("2026-12-07", "2026-12-09")), ("on Tuesday", "2026-12-08"), ("last Wednesday", "2026-12-02"),
                 ("3 days ago", "2026-12-06"), ("in the last 7 days", ("2026-12-03", "2026-12-09")),
                 ("last month", ("2026-11-01", "2026-11-30")), ("in March", ("2026-03-01", "2026-03-31")),
                 ("since March", ("2026-03-01", "2026-12-09")), ("March 5th", "2026-03-05"), ("5 March", "2026-03-05"),
                 ("on 2026-11-02", "2026-11-02")]:
        one(q, e)
    # 几个一起
    spans = tr.resolve("上周二和昨天 the budget", NOW, TZ)
    check([s.phrase for s in spans] == ["上周二", "昨天"], f"几个说法:{spans}")
    check(tr.union(spans) == (date(2026, 12, 1), date(2026, 12, 8)), "合起来的范围")
    # 不是时间的
    for q in ["王经理说了什么", "the sun was out", "may I ask", "I sat with Wed", "一日三餐", "预算是多少"]:
        check(tr.resolve(q, NOW, TZ) == [], f"「{q}」不该认出时间:{tr.resolve(q, NOW, TZ)}")
    # 将来的不算
    check(tr.resolve("明天的会", NOW, TZ) == [], "明天不算")
    check(all(s.end <= date(2026, 12, 9) for s in tr.resolve("12月25日", NOW, TZ)), "不落到将来")
    # 凌晨 4 点以前的"今天"还是前一天
    late = int(datetime(2026, 12, 10, 2, 0, tzinfo=ZoneInfo(TZ)).timestamp() * 1000)
    one("今天", "2026-12-09", late)
    # 中文数字
    for s, n in [("三", 3), ("十", 10), ("十二", 12), ("二十五", 25), ("二十", 20), ("两", 2), ("31", 31)]:
        check(tr.cn_number(s) == n, f"cn_number({s})")
    # 日界和手机一致:一天 = 当地 4:00 到次日 4:00
    a, b = tr.to_millis(date(2026, 12, 9), date(2026, 12, 9), TZ)
    check(b - a == 86_400_000 and datetime.fromtimestamp(a / 1000, ZoneInfo(TZ)).hour == 4, "一天的范围")

    if fails:
        print(f"❌ 时间说法测试失败 {len(fails)} / {count} 项")
        sys.exit(1)
    print(f"✅ 时间说法测试全部通过({count} 项)")


if __name__ == "__main__":
    main()
