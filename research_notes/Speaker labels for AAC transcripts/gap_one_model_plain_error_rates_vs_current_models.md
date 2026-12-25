# Plain Chinese and English error rates of the one-model candidates, on test sets where AAC's current models also have numbers

Researched 2026-12-24 from public web pages only. Nothing was installed and no model or dataset was downloaded. Two papers that have no HTML version (the MOSS-Transcribe-Diarize report v7 and the Qwen-Audio-3.1-ASR report) were read in full as text taken from their PDFs. The Open ASR Leaderboard figures were read from the public leaderboard page's own table data (version selector and language breakdown included), not from a summary.

Terms used below:
- **CER / WER**: plain character / word error rate, speakers ignored. **cpCER / cpWER**: the same, but each word must also go to the right speaker. **tcpWER / tcpMER**: cpWER that also requires roughly correct times. **DER**: diarization error rate.
- **MOSS-TD** = MOSS-Transcribe-Diarize, the open 0.9B model unless stated otherwise.
- "Vendor" = the model's maker reports it. "Independent" = someone else ran it. "Same table" = both models were run by the same party on the same audio with the same scoring.
- AAC's current models (from the sibling note [baseline_models_and_error_rates.md](baseline_models_and_error_rates.md)): phone live = streaming zipformer zh-en 2023-02-20; phone re-transcription = Qwen3-ASR-0.6B (Q8_0); PC fast tier = SenseVoice-Small int8; PC archive re-pass = FireRedASR2-AED int8.

## 1. What plain CER or WER does the open MOSS-TD 0.9B score on AISHELL-1, AISHELL-2, WenetSpeech test_net and test_meeting, LibriSpeech test-clean and test-other, and on Chinese-English mixed sets?

### Takeaway
Numbers now exist for AISHELL-1 (2.59 % CER), FLEURS Chinese (3.73 % CER) and LibriSpeech (1.66 % / 4.16 % WER), all from the Open ASR Leaderboard, not from the vendor. No number exists anywhere for AISHELL-2, WenetSpeech test_net or test_meeting, or for any Chinese-English mixed set (ASCEND, CS-Dialogue, TALCS).

### Cited Findings

