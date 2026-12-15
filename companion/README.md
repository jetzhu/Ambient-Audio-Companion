# AAC PC Companion(近端服务器)

> **状态(2026-12-07)**:转写 daemon 已实现并可用(slice 1–4,见文末)。设计见 [`../docs/tiered-architecture.md`](../docs/tiered-architecture.md)(ADR-013 / ADR-018)。
>
> **它现在什么都不存。** companion 是一个无状态的转写端点:收一段音频,回一段文字,音频和文字都不落盘。
> `data/` 里只有它自己的实例 ID、TLS 证书和私钥、配对信息(token、设备名、配对时间)。
> [`../docs/requirements.md`](../docs/requirements.md) 第 5 节描述的归档、索引和手机 ↔ PC 同步**还没做**。
>
> **一台电脑给几个人用(2026-12-09 定了方向,还没做)**:现在可以配对多部手机,但电脑不知道哪部是谁的,
> 直连那边所有手机共用一把配对密钥(一部丢了全部要换码)。要做成:每人一份归档、每台设备一把钥匙、
> companion 当唯一的前门、任务排队、各人直接问电脑。设计见 [`../docs/household-design.md`](../docs/household-design.md)。

跑在用户**个人电脑**上的近端服务,承接手机外包来的重活:高质量 STT 重转、翻译、文本分析、
RAG / LLM-Wiki 构建、本地 LLM 问答。完全由用户控制 → 隐私;无功耗限制 + 可跑大模型 → 准确;
不花 token → 省钱。(以上是设计目标。转写交给本机的语音服务 [`../speech/`](../speech/)(S4,见 `docs/speech-service-design.md` 9.7):
前门不再自带引擎;没有能用的引擎时 `/v1/transcribe` 回 `503`,不回占位的字。)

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
pip install -r requirements.txt     # 转写引擎不装在这里:在语音服务(speech/)自己的虚拟环境里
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
| `AAC_COMPANION_SPEECH` | `1` | `1` = 转写交给本机的语音服务(节点用 `python -m aac_companion speech nodes add-local` 接上);`0` = 关掉,`/v1/transcribe` 回 `503`(不会回占位的字) |
| `AAC_COMPANION_SPEECH_TEST` | `0` | `1` = 许用语音服务的占位引擎(只给测试;常驻服务不写这一行) |
| ~~`AAC_COMPANION_ENGINE`~~ / ~~`AAC_COMPANION_MODEL`~~ / ~~`AAC_COMPANION_COMPUTE`~~ | | 作废(以前的 `stub` / `faster-whisper`);设了只在启动时提醒一次 |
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
- **STUN 服务器**:各自问一句"我的公网地址是什么"。分两档:**公共的先用**(不设就是内置的三个:Cloudflare、Google、Twilio),
  **自己的只在公共的一个都问不到时才用**。细节见下面"STUN 怎么挑"。
- **直连码**:上面这些加上配对密钥,打包成的一串字。手机 App 的 设置 → 自己的模型 →「直连码」,**扫二维码**填进去,或者整段复制。
- **认电脑(2026-12-10 起)**:每台设备用自己的设备码(`devices add <成员> --qr`),在手机 App 的 设置 →「我的电脑」扫码。
  手机先显示电脑和成员的名字让人确认;之后同步和问答都经直连走,不在家里的网络上也行。移动数据上默认不同步文字,音频只在 Wi-Fi 上传。
  家里电脑的前门只听本机,手机在局域网里搜不到它,所以局域网 PIN 配对不再用于这种装法。

