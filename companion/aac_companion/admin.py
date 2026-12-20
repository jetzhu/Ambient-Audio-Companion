"""管理命令:只在电脑上敲(HH-10,docs/household-design.md 第 12 节)。没有走网络的管理接口。

    python -m aac_companion people add <名字>
    python -m aac_companion people list
    python -m aac_companion people export <成员> [--out 文件.zip]
                                    把这个成员的归档导出成一个明文 zip(转写、笔记、音频),给 ta 带走
    python -m aac_companion people remove <成员> [--export 文件.zip | --no-export] [--confirm <成员名字>]
                                    作废这个成员的全部设备,抹掉 ta 的归档(先删密钥再删文件),再从名单里去掉。
                                    有归档时先问要不要导出,再要你输入 ta 的名字确认;不在终端里跑时要带齐这几个参数
    python -m aac_companion pair [<成员>] [--name 名字]
                                    加一部手机,一步步来:选成员(只有一个就是 ta)、起名字、在屏幕上显示二维码,
                                    等手机扫完连上来就清掉二维码、说「已连上」。15 分钟没人用,码作废(装好的常驻服务里就是 aac pair)
    python -m aac_companion devices add <成员> [--name 名字] [--qr | --qr-png 文件 | --print]
                                    给成员加一台设备,发一个设备码(aaclink2.…)。默认写到 data/device-code.txt。
                                    15 分钟内要有手机用它连上来,不然作废
    python -m aac_companion devices list
    python -m aac_companion devices revoke <设备名或编号>        这台设备在所有路上马上失效
    python -m aac_companion devices revoke <浏览器编号>          网页访问登录过的浏览器也在 devices list 里,一样能作废
    python -m aac_companion people web <成员> [off]              看这个成员的网页访问(只有有没有,没有内容);off 是关掉
                                    (主人只能关,不能开、不能设口令:口令和抄写码只有本人在手机上设)
    python -m aac_companion people tz <成员> [<时区>|auto]      看这个成员网页上用的时区(笔记按哪天、时间怎么显示);
                                    给一个 IANA 时区(比如 Asia/Shanghai)就定下来,auto 是回到自动:
                                    自动 = 最近 30 天录得最多的那台手机的时区(两台手机时区不同时不跟着哪台刚传上来跳)
                                    只管网页上怎么显示、怎么分组;笔记和日摘要还是按每段录音自己的时区分日子写
    python -m aac_companion usage                               每个成员占多少盘、有多少条(只有数字,没有内容)
    python -m aac_companion mail set [--host H] [--port N] [--security starttls|ssl|none] [--user U] [--sender 地址] [--password-stdin]
                                    配发信账户(网页登录的邮件验证码用)。没给的会一项项问;发信口令只在终端里问(不显示),
                                    或者 --password-stdin 从标准输入读。存在 data/mail.sealed,只有主人能读
    python -m aac_companion mail show                           看发信账户(不显示口令)
    python -m aac_companion mail test <收件地址>                 发一封测试信
    python -m aac_companion mail clear                          去掉发信账户(邮件验证码这一项跟着没了)
    python -m aac_companion speech nodes add-local [--code-file 文件] [--name 名字] [--address http://127.0.0.1:端口]
                                    把本机的语音节点接到前门:读节点上 aac-speech enrol --local 写的码(15 分钟内),
                                    认领、核对是不是发码的那个节点,存进 data/speech-nodes.sealed,删掉码文件。不印钥匙
    python -m aac_companion speech nodes list | set <节点> [--enabled yes|no] [--address …] [--seal auto|off] | remove <节点> [--yes]
    python -m aac_companion speech status [--json]              节点在不在、引擎、前门转写了多少(只有数字)
    python -m aac_companion speech bench [<节点>] [--engine 引擎] [--seconds N] [--sample public|synthetic]
                                    让节点用公开样本或合成的声音量一次速度(用电池时量不了)

设备码要碰头点、STUN、邀请码,和直连服务读的是同一组环境变量(AAC_LINK_MAILBOX 等,见 python -m aac_companion.link help);
装成常驻服务的,用 bash link-service/install.sh admin devices add … 会自动读那里的 link.env。
**设备码就是钥匙**:不进日志、不上命令行、不截图发群。
"""
from __future__ import annotations

import os
import shutil
import stat
import sys
import time
from datetime import datetime

from pathlib import Path

