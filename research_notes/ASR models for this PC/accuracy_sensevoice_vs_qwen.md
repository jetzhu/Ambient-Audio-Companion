# Accuracy: SenseVoice vs Qwen3-ASR (and reference models)

Researched 2026-12-12 from public web pages only. Nothing was downloaded or run.
Every number below carries a source tag (see "Sources") and a metric:
**CER** = character error rate (Mandarin/Cantonese), **WER** = word error rate (English),
**MER** = mixed error rate (each Chinese character and each English word counts as one token; used for code-switching).
Lower is better everywhere.

## 1. Short answer

- **On clean or read Mandarin** (AISHELL, Fleurs), every modern model is within about 1 to 2 CER points. This tells us little about our use.
- **On real conversation, meetings and far-field audio**, error rates are 10 to 40 % and the models spread apart:
  - The vendors' own numbers put Qwen3-ASR ahead of SenseVoice-Small. On WenetSpeech test_meeting (CER): SenseVoice-Small 7.44, Qwen3-ASR-0.6B 6.88, Qwen3-ASR-1.7B 5.88. On test_net: 7.84, 5.97 and 4.97.
  - The only independent study that ran all three on one protocol (VoxNexus "Open VN", Dec 2026) has a 20-set Mandarin macro CER of SenseVoiceSmall 11.54, Qwen3-ASR-0.6B 10.50 and Qwen3-ASR-1.7B 9.36. Relative to SenseVoiceSmall, that is about 9 % fewer errors for 0.6B and about 19 % fewer for 1.7B.
  - On its conversational group (WenetSpeech net/meeting, AliMeeting near/far, AISHELL-4), the CER is SenseVoiceSmall 16.24 and Qwen3-ASR-1.7B 13.85. The paper does not break out 0.6B.
- **Far-field meetings are SenseVoice-Small's weakest point.** In MOSS-Audio's independent eval, AliMeeting far-field CER was SenseVoice-Small 37.01, Paraformer-Large 25.64, Fun-ASR-Nano 27.21 and Qwen3-Omni 25.72. Qwen3-ASR is not in that table. No published source has SenseVoice-Small and Qwen3-ASR on AliMeeting-far or AISHELL-4 under the same protocol.
- **Code-switching (zh-en):** SenseVoice-Small is good for its size.
  - It was best zero-shot on CS-Dialogue (MER 6.71 vs Paraformer 9.65, Qwen2-Audio 9.76, Qwen3-Omni 11.70).
  - In Open VN's code-switching group (CS-Dialogue + TALCS + ASCEND), Qwen3-ASR-1.7B still leads: 7.51 vs SenseVoiceSmall 9.38.
  - Paraformer's Chinese-only vocabulary hurts the English words: WER on the English part of CS-Dialogue is 32.0, vs 15.6 for SenseVoice-Small.
- **Best open Mandarin model in every independent table: FireRedASR2-AED (~1.1B, Apache-2.0).** Open VN macro 8.00, conversational group 11.11, code-switching group 6.93. Its CPU speed on this PC is unknown: it is an autoregressive encoder-decoder at about 5x SenseVoice's size, so expect it to be much slower.
- **Whisper large-v3 / turbo is clearly worse on Mandarin conversation.** WenetSpeech test_meeting CER is about 18 to 19. Open VN macro for turbo is 30.91 (code-switching group 42.47). This agrees with the 2026-05 internal note.
- **Qwen3-ASR takes text context (names, topics); SenseVoice cannot.** In OPPO's HearInContext benchmark (synthetic TTS homophones, not realistic audio), giving Qwen3-ASR-0.6B explicit context cut CER from 7.88 to 3.54. SenseVoice (no context interface) stays at 8.14. Our archive could feed known names and recent notes as context.
- **How big is the gap in practice?** On hard real-world Mandarin, moving from SenseVoice-Small to Qwen3-ASR-0.6B removes very roughly 5 to 25 % of character errors (around 10 % in the independent study). Qwen3-ASR-1.7B removes roughly 15 to 35 %. Paraformer-large is about level with SenseVoice-Small overall. It is notably better on far-field meetings but much worse on English words. Published sets do not settle it for our audio (phone in a pocket or on a table, TV, overlap). A one-hour hand-corrected sample of our own recordings would decide it better than any of these tables.

