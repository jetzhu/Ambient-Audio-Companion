# Which speaker-embedding file that sherpa-onnx can load today suits a Chinese-and-English household

Researched 24 Dec 2026. This note closes gaps left by `speaker_identification_and_privacy.md` and `addon_diarization_systems.md` in the same folder; it does not repeat their architecture tables. "EER" is the equal error rate of a same-speaker / different-speaker decision (lower is better). All EERs below are on clean or web-video test sets with full-length utterances unless stated; none is far-field home audio. "Vendor" means the number comes from the people who released the model.

## 1. What the model cards of the five 3D-Speaker checkpoints say (training data, test EER, threshold, licence, date)

### Takeaway
The "zh_en advanced" CAM++ is confirmed bilingual by its card ("trained on large-scale Chinese and English speaker datasets") and is the only one of the five with a published EER in both languages: 5.98 % on CN-Celeb and 1.16 % on VoxCeleb1-O (vendor). The four "zh-cn common" checkpoints were trained on about 200k Mandarin speakers and publish a CN-Celeb EER only (2.79–5.66 %); none publishes an English number, hours of training audio, or a named dataset.

### Cited Findings

**The five cards, read from the README files on ModelScope (all Apache License 2.0, all 16 kHz)**

| Card (`iic/...`) | Language tag | Training data, in the card's words | Test EER on the card | Threshold used in the card's example | File in the sherpa-onnx release |
|---|---|---|---|---|---|
| `speech_campplus_sv_zh-cn_16k-common` | cn | "大型中文说话人数据集…包含约200k个说话人" (a large Chinese speaker set, about 200k speakers) | CN-Celeb test 4.32 % (same architecture trained on about 3k speakers: 6.78 %) | 0.31 | 28.28 MB |
| `speech_campplus_sv_zh_en_16k-common_advanced` | cn, en | "本模型使用大规模中文和英文说话人数据集进行训练" (large-scale Chinese and English speaker sets); tag "大规模中英文数据集训练"; no speaker count, no hours, no dataset names | CN-Celeb test 5.98 %, minDCF 0.3805; VoxCeleb-O 1.16 %, minDCF 0.1271 (p_target 0.01) | 0.33 | 28.28 MB |
| `speech_eres2netv2_sv_zh-cn_16k-common` | cn | about 200k Chinese speakers, "可以对16k采样率的中文音频进行识别" | CN-Celeb test 3.81 % | 0.365 | 71.44 MB |
| `speech_eres2net_base_200k_sv_zh-cn_16k-common` | cn | same sentence, about 200k Chinese speakers | CN-Celeb test 5.66 % | 0.372 | 39.59 MB |
| `speech_eres2net_sv_zh-cn_16k-common` | cn | same sentence, about 200k Chinese speakers | CN-Celeb test 2.79 % | 0.365 | 220.62 MB |

