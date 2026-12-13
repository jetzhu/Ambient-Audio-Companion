# Fact-check of the two gap notes (2026-12-12)

Checks `gap_farfield_accuracy.md` and `gap_small_cpu_speed.md` against their primary sources, fetched today. Public pages only:
- GitHub issues, PRs and files, read through `gh` or raw.githubusercontent;
- arXiv HTML pages, and two arXiv PDFs turned into text;
- four screenshots attached to sherpa-onnx issue #3569.

No model or data was downloaded or run.

Verdicts: **CONFIRMED**, **CORRECTED** (with the right value and its source), **UNVERIFIABLE**. CER = Chinese character error rate, WER = English word error rate, MER = mixed zh-en error rate, RTF = processing time / audio length. "Independent" = not Alibaba/Qwen.

---

## A. What changes the conclusions

1. **A second same-source far-field test exists, and it is also a tie.** chumi PR #36 (merged 2026-10-28; https://github.com/FakeEnd/chumi/pull/36) tested 100 AliMeeting far-field utterances, each recognised separately, on an i9-12900H laptop. Precision: the official sherpa int8 package for Qwen, int8 for SenseVoice.

   | Model, setup | CER | RTF |
   |---|---|---|
   | SenseVoice int8, CPU, 4 threads | 24.1 | 0.09 |
   | Qwen3-ASR-0.6B int8, CPU, 4 threads | 24.7 | 0.62 |
   | Qwen3-ASR-0.6B int8, CPU, 4 threads on performance cores only | 24.7 | **0.35** |
   | Qwen3-ASR-0.6B int8 on an RTX 3060 | 23.8 | – |
   | Whisper-turbo on CUDA | 41.1 | – |

   - Same source, independent.
   - On the same machine, Qwen 0.6B int8 costs **3.9×** SenseVoice when pinned to performance cores, and 6.9× unpinned.
   - The notes cite PR #35's 0.90 (4 threads). PR #36 explains it: with only performance cores it drops to 0.35.

2. **A Qwen3-ASR number on AISHELL-5 does exist.** The gap note says none does; that is refuted.
   - Source: arXiv 2605.30899, Table 3 (SJTU X-LANCE, AISpeech and others; independent of Alibaba): https://arxiv.org/html/2605.30899
   - AISHELL-5 ("Noise/Reverb"), CER: SenseVoice-Small **38.63**, Qwen3-ASR-1.7B **25.46**. That is about 34 % fewer errors for 1.7B.
   - CS-Dialogue, MER: 7.52 vs 7.00.
   - The page gives no precision or hardware, and does not say whether the authors ran the models themselves. There is no 0.6B row.
   - This is the only same-source SenseVoice vs Qwen comparison on real far-field audio where Qwen is not the int8 package. It is the 1.7B model, though, not 0.6B.

3. **"The official sherpa int8 package is the slowest x86 route" is not supported.** The only same-machine comparison found points the other way.
   - Source: PuriPuly-heart issue #189 (https://github.com/kapitalismho/PuriPuly-heart/issues/189). Hardware: Ryzen 7 9800X3D, Zen 5 with AVX-512 VNNI. Audio: 18 LibriSpeech clips.
   - The table gives median decode time per clip / CPU-seconds per audio-second. Since CPU-seconds ≈ threads × RTF, RTF ≈ the second value ÷ threads.

     | Threads | sherpa int8 (official package) | transcribe.cpp Q8_0 | RTF, sherpa vs transcribe.cpp |
     |---|---|---|---|
     | 2 | 496 ms / 0.231 | 669–821 ms / 0.30–0.37 | ≈ 0.12 vs 0.15–0.18 |
     | 4 | 447 ms / 0.419 | 461 ms | parity |

   - Caveat: AVX-512 VNNI helps onnxruntime's int8 kernels, and this PC has no VNNI. So the order on Skylake is unknown. Still, nothing supports ranking ggml Q8_0 ahead of sherpa int8.

4. **The ≤ 0.3 question stays open; the int4 route is a coin flip, not a "probably".** The int4 ONNX estimate (0.22–0.35) is a little optimistic; recomputed it is **0.27–0.36**. See C3.

