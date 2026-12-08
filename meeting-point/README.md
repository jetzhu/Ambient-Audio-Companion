# 碰头点(meeting point)

手机和电脑做**直连**(见 [`companion/README.md`](../companion/README.md) 的"直连"一节)要用到一个两边都连得上的地方。
这个地方就是碰头点。它做两件事:

1. **信箱**:两边都在各自的路由器后面,谁也不能先找到谁,所以先在这里交换一句"怎么连到我"。连上以后,内容不再经过它。
2. **中继**:有的网络不让两边直接连(不让 UDP 通过,或者两边的路由器都打不穿)。这时手机和电脑之间的流量经碰头点转一道。
   内容是两头自己加密的,碰头点只搬密文。

它是一个很小的程序(`meetingpoint.py`,只依赖 aiohttp),跑在一台有公网 HTTPS 地址的机器上。

## 它做什么,不做什么

- 信箱只保管"信":手机放一封,电脑取走;电脑回一封,手机取走。每封最多留 60 秒,取走一次就没了。
- 信是用**配对密钥**密封的。碰头点没有密钥:打不开,也改不了。
- 信箱的名字是从配对密钥算出来的。每台电脑有自己的密钥,所以每一对"手机-电脑"有自己的信箱:
  别人的手机拿不到你的信箱名,连不到你的电脑上;碰头点也列不出有哪些信箱。
- 中继只把两条连接对接起来,原样搬运。两头先用配对密钥做一次密钥协商,之后每一条消息都加密、带校验。
  碰头点(或者路上的谁)改一个字节、插一条、重放一条,两头都会发现并断开。冒充电脑的一方没有配对密钥,握手就过不了。
- **没有账号,没有登录,不收邮箱。** 谁可以用,靠邀请码(见下)。
- 只在内存里,不写磁盘。日志里不记来访者的地址、信箱名和内容,只有每小时一行的计数(这一小时里有活动才写)。
  其中**中继的次数和字节数按邀请码的名字分开记**:碰头点的主人要知道谁在用带宽,才能把滥用的那个作废。

没有经过第三方安全审查的地方,见最后一节。

## 邀请码:谁可以用这个碰头点

服务带 `--invites <文件>` 运行时(`install.sh` 装的就是这样),信箱和中继的每个请求都要带一个有效的邀请码,
不带或者不对一律答 401。邀请码文件不存在、读不了时,谁都进不来(宁可关着)。

```bash
bash meeting-point/install.sh invite add 小王的电脑 --out ~/xiaowang.txt   # 发一个,写进文件(屏幕上不显示)
bash meeting-point/install.sh invite add 小王的电脑                        # 或者显示一次
bash meeting-point/install.sh invite list                                 # 有哪些:编号、日期、状态、名字
bash meeting-point/install.sh invite revoke 小王的电脑                     # 作废(用编号或名字)
```

- 邀请码是一串随机字,`aacinv1.` 开头。它**不是账号**:里面没有名字、邮箱,碰头点只存它的哈希和你起的名字。
  发出去以后碰头点自己也不知道原文,丢了只能作废重发。
- 一个邀请码给一个人(一台电脑)用。电脑端把它配在 `AAC_LINK_INVITE`(或 `data/link_invite.txt`)里,
  它会被打进直连码,手机扫一下直连码就带上了,不用另外填。
- 邀请码只管"能不能用这个碰头点"。**"哪部手机连哪台电脑"仍然只由配对密钥决定**:
  两个朋友用同一个碰头点,甚至拿到同一个邀请码,也连不到对方的电脑上。
- 发、作废都不用重启服务,一两秒内生效。作废时,用这个邀请码**正连着的中继会被马上断开**,正等着信的请求也马上结束。
- 把它当密码对待:拿到邀请码的人可以用你的带宽(有上限,见下),但读不到任何人的内容。

不带 `--invites` 运行(开发、自检时)则是:信箱对谁都开放,没有中继。

## 上限

| 项目 | 上限 |
| --- | --- |
| 每封信 | 16 KiB |
| 每个信箱里的信 | 4 封 |
| 同时有信的信箱 | 256 个(最坏情况约 16 MB 内存) |
| 信留多久 | 60 秒 |
| 一次最多等多久 | 30 秒 |
| 同时挂着等信的请求 | 128 个,每个来访地址最多 8 个 |
| 每个来访地址的请求次数 | 最多连发 60 次,之后每秒补 2 次;超了答 429 |
| 中继:同时对接着的"手机-电脑" | 16 对,每个邀请码最多 4 对 |
| 中继:等着手机的电脑端连接 | 64 条,每个信箱名 4 条,每个邀请码 8 条 |
| 中继:一条消息 | 64 KiB |
| 中继:一对连接两个方向合计 | 64 MiB,到了就断开(手机下次调用会重新连) |
| 中继:闲着不说话 | 120 秒后断开 |
| 中继:一个邀请码一天(UTC) | 1 GiB,到了当天不再对接 |

