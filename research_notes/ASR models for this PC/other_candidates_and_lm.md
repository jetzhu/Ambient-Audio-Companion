# Other ways to beat SenseVoice-Small on this CPU-only PC, and what a "better language model" can add

Research date: 2026-12-12. Public web pages only. No models were downloaded and nothing was run.
Companion note: `qwen3_asr_on_cpu.md` (same folder) covers Qwen3-ASR in depth; it is only summarised here.

Labels:
- **[vendor]**: numbers the model's makers report about their own model.
- **[3rd-party]**: numbers from someone else (single authors, app makers, papers). Mostly unreplicated.
- **[estimate]**: my own arithmetic. Not a measurement.

Metric rules: CER = character error rate (Chinese). WER = word error rate (English). MER = mixed error rate for code-switching (Chinese characters + English words). Several model cards write "WER" for Chinese rows; those are CER in practice and are marked CER here.

The PC: i7-6600U, 2 cores / 4 threads, AVX2/FMA, no AVX-512, no VNNI, 19 GB RAM, no GPU. Measured here: SenseVoice-Small int8 (sherpa-onnx) RTF 0.084. Target RTF ≤ 0.5, ideally ≤ 0.3.

---

## 1. Bottom line (ranked)

How I scaled other people's speed numbers to this PC **[estimate]**: the most useful same-pipeline speed table (Miri-Labs, Apple M5, sherpa-onnx, 2 threads, §3.1) has SenseVoice-Small int8 at RTF 0.031. This PC measured 0.084 for the same model, a factor of about 2.7. I multiply the other M5 numbers by 2.7. This is rough: ARM vs x86 int8 kernels differ, and the M5 rows come from different measuring batches. A second cross-check (Audio Note, Threadripper 3960X CPU) gives similar ratios.

| Rank | Option | Accuracy vs SenseVoice-Small (best evidence) | Est. RTF on this PC [estimate] | Verdict |
|---|---|---|---|---|
| 1 | **X-ASR-zh-en offline** (Zipformer transducer, 0.16B, int8, sherpa-onnx) | Code-switching MER 12.2 vs 14.5 (ASCEND) and 5.9 vs 8.2 (CS-Dialogue test) [3rd-party] | ~0.05 | Best speed/accuracy trade. Transducer, so sherpa-onnx hotwords and LM fusion work. Risk: single-author project, no tech report, model licence and training data not documented. **Test first on own audio.** |
| 2 | **FireRedASR2-AED** (1B+, int8 or int4) | Best in the same test: MER 11.8 / 5.6 (int8), 11.3 / 5.3 (int4-b32) [3rd-party]; best Mandarin CER in its own paper [vendor] | ~0.6–0.9 (int8), ~0.6 (int4) | Too slow for all audio. Good as a **second pass on flagged spans**. Input limit 60 s per piece. |
| 3 | **Fun-ASR-Nano-2512** (0.8B, LLM decoder, int8) | MER 13.2 / 6.7 [3rd-party]; on a vendor long-form Chinese test it was *worse* than SenseVoice (CER 8.06 vs 7.81) | ~0.3–0.5 | Small gain, LLM-decoder runaway risk, slower. Not first choice. |
| 4 | **Qwen3-ASR** (see sibling note) | 1.7B bf16: MER 12.8 / 8.1; **0.6B int8: 14.7 / 11.8, worse than SenseVoice** in this test [3rd-party] | 0.6B ~0.5; 1.7B >1 | 0.6B int8 in sherpa-onnx may have the int8 problem noted in the sibling file. Not a clear win on this PC. |
| – | Paraformer-large (zh) | Better pure-Chinese CER on academic sets, but English inside Chinese is poor (CS-Dialogue English WER 32.02 vs 15.57) | ~0.06 | Not for code-switching. Useful only as a cheap second opinion for Chinese. |
| – | Zipformer CTC zh int8 2025-07-03 (sherpa-onnx) | CER AISHELL 1.74, WS net 5.92, WS meeting 7.75 [k2 docs] | ~0.06 | **Chinese only**, so it loses English words. |
| – | FireRedASR2-CTC int8 | ASCEND MER 19.1 (worse than SenseVoice 14.5) [3rd-party]; English WER 10.67 on a tiny test [3rd-party] | ~0.4–0.7 | No. |
| – | Belle-whisper-large-v3-turbo-zh, Dolphin small, Moonshine tiny zh, Parakeet, WenetSpeech-only Zipformer-L | See §2 | too slow / worse / no Chinese | No. |

