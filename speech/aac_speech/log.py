"""日志里没有内容(docs/speech-service-design.md 13.2,SPS-15)。

写日志只有一个函数 `event(名字, 字段=值…)`:值只许是数字、真假、空,或者"名单上的词"——
短的、只由字母数字和 `_ . : @ + - /` 组成的字符串(作业编号、引擎键、错误代码、档名)。
别的字符串一律换成 `<redacted>`,所以就算哪里不小心把转出来的字或者热词交给了它,也写不进去。
异常只记类型名(`exc=` 传异常对象),不记消息:有的库会把输入塞进异常消息里。

别人家的日志也要管住(复审):aiohttp 出错时会把请求里的一截原始字节写进消息,asyncio 的
"Task exception was never retrieved" 会把异常的 repr(里面可能有整个管道的头,含热词)写进消息。
它们默认没有自己的出口,落到 `logging.lastResort` 印到标准错误,systemd 再收进盘上的日志。
所以 `setup` 把 `aiohttp`、`asyncio`、`py.warnings` 和 `lastResort` 都接到同一个出口,
格式只有"哪个记录器、什么级别、异常的类型名",不要消息、不要参数、不要回溯;
`sys.excepthook`、`threading.excepthook` 也换成只记类型名的。事件循环的异常处理在 server.py 里换。
"""
from __future__ import annotations

import logging
import re
import sys
import threading
import time
from pathlib import Path

SAFE = re.compile(r"^[A-Za-z0-9_.:@+\-/]{0,96}$")
_logger = logging.getLogger("aac-speech")
_logger.propagate = False
THIRD_PARTY = ("aiohttp", "asyncio", "py.warnings")
_handler: logging.Handler | None = None


class _SafeFormatter(logging.Formatter):
    """自己的记录原样写(event 已经洗过);别人的只写记录器名、级别、异常类型名。"""

    def format(self, record: logging.LogRecord) -> str:
        if record.name == _logger.name:
            return record.getMessage()
        ts = time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime(record.created))
        exc = record.exc_info[1] if record.exc_info else None
        parts = [ts, "third_party", f"logger={clean(record.name)}", f"level={clean(record.levelname)}"]
        if exc is not None:
            parts.append(f"exc={clean(exc)}")
        return " ".join(parts)

    def formatException(self, ei) -> str:      # 不要回溯
        return ""

    def formatStack(self, stack_info) -> str:
        return ""


def setup(log_file: Path | None = None, level: int = logging.INFO) -> None:
    global _handler
    old = _handler
    for lg in (_logger,) + tuple(logging.getLogger(n) for n in THIRD_PARTY):
        for h in list(lg.handlers):
            if h is old or lg is _logger:
                lg.removeHandler(h)
    if old is not None:
        old.close()
    if log_file:
        log_file.parent.mkdir(parents=True, exist_ok=True)
        h: logging.Handler = logging.FileHandler(log_file, encoding="utf-8")
    else:
        h = logging.StreamHandler(sys.stderr)
    h.setFormatter(_SafeFormatter())
    _handler = h
    _logger.addHandler(h)
    _logger.setLevel(level)
    for n in THIRD_PARTY:
        lg = logging.getLogger(n)
        lg.addHandler(h)
        lg.propagate = False
    logging.captureWarnings(True)
    logging.raiseExceptions = False           # 写日志出了错时,logging 默认把消息和参数印到标准错误
    logging.lastResort = h                    # 别的库没有出口的记录也走这里(只记类型名)
    sys.excepthook = _excepthook
    threading.excepthook = _thread_excepthook


def _excepthook(tp, value, tb) -> None:
    warn("uncaught", exc=value if value is not None else tp)


def _thread_excepthook(args) -> None:
    warn("thread_uncaught", exc=args.exc_value if args.exc_value is not None else args.exc_type)


def loop_exception_handler(loop, context: dict) -> None:
    """事件循环的异常处理:只记异常的类型名。默认的那个会把异常的 repr 和任务的 repr 写进日志。"""
    exc = context.get("exception")
    warn("loop_error", exc=exc if exc is not None else "none")


def clean(v) -> str:
    if v is None or isinstance(v, bool):
        return str(v).lower()
    if isinstance(v, int):
        return str(v)
    if isinstance(v, float):
        return f"{v:.4g}"
    if isinstance(v, BaseException):
        return type(v).__name__
    if isinstance(v, type) and issubclass(v, BaseException):
        return v.__name__
    if isinstance(v, str) and SAFE.match(v):
        return v
    return "<redacted>"


def event(name: str, level: int = logging.INFO, **fields) -> None:
    ts = time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime())
    parts = [ts, clean(name)] + [f"{clean(k)}={clean(v)}" for k, v in fields.items()]
    _logger.log(level, " ".join(parts))


def warn(name: str, **fields) -> None:
    event(name, logging.WARNING, **fields)
