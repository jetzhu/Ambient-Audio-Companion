# AAC 同步协议 v2(手机 ↔ PC companion)

> 单一真相源。手机端(Kotlin)与 PC companion(Python)照同一份实现。
> 改契约 = 改这里 + 一次原子提交同时改两端(ADR-014)。
> 状态:**v1 = 最小同步 POC**(配对 + 推音频切片 + 回写转写)。**v2(2026-12-10,构建顺序第 4 步第 1 段)**:几个人共用一台电脑 ——
> 成员和设备、每台设备一把钥匙、前门(§3、§3a)、`whoami`、排队和 `429 busy`、模型请求经前门转。
> **同步(2026-12-10,第 4 步第 2 段,§4a)**:手机把采集、转写、笔记、页面、忘掉的时间段交给本人在电脑上的归档。电脑往手机回送(改进的转写、电脑写的笔记)还没有。
> **只读的记录工具(2026-12-10,第 4 步第 3 段,§4b)**:手机的问答引擎在电脑上本人的全部记录里检索。电脑上自己跑整个问答见 §4d(2026-12-10)。
> **转写交给语音服务(2026-12-12,语音服务 S4,§4)**:`/v1/transcribe` 不再经排队,由这台电脑的语音服务出字;没有能用的引擎答 `503 engine_unavailable`,
> 不再回占位的字。应答多一个 `engineKey`。

## 0. 设计原则:镜像 `CloudSttProvider`

companion 的转写端点**刻意对齐手机端已有的 `CloudSttProvider` 接口**
(`transcribe(wav, lang)` + `transcribeAndTranslate(wav, lang, target)`)。
→ 手机端只需加一个 `PcCompanionSttProvider : CloudSttProvider`,POST WAV 到局域网 daemon,
复用整条 `CloudSttRouter` / 离线重转管线。companion 本质 = **一个住在局域网里的云端 STT provider**。

## 1. 传输

- **`https://<host>:<port>`**,默认端口 **8765**。同一局域网直连。
  - **TLS(slice 4 ✅)**:daemon 持久**自签证书**;手机配对时 **TOFU 抓证书指纹并 pin**(自签 IP 无公共 CA、不校验主机名,身份靠指纹 + token + 实例 id)。
    分层信任见 tiered §5.2(现 `LAN_SELFSIGNED`;异地 `REMOTE_CA`/`TUNNEL` 后续可加)。
- **音频格式**:16 kHz / mono / PCM16 的 **WAV** 字节(手机端 `WavEncoder.pcm16Wav` 直接产出)。
  - v1 用 WAV 简化对齐已有云端 STT 路径;后续可加 Opus 上传省带宽(companion 侧 ffmpeg 解码)。
- **请求体**:转写端点用 `Content-Type: application/octet-stream`,body = 原始 WAV 字节。
- **语言提示 / 目标语言**:走 query 参数(`?lang=` / `?target=`),值同手机端:`auto` / `zh` / `en`。

## 2. 发现(mDNS)

- 服务类型:`_aac-sync._tcp.local.`
- TXT 记录:
  - `v=2`          协议版本
  - `name=<标签>`   companion 友好名(给手机配对界面显示)
  - `engine=speech`  转写交给这台电脑的语音服务;`engine=none` = 语音关着(`AAC_COMPANION_SPEECH=0`)。老版本的电脑写 `stub` / `faster-whisper`。
                     实际是哪个引擎看每次转写应答里的 `engine`
  - `id=<uuid>`    服务器持久实例 ID(slice 3a;只认身份不认 IP — 手机配对存下,据此识别「已配对」+ 按 id 重解析,见 tiered §5.1)
- 手机扫到后,用解析出的 `host:port` 走下面的 HTTP API。

## 3. 鉴权(v2:身份只从钥匙来)

- 电脑上登记**成员**(`data/people.json`)和**设备**(`data/devices.json`),每台设备归一个成员。
  设备从哪条路进来(局域网、Tailscale、公网 HTTPS、直连)都一样:**前门**(companion)按钥匙认出设备,再认出成员。
  请求里自称是谁(请求体、头、参数)一律不算数。
- **每台设备一把钥匙**:32 字节随机数,电脑发给设备,两边各存一份。从它推出(HKDF-SHA256,salt `p2plink-proto/v1`,和封信同一套):
  - 设备 id = `hex(HKDF(钥匙, "device/id"))` 的前 32 位;
  - HTTPS 上的 bearer token = `base64url(HKDF(钥匙, "http/token"))`,不带填充。
  - 样本(两端测试共用,不是任何真实设备的):钥匙 `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8`(字节 0..31)→
    设备 id `d553386e1af0100fd3200b5617100552`,token `v36Ma36TYt8ilWiyx_gcKf-mnCjAkwry8m4LV_TP_3M`。
