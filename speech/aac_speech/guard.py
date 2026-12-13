"""每个进程启动时自己做的几样(docs/speech-service-design.md 6.5、12.5)。管事的进程和每个工作进程都调,不指望继承。

- 不留转储:Linux 上 `prctl(PR_SET_DUMPABLE, 0)`(同一个账号的进程也不能调试它)加 `RLIMIT_CORE = 0`;
  Windows 上关掉出错对话框和上报(`SetErrorMode`)。做不到的只记一行,不让服务起不来。
- 不往外连(12.5):装一个审计钩子,Python 里任何往非回环地址的 `connect` / `sendto` 都抛 PermissionError;
  查名字(`getaddrinfo`、`gethostbyname`、反查)也一样:只许字面的回环地址和空(绑定用),
  不然 `connect` 被挡之前 DNS 的查询已经出去了。
  它管不到原生库里自己开的套接字(那要靠单元文件里的 `IPAddressDeny=any` 一类),但挡得住 Python 这一层的统计、下载。
- 模型库的"离线"开关都打开(`HF_HUB_OFFLINE=1` 这一类),不发统计。
"""
from __future__ import annotations

import ipaddress
import os
import socket
import sys

OFFLINE_ENV = {
    "HF_HUB_OFFLINE": "1",
    "TRANSFORMERS_OFFLINE": "1",
    "HF_HUB_DISABLE_TELEMETRY": "1",
    "DO_NOT_TRACK": "1",
}

_installed = False


def harden_process() -> dict:
    """返回做成了哪几样(只有真假,进状态)。"""
    done = {"noDump": False, "noCore": False}
    if sys.platform.startswith("linux"):
        try:
            import ctypes
            libc = ctypes.CDLL(None, use_errno=True)
            PR_SET_DUMPABLE = 4
            done["noDump"] = libc.prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) == 0
        except Exception:
            pass
    if os.name == "posix":
        try:
            import resource
            resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
            done["noCore"] = True
        except Exception:
            pass
    elif os.name == "nt":
        try:
            import ctypes
            SEM_FAILCRITICALERRORS, SEM_NOGPFAULTERRORBOX = 0x0001, 0x0002
            ctypes.windll.kernel32.SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX)  # type: ignore[attr-defined]
            done["noDump"] = True
        except Exception:
            pass
    os.environ.update(OFFLINE_ENV)
    return done


def _is_local_address(addr) -> bool:
    if isinstance(addr, (str, bytes)):          # AF_UNIX 的路径、抽象名字
        return True
    if not isinstance(addr, tuple) or not addr:
        return False
    host = addr[0]
    if isinstance(host, bytes):
        host = host.decode(errors="replace")
    try:
        return ipaddress.ip_address(str(host).split("%")[0]).is_loopback
    except ValueError:
        return False                            # 主机名:一律不许(连回环也要写字面地址)


_NAME_EVENTS = ("socket.getaddrinfo", "socket.gethostbyname", "socket.gethostbyname_ex", "socket.gethostbyaddr",
                "socket.getnameinfo")


def _name_ok(host) -> bool:
    """查名字时许的:空(绑定所有地址时 getaddrinfo 传 None 或 '')和字面的回环地址。主机名一律不许,localhost 也不许。"""
    if host is None or host in ("", b""):
        return True
    if isinstance(host, tuple):                 # getnameinfo 传的是 (地址, 端口, …)
        return _is_local_address(host)
    if isinstance(host, bytes):
        host = host.decode(errors="replace")
    try:
        return ipaddress.ip_address(str(host).split("%")[0]).is_loopback
    except ValueError:
        return False


def _audit(event: str, args) -> None:
    if event in _NAME_EVENTS:
        if not _name_ok(args[0] if args else None):
            raise PermissionError("aac-speech 不往外连(12.5):不查名字")
        return
    if event in ("socket.connect", "socket.sendto", "socket.sendmsg"):
        sock = args[0]
        addr = args[1] if len(args) > 1 else None
        if event == "socket.sendmsg":
            addr = args[1] if len(args) > 1 else None
            if addr is None:
                return
        fam = getattr(sock, "family", None)
        if fam == getattr(socket, "AF_UNIX", object()):
            return
        if not _is_local_address(addr):
            raise PermissionError("aac-speech 不往外连(12.5)")


def no_outbound() -> None:
    """装审计钩子。装上就撤不掉,一个进程装一次。"""
    global _installed
    if not _installed:
        sys.addaudithook(_audit)
        _installed = True
