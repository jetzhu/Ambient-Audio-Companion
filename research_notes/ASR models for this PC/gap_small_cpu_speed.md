# Gap 2: Qwen3-ASR speed on small x86 CPUs, and an estimate for this PC

Date: 2026-12-12. Public web pages, GitHub issues/PRs/release notes and four screenshots attached to a public GitHub issue only. Nothing was downloaded or run on this PC.

Builds on `qwen3_asr_on_cpu.md` and `verification.md`. Numbers already listed there are not repeated unless they are needed for the arithmetic (marked "known").

Terms:
- **RTF** = processing time / audio length. Lower is better. "N× realtime" is converted to RTF = 1/N.
- **Independent** = not Alibaba/Qwen. No source below is from Qwen; all are third parties: port authors, app developers, users. None is a controlled benchmark with a fixed test set, so "test set" below is whatever audio the author used.
- **est.** = my estimate, not a measurement.

This PC: i7-6600U (Skylake, 2 cores / 4 threads, 2.6 GHz base, 3.4 GHz 1-core turbo, about 3.0–3.2 GHz with 2 cores, AVX2, no AVX-512/VNNI), DDR4-2133 / LPDDR3-1866 dual channel, peak 34.1 GB/s (Intel ark: https://www.intel.com/content/www/us/en/products/sku/88192/intel-core-i76600u-processor-4m-cache-up-to-3-40-ghz/specifications.html). The memory layout of this laptop is unknown: 19 GB suggests an uneven pair of modules, so only part of it may run in dual channel.

Measured here: SenseVoice-Small int8, sherpa-onnx:
- 2 threads: RTF 0.074 on jfk.wav (11 s), 0.077 on 60 s of synthetic speech.
- 4 threads: RTF 0.084 on 246 real phone segments (32.6 min).
- Source: `docs/speech-service-design.md`.

---

## 1. Short answer

- **No one has published a Qwen3-ASR timing on a 2-core x86 laptop CPU.** None was found for N150/N305, Core i5/i7 U-series or Ryzen 3/5 mobile either. The closest measured machines are:
  - a 4-core Broadwell Xeon at 2.2 GHz (llama.cpp, Q8_0);
  - an AMD EPYC Zen 2 limited to 2 threads (sherpa-onnx int8);
  - an Intel N100 on 2 threads (a Python ONNX port);
  - a Raspberry Pi 5 on 4 threads (ONNX int4);
  - an 8-core Ryzen 4750U (transcribe.cpp, Q8_0).
- **Estimate for this PC, Qwen3-ASR-0.6B, 2 threads:**

  | Route | Estimated RTF |
  |---|---|
  | ONNX int4 "merged" (wyoming / rhasspy) | **0.22–0.35** |
  | OpenVINO int8 weight-only (custom pipeline) | **0.2–0.35** |
  | ggml Q8_0 (llama.cpp / transcribe.cpp / vendored port) | **0.3–0.5** |
  | official sherpa-onnx int8 package | **0.35–0.6** (short segments ≈ 0.45) |

- **Qwen3-ASR-1.7B on this PC:** ggml Q8_0 **0.8–1.2**; ONNX int4 **0.5–0.8**.
- **4 threads instead of 2:** expect about the same, within −10 % to +15 % (it can be slower). Every source that tested hyperthreads or more threads than physical cores found them neutral or slower for this model.
- **Confidence: medium-low (±40 %).** The 0.6B ranges straddle the RTF ≤ 0.3 "all audio" target, so a short local run is still needed if 0.6B is to replace SenseVoice for all audio. It is not needed to decide on 0.6B (or 1.7B) as a re-pass on a minority of the speech: every route fits that budget (§5).
- **The "N100, 2 threads, RTF 0.71, >15 GB on 10 minutes" finding** comes from the Hugging Face card `Daumee/Qwen3-ASR-0.6B-ONNX-CPU`. Details:
  - Model: **Qwen3-ASR-0.6B**.
  - Runtime: Python + onnxruntime. FP32 encoder, dynamic-INT8 decoder (split into `decoder_init` / `decoder_step`), with the KV cache passed through numpy on every step.
  - Audio: English LibriSpeech.
  - The >15 GB out-of-memory is a property of that port fed 10 minutes in one pass. It is not a property of the model.
  - Every runtime needs segmenting anyway: sherpa caps a pass at about 30–38 s by default, and llama.cpp's default context holds about 2.5 min of audio. Use VAD segments of 30 s or less.
  - With segmenting, the measured peak memory is 1.5–3 GB for 0.6B and 2.5–7 GB for 1.7B, depending on the runtime (§3).
- **SenseVoice on the same machines:** only RK3588 A76 cores (same core as the Pi 5), an i5-3570, the 4750U (transcribe.cpp) and Apple M5 are published. None exists for the N100, EPYC or Broadwell machines.

---

## 2. Measured CPU speeds (all independent; no vendor CPU numbers exist)

### 2a. Qwen3-ASR-0.6B

| # | Hardware | Threads | Runtime / precision | Audio | Result | Memory | Source |
|---|---|---|---|---|---|---|---|
| 1 | Intel Xeon @ 2.20 GHz, Broadwell (family 6 model 79), GCE e2-standard-8 (8 vCPU = 4 cores) | not stated | llama.cpp (via llamadart `a992f171`), **Q8_0 + Q8_0 mmproj** | jfk.wav 11 s, English | Full generation **3.03–3.36 s → RTF 0.28–0.31**. The audio part (2 encoder windows + 156-token audio prefill) took 1.95–2.01 s. The same calls were ×4.3 (encode) and ×6.9 (prefill) slower than an M4 CPU | – | https://github.com/leehack/llamadart/issues/599 (2026-09-22) |
| 2 | AMD EPYC 7642 (Zen 2, AVX2, no AVX-512; lscpu max 2.3 GHz), 192-thread server | **2** | **sherpa-onnx 1.13.0** Python, **official `qwen3-asr-0.6B-int8-2026-03-25`**, greedy, max_new_tokens 128 | de.wav **6.72 s** (German) | decode 2.968 s → **RTF 0.44**. On the sherpa author's Mac (2 threads, same file, same package) the docs show 0.743 s → RTF 0.111, so this x86 server was **4.0× slower** | – | https://github.com/k2-fsa/sherpa-onnx/issues/3569 (2026-05-02; numbers are in the attached screenshots) |
| 3 | Intel N100 (4 Gracemont cores, 3.4 GHz turbo, single-channel memory) | **2** (Docker) | Python ONNX port, **FP32 encoder + dynamic INT8 decoder** | 600 s English with RMS-silence chunks of ~30 s (19 chunks) | **RTF 0.71**, peak **5.7 GB**. "Without chunking, 10-min audio consumes 15GB+ and gets OOM-killed." | 5.7 GB peak | https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU (README) |
| 3b | same N100 section; threads not stated | ? | same | 13 LibriSpeech test-clean clips, 3.3–12.4 s | RTF 0.84–1.36; decoder about 100 ms/token. Example 12.4 s clip: encoder 3.8 s, prefill 3.2 s, decode 5.1 s for 49 tokens | – | same |
| 3c | "Desktop x86_64", CPU not named | ? | same port | ? | INT8 decoder RTF 0.32, FP32 0.63 | – | same |
| 4 | **Raspberry Pi 5** (4× A76 2.4 GHz, LPDDR4X 32-bit) | **4** | wyoming-faster-whisper, onnxruntime 1.32, **`rhasspy/qwen3-asr-0.6b-onnx-int4-merged`** (int4 MatMulNBits, accuracy_level 4 = int8 activations), with the v3.12 GQA in-place KV graph | 19.5 s English | **4.14 s → RTF 0.21** (6.34 s = RTF 0.33 before v3.12). Earlier rule of thumb: "~235 ms per second of audio". A 3.1 s command took 1.09 s | Peak 1.58 GB (v3.12). A 30 s clip took 4.16 GB with the split export and 2.87 GB merged (v3.6) | https://github.com/OHF-Voice/wyoming-faster-whisper/releases/tag/v3.12.0 ; …/v3.6.0 ; README "Prompt cost on qwen3-asr" |
| 5 | AMD Ryzen 7 5700X (Zen 3, 8C/16T) | **4 pinned to physical cores** | same int4 merged + GQA (`craigandrews/qwen3-asr-0.6b-onnx-int4-merged`), onnxruntime 1.32 | 19.5 s English | **1.76 s → RTF 0.090** (2.85 s = 0.146 before GQA). 3.2 s command with a 50-name prompt: 0.473 s | Peak 1.69 GB | https://github.com/OHF-Voice/wyoming-faster-whisper/pull/156 |
| 6 | AMD Ryzen 9 5950X | 4 | int4 merged (older revision) | 25 short commands, 8 languages | 0.50 s per command | 1.4 GB | wyoming README "The 1.7B qwen3-asr model" |
| 7 | Intel Core Ultra 5 225H (container limited to 4 cores / 4 GiB; ~3.9 cores used, 84 % on P-cores; P-cores throttled to 1.1–2.0 GHz at 105 °C; measured memory bandwidth 48.8 GB/s at 4 threads) | **4** | **onnxruntime 1.32 int8** (W8A8 MatMulInteger) → **OpenVINO 2026.4.1 + NNCF int8 weight-only**; 25 s segments, batch 4 | 300 s; also 25 s and 4.2 s clips; own zh/ja/en/ko set | 300 s: ORT 78.8 s (**RTF 0.26**) → OpenVINO 26.2 s (**RTF 0.087**). 25 s: 6.41 → 2.81 s. 4.2 s: 0.92 → 0.49 s. Decode step 17.6 ms (bandwidth floor 20 ms with 0.97 GB of weights read per step). 4 → 8 threads made 300 s **24 % slower**. Power limit 28 → 12 W: +33 % time | ORT int8 1.9–2.2 GB; OpenVINO 2.5–3.2 GB | https://www.53ai.com/news/OpenSourceLLM/2026112993786.html (reposted from the WeChat account "AI云枢", 2026-11-29; author's own CER: int4 broke the model (75 % CER), weight-only int8 was fine) |
| 8 | Intel Core i9-12900H (Windows laptop, P+E cores) | 4 / 8 | sherpa-onnx-node 2.0.1, **official 0.6B int8** | meeting utterances (product path) | **RTF 0.90 (4 threads), 1.14 (8 threads)**. The same app on Apple M5, 4 threads: 0.152 / 0.161 (zh / en) | – | https://github.com/FakeEnd/chumi/pull/35 ; https://github.com/FakeEnd/chumi/blob/main/docs/transcription.md |
| 9 | AMD Ryzen 7 PRO 4750U (8C/16T Zen 2) | not stated | transcribe.cpp CPU, Q8_0 / Q4_K_M | jfk 11 s / dots 35.3 s | known: RTF 0.17 / 0.21 (Q8_0), 0.15 / 0.19 (Q4_K_M) | not reported | https://github.com/handy-computer/transcribe.cpp/blob/main/docs/models/qwen3-asr-0.6b.md |
| 10 | "4-core Xeon" | ? | CrispASR (early version), quantisation not stated | 11 s | known: RTF ≈ 0.95 | – | https://huggingface.co/Qwen/Qwen3-ASR-0.6B/discussions/12 |
| 11 | Intel i7-14700KF | 8 (OpenBLAS) | `miemiekurisu/qwen3asr_cpu` (C/C++, safetensors; precision not stated) | not stated | "RTF ~0.3–0.5" | – | https://github.com/miemiekurisu/qwen3asr_cpu/blob/main/README.md |
| 12 | Unknown server, 64 GB+ | ? | AsrServe Docker `qwen3-asr:cpu-latest` (probably PyTorch), batch 4 | 6,820 s, 935 segments | RTF 0.33; memory then grew until OOM | – | https://github.com/Quantatirsk/AsrServe/issues/72 |
| 13 | Unknown Linux x86_64 | ? | antirez/qwen-asr (C) | 6 s clip | About 5 s once a `-ffast-math` NaN bug was fixed (189 s before) → RTF ≈ 0.8. Model size not stated | – | https://github.com/antirez/qwen-asr/issues/16 |

### 2b. Qwen3-ASR-1.7B

| Hardware | Threads | Runtime / precision | Audio | Result | Memory | Source |
|---|---|---|---|---|---|---|
| Ryzen 7 5700X | 4 pinned | ONNX int4 merged + GQA (`craigandrews/qwen3-asr-1.7b-onnx-int4-merged`) | 19.5 s English | **4.03 s → RTF 0.207** (5.54 s before GQA). That is **2.3×** the 0.6B time on the same machine | Peak 2.84 GB | wyoming PR #156 |
| Ryzen 9 5950X | 4 | int4 merged | 25 short commands | 1.0 s per command (2× the 0.6B time) | 2.5 GB | wyoming README |
| Pi 5 | 4 | – | – | The authors advise against 1.7B on a Pi 5; no number given | – | wyoming README |
| Ryzen 7 PRO 4750U | ? | transcribe.cpp Q8_0 | 11 s / 35.3 s | known: RTF 0.37 / 0.44 (2.1–2.2× 0.6B) | – | transcribe.cpp docs |
| Unnamed laptop CPU | ? | HaujetZhao GGUF (q4_k decoder + int4 ONNX encoder) | 50.2 s Chinese | known: RTF 0.39 including 7.9 s of alignment, ≈ 0.23 without; prefill 162 tok/s, decode 27.1 tok/s | – | https://github.com/HaujetZhao/Qwen3-ASR-GGUF |
| CPU not named | 4 | sherpa, int8 encoder + weight-only q8 decoder (mccma) | speechio02 / cv_zhtw | known: 4× / 6× realtime (RTF 0.25 / 0.17) | – | https://huggingface.co/mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10 |
| Xeon / i5 laptop claims (RTF 2.8; "0.85"; "2.5") | – | – | – | CSDN / 腾讯云 articles with no setup and inconsistent numbers; probably machine-written. **Not used** | – | e.g. https://tencentcloud.csdn.net/69eacbf154b52172bc6f43bf.html |

### 2c. SenseVoice-Small on comparable machines (for ratios)

| Hardware | Threads | Runtime | Audio | RTF | Source |
|---|---|---|---|---|---|
| **This PC (i7-6600U)** | 2 / 4 | sherpa-onnx int8 | jfk 11 s; 60 s synthetic; 246 real segments | 0.074 / 0.077 (2 threads); 0.084 (4 threads) | `docs/speech-service-design.md` |
| RK3588, Cortex-A76 (same core and clock as the Pi 5) | 1 / 2 / 3 / 4 | sherpa-onnx int8 | not stated | 0.099 / 0.065 / 0.049 / 0.049 | https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html |
| Intel i5-3570 (Ivy Bridge, AVX, no AVX2) | 1 / 2 | sherpa-onnx 1.13.2 int8 | 7.15 s English | 0.226 / 0.123 | https://github.com/BrettKinny/dotty-stackchan/issues/135 |
| Ryzen 7 PRO 4750U | ? | transcribe.cpp Q8_0 | 11 s / 35.3 s | known: 0.048 / 0.053 | transcribe.cpp docs |
| Apple M5 | 2 | sherpa-onnx int8 | ASCEND / CS-Dialogue clips | known: 0.031 (Qwen 0.6B int8: 0.197 → ratio 6.4) | Miri-Labs report |
| Apple M5 | 4 | sherpa-onnx-node 2.0.1 int8 | AliMeeting / AMI utterances | 0.013 / 0.014 (Qwen 0.6B int8: 0.152 / 0.161 → ratio **11.7**) | chumi `docs/transcription.md` |
| Intel N100, Pi 5, EPYC, Broadwell | – | – | – | **Not found** | – |

### 2d. CPU comparison (to place the i7-6600U)

| CPU | Cores / threads | Geekbench 6 single / multi | Vector width | Memory |
|---|---|---|---|---|
| **i7-6600U** | 2 / 4 | ≈ 1,092 / 1,937 (aggregator) | 256-bit AVX2, 2 FMA ports | 2 ch DDR4-2133, 34.1 GB/s peak |
| N100 | 4 / 4 | ≈ 1,220 / 3,129 (aggregator) | AVX2 split into 128-bit halves (Gracemont) | **1 channel** DDR5-4800 / DDR4-3200 |
| Raspberry Pi 5 | 4 / 4 | 764 / 1,604 (Raspberry Pi's own average) | 128-bit NEON with dot-product | LPDDR4X, 32-bit (~17 GB/s) |
| Broadwell Xeon 2.2 GHz, e2-standard-8 | 4 / 8 | – | AVX2 | server, share unknown |
| EPYC 7642 (2 threads used) | 2 of 96 | – | AVX2, 256-bit | 8 channels |
| Ryzen 7 PRO 4750U | 8 / 16 | – | AVX2 | LPDDR4X-4266, 2 ch |
| Core Ultra 5 225H (4 P-cores used) | 4 used | – | AVX2 + **AVX-VNNI** | DDR5-5600, 48.8 GB/s measured at 4 threads |

Sources:
- i7-6600U and N100 Geekbench: cpu-monkey via search results, https://www.cpu-monkey.com/de/compare_cpu-intel_core_i7_6600u-vs-intel_celeron_n4100 and https://www.cpu-monkey.com/en/compare_cpu-intel_core_i7_6650u-vs-intel_processor_n100. The N100 figure is from the 6650U comparison page.
- Pi 5: https://www.raspberrypi.com/news/benchmarking-raspberry-pi-5/
- N100 single memory channel: https://www.intel.com/content/www/us/en/products/sku/231803/intel-processor-n100-6m-cache-up-to-3-40-ghz/specifications.html

Placement:
- **Per core,** the i7-6600U is about as fast as one N100 or Zen 2 core on scalar code, and faster than an N100 core on 256-bit vector code. It is about 1.4× a Pi 5 A76 core on Geekbench.
- **Whole chip,** it is roughly a Pi 5 in multi-core compute (Geekbench multi 1.2×), with twice the memory bandwidth, but it has half the cores of the N100 or Pi 5.
- **Closest overall match:** an N100 or EPYC limited to **2 threads**, or roughly **half of the 4-core Broadwell Xeon**.
- **For onnxruntime int8 specifically,** the PC is *slower* than RK3588 A76 cores. SenseVoice ran at 0.049 there with 4 threads, against 0.074–0.084 here. ARM's int8 dot-product kernels beat the u8×s8 AVX2 kernels of a CPU without VNNI. This matters for every ONNX route.

---

## 3. Memory and long audio

- **Every runtime needs segments of about 30 s or less.**
  - Qwen allows at most 1,200 s per call (tech report).
  - sherpa-onnx's default `max_total_len=512` truncates output on a 30 s clip and drops audio beyond about 38 s: https://github.com/k2-fsa/sherpa-onnx/issues/4034. The KV cache is about 110 MiB per 512 positions (fp32, 28 layers).
  - llama.cpp:
    - 60 s of audio = 807 prompt tokens, so its default 2,048-token context holds about 2.5 min.
    - The server resamples and tokenizes the whole file before checking the context size: a 10-hour WAV took 8.33 GiB RSS (https://github.com/ggml-org/llama.cpp/issues/34274).
    - Partial 1 s chunks are padded with extra tokens (https://github.com/ggml-org/llama.cpp/issues/32689).
  - antirez/qwen-asr: memory grows with length in `-S 0` mode. 0.6B peak RSS was 3.25 GiB on 119 s of audio in one pass vs 2.79 GiB with 20 s segments (bf16/fp32 weights, M3 Max). 1.7B: 7.29 vs 6.71 GiB.
  - Daumee ONNX: >15 GB and out of memory on 10 minutes in one pass; 5.7 GB with 30 s chunks.
- **With segments of 30 s or less, peak RSS:**
  - 0.6B: about 1.6 GB (ONNX int4), 1.9–2.2 GB (ORT int8), 2.5–3.2 GB (OpenVINO), 2.8 GiB (antirez, non-quantised).
  - 1.7B: 2.5–2.8 GB (ONNX int4), about 6.7 GiB (antirez, non-quantised).
  - All of these fit the PC's 19 GB beside SenseVoice.
- **Pace:** encoder, prefill and decode all scale with audio length ("~235 ms per second of audio" on a Pi 5). So silence that VAD leaves in a segment costs as much as speech. Trimming silence saved about 20 % per command (wyoming v3.6.0).

---

## 4. Estimate for the i7-6600U

Common inputs:
- Qwen3-ASR produces 12.5–13 audio tokens per second of audio.
- Mandarin conversation is about 4–5 characters/s, which is about 3 text tokens per second of speech.
- 0.6B weights read per decoded token: about 0.75–0.97 GB at 8-bit, including the 151,936 × 1,024 tied embedding/lm_head. At int4 it is about half.
- Realistic bandwidth on this PC with 2 threads: about 18–25 GB/s.
- So 8-bit decode costs about 35–50 ms/token, or about 0.1–0.15 s per second of speech.
- Encoder plus prefill is about 16 GFLOP per second of audio for 0.6B. At an assumed 60–120 GFLOP/s effective throughput on 2 AVX2 cores, that is 0.14–0.28 s per second of audio.
- That 60–120 GFLOP/s comes from llama.cpp prompt-processing figures:
  - i7-8550U: 7B Q4_0 at 13.4 t/s on 4 threads (https://www.mgroeber.de/benchmarking-llamacpp-on-legacy-hardware-2.html).
  - i5-6300U (same generation as this PC): Gemma 4 E2B Q4_K_M at about 42 t/s prompt and 10 t/s generation on 2 threads (https://www.xda-developers.com/gave-old-laptop-server-local-llm-job-every-night-reads-homelab-logs/).

### 4a. Qwen3-ASR-0.6B

| Route | Method | Result |
|---|---|---|
| **ggml Q8_0** (llama.cpp mtmd, transcribe.cpp, vendored qwen3-asr.cpp) | (i) Broadwell 4C measurement (#1, 0.28–0.31) × 1.3–1.6 (half the cores, about 1.2–1.35× per-core speed) | 0.36–0.50 |
| | (ii) 4750U transcribe.cpp (0.17–0.21) × 2–2.2, assuming the tool's default of 4 threads (the docs do not say) | 0.34–0.46 |
| | (iii) transcribe.cpp same-runtime ratio to SenseVoice, 3.5–4× × 0.074–0.084 | 0.26–0.34 (optimistic: assumes the ratio holds on 2 cores and that ggml SenseVoice ≈ sherpa SenseVoice) |
| | (iv) first principles (above) | 0.25–0.45 |
| | **Estimate** | **0.3–0.5, central ≈ 0.4** |
| **ONNX int4 merged + GQA** (wyoming/rhasspy export, onnxruntime ≥ 1.32) | (i) Pi 5 measurement, 4 threads (0.21) ÷ 0.65–0.75. That factor is this PC's measured onnxruntime int8 SenseVoice speed relative to the A76: 0.049–0.055 there vs 0.074–0.084 here; the Pi 5 is assumed 0–10 % slower than the RK3588 | 0.28–0.32 |
| | (ii) 5700X, 4 pinned threads (0.090) × 2.5–3.5 (4 Zen 3 cores at ≈ 4.4 GHz vs 2 Skylake cores at ≈ 3.1 GHz, plus 2× memory bandwidth) | 0.22–0.32 |
| | **Estimate** | **0.22–0.35, central ≈ 0.28** |
| **sherpa-onnx official int8** | (i) EPYC Zen 2, 2 threads, measured 0.44 on a 6.7 s clip. Zen 2 per core ≈ Skylake; both lack VNNI. On the sherpa author's Mac, long audio with VAD ran at 0.69× the short-clip RTF (0.077 vs 0.111), so long audio ≈ 0.30 | 0.30–0.50 |
| | (ii) N100 2-thread ONNX port (0.71) ÷ 1.3–2 (Skylake has full 256-bit AVX2 and dual-channel memory) | 0.35–0.55 |
| | (iii) M5 same-package ratio to SenseVoice: 6.4× (Miri-Labs) to 11.7× (chumi) × 0.074–0.084 | 0.47–0.98 |
| | The i9-12900H at 0.90 (4 threads, Windows) is an outlier, probably from E-core scheduling and power limits | – |
| | **Estimate** | **0.35–0.6; short segments ≈ 0.45** |
| **OpenVINO int8 weight-only** (custom pipeline as in #7; not packaged anywhere) | 225H 4-thread measurement (0.087) × 2.5–4. The 225H used 4 cores and twice the bandwidth, but its P-cores were throttled to 1.1–2.0 GHz. AVX-VNNI does not matter much for weight-only decode | **0.2–0.35** (low confidence: only one source, and that pipeline is not published as a package) |
| PyTorch CPU (transformers / qwen-asr) | No small-CPU measurement found. Fp32/bf16 weights, ≈ 6 GB at the start in #7 | Expect ≥ 1. Not worth testing |

### 4b. Qwen3-ASR-1.7B

| Route | Method | Estimate |
|---|---|---|
| ggml Q8_0 | 4750U 0.37–0.44 × 2–2.2 = 0.74–0.97; 0.6B estimate × 2.1–2.3 (transcribe.cpp and wyoming ratios) = 0.63–1.15 | **0.8–1.2, central ≈ 0.9** |
| ONNX int4 merged + GQA | 0.6B int4 estimate × 2.3 (5700X ratio); 5700X 0.207 × 2.5–3.5 = 0.52–0.72 | **0.5–0.8, central ≈ 0.65** |
| sherpa (mccma weight-only q8) | No x86 small-CPU number. Roughly 2.2× the 0.6B sherpa estimate | ≈ 0.8–1.3 |

### 4c. 2 threads vs 4 threads on this 2C/4T chip

- **Evidence:**
  - wyoming v3.10.0: on an 8C/16T Ryzen 7 5700X, 16 threads took 8 % more time than 4 for qwen3-asr, and 60 % more for sherpa. Its default is now "one thread per physical core", because "a second thread on the same core slows inference down".
  - #7 (225H): 4 → 8 threads cost +24 % on 300 s.
  - This PC, SenseVoice: 2 threads (0.074, jfk) was slightly faster than 4 threads (0.084, different audio).
- **Estimate:** 4 threads ≈ the 2-thread figure × 0.9–1.15. **Use 2 threads.** The ranges in 4a and 4b apply to both settings.
- **Sustained load:** a 15 W laptop may throttle. In #7, a lower power limit cost +33 %. Add up to +30 % for all-day runs if the fan cannot hold the clock.

### 4d. How confident, and is a local run still needed?

- **Confidence: medium-low (about ±40 %).**
  - The direction is solid: 0.6B is 3–6× SenseVoice's cost, and 1.7B is 2.1–2.3× the cost of 0.6B.
  - The absolute level is not: no route has been timed on a 2-core x86.
  - The three routes rest on three different calibration machines: Broadwell 4C, EPYC 2T and Pi 5.
  - Thread counts are missing in #1 and #9.
- **Decisions the estimates already settle:**
  - **0.6B as a re-pass** on about 20 % of speech costs 0.06–0.12 extra RTF on any route. Fine.
  - **1.7B as a re-pass** on about 10–15 % of speech costs 0.07–0.18. Fine via int4 ONNX or ggml.
  - 1.7B on all audio does not fit the RTF ≤ 0.5 budget on any route.
  - The official sherpa int8 package is the slowest x86 route and also the one that lost on accuracy (verification.md A2). It should not be the first test.
- **A short local run is still needed** only for "0.6B on all audio instead of SenseVoice". The ranges straddle the ≤ 0.3 target:
  - int4 ONNX probably meets it, but its Chinese accuracy at int4 is unverified (see the caution below).
  - ggml Q8_0 probably does not meet it.
  - Suggested run: 10 min of real Mandarin phone audio, VAD segments of 30 s or less, 2 threads, two routes (ggml Q8_0 through the vendored port or llama.cpp ≥ b9169; and the int4-merged ONNX). Record RTF and peak RSS, and score both on the reference set when it exists.
  - About 1 GB of download per route; it needs jet's permission. About 30 min of machine time.
- **Accuracy caution for int4:**
  - wyoming's int4 0.6B gave LibriSpeech test-other WER 5.35 % (their normalisation) against the vendor's bf16 4.55 % (Qwen's normalisation).
  - In #7, the author's own int4 decoder broke Chinese (CER 75 %), while int8 weight-only was fine.
  - MLX 4-bit hurt CJK (known, qwen3_asr_on_cpu.md §5).
  - So int4's speed advantage is only usable after checking it on Chinese.

---

## 5. Side finding: one more accuracy point (not part of this gap)

- **chumi (independent app developer).** sherpa-onnx int8 on Apple M5, 4 threads, product path, automatic language.
  - **AliMeeting far-field, 291 utterances:** Qwen3-ASR-0.6B (official int8 package) CER **17.43 %**, SenseVoice-Small int8 **17.69 %**, Whisper large-v3-turbo 31.8 %.
  - **AMI (English meetings), 446 utterances:** WER 19.83 / 18.04 / 22.8 %.
  - Source: https://github.com/FakeEnd/chumi/pull/35 and https://github.com/FakeEnd/chumi/blob/main/docs/transcription.md
- This is the first Qwen3-ASR-vs-SenseVoice number on AliMeeting far-field. The report says none exists.
  - It shows the two **tied** on far-field meetings at int8.
  - Its absolute SenseVoice number (17.69) is far below MOSS's 37.01 on the same set name, so the subset or normalisation differs. Compare only within this source.
  - Small sample, one run.

---

## 6. Searched, nothing usable found

- Qwen3-ASR timings on N150, N305, N97, Celeron, Core i5/i7 U-series of any generation, or Ryzen 3/5 mobile: none, in English or Chinese (知乎, CSDN, 掘金, ModelScope, B站 searches surfaced only unsourced or machine-written articles).
- Qwen3-ASR on a Pi 5 through llama.cpp, sherpa-onnx or antirez: none. Only the wyoming int4 ONNX numbers above.
- antirez/qwen-asr on x86: no numbers. The README only says it runs "at speed multiple of the file length even in very modest hardware".
- The Rust ports (`huanglizhuo/QwenASR`, `ming030890/QwenASR`), predict-woo qwen3-asr.cpp and speech.cpp: Apple or GPU numbers only.
- OpenVINO official notebook (https://developer.aliyun.com/article/1712893): no timings.
- SenseVoice on the N100, Pi 5, EPYC or Broadwell: none, so the ratios in §4 are built through the RK3588 A76 and this PC's own measurement.
- `dasllama.io` claims llama.cpp needs 2.52 s for an 11 s clip with 0.6B on an M5 Max CPU (its own runtime 0.46 s), and that llama.cpp is "about half the speed" on Granite Rapids. It is a competing runtime's marketing with no thread counts, so it was not used. It hints that llama.cpp's Qwen3-ASR path is not the fastest ggml option. https://dasllama.io/articles/2026-10-28-the-need-for-speed.html

## Sources

- https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU
- https://github.com/leehack/llamadart/issues/599
- https://github.com/k2-fsa/sherpa-onnx/issues/3569 ; https://github.com/k2-fsa/sherpa-onnx/issues/4034 ; https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/pretrained.html ; https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html
- https://github.com/OHF-Voice/wyoming-faster-whisper (README; releases v3.6.0, v3.10.0, v3.12.0; PR #156)
- https://www.53ai.com/news/OpenSourceLLM/2026112993786.html
- https://github.com/FakeEnd/chumi/pull/35 ; https://github.com/FakeEnd/chumi/blob/main/docs/transcription.md
- https://github.com/handy-computer/transcribe.cpp/tree/main/docs/models
- https://github.com/BrettKinny/dotty-stackchan/issues/135
- https://github.com/miemiekurisu/qwen3asr_cpu/blob/main/README.md
- https://github.com/Quantatirsk/AsrServe/issues/72
- https://github.com/antirez/qwen-asr (README, issue #16)
- https://github.com/ggml-org/llama.cpp/issues/34274 ; https://github.com/ggml-org/llama.cpp/issues/32689
- https://github.com/HaujetZhao/Qwen3-ASR-GGUF ; https://huggingface.co/mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10
- https://www.mgroeber.de/benchmarking-llamacpp-on-legacy-hardware-2.html ; https://www.xda-developers.com/gave-old-laptop-server-local-llm-job-every-night-reads-homelab-logs/
- Intel ark i7-6600U and N100 (URLs above); https://www.raspberrypi.com/news/benchmarking-raspberry-pi-5/
