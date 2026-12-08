# 碰头点(meeting point)

手机和电脑做**直连**(见 [`companion/README.md`](../companion/README.md) 的"直连"一节)之前,要先交换一句"怎么连到我"。
两边都在各自的路由器后面,谁也不能先找到谁,所以需要一个两边都连得上的地方放这句话。这个地方就是碰头点。

它是一个很小的程序(`meetingpoint.py`,只依赖 aiohttp),跑在一台有公网 HTTPS 地址的机器上。

## 它做什么,不做什么

- 只保管"信":手机放一封,电脑取走;电脑回一封,手机取走。每封最多留 60 秒,取走一次就没了。
- 信是用**配对密钥**密封的。碰头点没有密钥:打不开,也改不了。
- 信箱的名字是从配对密钥算出来的。每台电脑有自己的密钥,所以每一对"手机-电脑"有自己的信箱:
  别人的手机拿不到你的信箱名,连不到你的电脑上;碰头点也列不出有哪些信箱。
- **没有账号,没有登录。** 一个碰头点可以同时给很多对手机和电脑用,互相看不见。
- 连上以后,手机和电脑之间的内容**不经过**碰头点。
- 只在内存里,不写磁盘。日志里不记来访者的地址、信箱名和信的内容,只有每小时一行的计数(这一小时里有活动才写)。
- 还**没有中继**(一边的网络不让 UDP 通过时,经碰头点转发加密流量的那条路)。那是下一步。
- 还**没有"谁可以用"的控制**:知道碰头点地址的人都能往里放信。他们读不到也伪造不了别人的信,
  最多是占地方,所以每一项都有上限(见下)。要只给受邀的人用,需要再加邀请码,还没做。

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

一台电脑平时每 25 秒来问一次,手机连一次是两个请求,正常使用碰不到这些上限。
陌生人最多能把信箱占满 60 秒(这时别人放信会得到 503,手机那边就是这一次直连没连上,换下一条路)。

## 装成常驻服务(Linux,systemd,不需要 root)

```bash
bash meeting-point/install.sh install     # 装或更新,启用开机自启,并(重新)启动
bash meeting-point/install.sh status      # 在不在跑、开机会不会自己起来、本机能不能问到
bash meeting-point/install.sh logs        # 最近的日志
bash meeting-point/install.sh restart | stop | uninstall
```

- 装到 `~/srv/aac-meeting-point/`(自己的虚拟环境),服务名 `aac-meeting-point.service`,只在 `127.0.0.1:8787` 上监听。
  换位置或端口:`AAC_MEETING_DEST=… AAC_MEETING_PORT=… bash meeting-point/install.sh install`。
- **服务跑的是装过去的那份拷贝。** 改了仓库里的 `meetingpoint.py`,要再跑一次 `install` 才生效。
- 开机不登录也要启动,这个用户要开 linger(只需一次):`loginctl enable-linger "$USER"`。`status` 会告诉你开没开。
- 进程挂了 systemd 会在几秒内拉起来。重启时还没被取走的信会丢(手机那一次连不上,过 10 秒再试就好)。

## 对外的 HTTPS

碰头点自己不做 HTTPS,前面要有反向代理。只需要放行两条路径。以 Caddy 为例(碰头点挂在 `/aac-mailbox` 下):

```
@aac_mailbox path /aac-mailbox/healthz /aac-mailbox/m/*
handle @aac_mailbox {
	uri strip_prefix /aac-mailbox
	request_body {
		max_size 32KB
	}
	reverse_proxy 127.0.0.1:8787
}
```

- 服务是带 `--behind-proxy` 启动的:限速用的来访地址取反向代理写的 `X-Forwarded-For` 的最后一段。
  **不要让别的东西绕过代理直接连到 8787 端口**(它只听 127.0.0.1,本来也连不到)。
- 电脑端的 `AAC_LINK_MAILBOX` 填对外的地址,比如 `https://example.org/aac-mailbox`。它会被打进直连码,手机不用另外填。
- 验证:`curl https://example.org/aac-mailbox/healthz` 应该答 `ok`。

## 自检

```bash
companion/.venv/bin/python meeting-point/selftest.py      # 或 bash scripts/dev.sh companion-test
```

在本机回环上起一个真的碰头点,把上面每一条规则和上限走一遍(37 项),包括"等信的一方中途断开,信不能跟着丢"
和"日志里没有地址、信箱名、内容"。`companion/tests/link_test.py` 的整条链路测试用的也是这个真的碰头点。

## 没验证过的

- 真的重启一次机器(只验证了:服务已启用、linger 已开、进程被杀后自己起来)。
- 很多人同时用。上限是按"几个朋友和家人"估的。
