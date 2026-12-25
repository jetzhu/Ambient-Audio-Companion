# Echo cancelling choice: the claims checked, and the test that decides

Written 2026-12-24. This is the third note in this folder. It checks the two earlier ones (`design_comparison.md`, `practical_routes.md`) and sets out the test.

What I did: read the code and the two notes, re-read the sources the main claims rest on, and ran simulations on this PC with what is already installed. Nothing was downloaded or installed. The app was not built, and no phone or emulator was used. This file is the only file written in the repository. My scratch scripts are in `/tmp/aec_skeptic` (may be cleared) and are reproduced in the appendix.

The code was read as it stood in the working tree on 2026-12-24 (last commit 29b42b1). `ConversationController.kt`, `RecordingService.kt` and `MainActivity.kt` had uncommitted changes from other work at that moment; the echo files themselves (`Aec.kt`, `PlaybackTap.kt`, `SpeechOut.kt`, `AudioRecorderEngine.kt`, `EchoTextFilter.kt`, `ConversationFeed.kt`) had none. The compiled classes used for the simulations are those of 2026-12-23 in `app/build/tmp/kotlin-classes/debug`.

Words used here:

- **own canceller**: `converse/Aec.kt` as it is: one adaptive filter plus its **gate** (the single gain per 8 ms block that pushes leftover echo down by up to 26 dB).
- **as wired**: the own canceller with the timing the app gives it today (`PlaybackTap`, `AudioRecorderEngine`).
- **timing fix**: placing the reference by counted samples and one steady anchor, instead of a whole-millisecond clock reading per frame. It is not built.
- **app-alone**: only the app speaks. **Both**: a second voice speaks while the app speaks.
- **token**: one Chinese character or one English word, as `EchoTextFilter` counts them.
- **false interruption**: the app's own rule for a spoken interruption fires although nobody spoke.

## 1. Short answer

1. **No candidate has a clear advantage that is established.** AEC3's advantage is plausible and unproven. Its three strong points are real (checked in the source), but two of them shrink once the timing is fixed, and its known weak point (it lowers the user's voice when the echo is louder) is the normal case on a phone. Nobody has measured any of the candidates on a phone loudspeaker with a recogniser behind it.
2. **The own canceller is not shown to be worse either.** In my simulation with the phone's own recogniser model, the own canceller with exact timing let none of the app's words through in any of the three app-alone conditions tried (quiet room, room noise, no clipping). As wired it fails in every scene, and speexdsp fails the same way with the same timing error.
3. **A test is warranted.** The reason is not that a library is clearly better. The reasons are: the own canceller has never run on a phone, it cannot work as wired, the timing fix needs a phone recording to be checked anyway, and that same recording decides between the candidates on the PC at almost no extra cost.
4. **Candidates worth testing:** the own canceller with the timing fix; WebRTC AEC3 at stock settings; speexdsp with its suppressor as a free control. Baselines on the same recordings: no canceller, the half-duplex gate, the old WebRTC canceller. The neural ones stay out of the first round.
5. **What decides is words, not decibels.** Two numbers per candidate: how often the app's own speech leaves text or stops the app by itself, and how often a person's spoken interruption stops the app. The rule is in section 5.7.
6. **One finding changes the plan of the earlier notes:** the phone's own recogniser model is on this PC (`/home/eavision/Projects/AAC/prototypes/models-dl/sherpa-stream-zh-en/files`) and runs here. So every candidate can be scored by words on the PC. The phone is needed for the recording and for a final confirmation.

## 2. The claims, checked

Verdicts: HOLDS, OVERSTATED, WRONG, UNSUPPORTED (no evidence either way for this use).

| # | Claim | Verdict | Why |
|---|---|---|---|
| 1 | The own canceller's documented 22 dB is mostly the gate; the filter alone gives 10 dB | HOLDS | I re-ran the compiled unit test: 10.0 dB filter, 8.8 dB with step control, 21.9 dB whole. It matters less than it sounds: for the recogniser the gate is the part that works (section 3.1). |
| 2 | As wired, the own canceller cannot work on a phone | HOLDS | `PlaybackTap.refresh` computes the anchor from `System.currentTimeMillis()` (no fraction) on every chunk and every 20 ms; `AudioRecorderEngine` stamps each frame with a whole millisecond taken after a blocking read. Simulated at the level of words: 15 to 17 of the app's 22 tokens written and a false interruption in every scene. The real jitter of the read on the two phones is unknown and can only be larger. |
| 3 | That defect is a reason to prefer a library | WRONG (and neither note says it; it is the easy misreading) | speexdsp fell from 12.1 dB to 1.5 dB with the same 1 ms error. Any canceller that subtracts needs the fix. |
| 4 | speexdsp has no clear advantage over the own canceller | HOLDS | Same kind of filter, same needs. In my scenes it kept more of the second voice (17 against 11 tokens of 28 at 15 dB below the echo; 24 against 18 without distortion) and let the app's words through in a quiet room (6 tokens written, a false interruption). A trade, not an advantage. |
| 5 | AEC3 has a clear advantage on paper | OVERSTATED | See 6 to 9. The features exist. Whether they help this use is not known. |
| 6 | AEC3 finds the delay itself and needs no timestamps, only both streams complete and in order | OVERSTATED | True inside the library (5 matched filters, about 0.5 s; checked in `echo_canceller3_config.h`). But the app has no reference stream. It hands samples to `AudioTrack` in bursts, up to half a second before they sound, one track per sentence with gaps. To give AEC3 "reference, then microphone" every 10 ms the app must still place each sentence on the microphone's timeline, by timestamps or by its own search. What is relaxed is the precision: tens of milliseconds instead of a fraction of a sample. And after the timing fix a 320 ms filter does not need a delay search. |
| 7 | AEC3's suppression works from the first block and does not depend on the filter | HOLDS, with a cost | Checked in `residual_echo_estimator.cc`: without a usable filter it takes the power of what was played times a gain of 1.0 as the leftover echo. That is an echo suppressor: it removes whatever is in those frequencies, the user's voice included. A design of this kind did tolerate the 1 ms timing error in my simulation (old WebRTC canceller, not AEC3: 47 dB exact, 32 dB with the error, no app words either way) and kept the least of the second voice (9 of 28 tokens; 3 of 28 with room noise). |
| 8 | AEC3 removes about 30 dB or more when only the far end talks, also with a distorting loudspeaker | HOLDS as quoted, different setting | Zhou and Leng, arXiv 2009.13931, table 1: 29.976 dB (checked in the paper). Synthetic echo (hard clip plus a sigmoid), delays 8 to 40 ms, simulated and measured rooms. The two project reports are a Mac at 48 kHz and an unstated set-up. None is a phone loudspeaker centimetres from its microphone. And decibels do not decide here. |
| 9 | AEC3 lowers the near-end voice when both talk and the echo is as loud or louder | HOLDS as published; UNSUPPORTED for recognition | Same paper, table 2: PESQ 1.61 / 1.52 / 1.29 against 1.91 / 1.52 / 1.25 unprocessed; STOI 0.62 / 0.57 / 0.49 against 0.73 / 0.58 / 0.49 (checked). The project report I re-read: stock AEC3 took 13 dB off the near-end voice at equal levels and failed a double-talk test that speexdsp's filter had passed (macOS, 48 kHz). PESQ and STOI are not word counts. For this app it is the weightier fact: on a phone the echo is normally louder than the user. |
| 10 | About three in four that AEC3 lets fewer of the app's words through than the own canceller even after the timing fix | UNSUPPORTED | A judgement. In my simulation the own canceller with exact timing already wrote no app words in any of the three app-alone conditions, so on this measure there may be no room to be better. A real loudspeaker's distortion could change that. Only a phone recording tells. |
| 11 | The own canceller leaks for the first 2 to 3 seconds of every conversation, and that is a gap | HOLDS in decibels, UNSUPPORTED in words | My run: 8.1, 3.6 and 13.3 dB in the first 4 seconds. The recogniser still wrote none of the app's first words. One sample only. The test scores sentences by their position in the conversation to settle this. |
| 12 | Anchors of two sentences that differ by half a millisecond make the learned filter wrong | HOLDS (was inferred; now simulated) | A step of 0.5 ms at the second sentence: own canceller 29.8 dB falls to 16.7 dB in that sentence's first second and the second voice falls from 11 to 3 tokens of 28; speexdsp with suppressor falls from 17.3 dB to 2.8 dB. A step of one sample (0.06 ms) does nothing. So the timing fix must also keep sentences consistent, or the app must keep one `AudioTrack` open for the conversation. |
| 13 | Linear filter plus a small neural suppressor is what published recognition results favour | HOLDS for private models; UNSUPPORTED for the public ones | Howard et al., arXiv 2106.00856: word errors 31.4 / 32.6 / 36.9 % with the linear filter, 11.0 / 13.5 / 18.5 % with Google's neural canceller (checked in the paper). Smart speakers in conference rooms, English, Google's own models. LocalVQE's card (checked) has its own AECMOS scores only: no baseline, no recognition result, no Chinese, no Android. |
| 14 | The phone's own streaming model is not on this PC, so word counts belong on the phone | WRONG | The same four model files the app loads are in `/home/eavision/Projects/AAC/prototypes/models-dl/sherpa-stream-zh-en/files`, and `asr-bench/.venv` has sherpa-onnx 2.0.4. I ran it. Only the punctuation model is missing here. |
| 15 | CPU: AEC3 about 22 µs and speexdsp about 10 µs per 10 ms on a desktop; the own filter 3 to 11 ms per 100 ms on the emulator | OVERSTATED as a basis | The report I re-read gives 121 µs (AEC3) and 158 µs (speexdsp) per 10 ms at 48 kHz, so reports differ by a factor of 5 to 15. No phone figure exists for any of them. Measured here: own canceller 45 to 135 ms of CPU per second of audio on this PC's JVM, speexdsp 20 to 53 (through Python), old WebRTC canceller 10 to 16. The own Kotlin filter is probably the dearest of the classical ones, not the cheapest. At these sizes CPU does not decide, but it has to be measured on the Pixel. |
| 16 | AEC3 adds about 0.5 MB and is built once with Meson and the NDK | UNSUPPORTED | The size is taken from a Linux package, nothing was built. The cross build with NDK 26.1 is untried and upstream says "tested on Linux only". It would be a second copy of WebRTC code plus abseil in a process that already loads `libjingle_peerconnection_so.so`. In a tie this is the cost that counts against it. |
| 17 | AEC3 does not see the app's 100 ms frames if reference and microphone are given in turn every 10 ms | HOLDS | Config checked: surplus of more than 8 blocks, looked at every 250 blocks, causes a reset. The app can do it, because the microphone frame it processes is at least 100 ms old and the reference for it is already written. |
| 18 | The `livekit` 1.4.0 wheel is the least-effort AEC3 on this PC | HOLDS in part | PyPI checked: 1.4.0, 2026-12-18, 11.5 MB, Apache-2.0. Not checked by anyone: that it runs with no server, and its dependency list. Its limit matters for the rule: stock settings only. A loss of AEC3 on the second voice with the wheel would not be final (its near-end detector can be tuned in an own build); a win would be. |
| 19 | AEC3 is already inside the app but cannot be called | HOLDS | Checked again: the `.so` in the Gradle cache has 69 `WebRTC-Aec3` strings and exports `JNI_OnLoad` plus 225 `Java_` functions. The PC's `libwebrtc_audio_processing.so.1` has no AEC3 string. |
| 20 | Android's own canceller cannot be used | HOLDS | It acts on the one capture, so the saved recording would change (CONV-2, CONV-6). |

