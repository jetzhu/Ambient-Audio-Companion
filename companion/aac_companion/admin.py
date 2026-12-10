"""管理命令:只在电脑上敲(HH-10,docs/household-design.md 第 12 节)。没有走网络的管理接口。

    python -m aac_companion people add <名字>
    python -m aac_companion people list
    python -m aac_companion people remove <名字或编号>          先作废这个成员的全部设备,再从名单里去掉
    python -m aac_companion devices add <成员> [--name 名字] [--qr | --qr-png 文件 | --print]
                                    给成员加一台设备,发一个设备码(aaclink2.…)。默认写到 data/device-code.txt
    python -m aac_companion devices list
    python -m aac_companion devices revoke <设备名或编号>        这台设备在所有路上马上失效
    python -m aac_companion usage                               排队和设备的数字(只有数字,没有内容)

设备码要碰头点、STUN、邀请码,和直连服务读的是同一组环境变量(AAC_LINK_MAILBOX 等,见 python -m aac_companion.link help);
装成常驻服务的,用 bash link-service/install.sh admin devices add … 会自动读那里的 link.env。
**设备码就是钥匙**:不进日志、不上命令行、不截图发群。
"""
from __future__ import annotations

import os
import stat
import sys

from .config import DATA_DIR, load
from .household import LEGACY_LINK, LEGACY_TOKEN, Registry


def _write_private(path, text: str) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, stat.S_IRUSR | stat.S_IWUSR)
    with os.fdopen(fd, "w") as f:
        f.write(text)
    os.chmod(path, stat.S_IRUSR | stat.S_IWUSR)


def _opt(argv: list[str], name: str) -> str | None:
    if name in argv:
        at = argv.index(name)
        if at + 1 < len(argv) and not argv[at + 1].startswith("--"):
            return argv[at + 1]
        raise SystemExit(f"{name} 后面要跟一个值")
    return None


def people(reg: Registry, argv: list[str]) -> int:
    cmd = argv[0] if argv else "list"
    if cmd == "add" and len(argv) >= 2:
        p = reg.add_person(" ".join(argv[1:]))
        print(f"加了成员「{p.name}」(编号 {p.id[:8]})。给这个成员加设备:devices add {p.name}")
        return 0
    if cmd == "list":
        devices = list(reg.devices.values())
        for p in reg.people.values():
            n = sum(1 for d in devices if d.person == p.id and d.active)
            print(f"{p.id[:8]}  {p.name}  设备 {n} 台  建于 {p.created[:10]}")
        if not reg.people:
            print("还没有成员")
        return 0
    if cmd == "remove" and len(argv) >= 2:
        p = reg.find_person(" ".join(argv[1:]))
        if p is None:
            print("没有这个成员(用名字,或者 people list 里的编号)", file=sys.stderr)
            return 2
        if (DATA_DIR / "people" / p.id).exists():
            # 导出和删除归档是第 4 步第 4 段(要先问要不要导出,再删目录和密钥);在那之前不让名单和归档对不上
            print(f"「{p.name}」在这台电脑上有归档(data/people/{p.id[:8]}…),现在还不能连归档一起去掉。\n"
                  f"要先停掉这个成员的设备:devices revoke <设备>。", file=sys.stderr)
            return 2
        p, n = reg.remove_person(p.id)
        print(f"去掉了成员「{p.name}」,作废了这个成员的 {n} 台设备。(这个成员在电脑上没有归档,没有别的要删的。)")
        return 0
    print(__doc__)
    return 2


def devices(reg: Registry, argv: list[str]) -> int:
    cmd = argv[0] if argv else "list"
    if cmd == "add" and len(argv) >= 2 and not argv[1].startswith("--"):
        person = reg.find_person(argv[1])
        if person is None:
            print("没有这个成员(用名字,或者 people list 里的编号)", file=sys.stderr)
            return 2
        name = _opt(argv, "--name") or f"{person.name}的手机"
        qr_png = _opt(argv, "--qr-png")
        try:
            from .link.service import load_settings
            settings = load_settings(DATA_DIR)
        except ValueError as exc:
            print(f"错误: {exc}\n(设备码要碰头点等设置;常驻服务的用 bash link-service/install.sh admin …)", file=sys.stderr)
            return 2
        from .link import linkcode, qr
        cfg = load()
        device, key = reg.add_device(person.id, name)
        code = linkcode.make_device_code(settings.mailbox, key, settings.stun_public, settings.invite,
                                         settings.stun_own, cfg.instance_id, cfg.name)
        print(f"给「{person.name}」加了设备「{device.name}」(编号 {device.id[:8]})。"
              f"用这个码的手机,记录交给这台电脑「{cfg.name}」,算在「{person.name}」名下;手机上会先显示这两个名字让人确认。",
              file=sys.stderr)
        print("在手机上:设置 →「我的电脑」→ 扫码添加电脑(或粘贴设备码)。", file=sys.stderr)
        if qr_png:
            qr.save_png(code, qr_png)
            print(f"设备码的二维码存到了 {qr_png}(只有你能读)。它是钥匙:扫完就删。", file=sys.stderr)
        elif "--qr" in argv:
            return qr.show(code)
        elif "--print" in argv:
            print(code)
        else:
            out = DATA_DIR / "device-code.txt"
            _write_private(out, code + "\n")
            print(f"设备码已写到 {out}(只有你能读)。粘贴到手机 App 的设置 →「我的电脑」,填完把文件删掉。",
                  file=sys.stderr)
        return 0
    if cmd == "list":
        seen = reg.last_seen()
        shared = False
        for d in reg.devices.values():
            owner = reg.people.get(d.person)
            state = f"作废于 {d.revoked[:10]}" if d.revoked else ("成员已去掉" if owner is None else "有效")
            kind = {LEGACY_LINK: "  旧式:整台电脑共用的直连密钥", LEGACY_TOKEN: "  旧式:PIN 配对的 token"}.get(d.kind, "")
            if d.kind == LEGACY_LINK and d.active:
                shared = True
            last = seen.get(d.id, "")[:16].replace("T", " ") or "没连过"
            print(f"{d.id[:8]}  {d.name}  归「{owner.name if owner else '?'}」  {state}  最后连上 {last}{kind}")
        if not reg.devices:
            print("还没有设备")
        if shared:
            print("\n注意:整台电脑共用的直连密钥还有效。丢了任何一部用它的手机,都要把它作废、给每台手机重新发设备码。")
        return 0
    if cmd == "revoke" and len(argv) >= 2:
        d = reg.find_device(" ".join(argv[1:]))
        if d is None:
            print("没有这台设备(用名字,或者 devices list 里的编号)", file=sys.stderr)
            return 2
        reg.revoke_device(d.id)
        print(f"作废了「{d.name}」。前门马上不认它;直连服务几秒内断开它、不再替它等着。它手机上已有的数据管不到。")
        return 0
    print(__doc__)
    return 2


def main(argv: list[str]) -> int:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    reg = Registry(DATA_DIR, computer_name=load().name)
    try:
        if argv[0] == "people":
            return people(reg, argv[1:])
        if argv[0] == "devices":
            return devices(reg, argv[1:])
        if argv[0] == "usage":
            active = sum(1 for d in reg.devices.values() if d.active)
            print(f"成员 {len(reg.people)} 个,有效设备 {active} 台。(排队的数字在前门的日志和 /health 以后的版本里;归档的用量随第 2 段。)")
            return 0
    except ValueError as exc:
        print(f"错误: {exc}", file=sys.stderr)
        return 2
    print(__doc__)
    return 2
