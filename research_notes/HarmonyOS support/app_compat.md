# Can AAC (Android app) run on Huawei phones? — compatibility by HarmonyOS version

Researched 2026-12-12 from public web sources (no device tests). Labels:
**[V]** verified in a cited source (official doc, source code, or several consistent reports);
**[R]** reported by one secondary source only; **[I]** my inference, not checked.
TTS details are in the sibling note `tts_options.md`; this note covers the whole app.

## 1. Short answer

| Huawei software | Runs the APK? | What to expect |
|---|---|---|
| HarmonyOS 2 / 3 / 4.0 / 4.2 / 4.3 (China; Android-compatible) | **Yes** | Works like a no-Google Android phone. You have to change Huawei's battery settings by hand (应用启动管理). ML Kit translation and Google on-device speech recognition don't work. |
| EMUI 12–15 (global, Android 12 base) and EMUI 16 (global Pura 90s, AOSP 16) | **Yes** | Same as above (no Google services). |
| HarmonyOS NEXT = HarmonyOS 5 / 5.1 / 6 / 6.1 / 7 (China) | **No (not natively)** | Only through the 卓易通 / 出境易 container, which isn't suitable for all-day background recording (see §4), or through a native ArkTS port (§5). |

minSdk 29 / targetSdk 34 (app/build.gradle.kts) and arm64-v8a-only native libraries are both fine on Huawei's Android-based builds **[I]** (all recent Huawei phones are arm64).

## 2. Which phones run which version (late 2026)

