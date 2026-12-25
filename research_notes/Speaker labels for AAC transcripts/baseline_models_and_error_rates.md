# Baseline: the speech models AAC uses today, their Chinese and English error rates, and where a speaker label would attach

Researched 2026-12-24. Repository first (read-only), public web pages second. Nothing was downloaded, installed or run.
Repository paths are relative to the repository root. "Vendor" = the model's maker reports the number; "independent" = someone else ran it.
CER = Chinese character error rate, WER = English word error rate, MER = mixed zh-en error rate (one Chinese character or one English word = one token). All in %.

## 1. Exactly which models does AAC run, for which job, in which versions and formats?

### Takeaway
Four models do the transcription today: on the phone a 2023 streaming zipformer transducer (live text) and, only if the user picks it, Qwen3-ASR-0.6B Q8_0 (re-transcription); on the PC SenseVoice-Small int8 (when a phone is waiting for text) and FireRedASR2-AED int8 (the archive re-pass, which writes the "best" text). None of the four outputs a speaker label, and no diarization or speaker-embedding model is installed anywhere.

### Cited Findings

| Job | Model | Exact package / file | Format, precision | Runtime | Decode settings | Record tag |
|---|---|---|---|---|---|---|
| Phone, live transcript (STT-1) | Streaming zipformer transducer, bilingual zh-en | `sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20`, HF `csukuangfj/...` at commit `98590b7e…`; encoder int8 181,895,032 B, decoder fp32 13,876,452 B, joiner int8 3,228,404 B, tokens.txt | ONNX, int8 encoder and joiner | sherpa-onnx v1.13.2 JNI, 2 threads | `greedy_search` by default; `modified_beam_search` only when a hot-word file is given | `engine = "sherpa"` |
| Phone, sentence splitting | CT-Transformer punctuation zh-en | `sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12`, `model.onnx` 294,372,519 B | ONNX fp32 | sherpa-onnx | Splits the text between two endpoints into sentences | – |
| Phone, re-transcription (STT-2), optional | Qwen3-ASR-0.6B | `qwen3-asr-0.6b-q8_0.gguf`, 1,354,082,624 B, sha256 `e777dacf…a334` (three HF repos hold the same object) | GGUF Q8_0 | vendored `qwen3-asr.cpp` (ggml) through JNI, 2 threads | language auto | `qwenEngine = "qwen-local"` |
| PC, text for a waiting phone (`/v1/transcribe`, "live" tier) | SenseVoice-Small | `sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`, `model.int8.onnx` 239,233,841 B | ONNX int8 | sherpa-onnx 2.0.4 (Python), 2 threads, worker `onnx` | `use_itn = true, language = "auto", greedy_search` | `pc/sensevoice-small` |
| PC, archive re-pass | FireRedASR2-AED | `sherpa-onnx-fire-red-asr2-zh_en-int8-2026-02-26`; encoder.int8 817,286,833 B, decoder.int8 417,291,928 B | ONNX int8 (dynamic, per an independent tester) | sherpa-onnx 2.0.4, 2 threads, own worker `onnx-fire`, recycled above 3,500 MiB | `greedy_search`, post-process `en-case-1`; item ≤ 30 s, hard limit 60 s | `pc/fireredasr2-aed-int8` |