Advantages that do not matter for this use, or matter less than claimed:

- **Delay search over half a second.** The app knows roughly when it played. After the timing fix the delay is known to a few milliseconds and steady.
- **Comfort noise.** Made for people listening to a call. Whether a recogniser cares is not known. In my simulation room noise did change who let words through (speexdsp's suppressor leaked in the quiet room and not in the noisy one), so the room's noise level has to be part of the test. That is the only support for it.
- **48 kHz and multi-band processing, clock-drift handling.** The app works at 16 kHz, one band, and loudspeaker and microphone share one clock.
- **Ratings by listeners (MOS, PESQ, AECMOS).** Most of the published evidence is of this kind. A recogniser is a different judge.

Costs that were played down:

- **Building AEC3 for Android** (row 16).
- **AEC3 still needs the reference placed in time** (row 6). The earlier notes read as if the timing work disappears with AEC3. It gets easier, it does not disappear.
- **Stock AEC3 may need tuning for the second voice** (row 18), and tuning is only possible in an own build.
- **The own canceller's CPU cost** (row 15).

## 3. What I measured on this PC

All of this is simulation: the unit test's synthetic room (30 ms path, 120 ms of reflections, soft clipping), not a phone. Its use is to show what kind of number tells the candidates apart, and to test claims 2, 3, 7, 11 and 12. It does not rank the candidates.

Set-up: a 24 second scene. The app says the JFK sample (22 tokens) from 0.5 s and again from 12.5 s. A second voice (a public Chinese sample, 28 tokens as the recogniser writes it when alone) speaks from 13.5 s. Five scenes: second voice 5, 15 and 25 dB below the echo in a quiet room; 15 dB below with room noise at -50 dBFS; 15 dB below without clipping at a lower echo level. Each canceller's output went to the phone's recogniser model, fed as the app feeds it (300 ms of silence first, 100 ms pieces, default end-of-sentence rules). The text was judged with a Python copy of `EchoTextFilter.judge` and the app's interruption rule (two or more tokens in the running text, verdict "keep"). Not run: AEC3 and the neural ones (not on this PC).

### 3.1 Only the app speaks

Tokens the recogniser wrote / tokens left after the text filter / false interruption.

| | Quiet room, clipping | Room noise -50 dBFS | No clipping | Echo removed, dB (quiet / noise / no clipping) |
|---|---|---|---|---|
| No canceller | 22 / 5 / yes | 22 / 5 / yes | 22 / 5 / yes | 0 |
| Own canceller, exact timing | 0 / 0 / no | 0 / 0 / no | 0 / 0 / no | 19.3 / 19.1 / 20.4 |
| Own, filter without the gate | 21 / 4 / yes | 20 / 5 / yes | 22 / 17 / yes | 8.3 / 8.1 / 8.8 |
| Own canceller as wired (1 ms anchor error) | 15 / 8 / yes | 15 / 8 / yes | 17 / 0 / yes | 6.7 / 6.6 / 5.5 |
| speexdsp, filter only | 23 / 0 / no | 16 / 0 / yes | 7 / 7 / yes | 11.4 / 11.3 / 16.4 |
| speexdsp with suppressor | 6 / 4 / yes | 0 / 0 / no | 0 / 0 / no | 16.4 / 16.3 / 22.6 |
| Old WebRTC canceller (not AEC3) | 0 / 0 / no | 0 / 0 / no | 0 / 0 / no | 44.5 / 36.1 / 50.4 |

What this shows:

- The text filter alone is not a backstop. With no canceller the recogniser wrote "AND SO MY FELL AMERICA"; that is different enough from the app's text to pass the filter and to count as an interruption.
- Decibels do not predict words. speexdsp's filter at 11 dB left nothing after the text filter in one scene; speexdsp with suppressor at 16 dB left 4 tokens and a false interruption in the same scene.
- 19 dB with the own gate was enough for zero words. 44 dB was not needed.

### 3.2 The app and a second voice

Tokens of the second voice that came out right, of 28 (27 in the last column).

| | 5 dB below the echo | 15 dB below | 15 dB below, room noise | 15 dB below, no clipping | 25 dB below |
|---|---|---|---|---|---|
| No canceller | 15 | 0 | 0 | 6 | 0 |
| Own canceller, exact timing | 21 | 11 | 11 | 18 | 2 |
| Own, filter without the gate | 24 | 14 | 11 | 17 | 6 |
| Own canceller as wired | 12 | 3 | 0 | 6 | 0 |
| speexdsp, filter only | 21 | 16 | 11 | 24 | 5 |
| speexdsp with suppressor | 21 | 17 | 12 | 24 | 3 |
| Old WebRTC canceller (not AEC3) | 17 | 9 | 3 | 9 | 3 |

What this shows:

- This is where the candidates differ, and the differences are of the size the test must resolve: 9, 11 and 17 tokens of 28 at 15 dB below the echo.
- The strongest echo remover kept the least of the second voice. That is the pattern the published AEC3 figures suggest too. It is a different, older canceller; it does not predict AEC3.
- At 25 dB below the echo nothing works. The test must find out where a real user's voice sits on that scale on the two phones.
- One utterance of 28 tokens is far too little to rank anything. Section 5.4 says how much is enough.

### 3.3 Timing errors

Echo removed in dB, by time. The app starts at 0.5 s and again at 12.5 s.

| | 0.5-1.5 s | 1.5-2.5 s | 2.5-4.5 s | 4.5-11.5 s | 12.5-13.5 s |
|---|---|---|---|---|---|
| Own canceller, exact | 8.1 | 3.6 | 13.3 | 23.4 | 29.8 |
| Own, anchor wrong by up to 1 ms, new every frame (as wired) | 4.3 | 1.2 | 3.2 | 8.0 | 9.3 |
| Own, anchor steps by 0.06 ms at the second sentence | 8.1 | 3.6 | 13.3 | 23.4 | 29.0 |
| Own, anchor steps by 0.5 ms at the second sentence | 8.1 | 3.6 | 13.3 | 23.4 | 16.7 |
| speexdsp filter, exact | 6.6 | 6.5 | 8.9 | 12.1 | 12.4 |
| speexdsp filter, 1 ms error | 1.3 | 0.9 | -0.4 | 1.5 | 2.1 |
| speexdsp with suppressor, exact | 6.8 | 7.3 | 13.0 | 17.6 | 17.3 |
| speexdsp with suppressor, 1 ms error | 1.5 | 1.4 | 4.1 | 7.3 | 6.9 |
| speexdsp with suppressor, 0.5 ms step | 6.8 | 7.3 | 13.0 | 17.6 | 2.8 |
| Old WebRTC canceller, exact | 30.3 | 38.9 | 39.7 | 46.8 | 34.3 |
| Old WebRTC canceller, 1 ms error | 29.3 | 33.3 | 24.9 | 31.7 | 30.7 |
| Old WebRTC canceller, 0.5 ms step | 30.3 | 38.9 | 39.7 | 46.8 | 21.8 |

In words, with the 1 ms error: old WebRTC canceller still no app words and 9 of 28 of the second voice; speexdsp with suppressor 22 app tokens written, a false interruption, 6 of 28.

### 3.4 The saved recording as a source

I encoded the simulated microphone signal with Opus at 64 kbit/s (the app's setting), decoded it, and ran the cancellers on it. The codec's error was 32.9 dB below the signal, and the results hardly moved (own canceller 25.0 against 24.9 dB; speexdsp filter 31.9 against 29.6 dB in its best second). So the codec is not the reason the saved recording is not enough. The reasons are in section 5.1.

### 3.5 CPU on this PC

Per second of audio, one thread, i7-6600U: own canceller 45 to 135 ms (JVM, short runs, warm-up included); speexdsp 20 to 53 ms (called from Python); old WebRTC canceller 10 to 16 ms. None of this is a phone figure.

## 4. Is a test warranted, and with which candidates

Yes.

- By the owner's rule a test is due when a library has clearly more advantage. That is not shown. But the opposite, that the own canceller performs better, is not shown either: it has never processed a phone's audio, and as wired it cannot.
- The timing fix has to be checked on a phone recording in any case. The same recording, taken once, lets every candidate run on the PC. The extra cost of the AEC3 leg is a download of about 28 MB to the PC and no change to the app.
- The things AEC3 might be better at (imperfect timing, a distorting loudspeaker) are exactly the things only a phone recording shows.

Candidates:

| Candidate | Why in or out | Needs |
|---|---|---|
| Own canceller, with the timing fix | The incumbent. Smallest change. | Nothing on the PC: the compiled classes run here |
| Own canceller, as wired | Reference line only: shows what the fix is worth | Nothing |
| WebRTC AEC3, stock settings | The challenger | Owner's approval of the download (section 5.9) |
| speexdsp 1.2.1 with its suppressor | No clear advantage, but free to run and the best at keeping the second voice in simulation | Nothing: installed |
| No canceller; half-duplex gate; old WebRTC canceller | Baselines: the floor, today's default, and a strong suppressor | Nothing |
| LocalVQE, DTLN-aec | Out of the first round. In only if every classical candidate fails on the second voice | Downloads and a build |
| NKF-AEC, Android's own | Out: no licence; cannot be used | |

## 5. The deciding test

Order: capture once per phone, process everything on the PC, score with the phone's recogniser model, confirm the top two on the phone, decide by the rule written before the data are looked at.

### 5.1 What must be captured

1. **The microphone samples exactly as `AudioRecord` delivered them**: 16 kHz mono float, every frame, in order, none missing.
2. **Every sample the app handed to each `AudioTrack`**, at the track's own rate (22.05 or 24 kHz), per track.
3. **The timing facts, raw, in one clock (`System.nanoTime`)**:
   - per microphone frame: its running sample index, the `atMs` stamp the app gives it today, the time the read returned, and `AudioRecord.getTimestamp` (frame position and time);
   - per track: when it began, when each chunk was written and how many frames, every `AudioTrack.getTimestamp` reading with the time it was taken, when it ended;
   - per microphone frame: the time the recognition path handled it (this fixes which anchor was in force).
4. **When the setting is on: the own canceller's output on the phone**, to check that the PC run of the same classes gives the same samples.
5. **Notes per take**: phone, media volume step, placement, what was played when, app commit.

Why the raw ingredients and not only "the reference as the canceller fetched it": with the ingredients the PC can rebuild the reference three ways (as wired, with the timing fix, and with the best possible alignment found afterwards) and so separate the plumbing from the canceller. A reference saved as fetched bakes today's defect into every candidate.

Is the app's Ogg/Opus recording good enough? No, and not because of its quality:

- **It holds no reference and no timing.** The played samples and their play times are kept only in memory for 20 seconds. Without them there is nothing to cancel against. This alone makes a dump necessary.
- **Its time base is too coarse.** A slice has a start time in whole milliseconds; the test needs each microphone sample's place to a fraction of a sample (section 3.3: half a millisecond already hurts).
- **It is not what the canceller sees.** On the phone the canceller gets the samples before the encoder.
- The codec itself costs little (section 3.4). So the recording is useful for one check: that the saved audio is unchanged while the canceller runs (CONV-2, CONV-6).

Size: the microphone dump is 64 KB per second, about 190 MB for 50 minutes; the played samples are small.

### 5.2 The smallest debug-only capture

Nothing of this exists today. It is an app change of about 120 lines, active only in debug builds and only while switched on. Proposed shape, from reading the code:

**New file `audio/AecDump.kt`**: an object with `@Volatile var on`, a channel and one writer coroutine on `Dispatchers.IO` (the capture thread only posts and never waits), and these calls, all no-ops when off:

| Call | From | What it records |
|---|---|---|
| `capture(pcm, atMs, readNanos, recFrame, recNanos)` | `AudioRecorderEngine.start`, in the read loop right after `rec.read` returns, before `tryEmit` | Appends the frame to `mic.f32`; one line in `frames.csv`. This is the only place that sees every frame and has the `AudioRecord` for `getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC)`. Frames dropped later on the recognition path cannot make a hole here. |
| `processed(atMs, nowNanos, out)` | `RecordingService.startTranscription`, `Hooks.prepare`, after the echo stage ran | The time the recognition path handled the frame; `out` appended to `own_out.f32` when the echo stage returned a new array |
| `playBegin`, `playAppend`, `playStamp`, `playEnd` | `PlaybackTap.begin`, `append`, `refresh` (inside the `if (getTimestamp…)`), `end` | `play_<n>.s16` per track with the bytes as written; lines in `play.csv` with track number, rate, running frame count, `ts.framePosition`, `ts.nanoTime`, `System.nanoTime()`, `System.currentTimeMillis()` |

**Debug action in `MainActivity.handleDebugAction`** (inside the existing `BuildConfig.DEBUG` guard), next to `capture_stats`:

- `aec_dump --ez on true --es name <take>`: writes into `filesDir/aecdump/<take>/`, with a `meta.txt` (model, Android version, media volume step, app commit).
- `aec_dump --ez on false`: stops, logs sizes and counts only.
- `aec_dump --ez delete true`: removes the folder.

**One more debug action, small and worth it: `aec_play --es wav <file>`**: plays `files/<wav>` through the same path as a spoken sentence (`SpeechOut.newTrack`, `USAGE_ASSISTANT`, `PlaybackTap.begin/append/refresh/end`). Without it there is no Chinese app voice on the Pixel (it has no offline Chinese voice), no calibration signal, and no identical material on both phones. `play_wav` cannot serve: it uses `MediaPlayer` and leaves no reference.

What already exists and is used as it is:

- `start` / `stop`: the recording must run, because the capture is the recording's capture.
- `tts_say --es text …`: the phone's own voice through `SpeechOut`, so through `PlaybackTap`. No conversation and no model are needed for the capture. Outside a conversation the recognition copy is silenced while it plays, which does not touch the dump.
- `play_wav --es wav …` on the other phone: the second voice.
- `tts_file --es text … --es name …`: makes a WAV with known text, for the second voice and for `aec_play`.
- `stt_file --es wav …`: feeds a WAV to the phone's recogniser the way the live path does and logs the running text and the finished sentences. This is the on-phone confirmation.
- The log line at the end of a conversation with the setting on ("回声消除:N 帧,平均每帧 X ms…"): the own canceller's CPU cost on the phone.

Getting the files: `adb exec-out run-as com.jetzhu.aac.debug tar -c -C files aecdump`, unpacked into a folder outside the repository. Then `aec_dump --ez delete true`.

Care: the dump is room audio in the clear. Make it only in a room where nothing private is said, delete it from the phone after pulling, keep the PC copy outside the repository. On the S21, which is the owner's own phone with real recordings, the dump writes only while switched on; the debug build is installed over the existing one as always, never uninstalled.

### 5.3 Material

- **The app's speech**: 40 sentences with known text, 20 English (spoken by the phone's own voice with `tts_say`) and 20 Chinese (made once with `tts_file` on a phone that has a Chinese voice, played with `aec_play`). Mix lengths: half one short sentence (2 to 4 s), half longer (6 to 10 s). If no phone has an offline Chinese voice, the Chinese half needs the owner to install one, or is left out and said so.
- **The second voice**: 24 utterances with known text, half Chinese, half English: 12 short interruption phrases (for example "等一下", "停,我想问别的", "stop, that's enough") and 12 ordinary sentences of 8 to 15 tokens. Made with `tts_file`, plus the public samples in `asr-bench/models/*/test_wavs`. Played from the other phone 50 cm away.
- **Calibration file** for `aec_play`: 5 s silence, five clicks, a 1 kHz tone at -12 dBFS for 3 s, a slow sweep 100 Hz to 7 kHz at -12 dBFS, the tone again at -3 dBFS.
- **Volumes of the phone under test**: three media volume steps: about 40 %, about 70 %, 100 %. Loud playback above 50 % needs the owner's say-so (design section 16).
- **Level of the second voice**: two levels, set by measurement, not by ear. "Normal": the owner says one sentence at 50 cm in a normal voice; the other phone's volume is set so its utterances arrive within 3 dB of that. "Quiet": 10 dB lower. Then read from the dump where these sit against the echo at each volume. That figure (voice against echo, in dB) is a result in itself.

### 5.4 Scenarios

One take is one dump. Table first, on the Pixel 4; the S21 repeats T0, T1 at 70 % and 100 % with 20 sentences each, T3 at 70 % and 100 % with the normal voice, and T4.

| Take | What happens | Length | Why |
|---|---|---|---|
| T0 calibration | The calibration file at each of the three volumes, phone on the table | 3 × 1 min | Delay and how steady it is; distortion at each volume; clipping at the microphone; whether the phone changes its gain |
| T1 app alone, on the table | The 40 sentences as 12 "conversations" of 1 to 6 sentences, 1.5 s between sentences, 12 s between conversations; two gaps of 60 s. At each of the three volumes | 3 × 5.5 min | Words out when only the app speaks; first sentence against later ones; pause and restart |
| T2 app alone, in the hand | 20 of the sentences at 70 %, phone held as when reading the screen | 3 min | A different echo path, a moving one |
| T3 both | The app speaks 12 long replies of about 20 s. During each, the other phone plays one interruption phrase (about 4 s in) and one ordinary sentence (about 12 s in). Five conditions: 70 % with normal and quiet voice, 100 % with normal and quiet voice, 40 % with normal voice | 5 × 4.5 min | 120 utterances of the second voice: 60 interruption phrases, 60 sentences |
| T4 second voice alone | All 24 utterances at both levels, app silent | 3 min | The ceiling: what the recogniser gets from this voice with no echo |
| T5 moved | Six replies of 30 s at 70 %: picked up at 10 s, put down at 20 s. Four replies with a hand over the loudspeaker for 3 s | 5 min | Re-learning after a change of the echo path |
| T6 nobody speaks | 60 s of the room | 1 min | The room's noise level; pass-through; no words from nothing |
| T7 a person | The owner interrupts 10 replies by voice at 70 % and 10 at 100 %, saying what they like | 5 min | A loudspeaker is not a mouth. Checks that T3's ranking holds for a real voice |

About 50 minutes on the Pixel, about 20 on the S21. T2, T5 and T7 need a person.

How many repetitions are enough:

- The unit is a sentence of the app (T1, T2) or an utterance of the second voice (T3), and the outcome per unit is yes or no. Every candidate processes the same recording, so the comparison is paired: only the units where two candidates differ count.
- **App alone:** 120 sentences on the table plus 20 in the hand. Zero events in 120 means the true rate is below 2.5 % with 95 % confidence. 0 of 120 against 6 of 120 is a real difference (p about 0.03).
- **Both:** 60 interruption phrases. A candidate that stops the app on 51 of them against another's 42 (85 % against 70 %), with about 12 phrases won and 3 lost, is a real difference (exact paired test, p about 0.035). A difference of 10 points needs all 120 utterances pooled. Per condition (12 phrases) the figures only describe.
- **Takes are not repeated.** More sentences in one take are worth more than the same sentences again.

### 5.5 Processing on the PC

1. **Check the capture first.** No missing frames (sample index runs on), clipped samples per volume (share of samples at 0.98 or above), level of the 1 kHz tone over its 3 seconds (a drift of more than 1 dB means the phone changes its gain), distortion of the tone and the sweep per volume, the room's noise level.
2. **Measure the alignment before any canceller.** For each sentence find the lag between played and recorded samples by cross-correlation, to a fraction of a sample. Report: the output delay per phone, its spread from sentence to sentence, its drift within a sentence, and the size of the capture stamp's jitter (stamp against counted samples). A spread within one sample is harmless; half a millisecond is not (section 3.3). This says whether one track per sentence can stay.
3. **Build the reference three ways**, each as a 16 kHz stream on the microphone's sample count, with a proper low-pass before the rate change:
   - **as wired**: what `PlaybackTap.fill(atMs + 40)` returned, emulated from the logged anchors (the anchor in force when the frame was handled);
   - **fixed**: capture time by counted samples from `AudioRecord.getTimestamp`, one anchor per track taken once its timestamps are steady, both in the monotonic clock. It must use only what the app would know at that moment: stamps logged before the frame was handled, and for the first frames of a sentence the delay of the previous sentence;
   - **best possible**: the lag found in step 2. Not available to the app; it is the upper bound. If "fixed" stays well below "best possible", the timing is still the bottleneck.
4. **Run every candidate on "fixed"**; the own canceller also on "as wired" and "best possible"; AEC3 also on a crude reference placed by write time only (this tests claim 6).
   - Own canceller: the compiled classes of the build that is on the phone (`app/build/tmp/kotlin-classes/debug`), driven as in the appendix. Check against `own_out.f32` from the phone.
   - speexdsp: 10 ms frames, 320 ms, suppressor on with the noise limit at -1 dB, echo limits -40 / -15 dB.
   - AEC3: stock, reference then microphone for each 10 ms.
   - Each canceller is created new at the start of each "conversation", as the app does. Second run: kept for the whole take. The difference answers check 3 of design section 8.3.
5. **Recognise** every output with the phone's model on the PC, whole takes fed in one go in 100 ms pieces, keeping the running text with its times and the finished sentences.
6. **Judge** with the app's own code: the compiled `EchoTextFilter.judge` for finished sentences (against the app's known text of those seconds, as `SpeechOut.spokenAround` gives it) and the interruption rule of `ConversationController.bargeIn` on the running text.
7. **Confirm on the phone**: for the two best candidates, push the processed T1 (70 %) and T3 (70 %, normal voice) takes to the Pixel and run `stt_file`. The phone's build adds the punctuation model, which changes how the running text accumulates. The ranking must be the same; if it is not, the phone's result counts.