## 2. Sources and who produced them

| Tag | Source | Producer | Kind |
|---|---|---|---|
| Q | Qwen3-ASR Technical Report, arXiv 2601.21337 (Jan 2026): https://arxiv.org/html/2601.21337 ; model card https://huggingface.co/Qwen/Qwen3-ASR-1.7B | Alibaba Qwen | Vendor self-reported. Qwen ran every column itself (bf16, vLLM, greedy, no language hint) |
| S | FunAudioLLM paper (SenseVoice), arXiv 2407.04051v3 (Jul 2024), Table 6/7: https://arxiv.org/html/2407.04051 | Alibaba Tongyi (FunAudioLLM) | Vendor self-reported |
| R1 | FireRedASR README (v1, Jan/Feb 2025): https://github.com/FireRedTeam/FireRedASR | Xiaohongshu FireRed team | Vendor. Baselines (SenseVoice-L, Paraformer-Large, Whisper) appear to be copied from the original papers |
| R2 | FireRedASR2S Technical Report, arXiv 2603.10420v1 (Mar 2026), Table 6: https://arxiv.org/html/2603.10420v1 | FireRed team | Vendor for FireRed. Third-party for Qwen3-ASR / Fun-ASR (provenance partly unclear, see note 4) |
| F | Fun-ASR Technical Report, arXiv 2509.12508v4 (Dec 2025): https://arxiv.org/html/2509.12508 ; README https://github.com/FunAudioLLM/Fun-ASR | Alibaba Tongyi | Vendor self-reported. "Industry" sets are internal |
| D | Dolphin paper, arXiv 2503.20212v1 (Mar 2025): https://arxiv.org/html/2503.20212 | DataoceanAI + Tsinghua | Vendor |
| Z | Zipformer zh-en model cards: https://huggingface.co/pfluo/k2fsa-zipformer-chinese-english-mixed , https://huggingface.co/csukuangfj/k2fsa-zipformer-bilingual-zh-en-t ; sherpa-onnx docs https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-transducer/zipformer-transducer-models.html | Model authors | Self-reported, metric unlabeled |
| CS | CS-Dialogue paper, arXiv 2502.18913v3 (header dated 30 Nov 2026): https://arxiv.org/html/2502.18913 | Academic (dataset authors) | **Independent** |
| M | MOSS-Audio Technical Report, arXiv 2606.01802v3 (Jun 2026), Table 3 and Table 5: https://arxiv.org/html/2606.01802v3 | OpenMOSS (Fudan-related) | **Independent** for SenseVoice/Paraformer/Fun-ASR (vendor only for its own MOSS-Audio) |
| V | VoxNexus-ASR-v1 Technical Report, arXiv 2612.14803v1 (9 Dec 2026), "Open VN" benchmark, Tables 9/16/17/20/22: https://arxiv.org/html/2612.14803v1 | VoxNexusAI | **Independent** for Qwen/SenseVoice/FireRed/Paraformer (vendor only for VoxNexus). Does not say per baseline that it re-ran them |
| H | HearInContext, arXiv 2609.18680v2 (Sep 2026): https://arxiv.org/html/2609.18680v2 | OPPO AI Center | **Independent**, but synthetic TTS homophone test |
| O | Open ASR Leaderboard paper, arXiv 2510.06961v4 (30 Mar 2026): https://arxiv.org/html/2510.06961v4 ; mirror snapshot 6 May 2026: https://benchmarklist.com/benchmarks/open_asr_leaderboard/ | Hugging Face + partners | **Independent** (English only) |
| SIO | SpeechIO leaderboard: https://github.com/SpeechColab/Leaderboard | SpeechColab | Independent, but only commercial APIs, last results 2025-01 |
| MK | Third-party fine-tune card: https://huggingface.co/Maxkuo/Qwen3-ASR-1.7B-zh-TW | Individual | Independent, small, under-specified |
| QA3 | Qwen-Audio-3.0-ASR report, arXiv 2609.07549 (Sep 2026); project page https://qwenaudio.github.io/qwen-audio-3.0-asr/ | Alibaba ("Qwen-Audio ASR Team, Alibaba Token Foundry") | Vendor. **API-only model**, background only |

