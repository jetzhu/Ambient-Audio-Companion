# Qwen3-ASR on a CPU-only x86 PC (i7-6600U, 2C/4T, AVX2, no AVX-512/VNNI)

Research date: 2026-12-12. Web sources only. Nothing was downloaded or run, except one HTTP HEAD request to read an archive's size.
Labels used below:
- **[vendor]**: numbers the Qwen team reports about its own model.
- **[3rd-party]**: numbers from someone else (port authors, uploaders, papers). Most are single-author and unreplicated.
- **[estimate]**: my own arithmetic. These are not measurements.

The Qwen model cards call every error rate "WER", including the Chinese ones. Those Chinese rows are character error rates in practice, so they are marked CER below.

---

## 1. Bottom line

1. **The realistic candidate for this PC is Qwen3-ASR-0.6B. 1.7B is too slow for all-day volume.**
   - Estimated RTF for 0.6B at 8-bit on 2 cores: about 0.3–1.0, best guess about 0.5–0.8 [estimate, §4].
   - That is borderline for the RTF ≤ 0.5 target and probably misses ≤ 0.3.
   - 1.7B is about 2–2.5× slower than 0.6B on CPU. Estimated RTF about 1.2–2 [estimate]. It could only be used for a re-pass on selected spans.
2. **Easiest way to run it: sherpa-onnx.** The PC already uses sherpa-onnx for SenseVoice (the uv cache holds sherpa_onnx 2.0.4).
   - There is an official k2-fsa package: `sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25`, 879 MB archive.
   - It has a `--qwen3-asr-hotwords` option, VAD long-file decoding and Python bindings.
   - **Caution:** a third-party test found that onnxruntime "dynamic int8" decoders can break Qwen3-ASR (1.7B: CER 16.27 % vs 3.64 % on speechio02). A weight-only 8-bit decoder fixes it. Whether the official 0.6B int8 package has the same problem is **unverified**.
3. **Second way: reuse the phone's own ggml port (`qwen3-asr.cpp`) built for x86.** It uses the same model family as the phone, includes the forced aligner, and needs no new runtime.
   - Other ggml options: llama.cpp mtmd (`llama-server` / `llama-mtmd-cli` with the `ggml-org/Qwen3-ASR-*-GGUF` files), transcribe.cpp, CrispASR, antirez/qwen-asr.
4. **Accuracy**
   - Qwen3-ASR-0.6B beats Whisper-large-v3 on every Chinese set in Qwen's own tables [vendor].
   - In one independent same-pipeline test (transcribe.cpp port, FLEURS-zh, Q8_0), Qwen3-ASR-0.6B scored 7.57 % CER against 10.12 % for SenseVoice-Small. 1.7B scored 7.14 % [3rd-party].
   - Going from 8-bit to Q4_K_M costs a little on English. The cost on Chinese is less clear: in one MLX test, FLEURS-zh CER went from 7.71 % to 8.41 %.
5. **No larger open Qwen ASR exists.**
   - Qwen-Audio-3.0-ASR (Sep 2026) and Qwen-Audio-3.1-ASR (Oct 2026) are MoE models. On 2026-12-12 they appear to be API-only: no repos under `huggingface.co/Qwen`, and sources disagree.
   - Qwen3-Omni-30B-A3B (open, Apache-2.0) is far beyond 19 GB RAM / 2 cores.
   - Qwen2.5-Omni-3B/7B are open but slower and not more accurate than Qwen3-ASR-1.7B on WenetSpeech.

---

## 2. Models and what they can do

All from the official model cards, GitHub README and technical report [vendor] unless marked otherwise.

- Sources:
  - https://huggingface.co/Qwen/Qwen3-ASR-0.6B
  - https://huggingface.co/Qwen/Qwen3-ASR-1.7B
  - https://github.com/QwenLM/Qwen3-ASR
  - https://arxiv.org/html/2601.21337 (technical report)
