# ASR models for this PC: SenseVoice vs Qwen3-ASR, and what to try next

Date: 2026-12-12. Based on the four notes in `research_notes/ASR models for this PC/`. Where `verification.md` corrected a number, the corrected value is used here. Public web pages only. No model was downloaded or run; four HTTP HEAD requests were made today to read archive sizes.

Updated later on 2026-12-12 with a second search for the two open gaps: far-field accuracy and speed on small CPUs (section 8; notes `gap_farfield_accuracy.md`, `gap_small_cpu_speed.md`, and the fact-check `gap_verification.md`, whose corrected values are used). Sections 1, 4 and 6 were changed where the new facts changed them, and the new sources were added to section 7. Still nothing downloaded or run.

Updated again on the evening of 2026-12-12 with local speed measurements (section 9). jet approved three downloads (FireRedASR2-AED, X-ASR, Qwen3-ASR-1.7B), which were timed with public sample audio only. Sections 1 and 6 each got one line pointing to the results.

Metrics: **CER** = Chinese character error rate, **WER** = English word error rate, **MER** = mixed zh-en error rate (each Chinese character and each English word counts as one token). Lower is better. "Vendor" = the model's maker reports it; "independent" = a third party ran it. RTF = processing time / audio length on this PC; **est.** marks an estimate, not a measurement.

This PC: i7-6600U, 2 cores / 4 threads, AVX2, no AVX-512/VNNI, 19 GB RAM, no usable GPU. Measured here: SenseVoice-Small int8 (sherpa-onnx) RTF 0.084; faster-whisper small 1.76; faster-whisper large-v3-turbo 7.3. Target: RTF ≤ 0.5, ideally ≤ 0.3.

---

## 1. Short answer

- **SenseVoice-Small accuracy.** On clean read Mandarin it is good: AISHELL-1 CER 2.96, WenetSpeech meeting CER 7.44 (vendor, July 2024 model; there is no newer checkpoint). On real conversation it is much weaker: 16.24 CER on Open VN's conversation group, and 37.01 CER on AliMeeting far-field (both independent; other sources give 17.5 and 24.1 on smaller AliMeeting far-field subsets, so the level depends on how the set is cut), and 38.63 on AISHELL-5 noise/reverb [SJ]. Its English is the weakest of the candidates: LibriSpeech-other WER 7.18 (vendor).
- **Qwen3-ASR-0.6B vs SenseVoice: not worth replacing SenseVoice.**
  - On real far-field meetings, three independent same-source tests of the official sherpa-onnx int8 package give a **tie**: AliMeeting far-field CER 17.4 vs 17.5 and 24.7 vs 24.1 [CH], AISHELL-4 meetings 14.32 vs 13.95 [BC] (§8.1).
  - On mixed zh-en speech the same package was **worse** (CS-Dialogue test MER 11.8 vs 8.2; Miri-Labs), with runaway outputs.
  - At full precision or Q8_0 the published gains on conversation are small: about 8 % fewer errors on Open VN's conversation group (14.98 vs 16.24 CER), 4 % on code-switching (9.00 vs 9.38), 9 % on the Mandarin macro average. Only on clean read speech is the gap larger (FLEURS-zh 7.57 vs 10.12).
  - No source scores 0.6B at Q8_0 or bf16 on far-field audio. That number cannot be found online.
  - It costs 3.5–7× SenseVoice's CPU time on x86 (est. RTF 0.3–0.6 here, §8.2).
- **Qwen3-ASR-1.7B is clearly better on hard audio.** AISHELL-5 (in-car, noise and reverb) CER 25.46 vs SenseVoice 38.63, 34 % fewer errors [SJ]. Synthetic babble at 0 dB: 5.43 vs 11.99 [SQ]. Open VN conversation: 13.85 vs 16.24 (−15 %), code-switching 7.51 vs 9.38. It is too slow for all-day audio on this PC (est. RTF 0.7–1.3 at 8-bit, 0.5–0.8 at int4), but it fits as a re-pass on flagged spans.
- **No larger open Qwen ASR model exists.** Qwen-Audio-3.0/3.1-ASR are API-only as far as can be checked. Qwen3-Omni-30B-A3B is open but far beyond 19 GB RAM and 2 cores.
- **The most accurate open model in every independent table is FireRedASR2-AED** (about 1.1B, Apache-2.0). It removes about 30 % of SenseVoice's errors on Open VN, but its est. RTF here is 0.6–0.9. It fits as a **second pass on flagged spans**, not for all audio. Its predecessor FireRedASR-AED-L (v1) gave the best far-field result found: AliMeeting far-field CER 9.5 vs SenseVoice 17.5 in the same test [CH]. No source puts v2 on far-field meetings.
- **The cheapest likely gain is X-ASR-zh-en offline** (0.16B Zipformer transducer, Apache-2.0, est. RTF ≈ 0.05). It beat SenseVoice on short code-switching clips (ASCEND MER 12.2 vs 14.5, CS-Dialogue 5.9 vs 8.2). However, its own README shows it slightly **worse** than SenseVoice on WenetSpeech, and it is a one-author project. It is also the only fast candidate that supports hotwords and LM fusion in sherpa-onnx.
- **Language models.** Hotwords and LM fusion need a transducer (X-ASR) or a prompt-capable model (Qwen3-ASR, Fun-ASR-Nano); SenseVoice has neither in sherpa-onnx. Text-only LLM correction is risky: zero-shot it made Chinese CER much worse, and it broke 13–32 % of transcripts that were already correct. Use LLMs only on flagged spans, with alternatives and audio, and keep the raw text.
- **Speed.** No one has published a Qwen3-ASR timing on any 2-core x86 CPU. The estimates for this PC rest on other machines and are about ±40 % (§8.2). Use 2 threads; 4 threads on this 2-core chip is no faster.
- **What the published data settle now (§8.3).** They are enough to choose the models: SenseVoice stays for all audio; Qwen3-ASR-0.6B is not adopted; flagged spans get a re-pass with FireRedASR2-AED, or with Qwen3-ASR-1.7B where a vocabulary prompt matters. No public test set needs to be run here.
- **What only a local run can settle.** (1) The re-pass model's speed on this PC, which sets how much speech can be re-passed. Public sample audio is enough for that; one 839 MB download (§8.3). (2) How accurate the archive is on our own audio (phone at a distance, TV, overlap, zh-en). No public test covers it. That needs a hand-corrected sample of our recordings, but it is no longer needed to choose the models.
- **Measured on this PC, 2026-12-12 (§9).** At 2 threads: FireRedASR2-AED RTF 0.85–0.90, Qwen3-ASR-1.7B q8 1.23–1.39, X-ASR 0.054–0.073, SenseVoice 0.072–0.078; no throttling in 15 minutes. Within the RTF 0.5 budget FireRed can re-pass about 40 % of speech and Qwen 1.7B about 28 %. The model choice is unchanged; Qwen 1.7B dropped a whole language from one mixed 24 s segment.

---

## 2. Accuracy comparison

Values in one row come from the source named in that row unless noted. Rows from different sources cannot be compared with each other (different normalisation, set versions and precision).

