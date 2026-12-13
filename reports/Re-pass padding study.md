# Re-pass padding study: is ±1 s enough?

Date: 2026-12-13. Question from jet: "please check the data on if ±1 s is enough, or may need longer buffer range to avoid data got
truncated." The plan (`scratchpad/engines-design/plan.md` §B.3, §G #3, C12) cuts each phone sentence `[start, end]` out of the
capture with up to 1 s padding on each side. The padding stops at the midpoint of the gap to the neighbouring sentence. Each cut is sent
to FireRedASR2-AED int8, which gives no word timestamps.

Data: jet's archive on this PC (one member, two phones: 3ce4d4 = the Pixel, 825df6 = the other phone). It covers 2026-12-08 to
2026-12-12 (days start at 04:00 local): 2,496 captures, 133.8 recorded hours, and 19,154 phone sentences. The study used a read-only copy
of `records.sqlite`, and decrypted audio only in memory. No text was printed or stored. All results below are counts, lengths, times and
ratios. CPU used: about 2,900 s of audio through FireRedASR2 (2 threads; RTF 0.91 on this busy machine), plus decoding and VAD.

## Short answer

1. **With the midpoint limit, the ±1 s padding almost never applies.** The phone's sentences touch each other: 87.5 % of sentence
   ends are exactly the next sentence's start (gap 0), and 70 % of sentences have no gap on either side. Only 12.5 % of sentence edges
   inside a capture have a gap of 2 s or more. The phone's spans already include the pauses between sentences.
2. **Most truncation does not come from the padding size. It happens at capture boundaries.** In 40 % of captures, the first
   sentence's start was clamped to 0. Its real start lies in the previous capture: a median 18 s earlier (p75 40 s, p90 88 s). In a
   sample of 10 such sentences, FireRedASR2 on the clamped cut matched 29 % of the phone's characters and 6 % of the sentence's first
   quarter. Adding the previous capture's tail raised this to 55 % and 51 %. 7 of the 10 gained at least 0.2, and none lost.
3. **Where a gap exists, 1 s covers about half of the cases where speech continues past the edge; 2 s covers about two thirds.** The
   midpoint limit keeps cuts from overlapping, so 2 s adds only +2.7 % speech hours over the planned 1 s.
4. **Overlapping padding (no midpoint limit) duplicates the neighbour's words and does not reduce loss.** Characters duplicated
   between neighbouring outputs rose from 1.7 % (no padding) to 10.6 % (±1 s) and 17.6 % (±2 s). Characters lost stayed at 21–22 %
   in every variant.
5. **A finding outside the padding question: the input level matters more than the padding.** FireRedASR2 often returns one fixed
   3-letter output on quiet far-field audio. The 250 ms loudness of the sentences is typically −40 dBFS (p90). Raising each cut to
   −20 dBFS before decoding reduced these collapses from 7 of 36 to 2 of 36 single-sentence cuts. The share of the phone's characters
   matched rose from 0.40 to 0.50.

## 1. What the phone's sentence times look like (all 19,154 sentences)

| | value |
|---|---|
| sentence length | median 5.3 s, p90 19.8 s, p99 61 s; 689 sentences over 30 s (10.6 h) |
| characters per second (phone text) | median 2.5 (CJK characters + Latin words) |
| gap to the next sentence in the same capture | 0 in 87.5 %; the non-zero gaps are ≥ 2.4 s in all but 20 of 2,229 (p10 2.5 s, median 5.1 s) |
| sentence edges inside a capture with gap ≥ 2 s / ≥ 4 s | 12.5 % / 7.4 % |
| sentences with gap 0 on both sides | 70 % |
| blank phone sentences (C12's "non-blank neighbours" rule) | 0 — the rule has no effect on this archive |
| engines | sherpa 13,978 (11,561 end with a full stop, question or exclamation mark); no engine field 5,176 (older build, 12-08 to 12-10) |

Why the gaps are 0: in the punctuation mode of `SherpaOnnxProvider.StreamSession.feed`, the text between two endpoints is split into
sentences by **character share of the time span**. Each new sentence starts exactly where the previous one ended. Silence and
endpoint delay are counted inside the spans. A non-zero gap appears only when an endpoint fired on silence (rule 1, 2.4 s) with nothing
pending. This is why the non-zero gaps start at 2.4 s.

Capture boundaries: `RecordingService.writeLiveSegment` writes each sentence into the capture that is current **when the sentence is
emitted**. It clamps the start to `max(0, absStart − sliceStart)`. In punctuation mode the last sentence is held back until the next one
appears. So the sentence spoken across a slice rotation lands in the new capture with start 0:

| | value |
|---|---|
| captures whose first sentence starts at 0 | 1,010 of 2,496 (995 with audio); 919 have a same-phone predecessor that ends exactly where they start (gap 0 ms) |
| of those, zero-length sentences (entirely in the previous capture) | 85 |
| previous capture's last sentence ended before the boundary by | p10 3.3 s, p25 8.7 s, median 18 s, p75 40 s, p90 88 s, p99 207 s |
| last sentence of a capture ends before the capture's end by | median 19.8 s (this tail is the next capture's carried-over sentence) |
| sentences in 17 zero-length captures without audio | 225 (the re-pass skips them; not a padding question) |