- 除 `/health` 与 `/v1/pair` 外所有端点必须带 `Authorization: Bearer <token>`(直连进来的见 §3a)。
- **作废**:`python -m aac_companion devices revoke <设备>`,前门马上不认,直连服务几秒内断开它。手机上已有的数据管不到。
- **从 v1 升级**(第一次以 v2 启动时自动做,HH-11):建一个成员(名字取电脑的名字);`paired.json` 里的 token 原样变成这个成员的设备
  (类型 `legacy-token`);整台电脑共用的直连密钥 `link_secret.txt` 变成这个成员的一台设备(类型 `legacy-link`)。
  旧手机不用重新配对。`devices list` 会提醒共用密钥还有效:丢了任何一部用它的手机,都要作废它、给每台手机重发设备码。

### 3a. 直连进来的请求、设备码

- **设备码** `aaclink2.` + base64url(JSON):字段同 `aaclink1.`(`m` 碰头点、`s` 钥匙、`t`/`f` STUN、`i` 邀请码),
  `s` 是**这台设备**的钥匙;另加 `c`(电脑实例 id)和 `n`(电脑的名字)。由 `python -m aac_companion devices add <成员>` 生成,
  默认写到 `data/device-code.txt`(只有自己能读),用完删掉。**设备码就是钥匙**。手机也认旧的 `aaclink1.`。
- 直连服务替名单上每台有钥匙的设备在碰头点上等着(每台设备的信箱名从它自己的钥匙推出,见 `Sealing`),每 2 秒看一次名单。
- 设了 `AAC_LINK_FRONTDOOR`(必须 https)时,直连服务把请求转给前门,并加两个头:
  - `x-aac-link-auth`:`data/frontdoor-link.txt` 里的一串字(只有本机的两个服务知道);
  - `x-aac-device`:这条通道认出的设备 id。
  前门只在请求**来自本机**、而且那串字对得上时才认这两个头;否则当没有。手机带来的头只有名单上的几个(如 `content-type`)往后传,同名头和 `authorization` 都传不到前门。
  直连服务按指纹钉住前门的自签证书。
- 没设 `AAC_LINK_FRONTDOOR` 时照 v1:直接转给 `AAC_LINK_UPSTREAM`,只认 `/v1/`。

## 4. 端点

### `GET /health` — 探活(无需鉴权)
```json
200 → {
  "service": "aac-companion",
  "version": "0.1.0",        // companion 自身版本(companion-vX.Y.Z 线)
  "protocol": 1,
  "engine": "sensevoice-small",  // 现在有人等着转写时会用的引擎(语音服务里的引擎 id);没有能用的是 "none"。老版本是 "stub" / "faster-whisper"
  "ready": true,             // 现在交一段音频来转不转得了(按前门上一次看节点的结果,不现查)
  "id": "<uuid hex>",        // 持久实例 ID(slice 3a)
  "cert_fp": "<sha256 hex>"  // 自签证书 SHA-256 指纹(slice 4;手机 pin/交叉核对)
}
```

### `POST /v1/pair` — 一次性配对(无需鉴权,需 PIN)
配对窗口为**某个成员**开(`python -m aac_companion --pair <成员>`;只有一个成员时可以不写);companion 打印一个 6 位 PIN,手机配对时必须出示。
```json
请求 → { "device_name": "Pixel 6a", "pin": "123456" }
200  → { "token": "<bearer>", "device_key": "<32 字节 base64url>", "device_id": "<hex>", "person": "妈妈",
         "companion_name": "Jet-PC", "protocol": 2, "id": "<uuid hex>", "cert_fp": "<sha256 hex>" }
401  → { "error": "bad_pin" }
409  → { "error": "no_person" }      // 开窗口时指定的成员已经被去掉了
```
- 每次配对都是一台新设备、一把新钥匙(`token` 就是从 `device_key` 推出来的,见 §3)。设备存进 `data/devices.json`。

### `GET|POST /v1/whoami` — 我是谁(需 token)
手机在设置里写明"已连到 X,身份:Y",免得扫错码把记录交到别人的归档里。经直连只能发 POST,所以两种都收。
```json
200 → { "computer": "Jet-PC", "id": "<uuid hex>", "person": "妈妈", "device": "Pixel 4",
        "device_id": "<hex>", "legacy_key": false }   // legacy_key = 还在用升级前的旧 token 或共用直连密钥
```