**"Better language model" angle, in short**
- SenseVoice in sherpa-onnx decodes greedily. It has **no hotword and no LM fusion** support there. A transducer model (X-ASR, rank 1) does: hotwords via modified beam search, and LM shallow fusion.
- Plain text-LLM correction of ASR output is **risky**: in published Chinese tests, zero-shot prompting of general LLMs roughly **doubled CER**. It helps only with careful gating, extra input (N-best lists, pinyin, audio), or fine-tuning.
- Never overwrite the raw transcript. Store LLM corrections as a separate layer.
- A cheap and safe use of two fast models: run SenseVoice and X-ASR (or Paraformer) together and **treat disagreement as a low-confidence flag**. Send only flagged spans to a slow, stronger model (FireRedASR2-AED or Qwen3-ASR-1.7B), optionally with a personal vocabulary prompt.

**Pipeline**
- VAD: cheap and worth it. FireRedVAD, Silero or TEN-VAD all cost about 1 % of real time.
- Denoising before ASR: usually **does not help** modern robust models and often hurts. Skip it by default.
- Diarization (pyannote-seg-3.0 + embeddings in sherpa-onnx): RTF 0.11–0.30 on one thread of an unnamed CPU. That costs more than SenseVoice itself, so run it on speech segments only, and maybe only overnight.

---

## 2. Candidate models: accuracy and speed evidence

### 2.1 Baseline: SenseVoice-Small (vendor numbers)

Source: FunAudioLLM paper, Table 6/7, https://arxiv.org/html/2407.04051 **[vendor]**.

| Set | Metric | SenseVoice-Small | Paraformer-zh | Whisper-L-v3 |
|---|---|---|---|---|
| AISHELL-1 test | CER | 2.96 | 1.95 | 5.14 |
| AISHELL-2 test_ios | CER | 3.80 | 2.85 | 4.96 |
| WenetSpeech test_meeting | CER | 7.44 | 6.97 | 18.87 |
| WenetSpeech test_net | CER | 7.84 | 6.74 | 10.48 |
| LibriSpeech test_clean / other | WER | 3.15 / 7.18 | – | 1.82 / 3.50 |
| CommonVoice zh-CN | CER | 10.78 | 10.30 | 12.55 |

- Speed (A800 GPU, batch 1): SenseVoice-S RTF 0.007, Paraformer-zh 0.009 **[vendor]**.
- On FunASR's own 184-file long-form Chinese test (11,539 s), CER was SenseVoice-Small 7.81, Paraformer-Large 10.18, Fun-ASR-Nano 8.06, Whisper-large-v3 20.02. CPU RTF: SenseVoice 0.058, Paraformer-Large 0.064, Fun-ASR-Nano 0.274. CPU, runtime and precision are not stated, and the page says its provenance is incomplete. https://modelscope.github.io/FunASR/benchmark.html **[vendor, unreproducible]**.
- So on long, real-world Chinese, SenseVoice-Small is a strong baseline, and the gaps on short academic sets do not always carry over.

### 2.2 The most relevant independent test: Mandarin–English code-switching (Miri-Labs, 2026-10)

