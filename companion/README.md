# AAC PC Companion(近端服务器)

> 🚧 占位 / 尚未实现。设计见 [`../docs/tiered-architecture.md`](../docs/tiered-architecture.md)(ADR-013)。

跑在用户**个人电脑**上的近端服务,承接手机外包来的重活:高质量 STT 重转、翻译、文本分析、
RAG / LLM-Wiki 构建、本地 LLM 问答。完全由用户控制 → 隐私;无功耗限制 + 可跑大模型 → 准确;
不花 token → 省钱。

## 技术选型(已定)
- **语言**:Python(ML/STT/LLM 生态最全,起步快)。
- **发现/连接**:LAN 上 mDNS 发现 + HTTPS / 局域网直连;手机**配对一次**。
- **首版 = 最小同步 POC**:手机推加密音频切片 → companion 转写 → 回写转写段。
- **后期**:internet 上的 HTTPS 连接(异地用自己的 PC)。

## 同步触发(现阶段)
仅 **Wi-Fi + 充电** 时自动(手机侧策略)。配好 HTTPS 后再加手动 / 随时自动选项。

## 协议
与手机端共享的同步契约见 [`../protocol/`](../protocol/)(语言中立,两端照同一份实现)。

## 版本
独立版本线:`companion-vX.Y.Z`(手机 app 是 `vX.Y.Z`)。