### `POST /v1/transcribe?lang=auto&priority=fresh` — 转写一段音频(需 token)
镜像 `CloudSttProvider.transcribe`。前门把音频交给这台电脑的**语音服务**(`docs/speech-service-design.md` 9.7;节点名单在 `data/speech-nodes.sealed`),
按"有人在等"(`live`)做。**不进排队**(`workqueue.py`):电脑在写笔记、回答提问时,转写不会因此得 `429`,也不占那个工作线程。
`priority` 照收(老版本手机会带),不再改变先后:一个等着应答的请求本来就是有人在等。
入口按人头把关:每个成员同时最多 4 段、整台电脑最多 16 段在等,超了答 `429 busy` + `Retry-After`(手机当作"过会儿再来",不算失败)。
语音节点一直忙(节点回 `429`,或者在电脑里等节点的位子等到 120 秒的时限、还没交给节点)也答 `429 busy` + `Retry-After`,不是 `503`。
```
请求 body: <WAV 字节>   Content-Type: application/octet-stream
           16 kHz、单声道、16 位 PCM(手机的 WavEncoder 就是这样);最长 240 秒
200 → {
  "text": "转写出来的整段文本",       // 可以是空串:没听出字(静音、噪声)
  "lang": "zh",                    // 引擎认出的语言;认不出时是请求里的 lang(auto 就是 "auto")
  "duration_ms": 4200,             // 音频时长
  "engine": "sensevoice-small",    // 出这段字的引擎(语音服务里的引擎 id)
  "engineKey": "sensevoice-small@c71f0ce00bec+int8+cc08"   // 引擎键:引擎名@模型版本+精度+解码设置的散列;新加的,老版本手机跳过
}
503 → { "error": "engine_unavailable", "reason": "<原因>", "detail": "<给人看的>" }
```
- **没有能用的引擎就答 `503 engine_unavailable`,绝不回一句占位的字。** `reason`:`speech_off`(这台电脑把语音关了,`AAC_COMPANION_SPEECH=0`)、
  `no_nodes`(还没登记语音节点)、`node_unreachable`(节点没在跑或连不上)、`node_rejected`(节点不认这台电脑的钥匙,要重新登记)、
  `no_engine`(节点在,但没有能用的引擎:自测没过、没测过"不落盘"、只有占位引擎)、`engine_error`(引擎这一次出错)、
  `timeout`(120 秒内没转完)、`node_error`(节点回了认不出的东西)。
- 手机把任何不是 2xx 的应答都当成"这一轮没转成":音频留着,下次再来。
- 手机**不写** `engine` 是 `stub`、或者没有 `engine` 的应答(老版本的电脑没装引擎时回的是 `[stub transcription …]` 加 `engine: "stub"`);
  写的时候 `qwenEngine` 记成 `pc/<engine>`([`records.md`](records.md))。
- 超过 30 秒的音频,电脑在声音最小的地方切成几段交给引擎,再把字接起来。
- `415 bad_wav`:不是 WAV,或者不是 16 kHz 单声道 16 位。`413 too_large`:超过 240 秒。经直连进来的请求另有 2 MB 的上限(约 65 秒)。

### `POST /v1/transcribe-translate?lang=auto&target=en` — 一次调用转写+翻译(需 token)
镜像 `CloudSttProvider.transcribeAndTranslate`。
```
请求 body: <WAV 字节>
200 → {
  "original": "转写原文",
  "translated": "translated text",  // 无翻译引擎时为 null,手机端再走文本翻译
  "lang": "zh",
  "engine": "sensevoice-small",
  "engineKey": "sensevoice-small@c71f0ce00bec+int8+cc08"
}
```
- POC:companion 暂无本地翻译引擎时 `translated=null`(语义同手机端 DashScope 档:只转写)。
  本地 LLM 翻译是 companion 后续能力(tiered §1 阶段 4 的 💻 格子)。
- 和 `/v1/transcribe` 同一条路:不进排队、同样的把关、同样的 `503`。电脑还没有翻译引擎,`translated` 总是 `null`,手机再走文本翻译。

### `POST /v1/chat/completions`(以及 `/v1/completions`、`/v1/models`、`/v1/embeddings`)— 转给本机的模型服务(需 token)
OpenAI 兼容。前门认出设备后原样转给 `AAC_COMPANION_MODEL_UPSTREAM`(可带 `AAC_COMPANION_MODEL_KEY`),应答流式传回。
设备的 `Authorization` 和身份头**不往模型服务传**。名单外的 `/v1/` 路径答 `404`;没配模型服务答 `503 no_model`。

## 4a. 同步:手机把记录交给本人的归档(v2,2026-12-10)

全是 `POST`(直连那条路只支持 POST),都要设备钥匙;**交给谁不由请求说**:前门认出成员,写进这个成员的归档(`data/people/<personId>/`,
格式见 `companion/aac_companion/archive.py`)。一批最多 200 条;手机一批 JSON 不到 1 MB。手机这一侧在 `app/…/sync/`。

**手机这边的规矩**

- **认电脑用设备码(2026-12-10)。** 设置 →「我的电脑」:扫 `devices add <成员> --qr` 的二维码或粘贴设备码,手机先经直连问 hello,
  显示"电脑「X」· 算在「Y」名下"再存。之后同步和问答都经直连走,不用在同一个局域网里。局域网 PIN 配对(§2)藏在"局域网配对(旧)"后面:
  家里电脑的前门只听本机(直连服务转给它),局域网里搜不到。