## 2. Energy and VAD check (150 sampled items)

Method: Silero VAD v6, 32 ms frames, speech = probability ≥ 0.5. Pauses shorter than 0.2 s were joined. Raw VAD missed most of this
far-field speech: in 18 of 30 spans the phone had text but VAD found none. So VAD ran after a slow automatic gain (±1.5 s window,
target −20 dBFS, at most +40 dB). This brought the misses down to 8 of 30. Energy was measured in 250 ms bands against the capture's
10th-percentile floor. Treat the VAD as "any voice", including TV and people farther away.

**B1, 55 shared boundaries (gap 0):**
- 26 of 55 (47 %) fall inside voice.
- A pause of at least 0.2 s is within 0.25 / 0.5 / 1 / 2 / 3 s of the boundary for 30 / 34 / 38 / 41 / 42 of 54.
- The rest sit inside long continuous sound (p90 distance 10.7 s).

**B2, 55 sentences with a gap on at least one side** (sentence median 5.1 s; gaps median 2.6 s before and 2.5 s after):

| | start edge | end edge |
|---|---|---|
| edge falls inside voice | 17 / 55 | 21 / 55 |
| … of these, the voice reaches beyond the edge by ≤ 0.5 / 1 / 1.5 / 2 / 3 s | 4 / 9 / 11 / 12 / 14 of 17 | 5 / 9 / 11 / 14 / 16 of 21 |
| edges with a gap ≥ 1 s that fall inside voice | 11 / 38 | 9 / 31 |
| from the edge to the first / last voice inside the span | median 0.32 s, p75 1.17 s | median 0.52 s, p75 1.45 s |
| voice share inside the phone's span | median 0.43 | |
| any voice ≥ 0.2 s within 1 / 2 / 3 s outside the edge (only where the gap is that large) | 13/38, 14/34, 8/18 (mean 0.27 / 0.56 / 1.0 s) | 10/31, 12/31, 8/15 (mean 0.26 / 0.58 / 1.0 s) |

Taking both sides together, 38 edges fall inside voice. A 1 s pad reaches the end of that voice in 18 of them (47 %), 2 s in 26 (68 %),
and 3 s in 30 (79 %). Starts and ends behave about the same.

**B3, 40 capture-first sentences that start at 0:**
- The previous capture's tail (after its last sentence) is median 19.6 s long.
- The tail holds median 6.7 s of voice: ≥ 1 s in 28 of 40 and ≥ 3 s in 25 of 40.
- Median share of the sentence's voice that sits in the previous capture: 0.47.

## 3. Recognition check with FireRedASR2 (60 sentences)

Texts were compared only as numbers, as character sequences: CJK characters, Latin letters and digits, with no spaces or
punctuation. Two sequences are aligned by matching blocks of 2 or more characters. "Own match" = the share of the phone's characters
for that sentence that are found in the output.

**R1: 12 runs of 3 touching sentences (36 sentences).** Reference = one decode of the whole run (811 characters; the phone had 975).
Then each sentence was decoded separately:

| cut | output characters (× reference) | reference characters reproduced by no cut | characters in two cuts (duplicated) | neighbour's phone characters inside outputs | own match |
|---|---|---|---|---|---|
| at the phone boundaries, no pad | 1.54 | 21.5 % | 1.7 % | 204 | 0.40 |
| boundary moved to the nearest VAD pause (≤ 1.5 s) | 1.56 | 19.2 % | 1.8 % | 208 | 0.41 |
| ±1 s, overlapping | 1.92 | 22.2 % | 10.6 % | 363 | 0.46 |
| ±2 s, overlapping | 2.44 | 22.1 % | 17.6 % | 432 | 0.49 |
| one decode, split back by aligning with the phone text | 1.00 | 1.1 % | 0 % | 164 | 0.41 |

Snapping moved only 5 of 24 boundaries; the other 19 were already in a pause or had none near. The losses barely change with padding.
They come from FireRedASR2 giving different output for different windows of the same audio, not from where the cut is (see §3a).
Overlap mainly adds the neighbour's words.

**R2: 14 sentences with gaps ≥ 2 s on both sides** (median 5.0 s; gaps median 6.3 s before and 8.9 s after):