## 3. Main comparison table: Mandarin (CER %)

Values separated by "/" come from different sources for the same model. "–" means no published number found.

| Test set (CER) | SenseVoice-Small 234M | Paraformer-zh / -large 220M | FireRedASR-AED-L 1.1B | FireRedASR2-AED ~1.1B | Fun-ASR-Nano-2512 0.8B | **Qwen3-ASR-0.6B** | **Qwen3-ASR-1.7B** | Qwen3-ASR-Flash-1208 (API) | Whisper large-v3 1.55B |
|---|---|---|---|---|---|---|---|---|---|
| AISHELL-1 test | 2.96 [S] | 1.95 [S] / 1.68 [R1] | 0.55 [R1] / 0.54 [F] | 0.57 [R2] | 1.80 [F] / 1.96 [R2] | – (not in Q) | 1.48 [R2] | – | 5.14 [S,R1] / 4.72 [F] |
| AISHELL-2 test (iOS) | 3.80 [S] | 2.85 [S,R1] | 2.52 [R1] / 2.58 [F] | 2.51 [R2] | 2.75 [F] / 3.02 [R2] | 3.15 [Q] | 2.71 [Q] | 2.53 [Q] | 4.96 [S] / 5.06 [Q] / 4.68 [F] |
| WenetSpeech test_net | 7.84 [S] | 6.74 [S,R1] | 4.88 [R1] / 4.94 [F] | 4.57 [R2] | 6.01 [F] / 6.93 [R2] | 5.97 [Q] | 4.97 [Q] | 4.60 [Q] | 10.48 [S] / 9.86 [Q] / 11.89 [F] |
| WenetSpeech test_meeting | 7.44 [S] | 6.97 [S,R1] | 4.76 [R1] / 4.95 [F] | 4.53 [R2] | 6.60 [F] / 6.29 [R2] | 6.88 [Q] | 5.88 [Q] | 5.80 [Q] | 18.87 [S] / 19.11 [Q] / 18.39 [F] |
| KeSpeech | – | – | 4.48 [R1] | 3.60 [R2] | 7.66 [R2] | 7.08 [Q] | 5.10 [Q] | 3.28 [Q] | 28.79 [Q] |
| SpeechIO (Qwen's aggregate, definition not given) | – | – | – | – | – | 3.44 [Q] | 2.88 [Q] | 2.62 [Q] | 7.56 [Q] |
| Common Voice zh | 10.78 [S] (zh-CN, CV version not stated) | 10.30 [S] | – | – | 6.20 [Q,F] (MLT-Nano) | 6.89 [Q] | 5.35 [Q] | 4.45 [Q] | 12.55 [S] / 12.91 [Q] |
| Fleurs zh | – | – | 4.81 [F] | – | 2.56 [F] | 2.88 [Q] | 2.41 [Q] | 2.38 [Q] | 4.09 [Q] / 5.18 [F] |
| **Open VN Mandarin macro, 20 sets** [V] | **11.54** | 11.16 (large) | – | **8.00** | 10.86 | **10.50** | **9.36** | – | turbo: 30.91 |
| Open VN "Conv." group [V] (WS net+meeting, AliMeeting near+far, AISHELL-4) | **16.24** | 15.86 | – | **11.11** | – | not broken out | **13.85** | – | turbo: 35.90 |
| Open VN "Read" group [V] | 4.31 | 3.66 | – | 1.82 | – | – | 2.38 | – | turbo: 6.13 |

More reference columns (Mandarin CER):

| Test set (CER) | SenseVoice-Large 1.6B (**not released**) | FireRedASR-LLM-L 8.3B | FireRedASR2-LLM 8B+ | Dolphin-small 0.4B | Streaming zipformer zh-en (sherpa-onnx 2023-02-20 family) | Qwen-Audio (2023, background) |
|---|---|---|---|---|---|---|
| AISHELL-1 | 2.09 [S] | 0.76 [R1] | 0.64 [R2] | – | 3.04 (epoch-14) / 4.79 (epoch-12) [Z] | 1.30 [R1] |
| AISHELL-2 | 3.04 [S] | 2.15 [R1] | 2.15 [R2] | – | – | 3.10 [R1] |
| WS test_net | 6.01 [S] | 4.60 [R1] | 4.44 [R2] | – | 8.97 / 11.6 [Z] | 9.50 [R1] |
| WS test_meeting | 6.73 [S] | 4.67 [R1] | 4.32 [R2] | – | 8.83 / 12.64 [Z] | 10.87 [R1] |
| KeSpeech | – | 3.56 [R1] | 3.08 [R2] | 10.94 [D] | – | – |
| CV zh | 7.68 [S] | – | – | 9.6 (CV17, labeled "WER" in paper) [D] | – | – |
| Fleurs zh | – | – | – | 4.6 [D] | – | – |

Notes on the Mandarin table:
1. **Different checkpoints and normalisation.** S's Paraformer-zh (1.95 on AISHELL-1) and R1's "Paraformer-Large" (1.68) are evidently different releases or settings. Common Voice versions differ between S (2024) and Q (2026), so CV numbers across sources are not comparable.
2. **SenseVoice numbers are from July 2024.** I found no newer SenseVoiceSmall checkpoint. The GitHub README shows accuracy only as images. SenseVoice-Large exists only in the paper. No download link (https://github.com/FunAudioLLM/SenseVoice).
3. **Qwen3-ASR's tables do not include AISHELL-1, SenseVoice, Paraformer or FireRedASR.** The tables are headed "WER" but the text says CER is used for Mandarin and Cantonese.
4. **R2's "Qwen3-ASR" column.** Its AISHELL-2 (2.71), WS net/meeting (4.97/5.88) and KeSpeech (5.10) values are identical to Qwen's own 1.7B numbers, so they were probably copied. Its AISHELL-1 1.48 is not in Qwen's report, so FireRed presumably ran that one. The report does not say.
5. **Zipformer model provenance.** The sherpa-onnx 2023-02-20 bilingual model is "converted from" the pfluo/csukuangfj zipformer zh-en checkpoints ("trained on tens of thousands hours of some internal dataset"). Those cards report streaming results without naming the metric, and I could not tell which epoch the sherpa-onnx export uses. Treat them as rough.
6. **V (Open VN).** Parameter counts are as listed in V. V marks the SenseVoiceSmall macro as 11.54 in one table and 11.55 in another (pre-rescore snapshot). V does not say who runs "Open VN" or give a URL.

## 4. English (WER %)

| Test set (WER) | SenseVoice-Small | SenseVoice-Large (unreleased) | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B | Qwen3-ASR-Flash-1208 | Whisper large-v3 | FireRedASR-AED-L | Fun-ASR-Nano-2512 |
|---|---|---|---|---|---|---|---|---|
| LibriSpeech test-clean | 3.15 [S] | 2.57 [S] | 2.11 [Q] | 1.63 [Q] | 1.33 [Q] | 1.82 [S] / 1.51 [Q] / 1.86 [F] | 1.93 [R1] / 1.84 [F] | 1.76 [F] |
| LibriSpeech test-other | 7.18 [S] | 4.28 [S] | 4.55 [Q] | 3.38 [Q] | 2.40 [Q] | 3.50 [S] / 3.97 [Q] / 3.43 [F] | 4.44 [R1] / 4.52 [F] | 4.33 [F] |
| Common Voice en | 14.71 [S] | 9.00 [S] | 9.92 [Q] | 7.39 [Q] | 6.06 [Q] | 9.39 [S] / 9.90 [Q] | – | 9.90 [Q] (MLT-Nano) |
| GigaSpeech | – | – | 8.88 [Q] | 8.45 [Q] | 8.82 [Q] | 9.76 [Q] | – | – |
| Fleurs en | – | – | 4.39 [Q] | 3.35 [Q] | 2.72 [Q] | 4.08 [Q] / 6.23 [F] | 10.79 [F] | 5.96 [F] |
| Open ASR Leaderboard, English avg WER [O] (independent) | not listed | – | 6.42 | 5.76 | – | 7.44 (turbo 7.83) | not listed | not listed |
| Open VN English macro WER [V] | – | – | – | 9.63 | – | turbo 13.57 | – | – |
| HearInContext English (synthetic, no context) [H] | 12.30 | – | 10.21 | 10.09 | – | 10.44 | FR2-AED 11.77 | – |

SenseVoice-Small's English is clearly the weakest here (LibriSpeech-other 7.18, CV-en 14.71). This matters for English words inside Chinese sentences.

## 5. Code-switching Mandarin-English

| Test set | Metric | SenseVoice-Small | Paraformer(-large) | Qwen3-ASR-1.7B | Qwen3-ASR-0.6B | Fun-ASR-Nano | FireRedASR2-AED | Whisper | Other |
|---|---|---|---|---|---|---|---|---|---|
| CS-Dialogue test, zero-shot [CS] | MER | **6.71** (CER 4.42 / WER 15.57) | 9.65 (CER 3.70 / WER 32.02) | – | – | – | – | Large-V2 15.29; Medium 15.88 | Qwen2-Audio-8B 9.76; Qwen3-Omni-30B-A3B 11.70 |
| ASCEND, zero-shot [CS] | MER | 13.96 | – | – | – | – | – | Medium 24.69 | – |
| TALCS, zero-shot [CS] | MER | 8.72 | – | – | – | – | – | Medium 19.33 | – |
| ASCEND [M] | "CER" (MOSS's label) | 18.38 | 16.55 | – | – | 15.13 | – | – | Qwen3-Omni 12.64 |
| TALCS [M] | "CER" | 10.52 | 10.77 | – | – | 8.09 | – | – | Qwen3-Omni 8.33 |
| CS-Dialogue [M] | "CER" | 12.81 | 10.64 | – | – | 10.47 | – | – | Qwen3-Omni 12.94 |
| Open VN CS group (CS-Dialogue + TALCS + ASCEND) [V] | CER/MER (V says CER) | 9.38 | 9.59 | **7.51** | not broken out | – | **6.93** | turbo 42.47 | X-ASR-zh-en (streaming 0.96 s) 10.97 |

- Qwen3-ASR's own report has **no** code-switching test sets (Q).
- Fun-ASR reports code-switching only for its closed 7.7B model, on internal sets (F, Table 5).
- MOSS and CS-Dialogue disagree on SenseVoice-Small for the same CS-Dialogue test (12.81 vs 6.71). That is a sign of different text normalisation and metric definitions. Compare only within one source.
- The DOTA-ME-CS paper (arXiv 2501.12122) observed that Paraformer and SenseVoice sometimes write English words as Mandarin-sounding characters. That is the typical failure on mixed speech.

## 6. Far-field, meetings, noise

| Test set | Metric | SenseVoice-Small | Paraformer-Large | Fun-ASR-Nano | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B | Other |
|---|---|---|---|---|---|---|---|
| AliMeeting Test far-field [M] | CER | **37.01** | **25.64** | 27.21 | – | – | Qwen3-Omni 25.72; Kimi-Audio-7B 28.22; GLM-ASR-Nano 40.27 |
| AliMeeting Test near-field [M] | CER | 16.31 | 9.27 | 9.55 | – | – | Qwen3-Omni 8.44 |
| AISHELL-4 [M] | CER | 24.06 | 20.33 | 19.82 | – | – | Qwen3-Omni 18.15 |
| Open VN "Conv." group [V] | CER | 16.24 | 15.86 | – | – | 13.85 | FireRedASR2-AED 11.11; Whisper-turbo 35.90 |
| 4 whole meeting sessions (3 AliMeeting + 1 AISHELL-4; channel not stated) [MK] | CER | – | – | – | 24.68 | 23.63 | Breeze-ASR-25 30.80 |
| WenetSpeech test_meeting (self-reported) | CER | 7.44 [S] | 6.97 [S] | 6.60 [F] | 6.88 [Q] | 5.88 [Q] | Whisper-v3 ~19 |
| "ExtremeNoise" (internal) [Q] | CER/WER | – | – | 36.55 (MLT-Nano) | 17.88 | 16.17 | Whisper-v3 63.17 |
| "Dialog-Mandarin" (internal) [Q] | CER | – | – | 7.32 (MLT-Nano) | 7.06 | 6.54 | Whisper-v3 14.01 |
| "Farfield" (internal industry) [F] | CER/WER | – | 9.55 (Paraformer v2) | 5.79 | – | – | FireRedASR-AED 7.49; Whisper-v3 22.21 |
| "Complex background" (internal) [F] | CER/WER | – | 15.19 (v2) | 14.59 | – | – | FireRedASR-AED 15.56; Whisper-v3 32.57 |

- SpeechIO leaderboard [SIO]: only commercial APIs (best "All" CER 2.99, microsoft_batch_zh, 2025-01). No SenseVoice, Qwen or FireRed entries, so it cannot be used here.
- arXiv 2606.13095 reports SenseVoice-small CERs on AliMeeting/AISHELL-4 (e.g. 18.86 on AISHELL-4 Eval). That is SenseVoice used as the encoder of a trained multi-talker system, not the off-the-shelf model, so I left it out.

## 7. Which results matter for us

Our audio is far-field phone mics, everyday rooms, overlapping speakers, a TV in the background, and Mandarin with English words. The results, from most to least relevant:

1. **AliMeeting far-field, AISHELL-4** (real rooms, far microphones, overlap). Only MOSS [M] has them for SenseVoice/Paraformer/Fun-ASR-Nano. No matching Qwen3-ASR number.
2. **Open VN "Conv." and "CS" groups** [V]. They are independent and include both SenseVoiceSmall and Qwen3-ASR-1.7B on one protocol, but 0.6B is not broken out per group.
3. **WenetSpeech test_meeting / test_net**. These are real recordings and every vendor reports them. They are self-reported, though, and test_meeting is easier than AliMeeting-far.
4. **Code-switching sets** (ASCEND = conversational, CS-Dialogue = spontaneous dialogue, TALCS = teaching).
5. Internal sets (Qwen "ExtremeNoise", "Dialog-Mandarin"; Fun-ASR "Farfield", "Complex background"). They point the right way but cannot be checked.
6. Least relevant: AISHELL-1/2, Fleurs, LibriSpeech-clean (read, clean speech).

**Size of the gap, roughly:**
- **Qwen3-ASR-0.6B vs SenseVoice-Small:**
  - Independent macro 10.50 vs 11.54, about 9 % fewer errors [V].
  - Self-reported WS-meeting 6.88 vs 7.44 (8 %) and WS-net 5.97 vs 7.84 (24 %).
  - No far-field number for 0.6B.
- **Qwen3-ASR-1.7B vs SenseVoice-Small:**
  - Independent macro 9.36 vs 11.54 (19 %), conversational group 13.85 vs 16.24 (15 %), code-switching group 7.51 vs 9.38 (20 %) [V].
  - Self-reported WS-meeting 5.88 vs 7.44 (21 %).
- **SenseVoice-Small's far-field weakness:** AliMeeting-far 37.0 vs 25.6 for Paraformer-Large [M]. If that carries over to phones in pockets or across rooms, it is the biggest single gap in the data. It also suggests that Paraformer-large is worth testing on our audio as a fast alternative. Paraformer-large is the same fast non-autoregressive family and also runs in sherpa-onnx, but it is weak on English words.
- **Absolute level:** expect roughly 15 to 35 % CER on hard far-field multi-speaker audio from any of these models. The ground-truth archive will not be close to perfect on such audio, whichever model is used.

## 8. Licenses

| Model | Weights released? | License |
|---|---|---|
| SenseVoiceSmall | Yes | FunASR Model Open Source License Agreement (MODEL_LICENSE, v1.1). Per the maintainers, commercial use is allowed with attribution and the model-name requirement. Code is MIT. https://github.com/FunAudioLLM/SenseVoice ; HF card tag "model-license" https://huggingface.co/FunAudioLLM/SenseVoiceSmall |
| SenseVoice-Large | **No** (paper only) | – |
| Paraformer-zh (large) | Yes | HF card funasr/paraformer-zh says Apache-2.0 (https://huggingface.co/funasr/paraformer-zh). I did not check whether the ModelScope copy carries the FunASR model license |
| Qwen3-ASR-0.6B / 1.7B, Qwen3-ForcedAligner-0.6B | Yes | Apache-2.0 (https://huggingface.co/Qwen/Qwen3-ASR-1.7B) |
| Qwen3-ASR-Flash | No (DashScope API) | Commercial API terms |
| Qwen-Audio-3.0/3.1-ASR(-Flash) | No (Alibaba Cloud Model Studio API only, per https://qwenaudio.github.io/qwen-audio-3.0-asr/) | Commercial API terms |
| FireRedASR-AED-L / LLM-L, FireRedASR2-AED / LLM (+ VAD/LID/Punc) | Yes | Apache-2.0 (repos https://github.com/FireRedTeam/FireRedASR , https://github.com/FireRedTeam/FireRedASR2S ; HF cards) |
| Fun-ASR-Nano-2512, Fun-ASR-MLT-Nano-2512 | Yes | Apache-2.0 (HF card https://huggingface.co/FunAudioLLM/Fun-ASR-Nano-2512) |
| Fun-ASR (7.7B), Fun-ASR-Flash | No | API |
| Dolphin base (0.1B) / small (0.4B) | Yes (medium/large not released) | Apache-2.0 for code and weights. **No English** (40 Eastern languages + 22 Chinese dialects). https://github.com/DataoceanAI/Dolphin |
| Whisper large-v3 / turbo | Yes | MIT (well known; not re-checked in this session) |
| Streaming zipformer zh-en (k2-fsa) | Yes | Apache-2.0 (HF cards in [Z]) |

## 9. GPU-only and very large options (brief)

- FireRedASR-LLM-L (8.3B), FireRedASR2-LLM (8B+), Fun-ASR (7.7B, closed) and Qwen3-Omni-30B-A3B are out of reach on the i7-6600U.
- Qwen3-ASR-1.7B and FireRedASR2-AED (~1.1B) are the realistic candidates for a future GPU box. Qwen reports RTF ≈ 0.015 at concurrency 1 on GPU with vLLM ([Q] Table 2).
- Speed on this PC's CPU is covered in the sibling note `qwen3_asr_on_cpu.md`, not here.

## 10. What I could not verify

- No source has SenseVoice-Small, Qwen3-ASR-0.6B and Qwen3-ASR-1.7B together on AliMeeting-far or AISHELL-4 under one protocol.
- No Qwen3-ASR numbers on ASCEND/TALCS/CS-Dialogue were found, except as part of Open VN's CS group (1.7B only).
- No SenseVoice KeSpeech, SpeechIO, GigaSpeech or Fleurs numbers were found.
- The exact test-set composition of Qwen's "SpeechIO" row is not stated.
- The accuracy of the exact sherpa-onnx 2023-02-20 zipformer export is unknown (only sibling checkpoints, unlabeled metric).
- Quantisation effects (SenseVoice int8 in sherpa-onnx; Qwen3-ASR q8_0 GGUF) on accuracy: no published CER found. All numbers above are fp16/bf16/fp32.
