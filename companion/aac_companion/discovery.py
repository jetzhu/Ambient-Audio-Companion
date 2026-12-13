"""mDNS 广播:让同局域网的手机发现本 companion。

服务类型 _aac-sync._tcp.local.,TXT 带 v/name/engine(见 protocol/sync-protocol.md §2)。
engine 现在是 `speech`(转写交给这台电脑的语音服务)或 `none`(语音关着);老版本写的是 stub / faster-whisper。

注意:用 **AsyncZeroconf** + await 注册。同步版 Zeroconf.register_service() 从 uvicorn 的
async lifespan(运行中的事件循环线程)里调会阻塞循环 → EventLoopBlocked。
"""
from __future__ import annotations

import logging
import socket

from zeroconf import ServiceInfo
from zeroconf.asyncio import AsyncZeroconf

from . import PROTOCOL_VERSION

log = logging.getLogger("aac.discovery")

SERVICE_TYPE = "_aac-sync._tcp.local."


def _primary_ipv4() -> str:
    """取本机在局域网上的出口 IPv4(不实际发包,只问路由表)。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


class Advertiser:
    def __init__(self, name: str, port: int, engine_id: str, instance_id: str):
        self._azc: AsyncZeroconf | None = None
        self._info: ServiceInfo | None = None
        self._name = name
        self._port = port
        self._engine_id = engine_id
        self._instance_id = instance_id

    async def start(self) -> None:
        ip = _primary_ipv4()
        # 服务实例名需在类型下唯一;用友好名 + 端口
        instance = f"{self._name} ({self._port}).{SERVICE_TYPE}"
        self._info = ServiceInfo(
            SERVICE_TYPE,
            instance,
            addresses=[socket.inet_aton(ip)],
            port=self._port,
            properties={
                "v": str(PROTOCOL_VERSION),
                "name": self._name,
                "engine": self._engine_id,
                "id": self._instance_id,
            },
            server=f"{socket.gethostname()}.local.",
        )
        self._azc = AsyncZeroconf()
        await self._azc.async_register_service(self._info)
        log.info("mDNS advertising: %s @ %s:%d (engine=%s)", self._name, ip, self._port, self._engine_id)

    async def stop(self) -> None:
        if self._azc and self._info:
            try:
                await self._azc.async_unregister_service(self._info)
            finally:
                await self._azc.async_close()
        self._azc = None
        self._info = None