| pad | sentences that gained ≥ 2 characters at the start / end | characters added at the start / end | of those, the neighbour's phone characters | own match |
|---|---|---|---|---|
| 0 | — | — | — | 0.51 |
| 0.5 s | 5 / 3 | 22 / 25 | 0 / 0 | 0.42 |
| 1 s | 7 / 2 | 51 / 11 | 2 / 0 | 0.46 |
| 2 s | 7 / 2 | 76 / 46 | 2 / 0 | 0.42 |
| 3 s | 6 / 2 | 47 / 25 | 0 / 0 | 0.46 |

- 6 of the 14 gave the same output at every pad (own match 1.0, 1.0, 0.98, 0.91, 0.86, 0.33). For these, padding neither helps nor
  hurts.
- The other 8 switch between a full output and a fixed short output as the window changes, so the averages move for that reason.
- Added characters appear more often at the start than at the end, and they are almost never the neighbour's words.

**R3: 10 capture-first sentences starting at 0** (tail median 7.8 s, sentence median 5.8 s inside the new capture):
- Characters: cut [0, end] alone 274, with the previous capture's tail prepended 920 (the phone had 462).
- Own match: 0.29 → 0.55.
- Own match on the first quarter of the phone text: 0.06 → 0.51.
- Gained ≥ 0.2: 7 of 10; lost ≥ 0.2: 0 of 10.

### 3a. FireRedASR2 collapse and input level (62 windows)

The same windows were decoded twice: as recorded, and scaled so that the p90 of the 250 ms band RMS is −20 dBFS (median gain +20 dB,
limit +50 dB). FireRedASR2 gives the same output each time for the same input, so the differences come from the window and the level.

| windows | median length | median level (p90 band) | collapses (≤ 4 characters where the phone had ≥ 8), as recorded → normalised | own match, as recorded → normalised |
|---|---|---|---|---|
| 12 whole runs | 14 s | −35 dBFS | 5 → 4 | 0.40 → 0.45 |
| 36 single sentences | 4 s | −40 dBFS | 7 → 2 | 0.40 → 0.50 |
| 14 isolated sentences | 5 s | −41 dBFS | 0 → 0 | 0.51 → 0.50 |

- Of 29 outputs of 4 characters or fewer, 24 are one identical 3-letter Latin string. This is the model's fallback on audio it
  cannot read.
- Collapsed windows were quieter: median −40 dBFS, against −35 dBFS for the others.
- Normalising improved own match by ≥ 0.2 in 5 of 49 windows and made none worse by ≥ 0.2.
- Long windows collapse more often than single sentences: 5 of 12 against 7 of 36.

## 4. Cost (all Dec 8–12 timestamps, captures with audio)

Speech hours = audio sent to the engine. With the midpoint limit, cuts never overlap, so this is the merged span. With overlapping pads
each sentence is decoded on its own, so overlaps are counted twice. Node hours use the plan's RTF 0.875; the budget is 10 h/day.

| day | recorded h | no pad | ±1 s capped (plan) | ±2 s capped | ±3 s capped | ±1 s overlapping | ±2 s overlapping | capture-tail carry-in (all / ≤ 60 s / ≤ 30 s) | recommended (±2 s capped + carry-in, all) | node h at RTF 0.875 |
|---|---|---|---|---|---|---|---|---|---|---|
| 12-08 | 15.06 | 5.97 | 6.50 | 6.91 | 7.22 | 7.71 | 9.45 | 0.27 / 0.26 / 0.24 | 7.18 | 6.3 |
| 12-09 | 14.02 | 3.55 | 3.95 | 4.24 | 4.46 | 4.56 | 5.57 | 0.19 / 0.18 / 0.17 | 4.43 | 3.9 |
| 12-10 | 28.77 | 4.80 | 5.20 | 5.49 | 5.72 | 5.94 | 7.08 | 0.77 / 0.43 / 0.30 | 6.26 | 5.5 |
| 12-11 | 39.74 | 14.21 | 14.40 | 14.56 | 14.69 | 16.60 | 18.99 | 3.45 / 2.41 / 1.72 | 18.01 | 15.8 |
| 12-12 | 35.82 | 18.13 | 18.28 | 18.42 | 18.56 | 22.07 | 25.99 | 4.00 / 3.01 / 2.11 | 22.42 | 19.6 |
| total | 133.8 | 46.67 | 48.34 | 49.62 | 50.65 | 56.89 | 67.07 | 8.67 / 6.29 / 4.53 | 58.29 | 51.0 |

- Compared with no pad, the capped pad adds +3.6 % (1 s), +6.3 % (2 s) and +8.5 % (3 s). Overlapping pads add +21.9 % (1 s) and
  +43.7 % (2 s).
