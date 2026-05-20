# Session Notes — Qwen3-ASR 集成 (2026-05-19)

## 主要成果

1. **Qwen3-ASR-0.6B 端侧集成完成**:`libqwen_asr_native.so` 独立 .so,JNI 桥镜像 Whisper 模式,Settings UI 支持主/离线模型双选
2. **质量验证**: Qwen 中英文 WER ~0,碾压 Whisper base-q5_1 的 ~30% 错字率
3. **性能验证**: 单段测试 RTF 1.05(等于 standalone CLI),Tensor G1 threads=2 + URGENT_AUDIO 最优
4. **长会议局限发现**: 30 min 连续录音 + Qwen 主转写,~1 min 后热限频 RTF 0.92→1.55,跟不上录音

## Commit 历史(已 push)

- `c7c2f2e` export_wav debug action — 加密录音解密导出 WAV
- `fb4a6f2` Qwen3-ASR-0.6B 端侧集成 + Settings 双模型切换
- `a1603fa` Scheduler URGENT_AUDIO + set_primary_qwen/whisper debug actions

## 关键技术决策

### Whisper vs Qwen 比较矩阵

| 指标 | Whisper base-q5_1 | Qwen3-ASR-0.6B Q8_0 |
|---|---|---|
| 模型大小 | 57 MB | 1.35 GB |
| 中文 WER(朗读测试) | ~30% | ~0 |
| 英文 WER(同测试) | ~25% | ~0 |
| 短录音 RTF | 0.5 | 1.05 |
| 长会议 RTF(热限频后) | 0.5-0.8 | **1.55** |
| 内存 | ~200 MB | ~1.5 GB |
| 集成成本 | 已上线 | 新增 .so 9.4MB |

### 关键修复 / 陷阱

1. **大核 pin**: `THREAD_PRIORITY_URGENT_AUDIO` 让 ML worker 线程被调到 Tensor G1 X1/A76 大核,否则 RTF 慢 8x(被调 A55)
2. **进程冻结**: Activity finish + 无 FGS = 10 秒后 cgroup-freeze,长 ML 推理被挂起。`test_qwen` action 不 finish() Activity
3. **NDK 交叉编译**: qwen3-asr.cpp CMakeLists patch 三处 — 去 `-march=native`、`GGML_BUILD_DIR` 可覆盖、ggml cache vars 必须 set 在 add_subdirectory 前
4. **独立 .so**: Whisper(ggml 1.7.4)和 Qwen(ggml 0.9.5+)各自静态链 ggml,符号隔离避免冲突

### 模型分发

Qwen 1.35GB 不打包 APK,放 `externalFilesDir/models/qwen3-asr-0.6b-q8_0.gguf`,adb push 进设备。Settings 检测模型不存在时 RadioButton disabled + 红字提示。

## 30 分钟实测数据

- skin_therm1: 43.7°C → 45.9°C peak @ 17min(Tensor G1 节流线 ~46°C)
- 65 个 VAD batch,全部成功,无 OOM/freeze/kill
- RTF 曲线: 头 1 min 0.91-0.97 → 1-3 min 跳变到 1.5 → 3-30 min 稳定 1.5-1.7
- Backlog: 30 min 录音累计 16.5 min 未转写,停录后 25 min 才能清完

## 修正后的 ship 策略

**默认配置(朋友测试包)**:
- 主模型:Whisper base-q5_1 (实时 + 低功耗 + 不发热)
- 离线重转:Qwen 0.6B (录完 + 充电 + idle 触发,WorkManager 跑)
- Settings 允许用户在高配设备 / 短录音场景手动选 Qwen 主

**Qwen 主仅推荐于**:短录音(< 5 min)、平板、未来 Pixel 9+ 高散热设备

## 下次 session 优先序

1. **#56 离线 Qwen 重转 pipeline** — audio quality score + WorkManager + UI 双版本展示
2. **#45 来电监听** — TelephonyCallback + 自动暂停/恢复
3. **#46 实测全套** — 朋友测试套件最终验收