- HarmonyOS 1–4 are Android-based (AOSP userland + Huawei layer). HarmonyOS 5 (NEXT) has no AOSP code and doesn't run Android apps **[V]** (https://en.wikipedia.org/wiki/HarmonyOS_5, https://technode.com/2026/11/16/huaweis-native-harmonyos-tops-100-million-installations-third-party-tracker-estimates/).
- **China**: the HarmonyOS 6.1 and 7 upgrade lists cover only Mate 60/70/80, Mate X5/X6/X7/XT/XTs, Pura 70/80/90/X/X Max, Pocket 2, nova 12–16/Flip, and 畅享 90/70X. The pages state they apply to mainland China only (not HK/Macau/TW) **[V]** (https://consumer.huawei.com/cn/support/harmonyos/models-6/, https://consumer.huawei.com/cn/support/harmonyos/models-7/). The upgrade is opt-in (设置 > 软件更新 > 升级尝鲜) **[V]** (https://consumer.huawei.com/cn/support/content/zh-cn16009316). Phones sold new in China since the Mate 70 (Nov 2024) ship with NEXT **[V]** (Wikipedia HarmonyOS 5).
- **Older China models stay on HarmonyOS 4.x and can still run APKs**: Mate 40, P40, Mate 30, Mate 50 and P60 are not on any 5/6/7 list as of Nov 2026, and Mate 50/P60 got 4.2.0.203 in Jan 2026. Huawei's He Gang said Mate 40 alone has ≥10M users **[R]** (https://post.smzdm.com/p/ae65olzk/).
- **Global**: phones sold outside China run EMUI on Android with no GMS. The global Pura 90s Pro / Pro Max (July 2026) ship **EMUI 16.0** **[V]**; "based on AOSP 16" is **unverified on check 2026-12-12** (Huawei's spec page says only "EMUI 16.0", Android Authority gives no base, GSMArena not readable); earlier global EMUI was on Android 12 **[R]** (https://consumer.huawei.com/ae-en/phones/pura90s-pro/specs/, https://www.androidauthority.com/huawei-pura-90s-pro-series-global-3686717/, GSMArena review https://www.gsmarena.com/huawei_pura_90s_pro_max-review-2983.php). HarmonyOS global pilots have been announced but have no dates **[R]** (https://www.androidheadlines.com/2026/10/huawei-just-revealed-its-plan-to-take-on-android-and-ios-worldwide.html).
- **Android API level of HarmonyOS 3/4**: I found no primary source. It is commonly said to be Android 12 (API 31) for HarmonyOS 3/4 and Android 10 for HarmonyOS 2 **[I]**. Check `Build.VERSION.SDK_INT` on a device. This matters for GoogleOnDeviceProvider, which needs API 33 (moot anyway without GMS).

### What share of Huawei phones still run APKs (late 2026)
- Native HarmonyOS 5/6/7: >100M devices (phones + tablets + PCs), announced 24 Nov 2026 **[V]** (https://www.xinhuanet.com/20261124/68842538167d4e59a875056d5eb885ad/c.html). A third-party tracker gives >100M installs **[V]** (technode).
- Older installed base: Richard Yu (Aug 2025) said "几个亿的存量用户" would upgrade to 5.0 gradually **[R]** (https://www.gamersky.com/tech/202508/1980588.shtml). The smzdm article estimates "数千万台" phones still on 4.x **[R]**.
- **Estimate [I]**: in China, perhaps half or more of in-use Huawei phones still run APK-capable HarmonyOS 2–4, but that share falls every month: all new China sales are NEXT, and the flagships of the last ~3 years (Mate 60+, Pura 70+, nova 12+) can upgrade. Outside China, 100% of Huawei phones run APKs (EMUI). Huawei publishes no 4.x-vs-NEXT split.

## 3. Android-compatible Huawei (HarmonyOS 2–4.x, EMUI 12–16): what breaks and what to set

### 3.1 Google-dependent parts of this app (from the code)
| Part | Code | Without GMS / in mainland China |
|---|---|---|
| ML Kit on-device translation (`com.google.mlkit:translate:17.0.3`) | `stt/TranslationManager.kt` (also imports `com.google.android.gms.tasks.Task`, which is a client library, not the GMS app) | Translation is a "dynamically downloaded" ML Kit API: models download on demand into app storage rather than through Play Services **[V]** (https://developers.google.cn/ml-kit/tips/installation-paths?hl=en). It may therefore work on global EMUI phones with Google servers reachable **[I]**. In mainland China the model download from Google servers is expected to fail **[I]**. Fallback: the existing CLAUDE/cloud translation backend, or a local translation model. Default is off, so low impact. |
| Google on-device STT (`SpeechRecognizer.createOnDeviceSpeechRecognizer`) | `stt/GoogleOnDeviceProvider.kt`, `GoogleLiveTranscriber.kt`, `SttTester.kt` | Unavailable: it needs Google's speech service + API 33. The code already checks `isOnDeviceRecognitionAvailable`, so it should just report "unavailable" **[I]**. Bundled sherpa-onnx / whisper.cpp / Qwen3-ASR are unaffected. |
| Firebase / play-services / FCM | none found | — |
| QR scanning | the app uses **zxing-android-embedded** (not CameraX) per build.gradle.kts | No GMS dependency **[I]**. |
| EncryptedSharedPreferences, Room, OkHttp + Conscrypt, WebRTC data channel, JobScheduler | — | AOSP/plain libraries, no GMS **[I]**. |
| Cloud APIs (Claude etc.) | — | Network reachability from mainland China is a separate issue, not a Huawei one. |
| TTS (`android.speech.tts.TextToSpeech`) | `converse/SpeechOut.kt` | The API exists. No Google TTS is preinstalled. Which Huawei engine and voices exist is unverified; see `tts_options.md`. |

### 3.2 Huawei background control (the real risk for all-day recording)
- **应用启动管理** (手机管家 or 设置 > 应用和服务 > 应用启动管理): turn off 自动管理, then turn on **允许自启动 / 允许关联启动 / 允许后台活动**. Huawei's own support pages give exactly these steps for apps whose background service stops working, for "HarmonyOS 5.0以下, EMUI" **[V]** (https://consumer.huawei.com/cn/support/content/zh-cn00445277/, https://consumer.huawei.com/cn/support/content/zh-cn15831372/). Automatic mode "blocks unnecessary launches" **[V]** (same page).
- **Boot start**: on Huawei the auto-start switch is off for most apps by default, so `BOOT_COMPLETED` never reaches the app until 允许自启动 is on **[R]** (https://help.aliyun.com/en/document_detail/44859.html; Startup manager in https://dontkillmyapp.com/huawei). An app that was force-stopped or never opened also gets no boot broadcast (AOSP rule) **[V]**.
- **Overlay ("Display over other apps")**: Huawei exposes 悬浮窗 under 设置 > 应用和服务 > 权限管理 **[V]** (zh-cn15831372). Whether Huawei additionally blocks background activity starts beyond AOSP rules is unknown **[I]**: test BootStartActivity. The fallback "tap-to-start" notification already exists.
- **Killers**: PowerGenie (EMUI 9+) kills non-whitelisted apps. HwPFWService kills apps holding wakelocks >60 min, unless the wakelock tag is on its list (the page names "LocationManagerService" and audio-related tags) **[V]** (https://dontkillmyapp.com/huawei; documented for EMUI 4–10, not confirmed for HarmonyOS 2–4).
- **Foreground service + microphone**: a microphone foreground service with a notification is the normal AOSP path and should work **[I]**. On HarmonyOS 4, expect "高耗电" warnings for continuous ASR **[I]**.
- **JobScheduler**: no Huawei-specific documentation found. Jobs of apps without 允许后台活动 are likely deferred or dropped **[I]**. Sync can also run from the recording foreground service while it is alive.
- **Battery optimisation**: also allow "Ignore battery optimisation" **[V]** (dontkillmyapp).
- **Installing the APK**: HarmonyOS 4.2 and earlier: exit 纯净模式 (设置 > 系统和更新 > 纯净模式) or allow external sources, then tap the APK **[R]** (https://blog.soarli.top/archives/996.html).
- **Upgrading to NEXT** later removes Android apps. Data migration from 5+ back to 4.x isn't supported **[V]** (Huawei support zh-cn16079092 via search). The owner's PC archive is the safe copy.

Suggested in-app work **[I]**: a Huawei onboarding card (detect `Build.MANUFACTURER == "HUAWEI"`) that deep-links to 应用启动管理, checks overlay and battery exemption, and says which three switches to turn on.

## 4. HarmonyOS NEXT (5/6/7): the Android containers

- **卓易通 (DroiTong, made by third party 卓易/Droi)** and **出境易 (Easy Abroad, for overseas/Google apps)** run Android apps in a container on the NEXT kernel's Linux-ABI layer (iSulad for 卓易通, LXC for 出境易). This is not a VM **[R]** (https://livinginharmony.substack.com/p/zhuo-yitong-honey-or-poison-of-the, https://blog.soarli.top/archives/996.html).
- Inside: an **Android 12** build with microG instead of GMS. "Notifications for many apps only appear when they're open". The container can't reach host files/photos. Only whitelisted apps can be installed from its store **[R]** (https://www.androidauthority.com/harmony-os-next-android-apps-3505588/, which covers 出境易).
- Sideloading an APK on NEXT: tap it and choose "使用卓易通打开". 纯净模式 may block it, and finance/social apps with native versions are blocked **[R]** (soarli; Baidu Wenku how-tos, low quality).
- Huawei treats 卓易通 as a third-party app (e.g. no priority notifications; Xiaoyi can only open/close its apps, HarmonyOS 6.0+) **[unverifiable on check 2026-12-12]**: https://consumer.huawei.com/cn/support/content/zh-cn16061985/ now returns "没有找到与搜索词匹配的结果".
- *Check note 2026-12-12*: the "Android 12 + microG, notifications only while open, whitelist" facts from Android Authority are about **出境易**, not 卓易通. The substack says 卓易通 uses iSulad and needs ~8 GB RAM, and gives no Android version for it.
- Resource cost: the container reportedly needs ~8 GB RAM, and heat and battery drain are common **[R]** (substack).
- **What I could NOT find for 卓易通/出境易**: whether an Android foreground service keeps running when the container is in the background, whether background microphone works, whether boot start works, and whether overlay or TTS engines exist inside. **[I]**: given the "notifications only while open" reports and NEXT's own rule that background recording without a declared continuous task gets the process killed (below), all-day background recording in the container should be assumed **not reliable** until tested on a device. Boot start is almost certainly unavailable, because the container itself is a user app.

## 5. HarmonyOS NEXT: a native port

### 5.1 Platform rules relevant to AAC (OpenHarmony docs, which HarmonyOS NEXT follows **[I]**)
- Apps moved to the background get suspended unless they use a sanctioned background task (短时 / 长时 / 延迟任务 / 代理提醒) **[V]** (https://github.com/openharmony/docs/blob/master/zh-cn/application-dev/task-management/background-task-overview.md).
- **长时任务 (continuous task) type `AUDIO_RECORDING` / `audioRecording`** is for "录音、录屏退后台". The task needs `ohos.permission.KEEP_BACKGROUND_RUNNING` (the microphone permission is needed for recording itself, not named by the task doc) and shows a notification; removing the notification stops the task. In the Stage model only a UIAbility can request it **[V]** (https://github.com/openharmony/docs/blob/master/zh-cn/application-dev/task-management/continuous-task.md; Huawei's own page of 2026-11-20 via mirror https://github.com/liasica/harmonyos-skills/blob/master/harmonyos/references/harmonyos-guides/continuous-task.md). *Corrected on check 2026-12-12: the doc does not say "foreground only"; it even suggests requesting in `onBackground`. Earlier text said two permissions and foreground-only.*
- **Conversation mode on NEXT [V, same doc]**: a task type that does not match what the app does gets it suspended or killed, so recording plus spoken replies in the background needs both types, or `MODE_AV_PLAYBACK_AND_RECORD` (API 22+).
- Runtime checks from the same doc **[V]**:
  - Recording in the background without the task gets the app **killed**. Huawei FAQ case: "后台非法录音" (https://developer.huawei.com/consumer/cn/doc/harmonyos-faqs/faq-stability-39).
  - A task type that doesn't match what the app does gets it suspended or killed.
  - **"若运行长时任务的进程后台负载持续高于所申请类型的典型负载 … 挂起或终止"**: continuous on-device ASR in the background may exceed the "typical load" of recording. This is a real risk. Mitigation **[I]**: record in the background, and transcribe in bursts or when charging or in the foreground.
- **Boot start**: static subscription to common events (the only way to be woken at boot) is "仅对系统应用开放", so third-party apps can't start at boot **[V]** (https://github.com/openharmony/docs/blob/master/zh-cn/application-dev/basic-services/common-event/common-event-static-subscription-sys.md). After a reboot the user must open the app.
- **No overlay trick**: floating windows need `ohos.permission.SYSTEM_FLOAT_WINDOW`, a different model **[R]**. It wouldn't help with boot anyway.
- JobScheduler maps to 延迟任务 (WorkScheduler), which the system schedules **[V]** (overview doc).

### 5.2 Native code
- **sherpa-onnx officially supports HarmonyOS** **[V]**:
  - repo `harmony-os/` with SherpaOnnxHar, StreamingAsr, VadAsr, Tts, SpeakerIdentification, SpeakerDiarization samples;
  - ohpm package `sherpa_onnx` (current 2.0.4, Apache-2.0), installed with `ohpm install sherpa_onnx`;
  - NAPI `.so` with ArkTS wrappers, ABIs arm64-v8a + x86_64;
  - samples use `runtimeOS: "HarmonyOS"`, `compatibleSdkVersion: 4.0.0(10)`;
  - the HAR exports OnlineRecognizer (streaming), OfflineRecognizer including **OfflineQwen3AsrModelConfig**, Whisper, SenseVoice, VAD (Silero/Ten), OfflineTts (VITS/Matcha/Kokoro…), punctuation and speaker embedding.
  
  *Check 2026-12-12*: `oh-package.json5` confirms `sherpa_onnx` 2.0.4, Apache-2.0; `Index.ets` exports OnlineRecognizer, OfflineRecognizer with OfflineQwen3AsrModelConfig and OfflineWhisperModelConfig, Vad, OfflineTts, and also **KeywordSpotter** (relevant to the hot word) **[V]**. The ABI list was not re-checked (the docs index page does not state it).
  Sources: https://github.com/k2-fsa/sherpa-onnx/tree/master/harmony-os, https://k2-fsa.github.io/sherpa/onnx/harmony-os/index.html, https://k2-fsa.github.io/sherpa/onnx/harmony-os/how-to-build-har.html, https://ohpm.openharmony.cn/#/cn/detail/sherpa_onnx. The docs show emulator runs and don't say which phones were tested.
- **whisper.cpp and the app's own qwen3-asr.cpp (ggml)** have no official OHOS port **[V: none found]**. They are plain C/C++ with CMake, so they should cross-compile with the OHOS NDK (clang + musl) behind a NAPI wrapper **[I]**. Qt's vcpkg OHOS toolchain is a reference: https://www.qt.io/zh-cn/blog/building-libraries-for-harmonyos-with-vcpkg. Using sherpa-onnx's Qwen3-ASR/Whisper support instead could avoid this porting work **[I]**.
- WebRTC needs an OHOS build (community guides exist, e.g. https://www.cnblogs.com/gccbuaa/p/19528923) **[R]**.

### 5.3 Rewrite map **[I]**
| Android piece | NEXT equivalent |
|---|---|
| Kotlin + Compose UI | ArkTS + ArkUI. Alternatively, a Kotlin/Native OHOS target via Tencent KuiklyBase/ovCompose (community beta 2026, not JetBrains-official) **[R]** (https://juejin.cn/post/7651954728705212422) |
| Foreground service (microphone) | UIAbility + continuous task AUDIO_RECORDING + AudioCapturer / OHAudio |
| BootReceiver + BootStartActivity | not possible; reminder notification instead |
| JobScheduler | WorkScheduler (延迟任务) |
| Room | relationalStore (SQLite) |
| EncryptedSharedPreferences / Keystore | HUKS + Preferences / Asset Store Kit |
| OkHttp + Conscrypt (hybrid PQ TLS) | @kit.NetworkKit http / RCP. PQ-hybrid TLS support unknown **[I]**; could need a bundled TLS library via NAPI |
| ML Kit translate | Huawei/Core AI translation kits or a local model |
| android.speech.tts | Core Speech Kit textToSpeech (offline, zh + "Chinese-context English", 3 voices, mainland China only) **[V]** via doc mirror https://github.com/liasica/harmonyos-skills/blob/master/harmonyos/references/harmonyos-guides/core-speech-introduction.md, or sherpa-onnx OfflineTts |
| zxing QR | Scan Kit (scanBarcode) |
| APK sideload for friends | HAP must come via AppGallery or Huawei's test/enterprise distribution **[I]** |

## 6. Bottom line
- Supporting **Huawei phones on HarmonyOS 2–4 and global EMUI is cheap**. The APK already runs. Needed: a Huawei settings guide (应用启动管理 three switches, battery exemption, 悬浮窗) and graceful absence of ML Kit and Google STT (mostly in place). Then test on one device (the build note mentions a Nova 9 as a test device; nova 9 is stuck on HarmonyOS 4 **[R]**, which makes it a good test phone).
- **HarmonyOS NEXT (5/6/7)** needs a native port to be trustworthy: ArkTS UI, AUDIO_RECORDING continuous task, NAPI for native code (sherpa-onnx HAR is ready; whisper.cpp / qwen3-asr need porting). There is no boot start, and background ASR load is a known risk. The 卓易通 container is not a viable home for an all-day recorder without device testing.
