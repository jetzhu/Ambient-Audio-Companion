# AAC 同步协议(语言中立契约)

> **v1 已落地**:见 [`sync-protocol.md`](./sync-protocol.md)(最小同步 POC — 配对 + 推音频 + 回写转写)。
> **记录模型 v1**:见 [`records.md`](./records.md)(四层记录:采集 / 转写 / 笔记 / 页面,以及链接和规则;手机端已实现,PC 端未实现)。
> 设计背景见 [`../docs/tiered-architecture.md`](../docs/tiered-architecture.md)(ADR-013)。
> **语音服务**(2026-12-12,S4):见 [`speech-protocol.md`](./speech-protocol.md)(电脑上的前门 ↔ 本机语音节点,不封的那一半)。

手机端(Kotlin)与 PC companion(Python)之间的**单一真相源**:同步 API 规格 + artifact 数据格式。
两端照同一份实现,改契约 = 改这里 + 一次原子提交改两端,避免飘移(这是用 monorepo 的核心理由)。

## 计划内容
- **同步 API 规格**(OpenAPI 或 markdown):配对、推送音频切片、回写转写段、拉取结果等端点。
- **artifact JSON schema**:
  - 加密音频切片元数据
  - 转写段(canonical,见 `TranscriptSegmentEntity`)
  - 落盘文本文件格式(纯文本 / JSONL)
- 以后可由 schema 生成两端类型。

## 现状
- **v1**(`sync-protocol.md`)已定:配对、`/v1/transcribe`、`/v1/transcribe-translate`(镜像 `CloudSttProvider`)。
  companion 侧已实现并冒烟通过(`companion/` slice 1)。手机侧 `PcCompanionSttProvider` 也已实现(app v0.4.x)。
- **记录模型**(`records.md`,2026-12-07)已定:笔记、页面、链接的字段和规则。手机端已实现(数据库 v5),PC 端待做。
- 待补:记录的同步协议(`records.md` §6 列了留给它的问题)。
- 待补(2026-12-09 定了方向,没做):**几个人共用一台电脑**——成员、设备、每台设备一把钥匙、每人一份归档、各人直接问电脑(`POST /v1/ask`)。设计在 [`../docs/household-design.md`](../docs/household-design.md),它的第 15 节列了到时候要写进这个目录的契约。
- 待补:回写 canonical 转写段(对齐 `TranscriptSegmentEntity`)+ 落盘文本文件 JSONL + 增量同步。
