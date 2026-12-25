# Echo cancelling choice: design comparison

Researched 2026-12-24. Question: keep the app's own echo canceller (`converse/Aec.kt`), or replace it with speexdsp, WebRTC AEC3, a small neural canceller, or Android's own canceller (requirement CONV-5).

Nothing was downloaded or installed. The app was not built, and no phone or emulator was used. The repository was only read. This file is the only file written in it.

Labels used below:

- **[code]**: read in the repository's code or documents.
- **[source]**: read in a primary source (library source code, official documentation, a paper).
- **[measured, PC]**: I ran it on this PC for these notes. It is a simulation on the unit test's synthetic room, not a phone. Section 9 says how.
- **[published]**: a number measured by the authors of a paper or model card.
- **[project report]**: a number from an unreviewed GitHub issue or pull request. Low trust.
- **[inferred]**: my reasoning, not checked.

## 1. Short answer

1. **The own filter is a simplified speexdsp.** It has the same kind of adaptive filter (320 ms, 8 ms blocks) and the same idea for estimating leftover echo. It lacks speexdsp's second (backup) filter, its per-frequency step size, and its per-frequency suppression. Its suppression is one gain for the whole band, down to -26 dB.
2. **Its headline number is mostly the gate, not the filter.** Running the project's own compiled unit test prints 10.0 dB for the filter alone and 21.9 dB with the gate **[measured, PC]**. The documents record only the 22 dB.
3. **It starts slowly.** In the unit test's scene it resets itself once at the first word, removes 3 to 12 dB in the first 3 seconds, and needs about 5 seconds to pass 12 dB with the filter alone **[measured, PC]**. The app makes a new canceller for every conversation, and most replies are short, so the app would mostly run in this start-up phase **[code]**.
4. **As wired in the app, the filter cannot work on a real phone.** The reference is positioned by wall-clock times that are cut to whole milliseconds, and the play-time anchor is re-read every 20 ms. That moves the reference by up to 1 ms (16 samples) at random from one 100 ms frame to the next **[code]**. With that error alone the filter removes 1.8 dB and the whole canceller 9 dB in the simulation; with 1 ms of capture-time jitter as well, 0.2 dB and 2.4 dB **[measured, PC]**. The unit test feeds exact times, so it does not see this.
5. **speexdsp has no clear advantage.** On the same scenes, its filter is level with the own filter (11.7 against 10.0 dB), a little faster in the first 3 seconds. Its per-frequency suppression keeps a second voice better (4 to 7 dB better voice-to-echo ratio, 2 to 5 dB less loss of the voice). The own gate removes more when only the app speaks (21.9 against 17.0 dB) **[measured, PC]**. It needs the same exact alignment and has nothing for loudspeaker distortion **[source]**.
6. **WebRTC AEC3 has a clear advantage on paper where it matters most for this use**: it finds the delay itself, its suppression works per frequency and does not depend on the filter having converged, it treats saturated echo, it adds comfort noise, and it suppresses from the first block instead of leaking **[source]**. Its known weakness is that it also removes the user's voice when both talk and the echo is louder **[published]**. I could not measure it here: the library on this PC is version 0.3.1, which predates AEC3.
7. **A small neural suppressor after a linear filter is what the published speech-recognition results favour** (Google: 56 to 59 % fewer word errors than the linear filter alone on real device recordings) **[published]**. Open weights exist (LocalVQE, DTLN-aec). None has a published result on speech recognition, on Chinese, or on a phone.
8. **Android's own canceller cannot be used.** It works on the capture itself, so the saved audio would change, and the app has one capture **[source]**.
9. **How sure without a phone measurement:** sure that point 4 must be fixed first, for any choice. Fairly sure that AEC3 lets fewer of the app's own words through than the own filter. Not sure which is better at letting the user's words through while the app speaks. The owner's rule (a clear advantage means: test, then decide) applies to AEC3.

## 2. What the app's own canceller does

Files: `app/src/main/java/com/jetzhu/aac/converse/Aec.kt` (classes `Aec`, `Fft`, `EchoCanceller`), `EchoStage.kt`, `PlaybackTap.kt`, `EchoTextFilter.kt`. All of this section is **[code]** unless marked.

### 2.1 Where it sits

- `RecordingService` takes each 100 ms microphone frame (16 kHz, mono, float). The encoder gets the frame first. A copy goes to the recogniser through `ConversationFeed.echoStage`.
- With the setting off (the default), the copy is replaced by silence while the app speaks and for 0.3 s after (`SpeechOut.gated`).
- With the setting on, `ConversationController` makes a new `EchoCanceller(PlaybackTap::fill)` at the start of each conversation and removes it at the end. The gate stays open. The filter state is not kept from one conversation to the next.
- After a reply the idle limit is 1 second (`IDLE_AFTER_REPLY_MS`; 10 seconds before the first reply), so many conversations are one reply long.
- `EchoCanceller` cuts the frame into 128-sample blocks (8 ms), asks `PlaybackTap` for the reference block, and calls `Aec.process`. Output is the same length, 8 ms late.
- If the canceller throws, the raw frame is used.

### 2.2 The adaptive filter

- Type: partitioned block frequency-domain adaptive filter (the "MDF" kind that speexdsp uses). One filter, no backup filter.
- Block 128 samples, FFT 256, 40 partitions: 5120 taps = 320 ms.
- Overlap-save: the reference spectrum is taken over [previous block, this block]; the echo estimate is the second half of the inverse FFT; the error is taken in the time domain.
- Update per frequency bin: `W += s * conj(X) * E`, with `s = mu / (40 * pow[f] + reg)`.
  - `pow[f]` is the smoothed power of the newest reference block in that bin (0.9 old + 0.1 new).
  - `reg = 40 * 0.05 * mean(pow) + 1e-6`. This keeps the step small in bins where the reference is weak. It also makes those bins learn slowly.
- Constraint (keep each partition 128 samples long): partition 0 every block, one other partition per block in rotation. speexdsp does the same **[source]**.
- No pre-emphasis, no DC filter, no weighting of partitions by their size (speexdsp has all three **[source]**).

### 2.3 Step size and two people talking

- There is no double-talk detector.
- For the first 125 blocks with reference sound (1 second) the step is fixed at 0.3. Nothing protects the filter if someone talks in that second.
- After that: `mu = 0.3 * min(1, leak * yy / ee)`, one number for all bins. `yy` is the power of the echo estimate, `ee` the power of the error. When someone else talks, the error grows and the step shrinks.
- The filter learns only in blocks where the reference is not silent.

### 2.4 Leftover echo: estimate and suppression

- `leak`: a regression of the error power on the echo-estimate power, block by block, smoothed over about 160 ms (factor 0.95), limited to 0.005 to 1. This is speexdsp's idea, but speexdsp does it over all frequency bins with a slower, adaptive smoothing **[source]**.
- Suppression: `target = 1 - 3 * leak * yy / ee`, limited to 0.05 to 1 (-26 dB to 0 dB). One gain for the whole block and the whole band. It drops at once and rises with a 0.7 / 0.3 smoothing. The gain is ramped across the block.
- The floor of -26 dB is deliberate ("the recogniser does not like sudden digital silence").
- No comfort noise. The room's background noise goes up and down with the gain.
- The leftover-echo estimate depends on the filter: if the filter has not learned, `yy` is small and the gate stays open.
- From the formula **[inferred]**: for the gate to pass a voice at -6 dB, the voice must be 7 dB above the leftover echo; below 3.3 dB above, the gate is fully closed. So when both talk, the gate either lets the echo through or cuts the voice with it. It cannot separate them.

