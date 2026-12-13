# Will AAC work on Huawei's HarmonyOS, and which TTS engine can it use there?

Date: 2026-12-12. Based on the two notes in `research_notes/HarmonyOS support/` (`app_compat.md`, `tts_options.md`), checked again today against their primary sources; corrections are marked in those notes. Public web pages and this repo's code only. **No Huawei device was available, so nothing here has been run on HarmonyOS.**

Labels: **verified** = read in an official doc, source code, a release listing or this app's code; **reported** = one secondary source (blog, forum, PR); **inferred** = our own reasoning, not checked.

---

## 1. Short answer

- **HarmonyOS 2, 3 and 4.x (China) and EMUI (Huawei phones sold outside China): yes.** These systems run Android APKs. AAC should install and record like it does on any Android phone without Google services. Two optional features will not work: Google on-device speech recognition and (in mainland China) ML Kit translation. The real risk is Huawei's battery manager. The user has to turn on three switches in 应用启动管理 (app launch management), or all-day recording and boot start will be stopped.
- **HarmonyOS NEXT (versions 5, 6, 7): no, not as it is.** NEXT contains no Android code and does not run APKs. An APK can only run inside the 卓易通 compatibility app, and nothing shows that all-day background recording, boot start or system TTS work in there. Supporting NEXT properly means writing a separate native HarmonyOS app (ArkTS). Even then, NEXT does not let third-party apps start at boot.
- **TTS:**
  - On HarmonyOS 2–4 / EMUI, the app's current approach (offline voices through Android's `TextToSpeech`) can work with Huawei's built-in engine, which has been reported to offer offline English. We could not confirm offline Chinese. The sure fix is the free **sherpa-onnx TTS engine** app (offline, no network permission at all).
  - Our recommendation is to **build sherpa-onnx's TTS into AAC itself**. The native library AAC already ships contains it. It needs a 34–170 MB voice download. It would also fix the missing Chinese voice on the Pixel and the Samsung, and the same code exists for a later NEXT port.
  - On NEXT, the native option is Huawei's **Core Speech Kit** TTS. It is offline only, speaks Chinese plus English inside Chinese text, has 3 voices, and works in mainland China only.

## 2. By HarmonyOS version

