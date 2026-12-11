"""入口:python -m aac_companion

环境变量(均可选):
  AAC_COMPANION_HOST     绑定地址(默认 0.0.0.0,局域网可达)
  AAC_COMPANION_PORT     端口(默认 8765)
  AAC_COMPANION_NAME     友好名(默认主机名)
  AAC_COMPANION_ENGINE   stub | faster-whisper(默认 stub)
  AAC_COMPANION_MODEL    faster-whisper 模型尺寸(默认 base)
  AAC_COMPANION_COMPUTE  faster-whisper 精度(默认 int8)
  AAC_COMPANION_PIN      固定配对 PIN(默认每次启动随机)
  AAC_COMPANION_MODEL_UPSTREAM  本机的模型服务(OpenAI 兼容),如 http://127.0.0.1:11434;前门把设备的模型请求转给它
  AAC_COMPANION_MODEL_KEY       模型服务要的 key(没有就不填)

管理命令(people / devices / usage / mail)见 admin.py:python -m aac_companion help
"""
from __future__ import annotations

import logging
import sys

import asyncio
import os

import uvicorn

from .config import load
from .server import create_app


def main() -> None:
    # Windows 控制台默认 cp1252,打不出中文 → 强制 UTF-8
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        datefmt="%H:%M:%S",
    )
    if len(sys.argv) > 1 and sys.argv[1] in ("people", "devices", "usage", "mail", "help", "-h", "--help"):
        from .admin import main as admin_main
        sys.exit(admin_main(sys.argv[1:]))
    cfg = load()
    # --pair [成员]:强制开配对窗口(即使已有设备),配上的设备归这个成员。默认仅首启(还没有任何设备)自动开窗。
    force_pair = "--pair" in sys.argv
    pair_person = None
    if force_pair:
        at = sys.argv.index("--pair")
        if at + 1 < len(sys.argv) and not sys.argv[at + 1].startswith("--"):
            pair_person = sys.argv[at + 1]
    app = create_app(cfg, force_pair_window=force_pair, pair_person=pair_person)
    # uvicorn 自己装 SIGINT/SIGTERM;lifespan 负责起停 mDNS。
    # slice 4:自签 HTTPS(手机按指纹 pin,见 §5.2)
    main_cfg = uvicorn.Config(app, host=cfg.host, port=cfg.port, log_level="warning",
                              ssl_certfile=cfg.cert_file, ssl_keyfile=cfg.key_file)
    web_port = int(os.environ.get("AAC_COMPANION_WEB_PORT") or 8770)
    if web_port <= 0:
        uvicorn.Server(main_cfg).run()
        return
    # 网页访问(HH-15):另一个口,只在本机监听、不走 TLS(localhost 浏览器当作安全环境;经 Tailscale 来的由 tailscale serve 加 https)
    from .web import create_web_app
    web = uvicorn.Server(uvicorn.Config(create_web_app(app, web_port), host="127.0.0.1", port=web_port,
                                        log_level="warning", lifespan="off"))
    web.install_signal_handlers = lambda: None          # 信号由前门那个接;它停了网页跟着停
    main = uvicorn.Server(main_cfg)

    async def both():
        logging.getLogger("aac.web").info("网页访问:http://localhost:%d(只在本机)", web_port)
        t = asyncio.create_task(web.serve())
        try:
            await main.serve()
        finally:
            web.should_exit = True
            await t

    asyncio.run(both())


if __name__ == "__main__":
    main()
