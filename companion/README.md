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

## 状态(slice 进度)— **全部完成**(详见 docs/tiered-architecture.md §5 / ADR-018)
- **slice 1 ✅**:协议 v1 + daemon(mDNS 广播 + 一次性配对 + stub/faster-whisper 引擎)。
- **slice 2 ✅**:手机端 `PcCompanionSttProvider`(镜像 `CloudSttProvider`)+ mDNS 发现 + 配对 UI。
- **slice 3 ✅**:实例 ID 绑定 + 按 id 校验/重解析(IP 漂移自愈)+ `OfflineSttModel.PC_ONLY` + PIN 加固(配对窗口/锁定)+ 重转触发时机(尽快/Wi-Fi+充电/手动)+ 立即重转。
- **slice 4 ✅**:**自签 HTTPS + 配对 TOFU 指纹 pin**(分层信任 §5.2 的 `LAN_SELFSIGNED`);明文已彻底关闭。

> ⚠️ 配对窗口默认关闭:首启(无配对设备)自动开 5 分钟;之后要新配对用 **`python -m aac_companion --pair`** 重开。

## 版本
独立版本线:`companion-vX.Y.Z`(手机 app 是 `vX.Y.Z`)。slice 1 = `companion-v0.1.0`;slice 2–4 = `companion-v0.2.0`(tag 已打)。