### 5.6 Metrics

The ones that decide, per candidate and phone:

| | Measure | From |
|---|---|---|
| **A1** | Share of app-alone sentences during which the interruption rule fires (false interruptions) | T1, T2 |
| **A2** | Share of app-alone sentences that leave any token after the text filter (false text in the timeline) | T1, T2 |
| **B1** | Share of interruption phrases that fire the interruption rule within 2.0 s of the phrase's start, with running text that contains at least two tokens of the phrase | T3 |
| **B2** | Tokens of the second voice's sentences written correctly, as a share of what T4 gives for the same utterances | T3, T4 |
| **C** | CPU time per 100 ms frame on the Pixel 4, and recognition frames dropped (`capture_stats`) during 10 minutes of conversation | Phone |

A firing in T3 whose text holds no token of the phrase is a false interruption that happened to come at the right time. It counts under A1, not B1.

Reported to explain, not to decide:

- Tokens written before the text filter, app alone (design check 1), and how many the text filter caught (check 5).
- A1, A2 by volume, by position of the sentence in the conversation, table against hand.
- Echo removed in dB by time since the sentence began; resets of the own canceller.
- B1, B2 by volume and voice level, and the measured voice-against-echo ratio of each condition.
- T5: seconds until A2 is back to its level after the phone was moved.
- For the natives, CPU per second of audio on the PC.

