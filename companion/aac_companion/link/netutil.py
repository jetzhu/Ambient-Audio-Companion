"""直连服务用到的网络小工具:碰头点的客户端、这台电脑的公网地址、对 aioice 的两处调整。

日志里不写地址:只写候选地址的种类和个数。
"""
from __future__ import annotations

import asyncio
import ipaddress
import logging
import socket

import aiohttp

log = logging.getLogger("aac.link.net")


class MailboxClient:
    """碰头点("信箱"):往一个信箱名下放一封封好的信,或者去取一封(可以让它等一会儿)。"""

    def __init__(self, base_url: str, session: aiohttp.ClientSession, invite: str | None = None):
        self.base = base_url.rstrip("/")
        self.http = session
        self.headers = {"Authorization": f"Bearer {invite}"} if invite else {}   # 碰头点的邀请码

    async def post(self, topic: str, blob: bytes) -> None:
        async with self.http.post(f"{self.base}/m/{topic}", data=blob, headers=self.headers,
                                  timeout=aiohttp.ClientTimeout(total=10)) as r:
            if r.status != 204:
                raise MailboxRefused(r.status)

    async def get(self, topic: str, wait: float) -> bytes | None:
        timeout = aiohttp.ClientTimeout(total=wait + 10)
        async with self.http.get(f"{self.base}/m/{topic}", params={"wait": str(int(wait))}, headers=self.headers,
                                 timeout=timeout) as r:
            if r.status == 200:
                return await r.read()
            if r.status == 204:
                return None
            raise MailboxRefused(r.status)


class MailboxRefused(RuntimeError):
    """碰头点答了一个表示"不行"的状态码。401 = 没有邀请码,或者邀请码无效 / 被作废了。"""

    def __init__(self, status: int):
        super().__init__(f"碰头点不收({status})")
        self.status = status


# ---------------------------------------------------------------- 对 aioice 的调整
#
# aioice 收集候选地址时,从**每一个**本机地址去问 STUN,并且等所有的都有结果,最多固定等 5 秒。
# 只要有一个本机地址问不到(比如 Tailscale 网卡的 100.x 地址),每一次应答都要晚 5 秒 —— 手机等不了那么久。
# aioice 没有公开的开关,所以这里改它的两处内部:本机地址的列表,和那个等待时限的默认值。
# 改的是内部,所以 requirements.txt 里把 aiortc / aioice 的版本钉死了;升级时要重新验证这里。

def tune_gathering(skip_networks: list[str], timeout: float | None) -> None:
    """
    skip_networks: 不用哪些网段的本机地址(CIDR,如 "100.64.0.0/10");timeout: 等 STUN 应答最多几秒。
    """
    import aioice.ice as ice

    if not hasattr(ice, "get_host_addresses") or not hasattr(ice.Connection, "get_component_candidates"):
        raise RuntimeError("aioice 的内部变了(get_host_addresses / get_component_candidates),直连服务需要重新适配")
    nets = [ipaddress.ip_network(n.strip()) for n in skip_networks if n.strip()]
    if nets:
        original_hosts = ice.get_host_addresses

        def get_host_addresses(use_ipv4: bool, use_ipv6: bool) -> list[str]:
            def skipped(addr: str) -> bool:
                try:
                    a = ipaddress.ip_address(addr.split("%")[0])
                except ValueError:
                    return False
                return any(a.version == n.version and a in n for n in nets)

            return [a for a in original_hosts(use_ipv4, use_ipv6) if not skipped(a)]

        ice.get_host_addresses = get_host_addresses
    if timeout is not None:
        original = ice.Connection.get_component_candidates

        async def get_component_candidates(self, component, addresses, timeout=timeout):
            return await original(self, component, addresses, timeout)

        ice.Connection.get_component_candidates = get_component_candidates


def pin_link_port(loop: asyncio.AbstractEventLoop, address: str, port: int) -> None:
    """让 `address` 上的 ICE 套接字用 UDP `port`:路由器转发到这台电脑的那个端口。

    aioice 总是绑定 0 号端口(系统随便给一个),没有设置项;这里包住事件循环的 create_datagram_endpoint:
    要绑 (address, 0) 时先试 (address, port)。那个端口被占着(上一次连接还没放)就退回系统给的端口。
    """
    create = loop.create_datagram_endpoint

    async def create_pinned(protocol_factory, local_addr=None, **kwargs):
        if local_addr is not None and tuple(local_addr) == (address, 0):
            try:
                return await create(protocol_factory, local_addr=(address, port), **kwargs)
            except OSError as exc:
                log.info("转发的端口 %d 被占着(%s),这一次连接用系统给的端口", port, exc.strerror)
        return await create(protocol_factory, local_addr=local_addr, **kwargs)

    loop.create_datagram_endpoint = create_pinned