一台电脑平时每 25 秒来问一次信,另外挂着两条等手机的中继连接;手机连一次是两个请求。正常使用碰不到这些上限。
和模型的一问一答是几 KB 到几百 KB,一天 1 GiB 是几千到几十万次。

## 装成常驻服务(Linux,systemd,不需要 root)

```bash
bash meeting-point/install.sh install     # 装或更新,启用开机自启,并(重新)启动
bash meeting-point/install.sh invite add <名字> --out <文件>    # 至少给自己发一个,不然谁都用不了
bash meeting-point/install.sh status      # 在不在跑、开机会不会自己起来、本机能不能问到、有几个有效的邀请码
bash meeting-point/install.sh logs        # 最近的日志
bash meeting-point/install.sh restart | stop | uninstall
```

- 装到 `~/srv/aac-meeting-point/`(自己的虚拟环境),服务名 `aac-meeting-point.service`,只在 `127.0.0.1:8787` 上监听。
  换位置或端口:`AAC_MEETING_DEST=… AAC_MEETING_PORT=… bash meeting-point/install.sh install`。
- 邀请码文件是 `~/srv/aac-meeting-point/invites.json`(只有自己能读;里面是哈希和名字,没有邀请码原文)。重装不会动它。
- **服务跑的是装过去的那份拷贝。** 改了仓库里的 `meetingpoint.py`,要再跑一次 `install` 才生效。
- 开机不登录也要启动,这个用户要开 linger(只需一次):`loginctl enable-linger "$USER"`。`status` 会告诉你开没开。
- 进程挂了 systemd 会在几秒内拉起来。重启时还没被取走的信会丢、正连着的中继会断(手机那一次连不上,下一次调用会重新连)。

## 对外的 HTTPS

碰头点自己不做 HTTPS,前面要有反向代理。只需要放行三条路径。以 Caddy 为例(碰头点挂在 `/aac-mailbox` 下):

```
@aac_mailbox path /aac-mailbox/healthz /aac-mailbox/m/* /aac-mailbox/r/*
handle @aac_mailbox {
	uri strip_prefix /aac-mailbox
	request_body {
		max_size 32KB
	}
	reverse_proxy 127.0.0.1:8787
}
```

- `/m/*` 是信箱,`/r/*` 是中继(WebSocket;Caddy 的 `reverse_proxy` 自己会处理升级,不用另外配置)。
- 服务是带 `--behind-proxy` 启动的:限速用的来访地址取反向代理写的 `X-Forwarded-For` 的最后一段。
  **不要让别的东西绕过代理直接连到 8787 端口**(它只听 127.0.0.1,本来也连不到)。
- 电脑端的 `AAC_LINK_MAILBOX` 填对外的地址,比如 `https://example.org/aac-mailbox`。它会被打进直连码,手机不用另外填。
- 验证:`curl https://example.org/aac-mailbox/healthz` 应该答 `ok`;不带邀请码去取信应该答 401:
  `curl -o /dev/null -w '%{http_code}\n' https://example.org/aac-mailbox/m/0123456789abcdef0123456789abcdef`。

## 自检

```bash
companion/.venv/bin/python meeting-point/selftest.py      # 或 bash scripts/dev.sh companion-test
```

在本机回环上起一个真的碰头点,把上面每一条规则和上限走一遍(88 项),包括:等信的一方中途断开,信不能跟着丢;
邀请码作废以后**不靠别的请求来提醒**,正连着的中继、等着的连接、正等信的请求都在两三秒内结束,别人的不受影响;
日志里没有地址、信箱名、内容、邀请码。`companion/tests/link_test.py` 的整条链路测试用的也是这个真的碰头点。

## 没验证过的

- **中继的加密设计没有经过第三方审查。** 用的都是标准的零件(P-256 密钥交换、HKDF-SHA256、AES-256-GCM,
  两头各自的实现来自系统自带的密码库),但"怎么把它们拼起来"是这个项目自己定的(见 `companion/aac_companion/link/relay.py` 开头)。
  两头的实现互相对过固定的样本,也在真机上通过了;这不等于有人专门找过它的毛病。
- 真的重启一次机器(只验证了:服务已启用、linger 已开、进程被杀后自己起来)。

## HTTPS 的密钥交换

碰头点前面的反向代理(Caddy)负责 TLS。用 Go 1.24 以上编译的 Caddy 默认就接受抗量子混合密钥交换 X25519MLKEM768,
不需要配置;2026-12-08 在这台机器上(Caddy 2.11.9)实测过:客户端报了就用它,只报 X25519 的照常用 X25519。
App 从同一天的版本起会报(见 `app/.../crypto/HybridTls.kt`)。电脑端的直连服务用的是 Python 自带的 ssl(系统 OpenSSL),
多数系统上还不会报。这条 HTTPS 上经过的只有封好的信、已经端到端加密的中继流量,和邀请码。
- 很多人同时用。上限是按"几个朋友和家人"估的。