- **只交给一台电脑。** 第一次同步成功时记下 hello 回的实例 `id`,之后别的路通到另一台电脑就不交(记录不散到两台电脑上)。
  局域网配对和直连码都试,先近后远。
- **什么时候**:自动的最多 15 分钟一次:录音时录音服务定时跑;不录音时一个系统后台任务(JobScheduler)在连着不按流量计费的网络时
  约每半小时跑一次。不再跟着重转的「触发时机」。设置 →「我的电脑」里有「立即同步」。
  另外三个时机马上交(都用"要不计费网络"的一次性系统任务,App 在后台被冻住、进程被杀了也会被叫起来):
  同步时有东西因为网络留下了(连上 Wi-Fi 就跑);手机连上 Wi-Fi 而手上有没交的;停了录音(最后一段过了
  2 分钟的"等一等"再跑)。在模拟器上量过:连上 Wi-Fi 后 9 到 11 秒交到电脑;停录音后约 3 分钟。
- **换网络**:手机的默认网络一变(移动数据 ↔ Wi-Fi),留着的直连通道关掉、"刚才打洞没通"的记录忘掉,
  下一次请求在新网络上重新打洞(在家里的 Wi-Fi 上走局域网地址)。正在传的那一块被打断时换一条新通道再发一次。
- **用不用移动数据**(按 Android 自己的"按流量计费"判断;手机热点、被标成按流量计费的 Wi-Fi 也算):

  | | Wi-Fi 等不按流量计费的 | 移动数据等按流量计费的 |
  |---|---|---|
  | 文字(采集和转写段、笔记、页面、链接) | 自动交 | 默认不交;设置「用移动数据同步文字」打开后交 |
  | 音频 | 自动交(走中继时不交) | 从不交 |
  | 忘掉的时间段 | 交 | 交(很小,又是删东西) |
  | 问答时向电脑要材料(§4b) | 问 | 问(一次几 KB,有人在等) |

  每传一块音频前都按这一刻的网络再看一次:中途离开 Wi-Fi 就停在那一块,下次从电脑说的位置接着传。
  在按流量计费的网络上按「立即同步」,先说这次要用多少(估算),同意才用移动数据交文字。
  要先同意过当前版本的告知内容(第 5 版起写明了同步)。
- **顺序**:忘掉的时间段 → 采集和转写段 → AAC 说的话(2026-12-12)→ 笔记、页面、链接 → 取回电脑写的(§4c)→ 音频。AAC 说的话排在笔记前面,电脑写笔记时才看得到它。正在录的那一片、结束不到 2 分钟的先不交(迟到的实时段还会写进来)。
- **走中继时不传音频**(中继每天有流量限额);文字照传。音频等下次打通直连或在局域网里再传。
  hello 或之前的应答已经是走中继的,就不开始传音频(2026-12-10 之前要等第一块音频的应答才知道,那一块已经从中继过去了)。
- **回执记在手机上**:`capture_archive.textConfirmedAt` = 读出这一版**之前**的时刻(之后又重转的,下次重交);`audioConfirmedAt`;
  `forgotten_spans.syncedAt`;`notes/pages.syncedAt` = 交出去的那一版的 `updatedAt`(交出去以后又改了的,下次再交)。
  保留与清理靠这些回执决定能不能删手机上的那份(STO-2、STO-3、STO-3a)。

### `POST /v1/sync/hello`
```json
请求 → { "settings": { "notesRemoteAllowed": true, "askRemoteAllowed": false, "archive": "full" } }   // 可以不带;带了电脑就记在这个人的归档里(HH-6)
200 → { "archive": 1, "computer": "Jet-PC", "id": "<实例 id>", "person": "妈妈", "device_id": "<hex>",
        "max_chunk": 1048576, "batch": 200, "stats": { "captures": 0, "segments": 0, "audio": 0, … } | null,
        "level": "full", "kept": true, "members": 1, "notes": { "pc": true }, "model": { "remote": false } }
```
- `settings` 是这个人的选择,只用于这个人的归档。`notesRemoteAllowed`:电脑的模型是外面的服务时,允不允许它看这个人的转写写笔记;
  电脑没收到过就当不允许。`askRemoteAllowed`(2026-12-12,QA-3a、CONV-9):电脑的模型是外面的服务时,允不允许它回答这个人的提问和对话
  (`/v1/ask`);没收到过的(老版本 App)按 `notesRemoteAllowed`。`archive`:给这台电脑多少(HH-12)——`full` 整份归档(默认;没带的老版本 App 也按它),
  `processing` 只处理不留。