Sources: [CAM++ zh-cn card](https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common/resolve/master/README.md), [CAM++ zh_en advanced card](https://www.modelscope.cn/models/iic/speech_campplus_sv_zh_en_16k-common_advanced/resolve/master/README.md), [ERes2NetV2 card](https://www.modelscope.cn/models/iic/speech_eres2netv2_sv_zh-cn_16k-common/resolve/master/README.md), [ERes2Net-base 200k card](https://www.modelscope.cn/models/iic/speech_eres2net_base_200k_sv_zh-cn_16k-common/resolve/master/README.md), [ERes2Net card](https://www.modelscope.cn/models/iic/speech_eres2net_sv_zh-cn_16k-common/resolve/master/README.md); file sizes from the [sherpa-onnx release asset list](https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/speaker-recongition-models).

- All these EERs are vendor numbers (Alibaba). The cards give no conditions beyond the test-set name (no trial list, no score normalisation statement).
- The threshold is the `thr` value in each card's demo widget and example code. The cards do not call it recommended; they say "可以自定义得分阈值…阈值越高，判定为同一人的条件越严格" (the threshold can be set; higher is stricter) — [CAM++ zh_en advanced card](https://www.modelscope.cn/models/iic/speech_campplus_sv_zh_en_16k-common_advanced/resolve/master/README.md)
- The advanced card states its purpose: "该模型使用大规模的中英文说话人数据集进行训练，适用于中英文语种的说话人识别任务" (trained on large-scale Chinese and English data, suited to speaker recognition in Chinese and English). It does not say what "advanced" means — [CAM++ zh_en advanced card](https://www.modelscope.cn/models/iic/speech_campplus_sv_zh_en_16k-common_advanced/resolve/master/README.md)
- No card gives hours of training audio, embedding size or parameter count.

**Dates**
- `speech_campplus_sv_zh_en_16k-common_advanced`: created 2 Feb 2024, last updated 24 Jun 2024; 1,348,161 downloads on the day read — [ModelScope model metadata](https://www.modelscope.cn/api/v1/models/iic/speech_campplus_sv_zh_en_16k-common_advanced)
- From the 3D-Speaker README's news list: "ERes2Net and CAM++ pretrained models released, trained on a Mandarin dataset of 200k labeled speakers" 2023.5; ERes2Net-base on 200k speakers 2023.11; ERes2NetV2 on 200k speakers 2024.8; ONNX runtime scripts 2024.4. The README does not mention the zh_en advanced model at all — [3D-Speaker README](https://github.com/modelscope/3D-Speaker)
- The 3D-Speaker-Toolkit paper (v3, 27 Dec 2024) does not describe the 200k-speaker set or any bilingual CAM++ — [3D-Speaker-Toolkit paper](https://arxiv.org/html/2403.19971)

**The ONNX copies changed in November and December 2026**
- The CAM++ exports in the sherpa-onnx release were faulty until 19 Nov 2026: with onnxruntime 1.28 or older the embedding depended on the input length (cosine 0.15 between 2.0 s and 2.3 s of the same silence, against 0.999 in PyTorch). Lowest cosine to the PyTorch model across 47 input lengths, onnxruntime 1.28.0: English VoxCeleb CAM++ −0.10 before the fix, 1.000000 after; zh-cn common CAM++ 0.51 before, 1.000000 after. The zh_en advanced file "uses the same code path" and was not tested separately. ERes2Net exports were not affected. The maintainer replaced the files in the release on 19 Nov 2026 — [sherpa-onnx PR #4237](https://github.com/k2-fsa/sherpa-onnx/pull/4237)
- WeSpeaker's CAM++ export had a different fault (a no-op `Pad` fused into the pooling by onnxruntime 1.21 and later), fixed by a script change; the WeSpeaker ResNet files "come out byte-identical" — [sherpa-onnx PR #4237](https://github.com/k2-fsa/sherpa-onnx/pull/4237)
- Release asset dates on 24 Dec 2026: all nine 3D-Speaker files 2026-11-19; all nine WeSpeaker files 2026-12-07; the three NeMo files 2024-10-14; a `checksum.txt` dated 2026-12-24 — [sherpa-onnx release asset list](https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/speaker-recongition-models)
- AAC's PC speech service pins `sherpa-onnx==2.0.4` and `onnxruntime==1.32.0` — [repo: speech/pyproject.toml](../../speech/pyproject.toml)

### Inferences
- **The file name told the truth, with a cost.** Against the single-language CAM++ models, the bilingual one gives up accuracy on both sides: 5.98 % on CN-Celeb against 4.32 % for the 200k-Mandarin CAM++, and 1.16 % on VoxCeleb1-O against 0.65–0.73 % for the VoxCeleb-trained CAM++ (the latter from the sibling note). So "advanced" does not mean better on Chinese than "common".
- **On Chinese alone the ranking by vendor EER is** ERes2Net 220 MB (2.79 %) < ERes2NetV2 71 MB (3.81 %) < CAM++ 28 MB (4.32 %) < ERes2Net-base 200k 40 MB (5.66 %) < CAM++ zh_en advanced 28 MB (5.98 %). CN-Celeb is web video in eleven genres including singing and interviews, so these differences mix language with genre.
- **Any CAM++ file obtained before 19 Nov 2026 should be replaced**, and the copy should be taken from the GitHub release and checked against `checksum.txt`. The fault depends on the onnxruntime version (3D-Speaker exports: 1.28 or older; WeSpeaker CAM++ exports: 1.21 or newer). Which onnxruntime the sherpa-onnx builds on the PC and on the phone link internally was not checked, so the safe course is the corrected files on both.
- The ModelScope thresholds (0.31–0.372, cosine similarity) come from Alibaba's own feature extraction on clean pairs. They are a starting point for `SpeakerEmbeddingManager.search`, not a setting to trust for far-field sentences.

### Gaps
- What the zh_en advanced model was trained on (which corpora, how many speakers per language, hours) is not published anywhere I could find: not on the card, the README, or the toolkit paper.
- Hours of the 200k-speaker Mandarin set and how it was collected: not published.
- No EER on the 3D-Speaker test set, on far-field audio or on short segments for any of the five released checkpoints.
- Whether the copy in the sherpa-onnx author's Hugging Face collection (`csukuangfj/speaker-embedding-models`, the source named in the sibling notes) was also replaced on 19 Nov 2026 was not checked.
- The Hugging Face mirrors of these cards (for example `funasr/campplus`) were not re-read; the ModelScope cards are the originals.

## 2. Published results for Mandarin-trained checkpoints on English trials, and English-trained files on Chinese trials

### Takeaway
For the exact files there is one cross-language pair of numbers (the zh_en advanced CAM++, above) and nothing else: no VoxCeleb result exists for the four 200k-Mandarin checkpoints, and no CN-Celeb result for the WeSpeaker VoxCeleb files or the NeMo TitaNet files. Indirect evidence says an English-only model loses a lot on Chinese web video (11.5–17.8 % EER in a 2022 study, against about 1–2 % on VoxCeleb), and one independent user ran the zh_en advanced CAM++ on English meetings inside sherpa-onnx with usable results.

### Cited Findings

**The exact files on their own language**
- WeSpeaker VoxCeleb models, vendor table (Vox1-O / E / H, cleaned lists): ResNet34-TSTP-emb256 0.867 / 1.049 / 1.959 % plain, 0.659 / 0.821 / 1.437 % with large-margin fine-tuning, AS-Norm and QMF; CAM++ 0.803 / 0.932 / 1.860 % plain, 0.659 / 0.803 / 1.569 % with large-margin fine-tuning and AS-Norm — [WeSpeaker VoxCeleb v2 results](https://github.com/wenet-e2e/wespeaker/blob/master/examples/voxceleb/v2/README.md)
- The same WeSpeaker checkpoints re-measured by another group (random 4-second windows, cosine scoring, Sept 2026): CAM++ 0.787 / 0.928 / 1.824 %; ResNet34-LM 0.814 / 0.933 / 1.679 %; ECAPA512-LM 0.877 / 1.071 / 1.968 %. English only; no CN-Celeb — [ReDimNet2+ paper, Table 2](https://arxiv.org/html/2609.37014)
- WeSpeaker CN-Celeb ResNet34 (the `wespeaker_zh_cnceleb_resnet34` files), vendor, CN-Celeb evaluation list: 7.134 % plain, 6.652 % with large-margin fine-tuning, 6.119 % with large-margin, AS-Norm and QMF; ResNet221 5.655 % — [WeSpeaker CN-Celeb v2 results](https://github.com/wenet-e2e/wespeaker/blob/master/examples/cnceleb/v2/README.md)

**English-trained models on Chinese (not the exact files)**
- EDITnet (Chinese University of Hong Kong, June 2022): models trained on VoxCeleb2 and applied directly to the CN-Celeb test set (3,604,800 pairs): ECAPA-TDNN-512 17.78 %, TDNN 14.25 %, SE-ResNet34 11.50 %, while the same three score 1.12 %, 2.02 % and 1.30 % on VoxCeleb1-O. ECAPA-512 trained on CN-Celeb itself: 13.26 %; VoxCeleb2 model fine-tuned on CN-Celeb with labels: 10.19 %. "This shows the great mismatch between the two domains." Their scoring cuts utterances into 2-second pieces and averages — [EDITnet](https://arxiv.org/pdf/2206.07548)
- The original CN-Celeb paper: a VoxCeleb-trained system scored 15.52 % on CN-Celeb.E against 3.75 % on SITW **(search summary, page not opened)** — [CN-Celeb paper](https://arxiv.org/abs/1911.01799)
- A 2026 model shows the same direction with a smaller gap: ReDimNet2-B6 without CN-Celeb2 in training 7.49 % on CN-Celeb, with it 3.59 % — [sibling note §1](speaker_identification_and_privacy.md), original [ReDimNet2 wiki](https://github.com/PalabraAI/redimnet2/wiki)
- A multilingual-web model on other languages: a ResNet-34 trained on VoxBlink2 scores 0.39 / 0.62 / 1.11 % on Vox1-O / E / H but 3.34 % on Tidy-M (Common Voice read speech, 81 languages) and 4.10 % on Tidy-X (speakers recorded in two or more languages); for single languages it is far worse before fine-tuning: Odia 29.51 %, Czech 26.67 %, Kabyle 15.43 %, falling to 0.87 %, 1.57 % and 0.37 % after fine-tuning on that data (Jan 2026) — [TidyVoice dataset paper](https://arxiv.org/html/2601.16358)

**A bilingual checkpoint on English meetings, independent**
- A sherpa-onnx user ran pyannote segmentation-3.0 + `3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx` (the export from before 19 Nov 2026) on 31 English meeting recordings (15 AMI, 16 ICSI; 163 true speakers), macOS arm64, clustering threshold 0.90. Scored against human word-level annotation with each speaker mapped to one label, accuracy was 90.5 % → 93.3 % (AMI), 92.7 % → 93.8 % and 91.2 % → 95.3 % (two ICSI sets) going from sherpa-onnx 2.0.1 to 2.0.3 (25–26 Nov 2026). The reporter notes: one embedding model, one machine, other models not measured — [sherpa-onnx issue #4303](https://github.com/k2-fsa/sherpa-onnx/issues/4303)

**Searches that found nothing**
- The cards, the 3D-Speaker README, the 3D-Speaker-Toolkit paper and one web search for the checkpoint names with "VoxCeleb" returned no English result for `speech_campplus_sv_zh-cn_16k-common`, `speech_eres2netv2_sv_zh-cn_16k-common`, the 200k ERes2Net-base or the 220 MB ERes2Net — [3D-Speaker README](https://github.com/modelscope/3D-Speaker), [3D-Speaker-Toolkit paper](https://arxiv.org/html/2403.19971)
- The ReDimNet2+ paper, which benchmarks public checkpoints, includes no 3D-Speaker checkpoint, no TitaNet and no CN-Celeb column — [ReDimNet2+ paper](https://arxiv.org/html/2609.37014)

### Inferences
- **An English-only file is the riskier choice for this household.** Every measurement of an English-trained model on CN-Celeb shows a large loss (7 to 16 times the same model's VoxCeleb EER in the 2022 study; twice the bilingual-trained model's CN-Celeb EER in 2026). Part of that is CN-Celeb's genres, not Mandarin as such, so the loss on plain Mandarin conversation is probably smaller, but nobody has published it.
- **The opposite direction (Mandarin-trained on English) has no number at all.** The 200k-Mandarin checkpoints may well work on English (speaker models carry much across languages, and Chinese speech collections often contain some English), but that is an expectation, not evidence.
- **The zh_en advanced CAM++ is therefore the file to offer first**: it is the only loadable file with a vendor number in both languages and an independent sign of life on English meetings. ERes2NetV2 zh-cn is the candidate to compare it with on the household's own Chinese and English samples, since it is 2 points better on CN-Celeb.
- A test on own audio is cheap and decisive here: a few minutes per person in each language, scored same-language and cross-language, would answer what no publication does.

### Gaps
- No published EER on VoxCeleb1-O/E/H for any of the four 200k-Mandarin checkpoints.
- No published CN-Celeb (or any Chinese) EER for `wespeaker_en_voxceleb_resnet34_LM`, `wespeaker_en_voxceleb_CAM++_LM`, `nemo_en_titanet_small` or `nemo_en_titanet_large`.
- TitaNet-small's own VoxCeleb EER was not retrieved in this round (TitaNet-large: 0.66 %, see the sibling note).
- A search summary claimed a ResNet34 trained on CN-Celeb scoring 7.73 % on VoxCeleb1 in a March 2026 attack paper; the first 100,000 characters of that page did not contain it, so it is not used — [Scores Know Bob's Voice](https://arxiv.org/html/2603.02781)
- The 3D-Speaker, FunASR and WeSpeaker issue trackers were not searched one by one; only the sherpa-onnx tracker turned up measurements.

## 3. Cross-language trials: TidyVoice 2026, read from the pages

### Takeaway
None of the five TidyVoice pages read (dataset paper, evaluation plan, challenge site, two system papers) names the 40 training languages, so whether Mandarin is among them remains unconfirmed; English is (about 23 % of development utterances). On the development set a cross-language target costs the baseline 2.97 % → 5.19 % EER and the third-placed system 1.19 % → 1.62 %, so the penalty for enrolling in one language and testing in another is roughly a factor of 1.4–2, not a collapse. No result exists for a Mandarin-enrolled, English-tested speaker with CAM++, ERes2NetV2, SimAM-ResNet34 or ReDimNet2.

### Cited Findings

**The data**
- TidyVoice is cut from Mozilla Common Voice (read sentences). Tidy-M: 212,617 monolingual speakers, 81 languages, 8,138 hours. Tidy-X: 4,474 speakers who recorded in two or more languages, 40 languages, 457 hours (train 3,666 speakers / 370 h; test 808 / 87 h). The text names only English ("en", about 40K training speakers in Tidy-M), Turkish, Odia, Czech and Kabyle; the full language list is in a figure that could not be read. Chinese is not mentioned in the text (22 Jan 2026) — [TidyVoice dataset paper](https://arxiv.org/html/2601.16358)
- The challenge's evaluation set has 2,200 speakers and 38 languages "not present in the training and development data"; the plan lists no languages (arXiv v1 29 Jan 2026) — [TidyVoice 2026 evaluation plan](https://arxiv.org/html/2601.21960)
- The challenge site front page says "around 40 languages" and "38 additional languages" and names none — [TidyVoice 2026 site](https://tidyvoice2026.github.io/)
- "English contributes about 23% of utterances" in the development set; high-resource languages "such as English and German" dominate the overall figure; Chinese is not mentioned — [Hosseini-Kivanani, TidyVoice system paper, 24 Jul 2026](https://arxiv.org/html/2607.22923)

**Baseline (SimAM-ResNet34 pretrained on VoxBlink2 + VoxCeleb2, fine-tuned on the Tidy-X training part; checkpoint released as `areffarhadi/Resnet34-tidyvoiceX-ASV`)**

| Development set: target trial | non-target trial | Baseline EER | Third-placed system (Dual-LoRA, w2v-BERT 2.0) |
|---|---|---|---|
| same language | different language | 0.88 % | 0.22 % |
| different language | different language | 1.79 % | 0.40 % |
| same language | same language | 2.97 % | 1.19 % |
| different language | same language | 5.19 % | 1.62 % |
| overall | | 3.07 % (minDCF 0.82) | 0.91 % |

Sources: [TidyVoice 2026 evaluation plan, Tables 2–3](https://arxiv.org/html/2601.21960), [Dual-LoRA paper, Table 2, 30 Apr 2026](https://arxiv.org/html/2604.26327)

- Evaluation set, baseline: all languages (`tv26_eval-A`, 4.0 M trials) 9.058 % EER, minDCF 0.65; unseen languages only (`tv26_eval-U`, 1.28 M trials) 11.59 %, 0.60 — [TidyVoice 2026 evaluation plan, Table 4](https://arxiv.org/html/2601.21960)
- Third place (fusion of SimAM-ResNet100, ResNet293 and w2v-BERT 2.0, pretrained on an internal corpus of about 18k hours and 396 languages): development 0.73 %, eval-A 2.43 %, eval-U 2.84 % — [Dual-LoRA paper, Table 5](https://arxiv.org/html/2604.26327)
- A lighter entry that keeps the baseline network and only changes the scoring (removing language directions from the embedding, then AS-Norm): development 2.97 % (cosine) → 2.70 % (AS-Norm) → 2.18 %; evaluation 8.40 % overall on the first task and 12.15 % on the second. Per condition on the first task: cross-language target with cross-language non-target 7.08 %, cross-language target with same-language non-target 8.93 %, same-language target with cross-language non-target 6.77 %, same-language both 8.63 % — [Hosseini-Kivanani, TidyVoice system paper](https://arxiv.org/html/2607.22923)
- Fine-tuning on Tidy data makes VoxCeleb results worse: ResNet-34 trained on VoxBlink2 0.39 % on Vox1-O; after fine-tuning on Tidy-M 1.15 %; after Tidy-X 3.37 % — [TidyVoice dataset paper, Table 2](https://arxiv.org/html/2601.16358)

**Other models**
- The ReDimNet2+ paper trains on TidyVoice among seven corpora but reports no TidyVoice, CN-Celeb or cross-language test — [ReDimNet2+ paper](https://arxiv.org/html/2609.37014)
- No TidyVoice page read reports CAM++, ERes2NetV2 or ReDimNet2 as a compared system — [Dual-LoRA paper](https://arxiv.org/html/2604.26327), [Hosseini-Kivanani](https://arxiv.org/html/2607.22923)

### Inferences
- **Language of the impostor matters more than language of the enrolment.** In both systems the worst case is a same-language impostor against a cross-language genuine trial. A household is exactly that case: every family member speaks the same two languages, so a model must tell them apart in the same language while recognising each one across languages.
- **The size of the penalty is tolerable.** A factor of 1.4–2 on EER is small beside the factors from short sentences and distance in the sibling note (3 to 20 times). Enrolling each person with samples in both languages removes most of it in principle, since each test sentence then has a same-language reference.
- **Languages the model never saw are the real danger** (3 % → 9–12 % for the baseline). That is an argument for a model whose training data includes both Mandarin and English, which the zh_en advanced CAM++, ReDimNet2 "multi" and VoxBlink2 models claim and the 200k-Mandarin and VoxCeleb files do not.
- TidyVoice is read speech into a personal microphone by volunteers. It says nothing about far-field conversation.

### Gaps
- Whether Mandarin (zh-CN, zh-TW) is among the 40 Tidy-X languages or the 38 evaluation languages: not stated in any page's text; the dataset paper's Figure 1 would settle it.
- No result anywhere for Mandarin enrolment with English test (or the reverse) per language pair, and none for sentences that switch language inside.
- The challenge's final ranking and the winner's scores were not on the pages read (the results page of the site was not opened). The Hosseini-Kivanani paper says its system "ranks at the top of the leaderboard" while reporting 8.40 %, far behind the third-placed fusion's 2.43 %; the two papers may refer to different tracks or dates. Unresolved.
- The earlier note's "2.97–3.07 %" for the baseline is now explained: 3.07 % is the overall development figure, 2.97 % the same-language condition (and one participant's re-run).

## 4. Multilingual alternatives that exist as ONNX: WeSpeaker SimAM-ResNet (VoxBlink2) and ReDimNet2

### Takeaway
WeSpeaker publishes ONNX files for SimAM-ResNet34 and SimAM-ResNet100 trained on VoxBlink2 (0.37–0.42 % and 0.20–0.23 % on VoxCeleb1-O after VoxCeleb2 fine-tuning), but they have no published Chinese EER, the training data is licensed non-commercial share-alike, and they are not in sherpa-onnx's release; sherpa-onnx's conversion script would probably accept them. ReDimNet2 now has at least fifteen community ONNX exports on Hugging Face, including the bilingual-trained B6, but they take a 72-band mel input that sherpa-onnx's extractor does not produce, and none is checked against the published EER.

### Cited Findings

**WeSpeaker SimAM-ResNet (VoxBlink2)**
- WeSpeaker lists four multilingual models with both a checkpoint and a "runtime" ONNX file, hosted on ModelScope: SimAM-ResNet34 and SimAM-ResNet100 trained on VoxBlink2, and "_ft" versions fine-tuned on VoxCeleb2. They are not in WeSpeaker's Hugging Face table. The page gives no EER — [WeSpeaker pretrained models](https://github.com/wenet-e2e/wespeaker/blob/master/docs/pretrained.md)
- EER on Vox1-O / E / H for the fine-tuned versions with large-margin fine-tuning (vendor): SimAM-ResNet34 (25.2 M parameters) 0.415 / 0.615 / 1.121 %, with AS-Norm and QMF 0.372 / 0.559 / 0.997 %; SimAM-ResNet100 (50.2 M) 0.229 / 0.458 / 0.868 %, with AS-Norm and QMF 0.202 / 0.421 / 0.795 %. No CN-Celeb figure on the page — [WeSpeaker VoxCeleb v2 results](https://github.com/wenet-e2e/wespeaker/blob/master/examples/voxceleb/v2/README.md)
- Without the VoxCeleb2 fine-tuning the web-trained model is worse on VoxCeleb: SimAM-ResNet100 trained on VoxBlink2 only 0.893 % on Vox1-O, on VoxCeleb2 only 0.606 %, VoxBlink2 then VoxCeleb2 0.340 % (before large-margin fine-tuning; 16 Jul 2024) — [VoxBlink2 paper, Table 3](https://arxiv.org/html/2407.11510)
- VoxBlink2: 111,284 speakers, 9,904,382 utterances, 16,672 hours from YouTube, found with a keyword list "spanning 18 languages"; the paper gives no share per language and no Chinese test — [VoxBlink2 paper](https://arxiv.org/html/2407.11510)
- Licence: "The dataset is licensed under the CC BY-NC-SA 4.0 license" — [VoxBlink2 scripts README](https://github.com/VoxBlink2/ScriptsForVoxBlink2); WeSpeaker: "The pretrained model in WeNet follows the license of it's corresponding dataset" — [WeSpeaker pretrained models](https://github.com/wenet-e2e/wespeaker/blob/master/docs/pretrained.md)
- Not in sherpa-onnx's release: its 36 assets are nine 3D-Speaker files, nine WeSpeaker files (VoxCeleb CAM++, CAM++_LM, ResNet34, ResNet34_LM, ResNet152_LM, ResNet221_LM, ResNet293_LM; CN-Celeb ResNet34 and ResNet34_LM), three NeMo files, test recordings and a checksum file. No VoxBlink, SimAM or ReDimNet file — [sherpa-onnx release asset list](https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/speaker-recongition-models)
- sherpa-onnx's script for WeSpeaker files adds the metadata its extractor needs (`framework=wespeaker`, `sample_rate`, `output_dim`, `normalize_samples=0`, `feature_normalize_type=global-mean`) to an existing ONNX file. Its only checks are structural: one input shaped `[B, T, 80]`, one output shaped `[B, dim]`. It has no check on the architecture — [sherpa-onnx add_meta_data.py](https://github.com/k2-fsa/sherpa-onnx/blob/master/scripts/wespeaker/add_meta_data.py)

**ReDimNet2**
- WeSpeaker lists ReDimNet2-B6-LM (VoxCeleb, English) with a checkpoint on Hugging Face and no ONNX link; it reproduced the authors' 0.29 / 0.52 / 0.99 % as 0.276 / 0.518 / 1.003 % with the official checkpoint — [WeSpeaker pretrained models](https://github.com/wenet-e2e/wespeaker/blob/master/docs/pretrained.md), [WeSpeaker VoxCeleb v2 results](https://github.com/wenet-e2e/wespeaker/blob/master/examples/voxceleb/v2/README.md)
- A Hugging Face search for "redimnet2" on 24 Dec 2026 returns 46 repositories, 15 of them tagged or named ONNX. Among them: `soniqo/ReDimNet2-B6-ONNX-FP32` (25 Jul 2026), `mediainbox/redimnet2-b6-onnx` (25 Aug 2026), `suprim/redimnet2-plus-onnx` (22 Oct 2026), `diarizeapp/redimnet2-b3-onnx` (1 Nov 2026), `diarizeapp/redimnet2-b6-multi-onnx` (5 Dec 2026), `chrissmartin/redimnet2-plus-onnx` (8 Dec 2026). Only the listing was read for most of them, not the files — [Hugging Face model search](https://huggingface.co/api/models?search=redimnet2&limit=50)
- `diarizeapp/redimnet2-b6-multi-onnx`: exported from the official `PalabraAI/redimnet2` with `model_name=b6`, `train_type=lm`, `dataset=vb2+vox2+cnc2_v0` (the bilingual-trained B6); MIT; input `feats` of shape `[batch, 1, 72, frames]` (a 72-band mel spectrogram at 16 kHz), output a 192-number normalised embedding; files fp16 24.6 MiB and int8 44.5 MiB, with cosine 0.999997 and 0.999515 to the fp32 model; meant for onnxruntime; the card gives no EER check, no speed figure and does not mention sherpa-onnx — [diarizeapp/redimnet2-b6-multi-onnx card](https://huggingface.co/diarizeapp/redimnet2-b6-multi-onnx)
- The ReDimNet2+ authors themselves ran ONNX: their fp32 ONNX gives the same EER as PyTorch (0.489 % on Vox1-O with fixed 6-second segments in that table) at about the same speed, fp16 ONNX about 1.9 times faster (hardware not captured in what was read; 29 Sep 2026) — [ReDimNet2+ paper, Table 13](https://arxiv.org/html/2609.37014)
- WeSpeaker notes that only its U³-xi models cannot be exported ("TorchScript and ONNX export are not supported for the U³-xi models") — [WeSpeaker VoxCeleb v2 results](https://github.com/wenet-e2e/wespeaker/blob/master/examples/voxceleb/v2/README.md)

### Inferences
- **SimAM-ResNet34 (VoxBlink2) into sherpa-onnx: likely a one-script job, unproven.** WeSpeaker's ONNX files normally take 80-band filter-bank features with named batch and time dimensions, which is all the script checks. Nobody was found reporting that they did it. File sizes are not on the pages read; at 4 bytes per parameter they would be about 100 MB (ResNet34, 25.2 M) and 200 MB (ResNet100, 50.2 M), my arithmetic.
- **Its licence is the weaker point.** If the weights follow the dataset licence, they are CC BY-NC-SA 4.0: fine for a person running them at home, a problem for a paid hosted service or a product sold with the model. No page states a licence for the weights themselves.
- **Its bilingual claim is weaker than it looks.** "18 languages" of YouTube keywords with no published share of Chinese, no Chinese test, and 3–4 % EER on Common Voice read speech before fine-tuning. It is not better evidenced for Mandarin than the zh_en CAM++.
- **ReDimNet2 "multi" B6 is the best-evidenced bilingual model (0.26 % VoxCeleb1-O, 3.59 % CN-Celeb, authors' numbers) and it does now exist as ONNX**, which corrects the sibling note's gap. It will not load in sherpa-onnx's `SpeakerEmbeddingExtractor` as shipped, because that computes 80-band Kaldi-style features and expects WeSpeaker, 3D-Speaker or NeMo metadata; it could run on the PC through plain onnxruntime (already a pinned dependency of the speech service) with its own mel front-end. On the phone it would need new native code. A community export should be verified against the PyTorch model on a public trial list before use.
- At 13 GMACs, B6 costs about what ERes2NetV2 does (12.6 G FLOPs) and roughly seven times CAM++ (1.72 G), from the sibling note's figures; the papers may not count operations the same way, so this is a rough ratio.

### Gaps
- No CN-Celeb or other Chinese EER for the WeSpeaker SimAM-ResNet34 / ResNet100 VoxBlink2 files.
- Exact sizes and input signature of WeSpeaker's SimAM ONNX files were not read (the ModelScope file pages were not opened); no report of loading them in sherpa-onnx was found.
- No explicit licence for the VoxBlink2-trained weights.
- None of the community ReDimNet2 ONNX repositories was found with an EER check after export, a CPU timing, or a sherpa-onnx integration; the sherpa-onnx tracker was not searched specifically for a ReDimNet request.
- Whether the ReDimNet2 mel front-end (72 bands, described as "STFT-free") can be reproduced exactly outside the authors' code was not checked.

## 5. Published accuracy of sherpa-onnx's own diarization pipeline, and the thresholds people use

### Takeaway
There is still no official DER for sherpa-onnx's diarizer and none at all on a Chinese set. What exists are three user measurements from November 2026, all on English meetings: with the true speaker count given, 23 % DER (TitaNet-small) and 28 % (WeSpeaker ResNet34-LM) on four AMI headset excerpts at the strictest scoring; without the count, the default threshold of 0.5 produces tens of speakers, and users settle on 0.8–0.9. The much worse CAM++ results in two of those reports were measured before, or on the day, the faulty CAM++ export described in section 1 was replaced, so they may show that fault and not the model.

### Cited Findings

**DER measured by a contributor (PR merged 19 Nov 2026, shipped in v2.0.3)**
- Setup: first 10 minutes of four AMI meetings (ES2004a, IS1009a, TS3003a, EN2002a), headset-mix audio, `pyannote.metrics`, no collar, overlap included, the same segmentation model in all runs (not named in the text read). "Before → after" is the change the PR makes: only windows with at least 20 % clean speech of a speaker are clustered, the rest are assigned to the nearest centre — [sherpa-onnx PR #4240](https://github.com/k2-fsa/sherpa-onnx/pull/4240)

| Embedding file | Speaker count given (4): total DER before → after | Threshold 0.5, no count: total DER before → after |
|---|---|---|
| `nemo_en_titanet_small` | 26.7 → 23.1 % | 68.6 → 59.1 % |
| `wespeaker_en_voxceleb_resnet34_LM` | 33.4 → 27.6 % | 59.2 → 56.4 % |
| `3dspeaker_speech_campplus_sv_en_voxceleb_16k` | 54.2 → 54.0 % | not reported |

- Per meeting the change is not uniform: TS3003a gets worse with the count given (TitaNet-small 11.6 → 20.4 %), because one person talks 97 % of the time and the others' short turns are filtered out, splitting the main speaker in two — [sherpa-onnx PR #4240](https://github.com/k2-fsa/sherpa-onnx/pull/4240)
- With threshold 0.5 the author says DER is high because "that value gives too many speakers with these models"; on EN2002a with TitaNet-small the detected speakers went from 69 to 36 — [sherpa-onnx PR #4240](https://github.com/k2-fsa/sherpa-onnx/pull/4240)
- A 5-minute two-speaker debate in Spanish, count given: share of words given to the right speaker 50.7 % → 95.2 % with TitaNet-small and with ResNet34-LM; 61.1 % → 68.9 % with the 3D-Speaker English CAM++ — [sherpa-onnx PR #4240](https://github.com/k2-fsa/sherpa-onnx/pull/4240)

**Speaker counts without a given number**
- Segmentation-3.0 + zh_en advanced CAM++ (old export), threshold 0.90, 31 AMI and ICSI meetings: output labels against true speakers, v2.0.1 → v2.0.3: AMI 172 → 52 for 49 speakers; ICSI 105 → 42 for 36 and 251 → 95 for 78. Speakers who never get a label of their own: 0 / 3 / 2 → 4 / 4 / 4. Example: AMI EN2001a (5 speakers) 21 labels → 5 labels with one quiet participant absorbed. With the re-uploaded CAM++ file on 2.0.3: 4, 6 and 1 speakers without a label — [sherpa-onnx issue #4303](https://github.com/k2-fsa/sherpa-onnx/issues/4303)
- The new option `min_active_ratio` (default 0.2) trades these off; at 0.05: AMI 121 labels / 0 lost, ICSI 77 / 3 and 188 / 1; at 0.1: 78 / 3, 56 / 3, 137 / 1. Value 0 reproduces v2.0.1. The reporter suggests a default below 0.2 for meetings. The option was made reachable from the C API and Dart; issue closed 26 Nov 2026 — [sherpa-onnx issue #4303](https://github.com/k2-fsa/sherpa-onnx/issues/4303)
- A desktop app measured on 10 Nov 2026 (before the fixes): segmentation-3.0 + `3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx` on two 4-speaker AMI meetings gave 33 speakers at threshold 0.55, 19 at 0.65, 15 at 0.75, 12 at 0.85, 9 at 0.90 and 8 at 0.95 (DER 66 %) on ES2004a; 24 down to 10 on IS1009c. WeSpeaker ResNet293 gave 36 speakers at 0.55 and took 582 s against 52 s for 17.5 minutes of audio — [openwhispr issue #125](https://github.com/futuregerald/openwhispr/issues/125)

**Thresholds in use**
- sherpa-onnx's Kotlin default: `FastClusteringConfig(numClusters = -1, threshold = 0.5)` — [sibling note](fit_on_aac_hardware_and_pipeline.md), original [OfflineSpeakerDiarization.kt](https://github.com/k2-fsa/sherpa-onnx/blob/master/sherpa-onnx/kotlin-api/OfflineSpeakerDiarization.kt)
- A larger threshold gives fewer speakers; sherpa-onnx's Python example uses 0.90 **(search summary, file not opened)** — [offline-speaker-diarization.py](https://github.com/k2-fsa/sherpa-onnx/blob/master/python-api-examples/offline-speaker-diarization.py)
- zh_en advanced CAM++: 0.90 in the 31-meeting test — [sherpa-onnx issue #4303](https://github.com/k2-fsa/sherpa-onnx/issues/4303); a later PR adds re-clustering without re-running the models, and its author reports that a retry at 0.80 separates voices that 0.90 merged **(search summary, page not opened)** — [sherpa-onnx PR #4518](https://github.com/k2-fsa/sherpa-onnx/pull/4518)
- A downstream app moved from 0.5 to a clustering distance of 0.9 "tuned on AMI room-mic meetings" with a CAM++ file re-exported on 2026-11-19 (as quoted on the PR page; the commit itself was not opened) — [sherpa-onnx PR #4240](https://github.com/k2-fsa/sherpa-onnx/pull/4240)
- For identification by enrolled voice, sherpa-onnx publishes no search threshold; the only published starting values are the ModelScope demo thresholds in section 1 (0.31–0.372).

**The reference run in Jain et al.**
- The paper's phone baseline runs pyannote "segmentation-3.0 and WeSpeaker" through sherpa-onnx v1.13.4 on a Samsung Galaxy S24+; it took about 507 s for a 10-minute clip. The paper gives no DER, no speaker-count accuracy, no clustering threshold and no embedding file name for that run. Its accuracy figures are teacher-speech F1 on its own English and German classroom recordings for the PyTorch pyannote 3.1 pipeline (0.84 and 0.82), not for sherpa-onnx (17 Nov 2026) — [Jain et al., arXiv 2611.23609](https://arxiv.org/html/2611.23609)

**For comparison, not sherpa-onnx**
- 3D-Speaker's own Python pipeline (vendor, conditions not stated on the page): AISHELL-4 10.30 %, AliMeeting 19.73 %, AMI single distant microphone 21.76 %, VoxConverse 11.75 %; pyannote.audio in the same table 12.2 / 24.4 / 22.4 / 11.3 % — [3D-Speaker README](https://github.com/modelscope/3D-Speaker)

### Inferences
- **The poor CAM++ rows are probably a file fault, not the model.** The English CAM++ export had a cosine of −0.10 to its PyTorch original at some input lengths until it was replaced on 19 Nov 2026; the 54 % DER (with the count given) and the 8–33 speakers come from before or on that day, and no one has published a re-run. Neither report states its onnxruntime version, so this is likely, not established. CAM++ results inside sherpa-onnx measured before 19 Nov 2026 should be treated as unreliable. (The zh_en advanced file gave usable results in issue #4303 even as the old export, and the corrected file changed them only a little, so the fault did not hit every file and runtime equally.)
- **Best published figure for the packaged pipeline: about 23–28 % DER on close-talk English meeting audio at the strictest scoring, with the speaker count known.** pyannote's PyTorch pipeline of the same family scores about 19 % on full AMI headset-mix files under the same rule (sibling note), so the ONNX pipeline is behind it, and the excerpts are only 40 minutes in all. Far-field home audio will be worse.
- **Without a known speaker count the packaged clustering over-splits**, even after the v2.0.3 change (52 labels for 49 speakers looks right in total, but 4 quiet speakers vanish while others are split). For a household this means: give the count when it is known, or do not rely on the diarizer's own clusters and instead compare each sentence with enrolled voices, which is the route the sibling notes already prefer.
- **Thresholds do not transfer between embedding files**; every report tuned its own (0.5 unusable, 0.8–0.9 common for CAM++). A value has to be set per file on the household's own audio.
- The PC's sherpa-onnx 2.0.4 contains the November changes; whether the phone's older build does was not established here.

### Gaps
- No DER or speaker-count accuracy for sherpa-onnx's pipeline on any Chinese set (AISHELL-4, AliMeeting) or on VoxConverse, and none on AMI's distant microphone with numbers (one app says it tuned there, without figures).
- No measurement with the zh-cn files (CAM++ common, ERes2NetV2, ERes2Net-base) inside the diarizer, and no DER (only label counts and a word-level accuracy) for the zh_en advanced CAM++.
- No re-run of the CAM++ rows with the corrected export.
- The segmentation model in PR #4240's tests is not named in the text read; segmentation-3.0 is assumed from the file changed (`offline-speaker-diarization-pyannote-impl.h`).
- The sherpa-onnx discussions board was not searched separately from issues and pull requests.
