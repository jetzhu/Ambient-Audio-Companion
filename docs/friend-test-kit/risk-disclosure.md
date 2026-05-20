# AAC v0.1 风险披露清单

> 这是 jet 给朋友测试者 + 自己 review 用的内部清单。**比同意书更技术**,列出已知风险/限制/坑。同意书是这份的浓缩版。

## 1. 隐私边界

| 数据 | 哪里存 | 出不出设备 |
|---|---|---|
| 原始音频(加密 .opus.enc) | App 内部存储,AES-256-GCM 加密 | **不出** |
| Whisper 转写文本 | Room 数据库(明文,但只 App 自己能访问) | **不出** |
| Claude API key | EncryptedSharedPreferences(Keystore-backed) | **不出** |
| **Claude 问答** | 用户主动点"问"时,所选时间窗内的**全部转写文本**作 system prompt | **出** — 发到 Anthropic 服务器 |
| App 崩溃日志 | Android logcat | 不主动上传,但 Google Play Services 可能(我们没装,但 OEM 系统层可能有) |

**Anthropic 的 ZDR(Zero Data Retention)**:默认 30 天后删除,但理论上你的话已经过他们服务器。商业级隐私不应宣称"零外泄"。

## 2. 法律/伦理风险

- **后台连续录音 = 录到他人对话**。这些人没机会同意。
- 中国 PIPL、美国某些州的"双方同意法"、欧盟 GDPR — 录他人对话**未经同意**可能违法。
- AAC 没在以上任何司法辖区做合规审查。**任何法律责任在使用者**。
- 我的对策(只是建议,不能替代法律意见):
  - 开录前告知身边人
  - 敏感场合(医疗、心理咨询、商业谈判)关掉
  - 不要给孩子戴录音设备

## 3. 设备兼容性

- **测试**:Pixel 6a (Tensor G1, Android 15)
- **未测**:Huawei Nova 9、Samsung S21/S26、Xiaomi、Oppo、Vivo 等
- **国产 ROM 杀后台**:EMUI/MIUI/ColorOS 等可能在熄屏几分钟后杀掉前台 service,导致录音中断。需要用户**手动加入电池白名单**(详见 installation-guide)。
- **MIC 抢占**:其他 app(微信语音、Zoom、抖音直播)可能抢 MIC,AAC 录不到内容。来电期间 MIC 给 telephony,AAC 录到 silence/garbage。**当前 v0.1 不处理来电暂停**(已知 bug,backlog)。

## 4. 转写质量

- **模型**:Whisper.cpp `ggml-base-q5_1.bin` 多语言量化版,~57MB
- **中文字错率**:5-15%(同音错字常见,例如 "汲取"→"急取"、"地域"→"地狱")
- **英文字错率**:1-5%
- **跨语言切换边界**:同一片切片(默认 3 分钟)内中英文切换时,某些 batch 可能用错语言转写,**典型 ~10-15% 内容质量下降或丢失**
- **背景噪声**:VAD(Voice Activity Detection)在嘈杂环境(地铁、餐厅)误判,可能漏掉部分语音
- **专业术语**:医学/法律/技术名词识别率低,模型没专门训练
- **方言**:普通话以外的方言(粤、闽、川等)效果未测,预期差

## 5. 资源占用

- **存储**:每小时录音 ~30 MB 加密文件。24h 持续录约 720 MB。模型 + APK 一次性 ~120 MB。**不主动清理旧文件**(backlog)。
- **CPU**:转写时 2 个大核 100%,持续 ~30s/分钟录音(后台 Whisper.cpp)
- **电池**:Pixel 6a 24h 连续录 + 转写约消耗 30-40% 电(对比纯 idle ~10%)
- **发热**:连续转写 30+ 分钟手机会明显温热

## 6. 安全限制

- **加密文件密钥在 Keystore**:Android Keystore 受 hardware-backed 保护,但**没和用户口令绑定**。如果设备 root + 攻击者拿到 Keystore handle,理论可读 — 但这是普遍 Android 限制,不是 AAC 特殊弱点。
- **没做证书 pinning**:Claude API 请求依赖系统 CA。中间人攻击理论可行(但攻击者需要装恶意根证书才能 MITM)
- **没做请求签名**:Anthropic API 用 API key 鉴权,key 在 EncryptedSharedPreferences,卸载/清除 App 即销毁

## 7. v0.1 已知 bug / 限制(backlog 项)

| 项 | 当前状态 |
|---|---|
| 通话期间录音浪费空间 | **v0.2 已处理** — 来电自动暂停,挂断恢复(需 READ_PHONE_STATE 授权) |
| 国产 ROM 电池白名单引导 | 没处理 |
| 旧加密文件自动清理 | 没处理 |
| Whisper 跨语言 batch 边界丢失 | 部分修复(per-batch detect + 双跑) |
| 错音/同音字校正 | 没做(需要后处理) |
| 数据导出加密 | 当前导出是明文 .txt(便于阅读)— **不要发到不信任的渠道** |
| 多用户/多账号 | v0.1 没做(玩具版单用户) |

## 8. 退出 / 数据删除

- **删 App**:所有加密文件 + Room 数据库 + Keystore key 一并销毁,**不可恢复**
- **设置 → 清除 API 凭据**:只删 Claude key,录音/转写保留
- **设置 → 导出转写**(v0.1 加):导出 .txt 给 jet 反馈用,用户主动选择发不发

---

**更新历史**:
- 2026-05-18 v0.1 首版(jet)
- 2026-05-20 v0.2:加 Qwen3-ASR 离线重转(可选,需手动 adb push 1.35GB 模型 + 设备
  idle 时跑,长会议 thermal RTF 5+)、来电监听自动暂停录音、模型字错率提升至 Qwen
  能达 ~0(中文/英文/混杂)