```bash
cd companion
export AAC_LINK_MAILBOX=https://example.org/aac-mailbox     # 碰头点(必填)
export AAC_LINK_STUN_OWN=stun:example.org:3478              # 自己的 STUN(可以没有):公共的都问不到时才用
# export AAC_LINK_STUN_PUBLIC=stun:a.example:3478,…         # 换掉内置的公共 STUN(最多 4 个);none = 不用公共的
export AAC_LINK_UPSTREAM=http://127.0.0.1:11434             # 请求转给谁(默认就是这个,Ollama 的地址)
# 邀请码:写在 data/link_invite.txt 里(一行,只有自己能读),或者放在环境变量 AAC_LINK_INVITE 里
.venv/bin/python -m aac_companion.link run                  # 启动(前台)
.venv/bin/python -m aac_companion devices add <成员> --qr   # 给一台新设备发设备码(见下一节),手机上点「扫码填入直连码」
.venv/bin/python -m aac_companion.link stun                 # 把配好的 STUN 都问一遍:哪些答了、多快,这会儿会用哪一档
```

`link code` 只再给出**升级前那把整台电脑共用的密钥**的直连码(还没作废时);`link new-secret` 不再用了,换钥匙就是作废旧设备、发新设备码。

### 几个人共用一台电脑:成员和设备(2026-12-10)

电脑上有一份**成员**名单,每个成员有自己的**设备**,每台设备一把钥匙。设备从哪条路进来都先到**前门**(就是上面的 companion),
前门按钥匙认出是哪台设备、算在谁名下。设计见 [`../docs/household-design.md`](../docs/household-design.md),协议见 `protocol/sync-protocol.md` §3、§3a。

```bash
.venv/bin/python -m aac_companion people add 妈妈            # 加成员(只要一个名字,没有账号和口令)
.venv/bin/python -m aac_companion devices add 妈妈 --name "Pixel 4"   # 发设备码,默认写到 data/device-code.txt(只有自己能读,用完删)
.venv/bin/python -m aac_companion devices add 妈妈 --qr       # …或者显示成二维码(和直连码一样是钥匙)
.venv/bin/python -m aac_companion devices list               # 谁有几台设备、最后什么时候连上;提醒还在用旧式共用密钥的
.venv/bin/python -m aac_companion devices revoke "Pixel 4"   # 作废:前门马上不认,直连服务几秒内断开它
.venv/bin/python -m aac_companion people export 妈妈 --out 妈妈.zip   # 把她的归档导出成明文 zip(每天的文字、笔记、音频、原始记录)给她带走
.venv/bin/python -m aac_companion people remove 妈妈          # 有归档:先问要不要导出、要你输入她的名字,再作废设备、抹掉归档、去掉成员
.venv/bin/python -m aac_companion usage                       # 每人占多少盘、多少条(只有数字)
.venv/bin/python -m aac_companion --pair 妈妈                 # 局域网 PIN 配对:窗口为这个成员开
```

- 手机填了设备码后,设置 →「测试 · 自己的模型」会写出"已连到「电脑名」,身份:成员名"。
- 直连服务要转给前门:`AAC_LINK_FRONTDOOR=https://127.0.0.1:8765`(前门的自签证书按指纹钉住)。不设就照旧直接转给模型服务,那时认不出是谁。
- 前门把模型请求转给 `AAC_COMPANION_MODEL_UPSTREAM`(如 `http://127.0.0.1:11434`),设备的钥匙不往后传。
- 转写和模型请求经排队:有人在等的先做,同一档里按成员轮流;排满了答 `429 busy`,手机过会儿再来。
- **从旧版升级**:第一次启动时自动建一个成员(名字取电脑的名字),原来 PIN 配对的手机和用共用直连码的手机都挂在它名下,不用重新配对。

### 每人一份归档和同步(2026-12-10)

手机在 Wi-Fi 上自动同步(或设置 → 我的电脑 →「立即同步」)把采集、转写、笔记、页面、忘掉的时间段、音频交给前门,前门写进**这个成员**的归档:

```
data/archive.key                      外面那一层的钥匙(只有自己能读;系统密钥库以后再换上)
data/people/<成员编号>/
  manifest.json  key.json             格式版本;这个成员的数据密钥(被 archive.key 包着)
  records.sqlite                      采集、转写段、笔记、页面、链接、忘掉的时间段(内容加密,时间和 id 明文)
  audio/2026/12/10/<采集 id>.opus.enc 音频(加密)
  incoming/                           没传完的音频块(也加密)
```

