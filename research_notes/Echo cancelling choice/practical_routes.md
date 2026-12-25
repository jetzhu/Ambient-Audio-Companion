# Echo cancelling choice: the practical route for each candidate

Researched 2026-12-24. Sources: the repository (read only), this PC (read only), public web pages.
Nothing was downloaded or installed, the app was not built, and no phone was touched.
Two short smoke tests were run on this PC with libraries that are already installed (section 7); they prove the routes work and are not the measurement that decides anything.

Words used here:

- **own filter**: `app/src/main/java/com/jetzhu/aac/converse/Aec.kt` (Kotlin, in the app today, default off).
- **reference**: the samples the app played, as `PlaybackTap.fill` returns them for a given wall-clock time.
- **AEC3**: the echo canceller of today's WebRTC audio processing module.
- **old WebRTC canceller**: the one WebRTC had before AEC3. It is what Ubuntu's `libwebrtc_audio_processing.so.1` contains.

## 1. Short answer

| Candidate | File test on this PC | Download for the PC test | Into the app | Adds to the APK | Main doubt |
|---|---|---|---|---|---|
| speexdsp 1.2.1 | Works today through Python `ctypes`, no headers needed (verified by running it) | none | About 10 C files, plain CMake, one small JNI file | about 0.1 MB | Weakest echo removal in the smoke test; no delay estimation |
| WebRTC AEC3 | Python wheel `livekit` 1.4.0 has it (`rtc.AudioProcessingModule`); not on this PC today | about 28 MB (wheel 11.5 MB, numpy 15.7 MB, three small ones) | Second copy of the audio processing code, built once with Meson and the NDK, linked into a JNI library by CMake | about 0.5 MB compressed, about 1 MB installed | Its suppressor may also lower the second voice; build is the most work |
| LocalVQE v1.4-AEC (neural, Apache-2.0, 203 K parameters) or its 49 K compact model | Build its C++ engine with CMake, then `localvqe model.gguf --in-wav mic.wav ref.wav --out-wav out.wav` | about 3 MB of model files plus source (repository 16 MB, ggml 45 MB unshallowed) | C++17 with ggml; the app already builds ggml twice with CMake | about 3 to 4 MB (model 2.3 to 2.9 MB) | New (April 2026), no phone or Android report, delay range not documented, heaviest on CPU |
| DTLN-aec 128 (neural, MIT, 1.8 M parameters) | Its script with a TFLite runtime | about 7.3 MB of models plus a 20 MB runtime wheel plus numpy | Needs a TFLite runtime in the app, or a conversion to ONNX | about 10 to 11 MB | Trained on English only; 2020 model; heavy for what it does |

Facts that change the picture drawn in the design document (section 8.3):

1. **The app already contains AEC3, but it cannot be called.** The WebRTC library the app ships for its data channel (`io.github.webrtc-sdk:android:150.7871.09`, `libjingle_peerconnection_so.so`, 12.3 MB for arm64) has AEC3 inside (the strings `EchoCanceller3` and 69 `WebRTC-Aec3…` switches are in the file). It exports 226 symbols: `JNI_OnLoad` and 225 `Java_…` functions. None takes two PCM buffers and returns one. The audio-processing functions it does export (`ExternalAudioProcessingFactory…`) are hooks into its own call pipeline, which needs its own microphone capture. So AEC3 in the app means a second copy of that code. The design document's guess was right; this is now checked.
2. **The Python wheel and the app's library are the same WebRTC line.** LiveKit's SDK builds from `webrtc-sdk/webrtc` branch `m150_release`; the app's Android library is that fork at 150.7871. A PC test with the wheel tests the AEC3 of that milestone.
3. **A PC test of speexdsp and of the old WebRTC canceller needs no download at all.** Both libraries are installed and both can be driven from Python without headers.
4. **The app ships arm64-v8a only** (`abiFilters += listOf("arm64-v8a")` in `app/build.gradle.kts`). No 32-bit build is needed.
5. **Neither named library has a published CPU figure for a phone.** The figures in section 6 are measurements on this PC and published figures for other machines.

Suggested order, cheapest first (section 8 has the details):

1. On the phone, save three files per run: the raw microphone copy, the reference as the canceller fetched it, and the own filter's output. The design document already plans this (section 16, debug build only).
2. On this PC, with no download: run speexdsp and the old WebRTC canceller on those files, next to the own filter's output.
3. If the owner approves 28 MB: run AEC3 from the `livekit` wheel on the same files.
4. Optional, about 3 MB of models plus source: LocalVQE v1.4-AEC on the same files.
5. Build into the app only what wins, then run the five checks of design 8.3 on the Pixel 4 and the S21.

## 2. What is on this PC and in the app

This PC (Ubuntu 24.04, glibc 2.39, i7-6600U, 4 threads, Python 3.12.3):

| Thing | State |
|---|---|
| `libspeexdsp.so.1` | speexdsp 1.2.1 (`libspeexdsp1 1.2.1-1ubuntu3`). Exports `speex_echo_*` and `speex_preprocess_*`. No headers. |
| `libwebrtc_audio_processing.so.1` | 0.3.1 (`libwebrtc-audio-processing1 0.3.1-0ubuntu6`). Exports the C functions `WebRtcAec_*` and `WebRtcAecm_*`. No string `aec3` or `EchoCanceller3` in the file. No headers. |
| abseil | Runtime libraries 20220623 only, no headers. Too old for webrtc-audio-processing 2.x (needs 20240722 or newer). |
| Build tools | gcc/g++ 13.3, cmake 3.28.3, ffmpeg 6.1.1, pkg-config. **No meson. No swig. No cargo.** `ninja` exists inside the Android SDK (`~/android-sdk/cmake/3.22.1/bin/ninja`). |
| Android | SDK in `~/android-sdk`, NDK 26.1.10909125 (the one the app uses) and 27.0.12077973, CMake 3.22.1. |
| System Python | No numpy. Only the standard library (`ctypes`, `wave`, `array`). |
| Other Python environments on disk | `~/Projects/AAC/asr-bench/.venv` has numpy 2.5.5, onnxruntime 1.32.0, sherpa-onnx 2.0.4. Used read-only for the smoke tests. |
| Recognition models on disk | `asr-bench/models`: SenseVoice, FireRedASR2, x-asr zipformer zh-en, faster-whisper small and turbo. The phone's own streaming model is not on this PC. |
| ffmpeg filters | `anlms`, `anlmf`, `arls` (plain adaptive filters with a second input). No speex or WebRTC echo filter. |

The app's native build today (`app/src/main/cpp/CMakeLists.txt`, CMake 3.22.1, C11 and C++17, `-DANDROID_STL=c++_shared`, Release):

- Two shared libraries built from vendored source: `aac_native` (whisper.cpp 1.7.4 with its ggml) and `qwen_asr_native` (qwen3-asr with a newer ggml added by `add_subdirectory`, static, symbols hidden).
- Both link with `-Wl,-z,max-page-size=16384` (16 KB pages). A new library must do the same.
- Prebuilt libraries are also shipped as files: `app/src/main/jniLibs/arm64-v8a/libonnxruntime.so` (25.8 MB), `libsherpa-onnx-jni.so`. So "build once outside Gradle, commit the result" already has a precedent.
- Vendored code is documented in a `VENDOR.md` next to it (`cpp/whisper/VENDOR.md`).
- The debug APK is about 228 MB. Every candidate below adds under 5 % of that.