- **归档只由 hello 建,而且只在 `full` 时建。** `processing` 时电脑不替这个人建归档;已经有的原样留着(换档只管以后),
  `kept` 说电脑上现在有没有这个人的归档,`stats` 是它的数量(没有归档为 `null`)。
- `members` = 这台电脑上有几个成员。多于 1 个时,手机要先让人看过"家里共用的电脑"的说明(第 13 节)才交记录,
  在那之前只交忘掉的记号。老版本的电脑不带这一项,手机当 1。
- `notes.pc` = 电脑会替这个人写笔记:电脑配了模型、没关掉写笔记(`AAC_COMPANION_NOTES=0`),而且模型是本机 / 自己网里的
  (`AAC_COMPANION_MODEL_REMOTE` 不为 1),或者这个人允许了远程模型。手机据此只给电脑还没有的那段时间写临时稿(records.md §6)。
- `model.remote` = 电脑的模型算不算外面的服务(`AAC_COMPANION_MODEL_REMOTE`)。手机的模型选择据此决定"我的电脑"那一档
  在"允许云端模型回答"关着时能不能选(CONV-9)。老版本的电脑不带这一项,手机当不是。
旧版前门(没有归档)答 `404`:手机说"那台电脑上没有归档功能"。

**只处理不留时手机交什么**:只交忘掉的记号(电脑上以前存着的那部分照着删);采集、笔记、音频都不交,也不取电脑写的。
笔记由手机自己写(`notes.pc` 为 false)。

**交记录的三个端点(captures、audio、records)在这个人没有归档时答 `409 no_archive`**,不替人建一个:
归档被抹掉以后,半路上的同步不会把它建回来。`forget` 在没有归档时把记号都算照办了(没有要删的)。

### `POST /v1/archive/erase` — 抹掉我在这台电脑上的归档(HH-12)
```json
请求 → { "confirm": "erase-my-archive" }
200  → { "erased": true, "existed": true, "stats": { "captures": 12, "segments": 340, "notes": 5, "audio": 9, … } }   // 抹掉以前的数量
200  → { "erased": false, "existed": false }                                                                  // 本来就没有
400  → { "error": "confirm" }                                                                                 // 没带确认
```
- 只抹钥匙认出的这个人的。先删包着数据密钥的 `key.json`(之后剩下的文件谁也打不开),再删整个目录;内存里的索引一起丢掉。
- 要连着电脑做,电脑答了才算;连不上就失败,**不排队等以后做**(悄悄排着的删除比做不了更糟)。
- 手机收到 200 以后:这部手机的档改成"只处理不留"(不然下次同步又全交过去);手机上"交过了"的记号全部作废
  (`textConfirmedAt`、`audioConfirmedAt`、`notes/pages.syncedAt`),取回的序号从头来(新的归档序号从头编)。
  以后改回整份归档,手机上还有的会重新交。忘掉的记号不动。

### `POST /v1/sync/forget`
```json
请求 → { "spans": [ { "id": "<uuid>", "startMs": …, "endMs": …, "createdAt": … } ] }
200  → { "applied": ["<uuid>", …] }      // 照办了(已经有的也算);手机记 syncedAt
```
电脑照 [`records.md`](records.md) §5a 的判定表删自己那一份(转写段、笔记、页面、整片音频、空了的采集),之后落在这些时间段里的东西都不收。

### `POST /v1/sync/captures`
```json
请求 → { "captures": [ { "id": "<uuid>", "startTime": …, "endTime": …, "durationMs": …, "timeZone": "Asia/Shanghai",
                          "sampleRate": 16000, "bitrateBps": 24000, "hasAudio": true,
                          "segments": [ { "startMs": 0, "endMs": 8000, "text": "…", "qwenText": null, "qwenAt": null,
                                          "language": "zh", "engine": "sherpa", "qwenEngine": null, "confidence": 0.0, "needsQwen": null } ] } ] }
200  → { "results": [ { "id": "<uuid>", "text": "ok" | "forgotten", "audio": "need" | "have" | "none" | "forgotten" } ] }
```
- 转写段的时间相对采集开始;电脑另存绝对时间。转写段在两端没有共用的 id,认的是 `(采集 id, startMs)`。
- 同一条采集再交一次:**句子跟着手机**(手机这一份里没有了的句子删掉,时间、第一遍的 `text`、`language`、`engine`、`confidence`、
  `needsQwen` 都换成手机交来的),**重转的三样(`qwenText`、`qwenEngine`、`qwenAt`)按句子 `(采集 id, startMs)` 留好的那一份**:
  电脑自己的归档重转(`docs/speech-service-design.md` §23)写的是 `pc/<引擎名>`,手机交来的和它比,按引擎的 `q`
  (目录里发表过的对话错误率 / 100;不知道的比知道的差)小的留下,相差 5 % 以内新的(`qwenAt` 大的)赢。电脑留了自己的、
  手机交来的不一样时,这条采集记一次改动(以后 `segmentsSince` 让手机拉回去)。手机改了句子的时间,电脑的重转对这几句作废、重做。
  电脑记下是哪台设备交的(`device_id`,从钥匙来)。
