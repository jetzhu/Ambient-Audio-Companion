# Joint speaker-attributed ASR: single models and tightly joined systems that output "who said what"

Researched 2026-12-24 from public web pages only. Nothing was downloaded, installed or run. Numbers taken from the earlier in-repo study (`reports/ASR models for this PC.md`) are marked "earlier study" and were not re-fetched today.

Metrics used below:
- **CER / WER**: plain character / word error rate, speakers ignored.
- **cpCER / cpWER**: the same, but each word must also be given to the right speaker. **Δcp** = cpCER − CER, the cost of speaker mistakes.
- **tcpWER**: cpWER that also requires roughly correct times (usually a 5 s collar).
- **DER**: diarization error rate (who spoke when, words ignored).
- **RTF**: processing time / audio length.
- "Vendor" = the model's maker reports it. "Independent" = someone else ran it.

Models in use today (confirmed in the repo): PC = SenseVoice-Small int8 (live requests) and FireRedASR2-AED int8 (archive re-pass), both in `speech/speech.toml.example`; phone = streaming sherpa-onnx zipformer (live) and Qwen3-ASR-0.6B Q8_0 GGUF (re-transcription, `ModelManager.kt`). The repo has only a reserved `speakerId` column and a reserved `speaker` field in the speech-service result (`docs/requirements.md` STT-8, `docs/speech-service-design.md`).

## 1. Which open models transcribe and assign speakers, and is each one model or a pipeline?

### Takeaway
Three open-weight families do it in **one model** and cover both Chinese and English: MOSS-Transcribe-Diarize 0.9B (Apache-2.0, July 2026), Microsoft VibeVoice-ASR 7B and its streaming versions (MIT, January and September 2026), and SoulX-Transcriber 35B (Apache-2.0, June 2026). DiCoW and NVIDIA Multitalker Parakeet are **two-model systems** (a diarizer feeds the recogniser). FunASR, FireRedASR2S, Qwen3-ASR and WhisperX are **pipelines or have no speaker output at all**.

### Cited Findings