- **Releases:**
  - 2026-01-29: Qwen3-ASR-0.6B, Qwen3-ASR-1.7B and Qwen3-ForcedAligner-0.6B.
  - 2026-06-26: native Transformers support, with new `-hf` repos (`Qwen/Qwen3-ASR-0.6B-hf`, `-1.7B-hf`, `Qwen3-ForcedAligner-0.6B-hf`; transformers ≥ 5.13.0).
- **License:** Apache-2.0 for all three.
- **Languages:** 30 languages plus 22 Chinese dialects. Language ID is automatic when `language=None`.
  - LID accuracy, average of MLS, CommonVoice, MLC-SLM and Fleurs: 0.6B 96.8 %, 1.7B 97.9 %, Whisper-large-v3 94.1 % (tech report Table 6).
- **Architecture:** AuT audio encoder (Fbank features downsampled 8× to 12.5 tokens/s, dynamic attention window of 1–8 s) feeding a Qwen3 LLM decoder (0.6B / 1.7B).
- **Long audio:** at most 1200 s (20 min) per inference for ASR and 300 s for the aligner (tech report Table 1). In practice, use VAD segments.
  - One ONNX port says a 10-minute file without chunking used more than 15 GB and was OOM-killed (https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU).
- **Timestamps:** only through the separate **Qwen3-ForcedAligner-0.6B**: word/character level, 11 languages, up to 5 min.
  - AAS (average timing error) on human-labelled data: 32.4 ms, against 101.2 ms for NFA and 141.3 ms for Monotonic-Aligner (Table 9).
  - Timestamps are not available in streaming mode.
  - **CPU cost is high:** in one port on an unnamed laptop CPU, aligning 50 s of audio took 7.9 s (https://github.com/HaujetZhao/Qwen3-ASR-GGUF).
- **Context / hotword biasing:** the model was trained to use "context tokens inside the system prompt as background knowledge", and context-biasing data was used in fine-tuning (tech report). No evaluation is published.
  - Transformers `-hf`: `apply_transcription_request(..., prompt="Vocabulary: ...")` (https://huggingface.co/Qwen/Qwen3-ASR-0.6B-hf).
  - sherpa-onnx: `--qwen3-asr-hotwords="a,b,c"`. In the doc's own example, hotwords changed the output, but it still did not match the reference.
  - antirez/qwen-asr: `--prompt` (its README calls the effect "very soft"), plus `--past-text` for context across segments.
- **Streaming:** officially only with the vLLM backend (2 s chunks), without timestamps.
  - Streaming average WER for 1.7B: 3.33, against 2.69 offline [vendor]. Fleurs-zh: 2.84 streaming vs 2.41 offline.
  - Not needed for re-transcribing on the PC.
- **Code-switching (Mandarin–English), far-field, overlapping speech:** **no published ASR numbers** from Qwen.
  - The nearest Qwen results are internal sets: ExtremeNoise 17.88 (0.6B) / 16.17 (1.7B), and Dialog-Mandarin 7.06 / 6.54 [vendor, internal sets].

### Vendor accuracy (model card; Chinese rows = CER %, English rows = WER %)

| Set | Whisper-large-v3 | Fun-ASR-MLT-Nano | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B |
|---|---|---|---|---|
| WenetSpeech test_net / test_meeting (CER) | 9.86 / 19.11 | 6.35 / – | 5.97 / 6.88 | 4.97 / 5.88 |
| AISHELL-2 test (CER) | 5.06 | – | 3.15 | 2.71 |
| SpeechIO (CER) | 7.56 | – | 3.44 | 2.88 |
| Fleurs-zh (CER) | 4.09 | 3.51 | 2.88 | 2.41 |
| CV-zh (CER) | 12.91 | 6.20 | 6.89 | 5.35 |
| KeSpeech (CER) | 28.79 | – | 7.08 | 5.10 |
| Internal ExtremeNoise | 63.17 | 36.55 | 17.88 | 16.17 |
| Internal Dialog-Mandarin | 14.01 | 7.32 | 7.06 | 6.54 |
| LibriSpeech clean / other (WER) | 1.51 / 3.97 | 1.68 / 4.03 | 2.11 / 4.55 | 1.63 / 3.38 |
| GigaSpeech (WER) | 9.76 | – | 8.88 | 8.45 |

Source: https://huggingface.co/Qwen/Qwen3-ASR-0.6B. Evaluated with vLLM, bf16 and greedy decoding. SenseVoice is not in Qwen's tables.

### Independent comparison with SenseVoice (same runtime, same normalisation)

Source: transcribe.cpp per-model docs, Q8_0 GGUF, FLEURS, measured 2026-09 [3rd-party, port author]:
- https://github.com/handy-computer/transcribe.cpp/blob/main/docs/models/qwen3-asr-0.6b.md
- https://github.com/handy-computer/transcribe.cpp/blob/main/docs/models/qwen3-asr-1.7b.md
- https://github.com/handy-computer/transcribe.cpp/blob/main/docs/models/sensevoice-small.md

| FLEURS (Q8_0) | SenseVoice-Small | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B |
|---|---|---|---|
| zh, CER | 10.12 % | 7.57 % (upstream Python reference 7.6 %) | 7.14 % |
| yue, CER | 37.44 % | 7.91 % | 6.13 % |
| en, WER | 7.14 % | 4.23 % | 3.23 % |
| LibriSpeech test-clean, WER | 3.13 % | 2.11 % | 1.62 % |

Absolute FLEURS-zh numbers are higher than the vendor's 2.88 / 2.41. This is presumably a stricter text normalisation (my reading; the doc does not explain it). The ranking is the useful part.

Other comparisons:
- On the Wu-dialect benchmark WS-Wu-Bench: SenseVoice-small 46.85 % CER vs Qwen3-ASR 29.31 % (https://huggingface.co/ASLP-lab/WenetSpeech-Wu-Speech-Understanding) [3rd-party research lab, dialect set].
- An independent paper reports Qwen3-ASR-1.7B on AISHELL-1 at 1.40 / 1.51 % CER (https://arxiv.org/pdf/2604.08003) [3rd-party; not verified beyond the search snippet].
- No independent Chinese code-switching or far-field comparison of the two was found.

---

## 3. CPU runtimes as of 2026-12

| Runtime | Qwen3-ASR status | Quantizations / files | Notes for this PC |
|---|---|---|---|
| **sherpa-onnx** (k2-fsa) | Official support (`OfflineQwen3ASRModel`, `--qwen3-asr-*` flags) | Official **0.6B int8 only**: conv_frontend.onnx 42M, encoder.int8.onnx 174M, decoder.int8.onnx 721M, tokenizer; archive 878,702,423 bytes. 1.7B: fp32 on ModelScope `zengshuishui/Qwen3-ASR-onnx` (`model_1.7B`), plus community int8 builds | Already on the PC (sherpa_onnx 2.0.4 in the uv cache). Hotwords, VAD+offline long files, Python. Watch the int8-decoder problem (§5) |
| **llama.cpp mtmd** | Merged in PR #19441 (2026-04-12, build b8769). Chunking and preprocessing fix in PR #23073 (build b9169) | `ggml-org/Qwen3-ASR-0.6B-GGUF`: Q8_0 805 MB + mmproj Q8_0 214 MB (BF16 1.51 GB + 379 MB). `ggml-org/Qwen3-ASR-1.7B-GGUF`: Q8_0 2.17 GB + mmproj Q8_0 356 MB (BF16 4.07 GB + 642 MB). Apache-2.0 | `llama-server -hf ggml-org/Qwen3-ASR-0.6B-GGUF` gives an OpenAI-style API. No forced aligner. The first version used plain 30 s chunks, and early users reported wrong or short output (PR #22343, closed unmerged), so use a recent build |
| **qwen3-asr.cpp** (vendored in the app, `app/src/main/cpp/qwen3-asr/`) | Already in use on the phones, with forced_aligner | The phone uses `qwen3-asr-0.6b-q8_0.gguf` (1.35 GB per `docs/session-notes-2026-05-19-qwen-integration.md`) | Builds for x86 by restoring `-march=native` (that flag was removed for the NDK build). No public x86 benchmark found for this exact port |
| **transcribe.cpp** (handy-computer, MIT) | Supported, tinyBLAS CPU path | `handy-computer/Qwen3-ASR-0.6B-gguf`: Q8_0 850 MB, Q6_K 690 MB, Q5_K_M 645 MB, Q4_K_M 590 MB. 1.7B: Q8_0 2.19 GB … Q4_K_M 1.32 GB | Best public CPU speed data (§4). No timestamps or VAD for Qwen3-ASR; accepts up to ~87 min per call |
| **CrispASR** (ggml, whisper.cpp fork) | Supported, incl. forced aligner (`-am`) | `cstr/qwen3-asr-0.6b-GGUF`: Q4_K 513 MB … F16 1.8 GB | Author: "10.5 s for 11 s audio on a 4-core Xeon" (RTF ≈ 0.95) [3rd-party] |
| **antirez/qwen-asr** (C, MIT) | 0.6B and 1.7B | Reads BF16 safetensors directly. CPU encoder in F32 | M3 Max CPU: 0.6B 8–13× realtime, 1.7B 3–8× realtime. AVX kernels file exists; no x86 numbers |
| **HaujetZhao/Qwen3-ASR-GGUF** | ONNX encoder (int4) + llama.cpp decoder (q4_k) + aligner | Downloaded from GitHub Releases | CPU-only, unnamed laptop CPU, 1.7B: RTF 0.390 *including* 7.9 s of alignment for 50.2 s of Chinese audio. Prefill 162 tok/s, decode 27.1 tok/s [3rd-party] |
| **OpenVINO** | Intel/ModelScope tutorial (2026-02-24, OpenVINO ≥ 2025.4, NNCF int8); community `dseditor/Qwen3-ASR-0.6B-INT8_ASYM-OpenVINO` | – | No published CPU speed. Another OpenVINO ASR card warns that int8 weight-only can be *slower* than fp16 on x86 |
| **Transformers (PyTorch)** | Native since v5.13.0 | BF16 safetensors: 0.6B 1.88 GB, 1.7B 4.7 GB | Works on CPU but is the slowest option; no CPU numbers published |
| **vLLM CPU** | Model supported | – | vLLM docs: x86 needs `avx512f` (recommended); `avx2` gives "limited features". Not worth it on this PC |
| CTranslate2, MLC | No Qwen3-ASR support found | – | – |
| Other ONNX ports | `Daumee/Qwen3-ASR-0.6B-ONNX-CPU` (fp32 encoder + int8 decoder, ~2.5 GB) | – | Intel N100, Docker, 2 threads, 600 s file with VAD chunking: RTF 0.71 avg, 5.7 GB peak RAM [3rd-party, English LibriSpeech] |

Fine-tunes of the same architecture exist (Rumble-2-Flash 0.5B, Mega-ASR 1.7B and others). Rumble-2-Flash reports AISHELL-1 CER 7.31 %, which is much worse on Chinese, so none is relevant here.

---

## 4. Speed: published numbers and estimates for the i7-6600U

### Published CPU numbers (all [3rd-party])

| Source | Hardware | Model / quant | Audio | Speed |
|---|---|---|---|---|
| transcribe.cpp docs (2026-09-14) | AMD Ryzen 7 PRO 4750U (8C/16T Zen 2, AVX2, no AVX-512), CPU backend, threads not stated | **SenseVoice-Small Q8_0** | jfk 11 s / dots 35.3 s (English) | 20.7× / 18.8× realtime → **RTF 0.048 / 0.053** |
| same | same | **Qwen3-ASR-0.6B Q8_0** | same | 5.91× / 4.68× → **RTF 0.17 / 0.21** |
| same | same | Qwen3-ASR-0.6B Q4_K_M | same | 6.58× / 5.23× → RTF 0.15 / 0.19 |
| same | same | **Qwen3-ASR-1.7B Q8_0** | same | 2.68× / 2.26× → **RTF 0.37 / 0.44** |
| same | same | Qwen3-ASR-1.7B Q4_K_M | same | 3.14× / 2.70× → RTF 0.32 / 0.37 |
| sherpa-onnx docs | not stated (log paths suggest the author's Mac) | 0.6B int8, **2 threads** | lei-jun-test.wav, 272 s **Chinese**, VAD | **RTF 0.077**. English Obama.wav 334 s: RTF 0.103. Short clips: RTF 0.10–0.17 |
| sherpa-onnx docs, same author | not stated | SenseVoice int8, **1 thread** | zh.wav 5.6 s | RTF 0.098 (other clips 0.09–0.13) |
| Daumee ONNX | Intel N100, 2 threads (Docker) | 0.6B, fp32 encoder + int8 decoder | 600 s with VAD | RTF 0.71. Short clips on 4 cores: 0.84–1.36. "~100 ms/token" decode |
| CrispASR author | "4-core Xeon" | 0.6B, quant not stated | 11 s | RTF ≈ 0.95 |
| mccma sherpa 1.7B q8 | CPU not stated, 4 threads | 1.7B, int8 encoder + weight-only q8 decoder | speechio02 / cv_zhtw (Chinese) | 4× / 6× realtime (RTF 0.25 / 0.17) |
| HaujetZhao | laptop CPU (machine also has an RTX 5050), threads not stated | 1.7B q4_k + int4 encoder + aligner | 50.2 s Chinese | RTF 0.39 with alignment, about 0.23 without |
| App's own note (2026-05-19) | Tensor G1 phone, 2 threads (X1/A76 big cores) | 0.6B q8_0, qwen3-asr.cpp | short segments / 30-min recording | RTF 1.05 short; 1.5–1.7 after thermal throttling |

### Estimates for this PC (i7-6600U, 2C/4T, about 3.1 GHz all-core, DDR4) — all **[estimate]**

Measured on this PC: SenseVoice-Small int8 via sherpa-onnx RTF 0.084.

- **A. Same-runtime ratio from transcribe.cpp.** On the 4750U, Qwen3-ASR-0.6B Q8_0 takes 3.5–4× the time of SenseVoice, and 1.7B takes about 8×.
  - Applied to this PC's 0.084: 0.6B ≈ **0.30–0.34**, 1.7B ≈ **0.7**.
  - Optimistic, because SenseVoice is non-autoregressive and parallelises perfectly. The decoder part of Qwen does not.
- **B. Core-count scaling from the 4750U.** That machine has 8 Zen 2 cores; this PC has 2 Skylake cores of similar per-clock speed.
  - Compute-bound parts would be roughly 3–4× slower here. Decode is memory-bound and scales less.
  - 0.6B Q8_0 ≈ **0.5–0.8**, 1.7B Q8_0 ≈ **1.2–1.7**.
- **C. From the phone.** Tensor G1 with 2 big cores gave RTF ≈ 1.0 on the same port. Its two cores (one Cortex-X1, one A76) and LPDDR5 memory are comparable to or faster than this 15 W Skylake. Data point B says this x86 chip would be about the same or slower.
  - 0.6B ≈ **0.7–1.1** with the unoptimised vendored port.
- **D. Closest real hardware: the Intel N100 run** (4 Gracemont cores, 2 threads in Docker, ONNX int8 decoder): RTF 0.71.
- **E. First-principles check** (0.6B, q8_0, 1 s of speech):
  - Encoder ≈ 4–5 GFLOP and decoder prefill of 12.5 audio tokens ≈ 11 GFLOP. At 50–80 GFLOP/s of effective ggml/ORT throughput on 2 AVX2 cores, that is about 0.2–0.3 s.
  - Decode: about 3–4 tokens per second of Chinese speech. Each token reads about 0.6 GB of weights; at about 15 GB/s that is about 0.15 s.
  - Total ≈ **0.35–0.45**.
  - The 50–80 GFLOP/s assumption is a guess, scaled from an i7-8550U llama-bench run: 7B Q4_0, pp512 13.4 t/s on 4 threads (https://www.mgroeber.de/benchmarking-llamacpp-on-legacy-hardware-2.html).

**Conclusion:**
- 0.6B at 8-bit lands somewhere in **0.3–1.0, most likely 0.5–0.8** with the ggml ports. sherpa-onnx int8 could be at the better end, but that is unproven.
- Q4_K_M saves about 10 % of time on CPU in the transcribe.cpp numbers, not 2×.
- 1.7B is about 2.2–2.5× slower than 0.6B: **≈ 1.2–2**.
- The forced aligner adds a large extra cost on CPU. Prefer VAD or segment times, and run the aligner only when word timing is needed.
- These must be measured on the PC with a 10-minute Mandarin sample before committing. One short benchmark run per candidate is enough.

Practical consequence:
- SenseVoice can run on everything (0.084).
- Qwen3-ASR-0.6B can do a second pass on a budget. For example, 2–3 h of selected speech per day fits a 0.5–0.8 RTF.
- 1.7B waits for the GPU machines.

---

## 5. Accuracy loss from quantization

| Source | Model | Set | Result |
|---|---|---|---|
| transcribe.cpp (handy-computer card), full LibriSpeech test-clean, 2,620 utt. [3rd-party] | 0.6B | WER (en) | BF16 2.12, Q8_0 2.11, Q6_K 2.11, Q5_K_M 2.21, Q4_K_M 2.26. Card: Q5/Q4 show "a small but real regression" (token embedding/head) |
| same | 1.7B | WER (en) | BF16 1.62, Q8_0 1.62, Q6_K 1.65, Q5_K_M 1.65, Q4_K_M 1.81 |
| transcribe.cpp | 0.6B | FLEURS-zh CER | Python reference 7.6 % vs Q8_0 port 7.64 % (95 % CI 6.74–8.51) — no loss at Q8_0 |
| soniqo.audio benchmarks (MLX on Apple M5 Pro; model size for the FLEURS rows not stated) [3rd-party] | Qwen3-ASR | FLEURS-zh CER | 8-bit 7.71 % vs 4-bit 8.41 %. Japanese 8.64 → 16.11, Korean 6.89 → 19.95: 4-bit can hurt CJK badly in that runtime |
| shershah1024/qwen3-asr-llamacpp (50 LibriSpeech utt., Apple M3) [3rd-party, tiny sample] | 0.6B / 1.7B | WER (en) | 0.6B Q4_K_M = FP16 = 3.06 %. 1.7B Q4_K_M 3.28 % vs Q8_0 / FP16 2.84 %: "1.7B is more quantization-sensitive" |
| mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10 (300 utt. per set) [3rd-party] | 1.7B ONNX | Chinese CER | **onnxruntime dynamic-int8 decoder: speechio02 16.27 %** vs weight-only q8 3.64 % vs fp32 3.51 %. cv_zhtw 3.73 vs 3.39. On 600 short utterances the dynamic-int8 decoder gave 2 empty, 48 header-leaking and 43 runaway outputs; the weight-only build gave 0. Needs onnxruntime ≥ 1.20 (MatMulNBits) |
| HaujetZhao | 1.7B q4_k decoder | perplexity | +8.7 % vs FP16; author says negligible for ASR (no CER given) |

**Take-away:**
- Q8_0 (ggml) is lossless in every test found. Q4 costs a little on English and possibly more on Chinese.
- For ONNX, prefer weight-only 8-bit decoders over `quantize_dynamic`.
- Before trusting the official sherpa 0.6B int8 decoder, check it on some Chinese short utterances. It is 721 MB, consistent with dynamic int8; how it was quantized is unverified.

---

## 6. Larger Qwen models

- **Qwen-Audio-3.0-ASR** (arXiv 2609.07549, 2026-09-07) and **Qwen-Audio-3.1-ASR** (arXiv 2610.28711, 2026-10-20): MoE LLM-based ASR. 3.1 adds diarized transcription with overlap handling and hierarchical hotwords.
  - Vendor CER, Qwen-Audio-3.1-ASR vs Qwen3-ASR-1.7B: AISHELL-2 2.05 vs 2.71; WenetSpeech-net 4.37 vs 4.97 (corrected references).
  - Parameter counts are not disclosed.
  - Open weights: conflicting reports. thakicloud.com checked HF on 2026-11-26 and found none; laurencemoroney.com says API-only. Two aggregator sites claim Apache-2.0 weights.
  - My check today: `huggingface.co/models?author=Qwen&search=asr` lists only the Qwen3-ASR repos, and `search=audio` lists only Qwen-Audio / Qwen2-Audio (2024–25). So treat them as **API-only** (Alibaba Model Studio).
- **Qwen3.5-Omni** (arXiv 2604.15804, 2026-04): reports disagree on open weights. Not under `huggingface.co/Qwen` with search "omni" today.
- **Qwen3-Omni-30B-A3B-Instruct / -Captioner** (Apache-2.0, 35B params total, 3B active):
  - Vendor CER: WenetSpeech net / meeting 4.69 / 5.89, Fleurs-zh 2.20. This is about the same as Qwen3-ASR-1.7B (4.97 / 5.88, 2.41).
  - Q4 weights alone are ≈ 18–20 GB; the BF16 memory table starts at 78 GB. **Not feasible on this PC.**
  - GGUFs exist (`ggml-org/Qwen3-Omni-30B-A3B-Instruct-GGUF`) for a future GPU box.
  - The Captioner describes audio; it does not transcribe. Not relevant.
- **Qwen2.5-Omni-3B / 7B** (open; GGUFs at `ggml-org/Qwen2.5-Omni-3B-GGUF`, `-7B-GGUF`):
  - The 7B is worse than Qwen3-ASR-1.7B on WenetSpeech: 5.91 / 7.65 (Qwen3-Omni card).
  - The 3B is slower than 1.7B on CPU.
  - Not worth it.

---

## 7. Download candidates

Listed only so permission can be asked; nothing has been downloaded.

**A. 0.6B for sherpa-onnx (first choice to try; the runtime is already present)**
- `https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25.tar.bz2`
  - 878,702,423 bytes (≈ 838 MiB), from a HEAD request.
  - Contains conv_frontend.onnx 42M, encoder.int8.onnx 174M, decoder.int8.onnx 721M, tokenizer/.
  - Origin: converted from Qwen/Qwen3-ASR-0.6B (Apache-2.0) with Wasser1462/Qwen3-ASR-onnx scripts.
  - Docs: https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/pretrained.html
- fp32 alternative (lets you re-quantize weight-only yourself): ModelScope `zengshuishui/Qwen3-ASR-onnx`, folders `model_0.6B` and `model_1.7B`. Sizes not checked.

**B. 0.6B GGUF for llama.cpp, or for the vendored qwen3-asr.cpp after checking format compatibility**
- `ggml-org/Qwen3-ASR-0.6B-GGUF` (Apache-2.0): `Qwen3-ASR-0.6B-Q8_0.gguf` 805 MB + `mmproj-Qwen3-ASR-0.6B-Q8_0.gguf` 214 MB.
  - https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF
- The phone's existing `qwen3-asr-0.6b-q8_0.gguf` (1.35 GB) could be copied from the phone or the dev machine instead of downloading anything new. Check its origin and licence in `ModelManager.kt` / `ModelDownloader.kt`.
- Some GGUFs are runtime-specific. For example, `sakasegawa/Qwen3-ASR-1.7B-GGUF` loads only in speech.cpp; it does not load in llama.cpp.

**C. 1.7B (only for occasional re-passes, or for the future GPU box)**
- `ggml-org/Qwen3-ASR-1.7B-GGUF` (Apache-2.0): `Qwen3-ASR-1.7B-Q8_0.gguf` 2.17 GB + `mmproj-Qwen3-ASR-1.7B-Q8_0.gguf` 356 MB.
- sherpa-onnx 1.7B, weight-only q8 decoder (avoids the dynamic-int8 failure): `mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10` (Apache-2.0).
  - Files: encoder.int8.onnx 314 MB, conv_frontend.onnx 48 MB, decoder.int8.onnx graph 0.9 MB + decoder.q8a4g4.onnx.data 1.94 GB.
  - Tested with sherpa-onnx 2.0.1 / 2.0.4.
  - Single community uploader.

**D. Originals** (Apache-2.0; HF and ModelScope use the same names)
- `Qwen/Qwen3-ASR-0.6B`: model.safetensors 1.88 GB.
- `Qwen/Qwen3-ASR-1.7B`: 4.22 GB + 478 MB safetensors, 4.7 GB total.
- `Qwen/Qwen3-ForcedAligner-0.6B`: size not checked.
- `-hf` variants for Transformers ≥ 5.13.

---

## 8. GPU (brief, for the future boxes)

- vLLM is the official fast path. Vendor figures from the tech report, Table 2, on an unnamed GPU:
  - 0.6B at concurrency 1: RTF 0.0092.
  - 1.7B at concurrency 1: RTF 0.0148.
- Streaming and batching are available there.
- llama.cpp / transcribe.cpp with Vulkan or CUDA also works. antirez/qwen-asr on DGX Spark (CUDA): 0.6B 0.63 s and 1.7B 0.99 s for 45 s of audio.
- On a GPU box, 1.7B (or Qwen3-Omni for richer output) becomes cheap.

---

## Sources
- https://huggingface.co/Qwen/Qwen3-ASR-0.6B , https://huggingface.co/Qwen/Qwen3-ASR-1.7B , https://huggingface.co/Qwen/Qwen3-ASR-0.6B-hf
- https://github.com/QwenLM/Qwen3-ASR ; tech report https://arxiv.org/html/2601.21337
- https://github.com/ggml-org/llama.cpp/blob/master/docs/multimodal.md ; https://github.com/ggml-org/llama.cpp/pull/19441 ; https://github.com/ggml-org/llama.cpp/issues/22343 ; release b9169 (PR #23073) https://newreleases.io/project/github/ggml-org/llama.cpp/release/b9169
- https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF , https://huggingface.co/ggml-org/Qwen3-ASR-1.7B-GGUF
- https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/pretrained.html ; https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html ; https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/export.html
- https://huggingface.co/mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10 ; https://huggingface.co/chinayin/sherpa-onnx-qwen3-asr-1.7B-int8
- https://github.com/handy-computer/transcribe.cpp (docs/models/qwen3-asr-0.6b.md, qwen3-asr-1.7b.md, sensevoice-small.md) ; https://huggingface.co/handy-computer/Qwen3-ASR-0.6B-gguf
- https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU
- https://github.com/HaujetZhao/Qwen3-ASR-GGUF
- https://github.com/shershah1024/qwen3-asr-llamacpp
- https://github.com/antirez/qwen-asr
- https://github.com/CrispStrobe/CrispASR ; https://huggingface.co/Qwen/Qwen3-ASR-0.6B/discussions/12
- https://soniqo.audio/benchmarks
- https://developer.aliyun.com/article/1712893 (OpenVINO tutorial, 2026-02-24)
- https://docs.vllm.ai/en/latest/getting_started/installation/cpu.html
- https://arxiv.org/abs/2609.07549 , https://arxiv.org/abs/2610.28711 , https://arxiv.org/html/2610.28711v1 ; https://thakicloud.com/tech-blog/en/research/qwen-audio-3-1-multilingual-expansion/ ; https://laurencemoroney.com/2026/10/09/qwen-voice-split.html
- https://huggingface.co/Qwen/Qwen3-Omni-30B-A3B-Instruct
- https://huggingface.co/ASLP-lab/WenetSpeech-Wu-Speech-Understanding
- https://huggingface.co/Reson8/Rumble-2-Flash
- https://www.mgroeber.de/benchmarking-llamacpp-on-legacy-hardware-2.html
