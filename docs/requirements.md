# AAC — Goals and Requirements

> **Status:** revision 8, 2026-12-09. Folds in six rounds of decisions jet made on 2026-12-07: the product stage, the record levels, where data lives, retention, the hosted option, the privacy settings, and the storage budget. Revision 8 adds jet's decisions of 2026-12-09: several people can share one PC, and each of them can ask that PC directly (section 5.5, QA-9, D17 to D25); forgetting a span is brought forward (section 6.9). Section 8 logs the decisions. Section 10 lists what two design reviews proposed on 2026-12-07; it is not decided except where a row says so.
>
> **Sources:** the repo at `d2bfccf` (app v0.4.5, companion-v0.2.0, last commit 2026-06-04) and what jet stated on 2026-12-07.
>
> This is the first single requirements document in the repo. The detailed design record stays where it was: `docs/tiered-architecture.md`, `docs/decisions.md` (ADR-001 to ADR-019) and `protocol/sync-protocol.md`. This document says what the product must do and how far along it is.
>
> `AAC_PROJECT_CONTEXT.md` refers to an "FRD v0.4". That document is not in the repo or its history, so nothing here is taken from it.

**How to read the status column.** Statuses come from the docs' own completion records, cross-checked against the code being present. "Built" marks what was added on the `dev` branch on 2026-12-07.

| Status | Meaning |
|---|---|
| Done | In the code at v0.4.5 and recorded as verified on a device |
| Built | In the code on the `dev` branch, with unit tests passing on the JVM and on an Android 14 emulator. Not yet run on a phone |
| Partial | Some of it exists; the cell says what is missing |
| Decided | Agreed, in an ADR or by jet (section 8.1), and not built |
| Proposed | My reading of what the goal implies. Needs jet's confirmation |

---

## 1. Goal

### 1.1 The goal (jet, 2026-12-07)

An assistant that runs on my phone, takes notes on everything it captures, and can answer any question I ask from what it has collected. Capture starts with audio and may extend to photos and video. It is a continuous service, and it grows into a capable personal assistant.

That gives four horizons, in order:

| Horizon | Outcome |
|---|---|
| H1 Notes from audio | Everything the phone hears is turned into notes without my doing anything |
| H2 Ask anything | Any question, about any period, is answered from what was collected, with sources |
| H3 More senses | Photos, then video, feed the same notes and the same answers |
| H4 Personal assistant | It moves from answering to helping: reminding, preparing, acting |

### 1.2 Product stage

A prototype, by invitation only, for jet and very close friends and family. This replaces the "toy version" framing in `AAC_PROJECT_CONTEXT.md`.

### 1.3 What the earlier docs aimed at

An Android app that listens passively, transcribes, stores locally and encrypted, and answers questions about a chosen time window (`README.md`). The new goal goes beyond that in four ways:

1. **Notes, not only transcripts.** Today the app's output is a timeline of raw transcript segments.
2. **Any question over everything.** Today a question covers one time window, and the whole window is pasted into the prompt.
3. **More than audio.** The data model and pipeline are audio-specific.
4. **An assistant.** Nothing in the repo defines this.

---

## 2. Principles and constraints

In force as of 2026-12-07:

| ID | Principle |
|---|---|
| P-1 | **Invitation only.** Installed by sideload by people jet invites. No store listing. |
| P-2 | **Personal devices hold the data.** Recordings, transcripts, notes and indexes live on the user's phone and the user's own computer, or a computer shared inside the user's household (section 5.5). We run no service that stores or sees user data. |
| P-3 | **Processing may leave the device; storage does not.** A request can be handled by a local model or by a remote LLM, and the user chooses. Today "remote" means third-party model APIs called with the user's own keys. |
| P-4 | **A PC is optional.** A phone-only setup is supported. A PC adds storage, stronger models and privacy. |
| P-5 | **Room for a hosted option later.** A user without their own local model or storage should one day be able to opt into a paid service we host. That service only processes requests and never stores user data. Nothing is built for this now; the architecture keeps the place for it (section 5.4). |
| P-6 | **Team:** jet and Claude. |
| P-7 | **Platform:** Android phone app in Kotlin and Compose; PC companion in Python. |

Still in force from `AAC_PROJECT_CONTEXT.md`, because jet has not withdrawn them: no iOS, no hardware, no formal GDPR, PIPL or BIPA compliance work, no accounts or login, Keystore-managed keys without a user passphrase. There is no monetisation now; the hosted option of P-5 would be the paid tier. Claude does not make large architecture changes without asking jet. One exception to "no user passphrase" was decided on 2026-12-09: a person who chooses a locked archive on a shared PC has a written-down code or a password for it (HH-13, D24). Several people sharing one PC (section 5.5) does not bring accounts back: a person is an entry the PC's owner creates on the PC, known to it by the key each of their devices was given.

Changed from that document:

- The "toy version" stage is retired (section 1.2).
- "No cloud backend" becomes "none now, and keep the place for one" (P-5).
- "No multi-provider LLM abstraction" was already overtaken by the code: `LlmRouter` routes across three providers.

---

## 3. Where the project stands

The architecture (`docs/tiered-architecture.md`, ADR-013) splits the work into seven stages. Each can run on the phone, on the user's PC, or in the cloud. Capture stays on the phone and stays light; processing is deferred or moved elsewhere so the phone lasts all day.

| Stage | State at v0.4.5 |
|---|---|
| 1 Capture | Built. Continuous background recording, Opus, encrypted, cut at natural pauses |
| 2 Real-time transcription | Built. On-device sherpa-onnx streaming for Chinese and English, or cloud in the Quality profile |
| 3 High-quality re-transcription | Built for on-device Qwen3-ASR and for cloud. The PC path works end to end, but the PC engine is only a stub or faster-whisper |
| 4 Translation | Built. On-device ML Kit or the cloud LLM chain |
| 5 Text export | Minimal. A plaintext `.txt` of all segments through the share sheet |
| 6 Analysis, notes, index | **Not started** at v0.4.5. On `dev`: the record store and index (2026-12-07), notes per section and a daily digest on the phone (2026-12-09). No person or project pages |
| 7 Question answering | Built in its simplest form: one question, one time window, the full window in the prompt, a cloud LLM |

Size and history: about 13,400 lines (Kotlin app plus Python companion), 115 commits from 2026-05-17 to 2026-06-04, nothing since.

H1 lives in stage 6, which was empty at v0.4.5 and now has its first part (build order step 2). H2 needs stage 7 rebuilt on top of stage 6.

---

## 4. Records: four levels

Decided by jet on 2026-12-07. Everything the system knows is one of four kinds of record, each built from the one below.

| Level | Record | What it is | Size | Built from |
|---|---|---|---|---|
| a | Raw capture | The encrypted recording. Audio today; photos and video later | Large. About 28 MB an hour at the current 64 kbps Opus | The microphone |
| b | Transcript | The words that were said, with time, language and, later, speaker. The ground truth for everything above it | Thousands of times smaller than the audio | a |
| c | Note | One coherent section of the day, such as a conversation or a meeting: summary, people, decisions, action items, key facts | Small | b |
| d | Page | A view across notes: the daily digest, a page per person, a page per project. Pages link to notes and to other pages | Small | c and d |

The sizes matter for section 5. Recording 16 to 24 hours a day produces roughly 0.5 to 0.7 GB of audio a day, 14 to 21 GB a month and 170 to 250 GB a year. Transcript text is on the order of 200 KB a day by the repo's estimate of 50K tokens (ADR-008), so about 6 MB a month and 70 MB a year.

| ID | Requirement | Status |
|---|---|---|
| REC-1 | Every record links down to its sources: a page to its notes and pages, a note to its span of transcript, a transcript to its span of audio. Anything the assistant says can be traced to the words and, while the audio is kept, to the sound. | Decided |
| REC-2 | The transcript is the ground truth. Notes and pages are derived from it, can be regenerated from it, and state nothing it does not support. | Decided |
| REC-3 | Transcripts, notes and pages are kept until the user deletes them (section 6.9; HH-12). Nothing else removes them for good. Audio is the level that gets pruned to save space. | Decided; reworded on 2026-12-09 for D25 |
| REC-4 | Audio is deleted only after the best transcription the user has configured has been produced from it. Once the audio is gone the transcript cannot be improved and speakers cannot be re-labelled. | Decided |
| REC-5 | A correction the user makes to a transcript, note or page is never silently overwritten when the record is regenerated. | Built on the phone for notes and pages, and per item inside a note (REC-5a, 2026-12-09). Correcting a transcript is not designed yet |
| REC-6 | Page kinds are open-ended. Day, person and project come first; other topics can be added without changing the schema. | Decided |
| REC-7 | No level assumes audio. A raw capture has a type, a time, an encrypted source file and derived text, so photos and video fit later. | Proposed. Needed now; cheap while building, expensive to retrofit |
| REC-8 | Phone and PC use one record schema, defined once in `protocol/`. | Schema written (`protocol/records.md`), implemented on the phone only |

---

## 5. Where data lives

Decided by jet on 2026-12-07: when the user has a PC, the PC holds the full archive and the index and is the ground truth. It is reached over Tailscale when away from home. The phone keeps its own copy of the text records and a short window of audio. Without a PC, the phone is the ground truth.

### 5.1 Three setups

| Setup | System of record | The phone holds | Full-history answers come from |
|---|---|---|---|
| Phone and PC (the main case) | The PC | All text records up to a storage budget, recent audio, and whatever is not yet synced | The PC, over the LAN or Tailscale |
| Phone only | The phone | Everything, with audio under a retention limit | The phone, with a remote LLM |
| Phone and a hosted service (future) | The phone | Everything, with audio under a retention limit | The phone's own search plus a hosted model (section 5.4) |

One PC can serve several people, such as a family with a home server. Each of them then has the first setup, with their own archive on that PC (section 5.5).

### 5.2 Phone and PC

| ID | Requirement | Status |
|---|---|---|
| STO-1 | The PC holds the complete archive of all four record levels and the index over all of it. Where the phone and the PC disagree, the PC is right. | Decided |
| STO-2 | The phone is authoritative for what it has captured and not yet handed over. It deletes nothing until the PC has confirmed it holds a copy, with one bound: audio older than the maximum keep period (STO-3a) is deleted even without a confirmed copy. Text is never deleted without one. | Decided (D12, D14). The phone's clean-up follows it (CAP-7); the PC side that confirms does not exist |
| STO-3 | Transcripts, notes and pages are kept on both the PC and the phone, because they are small. The phone has its own index over what it holds. When the text records reach a storage budget the user sets, the phone removes the oldest ones the PC has confirmed; they stay available from the PC. | Decided. The default budget is 1 GB and the user can change it (250 MB to 5 GB). Phone side built. It removes nothing yet, because no PC archive exists to confirm copies (step 4) |
| STO-3a | Audio follows two settings. **Keep at least** (default 30 days; 7, 30, 90 or 365 days, or forever): audio younger than this is never deleted, even when the PC already has it. **Keep at most** (default 60 days; 30, 60, 90, 180 or 365 days, or no limit): audio older than this is deleted whatever its state: not copied to the PC, not re-transcribed, or holding speech the phone has no text for (D14). Between the two, audio goes once the PC confirms it, or straight away when there is no PC. The PC keeps all audio unless the user sets a limit. | Decided (D12, D14). Phone side built (CAP-7) |
| STO-4 | Sync runs in both directions. Phone to PC: captures, transcripts, and the user's corrections. PC to phone: improved transcripts, notes and pages. It is incremental, resumes after interruption, and obeys the user's trigger setting (as soon as possible, Wi-Fi while charging, or manual). | Proposed |
| STO-5 | The phone reaches the PC on the home LAN and, anywhere else with internet, over Tailscale. One paired PC has several addresses; the phone tries the LAN first. | Decided |
| STO-6 | When the PC cannot be reached, capture and transcription continue, questions are answered from what the phone holds, and the answer says so if older records had been pruned from the phone. Sync resumes by itself. | Proposed |
| STO-7 | A new or reset phone pairs with the PC and restores its text records from it. | Proposed |
| STO-8 | The PC archive is a documented, portable format (tiered §2 already names plain text and JSONL), so ordinary backup tools can protect it. | Proposed |
| STO-9 | Data is encrypted in transit and at rest on every device that holds it. | Partial. Audio is encrypted on the phone; transcripts on the phone are not; the PC stores nothing yet |