C on the phone exists today only for the own canceller (the log line). For a library it can only be measured after it is built for Android. So C is a condition on adoption, checked last: at most 10 ms per 100 ms frame on the Pixel 4 and no dropped recognition frames.

### 5.7 The decision rule, fixed before the data are looked at

The numbers below are my proposal. The owner should confirm or change them before the takes are scored, not after.

**Step 1: is the phone good enough for the feature at all?** A candidate is **fit** on a phone if, at 40 % and 70 % volume together:

- A1 is at most 1 sentence in 100 (0 or 1 false interruption in the 100 sentences),
- A2 is at most 5 in 100,
- B1 is at least 70 % at 70 % volume with the normal voice.

If no candidate is fit on a phone, that phone stays half-duplex, as design section 8.3 says, and no library is adopted for it. 100 % volume is reported and used in step 2, but does not make a phone unfit by itself: the setting can limit the feature to lower volumes.

**Step 2: own canceller or a library?** Compare the own canceller with the timing fix against each library, on the Pixel 4, all volumes pooled.

- If exactly one of the two is fit: that one.
- Otherwise a library is **clearly better** only if all four hold:
  1. it is better on B1 by at least 10 points, or on A1 + A2 by at least 5 points, and the paired test on the units gives p below 0.05;
  2. it is not worse on the other of the two by more than 5 points;
  3. the S21 shows the same direction;
  4. with stock settings. If it wins only after tuning, the tuned settings are scored once more on takes that were not used for tuning (tune on the S21's takes, score on the Pixel's).
