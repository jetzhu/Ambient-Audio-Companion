# AAC 同步协议 v1(手机 ↔ PC companion)

> 单一真相源。手机端(Kotlin)与 PC companion(Python)照同一份实现。
> 改契约 = 改这里 + 一次原子提交同时改两端(ADR-014)。
> 状态:**v1 = 最小同步 POC**(配对 + 推音频切片 + 回写转写)。TLS、增量同步、artifact 批量拉取见「后续」。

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
  - `v=1`          协议版本
  - `name=<标签>`   companion 友好名(给手机配对界面显示)
  - `engine=<id>`  当前转写引擎(`stub` / `faster-whisper`)
  - `id=<uuid>`    服务器持久实例 ID(slice 3a;只认身份不认 IP — 手机配对存下,据此识别「已配对」+ 按 id 重解析,见 tiered §5.1)
- 手机扫到后,用解析出的 `host:port` 走下面的 HTTP API。

## 3. 鉴权

- 配对成功后 companion 下发 **bearer token**;除 `/health` 与 `/v1/pair` 外所有端点必须带
  `Authorization: Bearer <token>`。
- token 不过期(POC);撤销 = companion 侧删 `data/paired.json` 条目(后续做撤销端点)。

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
companion 启动时生成/打印一个 6 位 PIN;手机配对时必须出示。
```json
请求 → { "device_name": "Pixel 6a", "pin": "123456" }
200  → { "token": "<opaque-bearer>", "companion_name": "Jet-PC", "protocol": 1, "id": "<uuid hex>", "cert_fp": "<sha256 hex>" }
401  → { "error": "bad_pin" }
```
- 配对态持久化到 `data/paired.json`(gitignore)。同一设备重复配对 = 重新下发 token。

### `POST /v1/transcribe?lang=auto` — 转写一段音频(需 token)
镜像 `CloudSttProvider.transcribe`。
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

## 5. 错误约定
- `401` 鉴权失败(无/错 token;或 `/v1/pair` 错 PIN → `bad_pin`)。
- `403` `pairing_closed`:配对窗口未开(slice 3d-i;PC 端 `--pair` 重开)。
- `429` `locked`:PIN 连错锁定中(slice 3d-i;带 `Retry-After`)。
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
- **几个人共用一台电脑(2026-12-09 定了方向,未做)**:现在的 token 只带一个设备名,不知道是谁的;直连那边全机共用一把配对密钥。
  要改成:电脑上登记**成员**和**设备**,**每台设备一把钥匙**(局域网 / Tailscale / 公网 HTTPS 的 token 和直连的密钥都从它推出来),
  companion 是唯一的前门,从钥匙认出成员,只打开他的归档;开配对窗口时指定成员;加 `GET /v1/whoami`;
  电脑正忙时答 `429` + `Retry-After`(手机当作"过会儿再来",不算失败);各人直接问电脑 `POST /v1/ask`。
  到时候协议版本升到 2。设计和理由见 [`../docs/household-design.md`](../docs/household-design.md);需求是 `requirements.md` 的 HH-1 到 HH-11、QA-9。
- **忘掉的时间段要传到电脑(FGT-2,未做;等电脑有了归档)**:手机上已经有记号表 `forgotten_spans`(只有起止时间,见 [`records.md`](records.md) §5a)。
  同步时手机把还没确认的记号发给电脑,电脑照同一张判定表删自己那份(音频、转写、笔记、索引,含备份里的,也含手机上已经没有的音频),
  之后不再接受落在这些时间段里的记录,删完回执,手机记 `syncedAt`。端点和回执的格式到做归档同步时一起定。
- **后续(未做)**:Opus 上传(省带宽)、增量/断点续传、批量结果拉取;回写 canonical 转写段(对齐 `TranscriptSegmentEntity`)+ 落盘文本 JSONL;撤销/重配对端点;`REMOTE_CA`/`TUNNEL` 异地端点(internet HTTPS / 隧道,见 §5.2)。