from .archive import Archive, Archives, valid_tz
from .config import DATA_DIR, load
from .export import default_name, export_archive
from .household import LEGACY_LINK, LEGACY_TOKEN, Registry
from .mailer import Mailer, MailError, check_config
from .webauth import WebAuth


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
    if cmd == "export" and len(argv) >= 2:
        p = reg.find_person(_positional(argv[1:]))
        if p is None:
            print("没有这个成员(用名字,或者 people list 里的编号)", file=sys.stderr)
            return 2
        archives = Archives(DATA_DIR)
        if not archives.exists(p.id):
            print(f"「{p.name}」在这台电脑上没有归档,没有可导出的。", file=sys.stderr)
            return 2
        return _export(p, Path(_opt(argv, "--out") or default_name(p.name)))
    if cmd == "remove" and len(argv) >= 2:
        p = reg.find_person(_positional(argv[1:]))
        if p is None:
            print("没有这个成员(用名字,或者 people list 里的编号)", file=sys.stderr)
            return 2
        return _remove(reg, p, argv)
    if cmd == "web" and len(argv) >= 2:
        off = argv[-1] == "off"
        p = reg.find_person(_positional(argv[1:-1] if off else argv[1:]))
        if p is None:
            print("没有这个成员(用名字,或者 people list 里的编号)", file=sys.stderr)
            return 2
        web = WebAuth(DATA_DIR)
        if off:
            web.set_enabled(p.id, False)
            print(f"关掉了「{p.name}」的网页访问:所有浏览器马上登出,口令和抄写码都不收。要再打开,得 ta 本人在手机上开。")
            return 0
        st = web.status(p.id)
        print(f"「{p.name}」的网页访问:{'开着' if st['enabled'] else '关着'};口令{'已设' if st['password'] else '没设'},"
              f"抄写码还剩 {st['codesLeft']} 个,验证器{'已设' if st['totp'] else '没设'},邮箱{'已设' if st['email'] else '没设'},登录过的浏览器 {len(st['browsers'])} 个")
        return 0
    if cmd == "tz" and len(argv) >= 2:
        return _tz(reg, argv[1:])
    print(__doc__)
    return 2


def _tz(reg: Registry, args: list[str]) -> int:
    """people tz <成员> [<时区>|auto]:看、定、回到自动。成员名字可以有空格:整串是成员就是看,不然最后一个词是时区。"""
    p, zone = reg.find_person(" ".join(args)), None
    if p is None and len(args) >= 2:
        p, zone = reg.find_person(" ".join(args[:-1])), args[-1]
    if p is None:
        print("没有这个成员(用名字,或者 people list 里的编号)", file=sys.stderr)
        return 2
    if zone is not None and zone != "auto" and not valid_tz(zone):
        print(f"不认识的时区「{zone}」:要 IANA 的名字,比如 Asia/Shanghai、America/Los_Angeles、Europe/London;回到自动用 auto",
              file=sys.stderr)
        return 2
    if not Archives(DATA_DIR).exists(p.id):
        print(f"「{p.name}」在这台电脑上还没有归档,时区等有了记录再定。", file=sys.stderr)
        return 2
    a = Archive(DATA_DIR, p.id)
    try:
        if zone is not None:
            a.set_tz_setting(None if zone == "auto" else zone)
        tz, source = a.person_tz()
        pick = a.auto_tz_pick()
    finally:
        a.close()
    dev = reg.devices.get(pick[0] or "") if pick else None
    auto = (f"{pick[1]}(最近 30 天录得最多的那台:{dev.name if dev else (pick[0] or '?')[:8]})" if pick else "没有(还没有带时区的录音)")
    head = "定好了。" if zone not in (None, "auto") else ("回到自动了。" if zone == "auto" else "")
    if source == "set":
        print(f"{head}「{p.name}」的网页时区:{tz}(主人定的);自动的会是 {auto}。回到自动:people tz {p.name} auto")
    elif source == "auto":
        print(f"{head}「{p.name}」的网页时区:{tz}(自动:{auto})。要定一个:people tz {p.name} <时区>")
    else:
        print(f"{head}「{p.name}」的网页时区:{tz or '没有记录,用 Asia/Shanghai'}(最新一段录音的;自动的:{auto})")
    return 0


def _positional(args: list[str]) -> str:
    """成员名字(可以有空格),到第一个 -- 参数为止。"""
    out = []
    for a in args:
        if a.startswith("--"):
            break
        out.append(a)
    return " ".join(out)