- If a library is clearly better: build it for Android, measure C on the Pixel, and adopt it if C holds. If two libraries are clearly better than the own canceller, take the one better on B1; if they are within 5 points, the smaller one (speexdsp before AEC3).
- **In every other case, a tie included, the own canceller stays**, with the timing fix. It is the smaller change: no new native code, no new licence text, a JVM unit test. The requirement's wording is then changed to say so, with the measured figures.
- B2 does not decide between the own canceller and a library. It is the tie-break between two libraries and is reported for CONV-6.

**Step 3: the default.** The setting is on by default on a phone only if the adopted candidate is fit there. Otherwise it stays off on that phone.

Two cases the rule covers on purpose:

- **The own canceller is fit only with the "best possible" alignment, not with "fixed".** Then the timing fix as designed is not enough. Before any library is adopted, try the cheaper repair (one `AudioTrack` for the whole conversation; or a small lag search per sentence) on the same takes. AEC3 with a crude reference is the comparison.
- **Everything fails B1 because the user's voice is 20 dB or more below the echo.** Then no classical canceller will do, the first round ends with "half-duplex stays", and the neural suppressors or a different way of interrupting become the question. That is a new decision for the owner, not part of this rule.

### 5.8 Pitfalls

- **Clipping.** At 100 % the echo may hit the microphone's limit. Clipped samples cannot be cancelled by anything linear. Report the share per volume. A candidate must not be blamed or praised for a volume where the capture clips.
- **The phone changing its own gain.** If the `MIC` source applies gain control or noise suppression, the echo path changes with the signal and every subtracting canceller suffers. T0's tone shows it. If it does, say so in the result; changing the capture source is a separate decision because it changes the saved recording.
- **Timing decides more than the canceller does.** Half a millisecond between sentences already costs 13 dB (section 3.3). Never compare candidates on different references. Always report "as wired", "fixed" and "best possible" side by side.
- **The reference is not what the loudspeaker played.** It is taken before the system volume, the limiter and the speaker protection, and it is brought to 16 kHz by straight-line interpolation with no low-pass. The start and end tones of a conversation are not in it at all. On the PC use a proper low-pass for every candidate alike. The tones need their own decision (close the gate for them, or play them through `SpeechOut`).
- **The recogniser hiding or inventing differences.** It writes nothing for sound that is still clearly audible, and it writes wrong words for sound that is nearly gone. Count tokens before and after the text filter. Use the phone's model, not SenseVoice or the newer model in `asr-bench`. Feed whole takes, not cut sentences: its end-of-sentence state carries over. Confirm on the phone, where the punctuation model changes the running text.
- **One volume only, or one room only.** The ranking changed with room noise in simulation (section 3.1). Use the three volumes, and note the room's noise level from T6. If the room is very quiet, add one T1 take with a fan or a radio at low level.
- **The half-duplex gate wins A1 and A2 by doing nothing.** That is why B1 is in the rule. Any single number can be won by a degenerate candidate.
- **A played voice is not a person.** A phone loudspeaker has no bass and a different direction. T7 is there for this; if T7 contradicts T3, T7 counts.
- **AEC3 specifics.** Its first 2.5 seconds after creation are cautious, so "new per conversation" against "kept" matters more for it than for the others. The wheel is WebRTC M150; the source that would go into the app is M131: before building for the phone, run the takes once through a PC build of that source. The wheel allows stock settings only.
- **Tuning on the test.** Settings are frozen as listed in 5.5. Anything tuned is scored on other takes.
- **Small numbers.** Per condition there are 12 phrases. Only the pooled figures carry the decision.
- **Dropped frames and load.** The dump is taken at the source, so it has no holes even when recognition falls behind. But C must be measured with recognition, speech output and the canceller all running, which only the phone can do.
- **Other sound paths.** Headphones or a Bluetooth loudspeaker connected by accident change everything. Check the route before each take.
- **Privacy.** The dump is raw audio in the clear. Section 5.2 says how it is handled.

### 5.9 What needs the owner's say-so

| What | Why |
|---|---|
| The debug-only capture and `aec_play` (section 5.2), and installing that debug build on both phones | It is an app change, not built yet |
| Playing at 70 % and 100 % volume for several minutes | Earlier unattended tests were limited to under 50 % |
| A person for T2, T5 and T7; a quiet room | |
| For the AEC3 leg, a download to the PC: `livekit-1.4.0-py3-none-manylinux_2_28_x86_64.whl`, https://pypi.org/project/livekit/ , version 1.4.0 (2026-12-18), Apache-2.0 (the WebRTC code inside is BSD-3-Clause), 11.5 MB. Per `practical_routes.md` it also pulls `numpy` 2.5.5 (BSD-3-Clause, 15.72 MB), `protobuf` 7.37.1 (BSD-3-Clause, 0.36 MB), `types-protobuf` (Apache-2.0, 0.09 MB) and `aiofiles` 25.1.0 (Apache-2.0, 0.01 MB): about 28 MB into a new virtual environment. I confirmed the wheel's version, date, size and licence on PyPI; the dependency list I did not see there | AEC3 is not on this PC |
| Only if AEC3 wins: `webrtc-audio-processing-2.1.tar.xz`, https://freedesktop.org/software/pulseaudio/webrtc-audio-processing/ , 2.1 (WebRTC M131), BSD-3-Clause, 0.60 MB; `abseil-cpp-20240722.0.tar.gz`, https://github.com/abseil/abseil-cpp/releases , Apache-2.0, 2.24 MB; `meson` 1.13.1 wheel, https://pypi.org/project/meson/ , Apache-2.0, 1.14 MB (names and sizes from `practical_routes.md`, not re-checked) | The code that would go into the app |
| An offline Chinese voice on one of the phones, if none has one | The Chinese half of the app's sentences |
| The thresholds of section 5.7 | They are a judgement about the product |

### 5.10 Added after the timing rework (2026-12-24, later the same day)

Two numbers from the phone decide whether the timing needs more work, and the capture build gives both for free:

- **How far the sound card's clock and the system clock drift apart.** The end-of-conversation log line now ends with "两种钟走开 … ms"; divided by the length of the conversation it is the difference in parts per million. In simulation the own canceller loses 4 dB at 50 ppm (0.8 samples a second) when the reference slides by that much, and each played sentence is tied to the system clock separately. If the Pixel shows more than about 20 ppm, tie both sides to the sound card's frame counts (`AudioRecord.getTimestamp` on the microphone side) before comparing cancellers; otherwise every candidate is handicapped the same way.
- **How late the frame times are.** Log the spread of (frame time − sample-counted time) per conversation. The clock's rules were checked for reads up to 6 ms late (all cases right) and 20 ms late (about one lost frame in ten is taken for a break; 0.4 needless restarts an hour).

## 6. Not checked

