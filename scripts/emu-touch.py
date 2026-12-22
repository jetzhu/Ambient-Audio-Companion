#!/usr/bin/env python3
"""模拟器上的多点触控和双指缩放检查(2026-12-22,给「双指缩放文字」用)。

adb 的 `input` 只能一根手指;这里直接往模拟器的触摸屏设备(/dev/input/event2,display 0 的
virtio_input_multi_touch_1)写 input_event,走的是系统真正的触摸管线,两根手指、三根手指都行。
只给模拟器用:ANDROID_SERIAL 必须是 emulator-*;写设备要 root(先 `adb -s emulator-5554 root`)。

  python3 -I scripts/emu-touch.py pinch CX CY D0 D1 [--ms 600] [--pan 0] [--angle 60] [--hold 0]
      两根手指,中心 (CX,CY) 像素,两指间距从 D0 变到 D1,用 ms 毫秒;中心同时往下挪 pan 像素
  python3 -I scripts/emu-touch.py swipe X Y0 Y1 [--ms 300]
  python3 -I scripts/emu-touch.py check CX CY D0 D1 [同上的参数] [--tag Timeline]
      捏之前和之后各取一次界面(uiautomator),看手指中心下面是不是还是同一行;再从日志里读这一次的
      「双指缩放: …」那一行(锚点误差)。同一行 + 结束误差 ≤ 2 px + 画出来的帧里最大误差 ≤ 20 px(不到半行)→ 通过(退出码 0)

注意:每一帧用一次 `cat` 写进设备,模拟器上一帧实际要 50~100 ms,比真手指慢得多;
手指慢慢落下、超过长按时间没动时,行上的长按会先触发(和真手机一样)。
"""
import argparse
import os
import re
import struct
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

SERIAL = os.environ.get("ANDROID_SERIAL", "")
if not SERIAL.startswith("emulator-"):
    sys.exit("只在模拟器上用:先 export ANDROID_SERIAL=emulator-5554")
ADB = os.path.join(os.environ.get("ANDROID_HOME", os.path.expanduser("~/android-sdk")), "platform-tools", "adb")
DEV = "/dev/input/event2"
W, H = 1080, 2400
EV_SYN, EV_ABS = 0, 3
ABS_MT_SLOT, ABS_MT_TOUCH_MAJOR, ABS_MT_POSITION_X, ABS_MT_POSITION_Y, ABS_MT_TRACKING_ID, ABS_MT_PRESSURE = 0x2F, 0x30, 0x35, 0x36, 0x39, 0x3A
FRAME_MS = 16


def adb(*args, **kw):
    return subprocess.run([ADB, "-s", SERIAL, *args], **kw)


def ev(t, c, v):
    return struct.pack("<qqHHi", 0, 0, t, c, v)


class Frames:
    def __init__(self):
        self.frames = []
        self.tid = 100

    def add(self, fingers, downs=(), ups=()):
        b = b""
        for s in ups:
            b += ev(EV_ABS, ABS_MT_SLOT, s) + ev(EV_ABS, ABS_MT_TRACKING_ID, -1)
        for s, (x, y) in fingers.items():
            b += ev(EV_ABS, ABS_MT_SLOT, s)
            if s in downs:
                self.tid += 1
                b += ev(EV_ABS, ABS_MT_TRACKING_ID, self.tid) + ev(EV_ABS, ABS_MT_PRESSURE, 200) + ev(EV_ABS, ABS_MT_TOUCH_MAJOR, 5)
            b += ev(EV_ABS, ABS_MT_POSITION_X, round(x * 32767 / (W - 1))) + ev(EV_ABS, ABS_MT_POSITION_Y, round(y * 32767 / (H - 1)))
        self.frames.append(b + ev(EV_SYN, 0, 0))

    def run(self):
        with tempfile.TemporaryDirectory() as d:
            for i, f in enumerate(self.frames):
                with open(os.path.join(d, "f%04d" % i), "wb") as fh:
                    fh.write(f)
            adb("shell", "rm -rf /data/local/tmp/mt; mkdir -p /data/local/tmp/mt", check=True)
            adb("push", "-q", d + "/.", "/data/local/tmp/mt/", check=True, stdout=subprocess.DEVNULL)
        r = adb("shell", "cd /data/local/tmp/mt; for f in $(ls | sort); do cat $f > %s || exit 1; sleep 0.%03d; done" % (DEV, FRAME_MS),
                capture_output=True, text=True)
        if r.returncode != 0 or "denied" in (r.stdout + r.stderr):
            sys.exit("写不了 %s:先 adb -s %s root" % (DEV, SERIAL))
        return len(self.frames)