5. **The sherpa-onnx "decodes past `<|endoftext|>`" bug is fixed in sherpa-onnx 2.0.4, the version installed on this PC.**
   - Issue #4294 was closed by PR #4295 on 2026-11-26.
   - The GitHub compare API shows the fix commit `b976163` is in v2.0.4 (released 2026-12-09) and not in v2.0.3.
   - chumi and boardcast ran 2.0.1; Miri-Labs and Kanal ran 1.13.8. So all four published scores for Qwen int8 predate the fix. Their Qwen int8 numbers may carry some junk text after the end-of-text token, which would make the ties slightly unfair to Qwen. How much is not known; the reports in #4294 were for Turkish, Hindi and French.

---

## B. Far-field accuracy note (`gap_farfield_accuracy.md`)

| # | Claim | Verdict | Source and notes |
|---|---|---|---|
| F1 | chumi, AliMeeting far-field, 291 utterances: Qwen 0.6B int8 17.4 (product path 17.43), SenseVoice 17.5 (17.69); Paraformer-zh 14.4; FireRedASR-AED-L 9.5; Whisper-turbo 31.8; AMI WER 19.83 / 18.04 / 22.8 | **CONFIRMED** | PR #33 (Whisper 31.8 / 22.8, and the data: "AliMeeting 远场会议 291 句 … 40 % 是 3 秒以下"), PR #34 (table), PR #35 and `docs/transcription.md` ("17.43 %", "17.69 %"). Apple M5 CPU, 4 threads, sherpa-onnx-node 2.0.1, official package pinned at `csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25@68818b2`. The split and the selection rule are not stated. Two details: the 17.5 comes from PR #34's non-product run, and the Qwen product path passes the glossary as hotwords |
| F2 | boardcast, AISHELL-4 scenario meetings, 3 × about 10 min, CER: SenseVoice 13.95, Qwen 0.6B int8 14.32; per meeting 16.65/16.05/9.02 vs 17.52/17.97/7.35; Paraformer 13.55 with 18 exceptions; Whisper-small 42.46 (36.81 after t2s) | **CONFIRMED** | `eval/asr/long-meetings-2026-11-02.md`. The repo now redirects to `HsiangNianian/alcyo`. Labelled "ordered overlap diagnostic only". sherpa-onnx 2.0.1, CPU, 2 threads, VAD on |
| F3 | boardcast's Qwen is the official int8 package | **UNVERIFIABLE** (probable) | `models.json`, which the page cites, returns 404. The 941 MiB file size matches chumi's "about 941 MB" for the official package unpacked |
| F4 | Kanal, AISHELL-4 test, 26 single-speaker channel-0 clips: Qwen 0.6B 55.5, 1.7B 85.2, Nemotron 33.2, Whisper-turbo 83.2 (sherpa bug); ASCEND, 60 mixed clips: 0.6B 12.3 auto / 12.0 forced, 1.7B 23.1 / 14.5, Whisper-turbo 19.6 | **CONFIRMED** | `docs/PROGRESS.md` (Ryzen 9 PRO 8945HS, 4 threads, sherpa 1.13.8, int8). One caution: 1.7B's 85.2 on AISHELL-4 is from the forced-language run, where the header-leak fix does not apply. Treat it as a broken community export, as the note does |
| F5 | AISHELL-5 Eval1 CER: SenseVoice 24.63, Paraformer 20.16 (fine-tuned 16.65), Whisper-small 50.69, Qwen2-Audio 29.92; Eval2 with SpatialNet cpCER 50.64 / 48.67 / 65.72 / 54.48 | **CONFIRMED** | arXiv 2505.23036v1, Table 3. Eval1 has no front-end; its segmentation is not described |
| F6 | "No Qwen3-ASR number on AISHELL-5" | **CORRECTED** | 1.7B scored 25.46 vs SenseVoice 38.63 in arXiv 2605.30899 (see A2). No 0.6B number was found |
| F7 | Xiaomi-CocktailASR-1: 1.7B AliMeeting-near 6.39 and WenetSpeech meeting 5.84 ("non-empty WER"); far-field target-speaker 39.64; StepAudio2 6.82 | **CONFIRMED** | arXiv 2609.11274, Tables 2 and 3 (from the PDF text). Far-field uses channel 0. The paper labels the far-field result "WER" but defines it as target-speaker error rate, and the note's caveat about that is right. "Independent" means a competitor (Xiaomi), not a neutral party. MC-TS-ASR 27.5 is a cited earlier result, not a run in this paper |
| F8 | Hy ASR 3.0: Qwen3-ASR-Flash (API) AliMeeting near/far 7.13 / 23.14; FunASR-Flash 5.94 / 22.02; Hy 5.47 / 21.52; SpeechIO locked/unlocked Flash 3.62 / 6.47, FunASR-Flash 5.95 / 2.61 | **CONFIRMED** | arXiv 2611.14908 (PDF text, line "AliMeeting near/far 7.13/23.14 …"). The split is not stated |
| F9 | NIM4-ASR: 1.7B WS meeting / net / SpeechIO / KeSpeech 4.00 / 4.13 / 2.55 / 4.98; CS-Dialogue 5.44; Fun-ASR-Nano 4.68 / 5.22 / 2.78 / 7.18 / 5.37; FireRedASR2S-LLM CS-Dialogue 4.63; hallucination rates 1.7B 0.018 / 0.120 / 0.345 / 0.249 % | **CONFIRMED**, with two label fixes | arXiv 2604.18105, Tables 2 and 5. By NIO's Advanced Intelligent Systems Group. The paper calls the code-switching metric **CER**, not MER. The hallucination rate leaves out WS-meeting, WS-net, SpeechIO and MLS-English. Baselines were "reproduced following the official guidelines"; precision is not stated |
| F10 | SQuTR, CosyVoice-3 TTS speech plus DEMAND / NOISEX babble, CER clean / 20 / 10 / 0 dB: SenseVoice 5.32 / 6.22 / 6.44 / 11.99; 1.7B 3.07 / 3.19 / 3.40 / 5.43 | **CONFIRMED** | arXiv 2602.12783, Table 6. FP16, greedy, A100 |
| F11 | Open VN publishes no per-dataset numbers for other models; the repo's `docs/results.md` has groups only; the repo has no Qwen3-ASR, FireRedASR2 or Fun-ASR-Nano recipe | **CONFIRMED** | Captions of Tables 1–24 in arXiv 2612.14803v1: only Table 11 is per-dataset, and it covers only VoxNexus. Repo `recipes/` holds 9 recipes; SenseVoice and Paraformer run through funasr on 8 × L20 GPUs |
| F12 | "Both same-source tests used the official sherpa int8 0.6B package" | **CONFIRMED** for chumi (PRs #34 and #36). **Probable** for boardcast (F3) | – |
| F13 | "No source scores Qwen3-ASR at bf16 or Q8_0 on AliMeeting-far, AISHELL-4 or RAMC alongside SenseVoice" | **CONFIRMED** for 0.6B (no source found in English or Chinese searches). For 1.7B, the only such pair is AISHELL-5 (A2) | AgentEar PR #87 (iDoris-ai/AgentEar) compares SenseVoice with Qwen 0.6B and 1.7B, but only on FLEURS-zh and ASCEND, not far-field |
| F14 | Q8_0 vs bf16 on Chinese: FLEURS-zh 7.6 vs 7.64; antirez's Q8 matched the reference on 24 FLEURS clips in 8 languages; cstr F16 0.080 vs Q4_K 0.091; a Q4_K encoder gave empty or repeated output, fixed by keeping the encoder at Q8_0 | **CONFIRMED** | antirez README ("Both precisions matched the CPU reference's normalized transcripts on 24 FLEURS recordings … small regression set"; CUDA/ROCm). cstr card ("2026-07 rebake — audio tower now Q8_0 (fixes empty / repeated transcripts)"; "The Q8_0 and F16 files were never …"). One addition: the 225H article measured W8A8 (activations quantized too, as in the sherpa package) at CER 12.90 against 9.37 for weight-only int8 on its own 30 clips. That is independent support for "dynamic int8 costs accuracy" |
| F15 | Issue statuses | **CONFIRMED**, except two | QwenLM #129 (1.7B, vLLM 0.17.1 Docker, "About 1 in 10 files", "about 2,000 times") and #213 (open; fix PR #103 open) are confirmed. #213 adds measured runaway rates on 180 s chunks: 37.5 % shipped, 14.3 % with the fix, 10.2 % on vLLM, and 0/39 for both once unintelligible audio is excluded. **Corrected:** QwenLM #211 was **closed** on 2026-11-25; it is not an open question. **Corrected:** sherpa #4294 is fixed in 2.0.4 (A5). sherpa #4034 confirmed (maintainer: "Please use a VAD to chunk"). llama.cpp #33075 open, #32689 closed 2026-11-22, #22357 and #21847 closed 2026-05-15: confirmed |

---

## C. Small-CPU speed note (`gap_small_cpu_speed.md`)

### C1. Measured points

| # | Claim | Verdict | Source and notes |
|---|---|---|---|
| S1 | Broadwell Xeon 2.2 GHz (e2-standard-8, family 6 model 79), llama.cpp 0.6B Q8_0 + Q8_0 mmproj, jfk 11 s: generation 3.03–3.36 s → RTF 0.28–0.31; ×4.3 / ×6.9 slower than M4 | **CONFIRMED** | llamadart #599 (table row "generation … 3025–3360"). The thread count is **not stated**. It was a scratch build with per-call timing, run while cancels were being injected. e2-standard-8 VMs have 4 cores / 8 vCPUs, so the run could have used 4 cores or only hyperthreads. That makes the ×1.3–1.6 scaling to this PC fragile (C3) |
| S2 | EPYC 7642, 2 threads, sherpa-onnx 1.13.0 Python, official 0.6B int8, de.wav 6.72 s: decode 2.968 s → RTF 0.44; the sherpa author's Mac 0.743 s → 0.111 | **CONFIRMED** | Screenshots in sherpa-onnx #3569: `num_threads=2`, `max_new_tokens=128`, greedy; "decode_time: 2.968s … rtf: 0.4417"; lscpu shows 2 × 48 cores, max 2300 MHz; `sherpa_onnx 1.13.0`. The issue has **no reply**, so the 4× gap is unexplained (shared server load and the Python API vs the C++ binary are both possible). Treat it as one point |
| S3 | Daumee N100: 600 s, 19 chunks, RTF 0.71, peak 5.7 GB, Docker with 2 threads; "Without chunking, 10-min audio consumes 15GB+ and gets OOM-killed"; short clips 0.84–1.36; about 100 ms/token; unnamed desktop int8 0.32 / FP32 0.63 | **CONFIRMED**, with one correction | HF card README. **Corrected:** the card names LibriSpeech only for the short clips (6 rows shown, although the card says 13 samples). The content and language of the 600 s audio are **not stated**, so it should not be called English LibriSpeech. The 12.4 s clip is RTF 0.97. Short-clip thread count not stated. FP32 encoder, dynamic INT8 decoder: confirmed |
| S4 | Pi 5, 4 threads, wyoming rhasspy int4-merged export, onnxruntime 1.32: 19.5 s took 6.34 → 4.14 s (RTF 0.21), peak 1.90 → 1.58 GB; v3.6: "~235 ms per second of audio", 30 s clip 4.16 → 2.87 GB | **CONFIRMED** | Release notes v3.12.0 and v3.6.0. v3.6.0 also gives the LibriSpeech test-other WER of 5.35 % (n = 200) for the int4 export |
| S5 | Ryzen 7 5700X, 4 threads pinned to physical cores: 0.6B 19.5 s took 2.85 → 1.76 s (RTF 0.090), peak 1.69 GB; 1.7B 5.54 → 4.03 s (RTF 0.207), peak 2.84 GB | **CONFIRMED** | wyoming PR #156 |
| S6 | Core Ultra 5 225H, 0.6B: ORT int8 → OpenVINO weight-only int8; 300 s took 78.8 → 26.2 s (RTF 0.26 → 0.087); 25 s 6.41 → 2.81 s; 4.2 s 0.92 → 0.49 s; 8 threads +24 %; 28 → 12 W +33 %; int4 CER 75 %; memory 1.9–3.2 GB | **CONFIRMED**, with corrections | 53ai.com repost (author 杨芳贤 of 53AI; account 「AI云枢」, 2026-11-29). **Corrected:** the container quota was **8 cores** / 4 GiB with `ASR_THREADS=4`, not "4 cores". The 3× gain is not quantization alone: it also includes a padding and position fix, a stateful decoder and batch 4 (about 6 ms per sequence per step). So 0.087 is a batched-throughput figure. The int4 failure was int4 *weights* (CER 75.46), and int4 gave "no speed gain" there |
| S7 | i9-12900H, sherpa-onnx-node 2.0.1, official 0.6B int8: RTF 0.90 (4 threads), 1.14 (8 threads); M5, 4 threads 0.152 / 0.161; SenseVoice on M5 0.013 / 0.014 | **CONFIRMED** | chumi PR #35 and `docs/transcription.md`. The note's guess that 0.90 is "probably E-core scheduling" is **confirmed** by PR #36: 0.62 unpinned, **0.35 on performance cores only**, against 0.09 for SenseVoice |
| S8 | transcribe.cpp on a Ryzen 7 PRO 4750U: 0.6B Q8_0 RTF 0.17 / 0.21 | **CONFIRMED** (already in verification.md) | `docs/models/qwen3-asr-0.6b.md`: jfk 1.86 s (5.91×), dots 7.55 s (4.68×). Thread count still not stated |
| S9 | SenseVoice int8 on RK3588 A76: 0.099 / 0.065 / 0.049 / 0.049 at 1 / 2 / 3 / 4 threads; i5-3570: 0.226 / 0.123 at 1 / 2 threads | **CONFIRMED** | sherpa SenseVoice pretrained page ("Cortex A76 (int8 quantization) 0.099 0.065 0.049 0.049"; audio not named). dotty-stackchan #135 (sherpa-onnx 1.13.2, 7.15 s English) |
| S10 | boardcast SenseVoice 0.054 vs Qwen 0.183 at 2 threads → ratio about 3.4 | **CORRECTED** (in scope) | These RTFs are from the **English** earnings-call table, not the Chinese meetings. They are "pipeline RTF" (VAD, segmentation and voiceprints included), and each model ran on a separate GitHub runner. The page says "timings are observations, not a controlled same-host speed ranking". Use 3.4 only as a weak lower-bound ratio |
| S11 | llama.cpp: 60 s of audio = 807 prompt tokens; a 10-hour WAV takes 8.33 GiB; "default 2,048-token context" | **CONFIRMED** for 807 and 8.33 GiB (llama.cpp #34274). **UNVERIFIABLE** that 2,048 is the *default* | n_ctx 2048 is that reporter's server setting; the issue does not say it is the default |
| S12 | sherpa `max_total_len=512` truncates a 30 s clip; about 110 MiB per 512 positions | **CONFIRMED** | sherpa-onnx #4034 |
| S13 | Calibration figures for the compute arithmetic: i7-8550U 7B Q4_0 pp512 13.4 t/s at 4 threads; i5-6300U Gemma 4 E2B Q4_K_M about 42 t/s prompt / 10 t/s generation at 2 threads | **CONFIRMED** as quoted | mgroeber.de; XDA. The XDA figure is from a casual first `llama-cli` run with no benchmark method, so treat it as anecdotal |

### C2. New speed data the note lacked

- **chumi PR #36** (A1): i9-12900H, ratio of Qwen 0.6B int8 to SenseVoice int8 on the same machine: **3.9× on performance cores, 6.9× unpinned**.
- **PuriPuly #189** (A3): Zen 5, sherpa int8 0.6B at 2 threads RTF ≈ 0.12 on short English clips; transcribe.cpp Q8_0 is 1.3–1.65× slower at 2 threads. Other findings there:
  - Going from 2 to 4 physical threads was only about 10 % faster. The author calls 2 threads "the CPU-efficient point".
  - Thread count never changed a transcript.
- **Nothing new on 2-core x86.** Searches in English and Chinese found no timing on a 2-core x86 laptop, an N150/N305, or a U-series Core.
  - LangTextFlow #110/#112 (2 threads, queued) have no results.
  - The CSDN, 腾讯云 and 53ai aggregator hits had no setup details. The 53ai article is the exception, and it is already used as S6.

### C3. The estimate for the i7-6600U

| Route | Note's estimate | Re-check | Verdict |
|---|---|---|---|
| 0.6B, official sherpa int8 package, 2 threads | 0.35–0.6 (≈ 0.45) | x86 ratios to SenseVoice: 3.4 (boardcast, weak), 3.9 (12900H, performance cores), 6.9 (12900H unpinned). Times this PC's 0.074–0.084, that gives 0.25–0.58. EPYC at 2 threads gives 0.44. Zen 5 at 2 threads (0.12) scaled by 2.5–4× for clock, AVX-512 and VNNI gives 0.3–0.48 | **Plausible, slightly pessimistic.** Better: **0.3–0.55, central ≈ 0.4** |
| 0.6B, ggml Q8_0 | 0.3–0.5 (≈ 0.4) | Broadwell route: with the thread count unknown, the factor is ×1.3–2.2, giving 0.36–0.68. The 4750U route gives 0.34–0.46 if 4 threads were used. Zen 5 puts transcribe.cpp at 1.3–1.65× sherpa at 2 threads. First principles give 0.25–0.45 | **Optimistic relative to sherpa.** Better: **0.35–0.6**. The claim that Q8_0 is faster than the sherpa package is unsupported (A3) |
| 0.6B, int4 "merged" ONNX | 0.22–0.35 (≈ 0.28) | **Pi 5 route, arithmetic corrected.** The SenseVoice speed ratio between the A76 and this PC is 0.049–0.054 against 0.074–0.084, which is **0.58–0.73**, not 0.65–0.75. That gives **0.29–0.36**.<br>**5700X route.** 4 Zen 3 cores at about 4.5 GHz against 2 Skylake cores at about 3.1 GHz, adjusted for IPC (Zen 3 about 1.2× Skylake per clock), comes to about 3.0–3.5× this PC's compute. That gives **0.27–0.32** | **Corrected: 0.27–0.36, central ≈ 0.31.** It sits right at the ≤ 0.3 target; it does not "probably meet" it. int4 accuracy on Chinese is still unchecked |
| 0.6B, OpenVINO int8 weight-only | 0.2–0.35 | The 225H 0.087 is batch-4 throughput after several non-quantization fixes, from one author's unpublished pipeline | **UNVERIFIABLE**; low confidence, as the note says |
| 1.7B, ggml Q8_0 | 0.8–1.2 | 1.7B / 0.6B time ratio: 2.1–2.2 (transcribe.cpp), 2.3 (wyoming), 1.8 (Kanal sherpa int8). Applied to the corrected 0.6B range that gives about 0.7–1.3 | **CONFIRMED** (plausible) |
| 1.7B, int4 ONNX | 0.5–0.8 | 0.207 × 3.0–3.5 = 0.62–0.72 | **CONFIRMED** (plausible) |
| "0.6B costs 3–6× SenseVoice" | – | x86 evidence: 3.4–6.9. Apple M5: 6.4 and 11.7. transcribe.cpp ggml-to-ggml: 3.5–4 | **CORRECTED: 3.5–7× on x86** (up to 12× on Apple M5 with the sherpa package) |
| "1.7B costs 2.1–2.3× 0.6B" | – | Kanal's sherpa int8 gives 1.8 | **CONFIRMED**; 1.8–2.3 |
| 4 threads ≈ 2 threads × 0.9–1.15 | – | wyoming: hyperthreads slow it down. PuriPuly: going from 2 to 4 physical threads gave only about 10 %. This PC's own SenseVoice runs used different audio | **CONFIRMED** (plausible). "Use 2 threads" is sound |
| Re-pass costs: 0.6B on 20 % of speech adds 0.06–0.12; 1.7B on 10–15 % adds 0.07–0.18 | – | Holds with the corrected ranges: 0.2 × (0.3–0.6) = 0.06–0.12; 0.15 × (0.5–1.3) ≤ 0.2 | **CONFIRMED** |
| Memory: 0.6B 1.5–3 GB, 1.7B 2.5–7 GB with segments of 30 s or less | – | Measured 1.58–3.18 GB (wyoming, 225H, PuriPuly peak about 2 GB, Kanal 2.7 GB) and 2.84 / 4.07 GB for 1.7B (wyoming, Kanal) | **CONFIRMED** |

**Bottom line on speed:** no 2-core x86 measurement exists anywhere. The best x86 anchors now are:
- the same-machine ratios to SenseVoice of 3.9–6.9 (chumi #36);
- the EPYC 2-thread 0.44 (sherpa #3569).

Both put the official sherpa int8 0.6B at roughly **0.3–0.55** on this PC. Every 0.6B route straddles 0.3. A local timing is still needed before replacing SenseVoice on all audio. It is not needed to decide on 0.6B as a re-pass.

---

## D. Still unverifiable

- Any Qwen3-ASR timing on a 2-core x86 CPU.
- Qwen3-ASR-0.6B at bf16 or Q8_0 against SenseVoice on AliMeeting-far, AISHELL-4 or RAMC (the only non-int8 pair is 1.7B on AISHELL-5).
- Any RAMC per-model number for these models.
- Which export boardcast pinned (`models.json` returns 404).
- Thread counts for the Broadwell (llamadart) and 4750U (transcribe.cpp) runs.
- Whether onnxruntime int8 still beats ggml Q8_0 on a CPU without VNNI, such as this one.

## Sources (new in this check)

- chumi PR #36: https://github.com/FakeEnd/chumi/pull/36 (and PRs #33–35, `docs/transcription.md`)
- arXiv 2605.30899, Table 3: https://arxiv.org/html/2605.30899
- PuriPuly-heart #189: https://github.com/kapitalismho/PuriPuly-heart/issues/189
- sherpa-onnx #4294 / PR #4295 and releases v2.0.3 and v2.0.4: https://github.com/k2-fsa/sherpa-onnx/issues/4294 ; https://github.com/k2-fsa/sherpa-onnx/releases
- boardcast/alcyo `eval/asr/long-meetings-2026-11-02.md` and `sweep-2026-11-02.md`: https://github.com/HsiangNianian/alcyo/tree/main/eval/asr
- sherpa-onnx #3569 screenshots: https://github.com/k2-fsa/sherpa-onnx/issues/3569
- llamadart #599: https://github.com/leehack/llamadart/issues/599
- Daumee card: https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU
- wyoming-faster-whisper releases v3.6.0, v3.10.0, v3.12.0 and PR #156: https://github.com/OHF-Voice/wyoming-faster-whisper
- 53ai: https://www.53ai.com/news/OpenSourceLLM/2026112993786.html
- Kanal `docs/PROGRESS.md`: https://github.com/TONiiV/Kanal/blob/main/docs/PROGRESS.md
- AISHELL-5: https://arxiv.org/html/2505.23036v1 ; SQuTR: https://arxiv.org/html/2602.12783 ; NIM4-ASR: https://arxiv.org/html/2604.18105 ; Xiaomi-CocktailASR-1: https://arxiv.org/pdf/2609.11274 ; Hy ASR 3.0: https://arxiv.org/pdf/2611.14908 ; Open VN: https://arxiv.org/html/2612.14803v1 and https://github.com/VoxNexusAI/voxnexus-asr-bench
- antirez/qwen-asr README; cstr/qwen3-asr-1.7b-GGUF card; QwenLM/Qwen3-ASR #129, #211, #213; llama.cpp #34274
- AgentEar PR #87 (FLEURS / ASCEND only): https://github.com/iDoris-ai/AgentEar/pull/87