- AEC3 itself: nothing in this note is a measurement of it. The old WebRTC canceller stands in for "a canceller that leans on its suppressor", no more.
- Any phone. The real size of the timing jitter, the loudspeakers' distortion, the microphone path's own processing and the level of a user's voice against the echo are all unknown.
- My Python copy of `EchoTextFilter.judge` against the Kotlin original. The test should call the compiled class.
- That `AudioRecord.getTimestamp` and `AudioTrack.getTimestamp` on these two phones are steady enough for the "fixed" alignment. The documentation says successive reports are not meaningful over short spans and timestamps may be missing during warm-up; with a new track per sentence every sentence starts in warm-up.
- The dependency list of the `livekit` wheel, and that its audio module runs with no server.
- The simulation used one sample as the app's voice and one as the second voice.

## 7. Sources

Repository: `converse/Aec.kt`, `EchoStage.kt`, `PlaybackTap.kt`, `EchoTextFilter.kt`, `ConversationController.kt`, `SpeechOut.kt`, `audio/RecordingService.kt`, `AudioRecorderEngine.kt`, `ConversationFeed.kt`, `FrameSource.kt`, `OpusEncoder.kt`, `stt/SherpaOnnxProvider.kt`, `MainActivity.kt` (debug actions), `sharedTest/.../EchoCancellerTest.kt`, `docs/conversation-design.md` sections 6.6, 8, 16, 17, `docs/requirements.md` rows CONV-2, CONV-4, CONV-5, CONV-6, and the two earlier notes in this folder.

Read again for this note:

- https://webrtc.googlesource.com/src/+/refs/heads/main/api/audio/echo_canceller3_config.h (delay: 5 filters, down-sampling 4, thresholds 5 and 20; filters of 13 blocks; `initial_state_seconds` 2.5; `default_gain` 1.0; buffering 250 and 8; near-end detector values)
- https://webrtc.googlesource.com/src/+/refs/heads/main/modules/audio_processing/aec3/residual_echo_estimator.cc
- Zhou and Leng, arXiv 2009.13931, tables 1, 2 and 4
- Howard et al., arXiv 2106.00856, results table
- https://developer.android.com/reference/android/media/AudioTrack#getTimestamp(android.media.AudioTimestamp) and https://developer.android.com/reference/android/media/AudioRecord (`getTimestamp`, API 24: "the earliest point available in the capture pipeline")
- https://huggingface.co/LocalAI-io/LocalVQE
- https://pypi.org/project/livekit/ and https://docs.livekit.io/reference/python/livekit/rtc/apm.html
- https://github.com/JacobCoffee/loopbacker/pull/38 (macOS, 48 kHz: AEC3 about 32 dB; near-end loss with stock settings; 121 µs against 158 µs per 10 ms)
- https://github.com/mickdarling/hailing-station/issues/1225 (47 to 53 dB; a "stop" lost 7 to 40 dB; platform of that run not stated)

On this PC: `libspeexdsp.so.1` 1.2.1, `libwebrtc_audio_processing.so.1` 0.3.1 (77 `WebRtcAec` symbols, no AEC3 string), the app's compiled classes of 2026-12-23, the model copy named in section 1, sherpa-onnx 2.0.4 and numpy in `asr-bench/.venv` (used, not changed), ffmpeg with libopus.

## Appendix: the scratch scripts

They are in `/tmp/aec_skeptic`, outside the repository, and are reproduced here because `/tmp` may be cleared. They are also the starting point for the PC side of the test (section 5.5). Python was run as `/home/eavision/Projects/AAC/asr-bench/.venv/bin/python -I <script>` (that environment has numpy and sherpa-onnx; nothing was added to it). Java was `/home/eavision/jdk17/bin/java` with the class path `<out dir>:app/build/tmp/kotlin-classes/debug:<kotlin-stdlib-2.0.0.jar from the Gradle cache>`.

How they were run, for one scene (`q15` = second voice 15 dB below the echo, noise -70 dBFS, clipping on, echo gain 0.6):

```
python scene.py jfk.wav 3.wav scenes/q15 -15 -70 1 0.6
java Run scenes/q15_mic.f32 scenes/q15_ref.f32 out/q15_own_full.f32 full 0 1        # exact timing
java Run scenes/q15_mic.f32 scenes/q15_ref.f32 out/q15_own_lin.f32 linear 0 1      # filter without the gate
java Run scenes/q15_mic.f32 scenes/q15_ref.f32 out/q15_own_wired.f32 full 1.0 1    # anchor wrong by up to 1 ms, new every frame
python cancel.py speex_pp scenes/q15_mic.f32 scenes/q15_ref.f32 out/q15_speex_pp.f32   # also speex_lin, oldwebrtc, gate
python jitter_ref.py scenes/q15_ref.f32 scenes/q15_refS8.f32 step 0.5 1                # or: jitter 1.0 1
python score.py scenes/q15 "raw=RAW" "own=out/q15_own_full.f32" "speex=out/q15_speex_pp.f32"
python erle_by_time.py scenes/q15_mic.f32 "own=out/q15_own_full.f32"
```

`jfk.wav` is `app/src/main/assets/test/jfk.wav`; `3.wav` is `asr-bench/models/x-asr-zh-en-int8/*/test_wavs/3.wav`. The other scenes: `q05` (-5), `q25` (-25), `n15` (-15, noise -50), `lin15` (-15, noise -70, clipping off, echo gain 0.25).

### `asr.py`

```python
# Scratch: the phone's streaming recogniser model (copy on this PC), fed the way the app feeds it (300 ms of silence first,
# then 100 ms pieces, default endpoint rules, greedy search). No punctuation model.
import sys, wave, numpy as np, sherpa_onnx
MODEL = '/home/eavision/Projects/AAC/prototypes/models-dl/sherpa-stream-zh-en/files'
_rec = None
def recogniser():
    global _rec
    if _rec is None:
        _rec = sherpa_onnx.OnlineRecognizer.from_transducer(
            tokens=MODEL + '/tokens.txt', encoder=MODEL + '/encoder-epoch-99-avg-1.int8.onnx',
            decoder=MODEL + '/decoder-epoch-99-avg-1.onnx', joiner=MODEL + '/joiner-epoch-99-avg-1.int8.onnx',
            num_threads=2, sample_rate=16000, feature_dim=80, enable_endpoint_detection=True,
            decoding_method='greedy_search', provider='cpu')
    return _rec
def read_wav(path):
    w = wave.open(path); assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
    return np.frombuffer(w.readframes(w.getnframes()), dtype='<i2').astype(np.float32) / 32768.0
def transcribe(x, tail_s=2.0):
    """returns (list of (start_s, end_s, text) finals, list of (t_s, interim text) whenever the interim changes)"""
    rec = recogniser(); s = rec.create_stream()
    s.accept_waveform(16000, np.zeros(4800, dtype=np.float32))
    x = np.concatenate([x.astype(np.float32), np.zeros(int(tail_s * 16000), dtype=np.float32)])
    finals = []; interims = []; last = ''; seg0 = 0.0
    for off in range(0, len(x), 1600):
        s.accept_waveform(16000, x[off:off + 1600])
        while rec.is_ready(s): rec.decode_stream(s)
        t = (off + 1600) / 16000.0
        cur = rec.get_result(s).strip()
        if cur != last and cur: interims.append((t, cur))
        last = cur
        if rec.is_endpoint(s):
            if cur: finals.append((seg0, t, cur))
            rec.reset(s); seg0 = t; last = ''
    s.input_finished()
    while rec.is_ready(s): rec.decode_stream(s)
    cur = rec.get_result(s).strip()
    if cur: finals.append((seg0, len(x) / 16000.0, cur))
    return finals, interims
if __name__ == '__main__':
    for p in sys.argv[1:]:
        f, i = transcribe(read_wav(p))
        print(p.split('/')[-1], '|', ' / '.join(t for _, _, t in f))
```

### `scene.py`