How the canceller is called today: `EchoStage.process(mic: FloatArray, capturedAtMs: Long): FloatArray`, one call per 100 ms frame (1600 samples) in the transcription coroutine, same length out. `EchoCanceller` cuts the frame into 128-sample blocks, asks `PlaybackTap.fill(blockTime + 40 ms, ref)` for each block and returns the output 128 samples late. `ConversationController` creates one per conversation and sets `SpeechOut.echoCancelling`.

## 3. speexdsp

### 3.1 File test on this PC: no download

The installed library can be called through `ctypes` without headers. This was run, not only read (section 7 and the appendix). The signatures, from the official headers `include/speex/speex_echo.h` and `include/speex/speex_preprocess.h` (speexdsp 1.2.1, the newest release; tag `SpeexDSP-1.2.1`):

```c
SpeexEchoState *speex_echo_state_init(int frame_size, int filter_length);
void speex_echo_state_destroy(SpeexEchoState *st);
void speex_echo_cancellation(SpeexEchoState *st, const spx_int16_t *rec, const spx_int16_t *play, spx_int16_t *out);
void speex_echo_state_reset(SpeexEchoState *st);
int  speex_echo_ctl(SpeexEchoState *st, int request, void *ptr);

SpeexPreprocessState *speex_preprocess_state_init(int frame_size, int sampling_rate);
void speex_preprocess_state_destroy(SpeexPreprocessState *st);
int  speex_preprocess_run(SpeexPreprocessState *st, spx_int16_t *x);
int  speex_preprocess_ctl(SpeexPreprocessState *st, int request, void *ptr);
```

`spx_int16_t` is `int16_t`. The header's own advice: `frame_size` "should correspond to 10-20 ms", `filter_length` "should generally correspond to 100-500 ms". Both are in samples.

Constants (numeric values from the headers):

| Constant | Value | Argument |
|---|---|---|
| `SPEEX_ECHO_GET_FRAME_SIZE` | 3 | `int*` |
| `SPEEX_ECHO_SET_SAMPLING_RATE` | 24 | `int*` |
| `SPEEX_ECHO_GET_SAMPLING_RATE` | 25 | `int*` |
| `SPEEX_ECHO_GET_IMPULSE_RESPONSE_SIZE` | 27 | `int*` |
| `SPEEX_ECHO_GET_IMPULSE_RESPONSE` | 29 | `int32*` |
| `SPEEX_PREPROCESS_SET_DENOISE` / `GET` | 0 / 1 | `int*` |
| `SPEEX_PREPROCESS_SET_AGC` / `GET` | 2 / 3 | `int*` |
| `SPEEX_PREPROCESS_SET_VAD` / `GET` | 4 / 5 | `int*` |
| `SPEEX_PREPROCESS_SET_DEREVERB` / `GET` | 8 / 9 | `int*` |
| `SPEEX_PREPROCESS_SET_NOISE_SUPPRESS` / `GET` | 18 / 19 | `int*`, dB, negative. Default −15 |
| `SPEEX_PREPROCESS_SET_ECHO_SUPPRESS` / `GET` | 20 / 21 | `int*`, dB, negative. Default −40 |
| `SPEEX_PREPROCESS_SET_ECHO_SUPPRESS_ACTIVE` / `GET` | 22 / 23 | `int*`, dB, negative, used while the near end speaks. Default −15 |
| `SPEEX_PREPROCESS_SET_ECHO_STATE` / `GET` | 24 / 25 | the `SpeexEchoState*` itself (not its address); `NULL` turns residual suppression off |

Three things the source says that are easy to get wrong (`libspeexdsp/mdf.c`, `preprocess.c`):

1. **The canceller assumes 8000 Hz until told.** Call `speex_echo_ctl(st, SPEEX_ECHO_SET_SAMPLING_RATE, &rate)` with 16000.
2. **Residual echo suppression only works with the denoiser on.** `speex_preprocess_run` sets every gain to 1 when `denoise_enabled` is 0 (the source comment: "If noise suppression is off, don't apply the gain"). Checked here: with the denoiser off the output equals the linear output. To keep the recogniser's audio close to the original, leave the denoiser on and set `SPEEX_PREPROCESS_SET_NOISE_SUPPRESS` to −1.
3. **The filter is `ceil(filter_length / frame_size)` blocks.** With 160-sample frames and 320 ms that is 32 blocks. The echo must fall inside that window; speexdsp does not estimate delay.

Other routes that were checked and are worse than `ctypes`:

| Package | What it is | Why not |
|---|---|---|
| `speexdsp` 0.1.1 on PyPI | Source only (2018), compiles against the headers | No headers here |
| `pyaec` 1.0.1 on PyPI | Wheel (0.24 MB) wrapping `aec-rs`, which is speexdsp | A download for what is already installed |
| `pyspeexaec` 0.2 | No Linux wheel | — |

### 3.2 Into the app

- **Source to vendor:** `speexdsp-1.2.1.tar.gz` from https://downloads.xiph.org/releases/speex/ (922,584 bytes; redirects to ftp.osuosl.org), or the tag `SpeexDSP-1.2.1` of https://gitlab.xiph.org/xiph/speexdsp (mirror https://github.com/xiph/speexdsp). Licence: BSD 3-clause (file `COPYING`).
- **Files needed** (from `libspeexdsp/`): `mdf.c`, `preprocess.c`, `filterbank.c`, `fftwrap.c`, `smallft.c` and their headers (`arch.h`, `os_support.h`, `math_approx.h`, `pseudofloat.h`, `fixed_generic.h`, `filterbank.h`, `fftwrap.h`, `smallft.h`), plus `include/speex/speex_echo.h`, `speex_preprocess.h`, `speexdsp_types.h`. The whole directory is about 345 KB of C. `resample.c`, `jitter.c`, `buffer.c`, `scal.c` are not needed.
- **CMake:** one `add_library` with `-DFLOATING_POINT -DUSE_SMALLFT -DEXPORT=`, and a hand-written `speexdsp_config_types.h` (the tarball generates it with autoconf; it only maps `spx_int16_t` and friends to `<stdint.h>` types). No assembler, no other dependency. The NEON code in the tree is for the resampler only.
- **JNI:** see section 5.
- **Licence duty:** reproduce the copyright notice, the conditions and the disclaimer in the app's documentation or licences screen.
- **Adds to the APK:** about 0.1 MB (the whole x86-64 library is 80 KB; only half of it is needed).

## 4. WebRTC AEC3

### 4.1 The installed library is older than AEC3