- 一个成员一个目录:备份一个人就是拷一个目录。**`archive.key` 和数据在同一块盘上**,挡不住偷走整块盘的人(那要靠整盘加密),
  挡的是只拷走某个人的目录;要恢复一个成员的目录,`archive.key` 也要在。
- 音频只在局域网或打通的直连上传;走中继时只交文字(中继每天有限额)。
- 手机忘掉一段时间,下次同步时电脑也删自己这一份。
- `people remove` 不在终端里跑(脚本里)时,要带 `--export 文件.zip` 或 `--no-export`,以及 `--confirm <成员名字>`。
- **导出的 zip 是明文**:交给本人以后就删掉。抹掉归档先删 `key.json`:只要备份里没有它,备份里的旧目录也打不开。
- 成员自己在手机上也能做两件事(HH-12):选"只处理不留"(电脑不再存 ta 的新记录;已有的留着),
  和「抹掉我在家里电脑上的归档」(`POST /v1/archive/erase`,只抹 ta 自己的)。
- 协议见 `protocol/sync-protocol.md` §4a;测试是 `tests/archive_test.py`。

### 电脑写笔记和日摘要(2026-12-10)

前门里有一个后台写手:同步进来新的转写、忘掉一段之后约一分钟,以及每 15 分钟,替每个成员把该写的笔记和日摘要写好,
规则和提示词和手机一样(`protocol/prompts/`)。写好的手机下次同步时取回(`/v1/sync/pull`)。

| 变量 | 默认 | 说明 |
|---|---|---|
| `AAC_COMPANION_NOTES` | `1` | 设成 `0` 不写笔记(手机照旧自己写) |
| `AAC_COMPANION_NOTES_MODEL` | 模型服务 `/v1/models` 的第一个 | 写笔记用哪个模型 |
| `AAC_COMPANION_MODEL_REMOTE` | `0` | 模型服务是外面的(会把转写发出这台电脑和你自己的网络)就设成 `1`:那时只替在手机上允许了远程模型的成员写 |
| `AAC_COMPANION_NOTES_MAX_TOKENS` | `8192` | 写笔记、日摘要一次最多生成多少 token(含思考);一次最多等的时间跟着它(每秒 30 个再加 30 秒,不少于 300 秒) |
| `AAC_COMPANION_NOTES_THINKING_BUDGET` | `3000` | 请求里带 `thinking_token_budget`(会思考的模型思考最多花多少 token);`0` / `off` = 不带 |
| `AAC_COMPANION_ASK_MAX_TOKENS` | `32768` | 电脑自己回答(网页提问、`/v1/ask`)普通档一次最多生成多少 token(含思考)。手机设备来问 `/v1/ask` 用它的一半 |
| `AAC_COMPANION_ASK_THINKING_BUDGET` | `4000` | 普通档的思考上限;`0` / `off` = 不带。手机设备来问用一半 |
| `AAC_COMPANION_ASK_HARD_MAX_TOKENS` | `65536` | 难题那一档(怎么算难见 `docs/conversation-design.md` 第 10.9 节);比普通档小时用普通档的 |
| `AAC_COMPANION_ASK_HARD_THINKING_BUDGET` | `12000` | 难档的思考上限;`0` / `off` = 不带 |

- 模型连不上、答复读不懂:那一段隔一阵再试(10 分钟起,逐次加长),别的段照写;日志里只有数量和出错类别,没有内容。
- 会思考的模型把 token 用完了(答复是空的、`finish_reason` 是 `length`):关掉思考(`chat_template_kwargs`)再问那一段一次;
  模型服务回 400 / 422 不收这些字段时去掉再问,问成了就记住不再带;收下却不理的(vLLM 对不认识的字段回 200)也看得出来、也记住
  (思考上限不理时第一次问回到 4096)。前门重启就忘了。见 `protocol/records.md` §2a。