# ---------------------------------------------------------------- 这台电脑的公网地址
#
# 家里的电脑常常没法从 STUN 得知自己的公网地址:
#   - STUN 服务器和它在**同一个路由器后面**(自己架的 STUN)时,得到的是内网地址:请求根本没出路由器;
#   - 路由器把一个端口**转发**给这台电脑时,更没有什么可"发现"的。
# 这两种情况下公网地址可以从别处知道:就是那个公网域名解析出来的地址。下面把它作为一条普通的候选地址加进应答里。

def is_public_ipv4(ip: str) -> bool:
    try:
        a = ipaddress.ip_address(ip)
    except ValueError:
        return False
    return a.version == 4 and a.is_global


def stun_host(stun_urls: list[str]) -> str | None:
    """第一个 STUN 服务器的主机名('stun:host:port' 里的 host)。"""
    for url in stun_urls:
        rest = url.split(":", 1)[1] if ":" in url else ""
        host = rest.rsplit(":", 1)[0] if ":" in rest else rest
        if host:
            return host
    return None


async def resolve_ipv4(name: str) -> str | None:
    """`name` 解析出来的公网 IPv4;解析不出公网地址返回 None。"""
    try:
        infos = await asyncio.get_running_loop().getaddrinfo(name, None, family=socket.AF_INET, type=socket.SOCK_DGRAM)
    except OSError:
        return None
    for info in infos:
        if is_public_ipv4(info[4][0]):
            return info[4][0]
    return None


def lan_address() -> str | None:
    """这台电脑通往互联网用的那个本机 IPv4(路由器看到的那个)。

    对 UDP 套接字 connect() 只是选路,不发包(192.0.2.1 是文档专用地址)。
    """
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.0.2.1", 9))
        return s.getsockname()[0]
    except OSError:
        return None
    finally:
        s.close()


def _parse_candidate(line: str) -> dict | None:
    """'a=candidate:<foundation> <component> <transport> <priority> <ip> <port> typ <type> [raddr X rport Y]'"""
    if not line.startswith("a=candidate:"):
        return None
    parts = line[len("a=candidate:"):].split()
    if len(parts) < 8 or parts[6] != "typ":
        return None
    c = {"component": parts[1], "transport": parts[2].lower(), "ip": parts[4], "port": int(parts[5]), "type": parts[7],
         "raddr": None, "rport": None}
    if "raddr" in parts and "rport" in parts:
        c["raddr"] = parts[parts.index("raddr") + 1]
        c["rport"] = int(parts[parts.index("rport") + 1])
    return c


def stun_reported_private(sdp: str) -> bool:
    """STUN 的应答里是不是有内网地址:有,说明那个 STUN 服务器和我们在同一个路由器后面。"""
    return any(c and c["type"] == "srflx" and not is_public_ipv4(c["ip"]) for c in map(_parse_candidate, sdp.splitlines()))


def public_ip_from_stun(sdp: str) -> str | None:
    """外面的 STUN 服务器报回来的公网地址(如果有)。"""
    for c in map(_parse_candidate, sdp.splitlines()):
        if c and c["type"] == "srflx" and is_public_ipv4(c["ip"]):
            return c["ip"]
    return None


