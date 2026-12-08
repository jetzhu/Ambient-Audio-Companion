# AAC PC Companion(近端服务器)

> **状态(2026-12-07)**:转写 daemon 已实现并可用(slice 1–4,见文末)。设计见 [`../docs/tiered-architecture.md`](../docs/tiered-architecture.md)(ADR-013 / ADR-018)。
>
> **它现在什么都不存。** companion 是一个无状态的转写端点:收一段音频,回一段文字,音频和文字都不落盘。
> `data/` 里只有它自己的实例 ID、TLS 证书和私钥、配对信息(token、设备名、配对时间)。
> [`../docs/requirements.md`](../docs/requirements.md) 第 5 节描述的归档、索引和手机 ↔ PC 同步**还没做**。

跑在用户**个人电脑**上的近端服务,承接手机外包来的重活:高质量 STT 重转、翻译、文本分析、
RAG / LLM-Wiki 构建、本地 LLM 问答。完全由用户控制 → 隐私;无功耗限制 + 可跑大模型 → 准确;
不花 token → 省钱。(以上是设计目标;**目前只实现了 STT 转写**,引擎只有 `stub` 和 `faster-whisper`。)

## 技术选型(已定)
- **语言**:Python(ML/STT/LLM 生态最全,起步快)。
- **发现/连接**:LAN 上 mDNS 发现 + HTTPS / 局域网直连;手机**配对一次**。
- **首版 = 最小同步 POC**:手机推加密音频切片 → companion 转写 → 回写转写段。
- **后期**:异地用自己的 PC。2026-12-07 定为经 Tailscale 到达(`docs/requirements.md` STO-5),未实现。

## 触发时机(手机侧,用户可控)
手机什么时候把音频送来重转,由手机设置里的「高质量重转 · 触发时机」决定,三选一:
**尽快**(联网即跑)/ **Wi-Fi + 充电** / **手动**(只在点「立即重转」时跑)。
早期"仅 Wi-Fi + 充电"的硬编码已在 slice 3d-ii 去掉。

## 协议
与手机端共享的同步契约见 [`../protocol/sync-protocol.md`](../protocol/sync-protocol.md)(语言中立,两端照同一份实现)。
**设计要点**:companion 转写端点刻意镜像手机端 `CloudSttProvider` 接口 → 手机端只需加一个
`PcCompanionSttProvider`,复用整条 `CloudSttRouter` / 离线重转管线。companion = 局域网里的云端 STT provider。

## 运行(slice 1 已可跑)

Windows:

```bash
cd companion
python -m venv .venv
.venv\Scripts\activate
pip install -r requirements.txt     # faster-whisper 较重;只想联调协议可先只装 fastapi uvicorn[standard] zeroconf cryptography
python -m aac_companion
```

Linux / macOS:

```bash
cd companion
python3 -m venv .venv               # 或:uv venv
source .venv/bin/activate
pip install -r requirements.txt     # 用 uv 时:uv pip install -r requirements.txt
python -m aac_companion
```

启动后日志会打印**实例 ID**(前 6 位供手机核对)+ **配对 PIN**(手机配对时输入)。

> ⚠️ **防火墙(Windows)**:首次运行后,若手机搜到/配对成功却**转写连不上**(连接 8s 超时),是 Windows 防火墙挡了入站端口。
> 管理员 PowerShell 放行一次即可(Windows 安装包应在装机时自动执行):
> ```powershell
> New-NetFirewallRule -DisplayName "AAC companion" -Direction Inbound -LocalPort 8765 -Protocol TCP -Action Allow
> ```

环境变量(均可选):

| 变量 | 默认 | 说明 |
|---|---|---|
| `AAC_COMPANION_PORT` | `8765` | 监听端口 |
| `AAC_COMPANION_NAME` | 主机名 | 配对界面显示的友好名 |
| `AAC_COMPANION_ENGINE` | `stub` | `stub`(无模型占位,联调用)/ `faster-whisper`(真转写) |
| `AAC_COMPANION_MODEL` | `base` | faster-whisper 模型尺寸(tiny/base/small/medium/large-v3) |
| `AAC_COMPANION_PIN` | 随机 | 固定配对 PIN(否则每次启动随机) |

### 端点(详见协议文档)
`GET /health` · `POST /v1/pair` · `POST /v1/transcribe` · `POST /v1/transcribe-translate`

### 冒烟测试
进程内跑完整 HTTP 链路(无需真端口/模型):
```bash
.venv\Scripts\python -m tests.smoke_test     # Windows
.venv/bin/python -m tests.smoke_test         # Linux / macOS
```
Linux 上也可以在仓库根目录跑 `bash scripts/dev.sh companion-test`。

## 直连:手机不靠 Tailscale 连到这台电脑上的模型(2026-12-08 新增)

`aac_companion/link/` 是一个**独立的进程**,和上面的转写 daemon 互不相干。它让手机 App 在外面也能用这台电脑上的
模型服务(Ollama 等),不需要 Tailscale,也不需要在路由器上开端口。有两条路,手机自己挑:

