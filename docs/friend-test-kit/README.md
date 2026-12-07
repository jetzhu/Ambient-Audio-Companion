# AAC 邀请试用套件

发给受邀试用者 sideload 用的文档包。AAC 是**邀请制原型**,只给家人和很亲近的朋友。

对应 App **v0.4.5 及之后**(2026-12-07 更新)。

## 给试用者看的(按顺序读)

1. **[consent-form.md](consent-form.md)**:同意书。**先读这个**,理解 App 会做什么、数据会去哪儿
2. **[installation-guide.md](installation-guide.md)**:一步步装机
3. **[feedback-template.md](feedback-template.md)**:用一阵子后填这个发回 jet

## 给 jet 自己看的(内部参考)

- **[risk-disclosure.md](risk-disclosure.md)**:风险/限制清单,比同意书更技术

## 改同意内容时

数据去向或风险有实质变化时,三处一起改:

1. `consent-form.md` 和 `risk-disclosure.md`
2. App 内同意屏的文案(`consent_*` 字符串,中英两份)
3. `ApiKeyStore.CONSENT_VERSION` +1,让已同意的用户重新确认

## 现在的 App 能做什么(v0.4.5)

- **录音**:后台连续录音,加密保存;通话自动暂停;可定时暂停,也可以用语音说"暂停十分钟"
- **实时转写**:手机上离线完成,中英双语
- **用途预设**:纯本地隐私 / 极速 / 最高质量 / 最省 / 仅文字,一键套用;也可以逐项自定义
- **高质量重转**(可选):端侧 Qwen、云端,或你自己的电脑
- **翻译**(可选):端侧 ML Kit 或云端 AI
- **近端电脑**(可选):在自己电脑上跑一个小服务,手机配对后把重活交给它
- **问答**:选时间窗,向云端 AI 提问