def _export(p, out: Path) -> int:
    if out.exists():
        print(f"{out} 已经有了,不覆盖。换个 --out。", file=sys.stderr)
        return 2
    a = Archive(DATA_DIR, p.id)
    try:
        counts = export_archive(a, out, p.name, load().name)
    finally:
        a.close()
    print(f"导出了「{p.name}」的归档到 {out}(只有你能读):采集 {counts['captures']} 条、转写 {counts['segments']} 句、"
          f"音频 {counts['audio']} 段({counts['audioBytes'] / 1e6:.1f} MB)、笔记 {counts['notes']} 条、页面 {counts['pages']} 页。")
    print("这个文件**没有加密**:交给本人以后就删掉,别放进会同步到别处的目录。", file=sys.stderr)
    return 0


def _remove(reg: Registry, p, argv: list[str]) -> int:
    archives = Archives(DATA_DIR)
    has = archives.exists(p.id)
    interactive = sys.stdin.isatty()
    export_to, no_export, confirm = _opt(argv, "--export"), "--no-export" in argv, _opt(argv, "--confirm")
    n_dev = sum(1 for d in reg.devices.values() if d.person == p.id and d.active)
    if has:
        a = Archive(DATA_DIR, p.id)
        try:
            st = a.stats()
        finally:
            a.close()
        span = ""
        if st["firstMs"]:
            fmt = lambda ms: datetime.fromtimestamp(ms / 1000).strftime("%Y-%m-%d")
            span = f",{fmt(st['firstMs'])} 到 {fmt(st['lastMs'])}"
        print(f"「{p.name}」在这台电脑上的归档:采集 {st['captures']} 条、转写 {st['segments']} 句、笔记 {st['notes']} 条、"
              f"音频 {st['audio']} 段({st['audioBytes'] / 1e6:.1f} MB){span}。")
        print("去掉这个成员会**抹掉这份归档,不能撤销**。ta 手机上已经清理掉的老音频和老文字只在这里有,抹了就哪里都没有了。")
        if export_to is None and not no_export:
            if not interactive:
                print("不在终端里:要带 --export 文件.zip 或 --no-export。", file=sys.stderr)
                return 2
            ans = input(f"先导出给 ta 吗?回车 = 导出到 {default_name(p.name)},输入 n = 不导出:").strip()
            if ans.lower() not in ("n", "no", "不", "否"):
                export_to = ans or default_name(p.name)
        if export_to:
            rc = _export(p, Path(export_to))
            if rc != 0:
                print("导出没成功,什么都没删。", file=sys.stderr)
                return rc
    else:
        print(f"「{p.name}」在这台电脑上没有归档。")
    if confirm is None:
        if not interactive:
            print("不在终端里:要带 --confirm <成员名字>。", file=sys.stderr)
            return 2
        confirm = input(f"要去掉「{p.name}」(作废 {n_dev} 台设备{'、抹掉归档' if has else ''}),请输入 ta 的名字:").strip()
    if confirm != p.name:
        print("名字不对,什么都没做。", file=sys.stderr)
        return 2
    # 顺序:先作废设备(前门和直连马上不认),再抹归档,最后从名单里去掉 —— 抹到一半出错时成员还在名单上,可以再来一次
    n = 0
    for d in list(reg.devices.values()):
        if d.person == p.id and d.active:
            reg.revoke_device(d.id)
            n += 1
    if has or (DATA_DIR / "people" / p.id).exists():
        archives.erase(p.id)
    WebAuth(DATA_DIR).forget_person(p.id)      # 网页访问的凭据、浏览器、登录记录
    reg.remove_person(p.id)
    print(f"去掉了成员「{p.name}」:作废了 {n} 台设备{',归档已抹掉(先删的密钥)' if has else ''}。"
          f"正在跑的前门几秒内会关掉它手里的那份。")
    return 0


def usage(reg: Registry) -> int:
    archives = Archives(DATA_DIR)
    active = sum(1 for d in reg.devices.values() if d.active)
    print(f"成员 {len(reg.people)} 个,有效设备 {active} 台。")
    for p in reg.people.values():
        if not archives.exists(p.id):
            print(f"  {p.name}:没有归档")
            continue
        a = Archive(DATA_DIR, p.id)
        try:
            st, level, stub = a.stats(), a.settings().get("archive", "full"), a.stub_cleaned()
        finally:
            a.close()
        print(f"  {p.name}:占盘 {archives.disk_usage(p.id) / 1e6:.1f} MB;采集 {st['captures']} 条、转写 {st['segments']} 句、"
              f"音频 {st['audio']} 段、笔记 {st['notes']} 条、忘掉 {st['forgotten']} 段"
              f";占位字清掉 {(stub or {}).get('n', 0)} 句"
              f"{';只处理不留(不再收新的)' if level == 'processing' else ''}")
    return 0


