# AAC 同步协议 v2(手机 ↔ PC companion)

> 单一真相源。手机端(Kotlin)与 PC companion(Python)照同一份实现。
> 改契约 = 改这里 + 一次原子提交同时改两端(ADR-014)。
> 状态:**v1 = 最小同步 POC**(配对 + 推音频切片 + 回写转写)。**v2(2026-12-10,构建顺序第 4 步第 1 段)**:几个人共用一台电脑 ——
> 成员和设备、每台设备一把钥匙、前门(§3、§3a)、`whoami`、排队和 `429 busy`、模型请求经前门转。归档和同步还没有(第 4 步后几段)。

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
  - `engine=<id>`  当前转写引擎(`stub` / `faster-whisper`)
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
  "engine": "stub",          // 或 "faster-whisper"
  "ready": true,             // 引擎已就绪可接活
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
镜像 `CloudSttProvider.transcribe`。经**排队**做:`priority` = `live`(有人在等,最先)/ `fresh`(默认)/ `bulk`(补旧的,最后);
同一档里按成员轮流,不是先到先得。排满了答 `429 busy` + `Retry-After`(§5)。
```
请求 body: <WAV 字节>   Content-Type: application/octet-stream
200 → {
  "text": "转写出来的整段文本",
  "lang": "zh",            // 检测/使用的语言
  "duration_ms": 4200,     // 音频时长
  "engine": "faster-whisper"
}
```

### `POST /v1/transcribe-translate?lang=auto&target=en` — 一次调用转写+翻译(需 token)
镜像 `CloudSttProvider.transcribeAndTranslate`。
```
请求 body: <WAV 字节>
200 → {
  "original": "转写原文",
  "translated": "translated text",  // 无翻译引擎时为 null,手机端再走文本翻译
  "lang": "zh",
  "engine": "faster-whisper"
}
```
- POC:companion 暂无本地翻译引擎时 `translated=null`(语义同手机端 DashScope 档:只转写)。
  本地 LLM 翻译是 companion 后续能力(tiered §1 阶段 4 的 💻 格子)。
- 同样经排队,同样收 `priority`。

### `POST /v1/chat/completions`(以及 `/v1/completions`、`/v1/models`、`/v1/embeddings`)— 转给本机的模型服务(需 token)
OpenAI 兼容。前门认出设备后原样转给 `AAC_COMPANION_MODEL_UPSTREAM`(可带 `AAC_COMPANION_MODEL_KEY`),应答流式传回。
设备的 `Authorization` 和身份头**不往模型服务传**。名单外的 `/v1/` 路径答 `404`;没配模型服务答 `503 no_model`。

## 5. 错误约定
- `401` 鉴权失败(无/错 token;或 `/v1/pair` 错 PIN → `bad_pin`)。
- `403` `pairing_closed`:配对窗口未开(slice 3d-i;PC 端 `--pair` 重开)。
- `429` `locked`:PIN 连错锁定中(slice 3d-i;带 `Retry-After`)。
- `429` `busy`:电脑正忙,排队满了(总数或这个成员排的太多;带 `Retry-After` 秒数)。手机当作"过会儿再来",**不算失败**。
- `404` `not_found`:名单外的路径。
- `409` `no_person`:配对窗口对应的成员已经不在了。
- `503` `no_model`:这台电脑没配模型服务。
- `415` body 不是合法 WAV。
- `503` 引擎未就绪(模型加载中)。
- 错误体统一 `{ "error": "<code>", "detail": "<可选人读>" }`。

## 6. 后续(非 v1)
- **服务器持久实例 ID**:✅ **3a 已落地** —— daemon 首启生成 UUID 存 `data/instance.json`,进 mDNS TXT `id=` + `/health`/`/v1/pair` 响应;手机配对存下 `id`,发现列表按 `id` 识别「已配对」高亮。
  **3b ✅**:连接前按 `id` 校验 + 不符/不可达则按 `id` 重新 mDNS 解析当前 IP(只认身份不认 IP → 解 IP 漂移 + 防串台,见 tiered §5.1)。
- TLS:✅ **slice 4 已落地** —— 自签证书 + 配对 TOFU 抓指纹 pin(见 §1)。
- **已落地的还有**:3c PC_ONLY 档、3d-i 配对窗口/锁定、3d-ii 重转触发时机。
- **引擎/RAG 质量增量(ADR-019,未做)**:`/v1/transcribe` 加可选 `?quality=fast|accurate`(由手机 `RepassTrigger` 派生;PC 据此 × 语言 × 自身算力选引擎/模型档);
  配对或推送时手机下发 **hotword/context 列表**(用户人名/项目/术语,提实体准确度);回写携 **N-best**(供 GER)+ **说话人标签**(diarization 元数据,供 RAG)。引擎选择恒在 **PC 侧**(`lang` 仅作偏置,不硬切)。
- **几个人共用一台电脑(2026-12-09 定了方向;2026-12-10 做了第 1 段:成员、设备、钥匙、前门、whoami、排队,见 §3、§3a;归档、`/v1/ask` 未做)**:现在的 token 只带一个设备名,不知道是谁的;直连那边全机共用一把配对密钥。
  要改成:电脑上登记**成员**和**设备**,**每台设备一把钥匙**(局域网 / Tailscale / 公网 HTTPS 的 token 和直连的密钥都从它推出来),
  companion 是唯一的前门,从钥匙认出成员,只打开他的归档;开配对窗口时指定成员;加 `GET /v1/whoami`;
  电脑正忙时答 `429` + `Retry-After`(手机当作"过会儿再来",不算失败);各人直接问电脑 `POST /v1/ask`。
  到时候协议版本升到 2。设计和理由见 [`../docs/household-design.md`](../docs/household-design.md);需求是 `requirements.md` 的 HH-1 到 HH-11、QA-9。
- **忘掉的时间段要传到电脑(FGT-2,未做;等电脑有了归档)**:手机上已经有记号表 `forgotten_spans`(只有起止时间,见 [`records.md`](records.md) §5a)。
  同步时手机把还没确认的记号发给电脑,电脑照同一张判定表删自己那份(音频、转写、笔记、索引,含备份里的,也含手机上已经没有的音频),
  之后不再接受落在这些时间段里的记录,删完回执,手机记 `syncedAt`。端点和回执的格式到做归档同步时一起定。
- **后续(未做)**:Opus 上传(省带宽)、增量/断点续传、批量结果拉取;回写 canonical 转写段(对齐 `TranscriptSegmentEntity`)+ 落盘文本 JSONL;撤销/重配对端点;`REMOTE_CA`/`TUNNEL` 异地端点(internet HTTPS / 隧道,见 §5.2)。