- 电脑自己回答(`/v1/ask`、网页)也用这一套:按问题分普通 / 难两档,带思考上限,空着用完了 token 关掉思考再问一次;
  一轮最多等多久按思考上限定(网页普通档 300 秒、难档 480 秒;一次提问一共 600 / 900 秒),不按 max_tokens 算。
  每次调用还按模型的上下文长度(`/v1/models` 里的 `max_model_len`,设了 `AAC_COMPANION_NOTES_MODEL` 也去读;读不到按 131072)
  收一收 max_tokens;模型服务回 400 说放不下、报错里说了长度时记住它,收小了再问一次。思考上限设成 `off` 时等的时间用表里的,
  一轮最多 900 秒。
- 测试是 `tests/notewriter_test.py`(假模型)。

### 网页访问:手机不在身边时,在电脑的浏览器里问和看(2026-12-10)

前门启动时另开一个只听本机的端口:`http://localhost:8770`(`AAC_COMPANION_WEB_PORT`,0 = 关)。
每个人在自己手机的 设置 →「我的电脑」→ 网页访问 里设口令、生成 10 个抄写码、设验证器 App,再打开;
登录:口令 + 验证器上的 6 位码(或者发到邮箱的 8 位码),或者一个抄写码(用一次就没了)。网页上只能提问、按天看笔记和日摘要、看某一刻前后的原文、听录音。

```bash
.venv/bin/python -m aac_companion people web 妈妈        # 开没开、设了什么(没有内容)
.venv/bin/python -m aac_companion people web 妈妈 off    # 主人能关,不能开、不能设口令
.venv/bin/python -m aac_companion devices list           # 登录过的浏览器也列在这里
.venv/bin/python -m aac_companion devices revoke <浏览器编号>
```
**邮件验证码**要主人先配一个发信账户(不配就没有这一项)。发信口令只在终端里问、不上命令行;有的邮箱要用"应用专用密码":
```bash
bash link-service/install.sh admin mail set               # 一项项问:服务器、加密方式、端口、登录名、发件人、口令
bash link-service/install.sh admin mail test <你的邮箱>    # 发一封测试信
bash link-service/install.sh admin mail show | clear
```
然后本人在手机上 网页访问 →「设邮箱」:电脑先发确认码,填对了才算设好。邮件服务商看得到什么时候给哪个地址发了码,看不到记录内容。

**通行密钥**:本人在手机上 网页访问 →「在网页上加通行密钥」拿一个 8 位码(10 分钟),在已登录的网页「登录记录」里填,
浏览器就建一把钥匙;以后点「用通行密钥登录」按指纹或 PIN 就行。只在 `localhost` 上能用(127.0.0.1 当不了 RP ID)。

日常操作(服务、配手机的二维码、成员、网页访问、发信账户、排错)见 [`../docs/server-runbook.md`](../docs/server-runbook.md)。

还没做:经 Tailscale 从别处打开、登录时通知手机。

### 问答时在电脑上找材料(2026-12-10)

手机的问答引擎通过 `/v1/records/search` 等只读端点(`recordtools.py`,协议 §4b)在这个成员的全部记录里检索,包括手机为了省空间删掉的老记录。
检索索引只在内存里(`recordsearch.py`):前门启动后第一次被问到时从归档解密建起来,之后随同步更新。写回答的还是手机(用它设置的模型)。
测试是 `tests/recordtools_test.py`。

**常驻运行**(开机自己起来,不用开着终端):`bash link-service/install.sh install` 装两个 systemd 用户服务:
直连服务 `aac-link.service` 和前门 `aac-frontdoor.service`(只听本机),都装到 `~/srv/aac-link`;
设置写在那里的 `link.env` 和 `frontdoor.env` 里,只有自己能读,不进仓库;成员和设备名单、邀请码仍用这里的 `data/`。
`install.sh status | admin <people|devices …> | restart | stop | logs [行数] [frontdoor] | uninstall`。改了代码要再跑一次 `install`。