CLAIM_WITHIN_S = 15 * 60          # 设备码发出去以后多久内要用上


def _device_code(reg: Registry, person, name: str):
    """给成员加一台设备,做出设备码。返回 (设备, 设备码);碰头点等设置不全时抛 ValueError。"""
    from .link import linkcode
    from .link.service import load_settings
    settings = load_settings(DATA_DIR)
    cfg = load()
    device, key = reg.add_device(person.id, name, claim_within_s=CLAIM_WITHIN_S)
    code = linkcode.make_device_code(settings.mailbox, key, settings.stun_public, settings.invite,
                                     settings.stun_own, cfg.instance_id, cfg.name)
    return device, code


def _ask(prompt: str, stdin, out) -> str:
    out.write(prompt)
    out.flush()
    line = stdin.readline()
    if not line:
        raise EOFError
    return line.strip()


def pick_person(reg: Registry, ref: str | None, stdin, out):
    """成员:给了就按名字找;只有一个就是 ta;好几个就列出来让人选,也可以新建一个。"""
    if ref:
        p = reg.find_person(ref)
        if p is None:
            raise ValueError(f"没有叫「{ref}」的成员(people list 看有哪些)")
        return p
    people = list(reg.people.values())
    if len(people) == 1:
        return people[0]
    if people:
        out.write("这部手机算在谁名下?\n")
        for i, p in enumerate(people, 1):
            out.write(f"  {i}. {p.name}\n")
        out.write("  n. 新成员\n")
        while True:
            got = _ask("选一个:", stdin, out).lower()
            if got.isdigit() and 1 <= int(got) <= len(people):
                return people[int(got) - 1]
            if got == "n":
                break
            out.write("输入上面的数字,或者 n\n")
    while True:
        name = _ask("新成员的名字:", stdin, out)
        if name:
            p = reg.add_person(name)
            out.write(f"加了成员「{p.name}」。\n")
            return p


def wait_claimed(reg: Registry, device_id: str, tick=None, sleep=time.sleep, step: float = 1.0) -> str:
    """等这台设备第一次连上来。返回 claimed(连上了)、expired(到时没人用)、revoked(在别处作废了)。
    tick(还剩几秒) 每一步调一次,用来更新倒计时。Ctrl-C 由调用的人接。"""
    while True:
        reg.refresh()
        d = reg.devices.get(device_id)
        if d is None or d.revoked is not None:
            return "revoked"
        if d.claim_by is None:
            return "claimed"
        left = d.claim_by - time.time()
        if left <= 0:
            return "expired"
        if tick:
            tick(left)
        sleep(step)


