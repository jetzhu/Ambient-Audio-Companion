"""这台机器有什么、现在接没接电源(docs/speech-service-design.md 5.4、8.6、12.3)。

这些都只是线索:引擎能不能用,以真的装载、转一段为准(工作进程启动时的自测)。
电源是"哪一档停着"的唯一出处:用电池时 fresh、bulk 停,live 照做;路由器只看节点报的 `paused`。
"""
from __future__ import annotations

import hashlib
import os
import platform
import shutil
import subprocess
import sys
from pathlib import Path


def os_name() -> str:
    if sys.platform == "win32":
        return "windows"
    if sys.platform.startswith("linux"):
        try:
            if "microsoft" in Path("/proc/version").read_text().lower():
                return "wsl2"
        except OSError:
            pass
        return "linux"
    return sys.platform


def cpu_name() -> str:
    if sys.platform.startswith("linux"):
        try:
            for line in Path("/proc/cpuinfo").read_text().splitlines():
                if line.startswith("model name"):
                    return line.split(":", 1)[1].strip()
        except OSError:
            pass
    return platform.processor() or platform.machine()


def ram_gb() -> float:
    try:
        if sys.platform.startswith("linux"):
            for line in Path("/proc/meminfo").read_text().splitlines():
                if line.startswith("MemTotal:"):
                    return round(int(line.split()[1]) / 1024 / 1024, 1)
        if sys.platform == "win32":
            import ctypes

            class MS(ctypes.Structure):
                _fields_ = [("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                            ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                            ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                            ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                            ("ullAvailExtendedVirtual", ctypes.c_ulonglong)]
            m = MS()
            m.dwLength = ctypes.sizeof(MS)
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(m))  # type: ignore[attr-defined]
            return round(m.ullTotalPhys / 1024 ** 3, 1)
    except Exception:
        pass
    return 0.0


def gpus() -> list[dict]:
    """nvidia-smi 有就问它(Linux、Windows、WSL2 上都是这一个命令);没有就是空。"""
    exe = shutil.which("nvidia-smi")
    if not exe:
        return []
    try:
        out = subprocess.run([exe, "--query-gpu=index,name,memory.total,memory.free", "--format=csv,noheader,nounits"],
                             capture_output=True, text=True, timeout=5).stdout
    except (OSError, subprocess.SubprocessError):
        return []
    res = []
    for line in out.strip().splitlines():
        parts = [p.strip() for p in line.split(",")]
        if len(parts) == 4 and parts[0].isdigit():
            try:
                res.append({"index": int(parts[0]), "name": parts[1], "vramGb": round(float(parts[2]) / 1024, 1),
                            "freeGb": round(float(parts[3]) / 1024, 1)})
            except ValueError:
                pass
    return res


def hardware() -> dict:
    g = gpus()
    info = {"cpu": cpu_name(), "threads": os.cpu_count() or 0, "ramGb": ram_gb(),
            "gpus": g}
    fp_src = "|".join([info["cpu"], str(info["threads"]), str(info["ramGb"]), os_name()] + [x["name"] for x in g])
    info["hostFp"] = hashlib.sha256(fp_src.encode()).hexdigest()[:16]
    return info


def on_battery() -> bool:
    """现在是不是在用电池。看不出来时当成接着电源(台式机、服务器没有电池)。"""
    if sys.platform.startswith("linux"):
        root = Path("/sys/class/power_supply")
        try:
            supplies = list(root.iterdir())
        except OSError:
            return False
        mains_online = False
        discharging = False
        for s in supplies:
            try:
                kind = (s / "type").read_text().strip()
                if kind in ("Mains", "USB", "USB_C", "USB_PD") and (s / "online").read_text().strip() == "1":
                    mains_online = True
                if kind == "Battery" and (s / "status").read_text().strip() == "Discharging":
                    discharging = True
            except OSError:
                continue
        return discharging and not mains_online
    if sys.platform == "win32":
        try:
            import ctypes

            class SPS(ctypes.Structure):
                _fields_ = [("ACLineStatus", ctypes.c_byte), ("BatteryFlag", ctypes.c_byte),
                            ("BatteryLifePercent", ctypes.c_byte), ("SystemStatusFlag", ctypes.c_byte),
                            ("BatteryLifeTime", ctypes.c_ulong), ("BatteryFullLifeTime", ctypes.c_ulong)]
            s = SPS()
            if ctypes.windll.kernel32.GetSystemPowerStatus(ctypes.byref(s)):  # type: ignore[attr-defined]
                return s.ACLineStatus == 0
        except Exception:
            pass
    return False


def peak_rss_mb(pid: int) -> float | None:
    """一个进程到现在为止的内存峰值(Linux 的 VmHWM);别的系统给不出时是空。"""
    try:
        for line in Path(f"/proc/{pid}/status").read_text().splitlines():
            if line.startswith("VmHWM:"):
                return round(int(line.split()[1]) / 1024, 1)
    except (OSError, ValueError):
        pass
    return None