What this asks of the current code:

- **The companion stores nothing today.** It is a stateless transcription endpoint. The archive, the index and the sync endpoints are all new. `protocol/sync-protocol.md` §6 lists them as future work.
- **The phone stores one address per PC.** When that address fails, `CompanionConnector` looks the PC up again by mDNS and overwrites the address. That would replace a Tailscale address with a LAN one. STO-5 needs several addresses per PC identity, which is the `TUNNEL` mode sketched in tiered §5.2.
- **The security pieces carry over.** The instance ID, the token and the pinned certificate are not tied to an address, so they work over Tailscale unchanged. The daemon already listens on all interfaces, so it is reachable on its Tailscale address as it is.

Things to plan for with Tailscale:

- mDNS discovery does not cross a tailnet, so the PC's Tailscale name has to be learned at pairing or typed in.
- On Android, Tailscale occupies the phone's single VPN slot, so it cannot run alongside another VPN.
- The PC has to be on and awake. STO-6 covers the times it is not.
- The app should depend only on "an address that reaches the PC", with Tailscale as the documented default, so another personal VPN works too.

### 5.3 Phone only

The phone is the system of record. Transcripts, notes and pages are kept in full and are never pruned automatically, because there is no other copy; if they reach the storage budget the app warns the user instead. Audio is kept for at least 30 days and, while a better transcription is still pending, for at most 60; both are settings. Notes and answers come from a remote LLM, because no local model on the phone is planned. A phone-only user needs an encrypted export and restore to survive a new phone (Q-8).

### 5.4 Room for a hosted option

Decided by jet on 2026-12-07: the hosted option is a paid service for users who have no local model or storage of their own. It only processes requests and never stores user data, so those users run the phone-only setup of section 5.3. Nothing here is built now. These requirements keep today's design from closing the door.

| ID | Requirement | Status |
|---|---|---|
| ARCH-1 | The phone talks to every processing endpoint through one versioned protocol, whether the endpoint is the user's PC, a third-party model API or a service we host. Each endpoint declares what it can do: transcribe, write notes, search, answer, store. | Proposed. Extends the existing idea that the PC mirrors `CloudSttProvider` (ADR-018) |
| ARCH-2 | Endpoints differ only in the three settings tiered §5.2 already separates: how to reach it, how the connection is trusted, and how the caller proves who it is. A hosted service is a new value for each (a public address, a CA-signed certificate, an account credential), not a new code path. | Proposed |
| ARCH-3 | The phone can answer from its own store with nothing behind it but a model. This is the phone-only path of section 5.3, and it is what lets a hosted option work without moving the user's data: the service supplies the model, the phone supplies the context. | Proposed |
| ARCH-4 | No phone code assumes an endpoint is on the LAN, belongs to the user, or is free. Cost and privacy are properties of the endpoint that the usage profiles read, as the `PC_ONLY` setting already does. | Proposed |
| ARCH-5 | Accounts and billing stay out of scope until the hosted option is built. The identity setting in ARCH-2 is where they would attach. | Proposed |

### 5.5 Several people sharing one PC

Decided by jet on 2026-12-09 (D17 to D25): a household can share one PC. Each person's records stay separate on it, and each person can ask the PC directly and get answers from what it has accumulated for them. Nothing here is built. The design, with the reasons and the open points, is `docs/household-design.md`.

Three terms. A **person** is someone whose life is recorded; they own one archive. A **device** is one of that person's phones, or later another client of theirs. The **PC's owner** is whoever runs the machine and can log in to its operating system.

What exists today, for comparison: the LAN pairing already accepts several phones, but a token carries only a device name; the link from outside the home uses one secret for the whole PC, the same in every phone's link code, and forwards straight to the model server; the companion stores nothing; transcription runs inside the request, one at a time.