def pair(reg: Registry, argv: list[str], stdin=None, out=None) -> int:
    """aac pair:选成员、起名字、显示二维码、等手机连上来。要在终端里跑。"""
    from .link import qr
    stdin, out = stdin or sys.stdin, out or sys.stdout
    if not (stdin.isatty() and out.isatty()):
        print("pair 要在终端窗口里跑(它会显示二维码,等手机连上来)。不在终端里:devices add <成员> --print", file=sys.stderr)
        return 2
    ref = argv[0] if argv and not argv[0].startswith("--") else None
    try:
        person = pick_person(reg, ref, stdin, out)
        name = _opt(argv, "--name")
        if not name:
            default = f"{person.name}的手机"
            name = _ask(f"给这部手机起个名字(丢了手机时按它作废)[{default}]:", stdin, out) or default
    except EOFError:
        out.write("\n没加。\n")
        return 1
    if any(d.name == name and d.active for d in reg.devices.values()):
        out.write(f"「{name}」这个名字已经有一台在用的设备了,换一个(或者先 devices revoke 掉旧的)。\n")
        return 2
    cols, rows = shutil.get_terminal_size()
    try:
        device, code = _device_code(reg, person, name)
    except ValueError as exc:
        print(f"错误: {exc}\n(设备码要碰头点等设置;常驻服务的用 aac pair 或 bash link-service/install.sh admin pair)", file=sys.stderr)
        return 2
    need_cols, need_rows = qr.needed_size(code)
    if cols < need_cols or rows < need_rows + 4:
        reg.revoke_device(device.id)
        out.write(f"终端窗口太小:二维码要 {need_cols} 列 × {need_rows + 4} 行,现在是 {cols} × {rows}。"
                  f"把窗口拉大(或者字号调小)再运行一次。\n")
        return 3
    lines = qr.half_block_lines(code)
    out.write("\x1b[?1049h\x1b[H\x1b[2J")                 # 另一块屏幕:退出时二维码不留在终端历史里
    result = "cancelled"
    try:
        out.write(f"给「{person.name}」加手机「{name}」。在手机上:设置 →「我的电脑」→「扫码添加电脑」,扫下面的二维码。\n")
        out.write("它是钥匙,别让别人拍到。只能用一次。\n")
        out.write("\n".join(lines) + "\n")
        out.flush()

        def tick(left: float) -> None:
            m, s_ = divmod(int(left), 60)
            out.write(f"\r等手机连上来… 还剩 {m}:{s_:02d}(Ctrl-C 取消)  ")
            out.flush()
        try:
            result = wait_claimed(reg, device.id, tick)
        except KeyboardInterrupt:
            result = "cancelled"
    finally:
        out.write("\x1b[?1049l")
        out.flush()
    if result == "claimed":
        out.write(f"已连上:「{name}」,算在「{person.name}」名下。手机上接着按提示同意,就开始同步了。\n")
        return 0
    if result != "revoked":
        reg.revoke_device(device.id)
    out.write({"expired": f"{CLAIM_WITHIN_S // 60} 分钟里没有手机用这个码,它已经作废。要加就再运行一次。\n",
               "revoked": "这个码在别处被作废了。\n",
               "cancelled": "取消了,这个码已经作废。\n"}[result])
    return 1


def devices(reg: Registry, argv: list[str]) -> int:
    cmd = argv[0] if argv else "list"
    if cmd == "add" and len(argv) >= 2 and not argv[1].startswith("--"):
        person = reg.find_person(argv[1])
        if person is None:
            print("没有这个成员(用名字,或者 people list 里的编号)", file=sys.stderr)
            return 2
        name = _opt(argv, "--name") or f"{person.name}的手机"
        qr_png = _opt(argv, "--qr-png")
        from .link import qr
        try:
            device, code = _device_code(reg, person, name)
        except ValueError as exc:
            print(f"错误: {exc}\n(设备码要碰头点等设置;常驻服务的用 bash link-service/install.sh admin …)", file=sys.stderr)
            return 2
        cfg = load()
        print(f"给「{person.name}」加了设备「{device.name}」(编号 {device.id[:8]})。"
              f"用这个码的手机,记录交给这台电脑「{cfg.name}」,算在「{person.name}」名下;手机上会先显示这两个名字让人确认。"
              f"{CLAIM_WITHIN_S // 60} 分钟内要有手机用它连上来,不然作废。", file=sys.stderr)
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
            if d.revoked:
                state = f"作废于 {d.revoked[:10]}"
            elif d.unclaimed_expired:
                state = "没有手机用它连上来,码过期作废"
            elif owner is None:
                state = "成员已去掉"
            elif d.claim_by is not None:
                state = f"等手机用码连上来(还剩 {max(0, int((d.claim_by - time.time()) // 60))} 分钟)"
            else:
                state = "有效"
            kind = {LEGACY_LINK: "  旧式:整台电脑共用的直连密钥", LEGACY_TOKEN: "  旧式:PIN 配对的 token"}.get(d.kind, "")
            if d.kind == LEGACY_LINK and d.active:
                shared = True
            last = seen.get(d.id, "")[:16].replace("T", " ") or "没连过"
            print(f"{d.id[:8]}  {d.name}  归「{owner.name if owner else '?'}」  {state}  最后连上 {last}{kind}")
        web = WebAuth(DATA_DIR)
        for pid, owner in reg.people.items():
            for b in web.status(pid)["browsers"]:
                last = datetime.fromtimestamp(b["lastSeen"] / 1000).strftime("%Y-%m-%d %H:%M") if b.get("lastSeen") else "没用过"
                print(f"{b['id'][:8]}  {b['name']}  归「{owner.name}」  网页访问登录过的浏览器  最后用 {last}")
        if not reg.devices:
            print("还没有设备")
        if shared:
            print("\n注意:整台电脑共用的直连密钥还有效。丢了任何一部用它的手机,都要把它作废、给每台手机重新发设备码。")
        return 0
    if cmd == "revoke" and len(argv) >= 2:
        d = reg.find_device(" ".join(argv[1:]))
        if d is None:
            want = " ".join(argv[1:]).strip().lower()
            web = WebAuth(DATA_DIR)
            for pid, owner in reg.people.items():
                for b in web.status(pid)["browsers"]:
                    if len(want) >= 4 and b["id"].lower().startswith(want):
                        web.revoke_browser(pid, b["id"])
                        print(f"作废了「{owner.name}」的浏览器「{b['name']}」:它马上登出,再用要重新登录。")
                        return 0
            print("没有这台设备或浏览器(用名字,或者 devices list 里的编号)", file=sys.stderr)
            return 2
        reg.revoke_device(d.id)
        print(f"作废了「{d.name}」。前门马上不认它;直连服务几秒内断开它、不再替它等着。它手机上已有的数据管不到。")
        return 0
    print(__doc__)
    return 2


