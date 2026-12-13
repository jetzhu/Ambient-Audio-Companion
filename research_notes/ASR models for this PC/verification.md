# Fact-check of the three ASR notes (2026-12-12)

Checked against primary pages fetched today: model cards, papers, official repos and leaderboards. Nothing was downloaded except web pages and one HEAD request; no models were run.

Verdicts: **CONFIRMED**, **CORRECTED** (the right value and its source are given), **UNVERIFIABLE**.

Labels: CER = Chinese character error rate, WER = English word error rate, MER = mixed zh-en error rate. "Vendor" means the maker's own numbers; "independent" means a third party.

## A. Changes that affect the decision

1. **The summaries say Open VN does not break out Qwen3-ASR-0.6B by group. CORRECTED: it does.**
   - Source: Open VN Table 9 (https://arxiv.org/html/2612.14803v1). Independent of Alibaba, but it is VoxNexusAI's own benchmark, and VoxNexusAI sells competing models.
   - Conversation group (CER): SenseVoiceSmall 16.24 (Table 20), Qwen3-ASR-0.6B **14.98**, Qwen3-ASR-1.7B 13.85, FireRedASR2-AED 11.11, Paraformer-large 15.86, Fun-ASR-Nano 15.88.
   - Code-switching group (CER as labelled by the paper): SenseVoiceSmall 9.38, Qwen3-ASR-0.6B **9.00**, Qwen3-ASR-1.7B 7.51, FireRedASR2-AED 6.93, Fun-ASR-Nano 8.47, Paraformer-large 9.59.
   - So 0.6B removes only about **8 %** of SenseVoice's errors on conversation and about **4 %** on code-switching. The macro average shows 9 %.
   - The conversation group also contains MagicData-RAMC and AISHELL-5, not only WenetSpeech, AliMeeting and AISHELL-4 as the summary says.
   - **"Does not say who runs the benchmark" is wrong.** VoxNexusAI publishes it at https://github.com/VoxNexusAI/voxnexus-asr-bench. The paper does not say whether each baseline was re-run.

2. **"The only independent study" is wrong. There are at least four, and one of them goes the other way.**
   - **Miri-Labs** (2026-10-30; https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md)
     - Setup: sherpa-onnx 1.13.8 on an Apple M5 CPU, 2 threads, greedy decoding. Metric: MER.
     - It used the **official package `sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25`**, which is Option A in the qwen-cpu note.
     - Result: Qwen3-ASR-0.6B int8 scored ASCEND 14.7, CS-Dialogue test 11.8, dev 8.8. SenseVoice-Small int8 scored 14.5, 8.2, 6.4. So **the 0.6B int8 package was worse than SenseVoice**, and it produced 4 runaway outputs.
   - **transcribe.cpp** (Q8_0 GGUF, FLEURS; https://github.com/handy-computer/transcribe.cpp/tree/main/docs/models)
     - FLEURS-zh CER: SenseVoice 10.12, Qwen3-ASR-0.6B 7.57, 1.7B 7.14. Confirmed.
   - **HearInContext** (synthetic speech; https://arxiv.org/html/2609.18680v2)
     - CER without context: SenseVoice 8.14, Qwen3-ASR-0.6B 7.88, 1.7B 7.73. Confirmed.
   - **What this means:** at full precision or Q8_0 GGUF, 0.6B is slightly better than SenseVoice. In the official sherpa int8 package, it is worse on mixed speech.

3. **Option A ("first to try") is the very package that lost to SenseVoice. It is also probably affected by the int8 problem the qwen-cpu note flags.**
   - mccma (https://huggingface.co/mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10) measured the 1.7B int8 build already in circulation ("shipped int8 (dynamic quantization)"): CER speechio02 **16.27** against 3.64 for weight-only q8 and 3.51 for fp32. On 600 utterances it gave 2 empty, 48 header-leaking and 43 runaway outputs. Confirmed.
   - Neither the sherpa docs nor the export repo (https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/export.html, https://github.com/Wasser1462/Qwen3-ASR-onnx) says how the official 0.6B package was quantized. The link stays UNVERIFIABLE.
   - Miri-Labs says the 0.6B ONNX came from `zengshuishui/Qwen3-ASR-onnx`. That is the same ModelScope source as the 1.7B int8 build mccma tested.
   - Recommendation: test Option B first (Q8_0 GGUF, which was lossless in transcribe.cpp), or a weight-only q8 ONNX export.

4. **X-ASR ("rank 1") on Mandarin. CORRECTED: its own README shows SenseVoice ahead of it on WenetSpeech.**
   - The README (https://github.com/Gilgamesh-J/X-ASR) lists SenseVoice-small at WenetSpeech net **5.73** and meeting **6.47**, against X-ASR offline 5.83 and 7.06.
   - The "11.24" the summary calls SenseVoice's meeting CER is its **GigaSpeech** WER (the column order is LS-clean, LS-other, GigaSpeech, WS-net, WS-meeting).
   - In Open VN, the only X-ASR runs are streaming ones. They are worse than SenseVoiceSmall everywhere. At the 0.96 s chunk: conversation 19.43 vs 16.24, code-switching 10.97 vs 9.38. At 1.92 s: 17.83 and 9.74.
   - So X-ASR's advantage rests on one test, Miri-Labs' short code-switching clips (confirmed: ASCEND 12.2 vs 14.5, CS-Dialogue test 5.9 vs 8.2). Do not assume it is better on Mandarin conversation.
   - Licence: the repo is Apache-2.0, and the Hugging Face card GilgameshWind/X-ASR-zh-en is tagged apache-2.0. CONFIRMED (the summary called it undocumented).

## B. Verdicts on the numbers that matter

| # | Claim | Verdict | Source / note |
|---|---|---|---|
| 1 | SenseVoice-Small CER: AISHELL-1 2.96, AISHELL-2 3.80, WS net 7.84, WS meeting 7.44, CV-zh 10.78. WER: LS-other 7.18, CV-en 14.71 (vendor) | CONFIRMED | arXiv 2407.04051v3, Table 6 (11 Jul 2024) |
| 2 | Qwen3-ASR 0.6B / 1.7B CER: WS net 5.97 / 4.97, meeting 6.88 / 5.88, AISHELL-2 3.15 / 2.71, CV-zh 6.89 / 5.35, KeSpeech 7.08 / 5.10, ExtremeNoise 17.88 / 16.17. WER: LS-other 4.55 / 3.38. Whisper-v3 9.86 / 19.11 (vendor; bf16, vLLM, greedy) | CONFIRMED | https://huggingface.co/Qwen/Qwen3-ASR-0.6B. The card labels everything "WER". Flash and AISHELL-1 values were not re-checked |
| 3 | Open VN Mandarin macro CER: FireRed2-AED 8.00, Qwen3-1.7B 9.36, Qwen3-0.6B 10.50, Fun-Nano 10.86, Paraformer-large 11.16, SenseVoiceSmall 11.54, Whisper-turbo 30.91 | CONFIRMED | arXiv 2612.14803v1, Tables 7, 9 and 16 (SenseVoiceSmall is 11.55 in Table 20) |
| 4 | Open VN group values (1.7B conversation 13.85, code-switching 7.51; SenseVoiceSmall 16.24 and 9.38) | CONFIRMED. The claim that 0.6B is not broken out is CORRECTED (see A1) | Tables 9 and 20 |
| 5 | MOSS CER: AliMeeting far SenseVoice-Small 37.01, Paraformer-Large 25.64, Fun-ASR-Nano 27.21, Qwen3-Omni 25.72; near-field 16.31 / 9.27 / 9.55 / 8.44; AISHELL-4 24.06 / 20.33 / 19.82 / 18.15. No Qwen3-ASR | CONFIRMED | arXiv 2606.01802v3, Table 5. Also in that table: WS meeting SenseVoice 8.35, Paraformer 7.88, Fun-Nano 7.39 (independent) |
| 6 | CS-Dialogue zero-shot MER: SenseVoice 6.71, Paraformer 9.65, Qwen2-Audio 9.76, Qwen3-Omni 11.70, Whisper-L-v2 15.29. SenseVoice ASCEND 13.96, TALCS 8.72 | CONFIRMED | arXiv 2502.18913v3. Note: 4.42 and 15.57 are the overall CER and WER columns, not per-language |
| 7 | transcribe.cpp speed on a Ryzen 7 PRO 4750U CPU: SenseVoice Q8_0 20.71× / 18.76× realtime (RTF 0.048 / 0.053); Qwen3-0.6B Q8_0 RTF 0.17 / 0.21; Q4_K_M 0.15 / 0.19; 1.7B Q8_0 0.37 / 0.44 | CONFIRMED | transcribe.cpp docs, 2026-09-14. Thread count not stated |
| 8 | Q8_0 is lossless and Q4_K_M costs a little: 0.6B LS-clean WER 2.12 → 2.26, 1.7B 1.62 → 1.81; FLEURS-zh reference 7.6 vs Q8_0 7.64 | CONFIRMED | Same docs |
| 9 | Official sherpa 0.6B int8 package: 878,702,423 bytes; files 42M + 174M + 721M; hotwords flag `--qwen3-asr-hotwords`; RTF 0.077 on 272 s of Chinese with VAD and 2 threads; short clips 0.10–0.17 | CONFIRMED | HEAD request (last-modified 2026-04-07) and https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/pretrained.html. Exact short-clip range: 0.096–0.168. Hardware not stated. No official 1.7B package |
| 10 | llama.cpp PR #19441 merged 2026-04-12 | CONFIRMED (title "mtmd: qwen3 audio support (qwen3-omni and qwen3-asr)") | The build number b8769 is not on the PR page: UNVERIFIABLE |
| 11 | ggml-org GGUF sizes: 0.6B Q8_0 805 MB + mmproj 214 MB; 1.7B Q8_0 2.17 GB + mmproj 356 MB; Apache-2.0 | CONFIRMED | Hugging Face file trees |
| 12 | Intel N100, 2 threads: RTF 0.71 on 600 s; more than 15 GB and out of memory on 10 minutes without chunking | CONFIRMED | https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU. The decoder there is dynamic int8. The card also reports an unnamed desktop x86 at RTF 0.32 for int8 |
| 13 | Qwen3-ASR limits: 1200 s per ASR call, 300 s for the aligner; GPU RTF 0.0092 / 0.0148; no code-switching or context-biasing evaluation; SenseVoice not compared | CONFIRMED | arXiv 2601.21337, Tables 1–2 |
| 14 | vLLM on CPU: AVX-512 recommended, AVX2 gives "limited features" | CONFIRMED | vLLM CPU installation docs |
| 15 | FireRedASR2 vendor CER (Avg-Mandarin-4): AED 3.05, LLM 2.89, Qwen3-ASR 3.76, Fun-Nano 4.55; WS net / meeting 4.57 / 4.53; Apache-2.0; AED input at most 60 s; released 2026-02-12 | CONFIRMED | arXiv 2603.10420v1, Table 6, and https://github.com/FireRedTeam/FireRedASR2S |
| 16 | FireRed sherpa speed: AED 1 thread RTF 0.333 on 10 s; 3 threads RTF 0.182 on 272 s with VAD; hardware not named | CONFIRMED | https://csukuangfj.github.io/sherpa/onnx/FireRedAsr/pretrained.html |
| 17 | Miri-Labs M5 RTFs (2 threads): SenseVoice 0.031, X-ASR 0.020, Fun-Nano 0.114, Qwen3-0.6B int8 0.197, FireRed2-AED int8 0.341 | CONFIRMED | Miri-Labs report. Its Qwen3-1.7B row ran on the Apple GPU (MPS), so it is not a CPU number |
| 18 | VAD table (FireRedVAD F1 97.57 and false alarm 2.69; Silero 95.95 / 9.41; TEN 95.19 / 15.47; FunASR 90.91 / 44.03) | CONFIRMED (vendor) | arXiv 2603.10420v1, Table 3 |
| 19 | FunASR long-form page: SenseVoice CER 7.81 and CPU RTF 0.058; Fun-Nano 8.06 and 0.274; Paraformer-Large 10.18 and 0.064 | CONFIRMED (vendor; the page says its own provenance is incomplete) | https://modelscope.github.io/FunASR/benchmark.html. CPU not named |
| 20 | ASR-EC: zero-shot 20.7–30.4 on the 8.11 set and 24.1–33.1 on the 12.42 set; LoRA 7.88–8.57; multimodal 5.12 | CONFIRMED for the 8.11 set | Table 4 of https://aclanthology.org/2025.emnlp-industry.110.pdf. On the 12.42 set LoRA was **worse** than doing nothing (12.36–14.59), and the best multimodal result was 5.96 |
| 21 | Text-only correctors broke 13–32 % of correct transcripts; 1–3 % with audio | CONFIRMED | arXiv 2610.30385 (Gemini 2.5 Flash; the prompts differ between the two arms) |
| 22 | Open ASR Leaderboard English average WER: Qwen3-1.7B 5.76, Whisper-v3 7.44, turbo 7.83; 0.6B 6.42 | CONFIRMED | Paper v4 (data as of 27 Mar 2026). The 0.6B value is only in the 6 May 2026 mirror snapshot |
| 23 | Qwen-Audio-3.x-ASR is API-only | CONFIRMED as far as checkable | No Hugging Face repo found. DataLearner lists the weights as proprietary. Alibaba Cloud documents qwen-audio-3.1-asr-flash as an API. Release dates were not re-checked |
| 24 | SenseVoice licence "commercial use allowed with attribution" | PARTLY CONFIRMED | FunASR MODEL_LICENSE v1.1 (https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE) grants free use, copying and sharing with attribution and model-name retention. It never says "commercial". It also has a clause that ends the licence for "denigration … against [FunASR Software]". Code is MIT |

## C. Smaller corrections

- **Tensor G1 cores (qwen-cpu note, §4C).** The note says the phone's two big cores are "one Cortex-X1, one A76". Tensor G1 has **two Cortex-X1 and two A76** big cores. The in-repo note `docs/session-notes-2026-05-19-qwen-integration.md` confirms RTF 1.05 for short segments and 1.5–1.7 after throttling.
- **Phone model file size.** The phone's `qwen3-asr-0.6b-q8_0.gguf` is 1.35 GB. A Q8_0 0.6B model is about 0.85–1.02 GB (transcribe.cpp 850 MB; ggml-org 805 + 214 MB). It is probably mixed precision or a different file layout. Check it before reusing it on the PC.
- **FireRed AED input limit.** The sherpa example caps VAD segments at 20 s. The model's own limit is 60 s per the FireRed README.

## D. Estimates (cannot be checked; plausibility only)

- **Qwen3-0.6B on this PC: estimated RTF 0.5–0.8.**
  - The three same-runtime ratios to SenseVoice give 0.084 × {3.5–4 (transcribe.cpp), 4.7 (Audio Note), 6.4 (Miri-Labs, same sherpa int8 package)} ≈ **0.30–0.54**.
  - So the 0.5–0.8 range may be pessimistic for sherpa or GGUF, but nothing was measured on x86 with 2 cores.
- **X-ASR about 0.05, FireRed AED int8 0.6–0.9, pipeline total 0.27.** The arithmetic is correct. The inputs are M5 ratios × 2.7 and are unmeasured.

## E. Still unverifiable

- No source puts Qwen3-ASR on AliMeeting-far or AISHELL-4 alongside SenseVoice under one method.
- How the official sherpa 0.6B int8 package was quantized.
- Any x86 2-core timing for Qwen3-ASR, X-ASR, FireRedASR2 or Fun-ASR-Nano.
- The Fun-ASR-Nano, Dolphin and Whisper licences were not re-checked here.
