"""工作进程的主循环:管道的那一头(docs/speech-service-design.md 7.1)。

启动时:
1. 把原来的标准输出复制一份当成给管事的进程回话的管道,再把标准输出(和默认的标准错误)接到空设备:
   引擎的库自己打印的东西(有的会打出转出来的字)一律丢掉(6.3、13.2)。调试开关 `engine_output = "keep"` 时才留标准错误。
   Windows 上 `dup2` 只换了 C 运行库的描述符,原生代码用 `GetStdHandle` 拿到的还是原来的管道,所以另外用
   `SetStdHandle` 把 Win32 的标准输出、标准错误也指到空设备(没在 Windows 上跑过,S11 验)。
   回话走的是原来标准输出的那一份复制,不是 7.1 说的另开一对管道:两边(POSIX、Windows)都只用标准输入输出,最简单。
2. 自己做 6.5 的那几样(guard.py),不指望从管事的进程继承;装"不往外连"的审计钩子。
   `main` 角色把自己的优先级再调低一档(POSIX 上 nice +5,Windows 上 BELOW_NORMAL):
   同一个单元里 live 工作进程要比它先拿到 CPU(8.6)。
3. 等 `init`:装载这一类运行库的引擎,每个转一段合成的声音自测,报回哪些能用、装载花了多久。

之后一条一条地算:管事的进程同时只交一条。PCM 在一块 bytearray 里,算完填零。
每次回 `asr` 时带上这个进程现在的常驻内存(`rssMb`,Linux 读 /proc/self/statm;别的系统没有):
管事的进程看它涨过 `recycle_rss_mb` 就在空闲时让这个进程 `exit`、再起一个(FireRed 越跑越大)。
标准输入读到头(管事的进程没了,包括被 kill -9)就退出。
"""
from __future__ import annotations

import argparse
import os
import sys
import time

from aac_speech_proto import pipe


def _redirect_output(keep_stderr: bool):
    proto_fd = os.dup(1)
    devnull = os.open(os.devnull, os.O_WRONLY)
    os.dup2(devnull, 1)
    if not keep_stderr:
        os.dup2(devnull, 2)
    os.close(devnull)
    sys.stdout = open(os.devnull, "w")
    if not keep_stderr:
        sys.stderr = open(os.devnull, "w")
    if os.name == "nt":
        _win_std_handles(keep_stderr)
    return os.fdopen(proto_fd, "wb", buffering=1 << 16)


def _win_std_handles(keep_stderr: bool) -> None:
    """Windows:Win32 的标准输出(和标准错误)也指到空设备;做不到就算了(只少一道)。"""
    try:
        import ctypes
        import msvcrt
        k32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
        STD_OUTPUT_HANDLE, STD_ERROR_HANDLE = -11, -12
        k32.SetStdHandle(STD_OUTPUT_HANDLE, msvcrt.get_osfhandle(1))  # type: ignore[attr-defined]
        if not keep_stderr:
            k32.SetStdHandle(STD_ERROR_HANDLE, msvcrt.get_osfhandle(2))  # type: ignore[attr-defined]
    except Exception:
        pass


def rss_mb() -> float | None:
    """这个进程现在的常驻内存(MiB);看不到就是空。"""
    try:
        with open("/proc/self/statm", "rb") as f:
            pages = int(f.read().split()[1])
        return round(pages * os.sysconf("SC_PAGE_SIZE") / (1 << 20), 1)
    except (OSError, ValueError, IndexError, AttributeError):
        return None