def mail(argv: list[str]) -> int:
    m = Mailer(DATA_DIR)
    cmd = argv[0] if argv else "show"
    if cmd == "show":
        d = m.describe()
        if d is None:
            print("还没配发信账户(网页登录没有邮件验证码这一项)。配:mail set")
        else:
            print(f"发信服务器 {d['host']}:{d['port']}({d['security']}),登录名 {d['user'] or '(不登录)'},发件人 {d['sender']}")
        return 0
    if cmd == "clear":
        m.clear()
        print("去掉了发信账户。设了邮箱的人,网页登录时不再有邮件验证码这一项(验证器 App 和抄写码照旧)。")
        return 0
    if cmd == "test" and len(argv) >= 2:
        try:
            m.send(argv[1], "AAC 测试信 / AAC test email",
                   "这是 AAC 电脑发的测试信,发信账户能用。\nThis is a test email from AAC; the sender account works.\n")
        except MailError as e:
            print(f"没发出去:{e}(connect = 连不上服务器,auth = 登录名或口令不对,tls = 加密握手失败,refused = 服务器不收)",
                  file=sys.stderr)
            return 1
        print("发出去了。到收件箱(或者垃圾邮件)里看一眼。")
        return 0
    if cmd == "set":
        tty = sys.stdin.isatty()

        def ask(flag: str, prompt: str, default: str = "") -> str:
            v = _opt(argv, flag)
            if v is not None:
                return v
            if not tty:
                return default
            got = input(f"{prompt}{f' [{default}]' if default else ''}:").strip()
            return got or default
        host = ask("--host", "发信服务器(比如 smtp.example.org)")
        security = ask("--security", "加密方式 starttls / ssl / none", "starttls").lower()
        port = ask("--port", "端口", {"ssl": "465", "starttls": "587", "none": "25"}.get(security, "587"))
        user = ask("--user", "登录名(多半是邮箱地址;不用登录就留空)")
        sender = ask("--sender", "发件人地址", user)
        if "--password-stdin" in argv:
            password = sys.stdin.readline().rstrip("\n")
        elif user and tty:
            import getpass
            password = getpass.getpass("发信口令(不显示;有的邮箱要用「应用专用密码」):")
        else:
            password = ""
        try:
            cfg = check_config({"host": host, "port": port, "security": security, "user": user, "password": password, "sender": sender})
        except (ValueError, KeyError) as e:
            print(f"错误: {e}", file=sys.stderr)
            return 2
        m.save(cfg)
        print(f"存好了(data/mail.sealed)。发一封试试:mail test <你的邮箱>")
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
    if argv[0] == "speech":                       # aac speech …:在 speech/cli.py(不用成员名单)
        from .speech.cli import main as speech_main
        return speech_main(argv[1:])
    reg = Registry(DATA_DIR, computer_name=load().name)
    try:
        if argv[0] == "people":
            return people(reg, argv[1:])
        if argv[0] == "devices":
            return devices(reg, argv[1:])
        if argv[0] == "pair":
            return pair(reg, argv[1:])
        if argv[0] == "usage":
            return usage(reg)
        if argv[0] == "mail":
            return mail(argv[1:])
    except ValueError as exc:
        print(f"错误: {exc}", file=sys.stderr)
        return 2
    print(__doc__)
    return 2