| System | Phones (examples) | Runs AAC? | What breaks | What the user must set |
|---|---|---|---|---|
| **HarmonyOS 2.x–4.x** (China) | Mate 30/40/50, P40/P50/P60, nova 9–11, and older phones not yet upgraded. Mate 50 and P60 got 4.2.0.203 in Jan 2026 (reported, [smzdm](https://post.smzdm.com/p/ae65olzk/)). nova 9–11, Mate 40/50 and P50/P60 are not on the HarmonyOS 6.1 or 7 lists (verified, [6.1 list](https://consumer.huawei.com/cn/support/harmonyos/models-6/), [7 list](https://consumer.huawei.com/cn/support/harmonyos/models-7/)) | **Yes** (inferred from how these systems run APKs; not tested) | Google on-device speech recognition: never available, because it needs Google's service and API 33. The code already checks first (verified, `GoogleOnDeviceProvider.kt`). ML Kit translation: models download straight from Google (verified, [ML Kit installation paths](https://developers.google.cn/ml-kit/tips/installation-paths?hl=en)), which is expected to fail in mainland China (inferred). It is off by default and a cloud backend exists. Huawei's battery manager may stop recording, boot start and sync jobs (see the last column) | (1) To install the APK, turn off 纯净模式 (pure mode) (reported, [soarli](https://blog.soarli.top/archives/996.html)). (2) 应用启动管理: turn off 自动管理, then turn on 允许自启动, 允许关联启动 and 允许后台活动. Huawei's own support page gives these steps for "HarmonyOS 5.0以下, EMUI" (verified, [zh-cn00445277](https://consumer.huawei.com/cn/support/content/zh-cn00445277/)). (3) Battery optimisation: not allowed. (4) 悬浮窗 (display over other apps), for the hidden boot screen. (5) Choose a TTS engine (section 3) |
| **EMUI 12–16** (global, no Google services) | All Huawei phones sold outside China, including the Pura 90s Pro (EMUI 16.0, verified, [Huawei specs](https://consumer.huawei.com/ae-en/phones/pura90s-pro/specs/); its Android base is not stated) | **Yes** (inferred) | Same as above. ML Kit translation may work where Google's servers can be reached (inferred) | Same switches, in English: Settings → Apps → App launch. Older EMUI also has the "PowerGenie" killer (verified for EMUI 9–10, [dontkillmyapp](https://dontkillmyapp.com/huawei); not documented for HarmonyOS) |
| **HarmonyOS NEXT 5 / 6 / 7**, APK inside 卓易通 | Mate 60/70/80, Mate X5–X7/XT/XTs, Pura 70/80/90/X, Pocket 2, nova 12–16, 畅享 90/70X if upgraded; every phone sold new in China since late 2024 (verified for the lists, mainland China only, upgrade is opt-in via 升级尝鲜) | **Unreliable; treat as not supported** | Boot start: no. The container is itself an ordinary app (inferred). Background recording: no source says it works (unknown). System TTS: one forum thread says it makes no sound, because 卓易通 does not implement Android's TTS service (reported, low reliability, [itying](https://bbs.itying.com/topic/69fc63c7dc652800528fe218)). The container needs about 8 GB RAM and drains the battery (reported, [substack](https://livinginharmony.substack.com/p/zhuo-yitong-honey-or-poison-of-the)) | Install 卓易通, open the APK with it. Nothing more we can tell the user with confidence |
| **HarmonyOS NEXT, native app** | Same phones | **Needs a new app** | No boot start for third-party apps: the boot event is "仅对系统应用开放" (verified, [OpenHarmony docs](https://github.com/openharmony/docs/blob/master/zh-cn/application-dev/basic-services/common-event/common-event-static-subscription-sys.md)). After a restart the user must open the app | Open the app after each restart, and allow the microphone |

**How many users this covers:** phones, tablets and PCs on HarmonyOS 5/6/7 passed 100 million on 24 Nov 2026 (verified, [Xinhua](https://www.xinhuanet.com/20261124/68842538167d4e59a875056d5eb885ad/c.html)). Huawei publishes no split between 4.x and NEXT. Our estimate (inferred) is that about half or more of Huawei phones in use in China still run APKs, a share that falls every month. Outside China it is all of them.

## 3. TTS options

The privacy rule is that reply text must never leave the phone for speech synthesis. AAC enforces it today by accepting only voices whose `isNetworkConnectionRequired` is false. That flag is only the engine's own claim. Android's default `onGetVoices()` marks every voice as offline (verified, [AOSP source](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/core/java/android/speech/tts/TextToSpeechService.java)), so a closed engine could look offline while sending text to a server. This matters most for the closed engines below.

| Engine | Where | Offline? | Languages | How to get it | Privacy |
|---|---|---|---|---|---|
| **Built into AAC: sherpa-onnx OfflineTts** (recommended) | HarmonyOS 2–4, EMUI, all Android; also in the HarmonyOS package (`sherpa_onnx` 2.0.4 exports `OfflineTts`, verified, [oh-package / Index.ets](https://github.com/k2-fsa/sherpa-onnx/tree/master/harmony-os/SherpaOnnxHar/sherpa_onnx)) | Yes | Depends on the voice model: zh+en (matcha-icefall-zh-en 79 MB + 54 MB vocoder; melo 167 MB; kokoro int8 147 MB), zh only (Piper xiao_ya int8 14 MB, aishell3 32 MB), en (Piper lessac int8 21 MB), Cantonese (108 MB). Sizes verified from the [release listing](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models) | Download the voice inside AAC with the existing `ModelDownloader`. The native code is already in AAC's `libsherpa-onnx-jni.so` 1.13.2 (verified: it has the `OfflineTts` functions) | The text stays inside AAC, which AAC itself guarantees |
| **sherpa-onnx TTS engine app** | HarmonyOS 2–4, EMUI | Yes | One voice model per app; zh, en, zh+en and Cantonese apps exist (verified, [APK page](https://k2-fsa.github.io/sherpa/onnx/tts/apk-engine.html)) | Download the APK from GitHub or Hugging Face, then set it as the preferred engine. AppGallery not checked | Its manifest declares **no permissions**, so it has no network access (verified, [manifest](https://github.com/k2-fsa/sherpa-onnx/blob/master/android/SherpaOnnxTtsEngine/app/src/main/AndroidManifest.xml)) |
| **Huawei's built-in engine** (`com.huawei.hiai`) | HarmonyOS 2–4, EMUI | Offline English reported on one MatePad T (reported, [GitHub PR](https://github.com/hossam2100us-star/year-1-science-game-/pull/22)); Chinese not confirmed | en reported; zh likely (inferred); Cantonese unknown | Preinstalled. 设置 → 文字转语音输出 (TTS output); AAC's "install voices" button already opens it | Closed source; whether it uses the network is unknown. The same PR says Android stops it in the background, so the app must reconnect and retry. AAC already rebinds after a failure |
| **Marmalade TTS / SherpaTTS** | HarmonyOS 2–4, EMUI | Yes (Marmalade's optional cloud voices are flagged as online, verified in [source](https://github.com/maxwhipw/marmalade-tts-android)) | Marmalade: Kokoro zh+en; SherpaTTS: Piper voices | F-Droid | Open source (GPL-3.0). SherpaTTS uses the network only to download its model |
| eSpeak NG | HarmonyOS 2–4, EMUI | Yes | Many languages; Chinese in the Android app not confirmed; robotic | F-Droid | Open source, no network |
| Google Speech Services | HarmonyOS 2–4, EMUI | Built-in English only; voice downloads fail without Google services (reported, [HN](https://news.ycombinator.com/item?id=29764295), CSDN) | en | Sideload | **Not recommended** |
| iFlytek 3.0, MultiTTS | HarmonyOS 2–4, EMUI | Partly | zh | Only from download sites | Closed source, unknown telemetry. **Not recommended** |
| **Core Speech Kit `textToSpeech`** | HarmonyOS NEXT, native apps only | Yes. The API's only mode is offline: "0为在线，目前不支持；1为离线" | zh (Simplified and Traditional) + English inside Chinese text; 3 voices (聆小珊, 劳拉, 凌飞哲); up to 10,000 characters per call; **mainland China only** | Part of the system | Offline by design. Huawei's data note says the text is "不留存" (not kept), and the app's privacy policy must mention the kit (verified via a mirror of Huawei's pages, [texttospeech-guide](https://github.com/liasica/harmonyos-skills/blob/master/harmonyos/references/harmonyos-guides/texttospeech-guide.md), [API reference](https://github.com/liasica/harmonyos-skills/blob/master/harmonyos/references/harmonyos-references/hms-ai-texttospeech.md)) |
| HMS ML Kit TTS | Huawei with HMS Core | After a model download | zh, en | SDK + AppGallery Connect API key | Adds a Huawei-only dependency. **Not recommended** |

## 4. What we would change

### Small changes now (HarmonyOS 2–4 and EMUI)

| Change | Why | Rough effort (inferred) |
|---|---|---|
| **Built-in sherpa-onnx voice**: a Kotlin `OfflineTts` wrapper (from sherpa-onnx 1.13.2), a "voice" choice in the 对话 (conversation) settings, an on-demand download through `ModelDownloader`, and playback through AudioTrack. Keep the system-engine path as a second choice | Gives a guaranteed offline voice on Huawei. Also fixes the missing Chinese voice on the Pixel and the Samsung. Makes the privacy rule AAC's own guarantee | 3–5 days, plus speed tests with ASR running on the Pixel and the Samsung. Start with Piper int8 zh + en (≈35 MB, fast) or matcha zh-en (≈133 MB) |
| **Huawei setup card**: when `Build.MANUFACTURER` is HUAWEI, show the three 应用启动管理 switches, battery optimisation and 悬浮窗, with links to each settings page | Without these switches, recording, boot start and sync are likely to be stopped | 1–2 days |
| **Extra privacy check**: only use a system engine that has no INTERNET permission, or ask the user before using one that has it | The offline flag is only the engine's claim | ½ day |
| Clear messages when ML Kit translation or Google STT are unavailable (point the user to the cloud translation or the built-in ASR) | Avoid silent failures | ½ day |
| Test on one HarmonyOS 4 phone (the build file's comment lists a Nova 9 as a test device; the nova 9 is on no NEXT list) | Everything above is untested | 1 day with the phone |

### Later: a native HarmonyOS NEXT app

- **UI:** rewrite in ArkTS/ArkUI.
- **Recording:** a continuous task of type `AUDIO_RECORDING` (`ohos.permission.KEEP_BACKGROUND_RUNNING`, a permanent notification). Recording in the background without it gets the app killed. For conversation mode, which records and plays at once, the app also needs a playback task or `MODE_AV_PLAYBACK_AND_RECORD`; a task type that does not match what the app does gets it suspended or killed (verified, [Huawei continuous-task guide, mirror of 2026-11-20](https://github.com/liasica/harmonyos-skills/blob/master/harmonyos/references/harmonyos-guides/continuous-task.md)).
- **Background load:** the system can also suspend or stop a task whose background load stays above what is "typical" for its type (same guide). Continuous on-device ASR may trip this. A fallback is to transcribe in bursts or while charging (inferred).
- **Speech:** sherpa-onnx ships a HarmonyOS package with streaming and non-streaming ASR (including Qwen3-ASR and Whisper models), VAD, keyword spotting and TTS (verified). The app's own whisper.cpp and qwen3-asr code would need porting, or could be replaced by sherpa-onnx's versions.
- **Other parts:**
  - Database: relationalStore.
  - Key storage: HUKS.
  - Sync jobs: WorkScheduler.
  - QR scanning: Scan Kit.
  - TLS: whether HarmonyOS's own networking does the post-quantum hybrid handshake is unknown, so a bundled TLS library may be needed.
- **No boot start**, by platform rule.
- **Distribution:** through AppGallery or Huawei's test channel, not by sending an APK (inferred).
- **Effort:** months of work for one developer (inferred; essentially a second app). Worth starting only when Huawei NEXT users are a real target.

## 5. Untested and unknown (no Huawei device here)

- Whether AAC actually installs, records all day and survives the night on HarmonyOS 4 with the three switches on. Also whether Huawei blocks the hidden boot screen beyond normal Android rules.
- Which Android API level HarmonyOS 3/4 report (commonly said to be Android 12, API 31; no primary source found).
- Which TTS engines and voices a HarmonyOS 4 phone has, whether Huawei's engine has offline Chinese, and whether it sends text to the network.
- Whether ML Kit translation downloads work on Huawei phones in or outside China.
- Everything inside 卓易通: background recording, foreground service, notifications, TTS (including a TTS built into AAC).
- Whether continuous ASR on NEXT exceeds the "typical load" for recording.
- How fast the sherpa-onnx voices run on our phones while ASR is running (published speeds are from a Raspberry Pi 4).

## 6. Corrections made while checking (2026-12-12)

- **NEXT continuous task:** the official guide does not say it must be started in the foreground. It even suggests requesting it in `onBackground`. The only permission it names is `KEEP_BACKGROUND_RUNNING`.
- **Core Speech Kit:** offline-only is now verified. "Real devices only" is out of date: the emulator is supported since 6.0.0(20).
- **Android 12 + microG container:** the facts "Android 12 with microG" and "notifications only while the app is open" describe **出境易**, not 卓易通.
- **Unverifiable claims:**
  - "Huawei treats 卓易通 as a third-party app": the cited Huawei page now returns no result.
  - The global Pura 90s Pro being "based on AOSP 16": Huawei's spec page says only EMUI 16.0.
- **QR scanning:** the app uses zxing-android-embedded, not CameraX (verified in `app/build.gradle.kts`).