def lower_priority() -> bool:
    """main 工作进程让 live 先(8.6):在现有的基础上再低一档。只能往低调,不要权限。"""
    try:
        if os.name == "posix":
            os.nice(5)
            return True
        if os.name == "nt":
            import ctypes
            BELOW_NORMAL_PRIORITY_CLASS = 0x4000
            k32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
            return bool(k32.SetPriorityClass(k32.GetCurrentProcess(), BELOW_NORMAL_PRIORITY_CLASS))
    except (OSError, AttributeError):
        pass
    return False


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(prog="aac_speech_worker")
    ap.add_argument("--family", required=True)
    ap.add_argument("--role", default="main")
    args = ap.parse_args(argv)

    out = _redirect_output(os.environ.get("AAC_SPEECH_ENGINE_OUTPUT") == "keep")
    inp = os.fdopen(os.dup(0), "rb", buffering=1 << 16)

    from aac_speech import guard
    hardened = guard.harden_process()
    guard.no_outbound()
    if args.role == "main":
        hardened["lowerPriority"] = lower_priority()

    from .engines import make
    from .engines.base import EngineError

    engines: dict = {}

    def reply(head: dict) -> None:
        pipe.write_sync(out, head)

    while True:
        try:
            head, payload = pipe.read_sync(inp)
        except (EOFError, OSError, ValueError):
            os._exit(0)
        op = head.get("op")
        rid = head.get("rid")
        try:
            if op == "init":
                report = {}
                for spec in head.get("engines", []):
                    name = spec["name"]
                    r = {"ok": False, "reason": None, "loadMs": 0, "info": {}, "loaded": False}
                    try:
                        eng = make(spec)
                        r["info"] = eng.info()
                        r["loadMs"] = eng.ensure_loaded()
                        if head.get("selftest", True):
                            eng.selftest()
                        engines[name] = eng
                        r["ok"] = True
                        r["loaded"] = eng.loaded
                    except EngineError as e:
                        r["reason"] = e.code
                    except Exception as e:      # 只记类型名
                        r["reason"] = "load_error:" + type(e).__name__
                    report[name] = r
                reply({"op": "ready", "pid": os.getpid(), "role": args.role, "family": args.family,
                       "engines": report, "guard": hardened})
            elif op == "asr":
                eng = engines.get(head.get("engine"))
                if eng is None:
                    reply({"op": "asr", "rid": rid, "error": "unknown_engine"})
                    continue
                load_ms = eng.ensure_loaded()
                mv = memoryview(payload)
                views, off = [], 0
                for it in head.get("items", []):
                    b = int(it["bytes"])
                    views.append(mv[off:off + b])
                    off += b
                t = time.monotonic()
                try:
                    res = eng.transcribe_pcm16(views, head.get("opts") or {})
                    infer_ms = int((time.monotonic() - t) * 1000)
                    for it, r in zip(head.get("items", []), res):
                        r["n"] = it["n"]
                    rss = getattr(eng, "fake_rss_mb", None) or rss_mb()
                    reply({"op": "asr", "rid": rid, "items": res, "inferMs": infer_ms, "loadMs": load_ms, "rssMb": rss})
                except EngineError as e:
                    reply({"op": "asr", "rid": rid, "error": "engine_error", "reason": e.code})
                except Exception as e:
                    reply({"op": "asr", "rid": rid, "error": "engine_error", "reason": type(e).__name__})
                finally:
                    del views
                    payload[:] = bytes(len(payload))     # 同样长度的覆盖,不改大小
                    try:
                        mv.release()
                    except BufferError:
                        pass
            elif op == "load":
                eng = engines.get(head.get("engine"))
                ms = eng.ensure_loaded() if eng else 0
                reply({"op": "load", "rid": rid, "ok": eng is not None, "loadMs": ms})
            elif op == "unload":
                eng = engines.get(head.get("engine"))
                if eng:
                    eng.unload()
                reply({"op": "unload", "rid": rid, "ok": eng is not None})
            elif op == "ping":
                reply({"op": "pong", "rid": rid, "pid": os.getpid(),
                       "loaded": {n: e.loaded for n, e in engines.items()}})
            elif op == "exit":
                os._exit(0)
            else:
                reply({"op": "error", "rid": rid, "error": "unknown_op"})
        except (BrokenPipeError, OSError):
            os._exit(0)