- 转写段的 `qwenText` 以 `[stub transcription` 开头的(老版本电脑的占位引擎回的字,不是转写):电脑不收这三样(`qwenText`、`qwenEngine`、`qwenAt` 当成没有)。
  第一遍的 `text` 以它开头的(老版本手机的"实时云端"先问电脑时存下的)也不收:`text` 当成空的,`needsQwen` 记成要重转。
  归档里以前收下的,升级后第一次打开时清掉一次(`docs/speech-service-design.md` 9.1)。

### `POST /v1/sync/audio?capture=<id>&offset=<n>&total=<字节数>&sha256=<hex>`
body = 解密后的音频原样(`application/octet-stream`),一块不超过 `max_chunk`。
```json
200 → { "received": 1048576, "done": false }     // 收下,接着传
200 → { "received": <total>, "done": true }       // 收齐、校验和对上,手机记 audioConfirmedAt
409 → { "error": "offset", "received": <n> }      // 位置不对(断了以后从头重发):从 n 接着传
409 → { "error": "checksum", "received": 0 }      // 收齐了但校验和不对:扔掉,从头再来
410 → { "error": "forgotten" }                    // 这片碰到了忘掉的时间段:不要了
404 → { "error": "unknown_capture" }              // 电脑上没有这条采集:先交采集(手机清掉文字回执,下次重交)
```
没传完的那些块在电脑上也是加密存的(`incoming/`),断了几天再接着传也行;总数或校验和变了就从头来。

### `POST /v1/sync/records`
```json
请求 → { "notes": [ {整条笔记连同 items;墓碑只有 id、startMs、endMs、updatedAt、deletedAt} ],
         "pages": [ {整页;墓碑同上} ],
         "links": [ { "fromKind": "page", "fromId": "…", "relation": "contains", "toKind": "note", "toId": "…" } ],
         "assistantTurns": [ {AAC 说的一条话,字段见 records.md §3a;sources 是 [[startMs, endMs], …]} ] }   ← 2026-12-12 起,可以没有
200  → { "notes": [ { "id": "…", "result": "ok" | "stale" | "forgotten", "updatedAt": … } ], "pages": [ … ],
         "assistantTurns": [ { "id": "…", "result": "ok" | "stale" | "forgotten", "updatedAt": … } ] }
```
- `assistantTurns`:手机单独交一轮(只带这一组,另三组为空)。老版本的前门不认识它、应答里没有这一组:手机当没交成,下次再交,不算出错。
  电脑照 records.md §5a 判定它是否碰到忘掉的时间段(`forgotten`),收下时把它那一天记成要重写笔记。电脑不产生这种记录,不经 §4c 回到手机。
- `updatedAt` 新的为准(`stale` = 电脑上的更新,手机这一版不用了);墓碑也是一个版本。
- 收到一条笔记:和它严格重叠的、生成的、不是墓碑的旧笔记删掉(规则 6;手机上的生成器换切法时就是这样删的,不留墓碑)。
- 自然键 `(kind, key)` 相同而 id 不同的页面:旧的那页拿掉。交上来的记录发出的链接整组替换。

## 4c. 取回电脑写的笔记和日摘要(v2,2026-12-10)

### `POST /v1/sync/pull`
```json
请求 → { "since": 0, "limit": 50 }
200  → { "notes": [ {整条笔记连同 items,样子和 /v1/sync/records 交上来的一样} ], "pages": [ {整页} ],
         "links": [ {这些页面发出的链接} ], "next": 128, "more": false }
```
- 电脑的归档里有一张变更表:电脑自己写了或改了一条笔记 / 一页,就记一个递增的序号。`since` = 手机上次拿到的 `next`,
  手机按电脑记(`store_meta` 里 `sync.pull.<电脑 id>`);抹掉手机上的记录时这个序号留着,不然会把电脑写的又下回来。
- 只给**电脑自己写的**(手机交上来的手机已经有了)。写完后又不在了的(被换掉、被忘掉)跳过;手机上那份由"换掉重叠的生成的笔记"的规则管。
- 是文字,和交文字一样看网络(按流量计费的网络上要设置里允许才取)。旧版前门答 `404`,手机当没有这一步。
- 手机收下的规则见 records.md §6。

## 4b. 只读的记录工具:在电脑上的全部记录里找材料(v2,2026-12-10)

和手机端 `ask/AskTools.kt` 同一套工具、同样的上限(QA-9、SAFE-2):全是 `POST`、都要设备钥匙、**只读**,绑死在钥匙认出的那个成员的归档上。
这个成员还没同步过(电脑上没有归档)一律 `404 no_archive`,电脑不替人建空归档。电脑实现在 `companion/aac_companion/recordtools.py`。