**One model (joint)**
- **MOSS-Transcribe-Diarize 0.9B** (OpenMOSS / MOSI.AI). Opened 2026-07-09; Apache-2.0; one pass gives `[start][Sxx]text[end]`; the card states it won the 2nd MLC-SLM Challenge (INTERSPEECH 2026, 14 languages) on 2026-07-14. A stronger "Pro" version is closed (online playground only) — [HF card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize), [GitHub README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize)
- MOSS architecture: Whisper-Medium encoder configuration, 4x temporal merge + MLP adaptor, Qwen3-0.6B-style decoder — [GitHub README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize)
- The Fun-ASR README itself now points to MOSS-Transcribe-Diarize as the one-pass option for anonymous speaker labels — [Fun-ASR README](https://github.com/FunAudioLLM/Fun-ASR)
- **VibeVoice-ASR** (Microsoft). "7B" in its name; an independent paper counts about 9B parameters. One pass gives who / when / what for up to 60 minutes; hotwords supported; MIT licence; technical report arXiv 2601.18184 (January 2026) — [Microsoft docs](https://raw.githubusercontent.com/microsoft/VibeVoice/refs/heads/main/docs/vibevoice-asr.md), [Murmur paper](https://arxiv.org/html/2606.01483v1)
- The Murmur authors (University of Washington, 2026-05-31) wrote that VibeVoice-ASR was the only open model they found that outputs timestamps and speaker labels in one pass. That was before MOSS and SoulX were opened — [Murmur](https://arxiv.org/html/2606.01483v1)
- **VibeVoice-ASR-Streaming** 1.5B and 7B (2026-09-02). Streaming speaker-attributed ASR with no separate diarizer; the authors state they release both weights and inference code; released checkpoints target recordings up to 8 minutes; trained and evaluated on ten languages — [arXiv 2609.02812](https://arxiv.org/html/2609.02812v2)
- **SoulX-Transcriber** (Soul AI Lab, paper 2026-06-01). Built on Qwen3-Omni-30B-A3B-Instruct, 35B parameters, Apache-2.0, outputs timestamps + speaker labels + text; evaluated on Chinese and English meeting sets — [HF card](https://huggingface.co/Soul-AILab/SoulX-Transcriber), [arXiv 2606.02400](https://arxiv.org/abs/2606.02400)
- **Speaker-Reasoner** (ASLP@NPU, arXiv 2604.03074, April 2026). Timestamped speaker-attributed speech LLM; a search summary says two checkpoints are on Hugging Face and training code is "coming soon". I did not open the card — [paper](https://arxiv.org/pdf/2604.03074), [demo page](https://aslp-lab.github.io/Speaker-Reasoner-Demo/)
- **TagSpeech** (arXiv 2601.06896, January 2026). End-to-end multi-speaker ASR + diarization; authors say code and model are in the AudenAI/Auden repository. Not examined further — [arXiv](https://arxiv.org/abs/2601.06896)
- **SPARC** (Amazon AGI, arXiv 2612.38703, 2026-12-23). Streaming speech-LLM on Qwen3-4B with online speaker enrolment; **English only**; the paper does not say weights or code are released — [arXiv](https://arxiv.org/html/2612.38703)
- **Qwen-Audio-3.1-ASR** (2026-10-20). Adds speaker-diarized transcription (labels, timestamps, text) in "certain variants"; the arXiv page does not say the weights are open, and the earlier study found the Qwen-Audio-3.x-ASR line to be API-only — [arXiv 2610.28711](https://arxiv.org/abs/2610.28711)
- Qwen3.8-Omni-Flash and Qwen3.5-omni appear in 2026 comparisons only as API / closed models — [SSC paper](https://arxiv.org/html/2611.16371v2), [SoulX card](https://huggingface.co/Soul-AILab/SoulX-Transcriber)

**Two models tightly joined (a diarizer conditions the recogniser)**
- **DiCoW v3.3** (BUT Speech@FIT). Whisper large-v3-turbo base, 0.9B, cc-by-4.0. It transcribes one target speaker at a time from 30 s of audio plus a diarization mask, so it needs a diarizer (DiariZen in its own scores). Successor: SE-DiCoW (arXiv 2601.19194) — [HF card](https://huggingface.co/BUT-FIT/DiCoW_v3_3)
- **NVIDIA Multitalker Parakeet Streaming 0.6B v1** + Streaming Sortformer (4 speakers). The card says the model "only takes the speaker diarization outputs as external information" and runs **one model instance per speaker**. Training and test data are English; NVIDIA Open Model License — [HF card](https://huggingface.co/nvidia/multitalker-parakeet-streaming-0.6b-v1)
- **SSC** (USTC + Ethereal Audio Lab, arXiv 2611.16371, v2 2026-12-17). Diarization-guided target-speaker ASR on Qwen3-ASR-0.6B (+1.46 M parameters) and on a 9B "FireRedAudio". Research only; no release statement — [arXiv](https://arxiv.org/html/2611.16371v2)

**Pipelines, or no speaker output**
- **FunASR**: fsmn-vad + Paraformer-zh (or SenseVoice / Fun-ASR-Nano) + cam++ + ct-punc; each sentence gets a speaker label from the separate CAM++ embedding model — [funasr/campplus card](https://huggingface.co/funasr/campplus)
- Fun-ASR-Nano and Fun-ASR-MLT-Nano "do not emit speaker labels by themselves"; in the composed pipeline the start/end values are VAD boundaries, not reliable character timestamps — [Fun-ASR README](https://github.com/FunAudioLLM/Fun-ASR)
- **FireRedASR2S** is ASR + VAD + language ID + punctuation. It has **no speaker diarization** — [arXiv 2603.10420](https://arxiv.org/html/2603.10420v1), [GitHub](https://github.com/FireRedTeam/FireRedASR2S)
- **Qwen3-ASR** (0.6B, 1.7B) does language ID, ASR and forced alignment, not diarization; community servers bolt on CAM++ — [Qwen3-ASR GitHub](https://github.com/QwenLM/Qwen3-ASR), [community server](https://github.com/Quantatirsk/qwen3-asr)
- **WhisperX** = Whisper large-v3 (faster-whisper) + wav2vec2 alignment + pyannote diarization — [Murmur](https://arxiv.org/html/2606.01483v1)

### Inferences
- For Chinese + English in one model with open weights and a permissive licence, the realistic candidates are MOSS-Transcribe-Diarize 0.9B (small) and VibeVoice-ASR (large). SoulX-Transcriber is too large to matter here (35B).
- Multitalker Parakeet fails the Chinese requirement. The public DiCoW v3.3 card lists English-only training data, so its Chinese use is unproven from the card.

### Gaps
- Speaker-Reasoner and TagSpeech: size, languages, licence and hardware were not checked (cards not opened).
- SpeakerLM (Alibaba, arXiv 2508.06372): no released weights found.
- Whether a Chinese-English DiCoW checkpoint is public. The SSC paper tests a "DiCoW (zh/en)" variant without naming a checkpoint, and one search summary says a DiCoW v3 was pre-trained on AMI, AISHELL-4, AliMeeting and NOTSOFAR-1, while the v3.3 card lists AMI, NOTSOFAR-1 and LibriMix only. These sources conflict.
- Licence of the VibeVoice-ASR-Streaming weights (the paper page shows only the paper's licence).
- CHiME-7/8 and NOTSOFAR challenge tables were not searched.

## 2. How accurate is each, plain and speaker-attributed, in Chinese and in English? Is the plain accuracy as good as FireRedASR2, SenseVoice or Qwen3-ASR?

### Takeaway
MOSS-Transcribe-Diarize 0.9B is the best open joint model in both independent tests found: about 14–15 % cpCER on Chinese meetings, but 22–27 % on English far-field meetings, where DiCoW is better. Its plain error rate on meeting audio looks at least as good as the models used now, but **no source compares it with FireRedASR2-AED or SenseVoice on the same data**, and it has no vendor numbers on AISHELL-1/2, WenetSpeech or LibriSpeech.

### Cited Findings

**Vendor tables**

| Model (source, date) | Test set | CER/WER | cpCER/cpWER | tcpWER | DER |
|---|---|---|---|---|---|
| MOSS-TD 0.9B ([card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize), July 2026) | AISHELL-4 (zh) | 14.84 | 15.83 | – | – |
| | AliMeeting (zh) | 24.86 | 22.17 | – | – |
| | Podcast (in-house) | 5.97 | 7.37 | – | – |
| | Movies (in-house) | 6.36 | 12.76 | – | – |
| MOSS-TD Pro, closed (same card) | AISHELL-4 / AliMeeting | 13.78 / 18.22 | 14.02 / 13.94 | – | – |
| VibeVoice-ASR ([docs](https://raw.githubusercontent.com/microsoft/VibeVoice/refs/heads/main/docs/vibevoice-asr.md), Jan 2026) | AISHELL-4 (zh) | 21.40 | 24.99 | 25.35 | 6.77 |
| | AliMeeting (zh) | 27.40 | 29.33 | 29.51 | 10.92 |
| | AMI-IHM (en) | 18.81 | 20.41 | 20.82 | 11.92 |
| | AMI-SDM (en, far-field) | 24.65 | 28.82 | 29.80 | 13.43 |
| | MLC-Challenge English | 7.99 | 11.48 | 13.02 | 4.28 |
| VibeVoice-ASR-Streaming 7B ([report](https://arxiv.org/html/2609.02812v2), Sept 2026) | AliMeeting / AISHELL-4 | 33.83 / 22.76 | 39.80 / 28.70 | – | – |
| | AMI-SDM / AMI-IHM | 29.81 / 19.83 | 39.01 / 27.48 | – | – |
| SoulX-Transcriber 35B ([card](https://huggingface.co/Soul-AILab/SoulX-Transcriber), June 2026), utterance-level | AISHELL-4 / AliMeeting / AMI-SDM | 14.16 / 13.07 / 25.55 | 13.90 / 13.61 / 32.78 | – | 2.89 / 5.39 / 11.67 |
| DiCoW v3.3 + DiariZen ([card](https://huggingface.co/BUT-FIT/DiCoW_v3_3)) | AMI-SDM / NOTSOFAR-1 small-SC (en) | – | – | 18.7 / 26.6 | – |
| Multitalker Parakeet + Streaming Sortformer v2 ([card](https://huggingface.co/nvidia/multitalker-parakeet-streaming-0.6b-v1)) | AMI-IHM / AMI-SDM / CH109 / Mixer 6 (en) | – | 21.26 / 37.44 / 15.81 / 23.81 | – | – |

- In MOSS's own table VibeVoice-ASR scores far worse on the in-house sets (Podcast cpCER 48.30, Movies 42.54), and Gemini 3 Pro scores 27.43 / 32.84 cpCER on AISHELL-4 / AliMeeting — [MOSS card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize)
- MOSS's AliMeeting cpCER (22.17) is lower than its CER (24.86), i.e. Δcp is negative. The card does not explain this, and does not say which AliMeeting split or channel is used — [MOSS card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize)
- The MOSS card lists Open ASR Leaderboard results: mean WER 5.17 (English), AMI WER 8.4, RTFx 294 — [MOSS card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize). Earlier study, same leaderboard: Qwen3-ASR-1.7B 5.76, Qwen3-ASR-0.6B 6.42, Whisper-large-v3 7.44 — [Open ASR Leaderboard paper](https://arxiv.org/html/2510.06961v4)
- VibeVoice-ASR-Streaming: five-set mean WER 24.66 / cpWER 31.55 for 7B, but 29.35 / 44.31 for 1.5B — [report](https://arxiv.org/html/2609.02812v2)
- Multitalker Parakeet in single-speaker mode: average WER 7.44 vs 7.16 for its base model; LibriSpeech test-clean 2.19 — [NVIDIA card](https://huggingface.co/nvidia/multitalker-parakeet-streaming-0.6b-v1)
- SE-DiCoW, quoted in another paper: tcpWER 15.3 on AMI IHM-Mix, 18.5 on AMI-SDM (5 s collar) — [SPARC](https://arxiv.org/html/2612.38703)
- Speaker-Reasoner: cpCER 20.43, DER 7.34 on AliMeeting far-field (from a search summary of the paper; not opened) — [arXiv 2604.03074](https://arxiv.org/pdf/2604.03074)
- BUT's DiCoW + DiariZen system was second in MLC-SLM 2025 Task 2 with micro-average tcpWER/CER 16.75 % — [arXiv 2506.13414](https://arxiv.org/html/2506.13414v1)

**Independent test 1: SSC paper (USTC, Dec 2026), single far-field channel, cpER / tcpER / DER** — [arXiv 2611.16371v2, Table V](https://arxiv.org/html/2611.16371v2)

| Test set | MOSS-TD (size not stated) | DiCoW (zh/en) + DiariZen | Qwen3.8-Omni-Flash (API) |
|---|---|---|---|
| AliMeeting (zh) | **15.20** / 15.39 / 6.21 | 20.32 / 20.68 / 4.34 | 21.74 / 23.04 / 11.33 |
| AISHELL-4 (zh) | **13.80** / 14.06 / 4.27 | 19.40 / 19.99 / 5.10 | 15.54 / 15.84 / 6.08 |
| AMI-SDM (en) | 21.84 / 22.77 / 15.02 | **16.31** / 17.03 / 8.87 | 29.32 / 32.25 / 34.08 |
| NOTSOFAR-1 (en) | 27.32 / 28.24 / 11.61 | **20.46** / 21.01 / 5.58 | 42.60 / 44.22 / 27.01 |
| MISP-Meeting (zh, unseen) | 17.62 / 17.96 / 4.82 | 23.33 / 24.08 / 5.37 | 21.51 / 21.93 / 10.76 |
| AISHELL-5 (zh, in-car, unseen) | 30.91 / 31.24 / 15.35 | 45.68 / 46.17 / 16.20 | 35.26 / 35.80 / 21.13 |
| DiPCo (en, dinner party, unseen) | 27.60 / 28.80 / 22.59 | 29.24 / 31.25 / 22.02 | n/a |

- The same paper's own research system reaches cpER 13.33 / 13.67 / 15.61 / 19.81 on the first four sets (macro 15.60 vs MOSS-TD 19.54 and DiCoW 19.12), using DiariZen diarization. It is not released — [SSC](https://arxiv.org/html/2611.16371v2)

**Independent test 2: MS-Bench (NPU, AISHELL, Magic Data and others; v3 2026-10-26).** 32.72 hours, mainly Chinese and English, 2–14 speakers, recordings 1.4–159 min, 21.87 % overlap; meetings, conversation, film/TV, podcasts, dinner parties, in-vehicle — [arXiv 2610.25824](https://arxiv.org/html/2610.25824)

| System | DER | cpWER | tcpWER | WER |
|---|---|---|---|---|
| MOSS-Transcribe-Diarize-Pro (API) | 10.96 | 21.95 | 22.81 | 22.49 |
| **MOSS-Transcribe-Diarize** (open) | 12.74 | 24.94 | 26.22 | 25.02 |
| Qwen3.8-Omni-Flash (API) | 17.97 | 29.43 | 32.59 | 27.86 |
| VibeVoice-ASR | 20.19 | 43.41 | 44.76 | 33.11 |
| pyannote community-1 + Qwen3-ASR (pipeline) | 17.35 | 43.25 | 46.54 | 34.96 |
| SoulX-Transcriber (5-min pieces) | 19.42 | 49.16 | 52.60 | 39.96 |
| Doubao-ASR 2.0 (API) | 39.52 | 55.37 | 62.07 | 38.20 |

**Independent test 3: Murmur (University of Washington, May 2026), AMI-IHM, English only** — [arXiv 2606.01483](https://arxiv.org/html/2606.01483v1)
- VibeVoice-ASR single pass: WER 19.21, DER 9.42, cpWER 24.84, tcpWER 25.68, after excluding 2 of 14 recordings that failed.
- WhisperX: WER 22.51, DER 23.62, cpWER 33.48, tcpWER 35.54.

**Plain accuracy of the models used now, for comparison (earlier study)**
- Same lab as MOSS-TD but a different report (MOSS-Audio, June 2026), plain CER: AISHELL-4 — SenseVoice-Small 24.06, Paraformer-Large 20.33, Fun-ASR-Nano 19.82, Qwen3-Omni 18.15; AliMeeting far-field — 37.01, 25.64, 27.21, 25.72 — [arXiv 2606.01802v3, Table 5](https://arxiv.org/html/2606.01802v3)
- FireRedASR2-AED: AISHELL-1 CER 0.57, WenetSpeech meeting 4.53 (vendor); no published far-field meeting number — [arXiv 2603.10420](https://arxiv.org/html/2603.10420v1)
- A third-party quantiser's small sample (553 utterances over 16 sets) gives the BF16 MOSS-TD original 1.50 % CER on "AISHELL test" and 0.92 % WER on LibriSpeech test-clean; its own 316 MiB quantised build gets 2.71 % and 3.48 % — [TinyMOSS-Diarize card](https://huggingface.co/yongyizang/TinyMOSS-Diarize)

### Inferences
- **Chinese:** MOSS-TD's independent cpCER (13.8–15.2 on AISHELL-4 / AliMeeting) is lower than the plain CER the earlier study found for SenseVoice-Small on the same corpora (24–37). Protocols differ, so this is not a measured win, but it makes "about the same as the current model" plausible for SenseVoice. Against FireRedASR2-AED nothing can be said.
- **English:** if the card's leaderboard figure (5.17) is right, MOSS-TD's plain English is at or above Qwen3-ASR level and well above SenseVoice-Small (LibriSpeech-other 7.18, vendor). On English far-field meetings it is weaker than DiCoW by 5–7 points.
- In MS-Bench the open joint model beats the pyannote + Qwen3-ASR pipeline on every column, including plain WER (25.02 vs 34.96). On hard multi-speaker audio, one joint model can transcribe better than a cut-then-recognise pipeline, not only label better.
- Vendor numbers travel badly: VibeVoice-ASR reports cpWER 20–29 on its own sets and gets 43.41 on MS-Bench; SoulX reports 13–17 and gets 49.16.
- Expect roughly 15–30 % speaker-attributed error on far-field audio from the best open model. A speaker label on a sentence will often be wrong when people overlap.

### Gaps
- No MOSS-TD numbers on AISHELL-1/2, WenetSpeech or LibriSpeech from the vendor; no same-table comparison with FireRedASR2-AED, SenseVoice-Small or Qwen3-ASR as plain recognisers.
- No speaker-attributed number exists for mixed Chinese-English speech for any model. No test has TV or radio in the background.
- No current published cpCER for the FunASR Paraformer/SenseVoice + CAM++ pipeline was found.
- MS-Bench gives no per-language split. The SSC paper does not state which MOSS-TD size it ran.
- Accuracy of the quantised CPU builds of MOSS-TD on real test sets (only parity on a few clips exists).

## 3. Chinese, English and mixed speech in one model? Long audio? Overlap? Anonymous labels or named people?

### Takeaway
MOSS-TD and VibeVoice-ASR take Chinese and English in one model and accept 60–90 minutes per pass on a GPU, but **every open joint model gives anonymous labels that are valid only inside one pass**. None can enrol a known person, and overlap is where all of them fail most.

### Cited Findings
- MOSS-TD: "50+" languages; labels such as S01, S02 are "relative to the input audio" and are not identities; the card mentions no enrolment — [MOSS card](https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize)
- MOSS-TD paper: 128k-token context, inputs up to 90 minutes — [arXiv 2601.01554](https://arxiv.org/abs/2601.01554)
- MOSS-TD README does not mention Chinese-English code-switching; a user reports English hotwords work worse than Chinese and English words often come out in capitals (issue #28) — [README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize), [issues](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize/issues)
- VibeVoice-ASR: over 50 languages, no language setting needed, code-switching claimed, 60 minutes within 64K tokens — [Microsoft docs](https://raw.githubusercontent.com/microsoft/VibeVoice/refs/heads/main/docs/vibevoice-asr.md)
- VibeVoice-ASR cannot process more than one hour in one pass (16 of 44 Earnings21 recordings excluded) — [Murmur](https://arxiv.org/html/2606.01483v1)
- VibeVoice-ASR-Streaming: recordings up to 480 s; "performance degrades when multiple speakers overlap for long periods" — [report](https://arxiv.org/html/2609.02812v2)
- Overlap, across seven systems: overlap ≥ 50 % raises word errors by 27.2–38.6 points and attribution errors by 4.2–19.1 points; only 31–63 % of overlapped speech goes to the right speaker — [MS-Bench](https://arxiv.org/html/2610.25824)
- Similar-sounding speakers cause more attribution confusion even without overlap; poorer audio mainly raises word errors and shortens the output in six of seven systems — [MS-Bench](https://arxiv.org/html/2610.25824)
- Decoding successive windows independently can give inconsistent speaker labels across a long meeting — [SSC](https://arxiv.org/html/2611.16371v2)
- The MOSS paper itself calls long-range speaker memory fragile, with identities drifting over many turns, especially for similar voices (from a search summary of v1) — [arXiv 2601.01554v1](https://arxiv.org/pdf/2601.01554v1)
- DiCoW: with more than two fully overlapping speakers it may fail to pick the target; quality depends heavily on the diarization fed in — [DiCoW card](https://huggingface.co/BUT-FIT/DiCoW_v3_3)
- SPARC keeps identity by online enrolment (it stores a 3–8 s reference per speaker from its own output), English only, and its long-form cpWER on AMI is still 28.9 / 40.9 (IHM-Mix / SDM); the authors blame speaker mislabelling — [SPARC](https://arxiv.org/html/2612.38703)

### Inferences
- To show a **name** (the owner, a family member, "visitor") the product must add its own step: cut audio by the model's timestamps, compute a voice embedding per label, and match it to enrolled voiceprints. No joint model does this.
- All-day audio must be cut into passes (minutes each). Labels restart in every pass, so the same matching step is also needed just to keep "speaker 1" stable across the day.
- A TV or radio voice will be given its own speaker label like any person; nothing in these models separates it.
- Mixed zh-en sentences are untested for speaker-attributed output. It is a claim (VibeVoice) or silence (MOSS), not a measured property.

### Gaps
- No open model with built-in enrolment of known people for Chinese + English was found.
- How well label-to-voiceprint matching works on short far-field sentences was outside this scope.

## 4. Size, memory, GPU need, speed, formats and licence

### Takeaway
Only MOSS-Transcribe-Diarize 0.9B is small enough to consider outside a GPU: it has GGUF and LiteRT ports, but published CPU speed (RTF 0.55–0.78 on 8 threads of a 20-core desktop, rising with length) puts it over real time on the 2-core home PC and far over on a phone. On an owned GPU it is fast (RTF 0.02–0.12 on an H100). Nothing here exists in sherpa-onnx.

### Cited Findings

| Model | Size | Licence | Hardware / speed (source) | Formats |
|---|---|---|---|---|
| MOSS-TD 0.9B | 0.9B; f16 1.8 GB | Apache-2.0 | Single H100, SGLang: RTF 0.061 (short clips) and 0.020 (long AISHELL-4) at concurrency 1; 0.092–0.124 at 16 ([README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize)) | Transformers, vLLM, SGLang; GGUF; LiteRT; MLX and CoreML conversions |
| VibeVoice-ASR | "7B" (≈ 9B) | MIT | H100: 370.7 s per AMI-IHM meeting, about 10× slower than WhisperX ([Murmur](https://arxiv.org/html/2606.01483v1)) | Transformers, vLLM |
| VibeVoice-ASR-Streaming 7B / 1.5B | 7B / 1.5B | not stated | A100 80 GB, vLLM bf16: RTF 0.073–0.104 (7B, 15-frame); 2.0 s latency ([report](https://arxiv.org/html/2609.02812v2)) | vLLM |
| SoulX-Transcriber | 35B | Apache-2.0 | vLLM-omni; VRAM not stated ([card](https://huggingface.co/Soul-AILab/SoulX-Transcriber)) | Transformers |
| DiCoW v3.3 (+ DiariZen) | 0.9B + diarizer | cc-by-4.0 | not stated ([card](https://huggingface.co/BUT-FIT/DiCoW_v3_3)) | Transformers |
| Multitalker Parakeet (+ Sortformer) | 0.6B per speaker + diarizer | NVIDIA Open Model License | CUDA examples only ([card](https://huggingface.co/nvidia/multitalker-parakeet-streaming-0.6b-v1)) | NeMo; unofficial int8 ONNX ([mirror](https://huggingface.co/Recogment/parakeet-multitalker-int8-onnx)) |

- **MOSS-TD on CPU (moss-transcribe.cpp, MIT):** 20-core x86, 8 threads, F32, warm: RTF 0.59 (11 s clip), 0.55 (44 s), 0.78 (132 s); PyTorch on the same CPU 0.96–1.23. RTF rises with clip length, and the author says neither engine "is suited to hour-long audio on CPU". 20 threads was slower than 8 — [BENCHMARK.md](https://github.com/mudler/moss-transcribe.cpp/blob/master/benchmarks/BENCHMARK.md)
- GGUF sizes: f16 1.8 GB, q8_0 942 MB, q6_k 733 MB, q5 619 MB, q4 511 MB. q8 to q5 gave byte-identical text on one 11 s clip; q4 word-identical. Quantised files ran 1.6–2.2× faster than F32 on that clip (wall time 3.6–5.0 s including load) — [GGUF card](https://huggingface.co/mudler/moss-transcribe.cpp-gguf)
- LiteRT port memory on x86, 90 s Chinese clip: C++ engine 2.08 GB (q8), 1.51 GB (int4); the Python interpreter path used 7.9 GB — [LiteRT card](https://huggingface.co/Luigi/moss-transcribe-diarize-litert)
- **MOSS-TD on a phone chip:** Exynos 1280, int4, 4 big-core threads: 398 ms per token (849 ms with 8 threads); fp16 on CPU can run out of memory on 8 GB Android devices — [LiteRT card](https://huggingface.co/Luigi/moss-transcribe-diarize-litert)
- 316 MiB packed build: Apple M4 MacBook Air took 18.2 s for a 10.4 s clip (peak 3,998 MiB); Raspberry Pi 5 took 142.7 s for a 5.2 s clip — [TinyMOSS card](https://huggingface.co/yongyizang/TinyMOSS-Diarize)
- MOSS-TD GPU memory: the README warns eager attention grows quadratically and "OOMs on long recordings"; users ask whether 16 GB VRAM is enough for 60 minutes (issue #53) and report CUDA out-of-memory (issue #55) — [README](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize), [issues](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize/issues)
- VibeVoice-ASR: a user post reports a 17.3 GB checkpoint download and a 4-bit conversion running on a 16 GB Mac (from a search summary; the page returned 403 to me) — [NVIDIA forum post](https://forums.developer.nvidia.com/t/vibevoice-asr-on-dgx-spark-a-59-minute-recording-in-one-pass-with-speakers-and-timestamps-no-chunking/385294)
- sherpa-onnx: no support for MOSS-TD, VibeVoice-ASR or a speaker-attributed recogniser was found; it lists speaker identification, verification and diarization as separate features. Multitalker Parakeet runs through the parakeet-rs Rust crate instead — [parakeet-rs](https://docs.rs/crate/parakeet-rs)
- This PC, measured 2026-12-12 at 2 threads (earlier study): FireRedASR2-AED int8 RTF 0.85–0.90, SenseVoice 0.072–0.078, faster-whisper large-v3-turbo 7.3 — `reports/ASR models for this PC.md` §9 (no URL; local measurement)

### Inferences
- **Home PC (i7-6600U, 2 cores):** an estimate, not a measurement. The published q8 run implies roughly RTF 0.23 on 8 modern threads for an 11 s clip; two 2015 laptop cores are several times slower, and RTF grows with clip length. Expect MOSS-TD at RTF 1 or worse here, slower than FireRedASR2-AED (0.85–0.90) and far over the 0.3–0.5 all-audio budget. It could only cover selected spans.
- **Phone:** at 398 ms per token a sentence of about 30 output tokens takes about 12 s. That is several times slower than real time; not usable for all-day audio on the Pixel 4 or the Samsung.
- **Owned GPU machine:** MOSS-TD is the practical choice (0.9B, H100 RTF 0.02–0.12). VibeVoice-ASR needs a card that holds a 17 GB model and is about 10× slower than a pipeline.
- DiCoW on this PC is ruled out by speed: its base model already measured RTF 7.3 here, and it runs once per speaker.
- All licences found allow local private use. NVIDIA's is the only non-standard one.

### Gaps
- No MOSS-TD timing on any 2-core x86 CPU, and no peak-memory figure for the GGUF runtime on long clips.
- No official VRAM figure for MOSS-TD or VibeVoice-ASR.
- DiariZen's licence was not checked today (some of its checkpoints may be non-commercial; unverified).

## 5. What do independent users report about hallucination, speaker confusion and stability?

### Takeaway
Both main joint models have documented failure loops on silence, noise and long inputs, and both lose text or speakers in ways a plain recogniser does not. MOSS-TD's reports are numerous and still open; VibeVoice-ASR fails outright on half of the far-field AMI meetings in one independent test.

### Cited Findings
- **MOSS-TD, open GitHub issues (26 open on 2026-12-24)** — [issue list](https://github.com/OpenMOSS/MOSS-Transcribe-Diarize/issues):
  - #63 (2026-11-01): short noise clips exhaust the token budget with speaker/timestamp loops.
  - #59 (2026-09-25): the model returns a full refusal sentence when the window is digital silence.
  - #61 (2026-09-29): the transcript collapses to one segment without markers when audio ends in near-silence.
  - #40 (2026-08-22): the speaker tag is sometimes missing on continuous single-speaker audio, collapsing the whole segment.
  - #60 (2026-09-25): sub-second utterances made one speaker become four identities.
  - #34, #26, #57 (July–Sept 2026): long audio is cut off or repeated; audio over 40 minutes ends early even with 131K context.
  - #51 (2026-08-31): timestamps inaccurate. #32: hotwords on non-speech audio produce wrong text.
- A phone port found the int4 MOSS decoder emitting a 1,185-character looping English hallucination on a silent tail; a retrained decoder fixed it — [LiteRT card](https://huggingface.co/Luigi/moss-transcribe-diarize-litert)
- The 316 MiB build: meeting rooms are the hardest case, AliMeeting timestamp error averages 6.22 s, and its decoder "does not infer or repair speaker identity" — [TinyMOSS card](https://huggingface.co/yongyizang/TinyMOSS-Diarize)
- MS-Bench excluded 15 units for MOSS-TD-Pro (3 API rejections, 12 invalid timestamps); SoulX-Transcriber had 30 degraded units (repetitive or collapsed output), its errors dominated by insertions — [MS-Bench](https://arxiv.org/html/2610.25824)
- **VibeVoice-ASR:** repetition loops made 2 of 14 AMI-IHM and **7 of 14 AMI-SDM (far-field)** recordings fail in single-pass mode; a loop makes the whole request fail; end-before-start timestamps also occur — [Murmur](https://arxiv.org/html/2606.01483v1)
- One user reports VibeVoice-ASR repeating a phrase 280 times on a 39-minute, 4-speaker meeting until the token limit, while speaker labels stayed consistent across the file (from a search summary; page not readable) — [NVIDIA forum post](https://forums.developer.nvidia.com/t/vibevoice-asr-on-dgx-spark-a-59-minute-recording-in-one-pass-with-speakers-and-timestamps-no-chunking/385294)
- Chunking (300 s pieces) contains a loop to one piece and cut latency about 3.7×, with cpWER 22.36 vs 24.84 single-pass on AMI-IHM — [Murmur](https://arxiv.org/html/2606.01483v1)
- Earlier study: LLM-decoder recognisers already showed runaway outputs in the app's own candidates (Qwen3-ASR int8 packages; Fun-ASR-Nano needed a fix for hallucination on silence) — `reports/ASR models for this PC.md` (local report)

### Inferences
- Ambient home audio is mostly silence, noise, TV and short remarks, exactly the inputs these reports name. A joint model must sit behind a voice-activity gate and an output check (length, repeated text, missing tags), as the re-pass already does for FireRed.
- A failed pass loses both text and labels. A joint model is therefore risky as the only source of the archive text; it is safer as an extra pass whose labels are attached to text from the existing recogniser.
- No report covers far-field phone audio in a home in Chinese. A local test on hand-labelled household recordings is the only way to know.

### Gaps
- No independent failure-rate figure for MOSS-TD (how often it loops or drops tags) on any test set.
- No user report on speaker-attributed output for mixed Chinese-English or for TV in the background.
- The NVIDIA forum post could not be opened; its details rest on a search summary.
