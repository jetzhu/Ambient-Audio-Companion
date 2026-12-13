# Gap 1: far-field, meeting, noisy and mixed zh-en accuracy (2026-12-12)

Question: how do Qwen3-ASR-0.6B and 1.7B compare with SenseVoice-Small on far-field, meeting, noisy conversational Mandarin and on mixed zh-en? Ideally all three come from one source.

This note adds to `verification.md` and the report `reports/ASR models for this PC.md`. It does not repeat them. Public web pages only (arXiv, GitHub issues and PRs, Hugging Face cards). Nothing was downloaded except paper PDFs and README/markdown files read as text. No model was run.

Metrics: CER = Chinese character error rate. WER = English word error rate. MER = mixed error rate (one token per Chinese character and per English word). "Vendor" = the model's maker; "independent" = a third party.

---

## 1. Short answer

- **The Open VN paper has no per-dataset numbers for the baselines.** arXiv 2612.14803v1 gives baselines only as group averages (Tables 9, 16–21). Its one per-dataset table (Table 11) covers only VoxNexus's own model. The benchmark repo's `docs/results.md` also has groups only, and only for its own recipes (SenseVoice-small and Paraformer through funasr on NVIDIA L20 GPUs). Qwen3-ASR, FireRedASR2 and Fun-ASR-Nano have no recipe in the repo. Per-dataset reports exist only if you run `score` yourself, which needs every corpus. **So Open VN cannot give AliMeeting-far, AISHELL-4, AISHELL-5, RAMC, ASCEND, TALCS or CS-Dialogue numbers per model.**
- **There are two new same-source comparisons of SenseVoice and Qwen3-ASR-0.6B on real meetings.** Both are independent and both use the **official sherpa-onnx int8 0.6B package**. Both show a **tie**:
  - Chumi, AliMeeting far-field, 291 utterances: Qwen 0.6B int8 **17.4**, SenseVoice int8 **17.5** (product path 17.43 vs 17.69). Paraformer-zh 14.4, FireRedASR-AED-L (v1) 9.5, Whisper-turbo 31.8.
  - boardcast, AISHELL-4 scenario meetings, 3 × 10 min, overlapping speech concatenated in time order: SenseVoice **13.95**, Qwen 0.6B int8 **14.32**. Per meeting, each model wins some and loses some.