def advertise_public_address(sdp: str, lan_ip: str, public_ip: str, link_port: int | None = None) -> tuple[str, dict]:
    """把 `public_ip` 加进 SDP 的候选地址里,并去掉没用的内网 STUN 应答。

    对 `lan_ip` 上的每一个 UDP 本机候选,加一条公网候选 `public_ip:<同一个端口>`:
      - 端口就是 `link_port`(路由器转发的那个):这个地址是确定的;
      - 否则,而且没有外面的 STUN 量过这个套接字:端口是**猜**的,只在"出去时不改端口号"的路由器上成立。
    内网地址的 STUN 候选去掉:对面用不上。
    返回新的 SDP 和 {"added": [(端口, "forwarded"|"guessed")], "dropped": n}。
    """
    from aioice.candidate import candidate_foundation, candidate_priority

    lines = sdp.split("\r\n")
    parsed = [_parse_candidate(line) for line in lines]
    measured = {(c["raddr"], c["rport"]) for c in parsed if c and c["type"] == "srflx" and is_public_ipv4(c["ip"])}
    present = {(c["ip"], c["port"]) for c in parsed if c}
    out: list[str] = []
    summary: dict = {"added": [], "dropped": 0}
    for line, c in zip(lines, parsed):
        if c and c["type"] == "srflx" and not is_public_ipv4(c["ip"]):
            summary["dropped"] += 1
            continue
        out.append(line)
        if not c or c["type"] != "host" or c["transport"] != "udp" or c["ip"] != lan_ip:
            continue
        forwarded = link_port is not None and c["port"] == link_port
        if (public_ip, c["port"]) in present or (not forwarded and (lan_ip, c["port"]) in measured):
            continue
        component = int(c["component"])
        out.append("a=candidate:%s %d udp %d %s %d typ srflx raddr %s rport %d" % (
            candidate_foundation("srflx", "udp", lan_ip), component, candidate_priority(component, "srflx"),
            public_ip, c["port"], lan_ip, c["port"]))
        present.add((public_ip, c["port"]))
        summary["added"].append((c["port"], "forwarded" if forwarded else "guessed"))
    return "\r\n".join(out), summary


def candidate_summary(sdp: str) -> str:
    """SDP 里各种候选地址有几个,如 'host=2 srflx=1';只数种类,不带地址。"""
    counts: dict[str, int] = {}
    for c in map(_parse_candidate, sdp.splitlines()):
        if c:
            counts[c["type"]] = counts.get(c["type"], 0) + 1
    return " ".join(f"{k}={v}" for k, v in sorted(counts.items())) or "没有"


def selected_pair_label(pc) -> str:
    """
    实际走通的那一对候选地址的种类,如 'host <-> srflx (udp, 首次探测到应答 3.2 ms)';不带地址。
    那个时间是从第一个探测包发出到收到应答:打洞时头一个包常常被对方的路由器丢掉,要等重发,
    所以它会比真正的往返时间多出一个重发间隔(约 500 ms),不能当成线路延迟。
    """
    try:
        # aiortc 的 getStats() 不含数据通道连接的 ICE 统计,直接读 aioice 的
        for st in pc.sctp.transport.transport._connection.get_statistics():
            if st.selected:
                rtt = st.current_round_trip_time
                rtt_text = "" if rtt is None else f", 首次探测到应答 {rtt * 1000:.1f} ms"
                return f"{st.local_candidate.type} <-> {st.remote_candidate.type} ({st.local_candidate.transport}{rtt_text})"
    except Exception:
        pass
    return "?"


def key_exchange(pc) -> tuple[str, bool]:
    """
    这条连接的 DTLS 握手协商出了什么:(给日志看的文字, 是不是抗量子混合)。
    例:("DTLSv1.3 X25519MLKEM768", True);读不到时是 ("?", False)。

    为什么要看:混合密钥交换(X25519 + ML-KEM-768)要两头都支持才会用上,任何一头的库换了版本都可能悄悄
    退回经典的 X25519。连接照样能用、内容照样加密,只是挡不住"先把流量录下来,等以后有了量子计算机再解"。
    电脑这头需要 OpenSSL 4.1 以上(DTLS 1.3 是 4.1 才有的,混合密钥交换只在 1.3 里),手机那头是 App 里打开的开关。
    读的是 aiortc 的内部对象(版本钉死在 requirements.txt)。
    """
    try:
        ssl = pc.sctp.transport._ssl
        version = ssl.get_protocol_version_name()
        group = ssl.get_group_name() if hasattr(ssl, "get_group_name") else None
    except Exception:
        return "?", False
    if not group:
        return f"{version} ?", False
    return f"{version} {group}", "MLKEM" in group.upper()


def dtls_library() -> tuple[str, bool]:
    """这台电脑上 DTLS 用的 OpenSSL:(版本文字, 能不能做抗量子混合密钥交换)。要 4.1 以上,原因见 key_exchange()。"""
    try:
        from OpenSSL import SSL
        text = SSL.SSLeay_version(SSL.SSLEAY_VERSION).decode("ascii", "replace")
        return " ".join(text.split()[:2]), SSL.OPENSSL_VERSION_NUMBER >= 0x40100000
    except Exception:
        return "?", False