Source: https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md (PR: https://github.com/Miri-Labs/MoMo-Agent/pull/2) **[3rd-party]**.

- **Setup:** Apple M5, sherpa-onnx 1.13.8 (ONNX Runtime 1.28.2), CPU, **2 threads**, greedy decoding.
- **Test sets:** ASCEND code-switch, 400 utterances; CS-Dialogue test and dev code-switch, 730 and 781 utterances of ≤ 20 s.
- **Metric:** MER after normalisation (NFKC, traditional→simplified, punctuation removed, fillers removed).
- **Caveats in the report itself:**
  - RTF is only comparable within the same measuring batch.
  - ASCEND has labelling errors, so differences under 1 point are noise.
  - Models released after CS-Dialogue became public (FireRed, Nano, Qwen3, X-ASR) may have seen it, so treat their CS-Dialogue scores as best cases.
- These are short, clean-ish utterances, not far-field all-day audio.

| Model | Size | ASCEND MER | CSD test MER | CSD dev MER | Mac RTF (2 thr) |
|---|---|---|---|---|---|
| FireRedASR2-AED int4 block 32 (self-quantised) | 786 MiB | 11.3 | 5.3 | 4.5 | 0.237 |
| FireRedASR2-AED INT8 (official) | 1,177 MiB | 11.8 | 5.6 | 4.5 | 0.341 |
| FireRedASR2-AED int4 block 128 | 671 MiB | 12.0 | 5.9 | 4.5 | 0.214 |
| **X-ASR offline INT8** | 167 MiB | **12.2** | **5.9** | **4.7** | **0.020** |
| Qwen3-ASR 1.7B (MPS bf16, not CPU) | 4,485 MiB | 12.8 | 8.1 | 5.4 | 0.326 |
| FunASR Nano INT8 (new app runtime) | 963 MiB | 13.2 | 6.7 | 5.1 | 0.114 |
| X-ASR streaming 480 ms INT8 | 161 MiB | 14.0 | 7.5 | 6.2 | 0.071 |
| **SenseVoice-Small INT8 (baseline)** | 229 MiB | **14.5** | **8.2** | **6.4** | **0.031** |
| Qwen3-ASR 0.6B INT8 | 941 MiB | 14.7 | 11.8 | 8.8 | 0.197 |
| Paraformer zh 2024-03-09 INT8 | 217 MiB | 15.8 | 7.3 | 6.0 | 0.023 |
| FireRedASR2-CTC INT8 | 740 MiB | 19.1 | – | – | 0.248 |
| Whisper large-v3-turbo INT8 | 988 MiB | 28.1 | – | – | 0.633 |
| Dolphin small CTC INT8 | 239 MiB | 42.5 | – | – | 0.038 |

Other findings in the same report:
- Qwen3-ASR 0.6B had 4 runaway outputs on CSD; 1.7B had 1.
- FireRedASR2-LLM (18.9 GB) gave abnormal output and was stopped.
- Whisper turbo often detected mixed sentences as English and looped.

Relative MER reduction vs SenseVoice-Small **[my arithmetic]**:
- X-ASR: 16 % (ASCEND), 28 % (CSD test)
- FireRedASR2-AED int8: 19 % and 32 %
- Fun-ASR-Nano: 9 % and 18 %

### 2.3 X-ASR-zh-en (Zipformer transducer)

Source: https://github.com/Gilgamesh-J/X-ASR **[vendor: the project's own numbers]**.

- **Model:** icefall Zipformer transducer, unified offline/streaming, about 0.16B parameters, trained on "approximately 1 million hours" of open-source plus collected speech, Chinese + English.
- **Deployment:** sherpa-onnx ONNX encoder/decoder/joiner. There is a punctuation/casing checkpoint.
- **Licence:** Apache-2.0 for the repo; the page names no separate model licence.
- **Unknowns:** no release date, technical report "coming soon".
- **Self-reported offline results:** LibriSpeech clean/other WER 2.56 / 5.56; WenetSpeech net / meeting CER 5.83 / 7.06.
  - In its comparison table SenseVoice-small is listed at WS net 6.47 / meeting 11.24, which disagrees with SenseVoice's own paper (7.84 / 7.44).
  - The column order on the page is ambiguous, so do not lean on these vendor rows. Prefer §2.2.
- **Why it fits this PC:**
  - It is tiny (167 MiB int8) and was the fastest model in §2.2, faster than SenseVoice.
  - A transducer gets sherpa-onnx **hotwords** (Aho-Corasick boosting, needs `modified_beam_search`) and LM shallow fusion; see §4.1.
  - Beam search costs some speed compared with the greedy decoding used in §2.2. Not measured.
- **Risks:** one-person project; unclear training data and model licence; no independent long-form or far-field test.

### 2.4 FireRedASR2 (FireRedASR2S, released 2026-02-12)

Sources:
- https://github.com/FireRedTeam/FireRedASR2S
- https://huggingface.co/FireRedTeam/FireRedASR2-AED
- Paper: https://arxiv.org/html/2603.10420v1

**[vendor]** unless marked.

- **Sizes and coverage:** AED "1B+" parameters, LLM "8B+". Mandarin, 20+ dialects, English and code-switching (claimed; no English or code-switch numbers are published).
- **Input limits:** AED ≤ 60 s (longer may hallucinate; >200 s errors). LLM ≤ 40 s.
- **Timestamps:** AED gives character timestamps and confidence.
- **Paper Table 6, CER %** (Qwen3-ASR size not stated in the paper; the model card says 1.7B):

| Set | FRASR2-AED | FRASR2-LLM | Qwen3-ASR | Fun-ASR-Nano |
|---|---|---|---|---|
| Avg Mandarin (4 sets) | 3.05 | 2.89 | 3.76 | 4.55 |
| AISHELL-1 | 0.57 | 0.64 | 1.48 | 1.96 |
| AISHELL-2 | 2.51 | 2.15 | 2.71 | 3.02 |
| WenetSpeech net | 4.57 | 4.44 | 4.97 | 6.93 |
| WenetSpeech meeting | 4.53 | 4.32 | 5.88 | 6.29 |
| Avg 19 dialect sets | 11.67 | 11.55 | 11.85 | 15.07 |

- **sherpa-onnx packages** (https://csukuangfj.github.io/sherpa/onnx/FireRedAsr/pretrained.html):
  - `sherpa-onnx-fire-red-asr2-zh_en-int8-2026-02-26` (AED): encoder 779 MB + decoder 398 MB.
  - `sherpa-onnx-fire-red-asr2-ctc-zh_en-int8-2026-02-25` (CTC): 740 MB.
- **Speed in those docs (CPU not named):**

| Model | 1 thread, short clip | 3 threads, 272 s long file with VAD |
|---|---|---|
| v2 AED | RTF 0.333 (10 s clip) | RTF 0.182 |
| v2 CTC | RTF 0.173 (5 s clip) | RTF 0.058 |
| v1 AED (2025) | RTF 1.945 (10 s clip) | – |

- **Other speed numbers:**
  - Community batch-capable int8 export (https://huggingface.co/Kn90688/FireRedASR2-AED-int8-batch-onnx): RTF 0.133–0.164, macOS arm64, 2 threads **[3rd-party]**.
  - Miri-Labs on M5, 2 threads: 0.341 (int8 official), 0.214–0.237 (int4) **[3rd-party]**.
- **Estimate for this PC [estimate]:** RTF about 0.6–0.9 for the int8 AED on 2 cores. That is too slow for 8 h/day on top of everything else. As a re-pass on maybe 10–20 % of audio flagged as uncertain, it costs about 0.1 RTF overall.
- **Do not use the CTC head for code-switching:** ASCEND MER 19.1 (§2.2). In a tiny Audio Note test it scored English WER 10.67 % vs SenseVoice 3.45 % (https://audionote.app/en/blog/asr-model-accuracy-comparison-2026/, 4 English clips, mostly synthetic speech **[3rd-party, app vendor]**).
- **FireRedPunc** (BERT-style punctuation, Chinese + English): F1 78.90 vs FunASR-Punc 62.77 averaged over the paper's Chinese and English multi-domain sets **[vendor]**. A possible add-on for punctuation if SenseVoice/X-ASR punctuation is weak. CPU cost not published.

### 2.5 Fun-ASR-Nano-2512 (Tongyi, 2025-12)

Sources:
- https://huggingface.co/FunAudioLLM/Fun-ASR-Nano-2512/blob/main/README.md
- Technical report: https://arxiv.org/pdf/2509.12508

**[vendor]**

- **Model:** 0.8B (audio encoder + small LLM decoder). Chinese (7 dialects, 26 accents), English, Japanese. Apache-2.0. Hotwords via `hotwords=[...]`. Timestamps and diarization are still TODO.
- **Open-set results (model card calls them WER; Chinese rows are CER):** AISHELL-1 1.80, AISHELL-2 2.75, Fleurs-zh 2.56, WenetSpeech meeting 6.60, net 6.01.
  - The tech report gives different WS meeting numbers (8.78), so the version matters.
- **Industry sets** (closest thing to this product's audio; vendor in-house data):

| Set | Fun-ASR-Nano | Paraformer v2 | FireRedASR (v1) | Whisper-L-v3 |
|---|---|---|---|---|
| Far-field | 5.79 | 9.55 | 7.49 | 22.21 |
| Complex background | 14.59 | 15.19 | 15.56 | 32.57 |
| Near-field | 7.79 | 8.11 | 10.10 | 16.58 |

  - SenseVoice and Qwen3-ASR are not in these tables.
- **sherpa-onnx:** package `sherpa-onnx-funasr-nano-int8-2025-12-30`. v1.13.8 fixed hallucinated text on silent audio (https://github.com/k2-fsa/sherpa-onnx/releases). Relevant for all-day audio with long silences and TV.
- **Speed:** FunASR's long-form test gives CPU RTF 0.274, about 4.7× SenseVoice's 0.058 (CPU unknown). Miri-Labs M5: 0.114–0.170.
- **Estimate for this PC [estimate]:** about 0.3–0.5.
- **Verdict:** modest accuracy gain on code-switching, none on FunASR's own long-form test, 4–5× the cost.

### 2.6 Paraformer-large (FunASR)

- **Chinese:** better than SenseVoice-Small on the academic sets in §2.1 **[vendor]**, but worse on the long-form set (10.18 vs 7.81).
- **English inside Chinese is the problem:** CS-Dialogue zero-shot test (https://arxiv.org/html/2502.18913, Tables 7–8, **[3rd-party academic]**):

| Model | Chinese CER | English WER | MER |
|---|---|---|---|
| Paraformer | 3.70 | 32.02 | 9.65 |
| SenseVoice-Small | 4.42 | 15.57 | **6.71** (best in that table) |
| Qwen3-Omni-30B-A3B | 4.80 | 36.12 | 11.70 |
| Whisper-Large-V2 | 10.70 | 31.11 | 15.29 |

- **Hotwords:** SeACo-Paraformer supports them in the FunASR runtime (https://arxiv.org/abs/2308.03266). sherpa-onnx does not support Paraformer hotwords (§4.1).
- **Verdict:** a cheap second opinion for Chinese-only stretches; not a replacement.

### 2.7 Models ruled out

- **Zipformer trained only on WenetSpeech** (icefall Zipformer-L, 160.9M): CER test_net 7.24, test_meeting 12.06 (Zipformer paper Table 4, https://arxiv.org/pdf/2310.11230 **[vendor]**). Worse than SenseVoice on meetings.
- **Newer Zipformer CTC zh int8 (2025-07-03, sherpa-onnx):** CER AISHELL 1.74, WS net 5.92, WS meeting 7.75; RTF 0.062 on 2 threads, CPU not named (https://csukuangfj.github.io/sherpa/onnx/pretrained_models/offline-ctc/icefall/zipformer.html **[vendor]**). The docs say it "supports only Chinese", so English words in mixed speech would be lost.
- **Belle-whisper-large-v3-turbo-zh** (0.8B): CER AISHELL-1 3.07, AISHELL-2 4.11, WS net 10.23, WS meeting 13.36 (https://huggingface.co/BELLE-2/Belle-whisper-large-v3-turbo-zh **[vendor]**).
  - Worse than SenseVoice on every set listed.
  - Turbo-sized, and large-v3-turbo measured RTF 7.3 on this PC.
- **Dolphin** (DataoceanAI, E-Branchformer CTC/attention; base 140M, small 372M): no AISHELL/WenetSpeech numbers found (https://arxiv.org/pdf/2503.20212). Dolphin small CTC int8 scored ASCEND MER 42.5 (§2.2).
- **Moonshine tiny zh** (27M): CER FLEURS 29.44, CommonVoice-17 36.1 (https://huggingface.co/moonshine-ai/moonshine-tiny-zh **[vendor]**). Far worse.
- **Parakeet-TDT-0.6B-v3:** 25 European languages, no Chinese (https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3). NVIDIA's separate Parakeet-CTC-0.6B zh-CN (Mandarin + en-US) has no public accuracy numbers that I found, and its availability outside NVIDIA's API is unverified.
- **Moonshine (English models):** English only.
- **Qwen-Audio-3.x-ASR, Qwen3-Omni:** see sibling note. API-only or far too large.
- **GPU-only (brief):** FireRedASR2-LLM (8B+) and Qwen3-ASR-1.7B in full precision are the natural choices for the future GPU boxes. FireRedASR2-LLM is the vendor's best Mandarin result: average CER 2.89.

---

## 3. Speed cross-checks

### 3.1 Same-pipeline CPU ratios to SenseVoice

| Source | SenseVoice RTF | Others (RTF, ratio to SenseVoice) |
|---|---|---|
| Miri-Labs, M5, 2 threads (§2.2) | 0.031 | X-ASR 0.020 (0.65×), Paraformer 0.023 (0.74×), Nano 0.114 (3.7×), Qwen3-0.6B int8 0.197 (6.4×), FireRed2-AED int8 0.341 (11×) |
| Audio Note, Threadripper 3960X CPU, Chinese clip (https://audionote.app/en/blog/asr-model-accuracy-comparison-2026/) | 0.058 | FireRed CTC 0.257 (4.4×), Qwen3-ASR 0.272 (4.7×, size not stated) |
| FunASR long-form page, CPU unknown | 0.058 | Paraformer-Large 0.064 (1.1×), Fun-ASR-Nano 0.274 (4.7×) |

### 3.2 This PC, scaled from the measured SenseVoice RTF of 0.084 **[estimate]**

| Model | Est. RTF |
|---|---|
| X-ASR offline | ≈ 0.05 |
| Paraformer | ≈ 0.06 |
| Fun-ASR-Nano | ≈ 0.3–0.5 |
| Qwen3-ASR-0.6B int8 | ≈ 0.4–0.55 |
| FireRedASR2-AED int4 | ≈ 0.6 |
| FireRedASR2-AED int8 | ≈ 0.9 |

None of these were measured on this machine. A 10-minute timing run of X-ASR and FireRedASR2-AED int8 on real phone audio would settle it.

---

## 4. The "better language model" angle

### 4.1 LM fusion and hotwords inside the decoder

- **sherpa-onnx hotwords:** the docs say "Only transducer models support hotwords in sherpa-onnx" and that they need `modified_beam_search`. Boosting uses an Aho-Corasick graph (https://k2-fsa.github.io/sherpa/onnx/hotwords/index.html).
  - The docs show only before/after examples (e.g. 周望军 → 周望君), **no measured recall or CER gain**.
  - So SenseVoice (CTC, greedy), Paraformer and Whisper get no hotwords in sherpa-onnx. A third-party wrapper's docs confirm that SenseVoice is unsupported (https://www.mintlify.com/xdcobra/react-native-sherpa-onnx/guides/hotwords).
  - Newer exceptions are prompt-based, not graph-based: Qwen3-ASR `--qwen3-asr-hotwords` (sibling note) and Fun-ASR-Nano per-stream prompts (sherpa-onnx v2.0.0 release notes).
- **Outside sherpa-onnx:**
  - SenseVoice via the third-party streaming-sensevoice project: CTC prefix beam search with hotword boosting (mentioned in the SenseVoice README, https://github.com/FunAudioLLM/SenseVoice).
  - FunASR SeACo-Paraformer: hotwords trained into the model (https://arxiv.org/abs/2308.03266; no numbers in the abstract).
- **N-gram / HLG decoding:** icefall Zipformer CTC models can decode with an HLG graph. A sherpa-onnx example (Dart) uses one, but I could not confirm the CLI flag names. Transducers support LM shallow fusion with modified beam search.
  - No published CER gain was found for any of this on Chinese far-field speech.
  - Usual effect: small gains on in-domain text, larger gains only for rare words and names.
- **Practical value here:** per-person vocabulary from the phone (contact names, places, company and product names, English terms the person uses) as hotwords. This **needs a transducer model** (X-ASR) or a prompt-capable model (Qwen3-ASR, Fun-ASR-Nano). SenseVoice cannot use it.

### 4.2 LLM post-correction of ASR text

**Evidence on Chinese**
- **ASR-EC benchmark** (EMNLP 2025 industry, https://aclanthology.org/2025.emnlp-industry.110.pdf **[3rd-party academic]**):
  - Baseline CER 12.42 (Kaldi hybrid) and 8.11 (Zipformer transducer) on mixed utterances.
  - **Zero-shot prompting** of 6–7B Chinese LLMs (ChatGLM3, Qwen-7B, Baichuan2) made it **much worse**: 20.7–33.1. The paper says "LLMs tend to correct every sentence, regardless of whether the sentence has errors".
  - Three-shot and two-step "judge then correct" prompting were still worse than no correction (19.3–27.1).
  - LoRA fine-tuning: about break-even (7.88–8.57 vs 8.11).
  - An audio + text multimodal corrector: large gains (8.11 → 5.12 with Baichuan2).
  - The LLMs are 2023-era 6–7B models.
- **RLLM-CF** (https://arxiv.org/abs/2505.24347, 2025):
  - With GPT-4o and a three-stage method (pre-detect errors → chain-of-thought correction → verify): 9–21 % relative CER/WER reduction on AISHELL-1, AISHELL-2 and LibriSpeech.
  - In their preliminary runs, a naive DeepSeek-V2 prompt took AISHELL-1 CER from 5.06 % to 53.10 % (from search snippets of the paper; the absolute figures vary between versions of the paper).
- **Pinyin helps Chinese correction:** PY-GEC adds pinyin of the hypothesis and reports a further 8.3 % relative CER reduction over plain text correction, plus 3.9 % better entity recall (https://arxiv.org/abs/2409.13262; numbers from the abstract).

**Evidence on hallucination and damage**
- "Text-only LLM correctors break correct transcripts" (https://arxiv.org/abs/2610.30385, 2026; abstract): text-only correction broke **13–32 %** of already-correct transcripts. With the audio also given to the model, damage fell to 1–3 %.
- **English with N-best lists:** GenSEC / HyPoradise baseline, Whisper 1.5B first pass WER 11.82 → fine-tuned LLaMA-13B corrector 8.63, below the N-best oracle of 9.32 (https://arxiv.org/pdf/2409.09785, English, **[challenge organisers]**).

**What this means for the archive**
1. Keep the ASR text as the ground-truth layer. Never overwrite it with LLM output. Store corrections as a separate, marked layer with the original kept.
2. Only correct spans with a reason: low confidence, or disagreement between two ASR systems. Give the LLM the alternatives (two systems' outputs or an N-best list), pinyin, the surrounding context, and the person's vocabulary list. Ask it to choose among the alternatives, not to rewrite freely.
3. Better than a text LLM: re-run the flagged audio span through a stronger **audio** model with a context prompt (Qwen3-ASR-1.7B with vocabulary, or FireRedASR2-AED). The evidence says audio grounding is what prevents damage.
4. A large text LLM (e.g. the office vLLM server) is safer for **punctuation, paragraphing and summaries** than for changing words.
5. Measure with a repair/damage split on a small hand-labelled sample of the owner's own audio before turning anything on.

### 4.3 ROVER / multi-system combination

- Classic Mandarin ROVER: about 10.1 % relative character-error reduction over the best single recogniser (ISCSLP 2006, https://www.microsoft.com/en-us/research/?p=152213, from the abstract; old systems).
- Modern results are small when the systems are similar: in one multi-view setup on LibriSpeech, ROVER gave CER 1.52 vs 1.51 for the best single view (https://arxiv.org/pdf/2609.23525, English).
- Meeting systems still use ROVER-style fusion (MOVER, https://arxiv.org/pdf/2508.05055; CHiME systems).
- **ROVER needs at least 3 systems to vote.** With 2 (e.g. SenseVoice + X-ASR) use the **disagreement as a confidence signal** instead of voting.
- **Cheap plan for this PC:** SenseVoice (0.084) + X-ASR (≈ 0.05 [estimate]) on everything. Character-align the two outputs. Where they differ beyond normalisation, re-decode that span with FireRedASR2-AED (≈ 0.6–0.9 [estimate]) as the tie-breaker, then optionally ROVER the three.
  - If about 15 % of speech is flagged, the total is about 0.084 + 0.05 + 0.15 × 0.9 ≈ 0.27 RTF **[estimate]**, inside the ≤ 0.3 goal.

---

## 5. Pipeline pieces for far-field, noisy, multi-speaker audio on CPU

### 5.1 VAD

| VAD | F1 % | False alarm % | Miss % |
|---|---|---|---|
| FireRedVAD (0.6M params) | 97.57 | 2.69 | 3.62 |
| Silero-VAD | 95.95 | 9.41 | 3.95 |
| TEN-VAD | 95.19 | 15.47 | 2.95 |
| FunASR-VAD (fsmn) | 90.91 | 44.03 | 0.42 |
| WebRTC-VAD | 52.30 | 2.83 | 64.15 |

- Frame-level results on FLEURS-VAD-102, from the FireRed paper (https://arxiv.org/html/2603.10420v1) **[vendor: FireRed's own test]**.
- FireRedVAD also has a multi-label mode (speech / singing / music), which can help skip TV music, but not TV speech.
- **Speed:**
  - Silero: "One audio chunk (30+ ms) takes less than 1ms to be processed on a single CPU thread" (https://github.com/snakers4/silero-vad).
  - TEN-VAD: RTF 0.0086 vs Silero 0.0127 on a Xeon Gold 6348 (https://github.com/TEN-framework/ten-vad **[vendor]**).
  - All are about 1 % of real time.
  - sherpa-onnx ships Silero and TEN-VAD (integrated July 2025). FireRedVAD in sherpa-onnx is not confirmed.
- **Recommendation:** Silero or TEN-VAD in sherpa-onnx now; try FireRedVAD if false alarms (TV, noise) waste ASR time.

### 5.2 Speech enhancement / denoising

- Evidence is mixed to negative for modern robust ASR:
  - Medical-speech study: enhancement raised Whisper semantic WER from 8.82 % to 25.83 % at 10 dB SNR, and "consistently increases semWER across all conditions" (https://arxiv.org/pdf/2512.17562).
  - SAM-Audio as a front end raised Whisper WER/CER, worse for larger models (https://arxiv.org/html/2603.04710).
  - Some enhancers give small gains: Whisper-large-v3 WER 15.4 → 14.4 with DEMUCS on noisy LibriSpeech (https://arxiv.org/pdf/2406.12699).
  - Better PESQ/STOI scores do not mean better recognition.
- **Cost:** GTCRN in sherpa-onnx is tiny (about 48K parameters, 33 MMACs/s per its repo), so it is cheap on CPU. No RTF was found.
- **Recommendation:** do not denoise before ASR by default. If tried, A/B on labelled own audio. Denoising can still be useful for playback to the user.

### 5.3 Speaker diarization

- sherpa-onnx timings, 56.9 s file, 1 thread, CPU not named (https://csukuangfj.github.io/sherpa/onnx/speaker-diarization/models.html):
  - pyannote-segmentation-3.0 + 3D-Speaker ERes2Net: RTF 0.297 (0.241 with int8 segmentation)
  - pyannote-3.0 + NeMo TitaNet-small: RTF 0.119 / 0.110
  - No DER is given.
  - sherpa-onnx v2.0.3–2.0.4 added streaming diarization APIs and clustering only on clean speech (release notes).
- **Estimate for this PC [estimate]:** about 0.2–0.6 per thread. That is more than SenseVoice itself, so run it only on VAD speech and as a low-priority night job.
- **Overlapping speech:** none of the single-channel models above transcribe overlapped talkers separately. Expect errors there whatever the model.

---

## 6. Suggested next steps (cheap to expensive)

1. Hand-label 20–30 minutes of real phone audio from this household: mixed Chinese/English, far-field, TV on. This is the only test set that matters. Score repair and damage, not just the CER total.
2. On this PC, time and score X-ASR offline int8 (greedy, then modified beam search with a vocabulary list) against SenseVoice. Cost: about 170 MB of model, minutes of compute.
3. Time FireRedASR2-AED int8 (official sherpa-onnx package) on the same set. Decide whether it is the tie-breaker or whether Qwen3-ASR-1.7B is (sibling note).
4. Only then consider LLM correction, gated as in §4.2.

## Sources (all accessed 2026-12-12)

- SenseVoice / FunAudioLLM paper: https://arxiv.org/html/2407.04051 ; README https://github.com/FunAudioLLM/SenseVoice
- FunASR long-form benchmark page: https://modelscope.github.io/FunASR/benchmark.html
- Miri-Labs zh-en code-switching report (2026-10-30): https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md ; https://github.com/Miri-Labs/MoMo-Agent/pull/2
- X-ASR: https://github.com/Gilgamesh-J/X-ASR
- FireRedASR2S: https://github.com/FireRedTeam/FireRedASR2S ; https://huggingface.co/FireRedTeam/FireRedASR2-AED ; https://arxiv.org/html/2603.10420v1
- sherpa-onnx FireRedASR pages: https://csukuangfj.github.io/sherpa/onnx/FireRedAsr/index.html ; https://csukuangfj.github.io/sherpa/onnx/FireRedAsr/pretrained.html
- FireRedASR2 int8 batch export: https://huggingface.co/Kn90688/FireRedASR2-AED-int8-batch-onnx
- Fun-ASR-Nano: https://huggingface.co/FunAudioLLM/Fun-ASR-Nano-2512/blob/main/README.md ; https://arxiv.org/pdf/2509.12508 ; GGUF quant WER https://huggingface.co/memoravox/Fun-ASR-Nano-2512-gguf
- CS-Dialogue: https://arxiv.org/html/2502.18913
- Audio Note test: https://audionote.app/en/blog/asr-model-accuracy-comparison-2026/
- Zipformer paper: https://arxiv.org/pdf/2310.11230 ; sherpa-onnx Zipformer CTC: https://csukuangfj.github.io/sherpa/onnx/pretrained_models/offline-ctc/icefall/zipformer.html
- Belle-whisper: https://huggingface.co/BELLE-2/Belle-whisper-large-v3-turbo-zh
- Dolphin: https://arxiv.org/pdf/2503.20212
- Moonshine tiny zh: https://huggingface.co/moonshine-ai/moonshine-tiny-zh
- Parakeet v3: https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3
- sherpa-onnx hotwords: https://k2-fsa.github.io/sherpa/onnx/hotwords/index.html ; releases https://github.com/k2-fsa/sherpa-onnx/releases
- SeACo-Paraformer: https://arxiv.org/abs/2308.03266
- ASR-EC: https://aclanthology.org/2025.emnlp-industry.110.pdf
- RLLM-CF: https://arxiv.org/abs/2505.24347
- PY-GEC: https://arxiv.org/abs/2409.13262
- Repair/damage of text-only correctors: https://arxiv.org/abs/2610.30385
- GenSEC: https://arxiv.org/pdf/2409.09785
- Mandarin ROVER: https://www.microsoft.com/en-us/research/?p=152213 ; multi-view ROVER https://arxiv.org/pdf/2609.23525 ; MOVER https://arxiv.org/pdf/2508.05055
- Silero VAD: https://github.com/snakers4/silero-vad ; TEN-VAD: https://github.com/TEN-framework/ten-vad
- Enhancement vs ASR: https://arxiv.org/pdf/2512.17562 ; https://arxiv.org/html/2603.04710 ; https://arxiv.org/pdf/2406.12699
- sherpa-onnx diarization: https://csukuangfj.github.io/sherpa/onnx/speaker-diarization/models.html
