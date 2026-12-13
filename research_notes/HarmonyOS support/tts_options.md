# Text-to-speech on Huawei phones: options for AAC

Researched 2026-12-12 from public web sources only. Nothing was downloaded and nothing was run on a device.
Labels used below: **[verified]** means read in a primary source (official docs, source code, a release listing) or in the app's own code. **[reported]** means one secondary source (blog, forum, GitHub PR) says so. **[inferred]** means my own reasoning, not checked.

## 0. What the app does today (from the code)

- `app/build.gradle.kts`: minSdk 29, targetSdk 34, arm64-v8a only. Google-only pieces: `com.google.mlkit:translate:17.0.3` (pulls `com.google.android.gms.tasks`; used in `stt/TranslationManager.kt`) and Google's on-device `SpeechRecognizer` (`stt/GoogleOnDeviceProvider.kt`, `GoogleLiveTranscriber.kt`, `SttTester.kt`). No Firebase, no other play-services. **[verified]**
- Speaking replies: `converse/SpeechOut.kt` uses `android.speech.tts.TextToSpeech` with the default engine. A voice counts as usable only if `!isNetworkConnectionRequired` and its features do not include `KEY_FEATURE_NOT_INSTALLED`. Cantonese (`yue`) falls back to zh-HK/zh-MO and then to Mandarin. The "install voices" button tries `ACTION_INSTALL_TTS_DATA` (aimed at the engine's own package), then `com.android.settings.TTS_SETTINGS`, then system Settings. The manifest declares the `TTS_SERVICE` `<queries>` entry. **[verified]**
- The bundled `libsherpa-onnx-jni.so` (sherpa-onnx 1.13.2) already exports `Java_com_k2fsa_sherpa_onnx_OfflineTts_*`. Offline TTS inside the app therefore needs no new native library: it needs only the Kotlin wrapper class and a model. **[verified]** (from `strings` on the .so)

### A catch in the offline check (important for the privacy rule)

AOSP `TextToSpeechService.onGetVoices()`, which is the default for engines that do not override it, builds every voice with `requiresNetworkConnection = false` ([AOSP source, lines 278-301](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/core/java/android/speech/tts/TextToSpeechService.java)). **[verified]** So a legacy or vendor engine that synthesises in the cloud but never overrides `onGetVoices` still shows its voices as "offline". `isNetworkConnectionRequired == false` is the engine's own claim. It does not guarantee that the text stays on the phone.
- Engines that answer honestly: tts-server-android marks every voice `requiresNetworkConnection = true`, even its local ones ([SystemTtsService.kt](https://github.com/jing332/tts-server-android/blob/HEAD/app/src/main/java/com/github/jing332/tts_server_android/service/systts/SystemTtsService.kt)), so AAC would reject it, which is correct. Marmalade TTS sets the flag to `it.cloud` ([MarmaladeTtsService.kt](https://github.com/maxwhipw/marmalade-tts-android/blob/HEAD/app/src/main/java/app/marmalade/tts/service/MarmaladeTtsService.kt)). **[verified]**
- Unknown: whether Huawei's `com.huawei.hiai`, iFlytek or MultiTTS answer honestly. They are closed source.
- A possible extra guard **[inferred]**: look at the default engine's `requestedPermissions`. An engine without `android.permission.INTERNET` cannot send text anywhere. The official sherpa-onnx TtsEngine APK declares no permissions at all ([its AndroidManifest.xml](https://github.com/k2-fsa/sherpa-onnx/blob/master/android/SherpaOnnxTtsEngine/app/src/main/AndroidManifest.xml)). **[verified]**

## 1. HarmonyOS 2.x-4.x (and EMUI): APKs run natively, `android.speech.tts` works

### Preinstalled engine
- Package `com.huawei.hiai` ("HUAWEI HiAI Engine" / 华为智能AI) acts as the system TTS engine. Evidence: a GitHub PR about a HUAWEI MatePad T (Android 10, no Google services) says "Android stops the speech engine (Huawei's com.huawei.hiai)" in the background, that it "offers offline English voices and speaks fine", and that it lists an odd locale `en-Qaag`. The fix in that PR was to rebind the engine and retry once ([PR #22](https://github.com/hossam2100us-star/year-1-science-game-/pull/22)). **[reported, one device]** Debloat lists name the package "Huawei Artificial Intelligence" (XDA). **[reported]**
  - So the Huawei engine registers as a standard Android TTS engine that third-party apps reach through `android.speech.tts`. **[reported]**
  - The PR also says the engine gets killed in the background. AAC's `SpeechOut` already rebinds after a failure (`rebindOnNextUse`); a "not bound to TTS engine" error should take the same path. **[inferred]**
- Languages: I found no official list. Related Huawei products: HMS ML Kit's on-device TTS has offline zh-Hans and en-US speakers (2 male and 7 female voices in total; [Huawei docs](https://developer.huawei.com/consumer/en/doc/hiai-Guides/on-device-text-to-speech-0000001058761998), as quoted in search results), and HUAWEI Books TTS covers zh/en/fr/de/it/es ([Huawei support](https://consumer.huawei.com/en/support/content/en-us15760991)). The system engine most likely has offline Mandarin and English, and it is unknown whether it has Cantonese. **[inferred]**
- Is `isNetworkConnectionRequired` false? Unknown. The PR suggests offline English works. **[reported]**
- Settings: Huawei support pages for EMUI 10 put it under Accessibility → Text-to-speech → "select a preferred TTS engine", plus rate and pitch (P smart 2019 page; Y5/Y7p manuals on ManualsLib). Chinese blogs give 设置 → 系统和更新 / 语言和输入法 → 文字转语音(TTS)输出 → 首选引擎. **[reported]** The path differs between versions, so AAC's `com.android.settings.TTS_SETTINGS` intent is the right entry point. It is the standard AOSP action and, being AOSP-based, it should exist on HarmonyOS 2-4. **[inferred]**
- Older Huawei and other Chinese ROMs often shipped iFlytek (讯飞) as the Chinese engine, and old blogs say Pico had no Chinese ([CSDN](https://blog.csdn.net/yingchengyou/article/details/79591954), [Tencent Cloud](https://cloud.tencent.com/developer/article/1384913)). **[reported, old]**

### Google "Speech Services by Google" without GMS
- Sideloading works, but voice downloads are the problem. Chinese blogs say that on a device without GMS only the built-in English voice works, that downloading voice data asks for Google services, and that "鸿蒙系统无法下载". The workarounds are copying the `superpacks` folder from another device or repacking the APK, which ordinary users cannot do (search snippets of [CSDN 139509386](https://blog.csdn.net/qq_28665085/article/details/139509386) and [CSDN 148760098](https://blog.csdn.net/qq_28534581/article/details/148760098)). On Hacker News (Jan 2022), one user says downloads need Play services and another says they work with microG on LineageOS ([HN](https://news.ycombinator.com/item?id=29764295)). A Pleco moderator says Google Speech Services "might not work at all" on Huawei ([Pleco forum](https://www.plecoforums.com/threads/speech-speed.7125/)). **[reported]**
- Conclusion: do not rely on Google TTS on Huawei. Expect English only, if anything. **[inferred]**

### Third-party offline engines (installable as APKs on HarmonyOS 2-4)

| Engine | Offline | Chinese / English / Cantonese | Licence, privacy | Where to get it |
|---|---|---|---|---|
| **sherpa-onnx TtsEngine** (k2-fsa, `com.k2fsa.sherpa.onnx.tts.engine`) | Yes; the model is inside the APK | One model per APK. zh: vits-icefall-zh-aishell3 (49 MB APK, 174 speakers, 8 kHz, low quality), vits-zh-hf-* (≈134 MB), vits-melo-tts-zh_en (180 MB, zh+en, 44.1 kHz, slow), kokoro-multi-lang-v1_0 (361 MB, zh+en, best quality, slow). en: piper lessac-medium (83 MB), kitten-nano (44 MB). yue: vits-cantonese-hf-xiaomaiiwn (in the 2.0.3 list). Sizes are from the [HF APK listing 1.12.22](https://huggingface.co/csukuangfj/sherpa-onnx-apk/tree/main/tts-engine-new) and the [APK page](https://k2-fsa.github.io/sherpa/onnx/tts/apk-engine.html) **[verified]** | Apache-2.0 code; each model has its own licence. **No permissions in the manifest, so no network** **[verified]**. Default `onGetVoices` gives offline voices for language-only locales (`zh`, `en`), which AAC's `findVoice` matches **[verified in source]** | GitHub / HF / Chinese mirror. On AppGallery: not found **[unverified]** |
| **SherpaTTS** (woheller69, `org.woheller69.ttsengine`) | Yes, after downloading a model from Hugging Face on first start | Piper / Coqui voices (Piper has a few zh_CN voices) | GPL-3.0; has the INTERNET permission, used only for the model download ([F-Droid](https://f-droid.org/en/packages/org.woheller69.ttsengine/)) **[verified per listing]** | F-Droid. AppGallery: not found |
| **Marmalade TTS** (`app.marmalade.tts`) | On-device voices yes; optional cloud voices | Kokoro covers en, zh and others; Pocket TTS covers English | GPL-3.0+; cloud voices send text out but are flagged `requiresNetworkConnection` ([F-Droid](https://f-droid.org/en/packages/app.marmalade.tts/), source above) **[verified]** | F-Droid (v1.3.4, Nov 2026) |
| **eSpeak NG** (`com.reecedunn.espeak`) | Yes | 100+ languages. Mandarin and Cantonese exist in espeak-ng but are optional extended dictionaries; I did not confirm they are in the APK. Robotic quality | GPL-3.0+, no network ([F-Droid](https://f-droid.org/en/packages/com.reecedunn.espeak/)) | F-Droid, v1.52.0 (Dec 2024) |
| **RHVoice** | Yes | English, Russian and others. **No Chinese** ([GitHub](https://github.com/RHVoice/RHVoice)) | GPL-2.0 | F-Droid / Play |
| **ChineseTtsTflite** (`com.benjaminwan.chinesettstflite`) | Yes | Chinese (TensorFlowTTS); old | open source | F-Droid ([category](https://f-droid.org/en/categories/text-to-speech/)) |
| **iFlytek 讯飞语音引擎 3.0** (`com.iflytek.speechcloud`) | Has an offline Chinese voice **[reported]** | zh (en weak) | Closed source, network permission, unknown telemetry; old APK only from mirror sites ([CSDN mirror](https://adg.csdn.net/696f2b0a437a6b4033698dff.html)) | No official current distribution found |
| **MultiTTS** (`org.nobody.multitts`) | Offline once voice packs (voice.zip) are imported; also has online modes | zh-focused | Closed source, distributed through download sites with differing versions and MD5s ([GitHub copy of instructions](https://github.com/alipymanbu/APP/blob/main/MultiTTS%E5%AE%98%E7%BD%91%E7%89%88%E6%9C%AC/%E4%B8%8B%E8%BD%BD%E4%B8%8E%E5%AE%89%E8%A3%85%E6%95%99%E7%A8%8B.md)); the voice packs are often unofficial extractions of commercial voices **[inferred]** | Not on AppGallery **[unverified]** |
| **tts-server-android** (jing332) | Mostly online (built-in Microsoft interface, HTTP) | many | MIT; marks every voice as needing the network, so AAC already ignores it **[verified]** | GitHub |

I could not check AppGallery: its pages are rendered by script and the search tool does not index them.

## 2. HarmonyOS NEXT (5.x / 6.x): no AOSP, no APKs

- Android APKs do not run natively. They run only inside the 卓易通 / 出境易 compatibility app. One forum thread says that `android.speech.tts.TextToSpeech` makes no sound there, and claims that 卓易通 "未实现TextToSpeech底层组件" ([itying thread](https://bbs.itying.com/topic/69fc63c7dc652800528fe218)). **[reported, low-reliability forum]** Native-library apps have also crashed under 卓易通 on HarmonyOS 5+ ([MNN #5211](https://github.com/alibaba/MNN/issues/5211), fixed by a native HarmonyOS build). **[reported]** Inference: inside 卓易通, a TTS engine bundled in the app is the only thing that might work. **[inferred]**
- **Core Speech Kit `textToSpeech`** (ArkTS / C API, only for native HarmonyOS apps):
  - Offline. `createEngine({language:'zh-CN', person:0, online:1})`, where "1为离线，当前仅支持离线模式" and online mode 0 is not supported. This is from an API-12 article ([Huawei Cloud blog](https://bbs.huaweicloud.cn/blogs/445455)). **[reported, consistent across several posts]**
  - Languages: at first only zh-CN with one voice, 聆小珊. Later doc mirrors list 中文、英文 (Simplified and Traditional Chinese, and English inside Chinese text) with voices 聆小珊 (zh female), 劳拉 (en-US female) and 凌飞哲 (zh male), marked as the "中国境内版本" ([CSDN mirror of the docs](https://harmonyosdev.csdn.net/69491e6f836da3214486d035.html)). A dev.to post says English and Japanese worked in tests but Korean did not. **[reported]** No Cantonese found.
  - Limits: no more than 10,000 characters per `speak`; `listVoices` returns the installed offline voices. **[reported]**
  - *Check 2026-12-12 against a mirror of Huawei's own pages (texttospeech-guide, doc_updated 2026-09-23; hms-ai-texttospeech API reference; core-speech-introduction, all under https://github.com/liasica/harmonyos-skills/tree/master/harmonyos/references)*: **verified** offline only ("0为在线，目前不支持；1为离线，当前仅支持离线模式"), zh (简体/繁体) + English in a Chinese context, voices 聆小珊 / 劳拉 / 凌飞哲, ≤10,000 characters, mainland China only. **Corrected**: the emulator is supported since 6.0.0(20), so "real devices only" is out of date. Huawei's personal-data note for the kit says text is "不留存" and the app's privacy policy must mention the kit.
  - Fit for AAC: it would match the privacy rule (offline), but it means writing a native HarmonyOS app. The official doc pages at developer.huawei.com are rendered by script, and WebFetch returned only the page titles.

## 3. Recommendation for AAC

**What to tell a Huawei user (HarmonyOS 2-4 or EMUI):**
1. First try the phone's own engine. Open Settings → 文字转语音输出 (AAC's "装语音" button already opens it) and choose the Huawei engine. AAC's voice list then shows whether it offers offline zh/en.
2. If there is no Chinese or English voice, or no voice at all, install the **sherpa-onnx TTS engine APK** for the language (Chinese: `vits-melo-tts-zh_en`, which covers both Chinese and English; or the small `vits-icefall-zh-aishell3`), set it as the preferred engine, and come back. It has no network permission, so text cannot leave the phone.
3. Don't bother with Google TTS on Huawei.
4. HarmonyOS NEXT: the Android build is not supported. Speech output would need a native port (Core Speech Kit TTS) or a bundled engine.

**Should AAC bundle its own offline TTS? Yes, as an option downloaded on demand, not inside the APK.** **[inferred recommendation]**
- Reasons: (a) it makes "reply text never leaves the phone" a property AAC controls, not an engine's claim (see the catch in section 0); (b) it works the same on Huawei, Samsung without Chinese voices, Pixel without a Chinese offline voice (today's Pixel test), and possibly inside 卓易通; (c) the native code is already in the APK (sherpa-onnx 1.13.2 includes OfflineTts), and `stt/ModelDownloader.kt` can fetch the model the same way it fetches ASR models.
- Keep the system-engine path. Use it when the system has a usable offline voice and the user prefers it; otherwise use the bundled voice.
- Model choices (tarball sizes from the [`tts-models` release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models), RTF from the [sherpa docs](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/index.html), measured on a Raspberry Pi 4, lower is faster; a Pixel 4 / Snapdragon 855 is probably 2-4x faster **[inferred]**):

| Option | Download | Languages | Speed (Pi 4, 1 / 4 threads) | Quality / notes |
|---|---|---|---|---|
| Piper `zh_CN-xiao_ya-medium-int8` + `en_US-lessac-medium-int8` | 14 MB + 20 MB | zh, en (two voices; switch by language) | lessac-medium 0.77 / 0.36 | Small and fast. The zh piper voices are new (Apr 2026) and I have not heard them. Piper Chinese has historically been weak on tones **[inferred]** |
| `matcha-icefall-zh-en` + `vocos-22khz-univ` | 79 MB + 53 MB | zh + en in one model (new, Jan 2026) | zh-baker matcha 0.89 / 0.39 | Good speed/quality balance. Check the training-data licence: the Baker (标贝) corpus is non-commercial **[inferred, check]** |
| `vits-melo-tts-zh_en` | 167 MB | zh + en mixed | 6.7 / 2.5 | Natural, handles mixed zh-en, but too slow for a live conversation on mid-range phones **[inferred]**; MIT |
| `kokoro-int8-multi-lang-v1_1` | 147 MB | zh + en (+ more), 103 speakers | fp32 v1.0: 7.6 / 3.2 | Best quality; slow on a phone. Apache-2.0 |
| `vits-icefall-zh-aishell3` | 31 MB | zh | 0.37 / 0.16 | Very fast, but 8 kHz and sounds rough |
| `vits-cantonese-hf-xiaomaiiwn` | 107 MB | yue | not listed | The only Cantonese option |

- *Check 2026-12-12*: archive sizes re-read from the GitHub release API and match (xiao_ya int8 14.0 MB, lessac int8 21.0 MB, matcha-icefall-zh-en 79.0 MB, vocos-22khz-univ 53.9 MB from the `vocoder-models` release, melo 167.0 MB, kokoro int8 v1.1 147.1 MB, aishell3 31.6 MB, cantonese 108.0 MB). The RTF figures were not re-checked.
- Suggested default: matcha zh-en (≈130 MB) or the two Piper int8 voices (≈34 MB) as a "small" choice. Kokoro could be an optional "high quality" choice. Measure the RTF on the Pixel and the Samsung while ASR is running before choosing, because ASR and TTS compete for CPU during a conversation.
- Not recommended: HMS ML Kit TTS (`com.huawei.hms:ml-computer-voice-tts`). It works offline after a model download, but it needs HMS Core and an AppGallery Connect API key, adds a Huawei-only dependency, and keeps the 500-character-per-request guidance (Huawei docs, via search). **[reported/inferred]**

## Open questions (need a Huawei device)
- The exact engine list in 文字转语音输出 on HarmonyOS 2/3/4 (China and global ROMs), the Huawei engine's `voices` and its `isNetworkConnectionRequired` values, and whether it handles `ACTION_INSTALL_TTS_DATA`.
- Whether `com.huawei.hiai` uses the network for synthesis (check `dumpsys package com.huawei.hiai` permissions and watch traffic).
- Whether TTS (system or bundled) works inside 卓易通 on HarmonyOS NEXT.