- Phone live model, files, sizes, commit and download sources — [repo: ModelCatalog.kt](../../app/src/main/java/com/jetzhu/aac/stt/download/ModelCatalog.kt)
- Phone live decoding (streaming transducer, greedy by default, 2 threads, 300 ms silence priming, endpoint then punctuation split) — [repo: SherpaOnnxProvider.kt](../../app/src/main/java/com/jetzhu/aac/stt/SherpaOnnxProvider.kt)
- Phone sherpa-onnx library is pinned to v1.13.2 — [repo: scripts/fetch-sherpa.sh](../../scripts/fetch-sherpa.sh)
- Requirement STT-1 status: "Done (sherpa-onnx streaming; Google's on-device recognizer stands in while the model downloads)"; STT-5: the Quality profile transcribes through the cloud in near real time — [repo: docs/requirements.md §6.2](../../docs/requirements.md)
- Phone re-transcription is a user setting with four values: none, on-device Qwen3-ASR-0.6B, cloud chain (own PC first, then Gemini audio, then DashScope Qwen3-ASR), own PC only. Profile defaults: Privacy → PC only if a PC is paired, otherwise on-device Qwen; Cheapest → PC only or none; Quality → cloud chain; Fast, Text-only and Custom → none — [repo: ApiKeyStore.kt](../../app/src/main/java/com/jetzhu/aac/query/ApiKeyStore.kt), [repo: QwenReprocessor.kt](../../app/src/main/java/com/jetzhu/aac/stt/QwenReprocessor.kt)
- The Qwen file is downloaded only when the user taps for it; the runtime is `qwen3-asr.cpp` built as its own `.so`; measured on a Pixel 6a: 90 s of audio in 94.5 s at 2 threads (RTF 1.05) — [repo: NativeQwen.kt](../../app/src/main/java/com/jetzhu/aac/stt/NativeQwen.kt), [repo: docs/model-download-design.md](../../docs/model-download-design.md)
- On a 30-minute recording the phone Qwen throttled after about 1 minute: RTF 0.91–0.97 → 1.5–1.7 (2026-05-19) — [repo: docs/session-notes-2026-05-19-qwen-integration.md](../../docs/session-notes-2026-05-19-qwen-integration.md)
- A Whisper base q5_1 model (57 MB, whisper.cpp) is still bundled as a legacy provider; it was the first live engine and scored about 30 % / 25 % errors on the project's read test — [repo: ModelManager.kt](../../app/src/main/java/com/jetzhu/aac/stt/ModelManager.kt), [repo: session notes 2026-05-19](../../docs/session-notes-2026-05-19-qwen-integration.md)
- PC: "这台电脑:SenseVoice 给手机当场要字(live),FireRedASR2-AED 给电脑重转归档(2026-12-12 jet 定的)。两个都 2 线程" — [repo: speech/speech.toml.example](../../speech/speech.toml.example)
- PC model files, sizes and hashes — [repo: speech/models.lock](../../speech/models.lock); PC runtime `sherpa-onnx==2.0.4` — [repo: speech/requirements/onnx-cpu.txt](../../speech/requirements/onnx-cpu.txt)
- The engine catalog marks FireRedASR2-AED int8 as `defaultRepassHere: true`, measured RTF 0.875 at 2 threads on the i7-6600U, 2,286 MiB; SenseVoice-Small RTF 0.075, 520 MiB — [repo: speech/aac_speech_proto/catalog.json](../../speech/aac_speech_proto/catalog.json)
- Other engines exist in the catalog but are not configured on this PC: X-ASR zh-en (measured), Qwen3-ASR-1.7B q8 (measured), Whisper small (measured), Paraformer-zh, Fun-ASR-Nano and Qwen3-ASR-0.6B int8 (never run with real weights). All GPU engines (FireRedASR2-AED fp16, FireRedASR2-LLM, Qwen3-ASR bf16) are `built: false` — [repo: catalog.json](../../speech/aac_speech_proto/catalog.json)
- The re-pass ships switched off with no engine chosen; it starts only after an engine is picked on the web page or with `aac speech policy set`; the engine is pinned and never swapped — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md)
- The FireRedASR2 sherpa int8 package was made with ONNX Runtime dynamic quantisation according to the independent Miri-Labs report — [repo: reports/ASR models for this PC.md §4](../../reports/ASR%20models%20for%20this%20PC.md), original [Miri-Labs report](https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md)
- Release dates: SenseVoice-Small paper v3 is dated 11 Jul 2024 — [arXiv 2407.04051](https://arxiv.org/html/2407.04051). Qwen3-ASR paper published 29 Jan 2026, licence Apache-2.0, 0.6B card shows 0.9B parameters — [HF Qwen3-ASR-0.6B](https://huggingface.co/Qwen/Qwen3-ASR-0.6B). FireRedASR2-AED weights released 2026-02-12, technical report 2026-03-12, Apache-2.0, AED input up to 60 s — [FireRedASR2S README](https://github.com/FireRedTeam/FireRedASR2S)
- The phone's zipformer package is "converted from" `csukuangfj/k2fsa-zipformer-chinese-english-mixed`, "contributed by the community and is trained on tens of thousands hours of some internal dataset" — [sherpa-onnx docs](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-transducer/zipformer-transducer-models.html)
- None of the four models outputs speakers: SenseVoice's outputs are language, emotion, audio events and text — [arXiv 2407.04051](https://arxiv.org/html/2407.04051); FireRedASR2S's modules are ASR, VAD, LID and Punc, with no speaker module — [FireRedASR2S README](https://github.com/FireRedTeam/FireRedASR2S), [arXiv 2603.10420](https://arxiv.org/html/2603.10420v1); the Qwen3-ASR card does not mention speakers — [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B)

### Inferences
- "The model used now" is not one model. A speaker-labelling option has three possible references: the archive text (FireRedASR2-AED int8, the most accurate and the layer notes are written from), the fast PC tier (SenseVoice-Small int8), and the phone's live text (zipformer 2023). The archive text is the natural reference, because that is where a PC-side speaker label would be written.
- `docs/requirements.md` is behind the code on one point: STT-2 still says "the PC engine is a stub or faster-whisper", while `speech-service-design.md` §21–23 and `speech.toml.example` show SenseVoice and FireRedASR2 in place since 2026-12-12/13.
- The phone can run a second model beside the live one only with care: the Qwen re-transcription already runs slower than real time once the phone heats up, so anything heavy for speakers belongs on the PC.

### Gaps
- Whether the re-pass is switched on right now in the permanent service, and how much of the archive it has covered, was not checked (it needs the running service, not the repository).
- The exact epoch of the upstream checkpoint behind the 2023-02-20 zipformer export is not stated anywhere I could read.
- The converter that produced the phone's 1.35 GB Q8_0 GGUF is not named in the repository (the file is larger than ggml-org's 0.6B Q8_0, 0.80 GB + 0.21 GB).

## 2. Published and locally measured error rates of each model (one table)

### Takeaway
On clean read speech the four models sit between 0.6 and 3.8 % CER in Chinese and 2.1–7.2 % WER in English; on real conversation they sit between 11 and 16 % CER (same-source test), with FireRedASR2-AED about 30 % better than SenseVoice-Small. FireRedASR2 has no published English number at all, the phone's live model has no published number for the exact export, and the project has never measured an error rate on its own audio.

### Cited Findings

**The table.** A value is comparable only with other values carrying the same source tag. "–" = no published number found. Tags are listed under the table.

| Test set (metric) | Phone live: streaming zipformer zh-en 2023-02-20 (int8) | Phone re-transcribe: Qwen3-ASR-0.6B | PC fast tier: SenseVoice-Small | PC archive re-pass: FireRedASR2-AED | Yardstick: Whisper large-v3 | Yardstick: Qwen3-ASR-1.7B |
|---|---|---|---|---|---|---|
| AISHELL-1 test (CER) | 3.04 sibling checkpoint, streaming, beam 4 [Z]; 4.79 other sibling [Z2] | – (not in vendor report) | 2.96 [S] | 0.57 [R2] | 5.14 [S] | 1.48 [R2] |
| AISHELL-2 test (CER) | – | 3.15 [Q] | 3.80 [S] | 2.51 [R2] | 4.96 [S] / 5.06 [Q] | 2.71 [Q] |
| WenetSpeech test_net (CER) | 8.97 [Z]; 11.6 [Z2] | 5.97 [Q] | 7.84 [S] | 4.57 [R2] | 10.48 [S] / 9.86 [Q] | 4.97 [Q] |
| WenetSpeech test_meeting (CER) | 8.83 [Z]; 12.64 [Z2] | 6.88 [Q] | 7.44 [S]; 8.35 [M] | 4.53 [R2] | 18.87 [S] / 19.11 [Q] | 5.88 [Q]; 4.00 [NIM4] |
| LibriSpeech test-clean (WER) | – | 2.11 [Q]; 2.11 at Q8_0 [TC] | 3.15 [S] | – (v1 AED-L: 1.93 [R1]) | 1.82 [S] / 1.51 [Q] | 1.63 [Q] |
| LibriSpeech test-other (WER) | – | 4.55 [Q] | 7.18 [S] | – (v1 AED-L: 4.44 [R1]) | 3.50 [S] / 3.97 [Q] | 3.38 [Q] |
| Other English: Common Voice en / FLEURS en (WER) | – | 9.92 / 4.39 [Q] | 14.71 / – [S]; FLEURS-en 7.14 Q8_0 [TC] | – | 9.39 [S], 9.90 [Q] / 4.08 [Q] | 7.39 / 3.35 [Q] |
| Open ASR Leaderboard, English mean (WER) | – | 6.42 [O] | not listed | not listed | 7.44 [O] | 5.76 [O] |
| Mixed zh-en: ASCEND, 400 utt. (MER) | – | 14.7 (sherpa int8, not the phone's Q8_0) [ML] | 14.5 int8 [ML]; 13.96 [CS] | 11.8 int8 [ML] | 28.1 (turbo int8) [ML] | 12.8 (bf16, GPU) [ML] |
| Mixed zh-en: CS-Dialogue test (MER) | – | 11.8 (sherpa int8) [ML] | 8.2 int8 [ML]; 6.71 (CER 4.42 / WER 15.57) [CS]; 7.52 [SJ]; 12.81 [M] | 5.6 int8 [ML] | 15.29 (large-v2) [CS] | 8.1 [ML]; 7.00 [SJ] |
| Mixed zh-en: TALCS (MER) | – | – | 8.72 [CS] | – | – | – |
| Mixed zh-en group: CS-Dialogue + TALCS + ASCEND (paper says CER) | – (newer X-ASR streaming model: 10.97) | 9.00 [V] | 9.38 [V] | 6.93 [V] | 42.47 (turbo) [V] | 7.51 [V] |
| Mandarin conversation group, 8 sets (CER) | – (newer X-ASR streaming model: 19.43) | 14.98 [V] | 16.24 [V] | 11.11 [V] | 35.90 (turbo) [V] | 13.85 [V] |
| Mandarin macro, 20 sets (CER) | – | 10.50 [V] | 11.54 [V] | 8.00 [V] | 30.91 (turbo) [V] | 9.36 [V] |
| Measured in this project: accuracy | none | "~0" errors on a read test, Pixel 6a, 2026-05-19 (informal, no figures kept) [P1] | jfk.wav, 11 s: WER 9.1 % (one clip) [P2] | jfk.wav: 0 % (one clip) [P2] | – | jfk.wav: 0 % [P2] |
| Measured in this project: speed | real time on the phone (no RTF recorded in the reports read) | RTF 1.05, rising to 1.5–1.7 when hot (Pixel 6a) [P1] | RTF 0.072–0.078 at 2 threads, 520 MiB [P2] | RTF 0.85–0.90 at 2 threads, 2.1–2.3 GiB [P2] | turbo 7.3, small 1.76 [P2] | RTF 1.23–1.39, 4.0–4.4 GiB [P2] |

Source tags:
- [S] SenseVoice paper, Table 6, v3 of 11 Jul 2024, vendor (CER for Chinese rows, WER for English rows) — [arXiv 2407.04051](https://arxiv.org/html/2407.04051)
- [Q] Qwen3-ASR model card and technical report, Jan 2026, vendor (the card labels every column "WER"; Chinese rows are CER) — [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B), [arXiv 2601.21337](https://arxiv.org/html/2601.21337)
- [R2] FireRedASR2S README and technical report, Feb–Mar 2026, vendor for FireRed; the Qwen3-ASR-1.7B AISHELL-1 value 1.48 appears only here — [FireRedASR2S README](https://github.com/FireRedTeam/FireRedASR2S), [arXiv 2603.10420](https://arxiv.org/html/2603.10420v1)
- [R1] FireRedASR v1 README (2025), vendor; a different training run from v2 — [FireRedASR](https://github.com/FireRedTeam/FireRedASR), as recorded in [repo: research note](../../research_notes/ASR%20models%20for%20this%20PC/accuracy_sensevoice_vs_qwen.md)
- [Z] Sibling zipformer checkpoint card (`epoch-14`, streaming, `modified_beam_search`, beam 4; the card does not label the metric; with LM shallow fusion AISHELL-1 2.77) — [HF pfluo/k2fsa-zipformer-chinese-english-mixed](https://huggingface.co/pfluo/k2fsa-zipformer-chinese-english-mixed)
- [Z2] A second sibling card (`epoch-12`), values as recorded in the earlier study; not re-read on 2026-12-24 — [HF csukuangfj/k2fsa-zipformer-bilingual-zh-en-t](https://huggingface.co/csukuangfj/k2fsa-zipformer-bilingual-zh-en-t), [repo: research note](../../research_notes/ASR%20models%20for%20this%20PC/accuracy_sensevoice_vs_qwen.md)
- [V] VoxNexus-ASR-v1 report, "Open VN" benchmark, 9 Dec 2026; independent of Alibaba and FireRed but run by a competitor; full-precision models; baselines given only as group averages — [arXiv 2612.14803](https://arxiv.org/html/2612.14803v1), as verified in [repo: reports/ASR models for this PC.md](../../reports/ASR%20models%20for%20this%20PC.md)
- [ML] Miri-Labs zh-en code-switching report, 2026-10-30, independent; sherpa-onnx int8 packages, 2 threads, greedy — [Miri-Labs report](https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md)
- [CS] CS-Dialogue paper, zero-shot results, independent (dataset authors) — [arXiv 2502.18913](https://arxiv.org/html/2502.18913)
- [M] MOSS-Audio technical report, Table 5, Jun 2026, independent for SenseVoice — [arXiv 2606.01802](https://arxiv.org/html/2606.01802v3)
- [SJ] arXiv 2605.30899, Table 3, independent of Alibaba — [arXiv 2605.30899](https://arxiv.org/html/2605.30899)
- [NIM4] NIM4-ASR report (a competitor's run of Qwen3-ASR-1.7B, different text normalisation) — [arXiv 2604.18105](https://arxiv.org/html/2604.18105)
- [TC] transcribe.cpp model notes, 2026-09-14, independent port author, Q8_0 GGUF — [transcribe.cpp docs](https://github.com/handy-computer/transcribe.cpp/tree/main/docs/models)
- [O] Open ASR Leaderboard: paper v4 of 30 Mar 2026 gives Qwen3-ASR-1.7B 5.76, Whisper large-v3 7.44, turbo 7.83; the 0.6B value 6.42 is shown on its model card — [arXiv 2510.06961v4](https://arxiv.org/html/2510.06961v4), [HF Qwen3-ASR-0.6B](https://huggingface.co/Qwen/Qwen3-ASR-0.6B)
- [P1] Project note of 2026-05-19 — [repo: docs/session-notes-2026-05-19-qwen-integration.md](../../docs/session-notes-2026-05-19-qwen-integration.md)
- [P2] Project measurements of 2026-12-12 on the i7-6600U, public sample audio only — [repo: reports/ASR models for this PC.md §9](../../reports/ASR%20models%20for%20this%20PC.md)

**Facts that qualify the table**
- FireRedASR2's report and README contain no LibriSpeech figure, no other English figure and no code-switching figure; code-switching and English are only claimed as supported — [arXiv 2603.10420](https://arxiv.org/html/2603.10420v1), [FireRedASR2S README](https://github.com/FireRedTeam/FireRedASR2S)
- The sherpa-onnx page for the phone's live model gives only timing and sample transcripts, no WER or CER — [sherpa-onnx docs](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-transducer/zipformer-transducer-models.html). The project's own catalog says the same: "没有公开的数" — [repo: catalog.json](../../speech/aac_speech_proto/catalog.json)
- The sibling card's logged config says `training_subset: 12k_hour`, while the sherpa-onnx page says "tens of thousands hours" — [HF pfluo card](https://huggingface.co/pfluo/k2fsa-zipformer-chinese-english-mixed), [sherpa-onnx docs](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-transducer/zipformer-transducer-models.html)
- Qwen3-ASR streaming mode is worse than offline: 0.6B LibriSpeech 2.54 | 6.27 against 2.11 | 4.55; FLEURS-zh 3.40 against 2.88 (vendor) — [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B)
- Q8_0 GGUF was lossless for Qwen3-ASR-0.6B in every test found (LibriSpeech test-clean, 2,620 utterances: BF16 2.12, Q8_0 2.11); the official sherpa int8 package of 0.6B was worse than SenseVoice on mixed speech — [repo: qwen3_asr_on_cpu.md](../../research_notes/ASR%20models%20for%20this%20PC/qwen3_asr_on_cpu.md), [repo: reports/ASR models for this PC.md §3](../../reports/ASR%20models%20for%20this%20PC.md)
- The project's only error-rate figures on its own machine are a one-clip sanity check; the report says "None of these numbers can rank the models" — [repo: reports/ASR models for this PC.md §9.4](../../reports/ASR%20models%20for%20this%20PC.md)
- "Our own data has no reference transcripts yet"; a hand-corrected sample of 30–60 minutes was recommended and is still open — [repo: reports/ASR models for this PC.md §3, §6](../../reports/ASR%20models%20for%20this%20PC.md)
- The re-pass study measured agreement with the phone's text, not error: FireRedASR2 on single sentences matched 0.40 of the phone's characters as recorded and 0.50 after raising the level to −20 dBFS; it returned a fixed 3-letter output on 7 of 36 quiet sentences (2 of 36 after level normalisation) — [repo: reports/Re-pass padding study.md](../../reports/Re-pass%20padding%20study.md)
- On joined clips FireRedASR2 ran English words together and upper-cases English without punctuation; Qwen3-ASR-1.7B dropped a whole language from one 24 s mixed segment; SenseVoice garbled the same segment — [repo: reports/ASR models for this PC.md §9.4](../../reports/ASR%20models%20for%20this%20PC.md)
- The PC ranks transcript versions by a quality key taken from the published conversation error rate / 100: FireRed 0.111, SenseVoice 0.162, the phone's Qwen 0.150 — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md)

### Inferences
- Order of the current models on real conversation, same source: FireRedASR2-AED (11.11) < Qwen3-ASR-0.6B (14.98) < SenseVoice-Small (16.24); the phone's live model is unmeasured and most likely the weakest (a newer, larger streaming zipformer scores 19.43 in the same benchmark; the sibling 2023 checkpoints score 8.8–12.6 on WenetSpeech meeting against SenseVoice's 7.44).
- For English, SenseVoice-Small is the weakest (LibriSpeech 3.15 / 7.18). The archive engine has no English number of its own; the nearest stand-ins are its v1 (1.93 / 4.44, a different training run) and its one-clip 0 % on jfk.wav. An English reference for "the same as now" therefore has to be measured, not looked up.
- All FireRedASR2 and SenseVoice figures above except [ML] are for full-precision models. AAC runs int8 builds. [ML] is the only source that scored the int8 packages AAC actually uses.

### Gaps
- No CER or WER exists for the exact `sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20` export, in any language; no English or mixed number exists even for its sibling checkpoints.
- No English WER (LibriSpeech or any other set) is published for FireRedASR2-AED; no AISHELL-1 figure is published by the vendor for Qwen3-ASR.
- No AISHELL-1/2 or LibriSpeech figure was found for the int8 builds of SenseVoice-Small or FireRedASR2-AED.
- No error rate has been measured on the project's own recordings for any model. There is no reference set.

## 3. What do those models score on multi-speaker, far-field meeting sets (AISHELL-4, AliMeeting, AMI)?

### Takeaway
Numbers exist for SenseVoice-Small and for Qwen3-ASR-0.6B (int8), and they are high and unstable: SenseVoice gets 17.5, 24.1 or 37.0 % CER on AliMeeting far-field depending on who cut the set, and 14–24 % on AISHELL-4. FireRedASR2-AED, the archive engine, has no published number on any of these sets, and the phone's live model has none either. All of these figures are plain CER/WER on pre-cut utterances, not the speaker-attributed scores that speaker-labelling systems publish.

### Cited Findings

| Set | Metric | Streaming zipformer 2023 | Qwen3-ASR-0.6B | SenseVoice-Small | FireRedASR2-AED | Others, same source | Conditions | Source |
|---|---|---|---|---|---|---|---|---|
| AliMeeting test, far-field | CER | – | – | 37.01 | – | Paraformer-Large 25.64; Fun-ASR-Nano 27.21; Qwen3-Omni 25.72 | precision and segmentation not stated | [MOSS-Audio, Table 5](https://arxiv.org/html/2606.01802v3), independent |
| AliMeeting test, near-field | CER | – | – | 16.31 | – | Paraformer-Large 9.27; Fun-ASR-Nano 9.55 | same | [MOSS-Audio](https://arxiv.org/html/2606.01802v3) |
| AliMeeting far-field, 291 utterances (about 30 min, 40 % under 3 s) | CER | – | 17.4 (official sherpa int8) | 17.5 int8 | – (v1 FireRedASR-AED-L: 9.5) | Paraformer-zh 14.4; Whisper-turbo 31.8 | sherpa-onnx-node 2.0.1, Apple M5, 4 threads | [chumi PR #34](https://github.com/FakeEnd/chumi/pull/34), independent app developer |
| AliMeeting far-field, 100 utterances | CER | – | 24.7 (int8, CPU) | 24.1 int8 | – | Whisper-turbo 41.1 | i9-12900H, 4 threads | [chumi PR #36](https://github.com/FakeEnd/chumi/pull/36) |
| AISHELL-4 | CER | – | – | 24.06 | – | Paraformer-Large 20.33; Fun-ASR-Nano 19.82; Qwen3-Omni 18.15 | not stated | [MOSS-Audio](https://arxiv.org/html/2606.01802v3) |
| AISHELL-4 scenario meetings, 3 × about 10 min, 6,710 characters; overlapping turns joined by start time ("diagnostic only") | CER | – | 14.32 (int8) | 13.95 int8 | – | Paraformer zh-en 13.55; Whisper-small 42.46 | sherpa-onnx 2.0.1, 2 threads, Silero VAD on | [boardcast/alcyo eval](https://github.com/HsiangNianian/alcyo/tree/main/eval/asr), independent |
| AISHELL-5 Eval1 (in-car far-field, no front end) | CER | – | – | 24.63 | – | Paraformer 20.16; Whisper-small 50.69 | not stated | [AISHELL-5 paper, Table 3](https://arxiv.org/html/2505.23036v1), dataset authors |
| AISHELL-5 noise/reverb | CER | – | – | 38.63 | – | Qwen3-ASR-1.7B 25.46 | not stated | [arXiv 2605.30899, Table 3](https://arxiv.org/html/2605.30899), independent |
| AMI (English meetings), 446 utterances; microphone condition not stated | WER | – | 19.83 (int8) | 18.04 int8 | – | Whisper-turbo 22.8 | Apple M5, 4 threads | [chumi transcription notes](https://github.com/FakeEnd/chumi/blob/main/docs/transcription.md), [PR #34](https://github.com/FakeEnd/chumi/pull/34) |
| AMI on the Open ASR Leaderboard | WER | – | 11.66 | not listed | not listed | Qwen3-ASR-1.7B 10.56 | full precision, GPU; leaderboard normalisation | [HF Qwen3-ASR-0.6B](https://huggingface.co/Qwen/Qwen3-ASR-0.6B), [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B) |
| Mandarin conversation group: WenetSpeech net + meeting, MagicData-RAMC, AliMeeting near + far, AISHELL-4, AISHELL-5 near + far | CER | – | 14.98 | 16.24 | 11.11 | Qwen3-ASR-1.7B 13.85; Paraformer-large 15.86; Whisper-turbo 35.90 | full precision; group average only, no per-set values for baselines | [Open VN, arXiv 2612.14803](https://arxiv.org/html/2612.14803v1), competitor-run |

- The table rows above, their conditions and their caveats were collected and fact-checked on 2026-12-12 — [repo: reports/ASR models for this PC.md §8.1](../../reports/ASR%20models%20for%20this%20PC.md), [repo: gap_verification.md](../../research_notes/ASR%20models%20for%20this%20PC/gap_verification.md)
- "No source puts v2 [FireRedASR2-AED] on far-field meetings"; "No far-field number exists for FireRedASR2-AED or X-ASR" — [repo: reports/ASR models for this PC.md §1, §8.1](../../reports/ASR%20models%20for%20this%20PC.md). Re-checked on 2026-12-24: the FireRedASR2S report evaluates only Mandarin, dialect and singing sets; its only meeting set is WenetSpeech test_meeting — [arXiv 2603.10420](https://arxiv.org/html/2603.10420v1)
- The Qwen3-ASR card has no AMI, AliMeeting or AISHELL-4 row of its own; the AMI figures come from the leaderboard widget on the card — [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B)
- The Open ASR Leaderboard paper gives only English averages, has no Mandarin track in the paper (multilingual = de, fr, it, es, pt) and does not say which AMI microphone condition it uses — [arXiv 2510.06961v4](https://arxiv.org/html/2510.06961v4)
- The leaderboard repository now lists a multilingual run for Qwen3-ASR-1.7B that includes zh, without printing the numbers on the page — [open_asr_leaderboard README](https://github.com/huggingface/open_asr_leaderboard)
- Qwen3-ASR-1.7B on AliMeeting near-field: 6.39 CER in a competitor's run; the API-only Qwen3-ASR-Flash gets 7.13 near / 23.14 far — [repo: reports/ASR models for this PC.md §8.1](../../reports/ASR%20models%20for%20this%20PC.md), originals [arXiv 2609.11274](https://arxiv.org/pdf/2609.11274), [arXiv 2611.14908](https://arxiv.org/pdf/2611.14908)
- Systems that label speakers report different metrics on these sets. A March 2026 evaluation of conversational ASR reports cpWER, tcpWER and DER per system (for example DiCoW, single channel, Mixer-6: cpWER 14.48, tcpWER 14.71, DER 21.05) and none of AAC's four models appears in it — [arXiv 2603.22709](https://arxiv.org/html/2603.22709v1)
- "Overlapping speech: none of these single-channel models separates talkers. Expect errors there whatever the model"; "on hard far-field multi-speaker audio, expect roughly 15–35 % CER from any of these models" — [repo: reports/ASR models for this PC.md §3](../../reports/ASR%20models%20for%20this%20PC.md)

### Inferences
- The level on these sets depends more on how the set was cut than on the model: the same SenseVoice-Small scores 17.5, 24.1 and 37.0 on "AliMeeting far-field". A speaker-labelling candidate's published AliMeeting or AISHELL-4 number therefore cannot be compared with any number in this table unless the same paper also ran SenseVoice, Qwen3-ASR or FireRedASR on the same cut.
- The figures here are single-stream CER/WER on utterances already cut by the reference. Speaker-attributed scores (cpCER, cpWER, tcpWER) also count words given to the wrong speaker and words lost in overlap, on whole sessions without reference cuts, so they are higher for the same recogniser. When a candidate reports only cpCER, the fair comparison for "about the same error rate" is its speaker-agnostic CER/WER, or a re-run of AAC's engine through the same scoring.
- The two AMI rows (18–20 % and 10–12 % for the same Qwen3-ASR-0.6B) most likely differ in microphone condition, precision (int8 against full) and normalisation; neither source states the condition.
- The archive engine's far-field level can only be bracketed: its v1 was the best by far in the one far-field test that had it (9.5 against 17.5), and v2 leads the mixed conversation group (11.11), so it is probably the strongest of AAC's models there, but by an unknown margin.

### Gaps
- No AISHELL-4, AliMeeting or AMI number exists for FireRedASR2-AED (any precision) or for the 2023 streaming zipformer.
- No AMI SDM (single distant microphone) number was found for any of the four models; the microphone condition of both AMI sources is unstated (the leaderboard's dataset card and the ESB card were read and do not say).
- No cpCER/cpWER or DER has been published with SenseVoice, Qwen3-ASR or FireRedASR2 as the recogniser on these sets, in the sources searched on 2026-12-24.
- Nothing published covers AAC's own conditions together: one phone microphone at a distance, TV or radio speech, overlap, zh-en mixing, hours of audio.

## 4. Given the spread, what is a defensible meaning of "about the same error rate"?

### Takeaway
Published numbers for one model on one test set differ by 5–30 % between sources (up to 2× on far-field sets), so "about the same" can only be judged with both systems run on the same audio, the same cuts and the same text normalisation. Under that condition, a defensible band is: within 5 % relative = no difference (the project's existing tie rule), within 10 % relative = about the same (with a floor of 0.5 point on clean sets and 1.0 point on conversational sets), more than 15 % relative worse = clearly worse.

### Cited Findings
- Same model, same test set, different sources:
  - SenseVoice-Small on CS-Dialogue test: 6.71, 7.52, 8.2 and 12.81 — [arXiv 2502.18913](https://arxiv.org/html/2502.18913), [arXiv 2605.30899](https://arxiv.org/html/2605.30899), [Miri-Labs report](https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md), [arXiv 2606.01802](https://arxiv.org/html/2606.01802v3)
  - SenseVoice-Small on AliMeeting far-field: 17.5, 24.1 and 37.01 — [repo: reports/ASR models for this PC.md §8.1](../../reports/ASR%20models%20for%20this%20PC.md)
  - SenseVoice-Small on WenetSpeech: test_meeting 7.44 (vendor), 8.35 (MOSS), 6.47 (X-ASR's README); test_net 7.84 (vendor), 5.73 (X-ASR's README) — [repo: reports/ASR models for this PC.md §2, §4](../../reports/ASR%20models%20for%20this%20PC.md)
  - Qwen3-ASR-1.7B on WenetSpeech test_meeting: 5.88 (vendor) against 4.00 (a competitor's run with another normaliser) — [repo: reports/ASR models for this PC.md §8.1](../../reports/ASR%20models%20for%20this%20PC.md)
  - Whisper large-v3: LibriSpeech test-clean 1.82 (SenseVoice paper) against 1.51 (Qwen card); test-other 3.50 against 3.97; AISHELL-2 4.96 against 5.06; WenetSpeech test_net 10.48 against 9.86 — [arXiv 2407.04051](https://arxiv.org/html/2407.04051), [HF Qwen3-ASR-1.7B](https://huggingface.co/Qwen/Qwen3-ASR-1.7B)
- The earlier study's rule: "Rows from different sources cannot be compared with each other (different normalisation, set versions and precision)" — [repo: reports/ASR models for this PC.md §2](../../reports/ASR%20models%20for%20this%20PC.md)
- The project already has a tie rule: two engines whose quality key differs by less than 5 % relative count as the same ("两个引擎键的 q 相对差不到 5% 算一样"); the merge rule uses the same 5 % — [repo: docs/speech-service-design.md §7.4, §23](../../docs/speech-service-design.md)
- The project's review asked for a 10 % improvement on the reference set before PC text may replace phone text ("参照集证明比 phone-live 好一成才写") — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md)
- How the earlier report worded sizes: −1.5 % to +2.7 % relative was called a "tie"; 8–9 % fewer errors "small"; 15–34 % fewer errors "clearly better" — [repo: reports/ASR models for this PC.md §1, §8.1, §8.3](../../reports/ASR%20models%20for%20this%20PC.md)
- Label noise in a test set: the Miri-Labs report says ASCEND has labelling errors, "so differences under 1 point are noise" — [repo: other_candidates_and_lm.md §2.2](../../research_notes/ASR%20models%20for%20this%20PC/other_candidates_and_lm.md), original [Miri-Labs report](https://github.com/Miri-Labs/MoMo-Agent/blob/main/docs/implementation/asr-zh-en-evaluation-report-20261030.md)
- Build precision moves the number: FireRedASR2-AED on ASCEND is 11.8 (official int8), 11.3 and 12.0 (two int4 builds); Qwen3-ASR-0.6B is 9.00 at full precision in one benchmark's mixed group but worse than SenseVoice as the sherpa int8 package (CS-Dialogue 11.8 against 8.2) — [repo: other_candidates_and_lm.md §2.2](../../research_notes/ASR%20models%20for%20this%20PC/other_candidates_and_lm.md), [repo: reports/ASR models for this PC.md §2](../../reports/ASR%20models%20for%20this%20PC.md)
- The distance between AAC's own models, same source: conversation group 16.24 (SenseVoice), 14.98 (Qwen 0.6B, −8 %), 11.11 (FireRedASR2-AED, −32 %); mixed group 9.38, 9.00 (−4 %), 6.93 (−26 %) — [arXiv 2612.14803](https://arxiv.org/html/2612.14803v1) as recorded in [repo: reports/ASR models for this PC.md §2](../../reports/ASR%20models%20for%20this%20PC.md)
- FireRedASR2's output depends on the window it is given: decoding the same audio per sentence instead of in one run lost 21–22 % of the reference characters in every padding variant, and long windows collapsed more often than single sentences (5 of 12 against 7 of 36) — [repo: reports/Re-pass padding study.md §3, §3a](../../reports/Re-pass%20padding%20study.md)
- The phone's text runs at a median 2.5 characters (CJK characters + Latin words) per second of sentence — [repo: reports/Re-pass padding study.md §1](../../reports/Re-pass%20padding%20study.md)
- The project's scoring plan already separates the three numbers: MER overall, plus Chinese CER and English WER reported apart, plus recall of names, terms and numbers — [repo: docs/speech-service-design.md §10.2](../../docs/speech-service-design.md)
- Requirement STT-8 says names, terms and numbers "matter more to retrieval than overall word error rate" — [repo: docs/requirements.md](../../docs/requirements.md)

### Inferences
- **Name the reference first.** "The currently used model" should mean, for an option that labels speakers on the PC, the archive engine as it runs today: FireRedASR2-AED int8 through sherpa-onnx with the re-pass cuts. Where the option would replace the fast tier, the reference is SenseVoice-Small int8. Comparing a candidate with SenseVoice when it would replace FireRedASR2 would hide a loss of about 30 %.
- **Proposed band (same audio, same cuts, same normaliser, the builds actually deployed):**

| | No difference | About the same | Clearly worse |
|---|---|---|---|
| Relative change in errors | ≤ 5 % | ≤ 10 % | > 15 % |
| Absolute floor when the baseline is under 5 % (AISHELL-1/2, LibriSpeech test-clean, WenetSpeech for the archive engine) | – | or ≤ 0.5 point, whichever is larger | – |
| Absolute floor when the baseline is 5 % or more (conversational, far-field and mixed sets) | – | or ≤ 1.0 point, whichever is larger | – |

- **What the band means in numbers, Chinese (CER), against FireRedASR2-AED:** AISHELL-1 0.57 → up to about 1.1; AISHELL-2 2.51 → about 3.0; WenetSpeech net / meeting 4.57 / 4.53 → about 5.1 / 5.0; conversation group 11.11 → about 12.2. Against SenseVoice-Small: AISHELL-1 2.96 → about 3.5; WenetSpeech 7.84 / 7.44 → about 8.8 / 8.4; conversation group 16.24 → about 17.9.
- **English (WER):** against SenseVoice-Small, LibriSpeech 3.15 / 7.18 → about 3.7 / 8.2. Against the archive engine no published baseline exists; until one is measured, the nearest proxies are FireRedASR v1 (1.93 / 4.44 → about 2.4 / 4.9) and Qwen3-ASR-0.6B (2.11 / 4.55 → about 2.6 / 5.1). On meeting-style English the only same-source reference is AMI 18.04 (SenseVoice int8) → about 19.8.
- **Mixed zh-en (MER):** against FireRedASR2-AED int8, ASCEND 11.8 → about 13.0 and CS-Dialogue 5.6 → about 6.6 (floor); against SenseVoice int8, 14.5 → about 16.0 and 8.2 → about 9.2.
- **Why 10 % and not tighter:** a hand-corrected reference of 30–60 minutes of speech holds roughly 4,500–9,000 tokens at 2.5 tokens per second. At 15 % error, the sampling error of the rate is 0.4–0.5 point if errors were independent, and errors cluster by utterance, which usually doubles or triples it. So a difference under about 1–1.5 points (roughly 10 % relative) cannot be told from chance on a set of that size. A tighter band would need a much larger reference set than the project plans.
- **Why not looser:** the project already treats 15 % as a difference worth acting on (it is the gain that made Qwen3-ASR-1.7B "clearly better"), and 30 % is the whole distance between the fast tier and the archive tier.
- **An add-on diarizer does not move the error rate at all, as long as it does not change the cuts.** If speaker labels come from a separate model that only tags the existing sentences, the words are the same file and CER/WER are identical by construction; the band then only has to be checked for (a) all-in-one models that produce text and speakers together and would replace FireRedASR2 or SenseVoice, and (b) any design that re-cuts the audio at speaker turns before recognition. Case (b) is not free: FireRedASR2's output on this audio changed markedly with the window it was given.
- **Report three numbers, not one:** Chinese CER, English WER and mixed MER separately (a model can pass on Chinese and fail on English words inside Chinese sentences), plus recall of names and numbers, which the requirements rank above the overall rate.

### Gaps
- The band cannot be applied to the project's own audio today: there is no hand-corrected reference set, so neither the baseline's level nor a candidate's can be measured on it.
- No published English baseline exists for the archive engine (FireRedASR2-AED), in any precision.
- The clustering factor used above (2–3×) is a rule of thumb, not measured on this archive; no source was fetched for it.
- The owner's intended reference ("currently used model") was not stated more precisely than that; whether it means the archive engine, the fast tier or the phone is a decision, not a fact I could find.

## 5. How is a transcript sentence stored and synced, how does the PC re-pass cut audio, and what already mentions speaker labels?

### Takeaway
A sentence is a phone-defined time span inside one audio slice with two texts (the phone's first pass and one "better" re-transcription), each tagged with its engine; a nullable `speakerId` column has existed on the phone since v0.1 and is never written, never synced and absent from the PC archive's documented fields. The PC re-pass re-recognises each phone sentence separately and has a `"speaker": null` slot in every result, so a per-sentence speaker label has an obvious place to land, but sentence boundaries follow punctuation and time, not speaker turns.

### Cited Findings

**Storage on the phone**
- Table `transcript_segments`, one row per sentence: `id` (local auto-increment), `recordingId`, `text` (first pass), `startMs` / `endMs` (relative to the start of the audio slice), `confidence` (unused, 0), `language`, `speakerId: String?` ("说话人 ID;v0.1 暂不支持"), `audioRms`, `qwenText` (the re-transcription), `qwenAt`, `needsQwen`, `engine` (`sherpa` / `google-ondevice` / `cloud-live`), `qwenEngine` (`qwen-local` / `cloud-chain` / `pc/<engine id>`) — [repo: TranscriptSegmentEntity.kt](../../app/src/main/java/com/jetzhu/aac/data/TranscriptSegmentEntity.kt)
- `speakerId` appears only in the entity, the table definition and the `SttSegment` interface; nothing writes it — [repo: TranscriptSegmentEntity.kt](../../app/src/main/java/com/jetzhu/aac/data/TranscriptSegmentEntity.kt), [repo: SttProvider.kt](../../app/src/main/java/com/jetzhu/aac/stt/SttProvider.kt)
- Four record levels: capture (encrypted audio slice, UUID), transcript sentence (the ground truth, REC-2), note, page. Notes point to transcript by time span, not by sentence id; a sentence points to audio by capture id + offset — [repo: protocol/records.md §1](../../protocol/records.md)
- Audio is Ogg/Opus, 16 kHz mono, 64 kbps, in slices of 1, 3 or 15 minutes, each an encrypted whole file — [repo: RecorderConfig.kt](../../app/src/main/java/com/jetzhu/aac/audio/RecorderConfig.kt), [repo: protocol/records.md §10](../../protocol/records.md), [repo: docs/speech-service-design.md §2](../../docs/speech-service-design.md)
- How sentences get their times: the streaming recogniser fires an endpoint, the punctuation model splits the text between two endpoints, and each sentence gets a share of the time span by character count. So 87.5 % of sentence ends are exactly the next sentence's start; median sentence 5.3 s, p90 19.8 s, p99 61 s; 689 of 19,154 sentences are longer than 30 s — [repo: reports/Re-pass padding study.md §1](../../reports/Re-pass%20padding%20study.md)
- Scale of the owner's archive, 2026-12-08 to 12-12: 2,496 captures, 133.8 recorded hours, 19,154 sentences, two phones; about 11.7 hours of speech per day go to the re-pass — [repo: reports/Re-pass padding study.md](../../reports/Re-pass%20padding%20study.md), [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md)
- Typical loudness of a sentence is about −40 dBFS (p90 of 250 ms bands); the VAD missed speech in 18 of 30 spans until gain was applied — [repo: reports/Re-pass padding study.md §2, §3a](../../reports/Re-pass%20padding%20study.md)

**Sync**
- `POST /v1/sync/captures` sends, per sentence: `startMs`, `endMs`, `text`, `qwenText`, `qwenAt`, `language`, `engine`, `qwenEngine`, `confidence`, `needsQwen`. There is no speaker field in the payload — [repo: protocol/sync-protocol.md §4a](../../protocol/sync-protocol.md)
- Sentence ids are local to the phone; both sides identify a sentence by `(capture id, startMs)`; the PC also stores absolute time — [repo: protocol/records.md §6](../../protocol/records.md), [repo: protocol/sync-protocol.md §4a](../../protocol/sync-protocol.md)
- On re-sync the sentences and first-pass text follow the phone; the three re-transcription fields are kept per sentence from whichever engine has the better quality key (within 5 %, the newer wins). The PC's improved text returns to the phone through `/v1/sync/pull` — [repo: protocol/sync-protocol.md §4a](../../protocol/sync-protocol.md), [repo: docs/speech-service-design.md §0, §9.3](../../docs/speech-service-design.md)
- The PC keeps one archive per person; "归属不是记录上的字段" — ownership is which archive a record is in, and no `owner` / `personId` column will be added — [repo: protocol/records.md §6](../../protocol/records.md)
- Each archive is encrypted per person (AES-256-GCM); the sentence body already holds `text`, `qwenText`, `engine`, `qwenEngine`, `qwenAt`, `needsQwen` — [repo: docs/speech-service-design.md §2](../../docs/speech-service-design.md)

**The PC re-pass (built 2026-12-13)**
- For every capture that has audio and phone text, the PC cuts the audio by the phone's sentences and sends each cut to the pinned engine; the result goes into that sentence's `qwenText`, with `qwenEngine = pc/<engine>`; the first-pass `text` is never changed — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md), [repo: protocol/records.md §1](../../protocol/records.md)
- Cut rules (`CUT_VERSION = "sent-2"`): one sentence per item; pad 2,000 ms each side, limited at the midpoint of the gap to the next sentence that has text; no overlap, no merging; a slice's first sentence that starts at 0 gets the tail of the previous slice prepended; items over 30 s are split at the quietest point and the text joined back; each item is scaled so that its p90 loudness is −20 dBFS — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md), [repo: reports/Re-pass padding study.md §5](../../reports/Re-pass%20padding%20study.md)
- "句子的边界和编号还是手机定的那一套" — the PC does not re-segment; it only fills speech the phone missed entirely — [repo: docs/speech-service-design.md §0, §1.2](../../docs/speech-service-design.md)
- Sentences that overlap the assistant's own speech (plus 300 ms) or a forgotten span are not re-transcribed — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md)
- Each result passes sanity checks (too fast, repeating, empty, far shorter than the phone's text, collapsed to a few letters); failures keep the phone's text; more than 5 % suspicious in the last 1,000 items pauses the re-pass — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md)
- Budget: 10 hours a day, only on mains power, 2 threads; FireRedASR2 at RTF 0.875 needs about 10.2 node-hours for the owner's average day, and two-phone days already exceed the budget — [repo: docs/speech-service-design.md §23](../../docs/speech-service-design.md), [repo: reports/Re-pass padding study.md §4](../../reports/Re-pass%20padding%20study.md)
- Voice activity detection and decoding happen on the PC in memory; the speech node keeps nothing on disk — [repo: docs/speech-service-design.md §0](../../docs/speech-service-design.md)
- The speech node's result frame already carries a speaker slot per item: `{ "n": 0, "text": "…", "lang": "en", "segments": [], "nbest": null, "speaker": null, "error": null }` — [repo: protocol/speech-protocol.md](../../protocol/speech-protocol.md); the worker and server pass it through unchanged — [repo: speech/aac_speech/server.py](../../speech/aac_speech/server.py)
- Engine capabilities list `diarization` ("认说话人") as a future capability — [repo: docs/speech-service-design.md §7.3](../../docs/speech-service-design.md)
- FireRedASR2 through sherpa-onnx returns no timestamps ("经 sherpa 没有时间戳"), although the upstream model supports word-level timestamps and confidence — [repo: catalog.json](../../speech/aac_speech_proto/catalog.json), [FireRedASR2S README](https://github.com/FireRedTeam/FireRedASR2S)

**Audio lifetime**
- Phone audio: kept at least 30 days and at most 60 days by default; the transcript stays — [repo: protocol/records.md §8](../../protocol/records.md)
- REC-4: "Once the audio is gone the transcript cannot be improved and speakers cannot be re-labelled" — [repo: docs/requirements.md §4](../../docs/requirements.md)

**What already mentions speaker labels, diarization or 说话人**
- Level b is defined as "The words that were said, with time, language and, later, speaker" — [repo: docs/requirements.md §4](../../docs/requirements.md)
- STT-8 (Decided): "Inject the user's vocabulary as hotwords, label who is speaking, and optionally clean up with an LLM." Status: "Only a reserved `speakerId` column exists" — [repo: docs/requirements.md §6.2](../../docs/requirements.md)
- STT-9 (proposal, later step): "The phone learns the user's own voice from a short enrolment and marks segments as user, other or unknown. Feasibility on the phone was not checked." — [repo: docs/requirements.md §10.4](../../docs/requirements.md)
- REC-12 (proposal): "Each section has a source class (the user, another speaker, media, unknown) that the user can correct." Reason given: "Television and bystanders otherwise become 'key facts'" — [repo: docs/requirements.md](../../docs/requirements.md)
- NOTE-3a: "Where the speaker is unknown the note says so and never assigns a statement or commitment to a person"; the note prompt says "说话人不明就写'有人说'" — [repo: docs/requirements.md](../../docs/requirements.md), [repo: protocol/records.md §2a](../../protocol/records.md)
- QA-6: person questions ("what did X say about Y") "depend on speakers and person pages" — [repo: docs/requirements.md](../../docs/requirements.md)
- ADR-019 (2026-06-04): diarization is one of three levers ranked above raw WER; "pyannote 3.1(CPU)/ NVIDIA Sortformer v2(GPU,Mandarin/重叠更强),说话人标签进 RAG 元数据"; phase P2 = "diarization + 说话人元数据"; protocol addition not built: results carry "N-best + 说话人标签". The ADR warns that its model facts came from early-2026 web sources and must be re-checked — [repo: docs/decisions.md ADR-019](../../docs/decisions.md), [repo: docs/tiered-architecture.md §5.3](../../docs/tiered-architecture.md), [repo: protocol/sync-protocol.md](../../protocol/sync-protocol.md)
- The speech-service design puts it out of scope: "认说话人(STT-9、ADR-019 的第二阶段)。接口里留了位置(结果里的 `speaker`),不做。" The same list rules out voice cloning: "不在任何地方存任何人的声音样本" — [repo: docs/speech-service-design.md §1.2](../../docs/speech-service-design.md)
- Household design: after speaker labels "可以有'这个人的声音不留'。但那要存她的声纹,而且手机上能不能认说话人还没验证过" — [repo: docs/household-design.md](../../docs/household-design.md)
- Conversation design: "认说话人(STT-9)没有做" — [repo: docs/conversation-design.md](../../docs/conversation-design.md)
- The tester disclosure says "没有说话人区分:转写不标'谁说的'" — [repo: docs/friend-test-kit/risk-disclosure.md](../../docs/friend-test-kit/risk-disclosure.md)
- Open items list: "电视 / 旁人的声音还没有单独分类(REC-12)", "人物没有 ID(NOTE-5a)" — [repo: protocol/records.md §10](../../protocol/records.md)
- The earlier model study noted sherpa-onnx diarization speeds on a 56.9 s file at 1 thread, CPU not named: pyannote-segmentation-3.0 + 3D-Speaker ERes2Net RTF 0.297, pyannote-3.0 + NeMo TitaNet-small RTF 0.119; no DER given; its estimate for this PC was 0.2–0.6 per thread — [repo: other_candidates_and_lm.md §5.3](../../research_notes/ASR%20models%20for%20this%20PC/other_candidates_and_lm.md), original [sherpa-onnx diarization models](https://csukuangfj.github.io/sherpa/onnx/speaker-diarization/models.html)

### Inferences
- **Where a label attaches with the least change:** per sentence, written by the PC next to `qwenText` (the re-pass already handles that exact audio cut and already has a `speaker` slot in its result frame). To reach the phone it needs a new field in `/v1/sync/pull` and in `/v1/sync/captures`; the phone column `speakerId` already exists, so no phone migration is needed for a plain string.
- **A sentence is not a speaker turn.** Boundaries come from endpoints and punctuation, most sentences touch their neighbours, and one in ten is longer than 20 s. Two people answering each other quickly will often share one sentence. A per-sentence label is then either the majority speaker or "several"; exact attribution needs spans inside the sentence, which the current record does not have (and FireRedASR2 through sherpa-onnx gives no word times to split by).
- **Diarization needs longer context than the re-pass gives a model.** The re-pass feeds isolated cuts of a few seconds. Telling speakers apart and keeping the same label across an hour needs either whole captures (1–15 minutes each, plus linking across captures) or a stored voice profile per known person. The second is what STT-9 and the household note foresee, and the designs treat stored voiceprints as a consent matter that is not yet decided.
- **A speaker label is not the archive owner.** Archives are per person by which phone recorded; a label says whose voice is in a sentence inside one person's archive. The records model deliberately has no owner column, so the label must be a separate, optional field with "unknown" as a first-class value (REC-12's classes: user, another speaker, media, unknown).
- **Budget:** the archive engine already uses the whole 10-hour daily allowance on two-phone days. A diarizer on 11.7 hours of speech would add about 1.4–3.5 node-hours a day at the published sherpa-onnx speeds (RTF 0.12–0.30, unnamed CPU), or 2.3–7 hours at the earlier note's estimate for this PC (0.2–0.6); this is my arithmetic from the figures above. It competes with the re-pass unless it runs on the GPU machine.
- **Deadline:** labels can only be made while the audio exists; by default the phone deletes audio after 60 days at most, and the PC archive is the copy the re-pass reads.
- **Quiet far-field audio is the real condition.** Sentences sit around −40 dBFS and a standard VAD missed most of the speech without gain. Any speaker model will see the same audio, so the level normalisation the re-pass already applies would be needed in front of it too.

### Gaps
- The PC archive's table definition (`archive.py`) was not read line by line; the field list above comes from the design and protocol documents. Whether a spare speaker field exists in the PC's encrypted sentence body is therefore unconfirmed (the documents list none).
- How long the PC keeps audio (as opposed to the phone's 30/60 days) was not established from the files read.
- No document says how often two speakers fall inside one phone sentence on real recordings; it has not been measured.
- No decision exists yet on storing voice profiles (voiceprints) of household members or visitors; the designs only flag it as a concern.