### 2.5 Loudspeaker distortion

Nothing specific. A linear filter cannot model it. Only the gate acts on what the filter leaves, as far as `leak` sees it.

### 2.6 Divergence, start-up, re-convergence

- Divergence check: if the smoothed output is more than 6 dB louder than the microphone, all weights and statistics are set to zero and the block passes unchanged. `resets` counts this.
- Start-up: weights are zero, `leak` is 1, the gate is open. Nothing is suppressed until the filter has learned something.
- Change of the echo path (phone picked up, hand over the loudspeaker): no detector. The leftover echo grows, `leak * yy / ee` goes towards 1, the step returns to 0.3, and the filter re-learns at its normal speed.
- When the app is silent and the 320 ms of reference history is all zero, the microphone passes through bit-exact and the filter is frozen.

### 2.7 How the reference is aligned in time

- `PlaybackTap` keeps, per spoken sentence, the samples handed to `AudioTrack` (at the speech engine's rate, for example 22.05 or 24 kHz) and one "anchor": a frame number and the wall-clock time at which that frame plays. A new `AudioTrack` is made for every sentence.
- The anchor comes from `AudioTrack.getTimestamp`. It is re-read on every chunk written and every 20 ms while the tail plays. Before the first timestamp exists, the anchor is "the moment `play()` was called", which assumes zero output delay.
- `fill(fromWallMs, out)` produces 16 kHz samples by straight-line interpolation between stored samples. There is no low-pass filter before the rate change.
- Capture time of a microphone frame: `System.currentTimeMillis() - frame length`, taken when the blocking read returns (`AudioRecorderEngine`). Whole milliseconds.
- `EchoCanceller` asks for the reference at (capture time of the block + 40 ms). The 40 ms lead means the reference may be up to 40 ms late and still be inside the filter.
- **Delay it can absorb:** capture delay + 40 ms + any underestimate of the output delay + the room's tail must fit in 320 ms. A capture delay of up to roughly 200 ms fits. The unit test checks 120 ms capture delay + 60 ms path.
- **Drift or a jump of the delay:** nothing detects it. A slow drift is followed by adaptation. A jump means re-learning from the wrong filter (seconds, section 4).
- Dropped recognition frames do no harm to the alignment, because the reference is fetched by time, not by count.

### 2.8 The defect in the time alignment

This is the most important finding about the app as it stands.

- The play-time anchor is computed as `currentTimeMillis() - (nanoTime() - ts.nanoTime) / 1e6`. `currentTimeMillis()` has no fraction. So each re-read of the anchor is wrong by a random amount between 0 and 1 ms (0 to 16 samples). **[code]**
- The capture time of each 100 ms frame is a whole millisecond taken after a blocking read on an ordinary thread. It carries whatever scheduling jitter the read has, new for every frame. **[code]**
- Android's documentation of `AudioTrack.getTimestamp` says to query "approximately once every 10 seconds to once per minute" once the clock is stable, and that "the short-term differences between successive timestamp reports are not meaningful". The app queries every 20 ms and uses each report. **[source]** https://developer.android.com/reference/android/media/AudioTrack#getTimestamp(android.media.AudioTimestamp)
- The two anchor fields (`anchorFrame`, `anchorWall`) are written one after the other without the lock that `fill` holds, so `fill` can rarely read a new frame number with an old time. **[code]**
- A linear filter needs the reference to be the same sample stream, shifted by a constant. If the shift moves at random by a width T, a filter can at best learn the average, and what is left at frequency f is `1 - sinc²(f·T)` of the echo **[inferred]**:

| Random shift, total width | 300 Hz | 500 Hz | 1 kHz | 2 kHz | 4 kHz |
|---|---|---|---|---|---|
| 0.5 sample (31 µs) | 35 dB | 31 dB | 25 dB | 19 dB | 13 dB |
| 1 sample (62.5 µs) | 29 dB | 25 dB | 19 dB | 13 dB | 7 dB |
| 4 samples (0.25 ms) | 17 dB | 13 dB | 7 dB | 2 dB | 0 dB |
| 16 samples (1 ms) | 6 dB | 2 dB | 0 dB | 0 dB | 0 dB |

(Best possible echo reduction by the filter at that frequency.)

- Simulation with the app's compiled classes, the unit test's room without distortion, echo reduction over seconds 2 to 9 **[measured, PC]**:

| Timing of the reference | Filter alone | Whole canceller |
|---|---|---|
| Exact (what the unit test does) | 10.7 dB | 24.4 dB |
| Constant offset of 0.4 sample | 10.7 dB | 24.2 dB |
| Anchor error random within 1 sample, new every frame | 10.2 dB | 23.8 dB |
| Anchor error random within 0.25 ms | 6.8 dB | 18.6 dB |
| Anchor error random within 1 ms (what the code does) | 1.8 dB | 9.2 dB |
| Capture-time jitter of 1 ms (standard deviation), whole-ms times | 0.4 dB | 4.0 dB |
| Both of the last two | 0.2 dB | 2.4 dB |

- With the 1 ms anchor error and a second voice (the unit test's double-talk case): the voice comes out 11 dB quieter and 6.6 dB below what else is left; correlation with the voice 0.43 (0.83 with exact times) **[measured, PC]**.
- What I do not know: the real size of the capture-time jitter on the Pixel 4 and the S21. The 1 ms anchor error is in the code and does not depend on the phone.
- Other weak points of the reference **[code]**, effect not measured:
  - No low-pass before going from 22 or 24 kHz to 16 kHz: sound above 8 kHz folds into the reference. The microphone path has no such fold.
  - The reference is the digital signal before the system volume, the phone's loudness limiter and its speaker protection. At high volume those change the sound in a way no linear filter follows **[inferred]**.
  - The start and end tones are played by `ToneGenerator` and are not in the reference.
  - Each sentence gets a new `AudioTrack`, so each sentence has its own anchor. If the anchors of two sentences differ by half a millisecond, the filter learned on the first is wrong for the second **[inferred]**.

### 2.9 What the unit test proves and what it does not

`app/src/sharedTest/java/com/jetzhu/aac/converse/EchoCancellerTest.kt`. Four tests. A real speech sample (`jfk.wav`, English, 11 s) is the app's voice. The "room" is synthetic: a direct path at 30 ms plus 120 ms of random reflections, a `tanh` soft clip, and weak white noise. A second voice is the same sample played backwards.

I ran the compiled test classes as they are on this PC (JUnit, no build). Output **[measured, PC]**:

| Printed line | Value | Asserted |
|---|---|---|
| Filter alone, no step control ("纯线性") | 10.0 dB, 1 reset | no |
| Filter with step control | 8.8 dB, 1 reset | no |
| Whole canceller, seconds 2 to 9 | 21.9 dB | more than 20 dB |
| Second voice: correlation, level | 0.83, -1.5 dB | more than 0.8, within 4 dB |
| After the second voice stops, 8.3 to 9.8 s | 28.0 dB | more than 20 dB |
| 180 ms total delay, seconds 3 to 9 | 20.8 dB | more than 15 dB |
| Pass-through when the app is silent | exact | yes |

What it proves:

- The algorithm converges on real speech and does not blow up.
- The gate closes when only the app speaks and opens for a second voice of similar loudness.
- A total delay of 180 ms fits in the filter.
- The microphone signal is untouched when the app is silent.

What it does not prove:

- **How good the filter is.** The 22 dB is the filter (about 10 dB) plus the gate. `docs/conversation-design.md` section 17 and `docs/requirements.md` CONV-5 give 22, 28 and 21 dB and do not say this.
- **The start.** Measurement begins at second 2. By time, the whole canceller removes 7.1 dB in 0.3 to 1 s, 3.4 dB in 1 to 2 s, 11.6 dB in 2 to 3 s, then 20 to 30 dB **[measured, PC]**. Every run resets itself once at 0.3 s, at the first word.
- **Time alignment.** The test passes exact, regular times and takes the reference by whole samples. `PlaybackTap` is not in the test (section 2.8).
- **Real distortion.** The `tanh` acts on the echo after the room and has no memory. A phone loudspeaker distorts before the room, with memory, and its limiter changes with level.
- **A quiet user.** In the test the second voice is 8.3 dB below the echo at the microphone. With the voice 18 dB below, it comes out 3.7 dB below what else is left **[measured, PC]** (section 4.3).
- **The recogniser.** No test counts words. Design section 8.3 names "how many words come out" as the first check.
- **Speed on a phone, a real room, movement, the microphone's own processing.**

### 2.10 The text filter behind it

`EchoTextFilter` drops a recognised sentence if 80 % of its characters or words are found, in order, in what the app said in those seconds; it trims a matching run of four or more at either end. It is also the test for a spoken interruption (two or more tokens that are not the app's own). It cannot catch leftover echo that the recogniser turned into different words **[code]**.

## 3. The candidates

### 3.1 speexdsp (mdf.c and the preprocessor)

Version 1.2.1 (2022-06). BSD 3-clause. Installed on this PC as `libspeexdsp.so.1` without headers. Sources read: https://raw.githubusercontent.com/xiph/speexdsp/master/libspeexdsp/mdf.c , `preprocess.c`, and the manual https://www.speex.org/docs/manual/speex-manual/node7.html . All **[source]**.

- Filter: the same MDF kind, any frame size, any tail. Partition 0 constrained every frame, one other in rotation.
- Two filters ("two-path"): a background filter adapts; a foreground filter produces the output and is replaced only when the background one is clearly better. If the background one becomes clearly worse it is reset from the foreground. This protects against two people talking.
- Step size per frequency bin, from the leak estimate and the spectrum of the error (Valin 2007). No double-talk detector.
- Partition weights (`mdf_adjust_prop`): more step for the partitions that hold the echo. Faster on a short echo path.
- Pre-emphasis and a DC notch on both inputs. Skips adaptation while the microphone is near clipping.
- Self-reset when it "adds echo instead of removing it" for 50 frames.
- Leftover echo: `speex_echo_get_residual` gives `leak × spectrum of the echo estimate`. The preprocessor adds it to its noise estimate and computes a gain per frequency band. Floors: -40 dB when the near end is silent, -15 dB when it is active.
- **The leftover-echo suppression only acts when the noise suppressor is on.** With `denoise` off the gains are forced to 1 (`if (!st->denoise_enabled) ... gain2[i]=Q15_ONE`). The noise suppression can be set to 0 dB instead; I tried that and the echo suppression still works **[measured, PC]**.
- No delay estimation. The manual: echo must reach the canceller before it appears in the input; too much delay wastes the filter; "using a different soundcard for the capture and playback will not work".
- No comfort noise. Nothing for distortion: the manual says it "cannot (by definition) be modeled by the linear adaptive filter".
- Cost: 9.6 µs per 10 ms at 16 kHz on a desktop CPU **[project report]** (https://github.com/Rawframe-Project/maul-audio/issues/416).
- To put it in the app: about ten C files into the existing CMake build, plus a small JNI wrapper.

### 3.2 WebRTC AEC3

Sources read: `api/audio/echo_canceller3_config.h`, `modules/audio_processing/aec3/aec3_common.h`, `echo_remover.cc`, `subtractor.cc`, `residual_echo_estimator.cc`, `suppression_gain.cc`, `echo_path_delay_estimator.cc` at https://webrtc.googlesource.com/src/+/refs/heads/main/ . All **[source]** unless marked.

- Works in 64-sample blocks (4 ms) at 16 kHz, fed in 10 ms frames. Two ordered streams: what is played ("render") and what is captured. No timestamps.
- **Delay estimation:** five matched filters on a 4-times down-sampled signal find the delay between the streams and keep following it. From the constants (windows of 128 ms, staggered by 96 ms) the range is about 0.5 s **[inferred from the constants]**. A change of delay resets the filters and puts the suppressor back in its starting state. There is a clock-drift detector.
- **Linear part:** two filters of 13 blocks (52 ms) placed at the estimated delay, a "refined" and a "coarse" one. The coarse one adapts fast; the output is taken from whichever is better. A misadjustment estimator scales the refined filter down when it has gone wrong.
- **Leftover echo estimate**, per frequency bin (65 bins):
  - when the linear filter is usable: linear echo estimate divided by the measured echo reduction;
  - when it is not: the power of the played signal times an assumed echo path gain (default 1.0). This does not need the filter to have converged and does not care about sub-millisecond timing;
  - plus a model of the room's reverberation tail;
  - when the echo is saturated: the whole microphone spectrum is taken as echo.
- **Suppression:** a gain per bin from the ratio of leftover echo to near-end sound, with different thresholds when the near end dominates ("dominant near-end detector"). Limits on how fast a gain may fall or rise.
- **Comfort noise** is generated and put where sound was removed.
- **Start-up:** 2.5 s "initial state" with faster filter settings. Until the filter is usable, the played-power estimate is used, so echo is suppressed from the first block. The price: a near-end voice is suppressed too in that time **[inferred]**.
- Since 2025 there is a hook for a neural leftover-echo estimator (a TFLite model). No public model was found (the question is open on the discuss-webrtc list). https://webrtc.googlesource.com/src/+/main/api/audio/neural_residual_echo_estimator.h
- Cost: 21.7 µs per 10 ms at 16 kHz on a desktop CPU **[project report]**; real-time factor 0.01 on a 2.5 GHz x86 **[published]** (arXiv 2009.13931). About 400 KB linked **[project report]**.
- Licence: BSD 3-clause with a patent grant.

How it differs from the older WebRTC cancellers:

- **Old AEC ("AEC2")**: one frequency-domain filter of 12 partitions of 64 samples (48 ms; 32 partitions in "extended" mode), a suppressor based on coherence, comfort noise. It relied on the audio device reporting the delay; a delay-agnostic mode came later. Removed in the M81 cycle (2020). **[source, from memory of the code and the removal notices]** https://groups.google.com/g/discuss-webrtc/c/Vzo9etfgeCE
- **AECM ("mobile")**: fixed-point, made for phones of about 2011. No time-domain echo subtraction. It estimates the echo's magnitude spectrum with an adaptive channel and applies a spectral suppression gain, with comfort noise. In effect an echo suppressor: cheap, weak when both talk. Removed from WebRTC in January 2026 with the note "AEC3 is a suitable and better alternative". **[source]** https://webrtc.googlesource.com/src//+/c8096273bee01b8acaba43ff335c6c25658e4dab
- **The library on this PC** (`libwebrtc_audio_processing.so.1`, 0.3.1, 2018) exports `WebRtcAec_Process` and `WebRtcAecm_Process` and has no AEC3 symbol **[measured, PC]**. A result from it says nothing about AEC3.

Where to get AEC3:

- The app already ships `io.github.webrtc-sdk:android:150.7871.09`. Its `libjingle_peerconnection_so.so` contains AEC3 (the strings are there), but it exports only 226 JNI symbols, and the Java classes have no call that takes two PCM buffers. `ExternalAudioProcessingFactory` is a hook inside a WebRTC call. **[measured, PC: read from the package in the Gradle cache]** This confirms the design document's "no entry found".
- `webrtc-audio-processing` 2.1 (freedesktop, 2025-01, WebRTC M131): the audio processing module as a stand-alone library. Meson build, needs abseil, "tested on Linux only".
- `Enaium/webrtc-aec3` with Kotlin bindings `cn.enaium.webrtc:webrtc-aec3-kmp:1.0.3`: AEC3 alone, CMake, Android ABIs. The bindings need Kotlin 2.4; the app uses 2.0.0 **[code]**. No stars, not vetted.

One correction to the design document: section 8.3 says AEC3 is "used the most on phones". On Android, WebRTC by default uses the phone's own canceller when there is one (`useHardwareAcousticEchoCanceler = isBuiltInAcousticEchoCancelerSupported()`), and its software fallback had a "mobile mode" that selected AECM **[source]**. https://webrtc.googlesource.com/src/+/refs/heads/main/sdk/android/api/org/webrtc/audio/JavaAudioDeviceModule.java

### 3.3 Small neural cancellers with open weights

| | DTLN-aec | LocalVQE | NKF-AEC | DeepVQE |
|---|---|---|---|---|
| What | Two stacked LSTM stages; takes microphone and reference, gives the cleaned signal | A family: joint models (echo + noise + reverberation) and "echo only" models that are a classical adaptive filter followed by a small neural mask | A linear filter whose step is chosen by a tiny network | Microsoft's 2023 joint model |
| Sizes | 1.8 M / 3.9 M / 10.4 M parameters (7.3 / 15.5 / 41.5 MB) | v1.4-AEC 203 K (2.9 MB), "pi-aec" 49 K (2.3 MB), v1.2 1.3 M (5.2 MB), v1.3 4.8 M (19.3 MB), 2.7 K filter only (17 KB) | 5.3 K | 7.5 M |
| Frame | 32 ms window, 8 ms hop, 16 kHz | 16 ms hop, 16 kHz | 16 kHz | 16 kHz |
| Runtime | TensorFlow Lite | C++ on GGML, C API; CMake | PyTorch | PyTorch |
| Licence | MIT | Apache 2.0 (code, and the tag on the weights) | No licence file in the repository | No official weights |
| Delay | Trained with 10 to 100 ms; rough alignment needed | Not documented | "time delay compensation is needed first" | Built-in alignment block |
| Published results | 3rd place (README) / "top five" (paper), ICASSP 2021 challenge. MOS on real recordings, clean: far-end only 4.46 (baseline 4.09), double-talk echo 4.34 (3.89), double-talk other 3.86 (3.33). 3.06 ms per 8 ms hop for the 10.4 M model on a 2012 laptop CPU | Own model card, ICASSP 2022 blind set (800 real clips, half from mobile devices), scored by the AECMOS model, not people. v1.4-AEC: echo 4.20 and "other degradation" 2.45 when both talk; 14.6 dB when only the far end talks. v1.3: 4.73 / 2.62; 50.9 dB. 49 K model: 0.78 ms per 16 ms hop on one Cortex-A76 core | Paper (ICASSP 2023): linear echo only. 28.4 dB far-end only, PESQ 2.77 when both talk, on synthetic linear echo | Paper only |
| Speech recognition tested | No | No | No | No |
| State | Last change 2022-04 | Weights uploaded 6 to 8 months before this note; no tagged release; no comparison with any baseline on the card | Not usable until the licence is clear | Not usable |

Sources: https://github.com/breizhn/DTLN-aec , arXiv 2010.14337; https://github.com/localai-org/LocalVQE , https://huggingface.co/LocalAI-io/LocalVQE ; https://github.com/fjiang9/NKF-AEC , arXiv 2207.11388; arXiv 2306.03177. All **[published]** by their authors.

Notes:

- The app already builds GGML (inside the whisper.cpp copy in `app/src/main/cpp`). LocalVQE brings its own GGML as a submodule; whether the two versions can share one build is not checked.
- The app has no TensorFlow Lite runtime. DTLN-aec would add one.
- The Pixel 4's large cores are of the Cortex-A76 kind, so the 49 K LocalVQE model should cost a few percent of one core, and the 203 K model perhaps 20 % **[inferred from the model card's desktop and Raspberry Pi 5 numbers]**.
- LocalVQE's "other degradation" score of 2.3 to 2.6 when both talk is low. It may mean the near-end voice is damaged while the far end talks. That is the case this app cares about. Not comparable with the human ratings above.
- I found no open weights for Align-ULCNet or for E2E-AEC (arXiv 2601.16774, January 2026). Research has moved to end-to-end models with built-in alignment; the same paper says hybrid systems (linear filter plus network) "remain dominant in industry".

### 3.4 Android's own canceller

- `AcousticEchoCanceler` is "an audio pre-processor ... in the audio capture path", attached to the session of one `AudioRecord` **[source]**. https://developer.android.com/reference/android/media/audiofx/AcousticEchoCanceler
- The other way in is the audio source `VOICE_COMMUNICATION`, which also turns on noise suppression and gain control tuned for a voice close to the phone.
- Either way the app's one capture delivers processed audio. The saved recording would no longer be what the microphone heard. This breaks CONV-2 and CONV-6.
- A second capture for a processed copy is ruled out by the requirement. Android's documentation on sharing audio input also says "The preprocessing associated with the highest-priority active app is enabled. All other preprocessing is ignored", which shows that preprocessing belongs to the input path, not to one client **[source]**. https://developer.android.com/media/platform/sharing-audio-input
- Quality and which played sound it uses as reference differ by phone maker.
- **It cannot be used.** The design document (section 8.1) already says so; this confirms it.

## 4. What was measured on this PC

All of this is **[measured, PC]**: the app's compiled classes (`app/build/tmp/kotlin-classes/debug`, built 2026-12-23) and the installed speexdsp 1.2.1, on the unit test's scenes. It says how the algorithms behave on one synthetic room with exact timing. It does not say how they behave on a phone.

About the scene: the random reflections carry about 8 times the energy of the direct path, the echo at the microphone has a peak of 0.66 of full scale, and the `tanh` is not mild at that level. This room is harder and more reverberant than a phone lying on a table is likely to be.

### 4.1 Only the app speaks: echo reduction in dB, by time

Unit test scene (with the `tanh`):

| | 0.3-1 s | 1-2 s | 2-3 s | 3-5 s | 5-7 s | 7-9 s | 2-9 s |
|---|---|---|---|---|---|---|---|
| Own, filter alone | 2.7 | 2.7 | 0.6 | 6.8 | 13.8 | 13.7 | 10.0 |
| speexdsp, filter alone (8 ms, 320 ms) | 6.9 | 5.9 | 4.5 | 9.2 | 13.6 | 13.8 | 11.7 |
| Own, whole | 7.1 | 3.4 | 11.6 | 29.5 | 19.5 | 24.3 | 21.9 |
| speexdsp + preprocessor (defaults) | 7.1 | 6.9 | 8.0 | 15.0 | 19.5 | 18.9 | 17.0 |

Same room without the `tanh`:

| | 0.3-1 s | 1-2 s | 2-3 s | 3-5 s | 5-7 s | 7-9 s | 2-9 s |
|---|---|---|---|---|---|---|---|
| Own, filter alone | 2.6 | 2.9 | 0.9 | 6.7 | 14.1 | 19.4 | 10.7 |
| speexdsp, filter alone | 3.7 | 5.0 | 2.8 | 7.4 | 11.3 | 15.9 | 10.5 |
| Own, whole | 7.4 | 4.1 | 12.3 | 31.3 | 22.2 | 26.8 | 24.4 |
| speexdsp + preprocessor | 3.9 | 6.2 | 6.5 | 18.3 | 20.3 | 27.1 | 19.8 |

Longer run (the sample repeated for 40 s), own filter with step control:

- with the `tanh`: 12 to 15 dB from second 5 on, no further gain. The distortion is the limit.
- without it: 15 dB at 7 to 10 s, 20 dB at 10 to 15 s, 27 dB at 15 to 20 s, 38 dB at 30 to 40 s. It keeps learning, slowly.
- Sentences of 3 s with 1.5 s gaps, with the `tanh`, same filter kept: the first second of each later sentence gets 23 to 37 dB from the whole canceller (the first sentence: 7 dB). Keeping the filter through a conversation works when the timing is exact.

What this shows:

- The two filters are level. speexdsp is ahead in the first 3 seconds, the own filter slightly ahead late.
- The own gate takes more off than speexdsp's suppressor when only the app speaks.
- Both leave most of the echo in the first 2 to 3 seconds.

### 4.2 Timing errors

See the table in section 2.8. A constant offset costs nothing. A random offset of one sample costs little. The 1 ms that the code produces removes almost all of the filter's effect.

### 4.3 The app and a second voice at once (seconds 6 to 8)

"Voice to rest" is the level of the second voice in the output against everything else in the output. Positive means the voice is the louder part.

| Voice against echo at the microphone | Own, filter + step | Own, whole | speexdsp, filter | speexdsp + preprocessor |
|---|---|---|---|---|
| -8.3 dB (the unit test's case) | +4.2 dB, voice 0.0 dB | +3.4 dB, voice -3.2 dB | +5.7 dB, voice -0.1 dB | +8.9 dB, voice -0.6 dB |
| -18.2 dB | -5.8 dB, voice 0.0 dB | -3.7 dB, voice -5.0 dB | -4.0 dB, voice -0.2 dB | +0.5 dB, voice -1.3 dB |
| -28.3 dB | -15.8 dB | -16.4 dB, voice -8.7 dB | -14.2 dB | -10.8 dB, voice -3.5 dB |
| -20.0 dB, no `tanh` | -5.1 dB | -2.4 dB, voice -7.0 dB | -4.1 dB | +4.1 dB, voice -2.1 dB |

What this shows:

- The own gate changes the voice-to-rest ratio by -1 to +3 dB when both talk, and makes the voice quieter by 3 to 9 dB.
- speexdsp's per-frequency suppression improves the ratio by 3 to 8 dB over its filter and costs the voice 0.5 to 3.5 dB.
- Neither brings a voice that is 18 dB below the echo clearly above what is left. For a recogniser that is two voices of about equal loudness.

## 5. Feature by feature

| | Own (`Aec.kt`) | speexdsp 1.2.1 | WebRTC AEC3 | Small neural (DTLN-aec, LocalVQE) | Android's own |
|---|---|---|---|---|---|
| Adaptive filter | One, frequency domain, 320 ms, 8 ms blocks | Same kind, any length; foreground + background | Two (refined, coarse), 52 ms at the estimated delay, 4 ms blocks | None (DTLN-aec) or a classical filter in front (LocalVQE echo-only) | Unknown, by phone maker |
| Step control | One number for all bins, from leak | Per bin, from leak and error spectrum; partition weights | Per bin; separate start-up settings | Learned | Unknown |
| Finds the delay itself | No | No | Yes, about 0.5 s, follows changes | Partly (trained range; DTLN-aec 10 to 100 ms) | Yes |
| Needs exact, steady alignment from the app | Yes, to well under a sample | Yes, the same | Needs both streams complete and in order; no timestamps | Rough alignment | No |
| Two people talking | Smaller step after the first second | Two filters + per-bin step | Coarse/refined choice, misadjustment estimator, near-end detector | Trained on it | Unknown |
| Leftover echo estimate | leak × filter's echo estimate, whole band | leak × filter's echo estimate, per bin | Per bin; from played power when the filter is not usable; reverberation model | Learned | Unknown |
| Suppression | One gain per 8 ms block, floor -26 dB | Per band, floors -40 / -15 dB; only with the noise suppressor on | Per bin, near-end detector, rate limits | Mask per bin | Yes |
| Loudspeaker distortion | Nothing | Nothing | Through the suppressor; saturated echo treated as all echo | Trained on real device recordings | Tuned by the maker for its own loudspeaker |
| Comfort noise | No | No | Yes | No | Varies |
| Start-up | Open gate; 3 to 12 dB in the first 3 s **[measured, PC]** | 4 to 8 dB in the first 3 s **[measured, PC]** | Suppresses from the first block; 2.5 s initial state | No convergence phase (DTLN-aec) | Unknown |
| Divergence | Reset when output is 6 dB above the input | Reset after 50 bad frames; background reset from foreground | Scales or resets the filter | Not applicable | Unknown |
| Near-end untouched when the app is silent | Bit-exact | Filter output only; the preprocessor always processes | Processes always; may add comfort noise | Processes always; may change the voice | Processes always |
| Works on a copy, raw recording kept | Yes | Yes | Yes | Yes | **No** |
| Code | 270 lines of Kotlin, in the repository | About 10 C files | Several hundred C++ files, abseil | Model file + runtime | None |
| Cost | 3 to 11 ms per 100 ms on the emulator **[code: design doc]** | About 10 µs per 10 ms, desktop **[project report]** | About 22 µs per 10 ms, desktop **[project report]** | 0.8 ms per 16 ms hop on one A76 core for 49 K **[published]**; much more for larger models | None in the app |
| Measured on a phone for this use | No | No | No | No | No |

## 6. Published evidence

### 6.1 Measurements

**AEC3 against a plain adaptive filter and a neural suppressor.** Zhou and Leng (ByteDance), arXiv 2009.13931. Synthetic echo with clipping and a sigmoid loudspeaker model, simulated and real room responses.

- Echo reduction when only the far end talks: sub-band NLMS filter alone 16.6 dB; AEC3 30.0 dB; filter + their small network 40.8 dB.
- Both talking, PESQ at voice-to-echo 0 / -5 / -10 dB: unprocessed 1.91 / 1.52 / 1.25; AEC3 1.61 / 1.52 / 1.29; filter + network 2.82 / 2.59 / 2.16.
- Both talking, STOI: unprocessed 0.73 / 0.58 / 0.49; AEC3 0.62 / 0.57 / 0.49; filter + network 0.88 / 0.84 / 0.76.
- Read: AEC3 removes echo well when only the far end talks. When both talk and the echo is as loud as the voice or louder, AEC3's output is no better than the unprocessed signal by these measures.

**Speech recognition after echo cancelling (Google, smart speaker).**

- Howard et al., ICASSP 2021, arXiv 2106.00856. Echo re-recorded through real smart speakers in conference rooms; the voice from LibriSpeech. Word error rate at voice-to-echo 0 / -5 / -10 dB: no canceller 75.9 / 82.2 / 85.8 %; linear filter (STFT sub-band, no suppressor) 31.4 / 32.6 / 36.9 %; neural canceller trained with a recogniser 11.0 / 13.5 / 18.5 %; clean voice 3.8 %.
- Panchapagesan et al., Interspeech 2022, arXiv 2205.03481. Realistic re-recorded set, easy / moderate / difficult: linear filter alone 33.5 / 63.1 / 135.2 %; linear + waveform neural canceller 13.9 / 25.6 / 59.1 %. The neural model alone "does not perform well" on that set.
- Read: a linear filter alone leaves a third of the words wrong when the echo is as loud as the voice. A network alone does not carry over to real devices. A linear filter followed by a network is what worked. The device is a smart speaker, not a phone; the recogniser and the networks are Google's and not public.

**AEC Challenge (Microsoft), real recordings from thousands of devices.**

- 2021: more than 2,500 environments and devices, all Windows PCs. 2022 and 2023: more than 10,000 environments; the blind test set is half mobile, half desktop; scenarios include "strong speaker and/or mic distortions" and "long or varying delays". (arXiv 2009.04972, 2202.13290, 2309.12553)
- ERLE correlates poorly with what listeners hear: correlation 0.31 with subjective scores. The organisers say ERLE is only appropriate in a quiet room with single talk.
- From 2022 the score includes word accuracy of a recogniser. The best 2022 word accuracy was 0.817; the stated headroom after 2022 was 0.19.
- Top entries 2023: 1.5 M to 32.6 M parameters, real-time factor 0.19 to 0.35 on one desktop core. Three of the top five were hybrids (linear filter + network). 2022: four of the top five were hybrids.
- Neither speexdsp nor AEC3 was entered or reported in these papers. The baseline is a small recurrent network, not a classical canceller.
- DTLN-aec (2021): section 3.3.

**Neural Kalman filter (NKF), arXiv 2207.11388.** Synthetic linear echo. Far-end only: frequency-domain Kalman filters 24.5 to 25.9 dB, NKF 28.4 dB. Both talking: 7.5 to 15.1 dB against 16.0 dB. It compares with Kalman filters and Meta-AF, not with speexdsp or AEC3.

**Loudspeaker distortion and linear cancellers (older, hands-free telephones).**

- Stenger et al. (1999): "the required echo reduction of 30 - 45 dB can not be reached in most hands-free telephone configurations with linear filters"; a Volterra filter gained 7 dB. https://www.eurasip.org/Proceedings/Ext/NSIP99/Nsip99/papers/146.pdf
- A Wiener-Hammerstein canceller gained up to 8.4 dB over a linear NLMS on measured loudspeaker signals; a hardware change in a smartphone gained up to 6 dB (search summaries of the papers, not read in full).
- Birkett and Goubran (1995): at medium to high volume, vibration of the enclosure limits the achievable echo reduction more than anything else they looked at (abstract only).
- I found no published echo-reduction figure for a Pixel 4 or a Galaxy S21.

### 6.2 Project reports (unreviewed, 2026)

- A desktop audio tool replaced speexdsp's MDF by AEC3 (webrtc-audio-processing 2.1). Far-end only: AEC3 about 32 dB at 40, 90 and 150 ms delay; MDF 31.7 dB falling to 26.1 dB as the delay grew. With a `tanh` loudspeaker: AEC3 about 32 dB, MDF 2 to 3 dB lower. Both talking: AEC3 at stock settings failed their test where MDF had passed; they retuned the near-end detector. https://github.com/JacobCoffee/loopbacker/pull/38
- A voice assistant that keeps the microphone live while its own speech plays (the same problem as here, on a Mac): AEC3 chosen over speexdsp and DTLN-aec without measuring those two. Measured with AEC3: 47 to 53 dB over echo-only time; the user's "stop" lost 7 to 40 dB, "the main tuning risk". https://github.com/mickdarling/hailing-station/issues/1225
- A small benchmark reports NKF with the lowest word error rate (0.078) against AEC3, with AEC3 stronger at removing echo but removing more of the voice. No description of data. https://github.com/Nakshatra-thange/acoustic-echo-cancellation-AEC-
- CPU per 10 ms at 16 kHz on a Ryzen 9: AEC3 21.7 µs, speexdsp 9.6 µs. https://github.com/Rawframe-Project/maul-audio/issues/416

### 6.3 Opinion

- The Linphone documentation calls the speex canceller "not state-of-the-art" and recommends AEC3 (search summary).
- The design document's table (section 8.3) rates AEC3 as tolerant of unknown delay and better with distortion, and speexdsp as small and linear only. The sources read here support both statements. They were not measurements.

### 6.4 What the evidence does not contain

- No measurement of speexdsp against AEC3 in a paper.
- No measurement of any of them on a phone loudspeaker with a recogniser behind it.
- No measurement in Chinese.
- No public measurement of speech recognition after AEC3.

## 7. Conclusion for this use

The use: a phone loudspeaker 5 to 40 cm from its own microphone, distortion at higher volume, short replies, a new conversation every time. The goal: while the app speaks, the recogniser hears the user and not the app.

### 7.1 What the own filter lacks that matters here

In order of weight.

1. **A sample-exact, steady reference.** Not a property of `Aec` but of `EchoCanceller`, `PlaybackTap` and the capture time. It decides everything else (section 2.8). Any canceller that subtracts needs it. The fix does not depend on the choice of canceller: count samples instead of reading the clock per frame, use one anchor per stretch of playback and a clock with fractions, low-pass before changing the rate, and preferably keep one `AudioTrack` open for the conversation so that sentences share one timeline. `AudioRecord.getTimestamp` (API 24) gives the capture side "at the earliest point available in the capture pipeline" **[source]**.
2. **Suppression that does not depend on the filter.** At the start of each conversation, after any change of the echo path, and wherever the loudspeaker distorts, the filter's echo estimate is too small, and the own gate (and speexdsp's suppressor) see little to remove. AEC3 falls back to the power of what was played.
3. **Suppression per frequency.** One gain for the whole band cannot keep a voice while removing echo (section 4.3).
4. **A fast start.** 3 to 12 dB in the first 3 seconds, a self-reset at the first word, and a new canceller per conversation (sections 2.1, 2.9). Keeping the filter between conversations would help when the phone has not moved.
5. **Anything for distortion.** The filter stops at 12 to 15 dB even with the test's memoryless `tanh` (section 4.1). The literature puts linear cancellers on small loudspeakers at high volume in the same region or below (section 6.1).
6. **Protection in the first second and a second filter.** Someone talking during the first second of a reply teaches the filter the wrong thing; there is no backup filter to fall back on.
7. **Comfort noise.** The background rises and falls by up to 26 dB with the gate. Whether the recogniser minds is not known.
8. **A measurement.** None of the five checks of design section 8.3 has been made on a phone.

What it has that is worth keeping: no dependency, 270 lines, a unit test on the JVM, a bit-exact pass-through when the app is silent, a long filter that tolerates an unknown fixed delay, a reference fetched by time that survives dropped frames.

### 7.2 Is there a candidate with a clear advantage?

- **speexdsp: no.** Same kind, same needs, same limits. Measured here: level in the filter, better when both talk, weaker when only the app speaks. Its one clear plus, suppression per frequency, could be added to the own canceller.
- **AEC3: yes, on paper, for "the recogniser must not hear the app".** Three things the own filter lacks are built in: delay search, suppression that works from the first block and through distortion, comfort noise. Published and reported numbers put it at about 30 dB or more when only the far end talks, also with a distorting loudspeaker model. Against it: it is known to cut the near-end voice when both talk and the echo is louder (PESQ and STOI no better than unprocessed at 0 to -10 dB; reports of 7 to 40 dB lost on a "stop"), it is a large C++ dependency, and the copy inside the app's WebRTC package cannot be called.
- **Linear filter + small neural suppressor: the best published results on real devices and for recognition**, but the public models are unproven for recognition, for Chinese and on phones, and one of the two is a young project without outside review.
- **Android's own: cannot be used.**

By the owner's rule this means: AEC3 has enough of an advantage on paper that the choice should be made by a test, not by keeping the own filter unmeasured.

### 7.3 How sure can one be without a measurement?

- **Sure:** the own canceller as wired will not reach its unit-test numbers on a phone (code plus simulation). This is not a reason to prefer a library: speexdsp would fail the same way, and AEC3 still needs complete, ordered streams.
- **Fairly sure, about three in four (my judgement):** on check 1 (words out when only the app speaks), AEC3 beats the own canceller even after the timing is fixed, because of the start-up and the distortion.
- **Open, about even:** on check 2 (the user understood while the app speaks). A well-aligned linear filter keeps the voice intact; AEC3 may remove echo and voice together. With the user 10 to 20 dB below the echo, the measurements in section 4.3 and the published results say no classical canceller is likely to do well. This may be the place for a neural suppressor, or for a different rule for interrupting (see below).
- **Unknown until measured:** how much the Pixel 4 and S21 loudspeakers distort at the volumes used; whether the `MIC` source on these phones applies gain control or noise suppression (a changing gain breaks any linear filter); how far below the echo the user's voice is at the microphone; how the recogniser reacts to leftover echo and to suppressed speech.

### 7.4 Suggestions for the test (not asked for; for whoever runs it)

- Fix the timing first, or the test measures the plumbing.
- Record once on each phone: the raw microphone copy, the exact reference samples, and their sample positions, at three volumes. Then run every candidate on the same recordings on the PC and feed each output to the same recogniser. The measure is words out (check 1) and the user's words right (check 2), not dB.
- speexdsp can be run on this PC today without any download: the installed library is callable with prototypes typed in from the public headers (section 9).
- AEC3 and the neural models need the downloads in section 8.
- A design option that lowers the bar: let the app pause its speech when the canceller sees near-end activity, and decide from what is recognised in the pause whether to stop or resume. Then the canceller needs to detect a voice, not deliver it clean. This is a product decision for the owner.

## 8. What would have to be downloaded (for approval)

Nothing below was downloaded.

| Item | Source | Version | Licence | Size | Needed for |
|---|---|---|---|---|---|
| webrtc-audio-processing | https://www.freedesktop.org/software/pulseaudio/webrtc-audio-processing/webrtc-audio-processing-2.1.tar.xz (sha256 `ae9302824b2038d394f10213cab05312c564a038434269f11dbf68f511f9f9fe`, from the release announcement) | 2.1, 2025-01-22, WebRTC M131 | BSD 3-clause | Not on the release page. The `.tar.gz` of the same release is 814,872 bytes in the FreeBSD ports record | AEC3 on the PC; source for an Android build |
| abseil-cpp headers and source | https://github.com/abseil/abseil-cpp (an LTS release that 2.1 accepts) | To be chosen | Apache 2.0 | Not checked | Building the above. This PC has abseil 20220623 libraries without headers |
| Meson and Ninja | Ubuntu packages `meson`, `ninja-build` | Distribution | Apache 2.0 | A few MB | Building the above as released; not installed here. A hand-written compile script would avoid them |
| webrtc-aec3 (AEC3 alone, CMake) | https://github.com/Enaium/webrtc-aec3 ; bindings `cn.enaium.webrtc:webrtc-aec3-kmp:1.0.3` | 1.0.3, commit 4252234 | MIT wrapper, BSD 3-clause WebRTC code | Not stated | A shorter way to AEC3 on Android. Not vetted; bindings need Kotlin 2.4 |
| speexdsp source | https://downloads.xiph.org/releases/speex/speexdsp-1.2.1.tar.gz | 1.2.1, 2022-06-24 | BSD 3-clause | 901 K | Only for an Android build. Not needed for PC tests |
| DTLN-aec models | https://github.com/breizhn/DTLN-aec , folder `pretrained_models` | Last change 2022-04-26 | MIT | `dtln_aec_128_1.tflite` 1,996,600 + `_2` 5,277,012 bytes; 256: 5,544,248 + 9,999,700; 512: 17,358,136 + 24,163,668 | Neural candidate |
| A TensorFlow Lite runtime for Python | PyPI `ai-edge-litert` or `tflite-runtime` | Current | Apache 2.0 | A few MB (not checked) | Running DTLN-aec on the PC. This PC's system Python has no numpy either |
| LocalVQE code | https://github.com/localai-org/LocalVQE (with its GGML submodule) | No tagged release; v1.3 "current" | Apache 2.0 | Not checked | Neural candidate |
| LocalVQE weights | https://huggingface.co/LocalAI-io/LocalVQE | See names | Tagged apache-2.0 | `localvqe-v1.4-aec-200K-f32.gguf` 2.92 MB; `localvqe-pi-aec-v1-49k-f32.gguf` 2.33 MB; `localvqe-v1.4-aec-2.7K-f32.gguf` 16.9 kB; `localvqe-v1.2-1.3M-f32.gguf` 5.17 MB; `localvqe-v1.3-4.8M-f32.gguf` 19.3 MB | Neural candidate |
| NKF-AEC | https://github.com/fjiang9/NKF-AEC | - | None stated in the repository | - | Not recommended until the licence is clear; needs PyTorch |

## 9. How the PC numbers were produced

- **The unit test as compiled.** `java -cp app/build/tmp/kotlin-classes/debug:app/build/tmp/kotlin-classes/debugUnitTest:<kotlin-stdlib 2.0.0>:<junit 4.13.2>:<hamcrest 1.3> org.junit.runner.JUnitCore com.jetzhu.aac.converse.EchoCancellerTest`, run from the repository root with the JDK in `/home/eavision/jdk17`. The jars are in the Gradle cache. Nothing was compiled or written in the repository.
- **Variations.** Scratch Java drivers in `/tmp/aec_sim/java` (`Sim.java`, `Trace.java`, `ByTime.java`, `Dump.java`; the speexdsp script is `/tmp/aec_sim/speex_run.py`; none of it is in the repository, and `/tmp` may be cleared). The main driver builds the unit test's scene with the same Kotlin random generator and seed, and calls the app's compiled `Aec` and `EchoCanceller`. It varies: the `tanh` on or off, the level of the second voice, the length of the run, and the timing. For timing errors the reference is taken by straight-line interpolation at a fractional position, as `PlaybackTap.fill` does, with an offset drawn anew for each 100 ms frame; capture times are cut to whole milliseconds as in `AudioRecorderEngine`.
- **speexdsp.** A scratch Python script calls the installed `libspeexdsp.so.1` through `ctypes`. Prototypes and request codes were typed in from the public headers (`speex_echo.h`: `speex_echo_state_init(frame, tail)`, `speex_echo_ctl(st, 24 /* set sampling rate */, &rate)`, `speex_echo_cancellation(st, rec, play, out)`; `speex_preprocess.h`: `speex_preprocess_state_init(frame, rate)`, `speex_preprocess_ctl(pp, 24 /* set echo state */, st)`, `speex_preprocess_run(pp, frame)`; 18 = noise suppress, 20 and 22 = echo suppress). Input: the same scenes, written by the Java driver as raw files, converted to 16-bit. Frame 128, tail 5120, sampling rate set to 16000. Microphone and reference were given sample for sample (the scene's 30 ms path delay is inside the tail).
- **Measures.** Echo reduction = energy of the microphone signal over energy of the output in a time window, as in the unit test. "Voice to rest" = project the output on the second voice to get the gain on the voice; everything else in the output is "rest".
- **Limits.** One speech sample, one synthetic room, English, exact timing unless stated, no recogniser, defaults for speexdsp, one random seed per timing case.

## 10. Sources

Code and documents in the repository: `converse/Aec.kt`, `EchoStage.kt`, `PlaybackTap.kt`, `EchoTextFilter.kt`, `ConversationController.kt`, `SpeechOut.kt`, `audio/RecordingService.kt`, `audio/AudioRecorderEngine.kt`, `audio/ConversationFeed.kt`, `sharedTest/.../EchoCancellerTest.kt`, `docs/conversation-design.md` sections 8, 11.2, 16, 17, 18, `docs/requirements.md` rows CONV-2, CONV-4, CONV-5, CONV-6, `gradle/libs.versions.toml`, `app/src/main/cpp/CMakeLists.txt`.

speexdsp:
- https://raw.githubusercontent.com/xiph/speexdsp/master/libspeexdsp/mdf.c
- https://raw.githubusercontent.com/xiph/speexdsp/master/libspeexdsp/preprocess.c
- https://raw.githubusercontent.com/xiph/speexdsp/master/include/speex/speex_echo.h and `speex_preprocess.h`
- https://www.speex.org/docs/manual/speex-manual/node7.html
- J.-M. Valin, "On Adjusting the Learning Rate in Frequency Domain Echo Cancellation With Double-Talk", IEEE TASLP 15(3), 2007 (cited in mdf.c; not read)
- https://ftp.osuosl.org/pub/xiph/releases/speex/ (file sizes)

WebRTC:
- https://webrtc.googlesource.com/src/+/refs/heads/main/api/audio/echo_canceller3_config.h
- https://webrtc.googlesource.com/src/+/refs/heads/main/modules/audio_processing/aec3/ : `aec3_common.h`, `echo_remover.cc`, `subtractor.cc`, `residual_echo_estimator.cc`, `suppression_gain.cc`, `echo_path_delay_estimator.cc`
- https://webrtc.googlesource.com/src//+/c8096273bee01b8acaba43ff335c6c25658e4dab (AECM removed, January 2026)
- https://groups.google.com/g/discuss-webrtc/c/Vzo9etfgeCE (legacy AEC removal, M81)
- https://groups.google.com/g/discuss-webrtc/c/LOPcl8-uqrc (question about a public model for the neural estimator)
- https://webrtc.googlesource.com/src/+/refs/heads/main/sdk/android/api/org/webrtc/audio/JavaAudioDeviceModule.java
- https://www.freedesktop.org/software/pulseaudio/webrtc-audio-processing/ ; https://www.freshports.org/audio/webrtc-audio-processing2/
- https://github.com/Enaium/webrtc-aec3-kmp

Android:
- https://developer.android.com/reference/android/media/audiofx/AcousticEchoCanceler
- https://developer.android.com/media/platform/sharing-audio-input
- https://developer.android.com/reference/android/media/AudioTrack#getTimestamp(android.media.AudioTimestamp)
- https://developer.android.com/reference/android/media/AudioRecord#getTimestamp(android.media.AudioTimestamp,%20int)

Papers and models:
- Westhausen and Meyer, DTLN-aec, arXiv 2010.14337; https://github.com/breizhn/DTLN-aec
- Zhou and Leng, "Residual acoustic echo suppression based on efficient multi-task convolutional neural network", arXiv 2009.13931
- Howard et al., "A neural acoustic echo canceller optimized using an automatic speech recognizer and large scale synthetic data", arXiv 2106.00856
- Panchapagesan et al., "A conformer-based waveform-domain neural acoustic echo canceller optimized for ASR accuracy", arXiv 2205.03481; follow-up Interspeech 2023 (38 to 53 % fewer word errors than the linear filter alone; search summary)
- AEC Challenge: arXiv 2009.04972 (ICASSP 2021), 2202.13290 (ICASSP 2022), 2309.12553 (ICASSP 2023)
- Yang et al., "Low-complexity acoustic echo cancellation with neural Kalman filtering", arXiv 2207.11388; https://github.com/fjiang9/NKF-AEC
- Indenbom et al., DeepVQE, arXiv 2306.03177; https://github.com/Xiaobin-Rong/deepvqe (unofficial, no echo weights)
- E2E-AEC, arXiv 2601.16774
- https://github.com/localai-org/LocalVQE ; https://huggingface.co/LocalAI-io/LocalVQE
- Stenger et al., "Adaptive Volterra filters for nonlinear acoustic echo cancellation", NSIP 1999

Project reports: the four GitHub links in section 6.2.