| ID | Requirement | Status |
|---|---|---|
| HH-1 | **People and devices.** The PC keeps a list of people and, for each, their devices. The PC's owner adds a person with one command: a label and an opaque ID, no account, password or login. A device belongs to exactly one person. A person can have several devices; a replacement phone joins the same person, which is how STO-7 restores. | Decided (D17). Built 2026-12-10 (step 4a), tested on the PC and end to end on the emulator; not yet installed as the permanent service. Commands: `people add/list/remove`, `devices add/list/revoke` |
| HH-2 | **One archive per person**, with its own folder, database, index and key. No request, query or job reads across archives. A record's owner is the archive it sits in, not a field on the record. Removing a person removes one folder and one key. This is PC-7 of section 10.4, now decided. | Decided (D17). Not built |
| HH-3 | **One key per device**, issued when the device is added and revocable by itself. On every path, the PC works out the person from the key that authenticated the connection and from nothing the device says. | Decided (D17). Built 2026-12-10 (step 4a), tested on the PC and end to end on the emulator; not yet installed as the permanent service. Old LAN tokens and the shared link secret are kept as old-style devices until revoked |
| HH-4 | **One front door.** Everything a device sends (transcription, sync, questions, calls to the PC's model) enters through the companion, which identifies the device first. The model server is not reachable by devices directly. | Decided in outline. Built 2026-12-10 (step 4a), tested on the PC and end to end on the emulator; not yet installed as the permanent service. The link forwards to the front door, which forwards model requests to the model server |
| HH-5 | **Shared compute is scheduled.** One queue on the PC: interactive work ahead of background work, turns taken between people inside a class, a bound, and a "try later" answer when it is full. Phones hand captures over and the PC works through them at its own pace. | Decided. Built 2026-12-10 (step 4a), tested on the PC and end to end on the emulator; not yet installed as the permanent service. Transcription and model requests no longer block the service; a full queue answers `429 busy` with `Retry-After` |
| HH-6 | **Each person's choices travel with their data.** Whether a remote model may see a person's text (NOTE-13, QA-3a) is that person's setting, sent from their phone and applied by the PC to their archive only. Until the PC has that setting it uses local models only. The owner configuring a remote model on the PC does not opt anyone in. **Which key pays (D21):** the PC has one family key, the owner's, used for everyone who allowed remote models; a person can replace it, for themselves only, with their own key. A local model that needs no key is always a valid choice and involves no key at all. The owner sees each person's use of the family key as numbers. | Decided (D21). Not built. A consequence to state in the consent text: the provider's account behind the family key belongs to the owner, who can see whatever that provider shows its account holder |
| HH-7 | **Sharing is an explicit copy.** One person can send a record to another; it arrives as an independent copy in the other archive. Nobody can query another person's archive, and deleting the original leaves the copy. | Decided as the only allowed form (D17). Not designed in detail; later |
| HH-8 | **Keys stay on the PC, and the limits of that are stated.** Each archive has its own key, kept on the PC so that the PC can work while the phones are away. It is not stored in the clear beside the data. The PC's owner can still read every archive in principle, and the consent text says so. | Decided (D18) |
| HH-9 | **Size.** A PC starts with a limit of 6 people, about 10 devices. The limit is a setting, and the real capacity is found by the PC itself: it measures how fast its engine gets through audio on its hardware and how old each person's backlog is, tells the owner when work arrives faster than it is done, and says so when a person is added beyond what it can carry (D22). What the PC costs the meeting point does not grow with the number of devices. Each person's disk use is visible to the owner as a number and can be capped. | Decided (D19, D22). Built 2026-12-10: the link service waits at the meeting point for every device with a key (two listeners each, one each above 4 devices) |
| HH-10 | **Administration happens on the PC**, by command: add, list and remove people; add, list and revoke devices; show usage. There is no administration over the network. Usage and logs show numbers, never content. | Proposed |
| HH-11 | **A setup with one phone keeps working** when this arrives: it becomes one person with one device, with no action by the user. | Proposed. Built 2026-12-10 (step 4a), tested on the PC and end to end on the emulator; not yet installed as the permanent service; a dry run on a copy of the real data folder kept the Pixel's current link code working |
| HH-12 | **Each person chooses how much the family PC gets**, on their own phone: nothing (the phone-only setup of section 5.3, or not running the app at all); processing only, where the PC transcribes and answers but keeps nothing new; or the full archive. **Changing the level affects only what is submitted from then on**; what the archive already holds stays. **Erasing is never a side effect of a setting.** It has two menu items of its own, "erase my archive on the family PC" and "erase the records on this phone", independent of each other, each with a warning that names what will be deleted, what will remain and where, and what can never be recovered, and each needing a second deliberate step. | Decided (D23). The two lower levels exist today. **"Erase the records on this phone" was built on 2026-12-09** (Settings, under "Deleting records"; the second step is typing a word; recording has to be stopped first; verified on the emulator, not on a real phone). Its warning says the phone holds the only copy, which is true while the PC keeps nothing and has to change with step 4. "Erase my archive on the family PC" is not built; it needs the archive |
| HH-13 | **A locked archive**, as a person's own choice. The archive's key is held by that person and not by the PC. The PC stores what the phone hands over but cannot read it; it transcribes, writes notes and answers for that person only while they have unlocked it, and forgets the key when they lock it again or after a time limit. **Two ways to unlock, either one sufficient:** a key kept in the phone and opened by fingerprint or screen lock, for daily use; and a password. The password is by default a code the phone generates and the person writes down, and the person may replace it with a password of their own. With the code or password alone, the archive opens on a new phone after the old one is lost. If the phone and the password are both lost, the archive cannot be opened by anyone. | Decided (D24). Not built; after the basic archive. Limits to state to whoever chooses it: while unlocked, an owner who prepared in advance could keep the key; a self-chosen password is weaker than the generated code. Design: `docs/household-design.md` section 13.2 |
| HH-14 | **A person recorded by someone else's phone** has remedies that do not depend on their own settings: the recording user can pause, forget a span on request so that it is deleted on the phone and on the PC (section 6.9), and set hours when capture is off (CAP-9). | Forgetting a span: built on the phone on 2026-12-09 (section 6.9); reaching the PC comes with step 4. Pause exists. Hours when capture is off: proposed. HH-12 and HH-13 protect a person's own recordings; they do nothing about their voice in another person's |

Three things the design leaves as they are, and says so:

- **One conversation heard by three phones** is stored and transcribed three times, once in each archive, and one person deleting theirs leaves the others.
- **A family member who does not want to be recorded** has three answers for their own recordings, decided on 2026-12-09: not use the app, choose how much the family PC gets (HH-12), or lock their archive (HH-13). For their voice in someone else's recordings the answer so far is forgetting a span on request (HH-14, section 6.9).
- **How many people one PC can carry** depends on the engine and the hardware and has not been measured. It starts at 6 and the PC reports its own capacity (HH-9).

---

## 6. Requirements

### 6.1 Capture — audio

| ID | Requirement | Status | Source |
|---|---|---|---|
| CAP-1 | Record continuously in the background for a full day without the OS killing the app. | Done on Pixel 6a. Not recorded as verified on Huawei or Samsung, and the app does not walk the user through battery whitelisting on Chinese ROMs | v0.1-design; risk-disclosure §3, §7 |
| CAP-2 | Store audio compressed and encrypted on the device: Opus, cut at natural pauses, AES-256-GCM with a Keystore key. | Done | ADR-006 |
| CAP-3 | Pause automatically during phone calls and resume afterwards. | Done | consent form |
| CAP-4 | Let the user pause for a set time, by button or by a spoken command in Chinese or English. | Done | `RecordingService`, `DurationParser` |
| CAP-5 | Offer a text-only mode that transcribes but keeps no audio, for places where recording is not acceptable. | Done | ADR-016 |
| CAP-6 | Start capturing without the user having to remember. | Partial. Auto-start on app launch is a setting; start after reboot is commented out in the manifest | code |
| CAP-7 | Keep audio storage bounded by the two retention settings of STO-3a (REC-3, REC-4). Only the audio is deleted; its transcript stays. Past the minimum, audio still waits for three things: the PC to confirm its copy, a better transcription the user has configured, and any speech in it that has no text on the phone yet. Past the maximum it waits for nothing (D14): the transcript the phone made is the record. So that the phone's transcript exists, a segment whose cloud transcription is put off or fails keeps the text of the on-device recogniser instead of an empty placeholder. Speech that still has no text when its audio is deleted is counted and shown before a manual clean-up. | Built. With a paired PC, audio goes at the maximum (60 days) until the PC archive exists to confirm copies earlier. The change to cloud transcription has not been run on a phone | `RetentionManager`; `protocol/records.md` §8 |

### 6.2 Transcription

| ID | Requirement | Status | Source |
|---|---|---|---|
| STT-1 | Transcribe in real time on the device in Chinese, English, and sentences that mix the two, without needing Google Play Services. | Done (sherpa-onnx streaming; Google's on-device recognizer stands in while the model downloads) | code |
| STT-2 | Improve transcripts afterwards with a stronger engine the user chooses: none, on-device Qwen3-ASR, cloud (Gemini audio, then DashScope Qwen3-ASR), or own PC only. | Done, except that the PC engine is a stub or faster-whisper | ADR-007, 015, 018 |
| STT-3 | Let the user decide when re-transcription runs: as soon as possible, only on Wi-Fi while charging, or manually. | Done | ADR-018 slice 3d-ii |
| STT-4 | Offer one-tap usage profiles: Privacy (纯本地隐私), Fast (极速), Quality (最高质量), Cheapest (最省), Text-only (仅文字), plus Custom. | Done | ADR-016; tiered §4 |
| STT-5 | In the Quality profile, transcribe through the cloud in near real time while the screen is on, and defer to batch once it has been off for over a minute. | Done. The sentence-aligned version is not yet validated end to end with a real key | ADR-015; tiered §9 |
| STT-6 | Show translation between Chinese and English, on-device or through the cloud LLM chain. | Done | ADR-015 to 017 |
| STT-7 | Stay inside provider rate limits: batch calls, limit per provider, keep headroom for interactive questions. | Done | ADR-017 |
| STT-8 | Get names, terms and numbers right, because those matter more to retrieval than overall word error rate. Inject the user's vocabulary as hotwords, label who is speaking, and optionally clean up with an LLM. | Decided. Only a reserved `speakerId` column exists | ADR-019 |

### 6.3 Notes and pages (H1)

Levels c and d of section 4. Built on the phone on 2026-12-09 (build order step 2): notes per section, the daily digest, a Notes page, the NOTE-13 switch. Person and project pages, generation on the PC, and everything else below marked otherwise do not exist. **Note quality has not been checked against a real model**: the development machine has none, so the tests use a stand-in that answers in the agreed format.

| ID | Requirement | Status |
|---|---|---|
| NOTE-1 | Notes are produced automatically for all captured audio. The user does nothing. | Built on the phone 2026-12-09. Runs while recording, when power is connected during recording, and when the Notes page is opened; nothing runs it while the app is closed and not recording. Only the last three days are handled automatically; older days are written from the Notes page |
| NOTE-2 | The transcript is divided into coherent sections: a conversation, a meeting, a stretch of activity. Today's units are arbitrary: audio slices of 1, 3 or 15 minutes and sentence-level segments. | Built 2026-12-09, by time only (NOTE-2a): a section ends after 5 minutes of silence or when it would span more than 30 minutes. Not by topic |
| NOTE-3 | Each section gets a note: a title, the time span, a summary, the people involved, decisions, action items, and key facts such as names, numbers and dates. | Built 2026-12-09. Sections with fewer than two spoken lines or under 40 characters get no note |
| NOTE-4 | Each day gets a digest page that rolls up its notes. | Built 2026-12-09. A day runs 04:00 to 04:00 (REC-11). Rewritten when the notes change, at most every 3 hours until the day is over |
| NOTE-5 | Each person and each project gets a page that gathers what is known across days and links to the notes behind it. Pages can link to other pages. | Decided |
| NOTE-6 | The vocabulary on those pages feeds back into transcription as hotwords (STT-8). | Decided (ADR-019) |
| NOTE-7 | Notes use the best transcript available and are refreshed when a later re-transcription improves the text, subject to REC-5. | Built 2026-12-09. A note is rewritten once no line in its section is still waiting for re-transcription, or after 24 hours |
| NOTE-8 | Ambient sound that is not the user's life (television, music, strangers nearby) is kept out of notes. | Proposed |
| NOTE-9 | Notes and pages can be browsed by day and searched in the app. The user can correct or delete them. The app has no audio playback today; REC-1 needs it. | Partly built 2026-12-09: browse by day, see the transcript behind a note, tick, reword or remove an item, delete a note or a digest. Not built: search in the app, editing a title, summary or digest text, audio playback |
| NOTE-10 | Generating notes is a deferred job that follows the same rules as re-transcription: it obeys the usage profile and the trigger setting, and never runs heavy work on the phone while recording. | Built 2026-12-09: it uses the re-transcription trigger setting (as soon as possible, Wi-Fi and charging, manual). With "as soon as possible" a note is written within about 10 minutes of a section ending (5 minutes of silence, then the next 5-minute check). "Write now" on the Notes page ignores the trigger |
| NOTE-13 | Whether notes may be written by a remote LLM is a setting each user controls. Profiles only set its default; Privacy sets it off. | Built 2026-12-09. Off: only the user's own models write notes; with none configured no notes are written and the Notes page names the setting. Choosing a profile sets the switch back to that profile's default |
| NOTE-11 | With a PC, the PC generates notes and pages, using a local model or a remote LLM as the user chose. Without a PC, the phone sends transcript sections to a remote LLM. | Proposed. The PC has no LLM today |
| NOTE-12 | When the PC cannot be reached, the phone may produce provisional notes for the unsynced period through a remote LLM. The PC's version replaces them after sync unless the user edited them. | Decided |

### 6.4 Question answering (H2)

What exists: a Query screen with one text box, four time-window chips (today, yesterday, last 7 days, all), and a single answer. Every transcript segment in the window is pasted into the system prompt (ADR-008), and the request goes through the cloud LLM chain: Claude, then Gemini, then OpenRouter. The prompt tells the model to answer only from the transcripts, cite timestamps, say "not found" when nothing matches, and answer in Chinese.

ADR-008 sized this for one day: about 50K tokens of transcript against a 200K context. By that estimate the "last 7 days" window is already about 350K tokens, and "all" grows without limit. The code has no guard for this.

| ID | Requirement | Status |
|---|---|---|
| QA-1 | Answer questions over everything collected, for any period, without the user choosing a time window. Time expressions in the question ("last Tuesday", "in March") are understood. | Built on the phone 2026-12-09 (step 3): time expressions in Chinese and English are resolved to dates in code (`ask/TimeResolver`); the Ask screen has no time window. Over what the phone holds |
| QA-2 | Select the relevant pages, notes and transcript excerpts for each question instead of sending everything. | Built on the phone 2026-12-09 (step 3), in the form of the "QA-2 replaced" proposal of section 10.3: read-only tools, limits in code. See `protocol/records.md` §7a |
| QA-3 | Search happens where the index is; the answer is written by the model the user chose. A question goes to the PC's full index when the PC can be reached, and otherwise to the phone's own index (STO-6). | Decided |
| QA-3a | Whether questions may be sent to a remote LLM is a setting each user controls. Profiles only set its default; Privacy sets it off until a local model is available. | Decided. Partly there: the user can point the app at their own model and switch each cloud provider off (QA-3b). No single "never remote" switch tied to the profile yet |
| QA-3b | Which model the app calls is the user's configuration inside the app (D13): an API key for a remote provider, or the address of the user's own model. The own model is any server that speaks the OpenAI chat protocol (Ollama, LM Studio, llama.cpp, vLLM), given as address, model name and an optional key. There are two own-model entries, so the provider after the first can be a second machine of the user's. Each entry takes up to three addresses for the same machine (for example its home network address, its Tailscale address and a public HTTPS address); the app uses the first one that answers, preferring the earlier one. They are tried first when configured. No step waits without a limit (D16): before each call the app checks that the address answers and gives up on it within about 5 seconds, and the next provider in the order is tried. Plain HTTP is accepted only for private addresses (this device, the LAN, Tailscale); a public address must be HTTPS. When the address is on Tailscale (a 100.x address or a `.ts.net` name) and Tailscale is not connected, the app first asks the Tailscale app to connect, for about 20 seconds at most (D15; a setting, on by default; section 8.2). | Built. Used by question answering and translation today. The Tailscale step is unit-tested and matches the manifest of Tailscale 1.106.4; it has not been run against a signed-in Tailscale on a phone |
| QA-4 | Ground every answer in collected data, cite sources the user can open (REC-1), and say so when nothing is found. | Built on the phone 2026-12-09: every statement cites numbered excerpts, the app checks each number against what the model was given and flags the rest (QA-4a), a source opens the transcript around that moment. A button plays the audio around that moment while it is kept (NOTE-15) |
| QA-5 | Support follow-up questions in one conversation. | Built on the phone 2026-12-09: the last 3 questions, answers and their sources go with a follow-up; the conversation is kept in memory only |
| QA-6 | Handle the kinds of question a memory should answer: recall ("what did X say about Y"), time ("when did we discuss Z"), summary ("summarise today's meetings"), collection ("all my action items this week"), and person ("what do I know about Alice"). | Proposed. The person questions depend on speakers and person pages (STT-8, NOTE-5) |
| QA-7 | Answer in the language of the question. | Built on the phone 2026-12-09. The model is told to search in both Chinese and English whatever the question's language |
| QA-8 | Interactive questions keep priority over background jobs when rate limits are tight. | Done (ADR-017) |
| QA-9 | **Each person asks the PC directly.** From their own device and with their own key, over whichever path of section 8.2 reaches the PC, a person sends a question; the PC searches that person's archive, writes the answer with a model that person allowed (HH-6), and returns it with sources the device can open, fetching from the PC any record the phone no longer holds. The answer draws on that person's archive and on nothing else. It works for every person on a shared PC at the same time, and a question waits behind no background job (HH-5). When the PC cannot be reached the phone answers from its own index and says so (STO-6). | Decided 2026-12-09 (D20). Not built; part of step 4. Design: `docs/household-design.md` section 7 |
| QA-9a | The contract does not assume the asking device is a phone. A device that only asks and captures nothing, such as a browser on the person's laptop, is added like any other device of theirs. | Proposed. My reading of "direct access"; not confirmed, and not planned yet |

### 6.5 Capture — photo and video (H3)

Nothing exists and nothing is designed. The app holds no location permission. It holds the camera permission since 2026-12-08 for one purpose only, scanning the link code's QR in Settings (section 8.2); it takes no photos and keeps no frames. The one thing needed now is REC-7.

| ID | Requirement | Status |
|---|---|---|
| MM-1 | Photos become notes: a description and any text in the image, tied to the time taken, searchable and answerable like audio. | Proposed. Later |
| MM-2 | Video is handled as its audio track plus sampled frames. | Proposed. Later |

A practical limit: a phone spends most of its day in a pocket, so it cannot watch continuously the way it can listen. Photos and video will be captured by the user or imported, unless wearable hardware comes into scope.

### 6.6 Personal assistant (H4)

Undefined beyond the goal statement. These are the capabilities the phrase usually implies, listed so that H1 and H2 keep the right doors open. None is a commitment.

| ID | Candidate capability | What it builds on |
|---|---|---|
| PA-1 | Action items found in notes become reminders. | NOTE-3 |
| PA-2 | Briefings at the right moment: a morning digest, or what was said last time before meeting someone again. | NOTE-4, NOTE-5 |
| PA-3 | Asking by voice and hearing the answer. | The spoken pause command already runs a listen-and-parse loop (CAP-4) |
| PA-4 | Acting in other apps (calendar entries, tasks, message drafts), with confirmation before anything leaves the phone. | Not started. May need the "no accounts" rule in section 2 revisited |
| PA-5 | Long-term memory of the user's people, projects and preferences. | NOTE-5 |

### 6.7 PC companion

| ID | Requirement | Status | Source |
|---|---|---|---|
| PC-1 | An optional helper on the user's own PC: found on the LAN, paired once by PIN, authenticated by token, bound to a persistent instance ID, encrypted with a pinned self-signed certificate. | Done | ADR-018 slices 1–4 |
| PC-2 | "PC only" never falls back to a paid cloud service and never sends audio off the user's devices. | Done | tiered §4, §5 |
| PC-3 | A real transcription engine that the PC chooses for its own hardware, with the default picked by benchmarking Qwen3-ASR against FireRedASR2 on jet's own Chinese-English audio. | Decided | ADR-019 |
| PC-4 | Hold the archive and the full index, and sync with the phone (STO-1 to STO-8). | Decided 2026-12-07 | section 5.2 |
| PC-5 | Be reachable from anywhere over Tailscale (STO-5). | Decided 2026-12-07 | section 5.2 |
| PC-6 | Run a local model for notes and answers, for users who want nothing sent to a remote LLM. | Decided in outline | tiered §1 stages 6–7 |
| PC-7 | Serve several people from one PC, each with a separate archive and their own keys (HH-1 to HH-11). | Decided 2026-12-09. Step 4a (people, devices, keys, front door, queue) built 2026-12-10; archives not built | section 5.5 |
| PC-8 | Answer each person's questions from their archive, on request from their own device (QA-9). | Decided 2026-12-09. Not built | section 5.5; `docs/household-design.md` §7 |

### 6.8 Qualities

| ID | Requirement | Status | Source |
|---|---|---|---|
| Q-1 Battery and heat | The phone lasts a full day and does not run hot. While recording it only captures, does light real-time transcription and queues work. Heavy work is deferred or sent elsewhere. | Done for transcription. Notes, indexing and sync must follow the same rule | ADR-013 |
| Q-2 Privacy | Data stays on the user's devices (P-2). Text or audio goes to a remote model only where the chosen profile says so, and the profile says so plainly. Backups to Google are disabled. | Partial. See the gaps below | risk-disclosure §1 |
| Q-3 Cost | The user supplies their own API keys. The Cheapest profile never spends tokens behind the user's back. | Done | ADR-017, 018 |
| Q-4 Languages | Chinese, English, and switching between them inside a sentence. The interface is in Chinese and English. | Done | ADR-019 |
| Q-5 Devices | Android 10 and later (min SDK 29, target 34). Must work without Google Play Services (Huawei Nova 9). | Done on Pixel 6a; other devices not recorded as tested | `AAC_PROJECT_CONTEXT.md` |
| Q-6 Reliability | A crash loses as little audio as possible, and slow transcription never blocks recording. | Done. A crash can lose the slice in progress; slices already on disk survive | `RecordingService`; consent form |
| Q-7 Consent | A consent screen and a risk disclosure tell the user what is recorded and what leaves the device. Responsibility for recording other people rests with the user. | Done. Rewritten 2026-12-07 for v0.4.5; the app asks again when the text changes materially | friend-test-kit; `ConsentScreen` |
| Q-8 Durability | The collected memory survives a schema change, a reinstall and a new phone. | Not met. With a PC, STO-1 and STO-7 provide it. Phone only needs export and restore | section 5 |
| Q-9 Continuity | The service keeps working through gaps: no network, PC asleep, a provider rate-limited. It degrades and says what it could not cover, and catches up afterwards. | Partial. Provider fallback exists; the rest is STO-6 | jet 2026-12-07 |

Privacy gaps under Q-2:

- **The Privacy profile is not fully local by itself.** Question answering uses whichever models the user has configured, whatever the profile. A user can now keep it local by entering their own model's address and switching the cloud providers off (QA-3b); the profile does not do this for them. QA-3a and NOTE-13 add the profile-level settings. Running the local model is the user's job for now; the companion does not provide one (PC-6).
- **Transcripts are stored unencrypted on the phone.** The Room database is plain SQLite inside the app sandbox. Only audio and settings are encrypted.
- **Forgetting reaches only the phone so far.** Until 2026-12-09 no control in the app deleted recordings or transcripts. Forgetting a span and erasing the phone's records now exist (section 6.9, HH-12). What is still missing: with a PC archive the deletion has to reach it too (FGT-2, step 4), and nothing can recall what was already sent to a cloud transcription or model provider.

On Q-8: the earlier version accepted data loss. The database fell back to destructive migration (removed in database v5, which upgrades in place and has a migration test), backups are off, and uninstalling destroys the encryption key. That does not fit an assistant whose value comes from months of accumulated notes.

### 6.9 Forgetting

Decided by jet on 2026-12-09 (D25), from the review proposal in section 10.2: forgetting a span is brought forward. The phone side is built before step 3; reaching the PC archive comes with step 4.

| ID | Requirement | Status |
|---|---|---|
| FGT-1 | The user can forget a span: the last 10 minutes, the last hour, one note, or a range they pick, from the recording notification and inside the app. Forgetting removes the audio, the transcript, the notes and the index entries of that span and rewrites the pages that drew on it. A marker of the span remains, so that nothing regenerates it and the deletion can travel. It cannot be undone, and the confirmation says so. | **Built on the phone 2026-12-09** (database v7). Verified with unit tests, with the same tests on an Android 14 emulator, and by hand on the emulator including while recording. Not yet on a real phone. See the notes below the table |
| FGT-2 | Forgetting reaches every copy. The person's archive on the PC deletes the same span at the next sync, including audio the phone no longer holds, and the phone shows whether the PC has confirmed. | Decided (D25). With step 4 |
| FGT-3 | The app keeps four kinds of removal apart, in its menus and its wording: forgetting a span (both places, one span); the two erase items of HH-12 (one place, everything); clean-up by retention (automatic, this phone's copy only); and "this note is wrong, rewrite it", which removes nothing from the transcript. | Built for the three kinds that exist on the phone (2026-12-09): Settings lists the four kinds under "Deleting records", and a note's menu offers "delete this note" and "forget this time" as separate items. "This note is wrong, rewrite it" does not exist yet |

How FGT-1 was built, where the requirement left a choice. These were decided while building and can be changed; the rules are in `protocol/records.md` section 5a.

- **Audio is deleted by whole pieces.** Audio is stored in encrypted pieces of 1, 3 or 15 minutes. Every piece that touches the span is deleted whole, so some audio outside the span goes too; its text stays. The confirmation says how much, and how many sentences in it have no text yet and would be lost.
- **A note that overlaps the span is deleted whole, even one the user edited.** What is left of the transcript is cut into sections again and noted again. The day's digest is removed and rewritten from the remaining notes; until a model is reachable the day has no digest.
- **"The last 10 minutes" starts 10 minutes before the dialog was opened and ends at the moment of confirmation**, so what is said while reading the confirmation is included.
- **While recording**, the piece being recorded is closed and a new one started; recording does not stop. Speech the transcriber has not yet turned into text is dropped and is not sent to a cloud transcriber.
- **Nothing regenerates the span**: late transcript segments for it are not stored, no note is written for it, a model answer that was requested before the deletion is thrown away, and text read before the deletion is not sent to a model afterwards.
- **The notification action opens the confirmation in the app.** It does not delete by itself.
- **Out of reach, and the confirmation says so**: content already sent to a cloud provider, and files the user exported or shared.
- **Erasing the phone's records keeps the deletion markers** (which spans were forgotten, which notes were deleted; no content), so that those deletions can still reach the PC once it has an archive.

Not measured: how long the index clean-up after a deletion takes on a large archive (it runs in the background after the confirmation returns).

---

## 7. Build order

What the goal needs and the code lacks, in the order jet agreed on 2026-12-07:

1. **The record schema and the phone's store and index** (section 4, STO-3, ARCH-3). Every setup needs the phone to hold records and search them: the main case, the fallback when the PC is unreachable, phone-only users, and a future hosted option. **Phone side built 2026-12-07** (database v5: notes, pages, links and a full-text index over transcripts, notes and pages, with unit tests). Nothing in the app uses it yet; steps 2 and 3 are what put it to work. The schema is `protocol/records.md`. Pruning old text when the storage budget is reached (STO-3) was built the same day; it stays idle until step 4 gives the phone a PC archive to rely on.
2. **Notes and the daily digest** (NOTE-1 to NOTE-4), generated through the existing remote LLM chain. This makes H1 visible without waiting for the PC work. **Built on the phone 2026-12-09** (database v6), together with what section 10 asked for before and with this step: REC-5a, NOTE-2a, REC-10, REC-11, a Notes page by day, the NOTE-13 switch and renewed consent (consent text version 4). Verified with unit tests and on an Android 14 emulator against a stand-in model; not yet run against a real model or on a real phone. The design is in `protocol/records.md` section 2a. Left out: commitments as their own records (REC-9), person IDs (NOTE-5a), classifying television and bystanders (REC-12, NOTE-8).
3. **Answers from retrieval on the phone** (QA-1, QA-2, QA-4, QA-5, QA-7), over whatever the phone holds. **Built on the phone 2026-12-09**, with the section 10.3 proposals jet accepted that day ("go on with step 3", after the memory-systems comparison): read-only tools in a loop of at most 4 calls with a cap on excerpt size, dates resolved in code, the first search done by code, citations checked against what the model was given, note items indexed as their own search keys at the moment they were said, and search that ranks every match in the range instead of only the newest 5,000. The model is asked through a JSON convention rather than each provider's own tool-calling API, so every configured model works the same way. Verified with unit tests (JVM and Android 14 emulator) and on the emulator against a real model (jet's test server, `ornith-35b`) on synthetic conversations; not yet on the Pixel with real recordings. Added the same day: playing the audio at a source (NOTE-15), the model-call log (COST-1) and the evaluation harness with a synthetic seed set (EVAL-1). Running the seed set against `ornith-35b` found that the model marked answers as found while saying the thing was not in the records; the prompt (version `ask-3`) and a code check now fix that, and the seed set scores 13/13 answerable and 5/5 unanswerable. Not built: the evaluation set from the owner's recordings. The rules are in `protocol/records.md` §7a.
4. **The PC archive, sync and Tailscale reach** (STO-1 to STO-8, PC-4, PC-5). The largest new piece, because the companion stores nothing today. Once it exists, generation and full-history search move to the PC. Since 2026-12-09 it is built for several people from the start (section 5.5), in this order: (a) people, devices, a key per device, the front door and the work queue, which change existing code and need no archive; (b) one archive per person, and sync; (c) notes, the index and answers on the PC, with each person asking the PC directly (QA-9), using the record tools whose contract step 3 defines on the phone; (d) export and removal of a person, the household section of the consent text, and the meeting-point change of HH-9.
5. **Person and project pages, and better inputs** (NOTE-5, NOTE-6, STT-8, PC-3, PC-6).
6. **Retention, forgetting, export and restore** (CAP-7, REC-4, STO-3a, Q-2, Q-8). The phone's audio retention (CAP-7, REC-4) was built early, on 2026-12-07, with its settings screen. Forgetting on the phone was built on 2026-12-09 (see below); export and restore are not started.
7. **Photos, then video** (MM-1, MM-2).
8. **Assistant capabilities** (PA-1 to PA-5), defined once H1 and H2 are in daily use.

**Step 4a built on 2026-12-10:** people and devices, a key per device (device code `aaclink2.`), the front door with `whoami`, the link forwarding to the front door, the work queue, and migration of a one-phone setup. Tested on the PC (49 checks, including the whole chain phone → link → front door → model over a local meeting point) and on the emulator through the real meeting point to the test model, including revocation. The permanent link service on jet's PC still runs the old version. Next: (b) the per-person archive and sync.

**Brought forward on 2026-12-09 (D25) and built the same day:** forgetting a span on the phone (FGT-1) and "erase the records on this phone" (HH-12), both formerly part of step 6. Verified on the emulator; installed on the Pixel 4 on 2026-12-09 and tried there with real speech (forgetting while recording and in the middle of a sentence). Reaching the PC archive (FGT-2) stays with step 4. Step 3 was built next, the same day.

---

## 8. Decisions

### 8.1 Made by jet

D1 to D16 on 2026-12-07; D17 to D25 on 2026-12-09.

| # | Decision |
|---|---|
| D1 | The "toy version" framing is retired. AAC is an invitation-only prototype for very close friends and family. There is no service backend for now; all data stays on personal devices; requests may be processed by a remote or a local LLM. The architecture leaves room for users to opt into a hosted service later instead of running a local model. |
| D2 | Records have four levels: raw recording, transcript, notes, and summary pages (daily digest, people, projects) that link to notes and to each other. |
| D3 | Hybrid storage. The PC holds the index and is the ground truth, reached over Tailscale. Without a PC, the phone is the ground truth. |
| D4 | Transcripts, notes and pages are kept on both the PC and the phone. The phone prunes the oldest ones only when a storage budget the user sets is reached, and they stay available from the PC. This replaces the earlier idea of a one-month window for text. |
| D5 | Audio has its own retention. With a PC, the phone deletes audio once the PC confirms it has it and keeps the last 7 days. Phone only, it keeps 30 days. The PC keeps all audio unless the user sets a limit. *The 7-day figure and the unbounded wait for the PC were replaced by D12.* |
| D6 | Transcripts are permanent. Audio is what gets pruned, and only after the best configured transcription has been produced from it. *D12 bounds that wait at the maximum keep period; D14 makes the bound absolute.* |
| D7 | The hosted option only processes requests and never stores user data. It is for paying users who have no local model or storage of their own. |
| D8 | When the PC cannot be reached, the phone may write provisional notes through a remote LLM. |
| D9 | Each user configures individually whether notes and questions may go to a remote LLM. Profiles set the defaults; Privacy defaults to off. |
| D10 | Build the phone's record store first (section 7). |
| D11 | The storage budget for text on the phone defaults to 1 GB, and the user can change it. Audio retention is a user setting as well. |
| D12 | Audio on the phone has two limits, both settings. It is kept at least 30 days, even when already copied to the PC. It is removed at 60 days even when it has not been copied. |
| D13 | Which model the app calls is the user's configuration inside the app: an API key for a remote provider, or the address of the user's own local model. |
| D14 | The maximum keep period is absolute. At 60 days the audio is deleted even if its speech was never transcribed on the PC. The transcript the phone made is the record. |
| D15 | Build the step that wakes Tailscale when the user's own model is on Tailscale and cannot be reached. |
| D16 | Every step of reaching the user's own model has a time limit. When the model cannot be reached in time, the next provider in the order is tried, and that provider may be another own model on Tailscale. |
| D17 | Several people can share one PC, such as a family with a home server. Each person has a separate archive on it. One person's device cannot search, ask about or fetch another person's records. The only sharing between people is an explicit copy sent to another person. Each device has its own key. (Section 5.5.) |
| D18 | On a shared PC each archive's key is kept on the PC, so that the PC can transcribe, write notes and answer while the phones are away. The PC's owner can therefore read every archive in principle, and the consent text must say so. The alternative, keys held by each phone, was not chosen as the default; jet proposed it the same day as one person's own choice (HH-13). |
| D19 | The shared PC is designed for about 6 people and 10 devices. |
| D20 | Each person has their own direct access to the PC to ask questions and get answers from the information accumulated on the PC (QA-9). The requirement and the design are to be documented and the architecture laid out for it before it is built. |
| D21 | A remote model on a shared PC is paid with one family key, the PC administrator's. A setting lets each person change the key to their own. A local model that needs no key may be used as well. (HH-6.) |
| D22 | How many people one PC carries adapts to its engine and hardware. Start with 6. (HH-9; this refines D19.) |
| D23 | A family member decides how much the family PC gets: not use the app, not upload to the family server, or processing only. Choosing "processing only" just stops the server keeping newly submitted data. Erasing one's archive, on the phone or on the server, is a separate menu item each, with its own warning, so that the user is aware of the operation and its consequences. (HH-12.) |
| D24 | A person can lock their archive on the family PC: the server processes it only while they have opened it, and they can lock it again. The key is held in the phone, with a written-down code generated by the phone as the default password; the user may change it to a typed password of their own. The written-down password alone is sufficient to unlock the archive, which covers a lost phone. (HH-13.) |
| D25 | "Forget a span" is brought forward. (Section 6.9.) |

### 8.2 Open

1. **Reaching the user's own machine when Tailscale is not connected on the phone** (STO-5, QA-3b). The wake step is built (D15); what is open is whether to go further.
   - *Built: AAC checks the address and wakes the Tailscale app* (`TailscaleWake`). Every step has a time limit (D16):
     - *Check.* Before each call to an own model the app tries to connect to its address: 1.5 seconds, then one more try of 3 seconds. An address that answers costs a few milliseconds.
     - *Not a Tailscale problem.* If the address is not on Tailscale, or Tailscale is already connected, or the setting is off, a machine that does not answer is given up after those two tries, about 5 seconds, and the next provider is tried.
     - *Several addresses for one model.* An own model can have up to three addresses, in the user's order. Each check tries all of them at the same time, so more addresses do not make the check slower. The earliest address that answers is used; when a later one answers first, the app waits 0.3 seconds more for an earlier one and then goes ahead. Tailscale is woken only when no address answers, one of them is on Tailscale, and Tailscale is not connected. Run on the emulator on 2026-12-07 against two stub servers: first address refused or silent, the second was used; all three silent, given up after 4.8 seconds and the next provider tried. One limit: a home network address is trusted by its number alone, so on someone else's network a different machine with the same address and port would receive the request. A link that proves who the machine is (the TCP path below) removes this.
     - *(a) Broadcast.* If the address is on Tailscale and Tailscale is not connected, the app sends Tailscale the `com.tailscale.ipn.CONNECT_VPN` broadcast and waits at most 10 seconds.
     - *(b) Activity.* If AAC is on screen it then starts Tailscale's connect-only activity (Tailscale 1.106.3 and later) and waits at most another 10 seconds.
     - *(c) Notification.* If the address still does not answer, the app posts a notification the user taps to connect, at most one every 30 minutes, and does not wait for it.
     - *Limits on the whole.* The waits count real elapsed time, and the whole check is capped at 30 seconds. If Tailscale comes up during a wait and the machine still does not answer, the wait ends at once. After a wake that failed, other calls only run the check and do not wake again for 1 minute when the user is waiting and 5 minutes in the background, so a second own model on Tailscale costs 1.5 seconds, not another 20.
     - *What the app cannot do.* The user must have signed in to Tailscale and granted the VPN permission once. Tailscale's own source calls the broadcast unreliable when its app has been idle or stopped, and Android does not let a background app start another app's activity, so from the background the notification is the dependable part. A short MagicDNS name (`mypc`) is not recognised as a Tailscale address; a 100.x address or the full `.ts.net` name is.
     - *Checked by* unit tests of every rule above with a simulated clock, the manifest of the Tailscale 1.106.4 release, and runs in the app on the emulator without Tailscale installed. Not yet run against a signed-in Tailscale on a phone; whether the app can see that Tailscale is already connected is also unverified.
   - *Baseline, the user's own setting:* Android's Always-on VPN for Tailscale makes the system start and restart it. AAC cannot turn it on; the settings screen says so.
   - *Prototyped, not decided: AAC as its own Tailscale device* (a personal link from the app to the machine). Embedding Tailscale's `tsnet` library through gomobile makes the app a device on the user's tailnet: no Tailscale app, no use of the phone's single VPN slot, and only AAC's own calls travel over it. A throwaway prototype on 2026-12-07, kept on the development machine outside this repository, built the library from tailscale.com v1.106.4 with Go 1.27.4 and started a node inside an ordinary app on the Android 14 emulator; it reached the needs-login state and received a login address in about 2 seconds. It needed two fixes upstream does not document: importing `feature/androidbin`, and setting `TS_LOGS_DIR`, without which the library aborts the whole app. Not tested, because there was no Tailscale account to test with: joining a tailnet, reaching a machine through it, a switch between Wi-Fi and mobile data, Doze, battery, and a real arm64 phone. Measured cost: about 22 MB more installed size per ABI and about 30 MB more memory when idle. Other costs: a Go toolchain in the build, a second tailnet device for every phone, and a Go panic takes the whole app down. Estimate: 2 to 3 days with a real tailnet to settle whether it works, then 2 to 4 weeks to make it dependable.
   - *Prototyped and tested across real networks, not yet decided for the app: a direct link with no Tailscale* (STUN and hole punching; jet asked for it on 2026-12-07). A STUN server only tells each side its own public address; it carries nothing between the two. So the link needs three things: STUN, a rendezvous both sides can reach to exchange connection details, and a relay for the networks where hole punching fails. A throwaway prototype, kept on the development machine outside this repository, built it around a WebRTC data channel: a Python server module that forwards requests to one configured model address only, a rendezvous mailbox that holds short-lived blobs in memory, signalling sealed with the pairing secret so the mailbox can neither read nor alter it, a Python client and an Android client. On the development machine and the emulator every piece worked end to end, including a relayed path through a local stand-in relay; connecting took 0.35 to 1.3 seconds. Public STUN servers answered, and the development network's NAT is of the kind hole punching works with. Not tested, and it is the case the link exists for: two separate networks each behind its own NAT, a mobile carrier's NAT, a real phone. Measured cost: about 12 MB more installed size, about 11 MB more memory, and about one packet a second while the channel is open, so it would be opened for a call and closed when idle. What it needs that the Tailscale route does not: a rendezvous on a public address that someone runs, and probably a relay. Estimate: 2 to 3 days of field test with the prototype (mailbox on a public host, server at home, phone on mobile data) to learn whether it connects without a relay, then 5 to 8 person-weeks to build it properly. *Later the same day*, for jet's own setup (the model machine has a public name and sits behind a home router): jet forwarded two UDP ports to it, one for a STUN server that already runs there and one fixed link port for the server module. The server module now publishes that public address and port itself. It has to, because a STUN server behind the same router as the machine asking it answers with the router's inside address, which no phone outside can use; the module drops that answer and takes the address from the public name instead. With a forwarded port the phone's kind of NAT stops mattering, so this setup needs no relay. Tested only from the same machine, with the path forced out to the router and back in through the forwarded port: all steps passed. The rendezvous mailbox is now published through the machine's reverse proxy and a test app for a phone is built with those addresses in it; on the emulator it connects through the public mailbox and the forwarded port. First run from outside the home network, the same evening: a Samsung phone on mobile data connected 17 times out of 17, in about one second each, and passed every step (chat, streaming, 1 MB each way), with the link going from the carrier's network straight to the forwarded port. That is one phone on one carrier. Not yet tried: other carriers, a network that blocks UDP, screen-off and background behaviour, a change of network during a session. The case with no forwarded port was then run with a second machine on another network behind its own NAT: with the server module there, the phone on mobile data connected 10 times out of 10 by hole punching alone, and so did a client at home; with the server module at home on an unforwarded port, a client on the second machine connected 10 of 10. No relay took part. So for these three NATs (home router, the second network, one mobile carrier) the link needs only a public rendezvous mailbox and a public STUN server. A NAT that gives each destination a different public port, or a network that blocks UDP, cannot be handled this way. For those the prototype gained a second path the same night: both ends open an HTTPS (WebSocket) connection to the rendezvous host, which pipes the two together; the content is encrypted end to end with keys the host never sees. It needs only outbound HTTPS on both sides and no WebRTC. Tested between home and the second machine in both directions (10 of 10 and 21 of 21 connections, open in 0.03 to 0.3 seconds), and as an automatic fallback when the direct link is made impossible. Not yet on a phone, not on a network that really blocks UDP, and the encryption has had no review.
   - *Order of the paths, decided by jet on 2026-12-08.* (1) the home network address; (2) the Tailscale address, if Tailscale is connected; (3) a public HTTPS address, if the user has one; (4) a direct UDP link by hole punching; (5) a relayed TCP link through the meeting point, encrypted end to end; (6) wake Tailscale; (7) the next provider. A path that is not configured is skipped at no cost. The order is to become a setting with this as the default. Steps 1 to 6 are built (the address list above, the direct link and the relay below). The order as a setting is not. jet confirmed on 2026-12-08 that TCP hole punching stays out of the list. Traffic passes through the meeting point only on step 5; on step 4 it carries the introduction and nothing else.
   - *Direct UDP link, built on 2026-12-08 (step 4).* Both ends now exist in this repository. **On the phone** (`link` package): the user pastes a *link code* from the computer into Settings, next to the addresses of an own model. The code holds the meeting point's address, the pairing secret and the STUN servers. It is a key: it is stored encrypted and masked on screen. When none of the model's addresses answers the quick check (1.5 seconds at most), the app opens the link. Opening is given 6 seconds at most, of which at most 3 are spent waiting for the computer to answer; the one-time loading of the WebRTC library is not counted. A link code alone, with no address, is a valid configuration. An open link is kept for 60 seconds of idle time and reused. While it is open, calls use it without checking the addresses first; otherwise every question asked away from home would first wait out the check of the home address. A link that fails to open is not retried for 10 seconds. If the link opens and the model then returns an error, that is the model's answer and Tailscale is not woken. **On the computer** (`companion/aac_companion/link`, its own process, started with `python -m aac_companion.link run`): it waits at the meeting point, answers the phone, and forwards requests to one configured model address, only GET and POST and only paths under `/v1/`. It creates the pairing secret on first run and writes the link code to a file on request. It is configured by environment variables and does nothing unless started. *Verified.* Both sides are tested against one shared set of sealed samples: 153 tests on the phone side, on the JVM and on the emulator, and 42 checks on the computer side, including a real data channel on the loopback interface. The app on the emulator reached a stub model through the companion's link service and the public meeting point: 0.7 to 1.8 seconds to open the link, a few milliseconds per call once open. A client on a second network reached the companion's link service at home by hole punching alone, 10 of 10, with only public candidates allowed. *Verified on a real phone, 2026-12-08* (the debug app on a Samsung phone, Android 12, on a 5G mobile network, screen locked the whole time, a stub model at home): 16 of 16 attempts connected, 9 with a UDP port forwarded at home and 7 by hole punching alone. The link opened in 1.1 to 1.7 seconds, loading the WebRTC library took 0.04 to 0.15 seconds, and a call on the open link took about 50 milliseconds. A call 5 seconds later reused the link. With an address that does not answer plus a link code, the answer came after 3.1 seconds. With the computer's link service stopped, the app gave up after 3.9 seconds, and a second try inside the 10-second quiet period failed at once. *Seen on that phone.* With the screen off and nothing recording, the system freezes the app's process a few seconds after its work ends. The link's keep-alives stop, the computer closes the link after about 40 seconds, and the phone's own idle timer does not run until the process is thawed. The next call finds the link dead and opens a new one, at the usual cost. So the 60-second reuse only helps while the app is in use. A frozen process cannot finish any network call, with or without the link; a recording should keep the process running because it is a foreground service, which was not tested. *Not verified.* The app in the foreground with the screen on, on a real phone (the phone was locked); the link during a recording on a real phone; a change of network during a call; other carriers and other Wi-Fi networks; a real model; the sealing design has had no review. Whether opening the link costs audio frames during recording is also open: the emulator has 2 cores, speech recognition alone saturates them while recording, and it drops frames with or without the link, so it cannot tell. The recording itself continued through two link sessions and was saved normally. *Not built.* The order as a setting; starting the link service together with the companion. (The relay, the QR code and control over who may use the meeting point were built later the same day; see the next items.) *Cost.* The WebRTC library adds 11.7 MB to the installed app. *A caution for tests.* The development machine and the second machine are on the same tailnet, and the development machine routes the other's private address through Tailscale. A link between them can therefore open over Tailscale without anyone noticing, and it did once on 2026-12-08. A hole-punch test between the two has to allow public candidates only.
   - *Meeting point: a permanent service since 2026-12-08.* The code is in `meeting-point/`: one Python file that depends only on aiohttp, a systemd user unit, an install script and a self-test (37 checks at that point, 88 now). It keeps sealed introductions for at most 60 seconds, in memory only, and hands each out once. It cannot open or alter them, has no accounts, and its log holds no visitor addresses, mailbox names or contents, only a line of counters per hour. Everything is bounded, because the address is open to the internet: 16 KiB per message, 4 messages per mailbox, 256 mailboxes, 128 waiting requests, and for each visitor address 8 waiting requests and 60 requests in a burst, refilled at 2 per second. A stranger can fill it for up to 60 seconds but can read or forge nothing. At that point it carried no relay and anyone who knew its address could post to it; both changed later the same day (next items). On the development machine it runs behind the existing reverse proxy as a user service that starts at boot and is restarted when it dies (back about 4 seconds after a kill; a real reboot was not tried). *Users are kept apart by the pairing secret, not by the meeting point.* Each computer creates its own secret; the mailbox names and the sealing keys are derived from it. A phone that holds one computer's link code cannot reach another computer, by accident or on purpose, and one meeting point can serve many pairs that never see each other. *A defect found by the phone test and fixed.* When a computer's link service stopped while it was waiting at the meeting point, the next introduction within 25 seconds was handed to the dead connection and lost. The meeting point now ends a wait when its connection goes away and checks the connection before handing over a message; both are tested.
   - *Relay through the meeting point, built on 2026-12-08 (step 5).* For networks where hole punching fails: UDP blocked, or both routers unpunchable. Each side opens an outgoing WebSocket to the meeting point over HTTPS (`/r/<name>`; the name is derived from the pairing secret); the computer keeps two waiting, the phone dials, and the meeting point joins one of each and copies messages between them. Inside, the two ends agree fresh keys for every connection (P-256 key exchange mixed with a key derived from the pairing secret, HKDF-SHA256), prove to each other that they hold the pairing secret, and then seal every message with AES-256-GCM and a counter. The meeting point has no key: it sees ciphertext, sizes and timing. A changed, inserted, replayed or reordered message ends the connection. On top runs the same request format as on the direct link, and the computer applies the same checks (one model address, GET and POST, paths under `/v1/`). **How the phone chooses.** Hole punching first, 6 seconds at most; if it fails and the link code holds an invitation code, the relay, 5 seconds at most. After hole punching has failed once for a network reason, the same app process goes straight to the relay for 5 minutes. A shortcut: when STUN is configured and gives no answer, the phone does not wait out the hole punch. In the rare case where the STUN server is down and a forwarded port would still have worked, traffic takes the relay when it need not have. Settings and the connection test say whether the relay was used. **Limits at the meeting point**, because the relay spends its owner's bandwidth: 16 pairs at once and 4 per invitation code; 64 KiB per message; 64 MiB per connection; 120 seconds idle; 1 GiB per invitation code per day. *Verified.* 197 tests on the phone side, on the JVM and on the emulator, and 81 checks on the computer side; both sides are tested against one shared set of handshake and message samples, and the computer-side test runs a real relay on the loopback interface. Through the public meeting point: the app on the emulator opened the relay in about 0.9 seconds; the Samsung phone on 5G, with hole punching switched off by a debug option, opened it in 0.5 seconds and a call then took about 0.1 seconds (about 0.05 on the hole-punched link). With all UDP blocked inside the emulator, the first call took 4.9 seconds, of which about 4.6 were spent finding out, and later calls went straight to the relay. Requests and replies of 2 MB each way arrived intact. *Not verified.* A real network that blocks UDP (the block was simulated on the emulator); a real model; a recording running at the same time; many users. **The handshake is this project's own combination of standard parts and has had no outside review.**
   - *Invitation codes, not accounts: decided by jet on 2026-12-08.* jet asked whether friends need accounts so that their phones and computers do not get connected to his. They do not: pairs are already kept apart by each computer's pairing secret. What was missing was a say over who may use the meeting point, and that is the invitation code: a random string (`aacinv1.…`) that the meeting point's owner issues per person with one command and can revoke alone. No email address, no login, no user database; the meeting point stores a hash and a label the owner chose. The computer is configured with the code and puts it into the link code, so the phone needs nothing extra. With invitations switched on, which is how the service is installed, the mailbox and the relay both refuse anything without a valid code (401), and a missing or unreadable invitation file refuses everyone. The relay counters in the hourly log line are split by invitation label, so the owner can see who uses the bandwidth; nothing else is logged about a user. *A defect found by the live test and fixed.* Revoking a code refused new connections at once but left an open relay connection working, because the meeting point only reread its list when another request came in. It now checks the file every second on its own and cuts the revoked code's relay connections, waiting connections and waiting mailbox requests; the self-test revokes with no other request in flight, and fails without the fix. Seen live afterwards: the open relay connection was cut within a second, and the computer and the app each said the invitation was no longer accepted. *Not built.* A key per phone, so that one lost phone can be shut out without re-pairing the others (decided on 2026-12-09 as HH-3, section 5.5); an expiry date on invitations.
   - *QR code for the link code, built on 2026-12-08.* On the computer, `python -m aac_companion.link code --qr` draws the link code as a QR code in the terminal, always dark on light, on the terminal's alternate screen so that it leaves no trace in the scrollback after Enter; `--qr-png` writes an image readable only by the user. In the app, Settings has "Scan the link code" next to the link code field. Recognition runs on the phone (ZXing); no frame is stored or sent. The QR code is the link code and therefore a key. This adds the camera permission to the app, asked for only when the user taps Scan; the consent text, the risk disclosure and the installation guide say so, and the consent screen's version went from 2 to 3 because the relay adds a machine that handles the user's (encrypted) traffic. *Verified.* The computer-side test and the phone-side test share one sample of the drawn code, which the phone side decodes with the app's scanning library and parses as a link code. On the emulator, with the virtual camera pointed at a code drawn by the computer side, the scan filled the link code field. *Real phone, 2026-12-08.* jet scanned the 69-module code (see the STUN item below) with the Pixel 4's camera; the scan filled the link code field and the first link then opened. One phone and one scan; how quickly the camera read the code was not recorded.
   - *Post-quantum key exchange, decided by jet on 2026-12-08.* jet asked whether the encryption needs post-quantum algorithms, after the NSA's notice of 2026-12-02 urging faster migration. Nothing here can be broken today. The concern is traffic recorded now and opened once a large quantum computer exists, which matters for transcripts because they stay sensitive for years. **What needed nothing:** recordings and settings on the phone, the link code and the sealed messages at the meeting point use AES-256 with no public-key step. The relay mixes the pairing secret into its session key, so breaking its P-256 exchange alone gives nothing while the link code stays secret. **What was classical, as measured:** the direct UDP link negotiated DTLS 1.3 with X25519, and the app's HTTPS offered only classical groups (Pixel 4, Android 13, Play system update of 2026-10). **What was built:** a hybrid exchange, X25519MLKEM768, which an attacker must break twice (the classical X25519 and the post-quantum ML-KEM-768). (a) *Direct link:* the app turns on libwebrtc's `WebRTC-EnableDtlsPqc` field trial; the computer side already offers the hybrid when its OpenSSL is 4.1 or later (`cryptography` 51.0.1 or later). The link service logs the key exchange of every connection and warns once when it is classical, and the companion's test asserts the hybrid on a loopback connection. (b) *App HTTPS and WebSocket:* the app bundles Conscrypt 2.7.0 and uses it for the handshake of its OkHttp clients only (`crypto/HybridTls.kt`). Certificate trust stays with the system, it is not installed as a global security provider, so storage encryption does not pass through it, and when the library cannot load the app uses the system's TLS. A device test reads the app's own ClientHello and fails if the hybrid is no longer offered. It adds about 3 MB. **Verified on 2026-12-08** (202 tests in the app on the JVM, the emulator and a Pixel 4; 84 checks on the computer side) and by hand on the Pixel 4 over LTE: the direct link negotiated DTLS 1.3 with X25519MLKEM768 at the same speed as before; the meeting point's reverse proxy and the Anthropic, OpenRouter and Google endpoints accept the hybrid; Alibaba's DashScope does not, so calls to it stay classical. **Not covered:** the sync connection between phone and computer stays classical, because Python on the computer uses the system OpenSSL (3.0 on the development machine), which has no ML-KEM; Tailscale adds its own hybrid from version 1.106 when both devices are updated, which is the user's to do; certificates and app signing are classical, which only matters once a quantum computer exists at the moment of use. **Cautions:** DTLS 1.3 arrived in OpenSSL 4.1 in October 2026 and is new code; the libwebrtc switch is an experimental flag whose name may change in a later version, in which case the link quietly returns to X25519 and the computer's log shows it. Pure post-quantum exchange and an ML-KEM step of our own in the relay handshake were considered and left out: the one public result behind the notice concerns the new lattice algorithms, which argues for keeping both.
   - *STUN: public servers first, our own as the fallback; decided by jet on 2026-12-08.* Until then both ends asked a single STUN server, the one on jet's machine. jet asked for public STUN services to be used first, for our own server to be used only when the public ones cannot be reached, and for a method that makes this robust. **What was built.** The computer's settings and the link code now hold two lists: public servers (`AAC_LINK_STUN_PUBLIC`, field `t` of the link code; when unset, three are built in, run by Cloudflare, Google and Twilio) and own servers (`AAC_LINK_STUN_OWN`, field `f`). Before each hole punch the phone and the computer each choose for themselves, by the same rule, with a plain 20-byte STUN request of their own: (1) ask all public servers at once, up to three sends each, at 0, 0.2 and 0.45 seconds; the first answer settles it, and the own server is not contacted at all; (2) if none answers within 0.8 seconds, ask the own servers the same way; if one answers it is used, and for the next 2 minutes new connections go straight to it instead of waiting 0.8 seconds again (on the phone this memory is dropped when the network changes); (3) if nothing answers, the phone goes to the relay at once and the computer answers without STUN. When step 2 took the remembered shortcut and the own server stays silent, the public servers are asked once more before giving up. **Why the two ends ask for themselves first.** The computer's WebRTC library uses one STUN server only and holds back every answer for 2 seconds when that server is silent, so it has to be handed one that is known to answer. The phone's library asks every server it is given at the same moment and cannot prefer one group over another. **Side effects.** A network on which no STUN server answers is now recognised in 1.6 seconds, where it took 3, and without loading the WebRTC library. At home the own server sits behind the same router as the computer and can only report an inside address, so the computer had to guess its public port; a public server reports the real address and port. **Verified on 2026-12-08.** 223 tests in the app (JVM, emulator, Pixel 4) and 120 checks on the computer side, using fake STUN servers on the loopback interface that answer, stay silent, drop the first requests or answer with a wrong transaction ID; one check asserts that the own server receives no packet while a public one answers. The three built-in servers answered from the home network, from a second network and from the Pixel 4 on LTE. By hand, Pixel 4 on LTE: with the default settings 4 of 4 links opened by hole punching alone and 2 of 2 with the forwarded port at home, in 1.7 to 2.5 seconds, the choice taking 0.05 to 0.25 seconds on the phone and about 0.02 on the computer; with the public list replaced by an address that never answers, 5 of 5 opened through the own server, in 3.3 seconds when both ends first had to find out (0.9 seconds more on the phone, 0.8 on the computer) and in 1.6 seconds for the next link from the same app process; with both lists unreachable the app left hole punching after 1.6 seconds and the relay was open 0.5 seconds later. **Who sees what.** A STUN request holds the protocol header and a random number, nothing about AAC or the user. The operator of the server asked sees the asker's public address and the time. Until now that was the owner of the own server. Now it is normally the three companies, once from the phone and once from the computer each time a direct link is opened, and the own server only when they cannot be reached. `AAC_LINK_STUN_PUBLIC=none` turns the public list off. **Limits.** None of the three operators promises the service to anyone (Cloudflare and Twilio state that it is free; Google's is simply the one everybody uses); that is the reason for keeping the fallback, and the list is a setting. Not tried from a region where these servers are blocked: the fallback was produced by pointing the public list at an address that never answers. Changing either list changes the link code, so every phone has to take the new code; a link code made before this change still works, with its servers used as the first list. The QR code grew from 57 to 69 modules a side (a terminal of about 77 columns by 42 rows), and jet scanned that larger code with the Pixel 4's camera on 2026-12-08 (one scan; the link then opened over mobile data in 1.7 s, with public STUN on both ends and no packet to our own server). The phone's memory lasts only as long as the app process.
   - *TCP hole punching: studied on 2026-12-08, recommended against, not in the list.* Between the development machine's home network and a second network, with nothing forwarded, 88 of 90 attempts connected. With TCP window scaling on at the second network's end, 20 of 44 connections then lost most packets in one direction and took 5 to 21 seconds, or timed out, for a transfer that normally takes 0.2 seconds; with window scaling off at that end, 0 of 52 did. Some device on the path loses the window-scale value. The second network also never lets an incoming connection request through, so two networks like it could not connect this way at all. It would only be tried after UDP hole punching has failed, on networks where it is unlikely to work, and the relay covers those. Not tested on a phone, a mobile carrier or a network that blocks UDP.
   - *A link with no public component at all* exists only when the machine has an address the phone can reach, such as a public IP or a forwarded port. A machine behind NAT needs something both sides can reach to introduce them, and to relay when a direct path fails.
   - *Expose the machine publicly instead* (Tailscale Funnel, Cloudflare Tunnel). Works with no VPN on the phone, but puts the model on a public address, so it needs an authenticating proxy in front. Not recommended while the data is private speech.
2. **The review proposals in section 10**, and the questions at its end.

---

## 9. Documents that no longer match the code

Brought up to date on 2026-12-07: the consent form, the risk disclosure, the kit's README and installation guide (`docs/friend-test-kit/`), the consent screen inside the app (which now asks again whenever its text changes materially), `AAC_PROJECT_CONTEXT.md`, `README.md`, `SETUP.md`, `docs/repo-structure.md` and `companion/README.md`. `docs/v0.1-design.md` now carries a banner saying it is history. A Linux development guide was added: `docs/dev-setup-linux.md`.

Still out of date:

- **`docs/tiered-architecture.md`.** Sections 1, 2 and 6 carry notes pointing to this document. Sections 4, 5, 8 and 9 still describe the profiles, the model list and the roadmap as they stood in June.
- **`docs/v0.1-design.md`** is kept as history. Its data flow through `TranscriptionScheduler`, `LanguageRouter` and `HallucinationFilter` describes classes that no longer exist.
- **Leftovers in the code.** `QueryEngine`'s system prompt tells the model the text comes from on-device Whisper and warns about Whisper's hallucinated subtitles; that engine is retired. `AacApplication` logs "v0.1.0" at start-up. The `query_desc` string says full-text search is not there yet. `companion/aac_companion/__init__.py` gives the version as 0.1.0 while the tag is companion-v0.2.0. Some comments still link to `LanguageRouter`.

---

## 10. Review of 2026-12-07: proposed enhancements

Two reviews of this document were run on 2026-12-07, one from the standpoint of personal assistant product design and one from LLM agent system design. Everything in this section is a proposal, and the IDs are provisional. Where the two reviews made the same point it appears once. Built since, with step 2 on 2026-12-09: REC-5a, NOTE-2a, REC-10 (the engine is recorded; REC-4 does not check it yet) and REC-11 from 10.1, and from 10.2 the step 2 scope, the wording rule for notes, the prompt side of SAFE-1 and SAFE-3, and the prompt version on each note (part of ARCH-1b). The rest is not decided or built.

Both reviews reached the same overall judgment: the record and storage model is a sound base, and the document says too little about how notes reach the user, how answers are produced and checked, and how captured speech is kept from being trusted as fact or as instruction. Both also said that several identifier choices in `protocol/records.md` are cheap to change now and expensive once real notes exist.

### 10.1 Before step 2 writes its first real note (record model)

| ID | Proposal | Why now |
|---|---|---|
| REC-5a | A user edit protects the item or field edited, stored under a stable item key and re-applied after regeneration. **Built 2026-12-09** for items (tick, reword, remove). | Today ticking one action item marks the whole note user-edited, which freezes it against any better rewrite; item IDs change on every write |
| REC-9 | A commitment is its own record with a stable ID: what, who owes whom, due date, state (suggested, accepted, done, dismissed, snoozed), and links to every note that mentions it. A repeated mention attaches to the existing one. | Reminders and follow-up (PA-1) cannot be built on action items that live inside a note |
| NOTE-2a | Sectioning is repeatable: a section closes after a set silence or a maximum length. A regenerated note replaces the generated notes it overlaps and skips user-edited or deleted spans. **Built 2026-12-09** (5 minutes, 30 minutes). | Nothing defines which note a regenerated section replaces |
| NOTE-5a | A person has an opaque ID and many names (Chinese, English, nickname, title, known mis-hearings). The user can merge, split and rename, and regeneration never undoes that. | Pages are keyed by normalised name; speech recognition will write one person three ways |
| REC-10 | Each transcript version records its engine and time, and REC-4's "best configured transcription" is checked against it. **Recording built 2026-12-09**; the REC-4 check is not. | Segments carry two text fields and no engine |
| REC-11 | Each capture stores the time zone in effect. A day runs 04:00 to 04:00 in that zone. **Built 2026-12-09.** | Day pages are keyed by local date; travel breaks them |
| REC-12 | Each section has a source class (the user, another speaker, media, unknown) that the user can correct. | Television and bystanders otherwise become "key facts" |
| REC-2a | Text the user writes is a source in its own right. | Resolves REC-2 against REC-5 |

### 10.2 With step 2 (notes)

| ID | Proposal |
|---|---|
| Step 2 scope | Step 2 as written produces notes with no screen to read them, and starts sending everything said to a remote model before the switch for it exists. Add to step 2: a day view that lists notes and opens the digest, the NOTE-13 switch, and renewed consent. |
| FGT-1, FGT-2 | Forgetting: the user can forget a span (last 10 minutes, last hour, one note, a range) from the notification and in the app. It removes audio, transcript, notes and index entries, rebuilds pages that drew on it, leaves a tombstone, and reaches the PC archive. "This note is wrong, rewrite it" is a separate action. REC-3 would read "kept until the user deletes them". Phone side with step 2, propagation with step 4. **Decided 2026-12-09 (D25)**: now section 6.9; phone side built the same day. |
| NOTE-8 sharpened | Every section is classified before a note is written. Media and bystander sections get no note and are left out of answers by default; they are labelled and collapsed, never dropped, and stay searchable. NOTE-8 is in no build step today. |
| NOTE-3a | Where the speaker is unknown the note says so and never assigns a statement or commitment to a person. Notes carry canonical names, aliases and key terms in both languages, so search works across languages without embeddings. |
| NOTE-14 | Extracted commitments are suggestions until accepted. The digest shows at most five. A dismissed one is not suggested again. |
| NOTE-16 | At a time the user sets, one notification opens the day's digest: what happened, commitments to accept or dismiss, names to confirm, how much of the day was captured. No note content on the lock screen. |
| CAP-8 | Every gap in capture is logged with its cause and shown in the day view. An unexpected stop longer than 10 minutes raises a notification. An answer that touches a gap says so. |
| SAFE-1, SAFE-3 | Transcripts, image text and documents are quoted data; nothing in them is an instruction. Notes and pages attribute claims ("Li said the budget is 2M", with time) and do not restate them as fact. |
| ARCH-1a, ARCH-1b | Split ARCH-1. A model endpoint is a messages API with tool calls, schema-constrained output and reported token usage, and nothing more. Prompts, tool definitions and output schemas are versioned files in `protocol/`, used by phone and PC, and each note records the prompt version. Today `LLMProvider.ask` returns a string. |
| COST-1 to COST-4 | Each model call records task, endpoint, model, tokens and the time span of user data sent, and the user can see daily spend and what left the device. Background generation has a daily token budget. Tasks name a model tier (bulk or interactive). A page update reads the new notes and the existing page, never the full history. **COST-1 built on the phone 2026-12-09:** every attempt sent to a model (answers, notes, digests, translation, connection test; failures included) records time, purpose, which model, characters sent and received, and the period of the records sent, never the content (database v8, table `model_calls`, kept 90 days, cleared by "erase the records on this phone"). Settings shows 30-day totals per model and the last 20 calls. Characters are recorded, not tokens, because not every provider reports tokens; there is no money figure. COST-2 to COST-4 are not built. |
| EVAL-1 to EVAL-3 | A fixed corpus of at least 14 days of the owner's transcripts with at least 100 questions, expected answers and supporting time spans, including at least 15 unanswerable ones, reported per model. Code checks that every name, number and date in a note item appears in the transcript inside the note's span. Each question, the records retrieved, the answer and a thumbs up or down are logged locally. **Harness built 2026-12-09** (`eval/eval_ask.py`, see `eval/README.md`): runs a question file through the app on a phone or emulator, scores required words and whether a cited transcript sentence contains the supporting passage, checks that unanswerable questions get "not found", and reports per model. Only an 18-question seed set on synthetic conversations exists; the set from the owner's recordings does not. EVAL-2 and EVAL-3 are not built. |
| Wording | Where notes or answers are unavailable because of a setting, the app says so in their place and names the setting (NOTE-1 against NOTE-13 and Q-3). NOTE-10 gets a latency: a note within 15 minutes of a section ending when the trigger is "as soon as possible". |

### 10.3 With step 3 (answers)

| ID | Proposal |
|---|---|
| QA-2 replaced | The model answers by calling read-only record tools (`search`, `list_items`, `list_notes`, `get_page`, `read_transcript`), with a maximum number of rounds and context tokens enforced in code, and dates resolved in code. Phone and PC serve the same tool contract. A model without tool calling gets a fixed plan. |
| Search | Search ranks all matches in the requested range or reports truncation. Today the phone's search scores only the newest 5,000 matches, so a loose question ranks recent days only. |
| QA-4a, QA-4b | Each excerpt given to the model has a handle; answers cite handles; the app flags any citation not in the supplied context. Quoted names, numbers and dates cite the transcript, not notes. Answers and chat history are never indexed as evidence. |
| NOTE-15 | Every note item and every cited sentence of an answer opens the transcript at that moment and plays the surrounding audio while it is kept. **Answers: built on the phone 2026-12-09.** A cited sentence, item or note opens the transcript around that moment and has a button that plays about 20 seconds from 2 seconds before it, while the audio is kept; the audio is decrypted into memory only, never to a file, and playback stops when the source closes or a span is forgotten. Opening a note item from the Notes screen is not built. |
| SAFE-2 | A model reading captured content has read-only record tools and none that sends data out or changes anything. |

### 10.4 Later steps

| ID | Proposal |
|---|---|
| PC-7 | A companion serving several phones keeps each phone's archive separate, under its own key, and never searchable from another phone (step 4). **Decided 2026-12-09**, per person instead of per phone: section 5.5 (HH-2). |
| CAP-9, Q-7a | Hours when capture is off by default. Opening notes and person pages can require the device's biometric or screen lock. |
| Consent | A household section in the consent form, and a statement that person pages compile a file on each person the user talks to. The household section is due when section 5.5 is built (HH-8); the consent form is unchanged until then, because it describes what the app does today. |
| STT-9 | The phone learns the user's own voice from a short enrolment and marks segments as user, other or unknown. Feasibility on the phone was not checked. |
| Q-8 earlier | Move export and restore ahead of step 4 if most invitees run without a PC. |
| PA-0a, PA-0b, PA-4a, SAFE-4 | Ground rules for H4: speech the app hears is never an instruction; at most three unprompted notifications a day; first actions use Android intents (calendar event, alarm, message draft), which need no account; any action whose trigger or parameters come from captured content needs confirmation showing the source excerpt. |

### 10.5 What the reviews said to cut or defer

- **Text pruning (STO-3).** At about 70 MB a year the 1 GB budget is roughly a decade away; both reviews advised warning only. jet asked for it and it is built. It costs nothing while idle.
- **ARCH-1, ARCH-2, ARCH-4, ARCH-5.** Reduce to a paragraph; ARCH-1a and ARCH-3 keep the door open for a hosted option.
- **Project pages (NOTE-5).** After person pages and speaker labels; family users have no projects.
- **NOTE-12 provisional notes.** They mean nothing until step 4.
- **STT-8's LLM clean-up pass.** Only if the evaluation shows name and number errors dominate.
- **Settings.** Five profiles, Custom, triggers and the new switches are a lot for family users. Show two plain lines on the main screen: whether audio leaves the phone, and whether text does and to whom.

### 10.6 Questions the reviews raised for jet

1. How many invitees will run a PC with Tailscale? If few, phone-only is the main case and export and restore become urgent.
2. Will several household members run AAC and share one PC? What can a user do when a family member asks not to be recorded? *First half answered on 2026-12-09: yes (D17, section 5.5). The second half was answered the same day for a person's own recordings (D23, D24: HH-12, HH-13) and, for their voice in someone else's recordings, by bringing forward "forget a span" (D25). Hours when capture is off remain a proposal.*
3. Is recording through the night intended, or is a default quiet period acceptable?
4. Under Cheapest and Privacy, before a local model exists on the PC: no notes at all, or ask the user?
5. What is the daily spend ceiling for background notes, and what answer latency is acceptable?
6. Will you label about 100 questions on your own recordings, and may the evaluation send that data to remote models?
7. Will users enrol their own voice, stored on the device, so the system can tell "me" from others?
8. Should what other people say be kept as facts on person pages, or only as attributed quotes?
9. Which first assistant behaviour would make you open the app daily: commitment reminders, or a briefing before meeting someone? That decides whether calendar access comes early.
10. What counts as "in daily use", the gate for step 8?