其它环境变量见 `aac_companion/link/__main__.py`(路由器做了端口转发时填 `AAC_LINK_PORT`,有公网域名时填 `AAC_LINK_PUBLIC_NAME`)。

二维码:
- 里面就是直连码那一串字,所以**它同样是钥匙**。`--qr` 在"另一块屏幕"上显示(和 `less` 一样),按回车后原样退回去,
  二维码不留在终端的滚动历史里。别让别人拍到;存成图片的话扫完就删。
- 终端窗口要够大(带邀请码、三个公共 STUN 加一个自己的 STUN 的直连码大约要 77 列 × 42 行);不够大时它会直接告诉你要多大,不会画半个码。
- 固定画成白底黑字,深色主题的终端里也一样能扫。
- 手机上识别是在本机做的(ZXing),不联网,画面不保存。App 因此多了一个**相机权限**,只在点「扫码」时申请和使用。
- 换了邀请码、换了配对密钥、换了碰头点地址、换了 STUN 服务器,直连码都会变,手机上要重新扫一次。

要知道的:
- **直连码就是钥匙**:拿到它的人能以手机的身份连到这台电脑,用上面配的那个模型服务。配对密钥在 `data/link_secret.txt`(只有自己能读)。
- **邀请码管的是"能不能用这个碰头点",配对密钥管的是"连到哪台电脑"。** 朋友用你的碰头点,拿的是他自己的邀请码、
  他自己电脑的配对密钥;他的手机连不到你的电脑上,你也看不到他的内容。作废他的邀请码,他正连着的中继会马上断。
- **它不是开放代理**:只把请求转给 `AAC_LINK_UPSTREAM` 这一个地址,只转 `/v1/` 下面的路径,只允许 GET / POST。
  打洞和中继两条路进来的请求走的是同一套检查。
- 日志里只有路径、大小、耗时和候选地址的种类,没有内容、没有地址、没有密钥、没有邀请码。
- 手机怎么挑路:先打洞(最多等 6 秒);不通再走中继(最多 5 秒)。一次打洞不通之后,5 分钟内同一个 App 进程直接走中继,
  不再每次白等。连上的通道闲 60 秒关掉,下次调用重新连。
  一个提前量:配了 STUN、而公共的和自己的都没有应答时(最多 1.6 秒就知道),手机不等打洞超时就改走中继(这种网络多半不让 UDP 通过)。
  极少数情况下(几家公共的和自己的 STUN 同时都问不到,而电脑这边做了端口转发)这会让本来打得通的洞没去打,流量走了中继;
  功能不受影响,只是多绕了一道。