- Installed: `libwebrtc-audio-processing1 0.3.1-0ubuntu6`.
- The freedesktop project page lists the releases: 0.2 on 27 April 2016, 0.3 on 22 June 2016, 0.3.1 on 25 July 2018, 1.0 on 27 November 2020. Its `NEWS` file says 0.2 "updated the AudioProcessing code to be more current" (its echo item is the "Extended AEC filter") and 0.3 is "minor build fixes". No note for 0.3.1 was readable (the project's GitLab refuses automated readers); it is a point release of the 0.3 line. So the code in 0.3.1 is a WebRTC snapshot from early 2016.
- The 1.0 release notes: AEC3 is used by default, the build system moved from autotools to Meson.
- WebRTC announced AEC3's launch in Chrome on 14 January 2019 (discuss-webrtc, "New echo canceller launched").
- On this PC: the file exports `WebRtcAec_*` (the old canceller, with its "extended filter" and "delay agnostic" switches) and `WebRtcAecm_*` (the old mobile canceller), and contains no `aec3` string.

### 4.2 Getting a real AEC3 on this PC

**Least effort: the `livekit` wheel.**

| | |
|---|---|
| Package | `livekit` 1.4.0 (uploaded 2026-12-18), https://pypi.org/project/livekit/ , source https://github.com/livekit/python-sdks |
| File | `livekit-1.4.0-py3-none-manylinux_2_28_x86_64.whl`, 11.49 MB. Works with Python 3.12 and glibc 2.39. |
| Licence | Apache-2.0 (the WebRTC code inside is BSD 3-clause) |
| Needs | `protobuf>=5` (7.37.1, 0.36 MB, BSD-3-Clause), `types-protobuf>=5` (0.09 MB, Apache-2.0), `aiofiles>=24` (25.1.0, 0.01 MB, Apache-2.0), `numpy>=1.26` (2.5.5, 15.72 MB, BSD-3-Clause and others) |
| Total | about 27.7 MB into a new virtual environment |
| What is inside | `rtc.AudioProcessingModule(echo_cancellation=…, noise_suppression=…, high_pass_filter=…, auto_gain_control=…)` with `process_reverse_stream(frame)`, `process_stream(frame)` (in place) and `set_stream_delay_ms(ms)`. Frames must be exactly 10 ms, 16-bit. |
| Is it AEC3? | Yes by the source: the native side (`webrtc-sys/src/apm.cpp`, `include/livekit/apm.h`) builds `webrtc::BuiltinAudioProcessingBuilder().Build(...)` and sets only `config.echo_canceller.enabled`; `mobile_mode` stays false, which selects AEC3. The header includes `modules/audio_processing/aec3/echo_canceller3.h`. |
| Which WebRTC | LiveKit's Rust SDK builds `webrtc-sdk/webrtc` at `m150_release` (its `.gclient` today). Confirm after download with `strings` on the bundled library. |
| Limits | Default AEC3 settings only. No access to `EchoCanceller3Config`, so no "use the app's delay instead of your own estimate" and no linear-only output. Not confirmed by me that the module works with no event loop and no server; a LiveKit community post uses it that way. |

Use, per 10 ms: `process_reverse_stream(reference frame)` first, then `process_stream(microphone frame)`; the output is the microphone frame after the call.

**Other packages checked:**

| Package | Version | What it really contains | Verdict |
|---|---|---|---|
| `aec-audio-processing` | 1.0.1 (2025-09-01) | Wheels for Windows only. Linux means building its 5.9 MB source with swig and meson (neither installed). Wraps the WebRTC audio processing module. | More downloads and a build for less than the wheel above |
| `aec-audio-processing-fork` | 1.0.1.dev1 | Same, same limits | Same |
| `webrtc-apm` | 0.1.6 | One Windows wheel, no description | No |
| `webrtc-audio-processing` | 0.1.3 (2018/2019) | Source and ARMv7 wheels; wraps the 0.3-era code | No AEC3 |
| `webrtc-noise-gain` | 1.3.0 | Noise suppression and gain only | No echo canceller |
| `pyaec` | 1.0.1 | speexdsp | Not AEC3 |
| Rust crates `aec3` (0.5.0), `sonora` (0.1.0) | — | Ports of AEC3 to Rust | No Rust toolchain here; ports, not the original |
| Enaium `webrtc-aec3-kmp` 1.0.3 (Maven, MIT wrapper over a BSD extraction) | — | JNI libraries for Android and Linux | 0 stars, WebRTC version not stated, needs a Kotlin 2.4 compiler (the app uses 2.0.0) |

**Building from source (also the code that would go into the app):**

| | |
|---|---|
| Source | `webrtc-audio-processing-2.1.tar.xz`, https://freedesktop.org/software/pulseaudio/webrtc-audio-processing/ , 604,192 bytes, released 2025-01-22. Still the newest release in December 2026 (Arch, Alpine and Gentoo package 2.1). |
| WebRTC inside | M131 (release notes of 2.0; 2.1 is build fixes) |
| Licence | BSD 3-clause, plus WebRTC's patent grant file; small bundled parts (pffft, Ooura FFT, rnnoise) carry their own permissive notices |
| Build system | Meson, C++17 |
| Dependency | abseil-cpp 20240722 or newer (Gentoo's rule for 2.1). Meson fetches it as a subproject when the system has none: `abseil-cpp-20240722.0.tar.gz`, https://github.com/abseil/abseil-cpp/releases , 2,242,861 bytes, Apache-2.0. Newer abseil needs a patch (202508) or C++20 (20260107), per Gentoo's ebuild. |
| Missing here | `meson` (wheel `meson-1.13.1-py3-none-any.whl`, 1.14 MB, Apache-2.0). `ninja` is already in the Android SDK. |
| Then | A C++ file of about 60 lines: read two WAVs, per 10 ms call `ProcessReverseStream` then `ProcessStream`, write one WAV. |
| Total | about 4 MB of downloads, some minutes of compiling |

The wheel is M150 and the tarball is M131. If AEC3 wins on the wheel, run the same files once through a PC build of the tarball before building for the phone, so the PC result and the phone code are the same version.

### 4.3 Into the app

There is no CMake build of the current code that is maintained by a known project. The options:

1. **Build the freedesktop tarball once with Meson and the NDK, link the result from CMake** (recommended if AEC3 wins).
   - GStreamer's build system (Cerbero, recipe `webrtc-audio-processing` 2.1) does exactly this for Android, with abseil as a static Meson subproject. Its notes are the known pitfalls: add `-llog`; a `-U_FILE_OFFSET_BITS` flag is needed only below API 24 (the app's minimum is 29); two patches that concern GCC 15 and MSVC only.
   - The project's `meson.build` handles Android itself (`-DWEBRTC_ANDROID -DWEBRTC_LINUX`, links `log`) and turns NEON on for arm64 (`-DWEBRTC_ARCH_ARM64 -DWEBRTC_HAS_NEON`).
   - Needs a Meson cross file that names the NDK's `aarch64-linux-android29-clang++`, `llvm-ar`, `llvm-strip`. Build static (`--default-library=static`), then let the app's CMake link `libwebrtc-audio-processing-2.a` and the abseil archives into a new small shared library with the same page-size link options and the same `c++_shared` runtime.
   - The upstream page says "tested on Linux only". An old issue (Meson 0.56, NDK 21) failed on finding abseil through CMake; the subproject route avoids that.
   - Commit the built archive and headers, and a `VENDOR.md` with the exact commands, as is done for whisper.
2. **Write a CMakeLists for the subset AEC3 needs.** The tarball's `meson.build` files list every source file, so it is mechanical, but it is a few hundred files and has to be redone at every update.
3. **Small extractions with CMake** (ewan-xu/AEC3: Visual Studio only, no licence file, 2020; Enaium/webrtc-aec3: 3 stars, version not stated). Not a base to rely on.
4. **Reuse the library the app ships.** Not possible, section 1 point 1.

Licence duty: the BSD notice of WebRTC, the Apache-2.0 text for abseil, the notices of the bundled parts.

Adds to the APK: Alpine's arm64 package of the whole library is 361 KiB packed and 898 KiB installed (abseil dynamic). With abseil linked in and unused parts removed by the linker, expect about 0.5 MB in the APK and about 1 MB installed. This is an estimate from that package, not a build.

C++ use (2.1 is M131, where `AudioProcessingBuilder` still exists; check the header when vendoring):

```cpp
rtc::scoped_refptr<webrtc::AudioProcessing> apm = webrtc::AudioProcessingBuilder().Create();
webrtc::AudioProcessing::Config c;
c.echo_canceller.enabled = true;      // mobile_mode stays false: AEC3
apm->ApplyConfig(c);                  // noise suppression, gain control: left off
webrtc::StreamConfig sc(16000, 1);
// per 10 ms (160 samples, int16):
apm->ProcessReverseStream(ref, sc, sc, ref_out);
apm->ProcessStream(mic, sc, sc, out);
```

A custom `EchoCanceller3Config` goes in through `SetEchoControlFactory(std::make_unique<webrtc::EchoCanceller3Factory>(cfg))` on the builder.

### 4.4 AEC3 at 16 kHz with the app's way of delivering audio

All values are from the source of the same line the app ships (`webrtc-sdk/webrtc`, `m150_release`: `api/audio/echo_canceller3_config.h`, `modules/audio_processing/aec3/aec3_common.h`, `render_delay_buffer.cc`, `block_processor.cc`).

- **Frames.** 10 ms frames (160 samples at 16 kHz, one band), 4 ms blocks inside (64 samples). A 100 ms microphone frame is exactly 10 calls, so no remainder has to be carried (the own filter's 128-sample block does not divide 1600).
- **The 100 ms pieces are invisible to it.** AEC3 does not read a clock; it counts calls. The app fetches the reference by timestamp for each 10 ms of microphone audio, so it can call "reference, then microphone" strictly in turn. Call jitter is then zero. (For callers that cannot do this: up to 100 reference frames are queued; more than 8 blocks, 32 ms, of standing surplus, checked every 250 blocks, causes a reset.)
- **Delay it can find by itself.** 5 matched filters on a 4-times downsampled signal, each 128 ms long, each shifted 96 ms: the search covers about 0 to 500 ms. The reference buffer is 167 blocks (668 ms). A user report on LiveKit's forum agrees ("struggles beyond 500 ms").
- **Delay must not be negative.** The reference has to arrive before its echo. The app already asks for the reference 40 ms ahead (`leadMs`); with AEC3 a larger lead (80 to 100 ms) costs nothing inside the canceller. One limit on the app's side: `PlaybackTap` can only return samples already handed to the `AudioTrack`. Its buffer is half a second (`maxOf(min, rate)` bytes of 16-bit mono in `SpeechOut.newTrack`), so a lead of 100 ms is normally covered; when the speech engine delivers a sentence slower than it plays, the part not yet written comes back as silence.
- **Linear filter length.** 13 blocks, 52 ms, placed after the found delay. Later room reflections are not cancelled but handled by its reverberation model and suppressor. For a recogniser this matters in check 2 of design 8.3 (the second voice while AAC speaks).
- **Start.** `initial_state_seconds = 2.5`: more cautious, stronger suppression in the first 2.5 s of playback after creation. The app keeps one canceller for the whole conversation, so this happens once.
- **Changes of delay.** Each sentence is a new `AudioTrack` with a new timestamp anchor, so the delay can step a little between sentences. Small steps stay inside the 52 ms filter (2 ms headroom before the direct sound) and are re-learned. Larger steps need the estimator to lock again (it wants 20 agreeing estimates once converged); until then the suppressor does the work and a second voice is lowered more.
- **Does a delay hint help?** `set_stream_delay_ms()` reaches AEC3 as `SetAudioBufferDelay`. By default it is used only to place the first alignment after a reset (the hint minus 2 blocks). It replaces AEC3's own estimate only when `EchoCanceller3Config.delay.use_external_delay_estimator` is true; then AEC3 runs no estimator and waits for the hint. That switch is reachable in the app's own build (section 4.3), not through the Python wheel. Given that the app knows play times from `AudioTrack.getTimestamp`, both settings are worth one run each on the phone.
- **Other switches worth one run:** `filter.export_linear_aec_output` with `GetLinearAecOutput()` gives the output before the suppressor (16 kHz only, which is the app's rate): less echo removed, the second voice untouched.
- **A newer part that cannot be used:** the M150 source has a "neural residual echo estimator" that takes a TFLite model. No public model was found; a question about it on discuss-webrtc (12 May 2026) has no answer.

## 5. Calling a native canceller from Kotlin

The existing interface is enough. One JNI call per 100 ms frame:

```kotlin
class NativeEchoCanceller(
    private val reference: (fromWallMs: Double, out: FloatArray) -> Unit,   // PlaybackTap::fill
    private val leadMs: Double = 80.0,
) : EchoStage, AutoCloseable {
    private val handle = nativeCreate(16_000)
    private var ref = FloatArray(0)
    override fun process(mic: FloatArray, capturedAtMs: Long): FloatArray {
        if (ref.size != mic.size) ref = FloatArray(mic.size)
        reference(capturedAtMs + leadMs, ref)          // fill() takes any length
        val out = FloatArray(mic.size)
        nativeProcess(handle, mic, ref, out)           // loops over 160-sample frames inside
        return out
    }
    override fun close() = nativeDestroy(handle)
    private external fun nativeCreate(rate: Int): Long
    private external fun nativeProcess(h: Long, mic: FloatArray, ref: FloatArray, out: FloatArray)
    private external fun nativeDestroy(h: Long)
}
```

- The native side converts to 16-bit, calls "reference then microphone" for each 10 ms, converts back. With speexdsp: `speex_echo_cancellation` then `speex_preprocess_run`. With AEC3: `ProcessReverseStream` then `ProcessStream`.
- Frame length that is not a multiple of 160 (or of 256 for LocalVQE): keep a remainder and an output queue, as `EchoCanceller` does today. AEC3 delays its output by one block (64 samples, 4 ms); speexdsp's preprocessor by one frame (10 ms); both keep the length.
- `EchoStage` has no `close`. `ConversationController` holds the object and already has the place where it detaches (`ConversationFeed.detach(sink)`); free the native state there.
- Not thread-safe; one object per conversation, as now.
- A JVM unit test cannot load an Android library. The existing `EchoCancellerTest` scene would run on the device (`androidTest` shares the source set) or on the PC against an x86-64 build of the same code.

## 6. CPU cost

No published per-frame figure for a phone was found for speexdsp or AEC3. What exists:

| Canceller | Figure | Where from | Per second of audio |
|---|---|---|---|
| speexdsp 1.2.1, 16 kHz, 10 ms frames, 320 ms filter | linear part 11 to 16 ms; with the preprocessor 15 to 20 ms, per second of audio | Measured here, i7-6600U, one thread, through ctypes with numpy (small Python overhead included) | 1.1 to 2.0 % of one core |
| Old WebRTC canceller (0.3.1) | 9 to 10 ms per second of audio | Measured here, same way | about 1 % |
| AEC3 | No number. Meta calls it "computationally heavier" than WebRTC's mobile canceller; a discuss-webrtc user expects "more performance cost" on Android | Meta engineering article (2024), discuss-webrtc (2020) | Unknown; the wheel gives an x86 figure in the first run |
| Own filter | 3 to 11 ms per 100 ms frame | Repository, on the emulator (not a phone) | 3 to 11 % of an emulated core |
| LocalVQE compact 49 K | 388 ms for an 8 s clip, one thread, Raspberry Pi 5 (Cortex-A76 at 2.4 GHz) | Its model card | 4.8 % of one core |
| LocalVQE v1.4-AEC 203 K | 1.29 ms per 16 ms step, one thread, Ryzen 9 7900 | Its model card | 8 % of a fast desktop core; no ARM figure |
| DTLN-aec 512 | 0.97 ms per 8 ms step (i5-6600K), 3.06 ms (i5-3320M) | Its paper | 12 % and 38 %; no figure for the 128 model |

Reading for a Pixel 4 (Snapdragon 855; its big cores are Cortex-A76 based, like the Raspberry Pi 5's): the speexdsp and old-WebRTC figures should land near 1 to 3 % of a big core, several times that on a small core. That is my estimate from the PC measurement, not a published figure. The LocalVQE Pi 5 figure transfers most directly. The 203 K LocalVQE model on a phone core could be 20 to 30 % of a core (my extrapolation from a desktop figure; unverified).

## 7. Smoke tests run on this PC (no download)

Purpose: prove the `ctypes` routes work. Scene: the synthetic room of `EchoCancellerTest.kt`, rebuilt in numpy (JFK sample as AAC's voice, 30 ms delay, 120 ms decaying reflections, soft clipping, low noise, a second voice at half level from 6 to 8 s). The random numbers differ from the Kotlin test's, the reference was given with no timestamp error, and the own filter was not run by me (no app build allowed). The own filter's line is the repository's own record.

| Canceller | Echo removed, 2 to 9 s, AAC alone | Second voice, 6.2 to 7.8 s: level against the original | Its correlation with the original |
|---|---|---|---|
| Own filter (design document, section 17) | 22 dB (28 dB once settled) | within 1.5 dB | — |
| speexdsp, linear part only | 11 dB | +1.1 dB | 0.86 |
| speexdsp with residual suppression (denoiser on, noise limit −1 dB) | 16 dB | +0.1 dB | 0.93 |
| speexdsp, same, no clipping in the room | 17 to 18 dB (20 to 21 dB in 5 to 9 s) | −0.6 dB | 0.95 |
| Old WebRTC canceller (0.3.1), extended filter on | 38 dB | −6.3 dB | 0.82 |
| ffmpeg `anlms`, 4096 taps (plain adaptive filter, nothing else) | 15 dB | −1.9 dB | 0.55 |

What this does and does not say:

- A plain linear filter reaches about 15 dB on this scene (the room has soft clipping, which no linear filter removes). Anything above that comes from suppression after the filter. The plain filter also shows what happens without protection for a second voice: it is still there in level but badly distorted (correlation 0.55).
- Both installed libraries run from Python with no headers and no download.
- On this one synthetic scene speexdsp removed less echo than the own filter's recorded figure. A canceller with a strong suppressor (the old WebRTC one) removed far more and also took 5 to 6 dB off the second voice. AEC3 is a different and newer design; this result does not predict it.
- Decibels are not the deciding number. Design 8.3 puts "how many words the recogniser outputs" first. A synthetic room is not a phone loudspeaker.

## 8. What can be tested with no download

On this PC, today:

1. **speexdsp 1.2.1**: the script in the appendix. Any filter length, residual suppression on or off.
2. **The old WebRTC canceller** (not AEC3): the same script, `oldwebrtc`. A reference point for "linear filter plus strong suppressor".
3. **The own filter**: its JVM unit test (`./gradlew :app:testDebugUnitTest --tests '*EchoCancellerTest*'`; it is a Gradle run, so not done here), or its output saved on the phone.
4. **ffmpeg's `anlms` / `arls`**: a plain adaptive filter with no protection for a second voice, as a floor. The order that works (tried here): reference first, microphone second, output mode `o`:
   `ffmpeg -i ref.wav -i mic.wav -filter_complex "[0][1]anlms=order=4096:mu=0.5:out_mode=o" -ar 16000 -ac 1 -c:a pcm_s16le out.wav`.
   Mode `e` returns the microphone unchanged, and the other input order removes almost nothing.
5. **Recogniser word counts on the outputs** (check 1 and 2 of design 8.3): sherpa-onnx 2.0.4 with SenseVoice or the x-asr zipformer in `asr-bench`. The phone's own streaming model is not on this PC, so the final count still belongs on the phone.
6. **Real phone audio**: needs the phone to save the raw microphone copy and the reference as fetched (`ref` as given to `aec.process`, so that every candidate sees the alignment the app really has). That is an app change and a phone run, outside this note.

Not testable without a download: AEC3 (any version), LocalVQE, DTLN-aec.

## 9. Neural echo cancellers with open weights

### 9.1 LocalVQE (the most credible one in December 2026)

| | |
|---|---|
| Source | https://github.com/localai-org/LocalVQE (Apache-2.0, created April 2026, last push 2026-12-16, 272 stars, no tagged release; repository 16 MB; submodule `ggml/vendor/ggml` = https://github.com/ggml-org/ggml , MIT, 45 MB with history) |
| Weights | https://huggingface.co/LocalAI-io/LocalVQE (Apache-2.0) |
| Models that fit | `localvqe-v1.4-aec-200K-f32.gguf` 2,924,224 bytes: echo only, "passes voice, room, and background through unchanged"; a classical adaptive filter followed by a small neural mask. `localvqe-pi-aec-v1-49k-f32.gguf` 2,325,312 bytes: echo only, compact (GTCRN based); per the C header it needs a v1.4-AEC front-end file next to it. `localvqe-v1.4-aec-2.7K-f32.gguf` 16,864 bytes: the adaptive filter alone. |
| Models that do not fit | v1.2 (1.3 M) and v1.3 (4.8 M) also remove noise and room sound: not wanted for a recogniser copy that should hear a second person across the room |
| Format | 16 kHz mono, 256-sample step (16 ms), causal. Reference required. |
| Published quality | ICASSP 2022 AEC Challenge blind test, 800 real recordings, AECMOS echo score: v1.4-AEC 4.20 in double talk, 3.80 far end only; the 2.7 K filter alone 4.00 and 4.06. No comparison with AEC3 or speexdsp, no recognition error rates. |
| Delay | The repository says "soft delay estimation"; no range is documented. Must be tried with the app's real delays. |
| Runs on | Linux x86-64 and aarch64 (Raspberry Pi 5). No Android or phone report found. |
| C API | `ggml/localvqe_api.h`: `localvqe_new(path)`, `localvqe_process_frame_s16(ctx, mic, ref, 256, out)`, `localvqe_process_s16(ctx, mic, ref, n, out)`, `localvqe_reset(ctx)`, `localvqe_options_set_threads(opts, n)`, `localvqe_free(ctx)` |
| PC test | `cmake -S ggml -B ggml/build -DCMAKE_BUILD_TYPE=Release`, build, then `localvqe model.gguf --in-wav mic.wav ref.wav --out-wav out.wav`. The README lists libsndfile among the build needs; this PC has no libsndfile headers, so either the command-line tool needs `libsndfile1-dev` or only the shared library is built (`-DLOCALVQE_BUILD_SHARED=ON`) and driven through `ctypes`. |
| Into the app | C++17 and CMake (3.20 or newer; the app uses 3.22.1), the same shape as the two ggml-based libraries already there. Which ggml revision it needs, and whether its `patches` directory changes ggml, has to be read from the repository; if it cannot share the qwen copy, that is a third ggml in the APK. The model goes in as an asset; the engine checks it against a built-in SHA-256 list. |
| Adds to the APK | model 2.3 to 2.9 MB plus engine (ggml CPU, under 1 MB packed): about 3 to 4 MB |
| Notes | Trained on Microsoft's DNS Challenge data (CC BY 4.0) and fine-tuned on the AEC Challenge data (licence not stated on the card). The card warns it may attenuate distressed speech. Co-authored with an AI assistant per the card. |

### 9.2 DTLN-aec

| | |
|---|---|
| Source | https://github.com/breizhn/DTLN-aec (MIT, 400 stars, last push April 2022) |
| Models | `pretrained_models/dtln_aec_128_1.tflite` 2.00 MB and `dtln_aec_128_2.tflite` 5.28 MB (1.8 M parameters); 256: 5.54 + 10.00 MB; 512: 17.36 + 24.16 MB |
| Format | 16 kHz, 32 ms window, 8 ms step. Placed third in the ICASSP 2021 AEC Challenge with the 512 model. |
| Limits stated in the paper | Training speech is English only; echo delays in training 10 to 100 ms. Some residual noise in far-end-only parts. |
| PC test | `python run_aec.py -i in_dir -o out_dir -m ./pretrained_models/dtln_aec_128` with files named `*_mic.wav` and `*_lpb.wav`. Needs a TFLite runtime for Python 3.12: `ai-edge-litert` 2.5.0, 20.43 MB, Apache-2.0 (`tflite-runtime` stops at Python 3.11), plus numpy 15.72 MB and `soundfile` 1.32 MB. The script's import line has to be changed to that runtime. |
| Into the app | A TFLite runtime (several MB per ABI) or a conversion to ONNX to reuse the `libonnxruntime.so` the app ships. No ready ONNX conversion was found. |
| Adds to the APK | about 7.3 MB of models plus the runtime: about 10 to 11 MB |

### 9.3 Looked at and set aside

| Name | Why |
|---|---|
| NKF-AEC (fjiang9) | No licence file. Linear part only. Needs PyTorch. |
| DeepVQE (Microsoft) | Never released; LocalVQE is the open derivative |
| WebRTC neural residual echo estimator | Code only, no public model |
| Microsoft AEC Challenge baseline, AECMOS | The first is a weak baseline; AECMOS is a scoring model, not a canceller (useful later for scoring) |
| E2E-AEC (arXiv 2601.16774) and other 2025–2026 papers | No weights found |

## 10. Downloads the owner would have to approve

Nothing in this list was fetched. Sizes are from PyPI's file list, the Hugging Face and GitHub listings, or HTTP headers.

| For | Name | URL | Version | Licence | Size |
|---|---|---|---|---|---|
| AEC3 on the PC | `livekit` wheel | https://pypi.org/project/livekit/ | 1.4.0 | Apache-2.0 | 11.49 MB |
| | `numpy` wheel | https://pypi.org/project/numpy/ | 2.5.5 | BSD-3-Clause and others | 15.72 MB |
| | `protobuf` wheel | https://pypi.org/project/protobuf/ | 7.37.1 | BSD-3-Clause | 0.36 MB |
| | `types-protobuf` | https://pypi.org/project/types-protobuf/ | 7.37.0.20261223 | Apache-2.0 | 0.09 MB |
| | `aiofiles` | https://pypi.org/project/aiofiles/ | 25.1.0 | Apache-2.0 | 0.01 MB |
| AEC3 from source (PC and app) | `webrtc-audio-processing-2.1.tar.xz` | https://freedesktop.org/software/pulseaudio/webrtc-audio-processing/ | 2.1 (WebRTC M131) | BSD-3-Clause | 0.60 MB |
| | `abseil-cpp-20240722.0.tar.gz` (the version the tarball's Meson wrap names is to be confirmed) | https://github.com/abseil/abseil-cpp/releases | 20240722.0 | Apache-2.0 | 2.24 MB |
| | `meson` wheel | https://pypi.org/project/meson/ | 1.13.1 | Apache-2.0 | 1.14 MB |
| speexdsp in the app | `speexdsp-1.2.1.tar.gz` | https://downloads.xiph.org/releases/speex/ | 1.2.1 | BSD-3-Clause | 0.92 MB |
| LocalVQE | repository | https://github.com/localai-org/LocalVQE | main (cf5bac9, 2026-12-16) | Apache-2.0 | 16 MB |
| | ggml submodule | https://github.com/ggml-org/ggml | the pinned commit | MIT | up to 45 MB (less as a shallow copy) |
| | `localvqe-v1.4-aec-200K-f32.gguf` | https://huggingface.co/LocalAI-io/LocalVQE | v1.4-AEC | Apache-2.0 | 2.92 MB |
| | `localvqe-pi-aec-v1-49k-f32.gguf`, `localvqe-v1.4-aec-2.7K-f32.gguf` | same | — | Apache-2.0 | 2.33 MB, 0.02 MB |
| DTLN-aec | `dtln_aec_128_1.tflite`, `dtln_aec_128_2.tflite`, `run_aec.py` | https://github.com/breizhn/DTLN-aec | main (2022) | MIT | 2.00 + 5.28 MB |
| | `ai-edge-litert` wheel | https://pypi.org/project/ai-edge-litert/ | 2.5.0 | Apache-2.0 | 20.43 MB |
| | `soundfile` wheel | https://pypi.org/project/soundfile/ | 0.14.0 | BSD-3-Clause | 1.32 MB |

## 11. Not verified

- That `livekit`'s audio module runs with no event loop and no server, and which WebRTC milestone the 1.4.0 wheel really carries.
- That webrtc-audio-processing 2.1 builds with NDK 26.1 without changes (GStreamer builds it for Android; their NDK and flags differ).
- The APK size of the AEC3 build (estimated from a Linux arm64 package).
- Any CPU figure on a phone.
- LocalVQE's delay range, its behaviour on Mandarin, and whether it builds for Android.
- Whether stock WebRTC on Android still defaults to its light mobile canceller instead of AEC3 (said by Meta's article and a forum thread, not read in the M150 source).
- The own filter's figures: taken from the repository, not re-run.

## 12. Sources

- speexdsp headers and source: https://github.com/xiph/speexdsp (`include/speex/speex_echo.h`, `include/speex/speex_preprocess.h`, `libspeexdsp/mdf.c`, `libspeexdsp/preprocess.c`); release https://downloads.xiph.org/releases/speex/speexdsp-1.2.1.tar.gz
- webrtc-audio-processing: https://www.freedesktop.org/software/pulseaudio/webrtc-audio-processing/ ; 1.0 announcement https://lists.freedesktop.org/archives/gstreamer-devel/2020-November/076784.html ; 2.0 announcement https://lists.freedesktop.org/archives/pulseaudio-discuss/2025-January/032489.html ; packages https://archlinux.org/packages/extra/x86_64/webrtc-audio-processing/ , https://pkgs.alpinelinux.org/package/edge/community/aarch64/webrtc-audio-processing-2 ; Gentoo ebuild `media-libs/webrtc-audio-processing-2.1`; GStreamer Cerbero recipe https://github.com/GStreamer/cerbero/blob/main/recipes/webrtc-audio-processing.recipe ; a mirror of the 1.1 `meson.build` and `NEWS` https://github.com/barcoopensource/gitlab-pulseaudio__webrtc-audio-processing
- AEC3 launch: https://groups.google.com/g/discuss-webrtc/c/BN7occsKDFg ; AEC3 on Android thread https://groups.google.com/g/discuss-webrtc/c/msB505iHy2U ; neural estimator question https://groups.google.com/g/discuss-webrtc/c/LOPcl8-uqrc
- AEC3 source read: https://github.com/webrtc-sdk/webrtc/tree/m150_release (`api/audio/echo_canceller3_config.h`, `modules/audio_processing/aec3/aec3_common.h`, `render_delay_buffer.cc`, `block_processor.cc`)
- LiveKit: https://pypi.org/project/livekit/ , https://docs.livekit.io/reference/python/livekit/rtc/apm.html , https://docs.rs/crate/webrtc-sys/0.3.32/source/src/apm.cpp , https://docs.rs/crate/webrtc-sys/0.3.32/source/include/livekit/apm.h , https://github.com/livekit/rust-sdks/blob/main/webrtc-sys/libwebrtc/.gclient
- Other packages: https://pypi.org/project/aec-audio-processing/ , https://pypi.org/project/webrtc-audio-processing/ , https://pypi.org/project/pyaec/ , https://pypi.org/project/webrtc-noise-gain/ , https://github.com/Enaium/webrtc-aec3-kmp , https://github.com/Enaium/webrtc-aec3 , https://github.com/ewan-xu/AEC3 , https://docs.rs/crate/aec3/ , https://docs.rs/crate/sonora/0.1.0
- LocalVQE: https://github.com/localai-org/LocalVQE , https://huggingface.co/LocalAI-io/LocalVQE
- DTLN-aec: https://github.com/breizhn/DTLN-aec , paper https://arxiv.org/abs/2010.14337
- NKF-AEC: https://github.com/fjiang9/NKF-AEC
- Meta on AECm and AEC3: https://atscaleconference.com/improving-audio-quality-for-calling-across-metas-family-of-apps/
- Local: `dpkg -l`, `nm -D` on the two system libraries and on the WebRTC library inside the Gradle cache's `android-150.7871.09.aar`.

## Appendix: the scripts that were run

They lived in a temporary folder outside the repository and are reproduced here so the test can be repeated. The canceller script needs only the standard library; the scene and the measuring script need numpy.

### A. `aec_file_test.py`: speexdsp and the old WebRTC canceller through ctypes

```python
#!/usr/bin/env python3
"""File test of echo cancellers that are already installed on this PC (no download).

  python aec_file_test.py speex  mic.wav ref.wav out.wav [tail_ms]
  python aec_file_test.py oldwebrtc mic.wav ref.wav out.wav

mic.wav / ref.wav: 16 kHz mono 16-bit, same length, the reference not later than its echo.
Needs only the Python standard library plus the system libraries
libspeexdsp.so.1 (speexdsp 1.2.1) and libwebrtc_audio_processing.so.1 (0.3.1, the canceller BEFORE AEC3).
"""
import ctypes, sys, time, wave, array

# --- constants from speex/speex_echo.h and speex/speex_preprocess.h (speexdsp 1.2.1) ---
SPEEX_ECHO_GET_FRAME_SIZE = 3
SPEEX_ECHO_SET_SAMPLING_RATE = 24
SPEEX_PREPROCESS_SET_DENOISE = 0
SPEEX_PREPROCESS_SET_AGC = 2
SPEEX_PREPROCESS_SET_DEREVERB = 8
SPEEX_PREPROCESS_SET_NOISE_SUPPRESS = 18
SPEEX_PREPROCESS_SET_ECHO_SUPPRESS = 20
SPEEX_PREPROCESS_SET_ECHO_SUPPRESS_ACTIVE = 22
SPEEX_PREPROCESS_SET_ECHO_STATE = 24

RATE, FRAME = 16000, 160           # 10 ms
i16p = ctypes.POINTER(ctypes.c_int16)
fp = ctypes.POINTER(ctypes.c_float)


def read(path):
    w = wave.open(path, "rb")
    assert (w.getframerate(), w.getnchannels(), w.getsampwidth()) == (RATE, 1, 2), path
    a = array.array("h"); a.frombytes(w.readframes(w.getnframes())); return a


def write(path, a):
    w = wave.open(path, "wb"); w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE)
    w.writeframes(a.tobytes()); w.close()


def speex(mic, ref, tail_ms=320, noise_db=-1, echo_db=-40, echo_active_db=-15):
    L = ctypes.CDLL("libspeexdsp.so.1")
    L.speex_echo_state_init.restype = ctypes.c_void_p
    L.speex_echo_state_init.argtypes = [ctypes.c_int, ctypes.c_int]
    L.speex_echo_state_destroy.argtypes = [ctypes.c_void_p]
    L.speex_echo_ctl.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
    L.speex_echo_cancellation.restype = None
    L.speex_echo_cancellation.argtypes = [ctypes.c_void_p, i16p, i16p, i16p]
    L.speex_preprocess_state_init.restype = ctypes.c_void_p
    L.speex_preprocess_state_init.argtypes = [ctypes.c_int, ctypes.c_int]
    L.speex_preprocess_state_destroy.argtypes = [ctypes.c_void_p]
    L.speex_preprocess_ctl.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
    L.speex_preprocess_run.argtypes = [ctypes.c_void_p, i16p]

    st = L.speex_echo_state_init(FRAME, tail_ms * RATE // 1000)
    v = ctypes.c_int(RATE)                      # the library assumes 8000 until told otherwise
    L.speex_echo_ctl(st, SPEEX_ECHO_SET_SAMPLING_RATE, ctypes.byref(v))
    pp = L.speex_preprocess_state_init(FRAME, RATE)
    for req, val in ((SPEEX_PREPROCESS_SET_AGC, 0), (SPEEX_PREPROCESS_SET_DEREVERB, 0),
                     # the denoiser must stay ON: with it off the library applies no gain at all,
                     # so the residual echo suppression does nothing. Its own noise removal is limited instead.
                     (SPEEX_PREPROCESS_SET_DENOISE, 1), (SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, noise_db),
                     (SPEEX_PREPROCESS_SET_ECHO_SUPPRESS, echo_db), (SPEEX_PREPROCESS_SET_ECHO_SUPPRESS_ACTIVE, echo_active_db)):
        v = ctypes.c_int(val); L.speex_preprocess_ctl(pp, req, ctypes.byref(v))
    L.speex_preprocess_ctl(pp, SPEEX_PREPROCESS_SET_ECHO_STATE, ctypes.c_void_p(st))   # the pointer itself, not its address

    out = array.array("h", bytes(2 * len(mic)))
    m = (ctypes.c_int16 * FRAME)(); r = (ctypes.c_int16 * FRAME)(); o = (ctypes.c_int16 * FRAME)()
    for a in range(0, len(mic) - FRAME + 1, FRAME):
        m[:] = mic[a:a + FRAME]; r[:] = ref[a:a + FRAME]
        L.speex_echo_cancellation(st, m, r, o)
        L.speex_preprocess_run(pp, o)
        out[a:a + FRAME] = array.array("h", o)
    L.speex_preprocess_state_destroy(pp); L.speex_echo_state_destroy(st)
    return out


def oldwebrtc(mic, ref, extended=1, delay_agnostic=1):
    """The echo canceller of webrtc-audio-processing 0.3.1: NOT AEC3, only a reference point."""
    W = ctypes.CDLL("libwebrtc_audio_processing.so.1")
    W.WebRtcAec_Create.restype = ctypes.c_void_p
    W.WebRtcAec_Free.argtypes = [ctypes.c_void_p]
    W.WebRtcAec_Init.argtypes = [ctypes.c_void_p, ctypes.c_int32, ctypes.c_int32]
    W.WebRtcAec_BufferFarend.argtypes = [ctypes.c_void_p, fp, ctypes.c_size_t]
    W.WebRtcAec_Process.argtypes = [ctypes.c_void_p, ctypes.POINTER(fp), ctypes.c_size_t, ctypes.POINTER(fp),
                                    ctypes.c_size_t, ctypes.c_int16, ctypes.c_int32]
    W.WebRtcAec_aec_core.restype = ctypes.c_void_p; W.WebRtcAec_aec_core.argtypes = [ctypes.c_void_p]
    W.WebRtcAec_enable_extended_filter.argtypes = [ctypes.c_void_p, ctypes.c_int]
    W.WebRtcAec_enable_delay_agnostic.argtypes = [ctypes.c_void_p, ctypes.c_int]
    h = W.WebRtcAec_Create()
    core = W.WebRtcAec_aec_core(h)
    W.WebRtcAec_enable_extended_filter(core, extended); W.WebRtcAec_enable_delay_agnostic(core, delay_agnostic)
    assert W.WebRtcAec_Init(h, RATE, RATE) == 0
    out = array.array("h", bytes(2 * len(mic)))
    m = (ctypes.c_float * FRAME)(); r = (ctypes.c_float * FRAME)(); o = (ctypes.c_float * FRAME)()
    mp = ctypes.cast(m, fp); op = ctypes.cast(o, fp)
    for a in range(0, len(mic) - FRAME + 1, FRAME):
        m[:] = [float(x) for x in mic[a:a + FRAME]]; r[:] = [float(x) for x in ref[a:a + FRAME]]   # floats in the int16 range
        assert W.WebRtcAec_BufferFarend(h, r, FRAME) == 0
        assert W.WebRtcAec_Process(h, ctypes.byref(mp), 1, ctypes.byref(op), FRAME, 0, 0) == 0
        out[a:a + FRAME] = array.array("h", [max(-32768, min(32767, int(round(x)))) for x in o])
    W.WebRtcAec_Free(h)
    return out


if __name__ == "__main__":
    which, micp, refp, outp = sys.argv[1:5]
    mic, ref = read(micp), read(refp)
    n = min(len(mic), len(ref)); mic, ref = mic[:n], ref[:n]
    t0 = time.perf_counter()
    out = speex(mic, ref, int(sys.argv[5]) if len(sys.argv) > 5 else 320) if which == "speex" else oldwebrtc(mic, ref)
    dt = time.perf_counter() - t0
    write(outp, out)
    print(f"{which}: {n / RATE:.1f} s of audio in {dt * 1000:.0f} ms ({dt / (n / RATE) * 1000:.1f} ms per second of audio, Python overhead included)")
```

The old WebRTC canceller's C prototypes are not in any installed header; they are the ones of the 2016 source (`echo_cancellation.h`): `void* WebRtcAec_Create()`, `int32_t WebRtcAec_Init(void*, int32_t sampFreq, int32_t scSampFreq)`, `int32_t WebRtcAec_BufferFarend(void*, const float* farend, size_t n)`, `int32_t WebRtcAec_Process(void*, const float* const* nearend, size_t num_bands, float* const* out, size_t n, int16_t msInSndCardBuf, int32_t skew)`. They were written from memory and confirmed only by the calls returning 0 and the output being sensible.

This pure-Python version spends most of its time converting lists (44 to 84 ms per second of audio). The CPU figures of section 6 come from a numpy variant of the same calls.

### B. `make_scene.py`: the unit test's synthetic room as WAV files (numpy)

```python
#!/usr/bin/env python3
"""python make_scene.py speech16k.wav outdir [near_from_s near_to_s]  -> outdir/mic.wav ref.wav near.wav"""
import sys, wave, numpy as np
src, outdir = sys.argv[1], sys.argv[2]
nf, nt = (int(sys.argv[3]), int(sys.argv[4])) if len(sys.argv) > 4 else (6, 8)
w = wave.open(src); s = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16).astype(np.float32) / 32768
sr, n, delay_ms = 16, 160000, 30
ref = np.zeros(n, np.float32); ref[:min(n, len(s))] = s[:n]
rnd = np.random.default_rng(7)
ir = np.zeros(delay_ms * sr + 120 * sr, np.float32); ir[delay_ms * sr] = 1
i = np.arange(1, 120 * sr)
ir[delay_ms * sr + i] += (rnd.random(len(i)).astype(np.float32) * 2 - 1) * 0.35 * np.exp(-i / (25.0 * sr))
near = np.zeros(n, np.float32); idx = np.arange(nf * 1000 * sr, nt * 1000 * sr); near[idx] = s[len(s) - 1 - (idx % len(s))] * 0.5
e = np.tanh(np.convolve(ref, ir)[:n] * 0.6 * 1.5) / 1.5
mic = e + near + (rnd.random(n).astype(np.float32) * 2 - 1) * 3e-4
for name, x in (("mic", mic), ("ref", ref), ("near", near)):
    o = wave.open(f"{outdir}/{name}.wav", "wb"); o.setnchannels(1); o.setsampwidth(2); o.setframerate(16000)
    o.writeframes(np.clip(np.round(x * 32768), -32768, 32767).astype(np.int16).tobytes()); o.close()
```

### C. `measure.py`

```python
#!/usr/bin/env python3
"""python measure.py mic.wav out.wav near.wav"""
import sys, wave, numpy as np
def rd(p):
    w = wave.open(p); return np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16).astype(np.float64) / 32768
mic, out, near = rd(sys.argv[1]), rd(sys.argv[2]), rd(sys.argv[3])
en = lambda x, a, b: float((x[int(a * 16000):int(b * 16000)] ** 2).sum())
db = lambda a, b: 10 * np.log10(a / b)
a, b = int(6.2 * 16000), int(7.8 * 16000)
if en(near, 6.2, 7.8) > 0:
    c, d = max((float(np.dot(out[a + d:b + d], near[a:b]) / np.sqrt(np.dot(out[a + d:b + d], out[a + d:b + d]) * np.dot(near[a:b], near[a:b]))), d) for d in range(0, 400, 8))
    print(f"second voice: correlation {c:.2f} at {d} samples, level {db(en(out, 6.2, 7.8), en(near, 6.2, 7.8)):+.1f} dB; echo removed after it (8.3-9.8 s): {db(en(mic, 8.3, 9.8), en(out, 8.3, 9.8)):.1f} dB")
else:
    print(f"echo removed 2-9 s: {db(en(mic, 2, 9), en(out, 2, 9)):.1f} dB; 5-9 s: {db(en(mic, 5, 9), en(out, 5, 9)):.1f} dB")
```

Run as it was run here (the JFK sample is `app/src/main/assets/test/jfk.wav`; "only" = AAC alone, "both" = a second voice from 6 to 8 s):

```
python make_scene.py jfk.wav only 9 9
python make_scene.py jfk.wav both 6 8
python aec_file_test.py speex only/mic.wav only/ref.wav only/out.wav       # then measure.py only/mic.wav only/out.wav only/near.wav
python aec_file_test.py oldwebrtc both/mic.wav both/ref.wav both/out.wav   # then measure.py both/mic.wav both/out.wav both/near.wav
```

Output of that run: speexdsp 15.7 dB (2 to 9 s), second voice +0.1 dB at correlation 0.93; old WebRTC canceller 38.5 dB, second voice −6.3 dB at correlation 0.82.