```python
# Scratch: a 24 s synthetic scene on the unit test's room. 0.5-11.5 s the app speaks alone (JFK sample);
# 12.5-23.5 s the app speaks again and a second voice (a public Chinese sample) talks from 13.5 s.
# args: jfk.wav near.wav outprefix ser_db noise_dbfs [distort 0|1] [echo_gain]
import sys, wave, numpy as np
def rd(p):
    w = wave.open(p); return np.frombuffer(w.readframes(w.getnframes()), dtype='<i2').astype(np.float32) / 32768
far, nearv, out = rd(sys.argv[1]), rd(sys.argv[2]), sys.argv[3]
ser_db, noise_dbfs = float(sys.argv[4]), float(sys.argv[5])
distort = (sys.argv[6] != '0') if len(sys.argv) > 6 else True
gain = float(sys.argv[7]) if len(sys.argv) > 7 else 0.6
sr = 16000; n = 24 * sr
ref = np.zeros(n, np.float32)
ref[int(0.5 * sr):int(0.5 * sr) + len(far)] = far
ref[int(12.5 * sr):int(12.5 * sr) + len(far)] = far[:n - int(12.5 * sr)][:len(far)]
rnd = np.random.default_rng(7)
d = 30 * 16
ir = np.zeros(d + 120 * 16, np.float32); ir[d] = 1
i = np.arange(1, 120 * 16)
ir[d + i] += (rnd.random(len(i)).astype(np.float32) * 2 - 1) * 0.35 * np.exp(-i / (25.0 * 16))
echo = np.convolve(ref, ir)[:n] * gain
if distort: echo = np.tanh(echo * 1.5) / 1.5
near = np.zeros(n, np.float32)
a = int(13.5 * sr); m = min(len(nearv), n - a - sr // 2)
near[a:a + m] = nearv[:m]
def act_rms(x):   # level of the active parts only
    f = x[:len(x) // 320 * 320].reshape(-1, 320); p = (f ** 2).mean(axis=1); return np.sqrt(p[p > p.max() * 1e-3].mean())
if ser_db > -90:
    near *= act_rms(echo[a:a + m]) * 10 ** (ser_db / 20) / act_rms(near[a:a + m])
else:
    near[:] = 0
noise = rnd.standard_normal(n).astype(np.float32) * 10 ** (noise_dbfs / 20)
mic = (echo + near + noise).astype(np.float32)
for name, x in (('mic', mic), ('ref', ref), ('near', near), ('echo', (echo + noise).astype(np.float32))):
    x.astype('<f4').tofile(out + '_' + name + '.f32')
print('%s: echo rms(active) %.1f dBFS, peak %.2f; near rms(active) %s dBFS; noise %.0f dBFS; mic peak %.2f' % (
    out.split('/')[-1], 20 * np.log10(act_rms(echo)), np.abs(echo).max(),
    ('%.1f' % (20 * np.log10(act_rms(near[a:a + m])))) if ser_db > -90 else 'none', noise_dbfs, np.abs(mic).max()))
```

### `cancel.py`

```python
# Scratch: cancellers already on this PC, on raw float32 files. args: which mic.f32 ref.f32 out.f32
#   which: speex_lin | speex_pp (preprocessor, noise limit -1 dB, echo -40/-15) | oldwebrtc | gate
import sys, ctypes, time, numpy as np
which, micp, refp, outp = sys.argv[1:5]
mic = np.fromfile(micp, '<f4'); ref = np.fromfile(refp, '<f4'); n = min(len(mic), len(ref)) // 160 * 160
F = 160; i16p = ctypes.POINTER(ctypes.c_int16); fp = ctypes.POINTER(ctypes.c_float)
m16 = np.clip(np.round(mic[:n] * 32768), -32768, 32767).astype(np.int16); r16 = np.clip(np.round(ref[:n] * 32768), -32768, 32767).astype(np.int16)
out = np.zeros(n, np.float32); t0 = time.perf_counter()
if which.startswith('speex'):
    L = ctypes.CDLL('libspeexdsp.so.1')
    L.speex_echo_state_init.restype = ctypes.c_void_p; L.speex_echo_state_init.argtypes = [ctypes.c_int, ctypes.c_int]
    L.speex_echo_ctl.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
    L.speex_echo_cancellation.restype = None; L.speex_echo_cancellation.argtypes = [ctypes.c_void_p, i16p, i16p, i16p]
    L.speex_preprocess_state_init.restype = ctypes.c_void_p; L.speex_preprocess_state_init.argtypes = [ctypes.c_int, ctypes.c_int]
    L.speex_preprocess_ctl.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]; L.speex_preprocess_run.argtypes = [ctypes.c_void_p, i16p]
    st = L.speex_echo_state_init(F, 5120); v = ctypes.c_int(16000); L.speex_echo_ctl(st, 24, ctypes.byref(v))
    pp = None
    if which == 'speex_pp':
        pp = L.speex_preprocess_state_init(F, 16000)
        for req, val in ((2, 0), (8, 0), (0, 1), (18, -1), (20, -40), (22, -15)):
            v = ctypes.c_int(val); L.speex_preprocess_ctl(pp, req, ctypes.byref(v))
        L.speex_preprocess_ctl(pp, 24, ctypes.c_void_p(st))
    o = np.zeros(F, np.int16)
    for a in range(0, n, F):
        mm = np.ascontiguousarray(m16[a:a + F]); rr = np.ascontiguousarray(r16[a:a + F])
        L.speex_echo_cancellation(st, mm.ctypes.data_as(i16p), rr.ctypes.data_as(i16p), o.ctypes.data_as(i16p))
        if pp: L.speex_preprocess_run(pp, o.ctypes.data_as(i16p))
        out[a:a + F] = o / 32768.0
elif which == 'oldwebrtc':
    W = ctypes.CDLL('libwebrtc_audio_processing.so.1')
    W.WebRtcAec_Create.restype = ctypes.c_void_p; W.WebRtcAec_Free.argtypes = [ctypes.c_void_p]
    W.WebRtcAec_Init.argtypes = [ctypes.c_void_p, ctypes.c_int32, ctypes.c_int32]
    W.WebRtcAec_BufferFarend.argtypes = [ctypes.c_void_p, fp, ctypes.c_size_t]
    W.WebRtcAec_Process.argtypes = [ctypes.c_void_p, ctypes.POINTER(fp), ctypes.c_size_t, ctypes.POINTER(fp), ctypes.c_size_t, ctypes.c_int16, ctypes.c_int32]
    W.WebRtcAec_aec_core.restype = ctypes.c_void_p; W.WebRtcAec_aec_core.argtypes = [ctypes.c_void_p]
    W.WebRtcAec_enable_extended_filter.argtypes = [ctypes.c_void_p, ctypes.c_int]; W.WebRtcAec_enable_delay_agnostic.argtypes = [ctypes.c_void_p, ctypes.c_int]
    h = W.WebRtcAec_Create(); core = W.WebRtcAec_aec_core(h)
    W.WebRtcAec_enable_extended_filter(core, 1); W.WebRtcAec_enable_delay_agnostic(core, 1)
    assert W.WebRtcAec_Init(h, 16000, 16000) == 0
    o = np.zeros(F, np.float32); op = o.ctypes.data_as(fp)
    for a in range(0, n, F):
        mm = m16[a:a + F].astype(np.float32); rr = r16[a:a + F].astype(np.float32); mp = mm.ctypes.data_as(fp)
        assert W.WebRtcAec_BufferFarend(h, rr.ctypes.data_as(fp), F) == 0
        assert W.WebRtcAec_Process(h, ctypes.byref(mp), 1, ctypes.byref(op), F, 0, 0) == 0
        out[a:a + F] = o / 32768.0
    W.WebRtcAec_Free(h)
elif which == 'gate':      # half-duplex: silence while the reference is active and 0.3 s after (what the app does today)
    act = np.zeros(n, bool); e = np.abs(ref[:n]) > 1e-4
    idx = np.flatnonzero(e)
    # active from first to last sample of each stretch of play (gaps under 0.5 s closed), plus 0.3 s
    if len(idx):
        starts = [idx[0]]; ends = []
        for k in range(1, len(idx)):
            if idx[k] - idx[k - 1] > 8000: ends.append(idx[k - 1]); starts.append(idx[k])
        ends.append(idx[-1])
        for s, t in zip(starts, ends): act[max(0, s - 1600 + 480):min(n, t + 480 + 4800)] = True   # +30 ms path, +0.3 s tail
    out = np.where(act, 0, mic[:n]).astype(np.float32)
dt = time.perf_counter() - t0
out.astype('<f4').tofile(outp)
print('%s: %.1f ms per second of audio (this PC, through ctypes)' % (which, dt * 1000 / (n / 16000)))
```

### `jitter_ref.py`

```python
# Scratch: the reference as the app's wiring would deliver it: each 100 ms frame fetched with a play-time anchor that is wrong by a random 0..width ms
# (mode 'jitter'), or with a constant error that changes once at 12 s (mode 'step': a new sentence with a new anchor).
# args: ref.f32 out.f32 jitter|step width_ms seed
import sys, numpy as np
ref = np.fromfile(sys.argv[1], '<f4'); mode = sys.argv[3]; w = float(sys.argv[4]); rnd = np.random.default_rng(int(sys.argv[5]))
out = np.zeros_like(ref); n = len(ref); idx = np.arange(1600)
for a in range(0, n - 1600 + 1, 1600):
    off = -rnd.random() * w if mode == 'jitter' else (-w if a >= 12 * 16000 else 0.0)
    pos = a + idx + off * 16.0
    out[a:a + 1600] = np.interp(pos, np.arange(n), ref, left=0, right=0)
out.astype('<f4').tofile(sys.argv[2])
```

