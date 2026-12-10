"""直连服务的入口。

    python -m aac_companion.link run            启动(前台;Ctrl-C 结束)
    python -m aac_companion.link code           升级前的直连码(整台电脑共用一把密钥),写到 data/link-code.txt(只有自己能读)。
                                                新加设备请用 python -m aac_companion devices add <成员>:每台设备一把钥匙
    python -m aac_companion.link code --qr      把直连码显示成二维码,手机 App 的设置里点「扫码」(按回车后从屏幕上消失)
    python -m aac_companion.link code --qr-png <文件>   二维码存成图片(只有自己能读;用完删掉)
    python -m aac_companion.link code --print   生成直连码并显示出来(要手抄 / 复制时用;别让别人看到)
    python -m aac_companion.link stun           现在把配好的 STUN 服务器都问一遍:哪些答了、多快,这会儿建连接会用哪一档

环境变量:
  AAC_LINK_MAILBOX         碰头点地址(必填),如 https://example.org/aac-mailbox
  AAC_LINK_STUN_PUBLIC     先用的 STUN 服务器(公共的),逗号分隔,最多 4 个。不设 = 内置的三个
                           (Cloudflare、Google、Twilio);设成 none = 不用公共的
  AAC_LINK_STUN_OWN        自己的 STUN 服务器,如 stun:example.org:3478,最多 2 个。**公共的一个都问不到时才用**。
                           (AAC_LINK_STUN 是它改名之前的写法,仍然认。)两档都会打进直连码:改了要重新生成、手机上重新填
  AAC_LINK_FRONTDOOR       前门(companion)地址,如 https://127.0.0.1:8765。设了就把请求转给前门:前门按设备认人,
                           再转给模型(模型服务只听本机)。推荐这样用;前门的证书指纹从 data/cert.pem 读,钉住
  AAC_LINK_UPSTREAM        没设前门时请求直接转给谁(默认 http://127.0.0.1:11434,Ollama 的默认地址)。
                           这样用时模型服务前面没有"这是谁"这一关,只适合一个人用
  AAC_LINK_PORT            路由器转发到这台电脑的 UDP 端口(没做端口转发就不填)
  AAC_LINK_PUBLIC_NAME     这台电脑的公网域名(没有就不填)
  AAC_LINK_ICE_SKIP        不用哪些网段的本机地址(默认是 Tailscale 的地址段)
  AAC_LINK_GATHER_TIMEOUT  等 STUN 应答最多几秒(默认 2)
  AAC_LINK_INVITE          碰头点的邀请码(碰头点的主人发的,aacinv1.… 开头)。也可以写在 data/link_invite.txt 里。
                           碰头点要邀请码时必填;有了它,打洞打不通时才有中继可走。它会被打进直连码,手机不用另外填。

替谁在碰头点上等着:data/devices.json 里每台有钥匙、没作废的设备(python -m aac_companion devices …),改了几秒内生效。
升级前的共用密钥 data/link_secret.txt 迁成了一台"旧式"设备。**直连码和设备码都是钥匙**,和密码一样对待。
"""
from __future__ import annotations

import asyncio
import ipaddress
import logging
import os
import stat
import sys

from ..config import DATA_DIR
from . import linkcode, qr
from .service import LinkService, load_settings, load_stun
from .stun import StunChooser, ask, host_of


def _write_private(path, text: str) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, stat.S_IRUSR | stat.S_IWUSR)
    with os.fdopen(fd, "w") as f:
        f.write(text)
    os.chmod(path, stat.S_IRUSR | stat.S_IWUSR)


async def stun_report(public: list[str], own: list[str]) -> int:
    """把两档 STUN 服务器都问一遍,再照建连接时的规则挑一次。不显示任何地址。返回 0;一个都问不到返回 1。"""
    answers = await ask(public + own, window=2.0, wait_all=True)
    for label, urls in (("公共的(先用)", public), ("自己的(公共的都问不到时才用)", own)):
        print(f"{label}:" + ("" if urls else " 没有配"))
        for url in urls:
            got = answers.get(url)
            if got is None:
                print(f"  {host_of(url)}: 2 秒内没有应答")
                continue
            try:
                private = not ipaddress.ip_address(got.address).is_global
            except ValueError:
                private = False
            note = ";它报回来的是内网地址:它和这台电脑在同一个路由器后面" if private else ""
            print(f"  {host_of(url)}: 应答了,{got.rtt_ms:.0f} ms{note}")
    choice = await StunChooser(public, own).choose()
    print(f"这会儿建一条连接,STUN 用的是:{choice.describe()}")
    return 0 if choice.url or choice.tier == "off" else 1


def main(argv: list[str]) -> int:
    for stream in (sys.stdout, sys.stderr):  # Windows 控制台默认不是 UTF-8
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    command = argv[0] if argv else "run"
    if command in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    if command == "new-secret":
        print("整台电脑共用一把密钥的做法已经换掉了:每台设备一把钥匙。\n"
              "  加设备:python -m aac_companion devices add <成员>\n"
              "  作废旧的共用密钥:python -m aac_companion devices revoke <设备>(devices list 里标着「旧式」的那台)",
              file=sys.stderr)
        return 2
    if command == "stun":       # 只看 STUN 的设置,不需要碰头点
        try:
            public, own = load_stun()
        except ValueError as exc:
            print(f"错误: {exc}", file=sys.stderr)
            return 2
        return asyncio.run(stun_report(public, own))
    try:
        settings = load_settings(DATA_DIR)
    except ValueError as exc:
        print(f"错误: {exc}", file=sys.stderr)
        return 2
    if command == "code":
        from ..household import LEGACY_LINK, Registry
        legacy = [d for d in Registry(DATA_DIR).link_devices() if d.kind == LEGACY_LINK and d.key == settings.secret]
        if not settings.secret or not legacy:
            print("没有有效的共用直连码了。给设备发设备码:python -m aac_companion devices add <成员>", file=sys.stderr)
            return 2
        code = settings.link_code()
        if "--qr-png" in argv:
            at = argv.index("--qr-png")
            if at + 1 >= len(argv) or argv[at + 1].startswith("--"):
                print("用法: code --qr-png <文件>", file=sys.stderr)
                return 2
            qr.save_png(code, argv[at + 1])
            print(f"二维码已存到 {argv[at + 1]}(只有你能读)。它和直连码一样是钥匙:扫完就删,别发给别人。")
        elif "--qr" in argv:
            status = qr.show(code)
            if status:
                return status
        elif "--print" in argv:
            print(code)
        else:
            out = DATA_DIR / "link-code.txt"
            _write_private(out, code + "\n")
            print(f"直连码({len(code)} 个字符)已写到 {out}(只有你能读)。把它整段复制到手机 App 的设置 →「直连码」。")
        info = linkcode.parse(code)
        if info["t"] or info["f"]:
            stun = f"公共的 {len(info['t'])} 个(先用),自己的 {len(info['f'])} 个(公共的都问不到时才用)"
        else:
            stun = "无(只有手机和电脑在同一个网络里才连得上)"
        print(f"碰头点: {info['m']}   STUN: {stun}", file=sys.stderr)
        return 0
    if command != "run":
        print(__doc__)
        return 2
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s", datefmt="%H:%M:%S")
    logging.getLogger("aioice").setLevel(logging.WARNING)
    try:
        from ..household import Registry
        asyncio.run(LinkService(settings, registry=Registry(DATA_DIR)).run())
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