**材料(excerpt)**:`{kind: sentence|item|note|day, startMs, endMs, text, label, ref, extra}`
- `ref`:原话 `<采集 id>:<相对开始 ms>`;条目 `<笔记 id>/<条目 id>`;笔记 = 笔记 id;日摘要 = 页面 id。
- 编号(S12、I3 …)、给模型看的说明文字都由手机定;电脑只回材料和数量。

| 端点 | 请求 | 回 |
|---|---|---|
| `/v1/records/search` | `{query, mode: ALL\|ANY\|LOOSE, fromMs, toMs, limit}` | `{excerpts, hits}`:原话带前后各 2 句(3 分钟内);日摘要只给前 600 字 |
| `/v1/records/notes` | `{fromMs, toMs, limit}` | `{excerpts, total}`:和这段时间有交集的笔记 |
| `/v1/records/items` | `{kind?, fromMs, toMs, limit}` | `{excerpts, total}`:待办 / 决定 / 人物 / 事实,用户删掉的不算 |
| `/v1/records/read` | `{kind, ref, startMs, endMs}` | `{excerpts}`;记录不在了 `410 gone` |
| `/v1/records/day` | `{date, fromMs, toMs}` | `{excerpts, digest: true}`,没有日摘要时 `{excerpts(那天的笔记), total, digest: false}` |
| `/v1/records/around` | `{kind, ref, atMs, windowMs ≤ 10 分钟}` | `{exists, sentences: [{ref, startMs, endMs, text}]}`:出处框用 |

- **分词和查询和手机一样**(中文逐字、长数字 6 位一组、整句问题拆成二字组);排序用 SQLite FTS5 的 bm25,和手机的打分相近,不完全一样。
- **电脑上的检索索引只在内存里**:归档里的字是加密的,分好词的原文不落盘。第一次查询时从归档解密建起来,之后随同步更新;忘掉一段后整个重建。
- 日志只记工具名、条数和用时。

**手机怎么用(`ask/HybridAskTools.kt`)**:时间轴在"电脑还没确认文字的采集里最早的开始时间"处切开,之前的问电脑(包括手机为了存储预算删掉的),
之后的问手机(正在录的、还没同步的)。只问同步时认下的那台电脑。电脑连不上或中途断了,这次对话整段只问手机,回答上写明
"只查了手机上有的"(STO-6)。出处来自电脑的,出处框向电脑要那一刻前后的原话。

## 4d. 电脑自己回答;网页访问的设置(v2,2026-12-10)

### `POST /v1/ask` — 在电脑上问(需钥匙)
`{question, conversation?, tz?}` → `{answer, found, citations[{number, handle, kind, startMs, endMs, text, label, ref}], unknownHandles, uncited, onlyAacSources, toolCalls, elapsedMs, coverage: "pc", conversation}`。
`kind` 是 `sentence`、`item`、`note`、`day`、`assistant`(AAC 自己以前在对话里说的话,CONV-7),编号的字母依次是 S、I、N、D、A;回答里方括号中的这些编号才算出处。`onlyAacSources`(2026-12-24 起):出处只有 `assistant` 这一种,页面上要标出来,它不能当依据。
问答的循环、工具、提示词(`protocol/prompts/aac-ask-N.txt`)和手机上一样;追问带上回的 `conversation`(只在电脑内存里,30 分钟不用就丢,忘掉、抹掉时也丢)。
没有归档 `409 no_archive`;没有模型 `503 no_model`;模型在外面、本人没允许 `503 no_model_allowed`(HH-6)。网页上的提问走同一个函数。

### `/v1/web/*` — 网页访问的凭据(需钥匙,**只有种类为手机的设备**能调,浏览器调不了:`403`)
- `POST /v1/web/status` → `{enabled, password, codesLeft, totp, browsers[{id, name, created, lastSeen}], log[{at, event, method, browser, source}]}`
- `POST /v1/web/set` `{enabled?, password?: {salt, kdf: {name: "pbkdf2-sha256", iter}, verifier}, codes?: [10 个 sha256 hex]}` → 同 status。
  `verifier` = SHA-256(HMAC-SHA256(PBKDF2(口令, salt, iter), "aac-web-login")),hex;口令本身不出手机。
  抄写码:20 个 Crockford base32 字符(19 个随机 + 1 个校验:`Σ(i+1)·值 mod 32`),散列 = SHA-256("aac-web-code:" + 规整后的码)。新的一组替换旧的一组。
- `POST /v1/web/totp/start` → `{secret, uri}`(RFC 6238,SHA-1,6 位,30 秒);`POST /v1/web/totp/confirm {code}` → `{ok}`;`POST /v1/web/totp/remove`
- `POST /v1/web/browsers/revoke {id}` → `{ok}`;`POST /v1/web/signout-all`