- **STUN 怎么挑(2026-12-08 起):先公共的,问不到才用自己的。** 手机和电脑各挑各的,规则一样。每次要建一条打洞连接之前,
  自己先发一轮最简单的 STUN 请求:
  1. 同时问所有公共的,每个最多发 3 次(第 0 / 0.2 / 0.45 秒)。有一个答了就用公共的,**自己的那台一个包都不发**;
  2. 0.8 秒内一个都没答,再同样地问自己的。答了就用自己的,并且记住"公共的问不到":接下来 2 分钟里新的连接直接问自己的,
     不再每次白等 0.8 秒。2 分钟后(手机上换了网络也算)重新从公共的问起;
  3. 自己的也没答:这一次不用 STUN。手机改走中继;电脑照常回应,只是回应里没有从 STUN 问来的地址。
     如果第 2 步走的是记住的近路,这里会回头把公共的再问一遍才下结论。

  为什么要自己先问一遍:电脑这头的库只用**一个** STUN 服务器,它不应答时每次回应都要白等 2 秒,所以得先挑出一个活的给它;
  手机那头的库同时问所有给它的服务器,分不出先后。电脑端每条连接的日志里写着用的是哪一档(`STUN:公共的(…)` / `STUN:自己的(…)`),
  手机端在"直连已建立"那一行里。
  - 内置的三个公共服务器(`stun.cloudflare.com`、`stun.l.google.com`、`global.stun.twilio.com`)是三家不同的公司公开提供的,
    不要账号;Cloudflare 和 Twilio 写明了免费,Google 的是大家默认在用、没有正式承诺。**哪一家都没有保证一直开着**,
    这就是留着"自己的"那一档的原因。在个别地区(比如 Google 的服务连不上的地方)可以用 `AAC_LINK_STUN_PUBLIC` 换成当地问得到的。
  - **谁看得到什么**:STUN 请求只有 20 个字节(协议规定的头和一个随机数),没有内容、没有任何能认出 AAC 或用户的东西。
    被问到的那一家看得到的是发请求的公网地址和时间。以前只问自己的 STUN,看到这些的是 STUN 的主人;
    现在平时看到的是这三家公司(每次建打洞连接时手机和电脑各问一次),自己的 STUN 只在它们都问不到时才看到。
  - 自己的 STUN 和这台电脑在同一个路由器后面时,它报回来的是内网地址,没法用;那时电脑改从 STUN 的域名解析出公网地址(原来就有的做法)。
    公共的 STUN 在外面,报回来的是真的公网地址和端口,所以现在平时用不到这一招。
  - 两档都写在直连码里(`t` 公共的、`f` 自己的),所以换 STUN 要重新生成直连码、手机上重新填。早先生成的直连码没有 `f`,
    里面的服务器照旧先用,仍然有效。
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
- 测试:`.venv/bin/python -m tests.link_test`(120 项:封信、中继的密钥协商和样本、二维码的点阵样本、数据通道协商出的是不是混合密钥交换、
  STUN 的报文样本和"先公共的,问不到才用自己的"(本机回环上的假 STUN 服务器:应答的、不应答的、丢包的、回错事务号的),
  以及本机回环上真的建一条数据通道、真的走一遍中继,用的是仓库里真的碰头点)。
- 真机验证(2026-12-08):
  - 打洞:Samsung 手机在 5G 移动网络上、锁屏状态,连家里这台电脑 16 次成功 16 次(9 次有端口转发,7 次纯打洞),建立直连 1.1 到 1.7 秒。
  - 中继:同一部手机在 5G 上强制走中继,0.5 秒接通,之后每次调用约 0.1 秒(打洞那条路约 0.05 秒)。
    模拟器里把 UDP 全部挡掉:第一次调用 4.9 秒(其中约 4.6 秒是发现 UDP 不通),之后直接走中继,0.9 秒内接通。
    经公网的中继来回各 2 MB 的请求和应答,内容完整。
  - 作废邀请码:正连着的中继一秒内被断开,电脑端和手机各自说明原因("邀请码无效或已被作废")。
  - 二维码:模拟器的摄像头对着电脑端画的码,扫到并填进了设置。
    真手机(2026-12-08):jet 用 Pixel 4 的摄像头扫了现在这个 69 格见方的码(三个公共 STUN 加一个自己的),扫到并填进了设置,
    接着在移动网络上一次连上(1.7 秒,两头用的都是公共 STUN,没有去问自己的)。只试了这一部手机、这一次。
  - 第二部手机(Pixel 4,Android 13,LTE):打洞 1.4 到 1.9 秒建立,中继 0.4 到 0.6 秒接通;
    打开混合密钥交换之后,电脑端日志是 `DTLSv1.3 X25519MLKEM768`,建立时间没有变化。
  - STUN 先公共的(Pixel 4,LTE,2026-12-08):默认设置下纯打洞 4 次成功 4 次、带端口转发 2 次成功 2 次,1.7 到 2.5 秒建立,
    挑 STUN 在手机上花 0.05 到 0.25 秒,电脑上约 0.02 秒。把公共的换成一个不会应答的地址:5 次都经自己的 STUN 连上,
    两头都要先发现时 3.3 秒(手机多 0.9 秒,电脑多 0.8 秒),同一个 App 进程里的下一条 1.6 秒(两头都记着,没再等)。
    两档都问不到:手机 1.6 秒后放弃打洞,再过 0.5 秒中继接通。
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