| Test set | Metric | SenseVoice-Small | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B | Other models, same source | Source | Vendor / independent |
|---|---|---|---|---|---|---|---|
| AISHELL-1 test | CER | 2.96 | – | 1.48 [R2] | FireRedASR2-AED 0.57 [R2]; Whisper-L-v3 5.14 [S] | [S]; [R2] | SenseVoice vendor. The 1.7B value is from FireRed's paper; FireRed apparently ran it, but the paper does not say |
| AISHELL-2 test | CER | 3.80 [S] | 3.15 [Q] | 2.71 [Q] | Whisper-L-v3 5.06 [Q] | [S], [Q] | Vendor, different papers |
| WenetSpeech test_net | CER | 7.84 [S] | 5.97 [Q] | 4.97 [Q] | Whisper-L-v3 9.86 [Q]; FireRedASR2-AED 4.57 [R2] | [S], [Q], [R2] | Vendor, different papers |
| WenetSpeech test_meeting | CER | 7.44 [S] | 6.88 [Q] | 5.88 [Q] | Whisper-L-v3 19.11 [Q] / 18.87 [S]; FireRedASR2-AED 4.53 [R2] | [S], [Q], [R2] | Vendor, different papers |
| WenetSpeech test_meeting | CER | 8.35 | – | – | Paraformer 7.88, Fun-ASR-Nano 7.39 | [M] | Independent |
| LibriSpeech test-other | WER | 7.18 [S] | 4.55 [Q] | 3.38 [Q] | Whisper-L-v3 3.97 [Q] | [S], [Q] | Vendor |
| Common Voice en | WER | 14.71 [S] | 9.92 [Q] | 7.39 [Q] | – | [S], [Q] | Vendor; CV versions differ |
| FLEURS zh (Q8_0 GGUF, one runtime) | CER | 10.12 | 7.57 | 7.14 | – | [TC] | Independent (port author) |
| FLEURS en (Q8_0 GGUF) | WER | 7.14 | 4.23 | 3.23 | – | [TC] | Independent (port author) |
| Open VN Mandarin macro, 20 sets | CER | 11.54 (11.55 in Table 20) | 10.50 | 9.36 | FireRedASR2-AED 8.00; Paraformer-large 11.16; Fun-ASR-Nano 10.86; Whisper-turbo 30.91 | [V] | Independent of Alibaba, but VoxNexusAI sells competing models; not stated whether each baseline was re-run |
| Open VN conversation group (WS net + meeting, AliMeeting near + far, AISHELL-4, MagicData-RAMC, AISHELL-5) | CER | 16.24 | 14.98 | 13.85 | FireRedASR2-AED 11.11; Paraformer-large 15.86; Fun-ASR-Nano 15.88; X-ASR streaming 0.96 s 19.43 | [V] | Same as above |
| Open VN code-switching group (CS-Dialogue + TALCS + ASCEND) | CER as labelled by the paper (mixed text, effectively MER) | 9.38 | 9.00 | 7.51 | FireRedASR2-AED 6.93; Fun-ASR-Nano 8.47; Paraformer-large 9.59; X-ASR streaming 0.96 s 10.97 | [V] | Same as above |
| ASCEND code-switch, 400 utt. (sherpa-onnx, 2 threads, greedy) | MER | 14.5 (int8) | 14.7 (official sherpa int8) | 12.8 (bf16 on Apple GPU, not CPU) | X-ASR offline int8 12.2; FireRedASR2-AED int8 11.8; Fun-ASR-Nano int8 13.2; Paraformer-zh int8 15.8 | [ML] | Independent |
| CS-Dialogue test code-switch, 730 utt. | MER | 8.2 (int8) | 11.8 (official sherpa int8) | 8.1 (bf16, GPU) | X-ASR 5.9; FireRedASR2-AED int8 5.6; Fun-ASR-Nano 6.7; Paraformer 7.3 | [ML] | Independent. Newer models may have seen CS-Dialogue in training |
| CS-Dialogue test, zero-shot | MER | 6.71 (CER 4.42 / WER 15.57 overall) | – | – | Paraformer 9.65 (English WER 32.02); Qwen3-Omni 11.70; Whisper-L-v2 15.29 | [CS] | Independent (dataset authors) |
| AliMeeting test, far-field | CER | **37.01** | – | – | Paraformer-Large 25.64; Fun-ASR-Nano 27.21; Qwen3-Omni 25.72 | [M] | Independent. No Qwen3-ASR number in this source; other sources with both models are in §8.1 |
| AISHELL-4 | CER | 24.06 | – | – | Paraformer-Large 20.33; Fun-ASR-Nano 19.82; Qwen3-Omni 18.15 | [M] | Independent |
| HearInContext (synthetic TTS homophones), no context | CER | 8.14 | 7.88 (3.54 with text context) | 7.73 | – | [H] | Independent, but synthetic speech |
| FunASR long-form Chinese, 184 files | CER | 7.81 | – | – | Fun-ASR-Nano 8.06; Paraformer-Large 10.18; Whisper-L-v3 20.02 | [FB] | Vendor (Alibaba); the page says its provenance is incomplete |
| Qwen internal "ExtremeNoise" | CER/WER | – | 17.88 | 16.17 | Whisper-L-v3 63.17 | [Q] | Vendor, internal set |
| Open ASR Leaderboard, English average | WER | not listed | 6.42 | 5.76 | Whisper-L-v3 7.44, turbo 7.83 | [O] | Independent |

Notes:
- SenseVoice numbers come from the July 2024 model (arXiv 2407.04051v3). Qwen3-ASR numbers come from the January 2026 release. FireRedASR2 dates from February 2026. Open VN is from 9 December 2026.
- Qwen's model card labels every column "WER", but its Chinese rows are CER.
- The same CS-Dialogue test gives SenseVoice 6.71 in [CS], 12.81 in MOSS and 8.2 in [ML]. Normalisation differs that much between sources, so compare only within one row.

---

## 3. What the published numbers do and do not tell us

**What they tell us**
- On clean, read Mandarin all modern models are within 1–2 CER points of each other. These sets do not separate the candidates for our use.
- On conversation, meetings and far-field audio, error rates are 10–40 % and the models spread apart. The order holds across several independent sources: FireRedASR2-AED > Qwen3-ASR-1.7B > Qwen3-ASR-0.6B ≈ Fun-ASR-Nano ≈ Paraformer-large ≈ SenseVoice-Small >> Whisper.
- SenseVoice-Small's weakest point is far-field meetings: 37.01 CER on AliMeeting far-field vs 25.64 for Paraformer-Large [M]. If that carries over to a phone in a pocket or across a room, it is the largest single gap in the data.
- SenseVoice-Small is good at code-switching for its size: best zero-shot in [CS], and ahead of the 0.6B int8 package in [ML]. Paraformer loses many English words (English WER 32.02 vs 15.57).
- Whisper is clearly worse on Mandarin conversation (WS meeting about 19 CER; Open VN turbo 30.91 macro, 42.47 on code-switching). This agrees with the 2026-05 internal note.
- **Quantisation can matter more than the model.** The same 0.6B model ranks slightly above SenseVoice at Q8_0 or full precision, but below it in the official sherpa int8 package. Q8_0 GGUF was lossless in every test found (0.6B FLEURS-zh 7.6 reference vs 7.64 Q8_0 [TC]). For a 1.7B ONNX build, a dynamic-int8 decoder took CER on speechio02 from 3.51 to 16.27, with 43 runaway outputs out of 600 [MC]. How the official 0.6B sherpa package was quantised is not documented. It comes from the same third-party export source (`zengshuishui/Qwen3-ASR-onnx`), so it is probably affected.

**What they do not tell us**
- No source has Qwen3-ASR on AliMeeting far-field or AISHELL-4 together with SenseVoice. Open VN's conversation group mixes far-field with near-field and web audio, so it only partly answers the far-field question. (Later search: such sources exist for the official int8 0.6B package and for 1.7B on AISHELL-5; see §8.1.)
- No test covers our conditions together: phone microphone at a distance, TV speech in the background, overlapping talkers, everyday zh-en mixing, all-day audio with long silences.
- The code-switching tests are short, fairly clean utterances (ASCEND, CS-Dialogue, TALCS). Models released after 2025 may have seen CS-Dialogue in training [ML].
- Overlapping speech: none of these single-channel models separates talkers. Expect errors there whatever the model.
- Absolute level: on hard far-field multi-speaker audio, expect roughly 15–35 % CER from any of these models. The "ground truth" archive will not be close to perfect on such audio.
- **Our own data has no reference transcripts yet.** All the gaps above (4–30 % relative) are smaller than the spread between test sets. So none of them can be trusted to hold on our audio until we score candidates on a hand-corrected sample of our own recordings.

---

## 4. CPU options for this PC

Estimated RTFs scale same-runtime speed ratios to SenseVoice from other machines onto this PC's measured 0.084. Nothing besides SenseVoice and Whisper has been timed on an x86 2-core machine.

