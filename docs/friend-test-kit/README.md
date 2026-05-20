# AAC 朋友测试套件

发给 5-10 个朋友 sideload 用的文档包。**v0.2(2026-05-20 后)**。

## 给朋友看的(按顺序读)

1. **[consent-form.md](consent-form.md)** — 用户同意书。**先读这个**,理解 App 会/不会做什么
2. **[installation-guide.md](installation-guide.md)** — 一步步装机,5-10 分钟
3. **[feedback-template.md](feedback-template.md)** — 用一阵子后填这个发回 jet

## 给 jet 自己看的(内部参考)

- **[risk-disclosure.md](risk-disclosure.md)** — 风险/限制清单,比同意书更技术

## v0.2 新功能(v0.1 之后加的)

- **来电监听**:通话开始自动暂停录音,挂断自动恢复(隐私 + 防录对方)
- **暂停/恢复**:主屏点 ⏸ 按钮可暂停 N 分钟(默认 10),点 −N 可缩短
- **Qwen 离线重转(可选高级)**:Whisper 转出文字后,高质量模型 Qwen3-ASR
  可在设备 idle 时重转提升质量。需要 adb push 1.35GB 模型,不是默认。
- **设备能力自动推荐**:首启动据 SOC 推荐主模型(Pixel 8+ / SD 8 Gen 2+ /
  天玑 9300+ 用 Qwen,中低端用 Whisper),Settings 可手动覆盖或跑 Benchmark
  精准测一遍 RTF。