凭据存在 `data/web/<成员>.sealed`,用归档的主钥匙封着;日志里不出现口令、码、验证值和密钥。
网页本身是另一个只听 `127.0.0.1` 的端口(`AAC_COMPANION_WEB_PORT`,默认 8770,0 = 关),不走前门的钥匙,规则见 docs/household-design.md 13.4。

## 5. 错误约定
- `401` 鉴权失败(无/错 token;或 `/v1/pair` 错 PIN → `bad_pin`)。
- `403` `pairing_closed`:配对窗口未开(slice 3d-i;PC 端 `--pair` 重开)。
- `429` `locked`:PIN 连错锁定中(slice 3d-i;带 `Retry-After`)。
- `429` `busy`:电脑正忙,排队满了(总数或这个成员排的太多;带 `Retry-After` 秒数)。手机当作"过会儿再来",**不算失败**。
- `404` `not_found`:名单外的路径。
- `409` `no_person`:配对窗口对应的成员已经不在了。
- `503` `no_model`:这台电脑没配模型服务。
- `415` `bad_wav`:body 不是 WAV,或者不是 16 kHz 单声道 16 位。
- `413` `too_large`:音频太长(`/v1/transcribe` 最长 240 秒)。
- `503` `engine_unavailable`:转写没有能用的引擎(带 `reason`,见 `/v1/transcribe`);**不会**回占位的字。
- 错误体统一 `{ "error": "<code>", "detail": "<可选人读>" }`。

## 6. 后续(非 v1)
- **服务器持久实例 ID**:✅ **3a 已落地** —— daemon 首启生成 UUID 存 `data/instance.json`,进 mDNS TXT `id=` + `/health`/`/v1/pair` 响应;手机配对存下 `id`,发现列表按 `id` 识别「已配对」高亮。
  **3b ✅**:连接前按 `id` 校验 + 不符/不可达则按 `id` 重新 mDNS 解析当前 IP(只认身份不认 IP → 解 IP 漂移 + 防串台,见 tiered §5.1)。
- TLS:✅ **slice 4 已落地** —— 自签证书 + 配对 TOFU 抓指纹 pin(见 §1)。
- **已落地的还有**:3c PC_ONLY 档、3d-i 配对窗口/锁定、3d-ii 重转触发时机。
- **引擎/RAG 质量增量(ADR-019,未做)**:`/v1/transcribe` 加可选 `?quality=fast|accurate`(由手机 `RepassTrigger` 派生;PC 据此 × 语言 × 自身算力选引擎/模型档);
  配对或推送时手机下发 **hotword/context 列表**(用户人名/项目/术语,提实体准确度);回写携 **N-best**(供 GER)+ **说话人标签**(diarization 元数据,供 RAG)。引擎选择恒在 **PC 侧**(`lang` 仅作偏置,不硬切)。
- **几个人共用一台电脑(2026-12-09 定了方向;2026-12-10 做了第 1、2 段:成员、设备、钥匙、前门、whoami、排队,见 §3、§3a;每人的归档和同步,见 §4a;`/v1/ask` 未做)**:现在的 token 只带一个设备名,不知道是谁的;直连那边全机共用一把配对密钥。
  要改成:电脑上登记**成员**和**设备**,**每台设备一把钥匙**(局域网 / Tailscale / 公网 HTTPS 的 token 和直连的密钥都从它推出来),
  companion 是唯一的前门,从钥匙认出成员,只打开他的归档;开配对窗口时指定成员;加 `GET /v1/whoami`;
  电脑正忙时答 `429` + `Retry-After`(手机当作"过会儿再来",不算失败);各人直接问电脑 `POST /v1/ask`。
  到时候协议版本升到 2。设计和理由见 [`../docs/household-design.md`](../docs/household-design.md);需求是 `requirements.md` 的 HH-1 到 HH-11、QA-9。
- **忘掉的时间段要传到电脑(FGT-2,2026-12-10 做了,见 §4a `/v1/sync/forget`)**:手机上已经有记号表 `forgotten_spans`(只有起止时间,见 [`records.md`](records.md) §5a)。
  同步时手机把还没确认的记号发给电脑,电脑照同一张判定表删自己那份(音频、转写、笔记、索引,含备份里的,也含手机上已经没有的音频),
  之后不再接受落在这些时间段里的记录,删完回执,手机记 `syncedAt`。端点和回执的格式到做归档同步时一起定。
- **后续(未做)**:Opus 上传(省带宽)、增量/断点续传、批量结果拉取;回写 canonical 转写段(对齐 `TranscriptSegmentEntity`)+ 落盘文本 JSONL;撤销/重配对端点;`REMOTE_CA`/`TUNNEL` 异地端点(internet HTTPS / 隧道,见 §5.2)。