1. **打洞**(先试):手机和这台电脑各自在路由器上"打洞",直接连上。内容点对点,不经过任何第三方。
2. **中继**(打洞不通时):有的网络不让 UDP 通过,或者两边的路由器都打不穿。这时两边各自往外连到碰头点,流量经它转一道。
   内容是两头自己加密的(每次连接临时协商密钥),碰头点只搬密文,看不到也改不了。要有碰头点的邀请码才有这条路。

需要的东西:
- **碰头点**:两边都连得上的一个 HTTPS 地址。打洞时只用来交换"怎么连到我"的信息(用配对密钥封好,碰头点看不懂也改不了),
  连上之后不再经过它;走中继时流量从它那里过。程序在仓库的 [`meeting-point/`](../meeting-point/README.md),
  要跑在一台有公网 HTTPS 地址的机器上(那里有安装成常驻服务的脚本)。
  一个碰头点可以给很多对手机和电脑用:每台电脑有自己的配对密钥,信箱名从密钥算出来,互相看不见、也连不错。
- **邀请码**:碰头点的主人发的一串字(`aacinv1.` 开头),表示"这台电脑可以用这个碰头点"。**没有账号、不用邮箱。**
  自己架的碰头点自己给自己发一个(`bash meeting-point/install.sh invite add <名字> --out <文件>`)。
- **STUN 服务器**:各自问一句"我的公网地址是什么"。
- **直连码**:上面这些加上配对密钥,打包成的一串字。手机 App 的 设置 → 自己的模型 →「直连码」,**扫二维码**填进去,或者整段复制。

```bash
cd companion
export AAC_LINK_MAILBOX=https://example.org/aac-mailbox     # 碰头点(必填)
export AAC_LINK_STUN=stun:example.org:3478                  # STUN,逗号分隔
export AAC_LINK_UPSTREAM=http://127.0.0.1:11434             # 请求转给谁(默认就是这个,Ollama 的地址)
# 邀请码:写在 data/link_invite.txt 里(一行,只有自己能读),或者放在环境变量 AAC_LINK_INVITE 里
.venv/bin/python -m aac_companion.link run                  # 启动(前台)
.venv/bin/python -m aac_companion.link code --qr            # 把直连码显示成二维码,手机上点「扫码填入直连码」
.venv/bin/python -m aac_companion.link code --qr-png f.png  # …或者存成图片(扫完就删)
.venv/bin/python -m aac_companion.link code                 # …或者写到 data/link-code.txt(不显示),自己复制过去
.venv/bin/python -m aac_companion.link code --print         # …或者直接显示那一串字
.venv/bin/python -m aac_companion.link new-secret           # 换配对密钥(原来的直连码全部作废)
```

其它环境变量见 `aac_companion/link/__main__.py`(路由器做了端口转发时填 `AAC_LINK_PORT`,有公网域名时填 `AAC_LINK_PUBLIC_NAME`)。

二维码:
- 里面就是直连码那一串字,所以**它同样是钥匙**。`--qr` 在"另一块屏幕"上显示(和 `less` 一样),按回车后原样退回去,
  二维码不留在终端的滚动历史里。别让别人拍到;存成图片的话扫完就删。
- 终端窗口要够大(带邀请码的直连码大约要 65 列 × 36 行);不够大时它会直接告诉你要多大,不会画半个码。
- 固定画成白底黑字,深色主题的终端里也一样能扫。
- 手机上识别是在本机做的(ZXing),不联网,画面不保存。App 因此多了一个**相机权限**,只在点「扫码」时申请和使用。
- 换了邀请码、换了配对密钥、换了碰头点地址,直连码都会变,手机上要重新扫一次。

要知道的:
- **直连码就是钥匙**:拿到它的人能以手机的身份连到这台电脑,用上面配的那个模型服务。配对密钥在 `data/link_secret.txt`(只有自己能读)。
- **邀请码管的是"能不能用这个碰头点",配对密钥管的是"连到哪台电脑"。** 朋友用你的碰头点,拿的是他自己的邀请码、
  他自己电脑的配对密钥;他的手机连不到你的电脑上,你也看不到他的内容。作废他的邀请码,他正连着的中继会马上断。
- **它不是开放代理**:只把请求转给 `AAC_LINK_UPSTREAM` 这一个地址,只转 `/v1/` 下面的路径,只允许 GET / POST。
  打洞和中继两条路进来的请求走的是同一套检查。
- 日志里只有路径、大小、耗时和候选地址的种类,没有内容、没有地址、没有密钥、没有邀请码。
- 手机怎么挑路:先打洞(最多等 6 秒);不通再走中继(最多 5 秒)。一次打洞不通之后,5 分钟内同一个 App 进程直接走中继,
  不再每次白等。连上的通道闲 60 秒关掉,下次调用重新连。
  一个提前量:配了 STUN、而 STUN 没有应答时,手机不等打洞超时就改走中继(这种网络多半不让 UDP 通过)。
  极少数情况下(STUN 服务器自己坏了,而电脑这边做了端口转发)这会让本来打得通的洞没去打,流量走了中继;功能不受影响,只是多绕了一道。
