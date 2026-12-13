"""占位引擎 —— **这不是转写**(docs/speech-service-design.md 7.1、9.7、14)。

只给测试和故障注入用:`capabilities` 里标 `test: true`,路由器平时不用它。
它对任何音频都回**空字**,并在每段结果里带 `"stub": true`,所以不会有一句看着像转写的假文字被当真存下来
(第 2 节说的 `[stub transcription …]` 那种事不会再有)。

故障注入:请求的内容帧里放 `"stub": {…}`(只有这个适配器认,别的引擎不看):
- `delayMs`:每段先等这么久(模拟慢引擎,测插队和探活)
- `crash`:算到这里自己 `kill -9`(测工作进程崩了)
- `error`:抛异常(测 engine_error)
- `hang`:一直不回(测时限)
- `echo`:把内容帧里的热词原样当成字回出来 —— 只给金丝雀测试用(6.3、14):
  它让一句"不可能自然出现的话"走完整条结果的路,然后去盘上和日志里找它。
- `print`:把热词打印到 `sys.stdout`、`sys.stderr`,再用 `os.write` 直接写描述符 1 和 2 —— 测 13.2 的
  "引擎自己打印的东西一律丢掉":作业照样要成(没写进回话的管道),日志里也不许有。
- `leakTmp`:把热词写进 `TMPDIR` 里的一个文件,不删 —— 测金丝雀搜得到工作进程临时目录里留下的东西(反过来验金丝雀)。
- `rssMb`:让工作进程报这么多的常驻内存(测"内存涨过 recycle_rss_mb 就在空闲时重起")。
引擎设置的 decode 里还可以写 `maxItemSec`(报给 capabilities 的一段最长几秒;测按引擎的上限)。
"""
from __future__ import annotations

import os
import signal
import sys
import tempfile
import time

from .base import AsrEngine, EngineError, empty_result


class StubEngine(AsrEngine):
    adapter = "stub"

    fake_rss_mb = None

    def info(self) -> dict:
        d = super().info()
        d.update({"langs": ["zh", "en"], "codeSwitch": True, "test": True})
        if isinstance(self.decode.get("maxItemSec"), int):
            d["maxItemSec"] = self.decode["maxItemSec"]
        return d

    def load(self) -> None:
        pass

    def transcribe_pcm16(self, items: list[memoryview], opts: dict) -> list[dict]:
        cfg = dict(self.decode)
        cfg.update(opts.get("stub") or {})
        self.fake_rss_mb = cfg.get("rssMb")
        out = []
        for mv in items:
            if cfg.get("delayMs"):
                time.sleep(float(cfg["delayMs"]) / 1000)
            if cfg.get("crash"):
                if hasattr(signal, "SIGKILL"):
                    os.kill(os.getpid(), signal.SIGKILL)
                os._exit(137)
            if cfg.get("hang"):
                time.sleep(3600)
            if cfg.get("error"):
                raise EngineError("engine_error")
            hw = [str(x) for x in ((opts.get("context") or {}).get("hotwords") or [])]
            if cfg.get("print"):
                line = " ".join(hw) + "\n"
                print(line, end="", flush=True)
                print(line, end="", file=sys.stderr, flush=True)
                for fd in (1, 2):
                    try:
                        os.write(fd, line.encode("utf-8", "replace"))
                    except OSError:
                        pass
            if cfg.get("leakTmp"):
                with tempfile.NamedTemporaryFile("w", encoding="utf-8", prefix="stub-leak-", delete=False) as f:
                    f.write(" ".join(hw))
            r = empty_result()
            r["stub"] = True
            if cfg.get("echo"):
                r["text"] = " ".join(hw)
            r["ms"] = len(mv) * 1000 // 32000
            out.append(r)
        return out

    def transcribe(self, items, opts):
        raise EngineError("unsupported")

    def selftest(self) -> None:
        self.transcribe_pcm16([memoryview(bytes(3200))], {})