def pinch(cx, cy, d0, d1, ms=600, pan=0.0, angle=60.0, hold=0):
    import math
    g = Frames()
    ux, uy = math.cos(math.radians(angle)), math.sin(math.radians(angle))

    def pos(d, y):
        return {0: (cx - ux * d / 2, y - uy * d / 2), 1: (cx + ux * d / 2, y + uy * d / 2)}

    p = pos(d0, cy)
    g.add({0: p[0]}, downs=(0,))                 # 第一根手指先落下
    g.add({0: p[0], 1: p[1]}, downs=(1,))        # 下一帧第二根
    steps = max(2, ms // FRAME_MS)
    for i in range(1, steps + 1):
        t = i / steps
        e = t * t * (3 - 2 * t)                  # 起步和收尾慢
        g.add(pos(d0 + (d1 - d0) * e, cy + pan * e))
    for _ in range(hold // FRAME_MS):
        g.add(pos(d1, cy + pan))
    last = pos(d1, cy + pan)
    g.add({0: last[0]}, ups=(1,))
    g.add({}, ups=(0,))
    return g.run()


def swipe(x, y0, y1, ms=300):
    g = Frames()
    g.add({0: (x, y0)}, downs=(0,))
    steps = max(2, ms // FRAME_MS)
    for i in range(1, steps + 1):
        g.add({0: (x, y0 + (y1 - y0) * i / steps)})
    g.add({}, ups=(0,))
    return g.run()


def text_nodes():
    """界面上带文字的节点:(文字, 上, 下)。uiautomator 偶尔失败,重试几次"""
    for _ in range(6):
        adb("shell", "rm -f /sdcard/aac-ui.xml")
        adb("shell", "uiautomator dump /sdcard/aac-ui.xml", capture_output=True)
        x = adb("shell", "cat /sdcard/aac-ui.xml", capture_output=True, text=True).stdout
        if x.strip().startswith("<?xml"):
            out = []
            for n in ET.fromstring(x).iter("node"):
                t = n.get("text") or ""
                m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
                if t and m:
                    out.append((t, int(m.group(2)), int(m.group(4))))
            return out
        time.sleep(1)
    return []


def row_at(nodes, y):
    """罩住 y 的那一行;落在行与行的空隙(或时间条这种没登记文字的行)里时取最近的一行"""
    rows = [n for n in nodes if n[0].startswith(("№", "#")) or len(n[0]) > 12]
    hits = [n for n in rows if n[1] <= y <= n[2]]
    if hits:
        return min(hits, key=lambda n: n[2] - n[1])
    near = [n for n in rows if abs((n[1] + n[2]) / 2 - y) < 200]
    return min(near, key=lambda n: min(abs(n[1] - y), abs(n[2] - y))) if near else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["pinch", "swipe", "check"])
    ap.add_argument("nums", nargs="+", type=float)
    ap.add_argument("--ms", type=int, default=None)
    ap.add_argument("--pan", type=float, default=0.0)
    ap.add_argument("--angle", type=float, default=60.0)
    ap.add_argument("--hold", type=int, default=0)
    ap.add_argument("--tag", default="Timeline")
    a = ap.parse_args()
    if a.cmd == "swipe":
        x, y0, y1 = a.nums[:3]
        print("swipe: %d 帧" % swipe(x, y0, y1, a.ms or 300))
        return 0
    cx, cy, d0, d1 = a.nums[:4]
    if a.cmd == "pinch":
        print("pinch: %d 帧" % pinch(cx, cy, d0, d1, a.ms or 600, a.pan, a.angle, a.hold))
        return 0
    # check
    before = row_at(text_nodes(), cy)
    adb("logcat", "-c")
    pinch(cx, cy, d0, d1, a.ms or 600, a.pan, a.angle, a.hold)
    time.sleep(2.5)
    after = row_at(text_nodes(), cy + a.pan)
    log = adb("logcat", "-d", "-s", "AAC/" + a.tag, capture_output=True, text=True).stdout
    lines = [l for l in log.splitlines() if "双指缩放:" in l]
    line = lines[-1] if lines else ""
    m_max = re.search(r"画出来的帧里最大 (-?[\d.]+) px", line)
    m_fin = re.search(r"结束时 (-?[\d.]+) px", line)
    same = before is not None and after is not None and before[0] == after[0]
    # 只打印行的开头几个字(模拟器上造的数据),和像素
    show = lambda n: "无" if n is None else "%s… [%d,%d]" % (n[0][:10], n[1], n[2])
    print("捏之前手指下面: %s" % show(before))
    print("捏之后手指下面: %s" % show(after))
    print("日志: %s" % (line.split("AAC/%s: " % a.tag)[-1] if line else "(没有)"))
    ok = same and m_fin is not None and abs(float(m_fin.group(1))) <= 2.0
    if ok and m_max is not None:
        # 过程中:不超过半行。最小的 75% 时一行约 24sp×0.75 ≈ 47 px(420 dpi),半行 ≈ 23 px:按 20 px 算
        ok = abs(float(m_max.group(1))) <= 20.0
    print("通过" if ok else "没通过")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