- 中继占的是碰头点那台机器的带宽,所以有上限(见 `meeting-point/README.md`):一对连接 64 MiB、一个邀请码一天 1 GiB 等。
  电脑端平时在碰头点上挂着两条等手机的连接。
- **密钥交换(抗量子混合,2026-12-08 起)。** 打洞直连的 DTLS 握手用 X25519MLKEM768:经典的 X25519 加上抗量子的 ML-KEM-768,
  两个都被破了才算破。防的是"先把流量录下来,以后有了量子计算机再解开"。它要两头都支持才会用上:
  - 电脑这头要 OpenSSL 4.1 以上(DTLS 1.3 是 4.1 才有的,混合密钥交换只在 1.3 里)。用的是 `cryptography` 自带的那份,
    所以 `requirements.txt` 里要求 `cryptography>=51.0.1`。启动时日志会说这台电脑支不支持。
  - 手机那头是 App 里打开的一个开关(`DirectLink.kt`),2026-12-08 之后的版本才有。
  - 每条连接的日志里都有协商结果:`密钥交换 DTLSv1.3 X25519MLKEM768(抗量子混合)`。协商出来是经典的(旧版 App、旧的 OpenSSL)
    连接照常能用,日志里会警告一次并说明是哪一头的原因。
  - 中继那条路不走 DTLS:它的会话密钥里混着配对密钥,只要直连码没泄露,单破密钥交换没有用,所以没有改。
  - OpenSSL 的 DTLS 1.3 是 2026 年 10 月才发布的新代码;打洞这条路要是因此出问题,手机会在 6 秒后改走中继。
- 依赖 `aiortc`(版本钉死了:`link/netutil.py` 改了它的两处内部,升级前要重跑测试)和 `segno`(画二维码)。只跑转写 daemon 可以不装。
  `key_exchange()` 也读了 aiortc 的内部对象,升级 aiortc / pyOpenSSL / cryptography 之后都要重跑测试(测试里有一项就是看协商结果)。
- 测试:`.venv/bin/python -m tests.link_test`(84 项:封信、中继的密钥协商和样本、二维码的点阵样本、数据通道协商出的是不是混合密钥交换,
  以及本机回环上真的建一条数据通道、真的走一遍中继,用的是仓库里真的碰头点)。
- 真机验证(2026-12-08):
  - 打洞:Samsung 手机在 5G 移动网络上、锁屏状态,连家里这台电脑 16 次成功 16 次(9 次有端口转发,7 次纯打洞),建立直连 1.1 到 1.7 秒。
  - 中继:同一部手机在 5G 上强制走中继,0.5 秒接通,之后每次调用约 0.1 秒(打洞那条路约 0.05 秒)。
    模拟器里把 UDP 全部挡掉:第一次调用 4.9 秒(其中约 4.6 秒是发现 UDP 不通),之后直接走中继,0.9 秒内接通。
    经公网的中继来回各 2 MB 的请求和应答,内容完整。
  - 作废邀请码:正连着的中继一秒内被断开,电脑端和手机各自说明原因("邀请码无效或已被作废")。
  - 二维码:模拟器的摄像头对着电脑端画的码,扫到并填进了设置。**还没有拿真手机对着真屏幕扫过。**
  - 第二部手机(Pixel 4,Android 13,LTE):打洞 1.4 到 1.9 秒建立,中继 0.4 到 0.6 秒接通;
    打开混合密钥交换之后,电脑端日志是 `DTLSv1.3 X25519MLKEM768`,建立时间没有变化。
- 同一个配对密钥可以同时起不止一个直连服务(比如忘了关旧的):哪个先取到信就由哪个应答,手机那边没有区别。
- 没有审过的地方:封信用的那套密码学设计(`link/sealing.py`)和中继的密钥协商(`link/relay.py`)都是这个项目自己拼的,
  还没有请懂行的人看过。

## 状态(slice 进度)— **全部完成**(详见 docs/tiered-architecture.md §5 / ADR-018)
- **slice 1 ✅**:协议 v1 + daemon(mDNS 广播 + 一次性配对 + stub/faster-whisper 引擎)。
- **slice 2 ✅**:手机端 `PcCompanionSttProvider`(镜像 `CloudSttProvider`)+ mDNS 发现 + 配对 UI。
- **slice 3 ✅**:实例 ID 绑定 + 按 id 校验/重解析(IP 漂移自愈)+ `OfflineSttModel.PC_ONLY` + PIN 加固(配对窗口/锁定)+ 重转触发时机(尽快/Wi-Fi+充电/手动)+ 立即重转。
- **slice 4 ✅**:**自签 HTTPS + 配对 TOFU 指纹 pin**(分层信任 §5.2 的 `LAN_SELFSIGNED`);明文已彻底关闭。

> ⚠️ 配对窗口默认关闭:首启(无配对设备)自动开 5 分钟;之后要新配对用 **`python -m aac_companion --pair`** 重开。

## 版本
独立版本线:`companion-vX.Y.Z`(手机 app 是 `vX.Y.Z`)。slice 1 = `companion-v0.1.0`;slice 2–4 = `companion-v0.2.0`(tag 已打)。