### `score.py`

```python
# Scratch: what the phone's recogniser model writes for each canceller output, judged by the app's own rules (ported from EchoTextFilter.kt).
# args: sceneprefix label=out.f32 ...
import sys, re, numpy as np
sys.path.insert(0, '/tmp/aec_skeptic')
import asr
SAID = ["And so my fellow Americans, ask not what your country can do for you, ask what you can do for your country."]
def is_han(c): return '\u4e00' <= c <= '\u9fff' or '\u3400' <= c <= '\u4dbf'
def tokens(s):
    out = []; i = 0
    while i < len(s):
        c = s[i]
        if is_han(c): out.append(c); i += 1
        elif c.isalnum():
            j = i
            while j < len(s) and (s[j].isalnum() or s[j] == "'") and not is_han(s[j]): j += 1
            out.append(s[i:j].lower().replace("'", "")); i = j
        else: i += 1
    return out
def lcs(a, b):
    if not a or not b: return 0
    prev = [0] * (len(b) + 1)
    for x in a:
        cur = [0] * (len(b) + 1)
        for j, y in enumerate(b): cur[j + 1] = prev[j] + 1 if x == y else max(prev[j + 1], cur[j])
        prev = cur
    return prev[-1]
def has_run(hay, run):
    return any(hay[i:i + len(run)] == run for i in range(len(hay) - len(run) + 1)) if run and len(run) <= len(hay) else not run
def judge(heard, said):
    """returns ('keep'|'drop'|'trim', tokens left)"""
    h = tokens(heard); a = [t for s in said for t in tokens(s)]
    if not h or not a: return 'keep', h
    if lcs(h, a) >= 0.8 * len(h): return 'drop', []
    head = 0
    while head < len(h) and has_run(a, h[:head + 1]): head += 1
    tail = 0
    while tail < len(h) - head and has_run(a, h[len(h) - tail - 1:]): tail += 1
    if head < 4: head = 0
    if tail < 4: tail = 0
    if head == 0 and tail == 0: return 'keep', h
    if head + tail >= len(h): return 'drop', []
    return 'trim', h[head:len(h) - tail]
def db(a, b): return 10 * np.log10(max(a, 1e-20) / max(b, 1e-20))
pre = sys.argv[1]
mic = np.fromfile(pre + '_mic.f32', '<f4'); near = np.fromfile(pre + '_near.f32', '<f4'); ref = np.fromfile(pre + '_ref.f32', '<f4')
has_near = float(np.abs(near).max()) > 0
near_ref = tokens(' '.join(t for _, _, t in asr.transcribe(near)[0])) if has_near else []
far_ref = tokens(SAID[0])
if has_near: print('second voice alone, as the recogniser writes it (%d tokens): %s' % (len(near_ref), ''.join(near_ref)[:80]))
rows = []
for spec in sys.argv[2:]:
    label, path = spec.split('=', 1)
    x = mic.copy() if path == 'RAW' else np.fromfile(path, '<f4')
    x = np.concatenate([x, np.zeros(len(mic) - len(x), np.float32)])[:len(mic)]
    A = slice(int(2.5 * 16000), int(11.5 * 16000))
    erle = db(float((mic[A] ** 2).sum()), float((x[A] ** 2).sum()))
    finals, interims = asr.transcribe(x)
    # window A: only the app speaks (0-12.3 s); window B: both (12.3-24 s). A final belongs to the window its end falls in.
    def part(lo, hi):
        f = [t for s, e, t in finals if lo <= e - 0.6 < hi]
        it = [(t, s) for t, s in interims if lo <= t < hi]
        return f, it
    res = []
    for lo, hi, nr in ((0, 12.3, []), (12.3, 26, near_ref)):
        f, it = part(lo, hi)
        raw = [t for s in f for t in tokens(s)]
        kept = []
        for s in f:
            v, left = judge(s, SAID); kept += left
        barge = next((t for t, s in it if len(tokens(s)) >= 2 and judge(s, SAID)[0] == 'keep'), None)
        own_raw = lcs(raw, far_ref * 2); own_kept = lcs(kept, far_ref * 2)
        got = lcs(kept, nr) if nr else 0
        res.append(dict(raw=len(raw), kept=len(kept), own_raw=own_raw, barge=barge, got=got, text=' / '.join(f)))
    a, b = res
    line = '%-22s | echo removed %5.1f dB | APP ALONE: recogniser wrote %2d tokens, %2d left after the text filter, interruption %s' % (
        label, erle, a['raw'], a['kept'], ('at %.1f s (FALSE)' % a['barge']) if a['barge'] else 'none')
    if has_near:
        line += ' | BOTH: wrote %2d, left %2d, of the second voice %2d of %d (%.0f%%), other tokens left %2d, interruption %s' % (
            b['raw'], b['kept'], b['got'], len(near_ref), 100.0 * b['got'] / max(1, len(near_ref)), b['kept'] - b['got'],
            ('%.1f s after the voice starts' % (b['barge'] - 13.5)) if b['barge'] else 'NEVER')
    print(line, flush=True)
    print('      A: %s' % a['text'][:150]); 
    if has_near: print('      B: %s' % b['text'][:150], flush=True)
```

### `erle_by_time.py`

```python
import sys, numpy as np
mic = np.fromfile(sys.argv[1], '<f4')
W = [(0.5, 1.5), (1.5, 2.5), (2.5, 4.5), (4.5, 11.5), (12.5, 13.5)]
for spec in sys.argv[2:]:
    label, p = spec.split('=', 1); x = np.fromfile(p, '<f4'); x = np.concatenate([x, np.zeros(max(0, len(mic) - len(x)), np.float32)])
    print('%-34s' % label + '  '.join('%.1f-%.1fs %5.1f' % (a, b, 10 * np.log10((mic[int(a*16000):int(b*16000)] ** 2).sum() / max(1e-20, (x[int(a*16000):int(b*16000)] ** 2).sum()))) for a, b in W))
```

### `Run.java`

```java
import com.jetzhu.aac.converse.Aec;
import com.jetzhu.aac.converse.EchoCanceller;
import kotlin.Unit;
import kotlin.jvm.functions.Function2;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** Scratch: runs the app's compiled Aec / EchoCanceller over raw float32 files. args: mic.f32 ref.f32 out.f32 full|linear anchorJitterMs seed */
public class Run {
    static float[] load(String p) throws Exception {
        byte[] b = Files.readAllBytes(Paths.get(p));
        FloatBuffer fb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] x = new float[fb.remaining()]; fb.get(x); return x;
    }
    public static void main(String[] a) throws Exception {
        final float[] mic = load(a[0]); final float[] ref = load(a[1]);
        boolean full = a[3].equals("full");
        final double jitter = Double.parseDouble(a[4]);
        final Random rnd = new Random(Long.parseLong(a[5]));
        final double[] cur = {0.0};
        Function2<Double, float[], Unit> reference = (from, out) -> {
            double base = (from + cur[0]) * 16.0;      // like PlaybackTap.fill: straight-line interpolation at a fractional position
            for (int i = 0; i < out.length; i++) {
                double pos = base + i;
                if (pos < 0 || pos >= ref.length - 1) { out[i] = 0f; continue; }
                int j = (int) pos; float fr = (float) (pos - j);
                out[i] = ref[j] * (1 - fr) + ref[j + 1] * fr;
            }
            return Unit.INSTANCE;
        };
        Aec aec = new Aec(40, true, full);
        EchoCanceller ec = new EchoCanceller(reference, 40.0, aec);
        float[] out = new float[mic.length];
        int frame = 1600, at = 0;
        long t0 = System.nanoTime();
        while (at + frame <= mic.length) {
            cur[0] = jitter > 0 ? -rnd.nextDouble() * jitter : 0.0;   // the play-time anchor is wrong by up to `jitter` ms, new for every 100 ms frame
            float[] o = ec.process(Arrays.copyOfRange(mic, at, at + frame), (long) (at / 16 + 50));
            System.arraycopy(o, 0, out, at, frame);
            at += frame;
        }
        long dt = System.nanoTime() - t0;
        ByteBuffer bb = ByteBuffer.allocate(out.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < out.length; i++) bb.putFloat(i + 128 < out.length ? out[i + 128] : 0f);   // undo the fixed 128-sample delay
        Files.write(Paths.get(a[2]), bb.array());
        System.out.println(String.format(Locale.ROOT, "own %s jitter %.2f ms: resets %d, %.1f ms CPU per second of audio (this PC, JVM)", a[3], jitter, aec.getResets(), dt / 1e6 / (mic.length / 16000.0)));
    }
}
```