- The recommendation is +20.6 % over the plan: +10.0 speech hours, +8.7 node hours over 5 days, +1.7 node hours/day. Almost all of it
  is the carry-in, which recovers text that is lost today.
- Averages: plan 8.5 node h/day, recommended 10.2 node h/day, against the 10 h budget. Two-phone days (12-11, 12-12) were already
  over the budget with no padding at all (12.4 and 15.9 node h). The backlog builds on those days and drains on lighter ones, as the plan
  already says (B.11).
- Sentences under 1.5 s are 6 % of sentences but only 0.28 h (0.6 %) of speech hours, so how they are handled does not change the
  cost.

## 5. Recommendation (concrete parameters)

1. **Padding: symmetric, `padMs = 2000`, limited at the midpoint of the gap to the next non-blank sentence (no overlap).** It adds
   1.3 h over 5 days compared with 1000. It covers about two thirds of the edges where speech continues past the edge, against about half
   for 1000. Keep the allowed range 0–3000. Asymmetric padding is not worth it: starts and ends need about the same, and added text
   appears slightly more often at the start.
2. **Cap rule: keep the midpoint limit; do not allow overlap and dedupe.** Overlap multiplies duplicates (1.7 % → 10.6 % → 17.6 %)
   and does not reduce loss. Without timestamps, dedupe would have to match text against the neighbours, and that matching would fail
   often.
3. **Carry-in across capture boundaries (new; this is where text is cut off today).** Applies when a capture's first sentence has
   `startMs == 0` (zero-length ones included) and the same phone's previous capture ends exactly where this one starts (|gap| < 2 s):
   - Cut that sentence as the previous capture's audio from its last sentence's `endMs` to its end, followed by this capture's
     `[0, endMs + pad]`. `carryInMaxMs` = none (the whole tail; p90 88 s).
   - The previous capture's last sentence then gets no end pad, because the carried-in sentence is its neighbour at gap 0.
   - Items over 30 s are split at the quietest point as planned, and the joined text is written to the one sentence.
   - Cost: 8.67 h over 5 days. A 60 s limit would save 2.4 h but cut the longest 10–25 %.
   - This needs `RepassInput` to carry the predecessor capture's id and its last sentence end. The work key needs a new
     `CUT_VERSION`, e.g. `"sent-2"`.
4. **Phone fix (separate, for new recordings):** in `RecordingService.writeLiveSegment`, store a sentence whose `absStart` is before
   the slice start under the capture that holds `absStart`, or keep its true start. The clamp `coerceAtLeast(0L)` loses that start. After
   that fix, carry-in is only needed for older data.
5. **Short sentences and tiny gaps: do not merge.** Gaps are either 0 or ≥ 2.4 s, so the "tiny gap" case does not occur. Merged
   windows collapse more often (5 of 12 against 7 of 36). Splitting a merged result back by aligning it with the phone text worked
   (1.1 % lost, 0 duplicated), but the collapse risk outweighs it. Sentences under 1.5 s are 0.6 % of the hours: keep them as single
   items and let the sanity checks decide. FireRedASR2 on cuts under 1.5 s was not measured.
6. **Level before decoding (outside the padding question; worth adding with the same cut version):**
   - Scale each item so that the p90 of its 250 ms band RMS is −20 dBFS, with at most +50 dB gain, clipped at ±1.0.
   - Extend the B.4 collapse check to items ≥ 1.5 s: output of 4 characters or fewer where the phone had ≥ 8 → keep the phone text.
     The fixed 3-letter output on 2–4 s items otherwise passes, because the current check starts at 4 s.
7. **Not recommended now:** moving boundaries to the nearest VAD pause. It moved 5 of 24 boundaries and reduced loss only from
   21.5 % to 19.2 %.

## 6. Limits

- The samples are small: 150 for VAD, 60 for recognition. Counts are given so the uncertainty is visible.
- There is no human transcript. "Own match" compares against the phone's own recognition, which is itself wrong in places. It is used
  only to compare cuts with each other.
- The VAD counts TV and distant voices as speech, so "voice beyond the edge" overstates speech that belongs to the sentence. The
  recognition check found almost no neighbour words in added text.
- FireRedASR2's window sensitivity (§3a) is large on this far-field audio. It hides small padding effects: 8 of the 14 isolated
  sentences changed output for that reason.
- Budget numbers use RTF 0.875 (plan); this run measured 0.91 at 2 threads while other work was running.

Scripts (read-only, counts only) are in `/tmp/claude-1001/s/386128258366/scratchpad/pad-study/` (`stage_a.py` timing, `stage_b.py` VAD,
`stage_c.py` recognition, `stage_d.py` level, `cost.py`). The decrypted copy of the database used there has been deleted.