| Model | Runtime | Quantisation | Download size | Licence | RTF on this PC | Accuracy vs SenseVoice-Small |
|---|---|---|---|---|---|---|
| SenseVoice-Small (baseline, installed) | sherpa-onnx (2.0.4 in the uv cache) | int8 | already present (≈ 229 MiB) | FunASR Model Licence v1.1: free use with attribution and keeping the model name. It never says "commercial", and the licence ends on "denigration" of FunASR. Code MIT | **0.084 measured** | – |
| **X-ASR-zh-en offline** (Zipformer transducer, 0.16B, with punctuation) | sherpa-onnx (offline transducer) | int8 encoder/joiner, fp32 decoder | 136 MB archive (177 MB unpacked) | Apache-2.0 (repo; HF card tag) | **est. ≈ 0.05** greedy; beam search with hotwords is slower (unmeasured) | Better on short code-switching ([ML]: −16 % ASCEND, −28 % CS-Dialogue). Own README: WS net 5.83 vs SenseVoice 5.73, meeting 7.06 vs 6.47 (worse). Streaming variants are worse in [V]. One author, no tech report, training data not named |
| Paraformer-zh (large) | sherpa-onnx | int8 | 997 MB archive (2024-03-09; holds fp32 + int8, model.int8 ≈ 217 MiB) | Apache-2.0 per HF card (ModelScope copy not checked) | est. ≈ 0.06 | Much better on AliMeeting far-field (25.64 vs 37.01, Paraformer-Large in [M]; not checked that this export is the same checkpoint). Much worse on English words (WER 32.02 vs 15.57) |
| Qwen3-ASR-0.6B, official sherpa package | sherpa-onnx | int8 (method undocumented, probably dynamic) | 879 MB (878,702,423 bytes) | Apache-2.0 | est. 0.3–0.55, central ≈ 0.4 (§8.2; same-machine x86 ratios to SenseVoice 3.9–6.9×) | **Worse** on mixed speech in [ML] (CS-Dialogue 11.8 vs 8.2), with 4 runaway outputs. **Tie** on far-field meetings (§8.1). Not recommended |
| **Qwen3-ASR-0.6B GGUF** | llama.cpp mtmd (recent build, b9169 or later); or the app's own qwen3-asr.cpp built for x86; or transcribe.cpp | Q8_0 | 805 MB + 214 MB mmproj (ggml-org) | Apache-2.0 | est. 0.35–0.6 (§8.2). No x86 2-core timing exists. On a Zen 5 at 2 threads, transcribe.cpp Q8_0 was 1.3–1.65× slower than the sherpa int8 package [PP] | Slightly better: Open VN conversation −8 %, code-switching −4 %, macro −9 %; FLEURS-zh 7.57 vs 10.12 [TC]. Accepts text context and hotwords. Q8_0 is lossless |
| Qwen3-ASR-0.6B GGUF | transcribe.cpp | Q4_K_M | 590 MB | Apache-2.0 | about 10 % faster than Q8_0 | Small loss on English (WER 2.11 → 2.26); Chinese loss unclear (one MLX test: 7.71 → 8.41) |
| Qwen3-ASR-1.7B GGUF | llama.cpp mtmd / transcribe.cpp | Q8_0 | 2.17 GB + 356 MB mmproj | Apache-2.0 | est. 0.7–1.3 (§8.2) | About −15 % conversation, −20 % code-switching, −19 % macro [V]; −34 % on AISHELL-5 far-field [SJ]. Re-pass only |
| Qwen3-ASR-1.7B ONNX (mccma) | sherpa-onnx | int8 encoder + weight-only q8 decoder | ≈ 2.3 GB (314 MB + 48 MB + 1.94 GB) | Apache-2.0; one community uploader | est. 0.8–1.3 (§8.2) | speechio02 CER 3.64 vs fp32 3.51 (the uploader's own test) |
| **FireRedASR2-AED** | sherpa-onnx | int8 (ONNX Runtime dynamic, per [ML]) | 839 MB archive (encoder 779 MB + decoder 398 MB) | Apache-2.0 | **est. 0.6–0.9** | Best: −31 % Open VN macro (8.00), −32 % conversation (11.11), −26 % code-switching (6.93); [ML] ASCEND 11.8, CS-Dialogue 5.6. Input ≤ 60 s per segment. Gives character timestamps and confidence |
| Fun-ASR-Nano-2512 | sherpa-onnx (1.13.8 or later, which fixed hallucination on silence) | int8 | ≈ 963 MiB | Apache-2.0 (not re-checked) | est. 0.3–0.5 | Small gain on code-switching ([ML] 13.2 / 6.7; [V] 8.47). On the vendor's own long-form test it was worse (8.06 vs 7.81). Prompt hotwords. LLM-decoder runaway risk |
| faster-whisper small / large-v3-turbo | CTranslate2 | – | – | MIT | **1.76 / 7.3 measured** | Worse on Mandarin. Ruled out |

Ruled out on the evidence:
- FireRedASR2-CTC: ASCEND MER 19.1.
- Zipformer CTC zh 2025-07-03: Chinese only.
- Belle-whisper-turbo-zh: worse than SenseVoice on every set listed.
- Dolphin small: ASCEND MER 42.5, no English.
- Moonshine tiny zh, Parakeet: far worse, or no Chinese.
- vLLM on CPU: it needs AVX-512 for full features.
- Qwen2.5-Omni: slower and not more accurate.

GPU only (later, briefly): Qwen3-ASR-1.7B through vLLM (vendor GPU RTF 0.015) or FireRedASR2-LLM (8B+, vendor average CER 2.89) become cheap on the future office or Windows GPU boxes. Qwen3-Omni-30B-A3B needs about 18–20 GB in Q4 weights alone.

**Fitting the budget:** 8 h of speech in a 10 h window, with other work running, allows about RTF 0.3–0.5 for one model on everything.
- SenseVoice (0.084) plus X-ASR (≈ 0.05) on everything fits.
- Add FireRedASR2-AED on about 15 % of speech flagged as uncertain: 0.084 + 0.05 + 0.15 × 0.9 ≈ **0.27 total (est.)**.
- Qwen3-ASR-0.6B on everything fits only if it measures at the low end of its range (≈ 0.3). The published accuracy gain would not justify it anyway (§8.3).

---

## 5. Language-model options

| Option | Works with | Evidence of gain | Risks |
|---|---|---|---|
| **Hotwords in the decoder** (Aho-Corasick boosting, `modified_beam_search`) | Transducers only in sherpa-onnx (X-ASR). Not SenseVoice, Paraformer or Whisper there | The docs show before/after examples only (e.g. 周望军 → 周望君). **No measured CER or recall gain published** | Over-boosting inserts hotwords where they were not said. Beam search costs speed (unmeasured) |
| **Prompt / context biasing** | Qwen3-ASR (`--qwen3-asr-hotwords`, `prompt="Vocabulary: …"`), Fun-ASR-Nano `hotwords=[...]` | HearInContext (synthetic homophones): 0.6B CER 7.88 → 3.54 with explicit context [H]. Qwen's report has no context-biasing evaluation. The sherpa doc example changed the output but did not match the reference; antirez's port calls the effect "very soft" | The synthetic test overstates the effect on real audio. Wrong context can bias wrongly |
| **N-gram LM shallow fusion / HLG decoding** | Transducers with beam search; icefall CTC with HLG | **No published Chinese far-field gain found.** The usual effect is small, larger for rare words and names | Needs an in-domain text corpus. Exact sherpa-onnx CLI flags not confirmed |
| **Two-system disagreement as a confidence flag** | Any two fast models (SenseVoice + X-ASR, or + Paraformer) | Not measured as such. Classic Mandarin ROVER gave about 10 % relative gain with 3+ systems (2006). Modern similar systems give almost nothing (LibriSpeech 1.52 vs 1.51) | ROVER voting needs at least 3 systems. With 2, use disagreement only to choose spans for a re-pass |
| **Re-pass flagged spans with a stronger audio model** (FireRedASR2-AED, or Qwen3-ASR with a vocabulary prompt) | Any | Indirect: the stronger models are 15–30 % better on independent sets | CPU time. FireRed input ≤ 60 s per segment |
| **Text-only LLM post-correction** | Any ASR text | ASR-EC (2023-era 6–7B Chinese LLMs): zero-shot made CER **worse**: 8.11 → 20.7–30.4 and 12.42 → 24.1–33.1. LoRA: 7.88–8.57 on the 8.11 set but **worse** on the 12.42 set (12.36–14.59). RLLM-CF with GPT-4o (3-stage detect → correct → verify): 9–21 % relative gain on AISHELL/LibriSpeech. Adding pinyin (PY-GEC): a further 8.3 % relative | Broke **13–32 %** of correct transcripts (Gemini 2.5 Flash, text-only) [EC2]. "LLMs tend to correct every sentence" [EC]. A naive prompt once took AISHELL-1 CER from 5.06 % to 53.10 % (RLLM-CF; from search snippets, figures vary between paper versions) |
| **LLM correction with audio** (multimodal) | Audio-LLM | ASR-EC: 8.11 → 5.12 and 12.42 → 5.96. Damage to correct transcripts fell to 1–3 % [EC2] | Needs a large audio LLM, so it is GPU-only. Not feasible on this PC |

What this means for the archive:
1. Keep the ASR text as the ground-truth layer. Store any LLM edit as a separate, marked layer with the original kept.
2. Feed each person's vocabulary (contact names, places, English terms they use) to a model that can use it: X-ASR hotwords, or a Qwen3-ASR prompt. SenseVoice cannot use it.
3. Use an LLM to change words only on flagged spans, given the alternatives (two systems' outputs), pinyin and context, and ask it to choose rather than rewrite. LLMs are safer for punctuation, paragraphing and summaries.
4. This PC cannot run a useful LLM alongside all-day ASR. Any LLM step would run on the office server or a future GPU box. Sending transcript text there is a privacy decision for the owner.

---

## 6. Recommendation: what to measure next

**Update 2026-12-12 (§9):** steps 1 and 2 below are done for speed. FireRed re-passes about 40 % of speech within budget, and X-ASR passes the RTF ≤ 0.1 rule in greedy and beam mode. The first three downloads in the table at the end of this section were made with jet's approval. Step 3 (our own reference set) is still open.

**Already decided by the published data (§8.3); nothing to measure for these:**
- Keep SenseVoice-Small for all audio.
- Do not plan Qwen3-ASR-0.6B as a replacement. On far-field meetings its int8 package ties SenseVoice; at full precision the published gain on conversation is at most 8 %, for 3.5–7× the CPU time.
- Do not use dynamic (W8A8) int8 exports of Qwen3-ASR. Use Q8_0 GGUF or weight-only 8-bit.
- Re-pass flagged spans with FireRedASR2-AED first. Qwen3-ASR-1.7B is the alternative where a vocabulary prompt matters (names, English terms).
- Segment with VAD to 30 s or less (FireRed: at most 60 s). Use 2 threads.

**Step 1: time the re-pass model on this PC (the smallest local run; details in §8.3).** Download the FireRedASR2-AED int8 package (839 MB), time it on public sample audio at 2 threads, and record RTF and peak memory. The result sets how much speech can be re-passed: share ≤ 0.37 / RTF (budget 0.5 minus SenseVoice 0.084 and X-ASR ≈ 0.05). Qwen3-ASR-1.7B (≈ 2.3 GB, weight-only q8, same sherpa-onnx) can be timed in the same session if the vocabulary prompt is wanted.

**Step 2: X-ASR offline (cheapest likely win).** Time it in the same session (136 MB). Run greedy first, then `modified_beam_search` with a vocabulary list. Adopt it as a second all-day model if its RTF is ≤ 0.1. Use its disagreement with SenseVoice as the uncertainty flag. Its accuracy on far-field audio is unpublished (its own README is slightly worse than SenseVoice on WenetSpeech).

**Step 3: own reference set (no longer needed to choose models).** 30–60 min of real phone recordings, hand-corrected, with mixed zh-en, far-field, TV on and some overlap, and the consent of the people recorded. It is the only way to know how accurate the archive is on our audio, and to tune which spans get flagged. Score MER, English-word and name recall, and repair and damage counts per model, not only the total.

**Optional:**
- Paraformer-zh int8, as a far-field second opinion for Chinese-only stretches. It beats SenseVoice on Chinese far-field in every source found (§8.1), but loses English words.
- Qwen3-ASR-0.6B timing, only if 0.6B is reconsidered. It needs no download if the app's vendored `qwen3-asr.cpp` builds for x86 (`-march=native`) and the 1.35 GB model file already on the dev machine or phone is suitable. That file is larger than a plain Q8_0 0.6B (0.85–1.02 GB); its origin and licence are in `ModelManager.kt` / `ModelDownloader.kt`.
- The official sherpa Qwen 0.6B int8 package is no longer worth testing: three published far-field tests and one code-switching test already cover it.

**Downloads that would be needed (none done; each needs the owner's permission):**

| Priority | Repo / URL | Files | Size |
|---|---|---|---|
| 1 (the minimal run) | k2-fsa release `asr-models`: https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-fire-red-asr2-zh_en-int8-2026-02-26.tar.bz2 | encoder.int8.onnx 779 MB, decoder.int8.onnx 398 MB, tokens.txt 77 kB | archive 838,589,068 bytes (≈ 839 MB) |
| 1, same session | k2-fsa release `asr-models`: https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03.tar.bz2 (same files on HF `csukuangfj2/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03`) | encoder-epoch-99-avg-1.int8.onnx 162 MB, decoder-epoch-99-avg-1.onnx 11.3 MB, joiner-epoch-99-avg-1.int8.onnx 2.58 MB, tokens.txt 58.8 kB, bpe.model 119 kB | archive 136,396,739 bytes (≈ 136 MB) |
| 2 (if the vocabulary prompt is wanted) | HF `mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10` | int8 encoder + weight-only q8 decoder (three main files) | ≈ 2.3 GB (314 MB + 48 MB + 1.94 GB, from the HF file tree; not HEAD-checked) |
| optional | k2-fsa release `asr-models`: …/sherpa-onnx-paraformer-zh-2024-03-09.tar.bz2 (the package Miri-Labs tested) | model.int8.onnx (≈ 217 MiB), model.onnx, tokens.txt | archive 996,591,364 bytes (≈ 997 MB) |
| optional | HF `ggml-org/Qwen3-ASR-1.7B-GGUF` (instead of priority 2; needs a llama.cpp build ≥ b9169, and the 2026-11-22 padding fix) | Qwen3-ASR-1.7B-Q8_0.gguf; mmproj-Qwen3-ASR-1.7B-Q8_0.gguf | 2.17 GB + 356 MB |
| optional | HF `ggml-org/Qwen3-ASR-0.6B-GGUF` (only if 0.6B is reconsidered and the phone file is unsuitable) | Qwen3-ASR-0.6B-Q8_0.gguf; mmproj-Qwen3-ASR-0.6B-Q8_0.gguf | 804,749,536 + 214,392,544 bytes (≈ 1.02 GB) |

Notes on the downloads:
- Prefer the k2-fsa X-ASR package over the author's own HF repo `GilgameshWind/X-ASR-zh-en`. That repo is 5.8 GB, mostly streaming models, and Hugging Face flags "1 file scanned as unsafe" in it without naming the file.
- Archive sizes come from HEAD requests made today. Unpacked file sizes are from the sherpa-onnx docs and Hugging Face file trees.
- The installed sherpa-onnx 2.0.4 should load all of the sherpa packages. That was not tested; the 1.7B ONNX uploader tested with 2.0.1 and 2.0.4.
- sherpa-onnx 2.0.4 (installed here, released 2026-12-09) contains the fix for Qwen3-ASR decoding past `<|endoftext|>` (issue #4294, PR #4295). Every published Qwen int8 score in §8.1 used an older version.

---

## 7. Sources

Tags used above in brackets.

- [S] FunAudioLLM / SenseVoice paper, arXiv 2407.04051v3, Table 6 (vendor): https://arxiv.org/html/2407.04051 ; https://github.com/FunAudioLLM/SenseVoice ; licence https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE
- [Q] Qwen3-ASR model cards and technical report (vendor): https://huggingface.co/Qwen/Qwen3-ASR-0.6B ; https://huggingface.co/Qwen/Qwen3-ASR-1.7B ; https://arxiv.org/html/2601.21337 ; https://github.com/QwenLM/Qwen3-ASR
- [V] VoxNexus-ASR-v1 report, "Open VN" benchmark, Tables 7, 9, 16, 20 (independent of Alibaba, competitor-run): https://arxiv.org/html/2612.14803v1 ; https://github.com/VoxNexusAI/voxnexus-asr-bench
- [ML] Miri-Labs zh-en code-switching report, 2026-10-30 (independent): https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md
- [M] MOSS-Audio technical report, arXiv 2606.01802v3, Table 5 (independent for SenseVoice/Paraformer/Fun-ASR): https://arxiv.org/html/2606.01802v3
- [CS] CS-Dialogue paper, arXiv 2502.18913v3 (independent): https://arxiv.org/html/2502.18913
- [H] HearInContext, arXiv 2609.18680v2 (independent, synthetic): https://arxiv.org/html/2609.18680v2
- [TC] transcribe.cpp model docs, 2026-09-14 (independent port author): https://github.com/handy-computer/transcribe.cpp/tree/main/docs/models
- [R2] FireRedASR2S technical report, arXiv 2603.10420v1 (vendor): https://arxiv.org/html/2603.10420v1 ; https://github.com/FireRedTeam/FireRedASR2S
- [FB] FunASR long-form benchmark page (vendor): https://modelscope.github.io/FunASR/benchmark.html
- [O] Open ASR Leaderboard paper v4 (independent, English): https://arxiv.org/html/2510.06961v4 ; snapshot https://benchmarklist.com/benchmarks/open_asr_leaderboard/
- [MC] mccma 1.7B ONNX quantisation test: https://huggingface.co/mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10
- X-ASR: https://github.com/Gilgamesh-J/X-ASR ; https://huggingface.co/GilgameshWind/X-ASR-zh-en ; https://huggingface.co/csukuangfj2/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03
- sherpa-onnx docs: https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/pretrained.html ; https://k2-fsa.github.io/sherpa/onnx/qwen3-asr/export.html ; https://csukuangfj.github.io/sherpa/onnx/FireRedAsr/pretrained.html ; https://k2-fsa.github.io/sherpa/onnx/hotwords/index.html ; https://github.com/k2-fsa/sherpa-onnx/releases
- GGUF files: https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF ; https://huggingface.co/ggml-org/Qwen3-ASR-1.7B-GGUF ; https://huggingface.co/handy-computer/Qwen3-ASR-0.6B-gguf ; llama.cpp PR https://github.com/ggml-org/llama.cpp/pull/19441
- Other CPU timings: https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU ; https://github.com/HaujetZhao/Qwen3-ASR-GGUF ; https://github.com/antirez/qwen-asr ; https://audionote.app/en/blog/asr-model-accuracy-comparison-2026/
- vLLM CPU requirements: https://docs.vllm.ai/en/latest/getting_started/installation/cpu.html
- Larger Qwen models: https://arxiv.org/abs/2609.07549 ; https://arxiv.org/abs/2610.28711 ; https://huggingface.co/Qwen/Qwen3-Omni-30B-A3B-Instruct
- Fun-ASR-Nano: https://huggingface.co/FunAudioLLM/Fun-ASR-Nano-2512 ; https://arxiv.org/pdf/2509.12508
- Paraformer licence: https://huggingface.co/funasr/paraformer-zh
- [EC] ASR-EC, EMNLP 2025 industry, Table 4: https://aclanthology.org/2025.emnlp-industry.110.pdf
- [EC2] Text-only LLM correctors break correct transcripts: https://arxiv.org/abs/2610.30385
- RLLM-CF: https://arxiv.org/abs/2505.24347 ; PY-GEC: https://arxiv.org/abs/2409.13262
- ROVER: https://www.microsoft.com/en-us/research/?p=152213 ; https://arxiv.org/pdf/2609.23525

Added with section 8 (gap search, 2026-12-12):

- [CH] chumi app evaluations (independent app developer), AliMeeting far-field and AMI: https://github.com/FakeEnd/chumi/pull/33 ; https://github.com/FakeEnd/chumi/pull/34 ; https://github.com/FakeEnd/chumi/pull/35 ; https://github.com/FakeEnd/chumi/pull/36 ; https://github.com/FakeEnd/chumi/blob/main/docs/transcription.md
- [BC] boardcast (now alcyo) ASR evaluations, AISHELL-4 scenario meetings and ASCEND probes (independent): https://github.com/HsiangNianian/alcyo/tree/main/eval/asr (files `long-meetings-2026-11-02.md`, `sweep-2026-11-02.md`); issue https://github.com/HsiangNianian/boardcast/issues/304
- [SJ] arXiv 2605.30899, Table 3 (SJTU X-LANCE, AISpeech and others; independent of Alibaba): https://arxiv.org/html/2605.30899
- [A5] AISHELL-5 paper, Table 3 (dataset authors): https://arxiv.org/html/2505.23036v1
- [SQ] SQuTR, Table 6 (synthetic noisy speech; independent): https://arxiv.org/html/2602.12783
- [XM] Xiaomi-CocktailASR-1 (competitor-run): https://arxiv.org/pdf/2609.11274
- [HY] Hy ASR 3.0 (Tencent; competitor-run): https://arxiv.org/pdf/2611.14908
- [NIM4] NIM4-ASR (NIO; competitor-run): https://arxiv.org/html/2604.18105
- [KN] Kanal progress log: https://github.com/TONiiV/Kanal/blob/main/docs/PROGRESS.md ; https://github.com/TONiiV/Kanal/pull/290
- [PP] PuriPuly-heart issue #189 (sherpa int8 vs transcribe.cpp on one machine): https://github.com/kapitalismho/PuriPuly-heart/issues/189
- [WY] wyoming-faster-whisper int4 ONNX timings: https://github.com/OHF-Voice/wyoming-faster-whisper (releases v3.6.0, v3.10.0, v3.12.0; PR #156)
- [LD] llamadart issue #599 (Broadwell Xeon, llama.cpp Q8_0): https://github.com/leehack/llamadart/issues/599
- [53] Core Ultra 5 225H ONNX/OpenVINO write-up (repost of WeChat account 「AI云枢」): https://www.53ai.com/news/OpenSourceLLM/2026112993786.html
- [DA] Daumee N100 card: https://huggingface.co/Daumee/Qwen3-ASR-0.6B-ONNX-CPU
- sherpa-onnx issues: https://github.com/k2-fsa/sherpa-onnx/issues/3569 (EPYC, 2 threads; numbers in screenshots) ; /4294 and PR /4295 (end-of-text fix, in v2.0.4) ; /4034 (`max_total_len`) ; /3509 (text on empty audio) ; SenseVoice speeds on A76: https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html ; i5-3570: https://github.com/BrettKinny/dotty-stackchan/issues/135
- Qwen3-ASR issues: https://github.com/QwenLM/Qwen3-ASR/issues/129 ; /188 ; /211 ; /213 ; /37 ; /140
- llama.cpp issues: https://github.com/ggml-org/llama.cpp/issues/32689 ; /33075 ; /34274 ; /22357 ; /21847
- Quantisation evidence: https://github.com/antirez/qwen-asr ; https://huggingface.co/cstr/qwen3-asr-1.7b-GGUF ; https://github.com/HaujetZhao/Qwen3-ASR-GGUF
- Open VN per-dataset check: https://github.com/VoxNexusAI/voxnexus-asr-bench/blob/main/docs/results.md
- SpeechIO leaderboard (no Qwen3-ASR or SenseVoice rows): https://github.com/SpeechColab/Leaderboard
- CPU facts: https://www.intel.com/content/www/us/en/products/sku/88192/intel-core-i76600u-processor-4m-cache-up-to-3-40-ghz/specifications.html ; https://www.intel.com/content/www/us/en/products/sku/231803/intel-processor-n100-6m-cache-up-to-3-40-ghz/specifications.html ; https://www.raspberrypi.com/news/benchmarking-raspberry-pi-5/
- Not used: CSDN, 腾讯云 and aggregator articles with far-field or speed claims but no test set, setup or SenseVoice control (e.g. https://tencentcloud.csdn.net/69eacbf154b52172bc6f43bf.html).

---

## 8. Gap search (2026-12-12): far-field accuracy and small-CPU speed

jet asked to settle accuracy from online sources if possible, and to run locally only what cannot be found. Two gaps were left: (1) Qwen3-ASR vs SenseVoice on far-field, meeting and noisy audio; (2) Qwen3-ASR speed on a small x86 CPU like this one. Searched in English and Chinese (GitHub issues and PRs of QwenLM, llama.cpp, sherpa-onnx, antirez, transcribe.cpp, FunASR; arXiv; Hugging Face; 知乎, CSDN, 掘金, ModelScope, B站). Public pages only; nothing downloaded or run. Values are the corrected ones from `gap_verification.md`. Sources are in section 7.

### 8.1 Far-field and meeting accuracy

"Comparable: yes" means all numbers in that row come from one source, scored the same way, so they can be compared with each other. They still cannot be compared with other rows: the same set name gives very different levels in different sources (SenseVoice on AliMeeting far-field: 17.5, 24.1 and 37.01).

| Set | Metric | SenseVoice-Small | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B | Others, same source | Precision / runtime / hardware / threads | Source | Vendor / independent | Comparable |
|---|---|---|---|---|---|---|---|---|---|
| AliMeeting far-field, 291 utterances (≈ 30 min, 40 % under 3 s; split and selection not stated) | CER | 17.5 (17.69 in the app's product path) | 17.4 (17.43 product path) | – | Paraformer-zh 14.4; FireRedASR-AED-L (v1) 9.5; Whisper-large-v3-turbo 31.8 | Both int8; Qwen = official sherpa package `sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25`; sherpa-onnx-node 2.0.1; Apple M5 CPU, 4 threads | [CH] PRs #33–35 | Independent (app developer) | **Yes** |
| AliMeeting far-field, 100 utterances, each recognised alone | CER | 24.1 | 24.7 (CPU); 23.8 (RTX 3060) | – | Whisper-turbo (CUDA) 41.1 | Both int8, official Qwen package; i9-12900H, 4 threads | [CH] PR #36 | Independent | **Yes** |
| AMI (English meetings), 446 utterances | WER | 18.04 | 19.83 | – | Whisper-turbo 22.8 | Same setup as the 291-utterance row | [CH] | Independent | **Yes** |
| AISHELL-4 scenario meetings, 3 × ≈ 10 min, 6,710 characters; overlapping turns joined by start time ("diagnostic only") | CER | 13.95 (16.65 / 16.05 / 9.02 per meeting) | 14.32 (17.52 / 17.97 / 7.35) | – | Paraformer zh-en 13.55 (18 decoder exceptions); Whisper-small 42.46 | INT8, sherpa-onnx 2.0.1, CPU, 2 threads, Silero VAD on. Qwen file 941 MiB, probably the official package (its `models.json` is gone) | [BC] | Independent | **Yes** |
| AISHELL-5 "Noise/Reverb" (in-car far-field) | CER | **38.63** | – | **25.46** | – | Precision and hardware not stated; not stated whether the authors re-ran the models | [SJ] Table 3 | Independent of Alibaba (SJTU X-LANCE, AISpeech and others) | **Yes** |
| CS-Dialogue (same paper) | MER | 7.52 | – | 7.00 | – | as above | [SJ] | Independent | **Yes** |
| Chinese spoken queries, CosyVoice-3 TTS speech + DEMAND / NOISEX babble; clean / 20 / 10 / 0 dB SNR | CER | 5.32 / 6.22 / 6.44 / **11.99** | – | 3.07 / 3.19 / 3.40 / **5.43** | – | FP16, greedy, A100 | [SQ] Table 6 | Independent. Synthetic speech and noise; no TV, music or far-field | **Yes** |
| AISHELL-5 Eval1 (far-field, no front-end) | CER | 24.63 | – | – | Paraformer 20.16 (fine-tuned 16.65); Whisper-small 50.69; Qwen2-Audio-7B 29.92 | Not stated | [A5] Table 3 | Independent (dataset authors) | Yes among these, but no Qwen3-ASR |
| AliMeeting near-field | CER | – | – | 6.39 | StepAudio2 6.82 | Not stated | [XM] Table 3 | Competitor (Xiaomi) | No SenseVoice |
| AliMeeting near / far (split not stated) | CER | – | – | – | Qwen3-ASR-**Flash** (API, not the open models) 7.13 / 23.14; FunASR-Flash 5.94 / 22.02; Hy ASR 3.0 5.47 / 21.52 | Cloud APIs | [HY] Table 1 | Competitor (Tencent) | Not for open models |
| AISHELL-4 test, 26 single-speaker clips | CER | – | 55.5 | 85.2 (broken community int8 export) | Nemotron 33.2 | int8, sherpa-onnx 1.13.8; Ryzen 9 PRO 8945HS, 4 threads | [KN] | Independent | Tiny sample; outlier |
| WenetSpeech test_meeting | CER | – | – | 4.00 (vendor's own: 5.88) | Fun-ASR-Nano 4.68; FireRedASR2S-LLM 3.36 | Not stated; WeTextProcessing normalisation | [NIM4] Table 2 | Competitor (NIO) | No SenseVoice. Shows how much normalisation moves a number |
| MagicData-RAMC | – | not found | not found | not found | – | – | – | – | Nothing published per model |

What the rows show:
- **Qwen3-ASR-0.6B (official int8 package) ties SenseVoice on far-field meetings** in all three same-source tests: −1.5 % to +2.7 % relative. On English meetings it is 10 % worse (AMI).
- **Qwen3-ASR-1.7B removes about a third of SenseVoice's errors on in-car far-field audio** (AISHELL-5, one source), and more than half at 0 dB synthetic noise. Its precision in [SJ] is not stated; 8-bit weight-only builds lost little on clean Chinese (mccma speechio02 3.64 vs fp32 3.51; the 225H write-up [53]: weight-only int8 CER 9.37 vs W8A8 12.90 on its own 30 clips).
- **Paraformer beats SenseVoice on Chinese far-field in every source:** 25.64 vs 37.01 [M], 14.4 vs 17.5 [CH], 20.16 vs 24.63 [A5], 13.55 vs 13.95 [BC] (with 18 decoder exceptions).
- **FireRedASR-AED (v1) was best by far** in the one far-field test that had it (9.5 vs 17.5). No far-field number exists for FireRedASR2-AED or X-ASR.
- **Open VN cannot fill the gaps.** Its paper gives baselines only as group averages; the one per-dataset table covers only VoxNexus's own model. Its repo has no Qwen3-ASR, FireRedASR2 or Fun-ASR-Nano recipe. The SpeechIO leaderboard has no Qwen3-ASR or SenseVoice row.
- **All four published Qwen int8 scores** (chumi, boardcast, Miri-Labs, Kanal) used sherpa-onnx 2.0.1 or 1.13.8, before the end-of-text fix in 2.0.4. Some junk text after the end may have been counted against Qwen. How much is not known.

Hallucination and runaway (all independent issue reports):
- Long chunks are the main risk. QwenLM #213 (transformers backend on CPU, 180 s meeting chunks): runaway in 37.5 % of chunks as shipped, 14.3 % with the open fix PR #103, 10.2 % on vLLM.
- With Silero VAD on, all 19 configurations in [BC] gave no text on silence, for both SenseVoice and Qwen 0.6B int8.
- Other reports: text on empty audio ("嗯，嗯。", sherpa #3509); output cut at `max_total_len` 512 on 30 s clips (sherpa #4034); llama-server echoes a `prompt` placed in the user turn (llama.cpp #33075, open).
- **Not found anywhere:** a rate for TV, music or hours of quiet room audio, for any of these models.

### 8.2 Speed on small CPUs

No one has published a Qwen3-ASR timing on a 2-core x86 CPU (searched: N100/N150/N305, Core i5/i7 U-series, Ryzen 3/5 mobile, in English and Chinese). All measured points below are independent; none is a controlled benchmark.

| Hardware | Threads | Model / runtime / precision | Audio | RTF | Same machine, SenseVoice | Source |
|---|---|---|---|---|---|---|
| i9-12900H laptop | 4 on performance cores / 4 unpinned / 8 | 0.6B official sherpa int8, sherpa-onnx-node 2.0.1 | 100 AliMeeting far-field utterances (and meeting utterances in PR #35) | **0.35** / 0.62 (0.90 in PR #35) / 1.14 | SenseVoice int8 0.09, so Qwen costs **3.9×** (pinned) to **6.9×** (unpinned) | [CH] PRs #35, #36 |
| AMD EPYC 7642 (Zen 2, AVX2, no VNNI) | **2** | 0.6B official sherpa int8, sherpa-onnx 1.13.0 Python, greedy | de.wav, 6.72 s, German | **0.44** (the sherpa author's Mac: 0.111) | – | sherpa #3569 (screenshots; no reply, one point) |
| Intel N100 (Docker) | 2 | 0.6B, Python ONNX port: FP32 encoder + dynamic int8 decoder | 600 s, content not stated, ~30 s chunks | 0.71; peak 5.7 GB. One pass on 10 min: > 15 GB, out of memory | – | [DA] |
| Broadwell Xeon 2.2 GHz, 4-core / 8-vCPU VM | not stated | 0.6B Q8_0 + Q8_0 mmproj, llama.cpp | jfk.wav, 11 s, English | 0.28–0.31 | – | [LD] |
| Ryzen 7 9800X3D (Zen 5, AVX-512 VNNI) | 2 / 4 | 0.6B: official sherpa int8 vs transcribe.cpp Q8_0 | 18 LibriSpeech clips | 2 threads: ≈ 0.12 vs 0.15–0.18; 4 threads: parity. 2 → 4 threads only ≈ 10 % faster | – | [PP] |
| Raspberry Pi 5 (4 × A76) | 4 | 0.6B ONNX int4 "merged" + GQA, onnxruntime 1.32 | 19.5 s, English | 0.21; peak 1.58 GB | – | [WY] v3.12.0 |
| Ryzen 7 5700X | 4 pinned | int4 merged + GQA: 0.6B / 1.7B | 19.5 s, English | 0.090 / 0.207; peak 1.69 / 2.84 GB | – | [WY] PR #156 |
| Ryzen 7 PRO 4750U | not stated | transcribe.cpp Q8_0: 0.6B / 1.7B | jfk 11 s / 35.3 s | 0.17–0.21 / 0.37–0.44 | SenseVoice Q8_0 0.048–0.053 (ratio 3.5–4×) | [TC] |
| Core Ultra 5 225H (8-core quota, 4 threads, throttled) | 4 | 0.6B: onnxruntime int8 (W8A8) → OpenVINO weight-only int8 with other fixes, batch 4 | 300 s, own zh/ja/en/ko set | 0.26 → 0.087 (batched throughput). 8 threads: +24 % time | – | [53] |
| GitHub `ubuntu-24.04` runners, separate runner per model | 2 | SenseVoice int8 vs Qwen 0.6B int8, pipeline RTF incl. VAD | English earnings call | 0.054 vs 0.183 (ratio 3.4, weak: different runners) | see left | [BC] |

Estimate for this PC (i7-6600U, 2 threads, segments ≤ 30 s), from `gap_verification.md` C3:

| Model and route | Est. RTF | Basis |
|---|---|---|
| 0.6B, official sherpa int8 | **0.3–0.55, central ≈ 0.4** | x86 same-machine ratios 3.4–6.9 × this PC's SenseVoice 0.074–0.084; EPYC 2 threads 0.44; Zen 5 scaled down |
| 0.6B, ggml Q8_0 (llama.cpp, transcribe.cpp, vendored port) | **0.35–0.6** | Broadwell and 4750U points with unknown threads; Zen 5: 1.3–1.65× slower than sherpa at 2 threads |
| 0.6B, ONNX int4 merged | **0.27–0.36, central ≈ 0.31** | Pi 5 and 5700X points. Chinese accuracy at int4 unchecked; one author's int4 weights broke Chinese (CER 75 %) [53] |
| 0.6B, OpenVINO weight-only int8 | unverifiable (0.2–0.35) | One unpublished pipeline, batched |
| 1.7B, ggml Q8_0 or sherpa weight-only q8 (mccma) | **0.7–1.3** | 1.7B costs 1.8–2.3× 0.6B in three sources |
| 1.7B, ONNX int4 merged | **0.5–0.8** | 5700X 0.207 × 3.0–3.5 |

- **Ratios that hold across sources:** 0.6B costs 3.5–7× SenseVoice on x86 (up to 12× on Apple M5 with the sherpa package). 1.7B costs 1.8–2.3× 0.6B.
- **Threads:** use 2. Hyperthreads were neutral or slower in every source; 4 threads ≈ 2 threads × 0.9–1.15.
- **Sustained load:** a 15 W laptop may throttle; a lower power limit cost +33 % in [53]. Allow up to +30 % for all-day runs.
- **Memory** with segments ≤ 30 s: 0.6B 1.6–3.2 GB, 1.7B 2.8–4.1 GB measured. All fit in 19 GB beside SenseVoice. One pass over long audio does not fit (> 15 GB for 10 min in [DA]); always segment.
- **Confidence: about ±40 %.** The order is solid; the absolute level rests on other machines. No source says whether onnxruntime int8 still beats ggml Q8_0 on a CPU without VNNI, like this one.

### 8.3 Verdict

**Settled from published sources (no local run needed):**
1. **The official sherpa int8 Qwen3-ASR-0.6B is no better than SenseVoice.** Three independent same-source far-field tests tie; on mixed zh-en it was worse [ML]. It costs 3.9–6.9× SenseVoice on the same x86 machine.
2. **Qwen3-ASR-0.6B at any precision is at best a small gain on conversation:** from 8 % fewer to 3 % more errors than SenseVoice in every conversation and far-field source (10 % more on English meetings). Its exact Q8_0 far-field number is not published, but even the best published gain does not justify 3.5–7× the CPU time. Replacing SenseVoice with it is ruled out.
3. **Qwen3-ASR-1.7B is clearly better on hard audio** (−34 % AISHELL-5, −55 % at 0 dB synthetic noise, −15 % Open VN conversation), and too slow for all audio here (0.7–1.3). Re-pass only.
4. **FireRedASR2-AED stays the first re-pass choice.** It leads 1.7B on Open VN's conversation group (11.11 vs 13.85) and code-switching group (6.93 vs 7.51), and its v1 led everything on AliMeeting far-field. 1.7B is the alternative where a vocabulary prompt matters. No source compares them on far-field directly.
5. **The re-pass fits the budget on every route**, even at the slow end: 15 % of speech × 1.3 ≈ 0.2, on top of SenseVoice 0.084 and X-ASR ≈ 0.05.
6. **Precision:** avoid dynamic W8A8 int8 exports of Qwen; use Q8_0 GGUF or weight-only 8-bit. **Runtime:** VAD segments ≤ 30 s, 2 threads, sherpa-onnx 2.0.4 or later.

**Cannot be settled online:**
1. Qwen3-ASR-0.6B at Q8_0 or bf16 vs SenseVoice on far-field audio. No source exists. Not needed after point 2 above.
2. Any Qwen3-ASR, FireRedASR2 or X-ASR timing on a 2-core x86 CPU.
3. FireRedASR2-AED and X-ASR on far-field meetings; anything per model on MagicData-RAMC.
4. Runaway rates on TV, music or long quiet stretches, for any model.
5. Accuracy on our own audio (phone at a distance, TV, overlap, zh-en). Only a hand-corrected sample of our recordings can give it. It tells us how good the archive will be and how to set the flag rule; it is not needed to choose the models.

**The smallest local run that settles the rest (speed only; public sample audio; no test sets):**
- **Download** (needs jet's permission): the FireRedASR2-AED int8 package, `sherpa-onnx-fire-red-asr2-zh_en-int8-2026-02-26.tar.bz2`, **838,589,068 bytes (≈ 839 MB)**; unpacked encoder.int8.onnx 779 MB + decoder.int8.onnx 398 MB. It runs on the installed sherpa-onnx 2.0.4; nothing to build.
- **Same session, if wanted:** X-ASR offline, **136,396,739 bytes (≈ 136 MB)**; and, only if a vocabulary prompt is wanted, Qwen3-ASR-1.7B weight-only q8 (`mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10`, **≈ 2.3 GB**), also on sherpa-onnx 2.0.4.
- **Audio:** public sample clips only, such as `app/src/main/assets/test/jfk.wav` (already in the repo) and any test clips shipped in the packages, joined to about 5 minutes and cut by VAD into segments of 20–30 s. Timing needs no reference text. (The same 246 phone segments behind SenseVoice's 0.084 would give a same-audio ratio, also without transcripts.)
- **What to time:** RTF at 2 threads (once at 4); SenseVoice on the same segments in the same session for a same-machine ratio; peak memory; load time; and a 20-minute continuous loop to see whether the laptop throttles.
- **What it decides:** how much speech can be re-passed. Share ≤ 0.37 / RTF (budget 0.5 minus SenseVoice 0.084 and X-ASR ≈ 0.05). For example RTF 0.6 → 60 %, 0.9 → 40 %, 1.3 → 28 %.
- **Machine time:** about 30 minutes. AliMeeting or AISHELL-4 downloads (several GB) are not needed.

---

## 9. Measured on this PC (2026-12-12): speed

jet approved three downloads (FireRedASR2-AED int8, X-ASR offline int8, Qwen3-ASR-1.7B weight-only q8; records in §9.7). All four engines were then timed on this PC with public sample audio. The timing was re-checked afterwards from the raw files: every RTF below was recomputed from the per-segment timings, every run saw the same 24 segments, and the summary tables were regenerated and matched byte for byte. Files: `asr-bench/scripts/` (`build_segments_2026-12-12.py`, `bench_engine_2026-12-12.py`, `run_speed_2026-12-12.sh`, `summarize_speed_2026-12-12.py`) and `asr-bench/results/2026-12-12-speed/` (raw `bench-*.json`, `summary.md`, `sampler.txt`, `downloads.txt`).

### 9.1 Setup

- **Runtime:** sherpa-onnx 2.0.4 (Python, `-I`), each engine in its own process, one stream per segment (the way the service calls it), 2 threads (two runs) and 4 threads (one run). Rounds were interleaved: all engines run 1, all run 2, then 4 threads.
- **Audio:** 24 segments, 304.4 s, 5.1–24.3 s each, 16 kHz mono. Nine are single public clips: `jfk.wav` (English) and the eight test wavs in the FireRed package (zh-en mixed, three dialects, one 8 kHz source). The other 15 are seeded joins of those clips with 0.3 s gaps. The X-ASR package's test wavs are byte-identical to FireRed's, so they were used once. No recordings of ours.
- **Engine settings:** SenseVoice-Small int8 with ITN; X-ASR greedy, and beam search with 4 paths (no hotwords); FireRedASR2-AED int8; Qwen3-ASR-1.7B q8 with the uploader's `max_total_len=768, max_new_tokens=256`.
- **Background load:** the Android test emulator (avd `aac-test`) was running all the time. Over its life it has averaged about 1.7 logical CPUs. Its many threads also push the load average up (load1 4.7 with the emulator using 1.1 CPUs), so load1 overstates the contention. A better measure is CPU time / wall time of the timed process: 1.87–1.97 in the 2-thread runs, so they mostly got two CPUs. The exception is Qwen run 2, which got only 1.6–1.8 on six segments while load1 rose to 6.1. **All numbers are somewhat pessimistic for an idle PC.**
- Mains power. Started at 17:30 after waiting 18 minutes for load1 to fall below 0.8.

### 9.2 Speed and memory

RTF = decode time / audio length (lower is faster; 1.0 = real time). Peak memory = VmHWM of the process, in MiB.

| Engine | Load time (s) | RTF 2 threads, run 1 / run 2 | RTF 4 threads | Per-segment RTF (2 threads, run 1) | Peak memory, one pass | Peak memory after 15 min |
|---|---|---|---|---|---|---|
| SenseVoice-Small int8 | 1.7–1.8 | **0.072 / 0.078** | 0.085 | 0.064–0.079 | 520 | – |
| X-ASR greedy | 3.1–3.4 | **0.054 / 0.060** | 0.083 | 0.048–0.095 | 557–560 | – |
| X-ASR beam, 4 paths | 3.1 | **0.066 / 0.073** | 0.117 | 0.060–0.070 | 558–561 | – |
| FireRedASR2-AED int8 | 5.8–6.5 | **0.900 / 0.849** | 1.001 | 0.65–1.17 | 2,104–2,151 | 2,286 |
| Qwen3-ASR-1.7B q8 | 7.0–7.4 | **1.231 / 1.387** | 1.446 | 0.92–1.45 | 4,011–4,030 | 4,398 |

- **Against the estimates in §8.2:** X-ASR greedy came out at the estimate (≈ 0.05). FireRed came out at the top of its range (est. 0.6–0.9). Qwen3-ASR-1.7B came out at the top of its range and slightly above it (est. 0.8–1.3). On this PC FireRed costs about 12× SenseVoice and Qwen 1.7B about 17×.
- **SenseVoice** measured 0.072–0.078 on this set, against 0.084 on the earlier phone segments. Different audio, so both numbers stand.
- **Qwen run 2 (1.387) lost CPU time** to outside load (§9.1). Run 1 (1.231) is the cleaner figure; the sustained run (1.324) is in between.
- **4 threads was slower than 2 for every engine.** It used 3.2–3.5 CPUs for longer wall time. The 4-thread round also had the highest outside load, so the size of the loss is not reliable. The advice stands: use 2 threads.
- **Memory still grew during the 15-minute runs:** FireRed from 2,151 to 2,286 MiB, Qwen from 4,021 to 4,398 MiB, and it was still in use at the end, not just a peak. 15 minutes cannot show whether it levels off. Qwen used 3,250 MiB in a shorter load check at the package defaults (fewer, shorter clips), so part of the difference is the larger `max_total_len`. Both fit in 19 GB, but a long-running service should watch it.
- **Same output every time:** for every engine, all 24 texts were identical between the two 2-thread runs.

### 9.3 Sustained runs: 15 minutes at 2 threads

| Engine | Audio decoded | Overall RTF | RTF per full pass over the set | Clock (10 s samples) | Package temperature |
|---|---|---|---|---|---|
| FireRedASR2-AED | 1,034 s | **0.876** | 0.886, 0.880, 0.881 | 2.2–3.2 GHz | 57–75 °C |
| Qwen3-ASR-1.7B | 690 s | **1.324** | 1.344, 1.310 | 2.6–3.2 GHz | 61–77 °C |

- **No throttling in 15 minutes.** The per-pass RTF did not rise, and the temperature stayed far below the chip's 100 °C limit. The +30 % allowance for sustained load in §8.2 was not needed over this time. A full day was not tested.
- RTF per minute ranged 0.71–0.94 (FireRed) and 1.11–1.49 (Qwen). That spread comes mainly from which segments fall in each minute, not from load or heat: Qwen's minutes with load1 around 8 were no slower than its minutes with load1 around 2.

### 9.4 Accuracy sanity check (not a benchmark)

This is only to see that each engine works. The sample is tiny, the clips are the packages' own demo files (which a model may have been tuned on), and only one clip has an independent reference. **None of these numbers can rank the models.** Use §2 and §8.1 for that.

- **jfk.wav (11 s, English), WER after lower-casing and removing punctuation:** SenseVoice 9.1 % ("fellowmer" for "fellow Americans"); X-ASR greedy, X-ASR beam, FireRed and Qwen 0 %. FireRed writes English in upper case without punctuation.
- **The eight Chinese and mixed demo clips have no reference text.** The engines differ from each other by 1.6 % (X-ASR greedy vs beam) to 9 % (SenseVoice vs Qwen), counting each Chinese character and English word as one token. That is disagreement, not error. Examples: SenseVoice wrote "OSOS" for "always always" and "平繁/平凡" for "频繁"; X-ASR and SenseVoice wrote "一般现代时" where FireRed and Qwen wrote "一般现在时"; Qwen wrote "周二" where the speaker said "礼拜二".
- **Dropped content on joined clips.** Each engine's output on a joined segment was compared with its own output on the same clips played alone:
  - **Qwen3-ASR-1.7B dropped a whole language** from one 24 s segment (a Chinese clip + a Henan-dialect clip + jfk.wav): it returned only the English sentence and lost about 13 s of Chinese, in every run. One case, but it is the runaway-type risk §8.1 describes, and it happened on a segment shorter than 30 s.
  - **SenseVoice** garbled the same segment (about half the tokens lost) and dropped words from one 15 s zh-en join.
  - **FireRed** kept all the content but ran the English words together in the same segment ("ANDSO MY FELLOWAMERICANSASKNOT…"). Word splitting would be needed before English words can be searched.
  - **X-ASR** kept everything. All other joins were 0.94–1.03 of the single-clip length for every engine.

### 9.5 How much speech each model can re-pass

Measured RTFs at 2 threads (mean of the two runs): SenseVoice 0.075, X-ASR greedy 0.057, X-ASR beam 0.069, FireRed 0.875, Qwen 1.309.

With the budget this report has used since §4 (8 h of speech, total RTF ≤ 0.5 so other work can run; SenseVoice and X-ASR greedy run on everything): share = (0.5 − 0.075 − 0.057) / RTF = 0.368 / RTF.

| Re-pass model | Share of speech, report budget | Same, X-ASR in beam mode | Same, without X-ASR | Upper bound: whole PC for ASR, 10 h a day, no X-ASR |
|---|---|---|---|---|
| FireRedASR2-AED | **≈ 42 %** (3.4 h of an 8 h day) | ≈ 41 % | ≈ 49 % | 100 % |
| Qwen3-ASR-1.7B | **≈ 28 %** (2.2 h) | ≈ 27 % | ≈ 32 % | ≈ 90 % (95 % with the cleaner run-1 RTF) |

- The sustained RTFs give the same shares to within 1 point.
- The upper-bound column uses share = min(1, (10/8 − 0.075) / RTF). It assumes the PC does nothing else for 10 hours, so it is not a plan.
- The shares are for one re-pass model at a time. FireRed and Qwen on the same spans would need both costs.
- **The plan in §4 fits with room to spare:** SenseVoice + X-ASR on everything + FireRed on 15 % of speech = 0.075 + 0.057 + 0.15 × 0.875 ≈ **0.26 total (measured)**, about half the budget.
- With the emulator stopped, all RTFs would probably be somewhat lower.

### 9.6 What this changes in the recommendation

- **Nothing in the choice of models.** SenseVoice stays for all audio. FireRedASR2-AED stays the first re-pass model: it is 1.5× faster than Qwen3-ASR-1.7B here and did not drop content.
- **The re-pass budget is now measured:** FireRed can re-pass about 40 % of speech within the RTF 0.5 budget, Qwen 1.7B about 28 %. The flag rule can be generous (15–30 % of speech).
- **X-ASR passes the speed rule of step 2 (§6, RTF ≤ 0.1)** in both greedy (0.057) and beam (0.069) mode. It is cheap enough to run on everything as the second opinion. Its accuracy on our audio, and whether hotwords help, are still unmeasured.
- **Qwen3-ASR-1.7B is now a weaker alternative.** It is slower than the estimate's centre, needs about 4.3 GiB, and lost a whole language once. If it is used for its vocabulary prompt, give it short single-speaker spans and check the output length against the first pass.
- **Use 2 threads**, confirmed. No throttling over 15 minutes.
- **FireRed output needs a small clean-up step** for English: upper case, no punctuation, and sometimes no spaces between words.

### 9.7 Download records

All three were downloaded on 2026-12-12 with jet's approval, each into its own new directory under `asr-bench/models/`. The archives were checked before extraction (no absolute paths, no `..`, no links) and unpacked with `tar --no-same-owner`. The sha256 values below were checked again after the timing. Hashes of every file, including the test wavs and tokenizer files, are in `asr-bench/results/2026-12-12-speed/downloads.txt`.

| Model | URL | File | Bytes | sha256 | Licence |
|---|---|---|---|---|---|
| FireRedASR2-AED int8 | https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-fire-red-asr2-zh_en-int8-2026-02-26.tar.bz2 | the archive | 838,589,068 | `43015b3f1643a5688b4821e8ed323473d38b798c4ec291471fe00df1bcfc4f1c` | Apache-2.0 (upstream FireRedASR2; the package has no licence file, its README names ModelScope `FireRedTeam/FireRedASR2-AED`) |
| | | encoder.int8.onnx | 817,286,833 | `54048d66b6e8f3c80ea7ce95efe794587b0fd81d7271651d0decd3803852ae82` | |
| | | decoder.int8.onnx | 417,291,928 | `b840ce7196ae4a14d05ae84bbf56082b6b61ccec5610fda907dddbcea37354ff` | |
| | | tokens.txt | 79,172 | `1bc613de2112d257e61a349c3e72d1b1a9cf19c33d3ca954197ad2171e5ea07b` | |
| X-ASR zh-en offline int8 | https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03.tar.bz2 | the archive | 136,396,739 | `5d02c36d7b44e886b7c8f0d8e051f8713acab96c264bb6ef9e718be39a6a2224` | Apache-2.0 (upstream repo `Gilgamesh-J/X-ASR`; no licence file in the package) |
| | | encoder-epoch-99-avg-1.int8.onnx | 161,015,713 | `7f6aa62056efd8af9da13e0faa81cd3f284d2fb2e3b63de56fd2dfd3450910dc` | |
| | | decoder-epoch-99-avg-1.onnx | 11,309,084 | `72f47405d3c1033bebccbef82f90071e7b4ba3e71b9c986f2b74244b25723aed` | |
| | | joiner-epoch-99-avg-1.int8.onnx | 2,581,422 | `aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3` | |
| | | tokens.txt / bpe.model | 58,806 / 119,265 | `b818a608…` / `f87a3802…` | |
| Qwen3-ASR-1.7B, weight-only q8 decoder | https://huggingface.co/mccma/sherpa-onnx-qwen3-asr-1.7B-q8-2026-12-10 (revision `f3a7b44c355ddfa4c2ecdd571e16a2bd7c127b24`) | all 10 files | 2,307,653,712 | (per file below and in `downloads.txt`; all equal the repo's README table and Hugging Face LFS metadata) | Apache-2.0 (README front matter; base model Qwen/Qwen3-ASR-1.7B is Apache-2.0). One community uploader |
| | | decoder.q8a4g4.onnx.data | 1,939,988,480 | `67cc4a922100d65b77e87f0a41bf28b579cd2aa1a633625eeaa7b15c8c66ef6f` | |
| | | encoder.int8.onnx | 314,222,162 | `436fbd910a0c8914851e5ac1354e807be9f283d08a5da728adaa609731c41469` | |
| | | conv_frontend.onnx | 48,080,441 | `fa894a4ba53da6a4238f2a6ca0b09362e505d39cecbd646051b033e2e8d7e2fb` | |
| | | decoder.int8.onnx | 894,226 | `3fe2fa1e02234e073802f1518dcdee52f7de71da5760aec1bedba0871b5ab385` | |
| | | tokenizer/ (merges.txt, vocab.json, tokenizer_config.json) | 4,461,173 | in `downloads.txt` | |
