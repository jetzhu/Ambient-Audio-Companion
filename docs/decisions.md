# 决策日志(ADR-style)

## ADR-001:选 Kotlin + Compose
- **日期**:2026-05-17
- **决策**:用 Kotlin 而非 Java,UI 用 Jetpack Compose 而非 XML
- **理由**:现代 Android 标准;AI 辅助生成代码时 Kotlin/Compose 表达力更强
- **替代方案**:React Native(被否,性能 + 后台服务复杂度高)

## ADR-002:录音用 MediaRecorder + Opus
- **日期**:2026-05-17
- **决策**:直接用系统 MediaRecorder API + Opus 编码
- **理由**:省电、原生支持、压缩率好(~64kbps 即可)
- **替代方案**:AudioRecord + 自己编码(更灵活但工作量大 3 倍)

## ADR-003:STT 用端侧 Whisper.cpp
- **日期**:2026-05-17
- **决策**:端侧 Whisper.cpp 作为 v0.1 主路径
- **理由**:用户(jet)明确要求隐私一致性;Huawei Nova 9 没 GMS 也能跑
- **代价**:JNI 集成耗时 1-2 周;模型文件占空间(~140MB)
- **抽象层**:通过 `SttProvider` 接口预留,方便切换

## ADR-004:查询用 Claude API
- **日期**:2026-05-17
- **决策**:用 Anthropic API(Claude)做问答
- **理由**:jet 已有账号;ZDR 默认行为;中英文都好
- **未来**:通过 `LLMProvider` 接口(v0.2 引入)可切换

## ADR-005:单 Activity + Foreground Service
- **日期**:2026-05-17
- **决策**:标准 Android 架构
- **理由**:v0.1 范围简单,过度架构(DI/Clean Architecture/MVI)反而拖慢
- **复杂度上限**:当代码量超过 5000 行时重新评估