- **No source anywhere scores Qwen3-ASR at bf16 or Q8_0 on AliMeeting-far, AISHELL-4, AISHELL-5 or RAMC.** The closest: Qwen3-ASR-1.7B scores AliMeeting-**near** 6.39 CER (Xiaomi, independent). The API model Qwen3-ASR-Flash scores AliMeeting near/far **7.13 / 23.14** (Tencent Hy ASR 3.0 report, competitor-run).
- **AISHELL-5** (in-car, far-field, Eval1): SenseVoice-Small 24.63, Paraformer 20.16, Whisper-small 50.69, Qwen2-Audio 29.92 (dataset authors). No Qwen3-ASR number exists.
- **MagicData-RAMC:** no per-model number for any of these models was found, only inside Open VN's conversation group.
- **Noise (synthetic):** in SQuTR (TTS speech plus DEMAND/NOISEX noise, FP16), SenseVoice-Small CER goes from 5.32 clean to 11.99 at 0 dB SNR. Qwen3-ASR-1.7B goes from 3.07 to 5.43. Both come from one source, but there is no 0.6B number.
- **Hallucination and runaway are real, and they depend on the runtime more than on the model.** There are many reports: repetition loops (Qwen's own vLLM path about 1 in 10 Chinese files in one report; the transformers backend on CPU for clips over 8 s), text on empty audio ("嗯，嗯。"), decoding past end-of-text in the sherpa int8 package, and prompt echo in llama-server. With VAD on, the silence controls stayed empty for both SenseVoice and Qwen-0.6B int8 (boardcast).
- **Q8_0 vs bf16 on Chinese:** still only small clean sets. FLEURS-zh 7.6 → 7.64 (already known). antirez's port: the Q8 decoder gave the same normalised transcripts as the reference on 24 FLEURS clips in 8 languages, Chinese included. Nothing exists on Chinese conversation or far-field audio.

---

## 2. Findings by test set

### 2.1 AliMeeting

| Source | Split / subset | Metric | SenseVoice-Small | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B | Others, same source | Precision / runtime / hardware | Vendor / independent |
|---|---|---|---|---|---|---|---|---|
| [CHUMI] PR #33/#34 + docs/transcription.md, merged 2026-10-28 | Far-field, 291 utterances (≈30 min; 40 % shorter than 3 s). Eval or Test split and the selection rule are not stated | CER | 17.5 (17.69 product path) | **17.4** (17.43 product path) | – | Paraformer-zh 14.4; FireRedASR-AED-L (v1) 9.5; Whisper-large-v3-turbo 31.8 | SenseVoice int8 and Qwen 0.6B int8 (official package `csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25`) via sherpa-onnx-node 2.0.1; Apple M5 CPU, 4 threads | Independent (app developer) |
| [MOSS] already known | Test, far / near | CER | 37.01 / 16.31 | – | – | Paraformer-L 25.64 / 9.27; Fun-ASR-Nano 27.21 / 9.55 | not stated | Independent |
| [XM] Xiaomi-CocktailASR-1, arXiv 2609.11274 Table 3 | Near-field (single speaker) | CER (labelled "non-empty WER") | – | – | **6.39** | StepAudio2 6.82 | not stated | Independent |
| [XM] Table 2 | Far-field, channel 0, **target-speaker** CER | TS-CER | – | – | 39.64 | MC-TS-ASR 27.5 | not stated | Independent. **Not a normal CER**: other talkers' speech counts as errors |
| [HY] Hy ASR 3.0, arXiv 2611.14908 Table 1 | near / far (split not stated) | CER | – | – | – | **Qwen3-ASR-Flash (API) 7.13 / 23.14**; FunASR-Flash 5.94 / 22.02; Hy ASR 3.0 5.47 / 21.52 | cloud APIs | Run by a competitor (Tencent). Flash is not the open 0.6B or 1.7B |

Notes:
- Chumi's absolute level (17–18 for SenseVoice) is far below MOSS's 37.01 for the same model on AliMeeting far. The subset or segmentation must differ (probably clean single-utterance segments). So the two sources cannot be compared. Within Chumi, the ranking FireRed-v1 < Paraformer < Qwen-0.6B-int8 ≈ SenseVoice < Whisper matches MOSS's finding that Paraformer beats SenseVoice by a wide margin on far-field.
- Chumi used the official sherpa int8 package. Miri-Labs found that package worse than SenseVoice on code-switching. So a Q8_0/bf16 0.6B might do somewhat better here than 17.4. That has not been measured.

### 2.2 AISHELL-4

| Source | Subset | Metric | SenseVoice-Small | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B | Others, same source | Precision / runtime / hardware | Vendor / independent |
|---|---|---|---|---|---|---|---|---|
| [BC] boardcast `eval/asr/long-meetings-2026-11-02.md` | 3 continuous ≈10-min "AISHELL-4 scenario meetings" (property, kindergarten, factory), 6,710 characters, manual TextGrids. Overlapping turns are concatenated by start time, so this is "diagnostic only" | CER | **13.95** (16.65 / 16.05 / 9.02) | **14.32** (17.52 / 17.97 / 7.35) | – | Paraformer zh-en 13.55 (failed integration: 18 decoder exceptions); Whisper-small 42.46 (36.81 after t2s) | sherpa-onnx 2.0.1, INT8 ONNX (Qwen 941 MiB = official package), CPU, 2 threads, Silero VAD on; each model on a separate GitHub `ubuntu-24.04` runner | Independent |
| [KN] Kanal `docs/PROGRESS.md`, 2026-10-18 | AISHELL-4 test, sessions L_R003S01C02 + L_R004S01C01, channel 0, **26** single-speaker non-overlapping clips of 3–20 s | CER (number-normalised) | – | **55.5** | 85.2 (community int8 export, forced zh) | Nemotron-560 ms 33.2; Whisper-turbo 83.2 (hit by a sherpa 1.13.8 bug that drops Chinese characters); Gladia 66.6 | sherpa-onnx 1.13.8, int8; AMD Ryzen 9 PRO 8945HS, 4 threads | Independent. Tiny sample and very high level: treat as an outlier |
| [MOSS] already known | Test | CER | 24.06 | – | – | Paraformer-L 20.33; Fun-ASR-Nano 19.82 | – | Independent |

### 2.3 AISHELL-5 (in-car, far-field)

| Source | Split | Metric | SenseVoice-Small | Qwen3-ASR | Others, same source | Notes |
|---|---|---|---|---|---|---|
| [A5] AISHELL-5 paper, arXiv 2505.23036v1 Table 3 | Eval1 (far-field 4-ch, no front-end; probably oracle segments) | CER | **24.63** | not tested | Paraformer 20.16; Paraformer fine-tuned 16.65; Whisper-small 50.69; Qwen2-Audio-7B 29.92 | Dataset authors (independent of all three models). Precision not stated |
| same | Eval2 with SpatialNet front-end plus VAD | cpCER | 50.64 | – | Paraformer 48.67; Whisper-small 65.72; Qwen2-Audio 54.48 | Multi-speaker; cpCER |

DM-ASR (arXiv 2604.22467) reports AISHELL-5 cpCER only for its own diarisation systems; it has no Qwen3-ASR baseline.

### 2.4 MagicData-RAMC

No per-model CER found for SenseVoice, Qwen3-ASR, FireRedASR2-AED, Paraformer or X-ASR. RAMC appears only inside Open VN's conversation group. Qwen-Audio-3.1-ASR reports RAMC only as cpWER/DER for itself. The WSChuan-ASR card's "Magicdata-Conversation" column (SenseVoice 23.50, Paraformer 19.81, FireRedASR-AED 17.84) is Sichuan-dialect conversation, not RAMC.

### 2.5 WenetSpeech test_meeting, KeSpeech, SpeechIO (new rows only)

| Source | Set | Qwen3-ASR-1.7B | Others | Notes |
|---|---|---|---|---|
| [NIM4] NIM4-ASR, arXiv 2604.18105 Table 2 | WS meeting / net / SpeechIO / KeSpeech (CER) | 4.00 / 4.13 / 2.55 / 4.98 | Fun-ASR-Nano 4.68 / 5.22 / 2.78 / 7.18; GLM-ASR-Nano 6.87 / 5.72 / 3.17 / 9.59; FireRedASR2S-LLM 3.36 / 3.52 / 2.20 / 3.05 | "Baselines reproduced following official guidelines", WeTextProcessing normalisation. Competitor-run. Precision not stated. No SenseVoice, no 0.6B. Note: WS meeting 4.00 here vs vendor 5.88, which shows how much normalisation moves these numbers |
| [QI211] QwenLM/Qwen3-ASR issue #211 | WS test_meeting, 200-utterance subset | 5.57 (fast GGUF/ONNX backend) | – | Independent sanity check |
| [XM] | WS meeting | 5.84 | – | Independent |
| [SPIO] SpeechColab Leaderboard repo | SpeechIO zh00000–00026 | not listed | – | Last push 2025-03-29. Only cloud APIs (ranked by 2025.01 runs), Paraformer-large and Whisper are listed. **No Qwen3-ASR or SenseVoice row** |
| [HY] | SpeechIO locked / unlocked | Qwen3-ASR-Flash API 3.62 / 6.47 | FunASR-Flash 5.95 / 2.61 | API |

### 2.6 Mixed zh-en (new rows only)

| Source | Set | Metric | SenseVoice | Qwen 0.6B | Qwen 1.7B | Others | Precision / runtime | Vendor / independent |
|---|---|---|---|---|---|---|---|---|
| [KN] | ASCEND test, 60 mixed clips (299 s, 2 speakers), auto language | MER | – | **12.3** (forced zh 12.0) | 23.1 auto / 14.5 forced (community int8; header leak, empty clips) | Whisper-turbo 19.6; Gladia 22.8; Nemotron 25.3 | sherpa-onnx 1.13.8 int8; Ryzen 9 PRO 8945HS, 4 threads | Independent. Small sample |
| [NIM4] | CS-Dialogue | MER | – | – | 5.44 | Fun-ASR-Nano 5.37; GLM-ASR-Nano 6.15; FireRedASR2S-LLM 4.63 | not stated | Competitor-run |
| [BC] `sweep-2026-11-02.md` | 8 ASCEND probes, 53 units | MER | 30.19 | 32.08 | 39.62 (broken community export) | Paraformer bilingual 26.42 | sherpa 2.0.1, INT8, 2 threads | Independent. Far too small to rank models |

### 2.7 Noise (synthetic)

| Source | Set | SenseVoice-Small CER (clean / 20 / 10 / 0 dB) | Qwen3-ASR-1.7B CER | Notes |
|---|---|---|---|---|
| [SQ] SQuTR, arXiv 2602.12783 Table 6 | Chinese spoken queries, **CosyVoice-3 TTS** speech with DEMAND + NOISEX-92 babble added | 5.32 / 6.22 / 6.44 / **11.99** | 3.07 / 3.19 / 3.40 / **5.43** | FP16, greedy. Independent. No 0.6B. No music, TV or far-field noise |

---

## 3. Hallucination, runaway and long audio

| Report | Model / runtime | What happens | Status |
|---|---|---|---|
| QwenLM/Qwen3-ASR #129 (2026-03) | 1.7B, vLLM 0.17.1 | "About 1 in 10 files" (Chinese) repeat a phrase about 2,000 times | Closed as inactive; not fixed |
| QwenLM #188 (2026-06) | 1.7B, `qwen-asr-serve` (vLLM) | Hundreds of "嗯" on noisy audio. The Python `transcribe()` path applies a repetition cleanup that the API path does not | Closed as inactive |
| QwenLM #213 (2026-09, open) | transformers backend with `sdpa`/`eager` (the CPU default) | The audio-encoder attention window is not applied to clips over 8 s. A production user on ≈180 s meeting chunks saw the output loop until `max_new_tokens` | Open; fix PR #103 open since 2026-02 |
| QwenLM #37 (2026-01) | qwen-asr, 30-min audio | Quality drops on long audio without the forced aligner; fine for the first 3 min | Closed |
| QwenLM #140 (2026-03) | 0.6B streaming with hotwords | Repeats the hotword list when speech sounds similar | Closed; maintainer-side answer: "fine-tune yourself" |
| QwenLM #211 (2026-09) | 1.7B bf16 | Vendor FLEURS-zh 2.41 not reproducible: 7.19 with the official stack. Suggests vendor Chinese numbers use favourable normalisation or subsets | Open question |
| k2-fsa/sherpa-onnx #4294 (2026-11) | official 0.6B int8 package, sherpa 2.0.3 | Does not stop at `<|endoftext|>`; made-up text or a 4-token loop follows that the repetition check misses | Closed 2026-11-24 (fix status not read) |
| sherpa-onnx #3509 (2026-04) | official 0.6B int8 | Empty audio gives "嗯，嗯。" with `language=Chinese`, and "system"/"系统" with hotwords | Closed |
| sherpa-onnx #4034 (2026-10) | official 0.6B int8 | Default `max_total_len` 512 cuts generation on 30 s clips with no log | Maintainer: use VAD to chunk |
| llama.cpp #22357, #21847 | GGUF via mtmd | Repetition or garbage output; longer audio gave no content | Fixed in b9169/b9173 |
| llama.cpp #32689 | GGUF via mtmd | Up to 12 fabricated audio tokens from zero-padding per partial chunk; mismatch with transformers | Closed 2026-11-22 |
| llama.cpp #33075 (open) | llama-server `/v1/audio/transcriptions` | The `prompt` goes into the user turn, so Qwen3-ASR echoes it verbatim (reliably on 0.6B). Context belongs in the system turn | Open |
| cstr/qwen3-asr-1.7b-GGUF card | CrispASR, Q4_K | A Q4_K audio encoder gave empty transcripts or repeated phrases on longer audio. Keeping the encoder at Q8_0 fixed it; Q8_0 and F16 were never affected | Fixed in their export |
| [NIM4] Table 5 | 1.7B | Hallucination rate (output > 1.5× reference length with negligible overlap): Mandarin 0.018 %, dialect 0.120 %, code-switch 0.345 %, lyrics 0.249 %. Fun-ASR-Nano 0.018 / 0.217 / 0.397 / 0.153 | Speech sets only; no silence, music or TV test |
| [BC] | Qwen 0.6B int8 and SenseVoice, sherpa, VAD on | All 19 VAD-on configurations gave no text on silence. With VAD off, SenseVoice wrote "그." on silence. SenseVoice also emitted `<|Speech|>` on a 62 ms residual | – |

**Not found:** any measured rate for Qwen3-ASR on music, TV audio or hours-long recordings with silence, and any such rate for SenseVoice.

---

## 4. Q8_0 / int8 vs bf16 on Chinese

| Evidence | Result | Limits |
|---|---|---|
| transcribe.cpp (already known) | FLEURS-zh 0.6B: 7.6 reference vs 7.64 Q8_0 | Clean read speech |
| antirez/qwen-asr README | The Q8 decoder (int8 with an FP32 scale per 32 weights; encoder FP16) gave the same normalised transcripts as the CPU reference on 24 FLEURS clips in 8 languages, Chinese included | "A small regression set, not an accuracy benchmark". Run on the CUDA/ROCm backends |
| QwenLM #211 | A GGUF/ONNX backend gave 6.33 vs 7.19 for official bf16 on FLEURS-zh dev (409 utterances) | Different backend; it does not isolate quantisation |
| cstr 1.7B card | F16 0.080 vs Q4_K 0.091 mean error on 41 short multilingual clips; Mandarin not broken out | No Q8_0 accuracy number |
| HaujetZhao/Qwen3-ASR-GGUF README | int4 encoder: cosine similarity 0.96 to fp16; q4_k decoder: perplexity +8.7 %. Author calls the loss "negligible" | No CER |
| Dynamic-int8 ONNX exports (mccma, already known; Kanal; boardcast) | 1.7B community int8 builds broke: 16.27 vs 3.51 CER, 87 % CER, header leaks | Bad exports, not Q8_0 GGUF |

**Not found:** any Q8_0 vs bf16 CER on Chinese conversation, far-field audio or code-switching.

---

## 5. Speed points found along the way (x86, few threads)

| Source | CPU / threads | SenseVoice int8 | Qwen 0.6B int8 (official sherpa) | Qwen 1.7B int8 (community) |
|---|---|---|---|---|
| [BC] long meetings | GitHub `ubuntu-24.04` runners (x86-64, CPU not stated), 2 ASR threads; pipeline RTF including VAD; separate runners per model | 0.054 | 0.183 (ratio ≈ 3.4×) | – |
| [KN] | AMD Ryzen 9 PRO 8945HS (Zen 4), 4 threads, offline | – | 0.19 | 0.34 |
| sherpa-onnx #3569 | AMD EPYC 7642, 2 threads | – | 2.9 s against 0.7 s in the official example (clip length not read) | – |

Applying the boardcast ratio to this PC's measured 0.084 gives ≈ 0.29 for the official 0.6B int8 package (est.). That sits at the low end of the earlier 0.30–0.54 estimate.

---

## 6. What is still missing (cannot be found online)

1. **Qwen3-ASR-0.6B at bf16 or Q8_0 and SenseVoice-Small on AliMeeting-far and AISHELL-4, scored the same way.** The only same-source comparisons use the official sherpa int8 package, which is known to be weaker.
2. **Any Qwen3-ASR number on AISHELL-5 or MagicData-RAMC**, and any SenseVoice number on RAMC.
3. **Open VN's per-dataset numbers.** They are not published, so they would have to be regenerated with the voxnexus-asr-bench recipes. The repo has no Qwen3-ASR, FireRedASR2 or Fun-ASR-Nano recipes.
4. **Q8_0 vs bf16 on Mandarin conversation or far-field audio.**
5. **Hallucination rates on silence, music, TV or long recordings** for Qwen3-ASR vs SenseVoice under one method.
6. FireRedASR2-AED and X-ASR offline on far-field meetings. The Chumi FireRed number is v1 AED-L, not v2.

**Smallest local runs that would close gaps 1, 4 and 5** (each needs the owner's permission to download):
- AliMeeting Test far-field. It is the most relevant public set; the OpenSLR 119 Test archive is several GB.
- Alternatively, a 30–60 min hand-corrected sample of our own recordings. This is still the deciding test.
- Run on either set: SenseVoice int8, Qwen 0.6B Q8_0 (llama.cpp ≥ the 2026-11-22 padding fix, or transcribe.cpp), and Qwen 0.6B official sherpa int8, with the same VAD segments. Add 1–2 h of silence, TV and music to count runaway outputs.

---

## Sources

- [V] Open VN / VoxNexus-ASR-v1: https://arxiv.org/html/2612.14803v1 ; https://github.com/VoxNexusAI/voxnexus-asr-bench ; https://github.com/VoxNexusAI/voxnexus-asr-bench/blob/main/docs/results.md
- [CHUMI] https://github.com/FakeEnd/chumi/pull/34 ; https://github.com/FakeEnd/chumi/pull/33 ; https://github.com/FakeEnd/chumi/blob/main/docs/transcription.md
- [BC] https://github.com/HsiangNianian/boardcast/issues/304 ; https://github.com/HsiangNianian/boardcast/blob/main/eval/asr/long-meetings-2026-11-02.md ; https://github.com/HsiangNianian/boardcast/blob/main/eval/asr/sweep-2026-11-02.md ; https://github.com/HsiangNianian/boardcast/blob/main/eval/asr/baseline.md
- [KN] https://github.com/TONiiV/Kanal/pull/290 ; https://github.com/TONiiV/Kanal/blob/main/docs/PROGRESS.md
- [XM] Xiaomi-CocktailASR-1: https://arxiv.org/pdf/2609.11274
- [HY] Hy ASR 3.0: https://arxiv.org/pdf/2611.14908
- [A5] AISHELL-5: https://arxiv.org/html/2505.23036v1
- [NIM4] NIM4-ASR: https://arxiv.org/html/2604.18105
- [SQ] SQuTR: https://arxiv.org/html/2602.12783
- [MOSS] https://arxiv.org/html/2606.01802v3 (already in the report)
- [SPIO] https://github.com/SpeechColab/Leaderboard
- FireRedASR2S Table 6 (the Qwen3-ASR column equals the vendor 1.7B values): https://arxiv.org/html/2603.10420v1
- DM-ASR: https://arxiv.org/html/2604.22467 ; Qwen-Audio-3.1-ASR: https://arxiv.org/html/2610.28711v1 ; Mega-ASR: https://arxiv.org/html/2605.19833 ; LCAR: https://arxiv.org/html/2608.30776 (none has the needed rows)
- WSChuan-ASR card: https://huggingface.co/ASLP-lab/WSChuan-ASR ; Maxkuo zh-TW card (base 0.6B fp8: mean CER 24.68 on 3 AliMeeting + 1 AISHELL-4 sessions, whole-session scoring, no SenseVoice): https://huggingface.co/Maxkuo/Qwen3-ASR-0.6B-zh-TW
- Issues: https://github.com/QwenLM/Qwen3-ASR/issues/129 ; /188 ; /213 ; /37 ; /140 ; /211 · https://github.com/k2-fsa/sherpa-onnx/issues/4294 ; /3509 ; /4034 ; /3569 · https://github.com/ggml-org/llama.cpp/issues/22357 ; /21847 ; /32689 ; /33075
- Quantisation: https://github.com/antirez/qwen-asr ; https://huggingface.co/cstr/qwen3-asr-1.7b-GGUF ; https://github.com/HaujetZhao/Qwen3-ASR-GGUF ; https://huggingface.co/memoravox/Qwen3-ASR-0.6B-gguf
- Not usable: CSDN, Tencent Cloud and agent.csdn posts on "远场 5 米 91.4 %" and similar. No named test set, method or SenseVoice control, and they look machine-written. One CSDN page returned HTTP 521.