**What the vendor's own material contains**
- The paper has seven versions: v1 4 Jan 2026, v5 19 Jan 2026, v6 8 Jul 2026, v7 17 Jul 2026 (latest) — [arXiv 2601.01554](https://arxiv.org/abs/2601.01554)
- The paper's only results table (Table 2) covers AISHELL-4, Podcast (in-house), Movies (in-house) and AliMeeting, with CER, cpCER and their difference. There is no AISHELL-1, AISHELL-2, WenetSpeech or LibriSpeech result, no English-only test set and no code-switching test set — [paper v7, Table 2](https://arxiv.org/pdf/2601.01554v7)
- The paper's "Ours" column is: AISHELL-4 CER 14.84 / cpCER 15.83; Podcast 5.97 / 7.37; Movies 6.36 / 12.76; AliMeeting 24.86 / 22.17. These are the same values the README and the model card print in the row "MOSS Transcribe Diarize 0.9B". The paper itself never states a parameter count — [paper v7](https://arxiv.org/pdf/2601.01554v7), [GitHub README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize), [HF card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize)
- The paper defines its CER as speaker-ignored: it "measures the performance of the ASR component ... without regard to speaker identities" — [paper v7, §4.1.2](https://arxiv.org/pdf/2601.01554v7)
- How AISHELL-4 was used: the Test set, whole recordings of 2,195–2,394 s (average 2,291 s), 5–7 speakers, "the averaged channel of the far-field signals for both training and evaluation" — [paper v7, Table 1 and §3.1](https://arxiv.org/pdf/2601.01554v7)
- AliMeeting appears in Table 2 but is described nowhere in the paper: no split, no channel, no duration statistics — [paper v7](https://arxiv.org/pdf/2601.01554v7)
- Text normalisation before scoring removes only bracketed content, angle-bracket tags and non-speaker square-bracket tags. No number, punctuation or script normalisation is described — [paper v7, Appendix A.2](https://arxiv.org/pdf/2601.01554v7)
- The paper says the Movies set "primarily features Chinese and English" and other languages; it is not scored as a code-switching test — [paper v7, §4.1.1](https://arxiv.org/pdf/2601.01554v7)
- The README and the card contain that one table and nothing else: no LibriSpeech, AISHELL-1/2, WenetSpeech or code-switching result, and no evaluation script or evaluation page in the repository — [GitHub README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize), [HF card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize)

**Numbers from the Open ASR Leaderboard (independent benchmark; details in section 2)**

| Test set | MOSS-TD 0.9B | Who ran it, when | Source |
|---|---|---|---|
| AISHELL-1 test (CER) | 2.59 | leaderboard, table of 23 Dec 2026 (v1.21.0) | [Open ASR Leaderboard, Multilingual tab, Chinese breakdown](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard) |
| FLEURS Chinese test (CER) | 3.73 | same | same |
| LibriSpeech test-clean (WER) | 1.66 | leaderboard, table of 30 Oct 2026 (v1.13.2) | [Open ASR Leaderboard, version 1.13.2](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard) |
| LibriSpeech test-other (WER) | 4.16 | same | same |
| LibriSpeech test-clean / test-other (WER) | 1.64 / 4.15 | a member of the OpenMOSS organisation, on the leaderboard's evaluator, 25 Jul 2026 | [results file in the model repository](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize/blob/main/.eval_results/open_asr_leaderboard.yaml), [discussion #21](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize/discussions/21) |

- Precision: the released checkpoint is stored as BF16 (one 1.8 GB safetensors file). The July run used batch size 256 on an H200 GPU; neither the discussion nor the leaderboard page states the dtype or the prompt used — [HF card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize), [discussion #21](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize/discussions/21)
- A third party's small sample gives the BF16 original 1.50 % CER on "AISHELL test" and 0.92 % WER on LibriSpeech test-clean, from 553 utterances spread over 16 sets — [TinyMOSS-Diarize card](https://huggingface.co/yongyizang/TinyMOSS-Diarize). The leaderboard's full-set values are 2.59 % and 1.66 %.

**Sets with no number**
- AISHELL-2, WenetSpeech test_net, WenetSpeech test_meeting: not in the paper, README, card, or leaderboard (whose Chinese track is FLEURS + AISHELL-1 only) — [paper v7](https://arxiv.org/pdf/2601.01554v7), [Open ASR Leaderboard](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)
- ASCEND, CS-Dialogue, TALCS: not in any of those. The one independent zh-en code-switching report that scored AAC's models (Miri-Labs, 30 Oct 2026) has no MOSS-TD row — [Miri-Labs report](https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md)
- The Open VN benchmark scored MOSS-TD in English only. It is absent from all of that report's Chinese tables, which are where its code-switching group (CS-Dialogue, TALCS, ASCEND) sits — [Open VN report, Tables 7–9 and 16–18](https://arxiv.org/html/2612.14803v1)

### Inferences
- The earlier note's 553-utterance sample understated the model's error on full sets by about 40–45 % (1.50 against 2.59 on AISHELL-1; 0.92 against 1.66 on LibriSpeech test-clean). It should not be used as the model's level.
- The vendor's AISHELL-4 CER (whole 38-minute sessions, averaged far-field channels, light normalisation) is a session-level figure. It is not the same kind of number as the per-utterance CER that SenseVoice, Qwen3-ASR and FireRedASR2 publish.
- For Chinese-English mixed speech, MOSS-TD's accuracy is unknown. This is the one language condition of the owner's question with no evidence at all.

### Gaps
- No CER for MOSS-TD on AISHELL-2, WenetSpeech test_net or test_meeting from anyone.
- No mixed zh-en error rate for MOSS-TD from anyone.
- The dtype and prompt of the leaderboard runs are not stated on the pages read.
- Which AliMeeting split and channel the vendor used is not stated anywhere.

## 2. On the Open ASR Leaderboard, what are MOSS-TD's per-dataset WERs next to Qwen3-ASR-0.6B and 1.7B? Is there a Chinese or multilingual value?

### Takeaway
On the same leaderboard version, MOSS-TD's English is level with Qwen3-ASR-0.6B (LibriSpeech 1.66 / 4.16 against 1.70 / 4.01; held-out private sets 9.11 against 8.70) and behind Qwen3-ASR-1.7B. The leaderboard now has a Chinese track (FLEURS + AISHELL-1, CER): MOSS-TD 3.16, Qwen3-ASR-0.6B 2.66, Qwen3-ASR-1.7B 2.12, so in read Chinese MOSS-TD makes 15–24 % more errors than the 0.6B model.

### Cited Findings

**English short-form, same version (v1.13.2, 30 Oct 2026, the last version with LibriSpeech in the default set), WER %** — [Open ASR Leaderboard](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)

| Model | Average (11 sets) | AMI-Cleaned | Earnings22-Cleaned-AA-chunked | Gigaspeech-Cleaned | LS clean | LS other | SPGISpeech | URGENT24 | Voice Arena Monsoon | Voxpopuli-AA-Cleaned | Private scripted | Private conversational |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Qwen3-ASR-1.7B-hf | 5.42 | 8.31 | 5.84 | 7.22 | 1.26 | 2.94 | 2.57 | 9.93 | 3.50 | 2.85 | 2.87 | 12.35 |
| **MOSS-Transcribe-Diarize** | 6.19 | 8.33 | 6.09 | 7.68 | 1.66 | 4.16 | 1.70 | 12.74 | 3.87 | 3.60 | 4.68 | 13.57 |
| Qwen3-ASR-0.6B-hf | 6.31 | 9.33 | 7.83 | 7.62 | 1.70 | 4.01 | 2.74 | 11.57 | 4.23 | 2.90 | 3.92 | 13.52 |
| VibeVoice-ASR-HF | 8.40 | 12.02 | 7.97 | 7.87 | 1.56 | 4.95 | 3.47 | 19.50 | 4.74 | 2.02 | 11.09 | 17.24 |

**English short-form, latest version (v1.21.0, 23 Dec 2026; LibriSpeech no longer shown), WER %** — [Open ASR Leaderboard](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)

| Model | Rank of 91 | Average (9 sets) | RTFx | AMI-Cleaned | Earnings22 | Gigaspeech | SPGISpeech | URGENT24 | Monsoon | Voxpopuli | Private scripted | Private conversational |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Qwen3-ASR-1.7B-hf | 40 | 6.15 | 835.62 | 8.31 | 5.84 | 7.22 | 2.57 | 9.93 | 3.50 | 2.85 | 2.87 | 12.29 |
| **MOSS-Transcribe-Diarize** | 53 | 6.91 | 387.46 | 8.33 | 6.09 | 7.69 | 1.70 | 12.74 | 3.87 | 3.60 | 4.69 | 13.52 |
| Qwen3-ASR-0.6B-hf | 63 | 7.07 | 749.52 | 9.33 | 7.83 | 7.62 | 2.74 | 11.56 | 4.23 | 2.90 | 3.92 | 13.47 |
| VibeVoice-ASR-HF | 87 | 9.54 | 217.89 | 12.02 | 7.97 | 7.87 | 3.47 | 19.50 | 4.74 | 2.02 | 11.09 | 17.17 |

- Private-data tab (held-out sets from four data providers, made "to address risks of overfitting to public datasets"), average WER: Qwen3-ASR-1.7B-hf 7.58 (scripted 2.87, conversational 12.29); Qwen3-ASR-0.6B-hf 8.70 (3.92, 13.47); MOSS-TD 9.11 (4.69, 13.52); VibeVoice-ASR-HF 14.13 (11.09, 17.17) — [Open ASR Leaderboard, Private data tab](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)

**Chinese track (added 13 Nov 2026, v1.16.0), CER %, table of 23 Dec 2026** — [Open ASR Leaderboard, Multilingual tab, Chinese breakdown](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)

| Model | Chinese average | FLEURS zh | AISHELL-1 |
|---|---|---|---|
| Qwen3-ASR-1.7B-hf | 2.12 | 2.72 | 1.51 |
| Qwen3-ASR-0.6B-hf | 2.66 | 3.24 | 2.09 |
| **MOSS-Transcribe-Diarize** | 3.16 | 3.73 | 2.59 |
| Whisper large-v3 | 4.78 | 4.16 | 5.40 |
| Whisper large-v3-turbo | 5.50 | 4.84 | 6.15 |
| VibeVoice-ASR-HF | 7.12 | 8.65 | 5.58 |

- 42 models have a Chinese value; the best is 1.89 (a hosted API). MOSS-TD's 3.16 ties for 12th by value. FireRedASR2, SenseVoice, Paraformer and Fun-ASR are not on the leaderboard in any tab — [Open ASR Leaderboard](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)
- The leaderboard states that Chinese and Korean are scored by CER, and that the multilingual models are run with the language forced — [Open ASR Leaderboard, About and changelog (5 Aug 2026)](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)
- Other multilingual values for MOSS-TD (WER): German 7.98, French 16.31, Italian 8.52, Spanish 5.49, Portuguese 7.24, Dutch 14.52, Urdu 51.11, Vietnamese 17.76, Turkish 10.28, Polish 11.12, Korean 5.13 (CER); average over its 12 languages 13.22, against 11.57 for Qwen3-ASR-0.6B-hf and 7.24 for Qwen3-ASR-1.7B-hf (not all the same languages) — [Open ASR Leaderboard, Multilingual tab](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)

**Older figures, and why the earlier note's "5.17 against 6.42 / 5.76" is not a like-for-like comparison**
- MOSS-TD's 5.17 is a 7-set mean dated 25 Jul 2026: AMI 8.40, Earnings22 9.01, GigaSpeech 7.68, LibriSpeech clean 1.64, other 4.15, SPGISpeech 1.70, VoxPopuli 3.58; RTFx 294.02 — [results file in the model repository](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize/blob/main/.eval_results/open_asr_leaderboard.yaml)
- Qwen3-ASR-0.6B's 6.42 is an 8-set mean dated 28 Jan 2026: AMI 11.66, Earnings22 11.06, GigaSpeech 9.14, LibriSpeech clean 2.13, other 4.45, SPGISpeech 3.03, TED-LIUM 2.85, VoxPopuli 7.07 — [HF Qwen3-ASR-0.6B](https://huggingface.co/Qwen/Qwen3-ASR-0.6B)
- Qwen3-ASR-1.7B's 5.76, same date and sets: AMI 10.56, Earnings22 10.25, GigaSpeech 8.74, LibriSpeech clean 1.63, other 3.40, SPGISpeech 2.84, TED-LIUM 2.28, VoxPopuli 6.35 — [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B)
- Between those two dates the leaderboard changed its English normaliser and hardware (24 Jun 2026), replaced AMI and GigaSpeech with "cleaned" splits that drop audio under 1 second, and added a cleaned VoxPopuli (7 Jul 2026). MOSS-TD and the Qwen3-ASR Transformers checkpoints were added together on 31 Jul 2026 — [Open ASR Leaderboard, changelog](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)
- On identical sets (the seven public sets of v1.16.2, 20 Nov 2026) a third party quotes the leaderboard as Qwen3-ASR-1.7B 5.75 and Qwen3-ASR-0.6B 6.60 — [Open VN report, Table 5](https://arxiv.org/html/2612.14803v1)

**The leaderboard's own warning about public test sets**
- Its "benchmark fitting" tab measures how often a model copies the spelling conventions of each test set's references (0.5 = chance; "higher = more copying"). MOSS-TD is 3rd of 32 models with an average rate of 0.766: AMI-Cleaned 0.966, SPGISpeech 0.990, Earnings22 0.820, URGENT24 0.756, Monsoon 0.743, Gigaspeech 0.706, VoxPopuli 0.379. Qwen3-ASR-0.6B-hf: 0.727 (AMI 0.401, SPGISpeech 0.839). Qwen3-ASR-1.7B-hf: 0.670 (AMI 0.391) — [Open ASR Leaderboard, Benchmark fitting tab](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)
- The tab states: "A higher score does not imply that a model trained on the test set", and that fitting is "almost inevitable" when training data includes the benchmark's train split — [Open ASR Leaderboard, Benchmark fitting tab](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)
- On the VoxPopuli clips with known reference errors, MOSS-TD reproduces the wrong reference more often than the Qwen models (agreement 0.276, 5th of 21; Qwen3-ASR-1.7B 0.246; 0.6B 0.181); its WER is 5.95 on the original references and 3.60 on the cleaned ones — [Open ASR Leaderboard, Benchmark fitting tab](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard)

### Inferences
- Relative to Qwen3-ASR-0.6B at full precision (the phone's re-transcription model family), same version:
  - English: LibriSpeech clean −2 %, other +4 %, private conversational +0.4 %, private average +5 %, 9-set average −2 %. That is "about the same" under a 10 % band. Per set it swings both ways: better on AMI-Cleaned (−11 %), Earnings22 (−22 %) and SPGISpeech (−38 %); worse on URGENT24 (+10 %), cleaned VoxPopuli (+24 %) and private scripted speech (+20 %).
  - Chinese read speech: AISHELL-1 +24 %, FLEURS +15 %, average +19 %. That is outside a 10 % band.
- MOSS-TD's two best public English sets (AMI-Cleaned, SPGISpeech) are the two where it copies the references' conventions almost every time (0.97 and 0.99). Its public-set advantage over Qwen3-ASR-0.6B there should be discounted; the private-set columns (a tie in conversation, 20 % worse on scripted speech) are the safer reading.
- Averaging the seven public sets of the current table gives MOSS-TD 6.29 (my arithmetic from the row above), between Qwen3-ASR-1.7B (5.75) and 0.6B (6.60). The July figure of 5.17 belongs to an older set list and must not be set against the January Qwen figures.
- The leaderboard's "AMI" is very likely the close-talk (headset) recording: a third-party benchmark lists "AMI-Cleaned" from the leaderboard (7,719 utterances, 7.98 h) next to its own AMI headset test (11,641 utterances, 8.54 h) and treats the far-field AMI-SDM as a separate component — [Open VN report, Table 23](https://arxiv.org/html/2612.14803v1). So the 8.33 says nothing about far-field English; section 3 has the far-field number.

### Gaps
- The leaderboard has no far-field, meeting or mixed zh-en Chinese set; its Chinese track is read speech only.
- FireRedASR2-AED and SenseVoice-Small are not on the leaderboard, so it cannot compare MOSS-TD with either PC engine.
- The leaderboard evaluates full-precision checkpoints on a GPU; it says nothing about the int8 and Q8_0 builds AAC runs.

## 3. Does any table score MOSS-TD and at least one of FireRedASR2-AED, FireRedASR-AED v1, SenseVoice-Small or Qwen3-ASR as plain recognisers on the same Chinese set and the same English set?

### Takeaway
Yes for Qwen3-ASR (the Open ASR Leaderboard: AISHELL-1, FLEURS Chinese and the English sets) and, in English only, for SenseVoice-Small (the Open VN benchmark). No table anywhere puts MOSS-TD beside FireRedASR2-AED or FireRedASR v1, and no table compares it with any current AAC model on a far-field Chinese set or a mixed set. In English far-field speech cut into utterances (AMI-SDM), MOSS-TD is the worst of the three models that were compared.

### Cited Findings

**Same-table results**

| Test set (metric) | MOSS-TD 0.9B | Qwen3-ASR-0.6B | Qwen3-ASR-1.7B | SenseVoice-Small | FireRedASR2-AED | Source, who ran it |
|---|---|---|---|---|---|---|
| AISHELL-1 test (CER) | 2.59 | 2.09 | 1.51 | not listed | not listed | [Open ASR Leaderboard](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard), Dec 2026 |
| FLEURS zh (CER) | 3.73 | 3.24 | 2.72 | not listed | not listed | same |
| LibriSpeech clean / other (WER) | 1.66 / 4.16 | 1.70 / 4.01 | 1.26 / 2.94 | not listed | not listed | same, v1.13.2, Oct 2026 |
| Open VN English, macro of 27 sets (WER) | 10.88 | 10.76 | 9.63 | 14.19 | not run in English | [Open VN report, Table 8](https://arxiv.org/html/2612.14803v1), 9 Dec 2026, run by a competitor of all of them |
| Open VN English, read group: LibriSpeech clean, other, FLEURS en (WER) | 3.48 | 3.17 | 2.36 | 5.41 | – | [Open VN report, Tables 9 and 21](https://arxiv.org/html/2612.14803v1) |
| Open VN English, conversation group (WER) | 16.98 | 15.46 | 14.47 | 18.97 | – | same |
| Open VN English, accent group (WER) | 12.50 | 13.59 | 11.80 | 18.16 | – | same |
| Open VN English, domain group (WER) | 9.91 | 10.21 | 9.05 | 15.74 | – | same |
| AMI-SDM, far-field single microphone, official utterances (WER) | 35.32 | 29.64 | 27.99 | 31.17 | – | same |
| MMCSG far (smart-glasses conversation partner) (WER) | 21.83 | 20.95 | 21.71 | 26.62 | – | same |
| Open VN Chinese, any group | **not run** | read 3.04, conversation 14.98, mixed zh-en 9.00, macro 10.50 | 2.38, 13.85, 7.51, 9.36 | 4.31, 16.24, 9.38, 11.55 | 1.82, 11.11, 6.93, 8.00 | [Open VN report, Tables 9 and 20](https://arxiv.org/html/2612.14803v1) |

- Open VN conditions: every model decodes windows of at most 30 s (longer recordings are cut at a low-energy point and re-joined); English uses the Whisper normaliser; Chinese uses Fun-ASR's mixed zh-en normalisation; MOSS-TD is listed as "909M, offline"; AMI-SDM is the `edinburghcstr/ami` sdm test set, 11,641 utterances, 8.54 h. The SenseVoice-Small per-group values come from a slightly earlier snapshot whose macro differs by 0.07 — [Open VN report, §4, Tables 21 and 23](https://arxiv.org/html/2612.14803v1)
- MOSS-TD appears in that report's English tables only (Tables 8, 9, 18). The report gives no reason for leaving it out of the 38 Chinese configurations — [Open VN report](https://arxiv.org/html/2612.14803v1)

**The four places the assignment asked to check**
- **MOSS-Audio report, Table 5** (same lab as MOSS-TD, Jun 2026). Columns: Paraformer-Large, GLM-ASR-Nano, Fun-ASR-Nano, SenseVoice-Small, Kimi-Audio-7B-Instruct, Audio Flamingo Next, Qwen2.5-Omni-3B and 7B, Qwen3-Omni-Instruct, MOSS-Audio-4B and 8B. **MOSS-TD, FireRedASR2 and Qwen3-ASR are not columns.** SenseVoice-Small rows: AISHELL-1 3.23, AISHELL-4 24.06, WenetSpeech test-meeting 8.35, CS-Dialogue 12.81, TALCS 10.52, ASCEND 18.38 — [arXiv 2606.01802v3, Table 5](https://arxiv.org/html/2606.01802v3)
- The MOSS-Audio report does not describe how AISHELL-4 or AliMeeting were prepared (split, channel, per-utterance or whole session) and gives no text normalisation; it says only that CER is reported. AISHELL-4 is its "multi-speaker" dimension and AliMeeting (Test_Ali_far | Test_Ali_near) its far/near dimension — [arXiv 2606.01802v3, ASR evaluation and Appendix A.3](https://arxiv.org/html/2606.01802v3). The MOSS-TD paper scores whole 38-minute sessions on the averaged far-field channels — [paper v7](https://arxiv.org/pdf/2601.01554v7)
- **Qwen-Audio-3.1-ASR report, Table 7** (speaker-labelled transcription; all sets cut into about 4-minute pieces "to mitigate inference instability"; rows without an asterisk were run by the report's authors; DER / WER / cpWER) — [arXiv 2610.28711, Table 7](https://arxiv.org/pdf/2610.28711)

| System | AISHELL-4 | AliMeeting-test | MLC-SLM | MagicData-RAMC |
|---|---|---|---|---|
| MOSS-Transcribe-Diarize (size not stated) | 4.20 / 14.33 / 15.23 | 3.38 / 19.47 / 17.23 | 3.20 / 11.71 / 14.06 | 4.79 / 10.88 / 14.00 |
| Muse-Voice-Transcribe-1.0 (Meta) | 3.04 / 17.78 / 19.04 | 6.16 / 26.93 / 27.97 | 3.48 / 12.64 / 14.60 | 4.55 / 12.55 / 15.47 |
| Gemini-3.5-Transcribe | 13.99 / 24.38 / 36.39 | 21.84 / 33.18 / 45.16 | 12.71 / 14.47 / 23.05 | 11.44 / 15.29 / 25.32 |
| Mai-Transcribe-2 (Microsoft) | 5.96 / 14.92 / 22.25 | 8.52 / 23.83 / 27.65 | 7.01 / 12.26 / 15.63 | 5.42 / 11.99 / 14.98 |
| Fun-ASR-API (cascade: recogniser then diarizer) | 8.45 / 17.08 / 21.22 | 9.03 / 25.37 / 34.68 | 6.17 / 29.26 / 33.83 | 5.37 / 11.52 / 20.42 |
| VibeVoice-ASR* (copied from its report) | – / – / 24.99 | – / – / 29.33 | – / – / 14.81 | – |
| SoulX-Transcriber* (copied from its report) | – / 14.49 / 17.82 | – / 16.22 / 16.99 | – | – |
| Qwen-Audio-3.1-ASR | 3.26 / 13.02 / 15.02 | 2.11 / 17.23 / 15.78 | 1.80 / 9.89 / 12.35 | 3.08 / 10.21 / 13.32 |
| Qwen-Audio-3.1-ASR-Next | 2.70 / 12.03 / 13.51 | 2.15 / 13.89 / 12.04 | 1.78 / 10.32 / 12.60 | 3.18 / 10.50 / 13.58 |

- That table has **no AMI column** and **no row that uses Qwen3-ASR or FireRedASR2 as the recogniser** — [arXiv 2610.28711, Table 7](https://arxiv.org/pdf/2610.28711)
- The same report's plain-recognition table (Table 2, "published results" panel) lists FireRedASR2-LLM (AISHELL-1 0.64, AISHELL-2 2.15, WenetSpeech test_net 4.44) and Qwen3-ASR-1.7B (AISHELL-2 2.71, FLEURS zh 2.41, FLEURS en 3.35, LibriSpeech 1.63 / 3.38, WenetSpeech test_net 4.97), but not MOSS-TD — [arXiv 2610.28711, Table 2](https://arxiv.org/pdf/2610.28711)
- **Open VN report**: covered in the table above. It is the only source with MOSS-TD and SenseVoice-Small in one table (English), and the only one with FireRedASR2-AED beside the Qwen models (Chinese) — [arXiv 2612.14803](https://arxiv.org/html/2612.14803v1)
- **MLC-SLM 2026 (second challenge, Interspeech 2026)**: Task 1 results, average tcpMER on the evaluation set: 1st "MOSS Transcribe Diarize" 14.93; 2nd a cascade (DiariZen + Qwen3-Omni-30B + Qwen3-ASR) 15.41; 3rd VibeVoice-ASR fine-tuned 15.84; 4th DiariZen + Qwen3-ASR-1.7B + a 27B correction model 16.27; 6th and 7th VAD + speaker clustering + Qwen3-ASR-1.7B 17.97 and 18.44 — [challenge summary, Table 1](https://arxiv.org/html/2609.27514)
- The winning MOSS system is described as "a Whisper-large-v3 encoder, an acoustic adaptor, and Qwen3-8B", trained in three stages and adapted to the challenge data. That is not the open 0.9B model, whose README gives a Whisper-Medium encoder configuration and a Qwen3-0.6B-style decoder — [challenge summary, §5.1](https://arxiv.org/html/2609.27514), [GitHub README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize)
- The challenge data are two-speaker conversations in 14 languages (English in five accents; Tagalog, Urdu and Turkish new this year); character scoring is used for Japanese, Korean and Thai only, and every ranked system was trained or adapted for the challenge (fine-tuning or LoRA is listed for each) — [challenge summary](https://arxiv.org/html/2609.27514)

**Cross-source reference points for the two PC engines (different runs; not same-table)**
- FireRedASR2-AED, vendor: AISHELL-1 0.57, AISHELL-2 2.51, WenetSpeech test_net 4.57, test_meeting 4.53; no English number published — [FireRedASR2S README](https://github.com/FireRedTeam/FireRedASR2S), as recorded in the [sibling note](baseline_models_and_error_rates.md) (not re-fetched today)
- SenseVoice-Small: AISHELL-1 2.96 (vendor) and 3.23 (MOSS-Audio's run); LibriSpeech 3.15 / 7.18 (vendor) — [SenseVoice paper](https://arxiv.org/html/2407.04051) as recorded in the [sibling note](baseline_models_and_error_rates.md), [arXiv 2606.01802v3](https://arxiv.org/html/2606.01802v3)
- How far two sources differ on the same model: Qwen3-ASR-1.7B on AISHELL-1 is 1.51 on the leaderboard and 1.48 in FireRed's report; Whisper large-v3 on AISHELL-1 is 5.40 on the leaderboard and 5.14 in the SenseVoice paper. On LibriSpeech the leaderboard is far more lenient: Qwen3-ASR-1.7B scores 1.26 / 2.94 there against the vendor's 1.63 / 3.38 — [Open ASR Leaderboard](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard), [sibling note](baseline_models_and_error_rates.md), [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B)
- The vendor's AISHELL-4 CER for MOSS-TD (14.84, whole sessions) and the Qwen team's run (14.33, 4-minute pieces) agree within 4 %. On AliMeeting they do not: 24.86 (vendor) against 19.47 (Qwen team) — [HF card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize), [arXiv 2610.28711](https://arxiv.org/pdf/2610.28711)

### Inferences
Judged against the 10 % band proposed in the sibling note, per current model:

| Compared with | Chinese | English | Verdict |
|---|---|---|---|
| Qwen3-ASR-0.6B, full precision (phone re-transcription family) | Read speech: 15–24 % more errors (same table). Far-field and mixed: no data. | Averages within 5 % (same table). Far-field utterances (AMI-SDM): 19 % more errors. | English about the same; Chinese read speech outside the band. |
| SenseVoice-Small, full precision (PC fast tier) | AISHELL-1 2.59 against 2.96–3.23 from other runs: about 12–20 % fewer errors, but not same-table. | 23 % fewer errors on the 27-set macro, 36 % fewer on read speech (same table). AMI-SDM: 13 % more errors. | Meets the band, and is better on most English, except far-field English cut into utterances. |
| FireRedASR2-AED (archive engine, the reference that matters) | No same-table number. AISHELL-1 across sources: 2.59 against 0.57, about 4.5 times the errors. Indirectly: FireRedASR2-AED beats Qwen3-ASR-0.6B by 40 % on read Chinese and 26 % on conversation in Open VN, and MOSS-TD is 15–24 % behind Qwen3-ASR-0.6B on read Chinese. | FireRedASR2-AED has no English number; nothing can be said. | Cannot be shown to meet the band. On clean Chinese the evidence says it does not. |

- So no single model can today be said to keep Chinese error rates "about the same" as the archive text. The GPU option is supported by evidence as a source of labels, not as a replacement for FireRedASR2-AED's text. Whether its text is better on far-field household audio is an open question that only a local test can settle.
- MOSS-TD looks much better when it hears a whole session than when it gets pre-cut utterances. On AMI-SDM its plain WER on official utterances is 35.32 (Open VN), yet an independent session-level test gives it 21.84 % even with speaker errors counted (the SSC paper, quoted in the [sibling note](joint_speaker_attributed_asr.md)). Scoring differs between the two, but the direction matters for design: AAC's re-pass feeds sentence-sized windows, the regime where MOSS-TD is weakest.
- The "MLC-SLM winner" line on the model card describes a system with an 8B decoder. It is evidence about the method and about the closed larger models, not about the open 0.9B weights. That challenge also appears to contain no Mandarin: character scoring is listed for Japanese, Korean and Thai only.
- In the Qwen team's table MOSS-TD's plain error on Chinese meetings (AISHELL-4 14.33, AliMeeting 19.47) is lower than a recogniser-plus-diarizer cascade from the Fun-ASR API (17.08, 25.37). This supports the earlier note's point that on session-level multi-speaker Chinese a joint model can transcribe better than a cut-then-recognise pipeline; it still does not involve FireRedASR2-AED.

### Gaps
- No table with MOSS-TD and FireRedASR2-AED (or FireRedASR v1) on any set, in any language.
- No table with MOSS-TD and any current AAC model on AISHELL-4, AliMeeting, WenetSpeech test_meeting or any other far-field or conversational Chinese set.
- No table with MOSS-TD on a zh-en mixed set.
- Open VN's Chinese per-set values for the baselines are not printed (group averages only), and MOSS-TD is not in its Chinese tables at all.
- All same-table results are for full-precision models on a GPU, not for AAC's int8 / Q8_0 builds.

## 4. MS-Bench and the SSC paper: which MOSS-TD size, any split by language, which Qwen3-ASR pipeline, any speaker-ignored error rates?

### Takeaway
Neither paper states the MOSS-TD size it ran, and neither adds a plain per-language comparison. MS-Bench gives overall figures only and does not say which Qwen3-ASR size or cutting method its pipeline used; the SSC paper reports only speaker-attributed scores and never scores the unmodified Qwen3-ASR-0.6B.

### Cited Findings

**MS-Bench (arXiv 2610.25824)**
- It evaluates two MOSS systems: "MOSS-Transcribe-Diarize-Pro" (cited by its web page) and "MOSS-Transcribe-Diarize" (cited by the technical report). No size, framework or precision is given for either — [MS-Bench](https://arxiv.org/html/2610.25824)
- Table 1 gives one overall row per system (DER, cpWER, tcpWER, WER, excluded units). Table 2 gives differences and correlations by overlap, speaker similarity, acoustic quality, turn interval and speaker number. **There is no split by language and no split by scenario** — [MS-Bench, Tables 1–2](https://arxiv.org/html/2610.25824)
- The pipeline is described in one phrase: "a cascaded system using pyannote speaker-diarization-community-1 followed by Qwen3-ASR". The Qwen3-ASR size and the way audio is cut for it are not stated — [MS-Bench](https://arxiv.org/html/2610.25824)
- Inputs: recordings are kept whole where the system allows; MOSS systems get pieces of at most 90 minutes, VibeVoice-ASR 60 minutes, SoulX-Transcriber 5 minutes; "the remaining systems process the original recordings without chunking" — [MS-Bench](https://arxiv.org/html/2610.25824)
- Scoring: DER with a 0.5 s collar, tcpWER with a 5 s collar, plus speaker-ignored WER; no text normalisation is described — [MS-Bench](https://arxiv.org/html/2610.25824)
- Plain WER, whole benchmark: MOSS-TD-Pro 22.49, MOSS-TD 25.02, pyannote + Qwen3-ASR 34.96. Word errors dominate for every system (19.27–38.17 points) over segmentation errors (1.32–6.02); the Pro model's gain over the open one is in word errors (23.48 → 19.27) — [MS-Bench, Table 1 and Figure 2](https://arxiv.org/html/2610.25824)

**SSC paper (arXiv 2611.16371v2)**
- MOSS-TD is cited by its technical report only; no size, framework or window length is given. The paper notes that MOSS-TD "uses no external prior" and, on MISP-Meeting, "uses the full recording" — [SSC, Table V notes](https://arxiv.org/html/2611.16371v2)
- Every system comparison uses cpER, tcpER or DER. **No speaker-ignored CER or WER is reported for MOSS-TD, for the base Qwen3-ASR-0.6B, or for any other system** — [SSC](https://arxiv.org/html/2611.16371v2)
- The unmodified Qwen3-ASR-0.6B is never scored. The nearest row is a fine-tuned Qwen3-ASR-0.6B given perfect diarization ("STNO FDDT"), cpER: AliMeeting 17.92, AISHELL-4 13.20, AMI-SDM 18.35, NOTSOFAR-1 21.36 — [SSC, Table II](https://arxiv.org/html/2611.16371v2)
- Protocol: single far-field channel (channel 0 for AliMeeting and AISHELL-4, SDM for AMI), session-level scoring, 30 s windows for the target-speaker systems, characters for Chinese and words for English, DER collar 0.25 s — [SSC, experimental setup](https://arxiv.org/html/2611.16371v2)

### Inferences
- The MS-Bench row named "MOSS-Transcribe-Diarize" (no "Pro", zero API rejections) is almost certainly the open 0.9B weights, since that is the only open MOSS-TD model; the same reasoning applies to the SSC paper. Neither paper says so.
- MS-Bench's pipeline row cannot be read as "what Qwen3-ASR does with labels added": size and cutting are unknown, and it ran on whole recordings up to 159 minutes.
- The fine-tuned Qwen3-ASR-0.6B with perfect diarization (AISHELL-4 cpER 13.20) lands at the level of MOSS-TD's independent score there (13.80). It shows that the 0.6B recogniser is not the limit on Chinese meetings; it is not a result for the released Qwen3-ASR.

### Gaps
- No per-language WER or cpWER from MS-Bench.
- No plain CER/WER for MOSS-TD or Qwen3-ASR on AISHELL-4, AliMeeting or AMI-SDM from the SSC paper.

## 5. Speaker-Reasoner and TagSpeech: size, languages, licence, weights, error rates, hardware

### Takeaway
Neither is a practical candidate. Speaker-Reasoner has open weights with a Chinese-English checkpoint, but it is a 31.7-billion-parameter model built on Qwen3-Omni-30B, with no licence declared for the weights and vendor-only numbers. TagSpeech is two separate single-language research checkpoints on a 7B language model, trained on about 65 and 103 hours, with far-field error rates of 25–32 % and no ability to handle the other language.

### Cited Findings

**Speaker-Reasoner (ASLP@NPU and partners; paper 3 Apr 2026)**
- Built from Qwen3-Omni: its audio encoder, a 2-layer projector and the "Thinker" decoder, "a 30B-parameter multimodal LLM ... that activates 3B parameters per forward pass", adapted with LoRA — [paper, §2.1 and §3.1](https://arxiv.org/html/2604.03074)
- It works in several turns: a first pass summarises speakers, then the model picks time windows and transcribes them, keeping a per-speaker cache of earlier audio for long recordings — [paper, §2.2–2.3](https://arxiv.org/html/2604.03074)
- Two checkpoints are on Hugging Face, both created 24 Apr 2026, both 31,719,205,488 parameters in BF16: `ASLP-lab/Speaker-Reasoner` (Chinese) and `ASLP-lab/Speaker-Reasoner-4194h` (Chinese and English, trained on 4,194 hours). Not gated — [HF Speaker-Reasoner](https://huggingface.co/ASLP-lab/Speaker-Reasoner), [HF Speaker-Reasoner-4194h](https://huggingface.co/ASLP-lab/Speaker-Reasoner-4194h), [GitHub README](https://github.com/ASLP-lab/Speaker-Reasoner)
- Licence: the repository says its **code** is Apache-2.0. The model cards declare no licence for the weights — [GitHub README](https://github.com/ASLP-lab/Speaker-Reasoner), [HF Speaker-Reasoner-4194h](https://huggingface.co/ASLP-lab/Speaker-Reasoner-4194h)
- Running it needs a custom branch of vLLM built from source; training code is "coming soon"; no GPU or memory requirement is given. The 7B variants in the paper are not among the released checkpoints — [GitHub README](https://github.com/ASLP-lab/Speaker-Reasoner)
- Paper results (vendor), first microphone channel, recordings cut into 40–50 s pieces: AISHELL-4 Eval CER 13.83, cpCER 14.73, DER 5.26; AliMeeting far CER 20.57, cpCER 20.43, DER 7.34. Same table: Qwen3-Omni-30B zero-shot CER 14.46 / 25.40; VibeVoice-ASR 22.30 / 34.67; a pyannote 3.1 + Paraformer pipeline 19.18 / 30.15 — [paper, Table 1](https://arxiv.org/html/2604.03074)
- On whole AISHELL-4 recordings without cutting it is worse than a hosted model: DER 21.60, cpCER 36.20 against Gemini-2.5-Pro's 15.32 and 31.59 — [paper, Table 2](https://arxiv.org/html/2604.03074)
- README results for the 4,194-hour checkpoint (vendor), WER / cpWER / DER: AISHELL-4 Eval 7.13 / 8.14 / 3.38; AliMeeting far 19.72 / 19.92 / 6.70; AMI-SDM 23.29 / 25.16 / 13.56; MLC-SLM Eval-1 9.17 / 11.74 / 4.76; Eval-2 8.54 / 11.76 / 4.35; in-house video set, Chinese part 6.50 / 25.81 / 16.68, English part 4.42 / 16.31 / 7.58. VibeVoice-ASR in the same table: AISHELL-4 22.19 / 26.16, AliMeeting far 34.31 / 39.92, AMI-SDM 30.53 / 35.86 — [GitHub README](https://github.com/ASLP-lab/Speaker-Reasoner)
- No AISHELL-1, WenetSpeech, LibriSpeech or code-switching number is published for it — [paper](https://arxiv.org/html/2604.03074), [GitHub README](https://github.com/ASLP-lab/Speaker-Reasoner)

**TagSpeech (paper Jan 2026; code in the Auden repository)**
- Design: a frozen Qwen2.5-7B-Instruct language model, two Zipformer encoders of about 156 M parameters each (one for words, one for voices), and two projectors that are the only trained parts (47.72 M parameters) — [paper, method section and implementation appendix](https://arxiv.org/html/2601.06896)
- Two checkpoints, each for one language: `AudenAI/TagSpeech-AMI` (English) and `AudenAI/TagSpeech-Alimeeting` (Mandarin), created 18 Jan 2026, Apache-2.0, base model Qwen2.5-7B-Instruct — [HF TagSpeech-AMI](https://huggingface.co/AudenAI/TagSpeech-AMI), [HF TagSpeech-Alimeeting](https://huggingface.co/AudenAI/TagSpeech-Alimeeting), [Auden repository](https://github.com/AudenAI/Auden/tree/main/examples/tagspeech)
- "All models are trained and evaluated within each dataset"; training data are 65 hours (AMI) and 103 hours (AliMeeting) — [paper, experimental setup and Limitations](https://arxiv.org/html/2601.06896)
- Results (vendor), far-field single channel, utterances of 0.5–80 s: AMI-SDM DER 24.84, cpWER 42.55, speaker-ignored WER 31.62, 1.27 % of outputs unusable; AliMeeting far DER 22.13, cpCER 33.84, speaker-ignored CER 25.42, 3.04 % unusable. In the same table pyannote 3.1 + Whisper large-v3 scores speaker-ignored 35.95 / 39.55 — [paper, Table 2](https://arxiv.org/html/2601.06896)
- Across languages it fails: the English checkpoint on Mandarin audio and the reverse both give cpWER over 100 %, because "the model generates hypotheses exclusively in the training language" — [paper, Appendix A.4, Table 8](https://arxiv.org/html/2601.06896)
- An outside test (by the Speaker-Reasoner authors, a competing system) puts TagSpeech-Alimeeting at CER 35.70 / cpCER 53.44 on AISHELL-4 Eval and 47.11 / 68.74 on AliMeeting far — [Speaker-Reasoner paper, Table 1](https://arxiv.org/html/2604.03074)
- Hardware: experiments ran on one H200 or A100 GPU; the authors list slow autoregressive inference as a limitation — [paper, implementation appendix and Limitations](https://arxiv.org/html/2601.06896)

### Inferences
- Speaker-Reasoner's weights alone are about 63 GB in BF16 (31.7 billion values at 2 bytes each). That needs a data-centre GPU or several large cards; it is out of reach for the home PC and for an ordinary owned GPU machine, and its unlicensed weights are a second obstacle.
- Speaker-Reasoner's 4,194-hour checkpoint claims a plain error of 7.13 % on "AISHELL4-Eval", half of what the paper's own model and every other system score on AISHELL-4 (13–15 %). The evaluation set is the authors' own cut and the result is vendor-only; treat it as unverified.
- TagSpeech fails the basic requirement (Chinese and English in one model) and its plain error on far-field speech (25–32 %) is far above the current models' level. It is a research demonstration, not a candidate.
- After this check, the list of practical one-model candidates is unchanged: MOSS-TD 0.9B for a GPU the user owns, VibeVoice-ASR as the large alternative.

### Gaps
- No independent test of Speaker-Reasoner was found.
- No memory or speed figure for Speaker-Reasoner inference.
- TagSpeech's AMI and AliMeeting figures exclude about 5 % of speech (very short and very long utterances), so they are not comparable with session-level scores elsewhere.

## 6. Is there an accuracy figure on a full test set for the quantised MOSS-TD builds?

### Takeaway
No. Every quantised build found (GGUF q8 to q4, LiteRT int8 and int4, a 2.9-bit package, a Core ML int8 build) reports only agreement with the full-precision model on one to three clips, or error rates on small samples of 10–80 utterances per set. None has a full-test-set CER or WER, and none has a Chinese figure beyond a 30-utterance sample.

### Cited Findings
- **GGUF (moss-transcribe.cpp)**: each file was "verified end-to-end against the reference on the JFK sample", one 11-second English clip. f16, q8_0, q6_k, q5_k, q5_0: byte-identical transcript; q4_k and q4_0: word-identical with one timestamp off by 0.02 s or 0.07 s. No WER or CER on any test set — [GGUF card](https://huggingface.co/mudler/moss-transcribe.cpp-gguf)
- **LiteRT port**: text agreement with a pinned f32 reference on its validation clips: q8 on a 90 s Chinese clip 99.80 % of the full output and 100 % of the text; q8 on the JFK clip 98.76 % / 100 %; int4 on the 90 s Chinese clip 95.45 % / 98.99 %; int4 on JFK 98.76 % / 100 %. The f32 port is byte-identical to the original on three clips (11 s, 300 s English, 318 s Chinese). No test-set error rate — [LiteRT card](https://huggingface.co/Luigi/moss-transcribe-diarize-litert)
- The same card reports that the first int4 decoder produced a looping English hallucination on a silent tail, fixed in a retrained decoder — [LiteRT card](https://huggingface.co/Luigi/moss-transcribe-diarize-litert)
- **2.9-bit package (316 MiB)**: "16 datasets, 553 utterances" in total. Against the BF16 original on the same samples: LibriSpeech test-clean 3.48 % against 0.92 %; AISHELL test 2.71 % against 1.50 %; noisy LibriSpeech 3.17 % against 1.33 %. FLEURS, 30 utterances per language: English 9.64 % WER, Chinese 11.12 % CER. AliMeeting sample: 21.86 % cpWER. The card says "Clean single-speaker accuracy is measurably worse than the BF16 original" — [TinyMOSS-Diarize card](https://huggingface.co/yongyizang/TinyMOSS-Diarize)
- **Core ML int8 build** (FP16 audio part, int8 decoder, 1.19 GiB): 80 English samples, WER 8.32, same text as FP32 on 77 of 80; German, French and Arabic, 10 clips each; no Chinese clip. Its fixed 1,024-token cache covers "at most about 1.4 minutes of raw audio", and the card says this "does not establish the upstream 90-minute claim for this deployment format" — [Core ML INT8 card](https://huggingface.co/aufklarer/MOSS-Transcribe-Diarize-0.9B-CoreML-INT8)
- The only full-test-set figures for MOSS-TD are for the full-precision checkpoint on a GPU (sections 1–3) — [Open ASR Leaderboard](https://huggingface.co/spaces/hf-audio/open_asr_leaderboard), [Open VN report](https://arxiv.org/html/2612.14803v1)

### Inferences
- For 8-bit builds the clip-level evidence (identical text on the clips tried) suggests little loss, which matches what was found earlier for Qwen3-ASR-0.6B at Q8_0. It is still a handful of clips, with one Chinese clip of 90 seconds.
- Around 4 bits, the 90 s Chinese clip already differs in about 1 % of its text, and at 2.9 bits the error roughly doubles to quadruples on clean speech. A small build for the CPU or the phone would therefore sit further from the current models than the full-precision figures in sections 1–3 suggest.
- Any decision to run a quantised MOSS-TD needs its own measurement on Chinese; no published number can stand in for it.

### Gaps
- No full-test-set CER or WER for any quantised MOSS-TD build, in Chinese or English.
- No quantised-build result at all on far-field, multi-speaker or mixed zh-en audio (the one AliMeeting figure is a sample of unknown size at 2.9 bits, speaker-attributed only).
