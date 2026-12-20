# AAC server runbook

How to run the PC side of AAC day to day: the services, people and devices, pairing a phone by QR code, web access,
archives, and what to do when something goes wrong.

All commands are run from the repository root (`Ambient-Audio-Companion/`) on the archive PC, as your normal user.
None of them needs `sudo`.

> **Keys stay keys.** Device codes (`aaclink2.…`), their QR codes, invitation codes (`aacinv1.…`), `link_secret.txt`,
> `link_invite.txt`, `archive.key`, `mail.sealed`, `speech-nodes.sealed`, the speech node's `local-enrol.code` and `clients.json`,
> and the files under `companion/data/web/` are credentials.
> Don't paste them into chats, screenshots, issues, commits or logs. Delete code files once the phone has them.

---

## 1. What runs where

| Piece | Service | Listens on | Job |
|---|---|---|---|
| Meeting point | `aac-meeting-point.service` (on the machine with the public host name) | `127.0.0.1:8787`, published by the reverse proxy as `https://<your-host>/aac-mailbox` | Lets a phone and this PC find each other; relays traffic when a direct path can't be punched. Only invited PCs may use it. |
| Link service | `aac-link.service` | UDP (`AAC_LINK_PORT`) | Waits at the meeting point for your devices, sets up the direct encrypted link, recognises each device by its own key, and hands requests to the front door. |
| Front door | `aac-frontdoor.service` | `127.0.0.1:8765` (phones, via the link) and `http://localhost:8770` (web page) | Knows the people and devices, keeps each person's archive, syncs with phones, writes notes, answers questions, serves the web page. Forwards model calls to your model server. |
| Speech service | `aac-speech.service` (installed by `speech/install.sh`, §6a) | `127.0.0.1:8790` only | Transcribes for the front door (SenseVoice). Phones never talk to it directly. Without it, transcription requests get `503`; everything else works. |
| Model server | yours (e.g. the vLLM box) | `AAC_COMPANION_MODEL_UPSTREAM` | Notes, digests and answers. |

Where things live:

| Path | What |
|---|---|
| `~/srv/aac-link/` | The installed copy the services run (`aac_companion/`, `.venv/`), plus the two settings files below. |
| `~/srv/aac-link/link.env` | Link service settings: `AAC_LINK_MAILBOX=https://<your-host>/aac-mailbox`, `AAC_LINK_FRONTDOOR=https://127.0.0.1:8765`, optional `AAC_LINK_PORT`, `AAC_LINK_STUN_OWN`, `AAC_LINK_PUBLIC_NAME`. |
| `~/srv/aac-link/frontdoor.env` | Front door settings: `AAC_COMPANION_MODEL_UPSTREAM`, `AAC_COMPANION_HOST=127.0.0.1`, optional `AAC_COMPANION_WEB_PORT` (0 = web page off), `AAC_COMPANION_MODEL_REMOTE=1` if the model is an outside service, `AAC_COMPANION_NOTES=0` to stop the PC writing notes, `AAC_COMPANION_NOTES_MAX_TOKENS` / `AAC_COMPANION_NOTES_THINKING_BUDGET` and `AAC_COMPANION_ASK_MAX_TOKENS` / `AAC_COMPANION_ASK_THINKING_BUDGET` / `AAC_COMPANION_ASK_HARD_MAX_TOKENS` / `AAC_COMPANION_ASK_HARD_THINKING_BUDGET` for reasoning models (§6), `AAC_COMPANION_SPEECH=0` to turn transcription off (§6a). |
| `companion/data/` (also reachable as `~/srv/aac-link/data`) | Everything the PC keeps: `people.json`, `devices.json`, `archive.key`, `people/<person>/` (archives), `web/` (web sign-in details), `mail.sealed`, `speech-nodes.sealed` (the speech node's address and key), `speech/state.json` (counts only, for `aac speech status`), `link_secret.txt`, `link_invite.txt`. Not in git. |
| `~/srv/aac-speech/` | The speech service: its own code, virtual environments, models, `speech.toml`, and `data/` (`clients.json` holds the key it shares with this PC). See `speech/README.md`. |

The two `.env` files hold your own host name. They're private to you and must not be committed.

---

## 2. Everyday service commands

```bash
bash companion/link-service/install.sh status          # running? start at boot? web address, model address
bash companion/link-service/install.sh logs 100        # last 100 lines of the link service
bash companion/link-service/install.sh logs 100 frontdoor
bash companion/link-service/install.sh restart         # front door, then link service
bash companion/link-service/install.sh stop
bash companion/link-service/install.sh install         # install or UPGRADE (see below)
```

- **Short command:** `install` also puts `aac` in `~/.local/bin`. `aac status`, `aac logs 100`, `aac restart` work like the lines above,
  and `aac <anything else>` is `install.sh admin <anything else>` (e.g. `aac devices list`, `aac people add <name>`). `aac help` lists them.
- **After changing code in the repository**, run `install` again. The services run the copy in `~/srv/aac-link`, not the repository.
  `install` copies the code, updates dependencies, and restarts both services.
- **A restart cuts phones off for a few seconds.** They reconnect on their own.
- **Start without logging in:** `status` says whether "linger" is on. If not, run `loginctl enable-linger "$USER"` once.
- **Logs** contain member ids, event names and counts only. They never hold transcripts, notes, answers, passwords or codes.
  If you ever see record content in a log, that's a bug.

Meeting point (on the machine that runs it):

```bash
bash meeting-point/install.sh status | logs | restart | install
bash meeting-point/install.sh invite list
bash meeting-point/install.sh invite add <name>        # an invitation for another PC; the code is a key
bash meeting-point/install.sh invite revoke <id-or-name>
```

---

## 3. People and devices

A **person** has one archive and one set of web sign-in details. A **device** (phone) belongs to one person and has its own key.
All of a person's phones sync into the same archive.

```bash
bash companion/link-service/install.sh admin people list
bash companion/link-service/install.sh admin people add <name>
bash companion/link-service/install.sh admin devices list
bash companion/link-service/install.sh admin usage            # disk use and counts per person (numbers only)
```

### 3.1 Pairing a phone with this PC (QR code)

The phone's **设置 → 我的电脑** page shows these steps and the command, with copy and "send to myself" buttons.

1. On the PC, open **AAC · 添加手机** from the app menu, or run in a terminal:

   ```bash
   aac pair                       # or: aac pair <person> --name "<device name>"
   ```

   It asks which person the phone is for (none asked when there is only one; you can also add a new person there),
   suggests a device name, shows the QR code, and waits. When the phone connects it clears the code from the screen
   and says **已连上**. Ctrl-C cancels and revokes the code.
2. On the phone: **设置 → 我的电脑 → 扫码添加电脑**, scan, and check that the computer and person shown are right.
3. Press **立即同步** once on the phone.

**Every device code must be used within 15 minutes.** A code no phone has connected with by then stops working on its own,
so a code left on a screen, in a file or in terminal history doesn't stay a key. `devices list` shows codes still waiting.

The older command still works, for scripts or when you need a file instead of a QR on screen:

   ```bash
   aac devices add <person> --qr          # = bash companion/link-service/install.sh admin devices add <person> --qr
   ```

   Ways to hand over that code:

   | Option | What you get |
   |---|---|
   | `--qr` | QR code printed in the terminal. Best choice: nothing is written to disk. |
   | `--qr-png <file>` | QR code saved as an image only you can read. Delete it after scanning. |
   | (no option) | The code written to `companion/data/device-code.txt` to paste on the phone. Delete it afterwards. |
   | `--print` | The code printed as text. Avoid this in a shared or recorded terminal. |
   | `--name <device name>` | Names the device (default: "<person>的手机"). Shown in `devices list` and used by `devices revoke`. |

   Then scan or paste it on the phone as above, and clear the terminal (or delete the file).

Each code works for one device. For a second phone, run `aac pair` again; both phones then sync into the same archive.

The phone reaches the PC from anywhere (home Wi-Fi, office, mobile data) through the meeting point. On Wi-Fi it uses a direct path when it can.
Audio only syncs on unmetered networks such as Wi-Fi. Text waits for Wi-Fi too, unless the person allows mobile data in 我的电脑.

When the phone syncs:
- every ~30 minutes while it is on Wi-Fi, and every ~15 minutes while it is recording;
- as soon as it joins Wi-Fi with something waiting, and shortly after a recording stops;
- when it is plugged in to charge, and about every 15 minutes while it stays plugged in;
- when the person presses **立即同步**.

Audio goes in rounds of at most 200 MB. A round that hits the limit queues the next one 30 seconds later, so a phone with
a large backlog (for example a newly paired phone) hands over everything within minutes once it is on Wi-Fi.

### 3.2 Revoking a device (lost or replaced phone)

```bash
bash companion/link-service/install.sh admin devices list
bash companion/link-service/install.sh admin devices revoke <device name or id>
```

The device stops working everywhere within seconds. What it already synced stays in the person's archive.
Browsers that signed in to the web page also appear in `devices list` and can be revoked the same way.

If `devices list` warns that the **shared link key** is still valid, some phone still uses the pre-household key.
Give that phone its own device code, then revoke the shared key (`devices revoke 升级前的直连码`).

### 3.3 Removing a person or handing over their archive

```bash
bash companion/link-service/install.sh admin people export <person> --out <file>.zip   # plain zip: transcripts, notes, audio
bash companion/link-service/install.sh admin people remove <person>
```

`people remove` revokes all of the person's devices, deletes their archive (the key first, then the files), deletes their web sign-in details,
and takes them off the list. It first offers an export and asks you to type the person's name.
**The export is unencrypted.** Hand it over and delete your copy.

---

### 3.4 Adding a phone from the web page (no access to the PC)

For when the PC is out of reach but you're signed in to the web page (§4). It only adds a phone for **the person who is signed in**.
On the page, open the **Phones** tab.

1. **Confirm once more.** A phone is a lasting key to the whole archive, so the password plus authenticator or email
   code you signed in with isn't enough. Within 5 minutes before adding, confirm with one of:
   - the 8-digit code from one of your phones (网页访问 → 在网页上加通行密钥: the same code);
   - a written-down code (it gets used up);
   - a passkey (only at the address where it was added).
2. **Let the new phone ask (recommended).** The page shows a QR code that can only ask to join, valid 10 minutes.
   On the new phone: 设置 → 我的电脑 → 扫码添加电脑, scan it. Both the phone and the page then show a 6-digit number.
   **Approve only if they match.** Approving creates the phone's own device key and sends it to that phone encrypted;
   the phone then adds the computer by itself. Seeing or photographing this QR code doesn't let anyone in.
3. **Or show a connection QR code directly.** Quicker, but that code is a key: it's covered until you click to show it,
   covers itself when you switch windows, and works once within 10 minutes. Don't share your screen while it's shown.

Your other phones' sign-in list, and your email if set, get "加了手机". `devices list` on the PC shows the new phone like any other,
and `devices revoke` removes it. Request codes nobody used are cancelled after 10 minutes, or when you sign out or press Cancel.

## 4. Web access (when the phone isn't at hand)

The page is at **http://localhost:8770** on the archive PC, and from your other devices at **https://\<pc\>.\<tailnet\>.ts.net:8770** once Tailscale is set up (§4.5).
It reads and asks. The one thing it can change is adding a phone for the signed-in person (§3.4). Nothing on it changes settings, forgets or erases.

**Each person sets their own sign-in on their phone:** 设置 → 我的电脑 → 网页访问.
The owner of the PC can't set anyone's password and can't see it.

| Sign-in | Set on the phone | On the web page |
|---|---|---|
| Password + authenticator app | "设口令…", "设验证器 App…" (scan the QR) | name, password, then the 6-digit code |
| Password + email code | "设口令…", "设邮箱(收登录验证码)…" (needs the PC's sender account, §4.2) | name, password, "send a code", then the 8-digit code |
| Written-down code | "生成抄写码…" (10 codes, shown once). Making a new set cancels the old one. | name and one code. Each code works once. |
| Passkey | "在网页上加通行密钥" gives an 8-digit code; the passkey itself is added on the web page (§4.3) | "用通行密钥登录" and your fingerprint, face or PIN |

Then switch on **允许网页访问** on the phone. The name to type on the web page is shown at the bottom of that phone page.

After each wrong try, the next one waits 3 s, then 6, 12 … up to 120 s. One correct sign-in resets it.
Sessions end after 15 minutes idle or 8 hours. The phone shows recent sign-ins and can revoke a browser or sign out all browsers.

The owner's controls:

```bash
bash companion/link-service/install.sh admin people web <person>        # what is set (yes/no only, no secrets)
bash companion/link-service/install.sh admin people web <person> off    # switch the person's web access off
bash companion/link-service/install.sh admin people tz <person>         # the time zone the page uses for this person, and where it comes from
bash companion/link-service/install.sh admin people tz <person> Asia/Shanghai   # fix it (an IANA name; checked against the system's zone list)
bash companion/link-service/install.sh admin people tz <person> auto    # back to automatic
```

The page shows times and groups notes into days in one time zone per person. Unless the owner fixes one, it is the zone of the
phone that recorded the most over the last 30 days (counted back from that person's newest recording), so a person with two
phones set to different zones doesn't see the page jump between them each time the other phone uploads. A fixed zone is kept
in the person's archive on the PC. The setting changes only how the page shows and groups things: notes and daily digests are
still written per day in each recording's own zone, and the calendar's digest mark follows those days. When the page's zone
differs from the zone a digest's day was counted in, the day view says so above the digest.

### 4.1 Using the page

- **Ask:** answers cite numbered sources. Click a source to see what was said around that moment, and listen while the audio is still kept.
  "Around this moment" shows only the phone that recorded the cited line, and plays only that phone's audio; lines another phone of
  the same person recorded at the same time are counted, not listed.
- **Notes:** browse notes and daily digests by day.
- **Phones:** your phones, and adding another one (§3.4).
- **Sign-ins:** recent sign-ins, and the card for adding a passkey.

### 4.2 Sender account for email codes (owner, once)

Type it with `!` in a Claude Code session, or run it in your own terminal, so the password goes straight into the command:

```bash
bash companion/link-service/install.sh admin mail set     # asks host, port, encryption, login, sender, then the password (hidden)
bash companion/link-service/install.sh admin mail test <your address>
bash companion/link-service/install.sh admin mail show    # shows the setup, never the password
bash companion/link-service/install.sh admin mail clear
```

- Use port 587 with `starttls` or port 465 with `ssl`. Unencrypted is only allowed to a mail server on this PC.
- Gmail, Outlook and most providers need an **app password** here, not your normal password.
- The account is stored encrypted in `companion/data/mail.sealed`, readable only by you.
- Emails contain only the code, computer name, browser, source address and time. Never record content.

### 4.3 Adding a passkey

1. On the phone: 网页访问 → **在网页上加通行密钥**. Confirm with fingerprint or screen lock. Note the 8-digit code; it's valid for 10 minutes.
2. On the PC, open **http://localhost:8770** (passkeys don't work at `127.0.0.1`) and sign in another way.
3. Go to **登录记录 / Sign-ins → 通行密钥**, enter the code, and press **加通行密钥**.
4. The browser asks where to keep the passkey: this computer's browser profile, your phone (via QR or Bluetooth), or a USB security key.
5. Next time, choose **用通行密钥登录** on the sign-in page.

Notes:
- A passkey is tied to the address it was made on. One made on `localhost` won't work on the Tailscale address; add another one there (same steps, at the `.ts.net` address).
- The phone lists your passkeys (where each was added, when last used, whether it syncs to other devices) and can remove them.
- Passkeys need the phone's code to be added. Someone who steals your password and second factor still can't add a lasting way in.
- Passkeys saved in a shared OS account can be used by anyone who uses that account. Use your own account, or a security key.

### 4.4 Locked out of the web page

- **Lost the password?** Set a new one on the phone, or sign in with a written-down code.
- **Lost the phone?** Sign in with a written-down code or a passkey. Then revoke the lost phone (§3.2) and pair a new one (§3.1).
- **Waiting after mistakes?** The wait is at most 120 s and resets after one correct sign-in. A restart of the front door also clears it.

### 4.5 Reaching the page through Tailscale

The page itself only listens on this PC. `tailscale serve` gives it an HTTPS address in your tailnet, with a certificate Tailscale issues, and forwards to it.
It must be HTTPS: on a plain `http://` address other than `localhost`, browsers switch off what sign-in uses (the password stretching and passkeys).

Once, as the user that runs the services (that user must be Tailscale's operator: `sudo tailscale set --operator=$USER`, if `tailscale serve` says access is denied):

```bash
tailscale serve --bg --https=8770 http://127.0.0.1:8770     # --bg: stays across reboots
tailscale status --json | python3 -c "import json,sys; print(json.load(sys.stdin)['Self']['DNSName'].rstrip('.'))"   # your .ts.net name
```

Add that name with the port to `~/srv/aac-link/frontdoor.env`, then restart and check:

```bash
AAC_COMPANION_WEB_HOSTS=<pc>.<tailnet>.ts.net:8770      # in frontdoor.env; several names: comma-separated
bash companion/link-service/install.sh restart
bash companion/link-service/install.sh status            # shows the https address, or says serve isn't forwarding
```

- Use port 8770 (or another free port), not 443, if another service already uses this PC's main `.ts.net` address. A path such as `/aac` on that address would share one web origin with the other service, so its pages could act as you on this one.
- Every device in your tailnet can open the page; signing in is still needed. If others share your tailnet, limit port 8770 to your own devices in Tailscale's access rules.
- The device you browse from needs Tailscale running and signed in to the same tailnet.
- Passkeys are per address: add one again at the `.ts.net` address (§4.3).
- The sign-in log shows the Tailscale address of the device that signed in.
- To stop: `tailscale serve --https=8770 off`, and remove the name from `AAC_COMPANION_WEB_HOSTS`.

---

## 5. Archives, keys and backups

- Each person's archive is `companion/data/people/<person-id>/`, encrypted with the PC's master key `companion/data/archive.key`.
- **The key sits on the same disk.** It protects a copied archive folder, but not a stolen disk. Use full-disk encryption on this PC.
- **The owner can read every archive** on this PC. Each person is told this on their phone before they sync.
- **Backups:** back up `companion/data/` as a whole, while the services are stopped or from a filesystem snapshot.
  A backup is only as private as where you put it: it holds the key and the archives together.
- **Forgetting and erasing** start on the phone (隐私和数据). A forgotten span is deleted on the PC at the next sync.
  "Erase on the PC" deletes that person's whole archive, including what their other phones sent.
- **Speech node key:** `companion/data/speech-nodes.sealed` (sealed with the master key, 0600) and, on the node side,
  `~/srv/aac-speech/data/clients.json` hold the same key. Neither is ever printed. Back up the first with `companion/data/`;
  if it's lost, enrol the node again (§6a).

---

## 6. Model server

- Set the address in `~/srv/aac-link/frontdoor.env`: `AAC_COMPANION_MODEL_UPSTREAM=http://<host>:<port>` (an OpenAI-compatible server), then
  `bash companion/link-service/install.sh restart`.
- `status` shows which model address is in use.
- If the model is an outside service rather than your own machine, also set `AAC_COMPANION_MODEL_REMOTE=1`.
  The PC then writes notes and answers only for people who allow a remote model on their phone.
- **Reasoning models** (e.g. `ornith-35b` on vLLM: thinking in `message.reasoning`, the answer in `message.content`) can spend the whole
  token allowance on thinking and return an empty answer (`finish_reason` `length`). Note and digest requests therefore use
  `max_tokens` 8192 (`AAC_COMPANION_NOTES_MAX_TOKENS`) and send `"thinking_token_budget": 3000` (`AAC_COMPANION_NOTES_THINKING_BUDGET`;
  `0` or `off` = don't send it). If an answer still runs out, the PC asks that section once more with thinking switched off
  (`"chat_template_kwargs": {"enable_thinking": false}`). A server that answers `400`/`422` to these fields is asked again without them,
  and once that works the PC stops sending them until the front door restarts. A server that accepts the fields but ignores them
  (vLLM answers 200 to fields it doesn't know) is noticed too: an empty answer that ran out well past the budget means the budget is ignored
  (the first request then goes back to 4096 tokens), and thinking still present with thinking switched off means the switch is ignored
  (no more retries). Both are forgotten when the front door restarts. The wait per call grows with `max_tokens`
  (30 tokens a second plus 30 s, at least 300 s; about 5 minutes by default). Details: `protocol/records.md` §2a.
- **Questions the PC answers itself** (the web page, and `/v1/ask` from a phone) use the same pattern since 2026-12-13, with their own limits.
  Each question is put in a tier, "normal" or "hard", by a fixed rule (long question, several questions in one, words like 总结 / 比较 / why,
  more than one day asked about, a lot of material; `docs/conversation-design.md` §10.9). The web page gets twice what a phone's typed question gets:

  | | normal: `max_tokens` / thinking budget | hard | wait per call | whole question |
  |---|---|---|---|---|
  | web page | 32768 / 4000 | 65536 / 12000 | 300 s / 480 s | 600 s / 900 s |
  | phone asking `/v1/ask` | 16384 / 2000 | 32768 / 6000 | 180 s / 300 s | 300 s / 600 s |

  Change the web page's numbers with `AAC_COMPANION_ASK_MAX_TOKENS` and `AAC_COMPANION_ASK_THINKING_BUDGET` (normal) and
  `AAC_COMPANION_ASK_HARD_MAX_TOKENS` and `AAC_COMPANION_ASK_HARD_THINKING_BUDGET` (hard; a budget of `0` or `off` = don't send one);
  a phone asking `/v1/ask` always gets half. A larger budget makes the wait grow with it (the budget plus 1000 tokens at 30 a second, plus 30 s),
  but never past 900 s a call; with the budget `off` the table's wait is used, not one based on `max_tokens` (65536 would mean over
  half an hour, and questions queue in the LIVE lane, so one such call would hold up note writing and every other question).
  `max_tokens` is also cut so that the prompt (1 token per character plus 512),
  `max_tokens` and 1024 more fit in the model's context (`max_model_len` from `/v1/models`, read also when `AAC_COMPANION_NOTES_MODEL`
  is set, retried every 10 minutes if missing; else 131072). If the model server still answers 400 with "maximum context length is N"
  (or `max_model_len=…=N`), the front door remembers N until it restarts and asks once more, cut down to fit. An empty answer that ran out
  is asked once more with thinking off and the same `max_tokens`; if that is empty too, the question fails with "模型想得太久,没来得及回答".
  A server that refuses or ignores the budget gets no budget, and `max_tokens` is then cut to the budget plus 4096.
  Each call logs one "模型调用" line: path and tier (e.g. 网页提问·难), `max_tokens`, budget, finish reason, token counts, time — no content.
  `MODEL_TIMEOUT_S` (330 s, the limit for phones' own-model calls passed through the front door) must stay at least the phone's longest
  per-call limit plus 30 s.
- Phones' own-model setting can point at this PC: on the phone, 模型和服务 → 自己的模型 → "用「我的电脑」的码".
  Model calls then go phone → link → front door → model server, and the phone logs each call under 隐私和数据 → 发给模型的记录.
  When the phone gives up on a call (its time limit, switching to another model, a conversation restarting) it now sends a
  `REQ_CANCEL` message over the link (2026-12-14); the link service then drops the request and closes its connection to the front door,
  so the model server stops generating instead of finishing an answer nobody waits for. This needs the upgraded link service
  (`aac-link.service`); an old one ignores the message and keeps forwarding as before. The link log shows "手机不等了,停下".

---

## 6a. Speech service (local node)

The front door no longer transcribes by itself. It hands each phone's audio to the speech service on this PC and returns the text.
The front door **never** sends placeholder text: with no usable engine, a phone gets `503` and keeps the audio for later.

Install the node once (see `speech/README.md`; no `sudo`):

```bash
bash speech/install.sh install --user --local --model-src <folder with model.int8.onnx and tokens.txt>
systemctl --user daemon-reload && systemctl --user enable --now aac-speech
```

Connect it to the front door:

```bash
~/srv/aac-speech/bin/aac-speech enrol --local      # prints only the path of data/local-enrol.code (valid 15 minutes)
aac speech nodes add-local                         # within those 15 minutes; reads that file, checks the node, then deletes it
aac speech status                                  # the front door's view: node, engines, counts
```

- `add-local` needs no front-door restart: the front door picks the node up within a few seconds.
- `add-local` prints each engine with "不落盘:测过" or "没测过". The front door only uses engines whose disk-clean check passed.
  That check is `~/srv/aac-speech/bin/aac-speech selftest --canary` (install runs it), and the node reads its result **only when it starts**:
  after running it by hand, `systemctl --user restart aac-speech`.
- After changing the front door code, `install.sh install` also copies the small shared package `aac_speech_proto` next to it.
- `aac speech bench` measures the engine's speed on the public sample (not while the node is paused on battery).
- `aac speech nodes list`, `aac speech nodes set <name> --enabled off`, `aac speech nodes remove <name>`. Removing only forgets the node on this PC.
- **Turn transcription off:** add `AAC_COMPANION_SPEECH=0` to `~/srv/aac-link/frontdoor.env` and restart. Every transcription request then
  gets `503 speech_off`. Never put `AAC_COMPANION_SPEECH_TEST=1` there: it lets the node's test engine answer (with empty text).
- The old settings `AAC_COMPANION_ENGINE` / `AAC_COMPANION_MODEL` no longer do anything; the front door warns once at start.
- On first start after upgrading, the front door removes old placeholder text (`[stub transcription …]`) from the archives once;
  `aac usage` and `aac speech status` show how many sentences were cleared.

What the `reason` in a `503` (front door log: `/v1/transcribe … → 503 <reason>`) means:

| `reason` | Meaning | Fix |
|---|---|---|
| `speech_off` | `AAC_COMPANION_SPEECH=0` | Remove it and restart, if you want transcription. |
| `no_nodes` | No node connected yet | `enrol --local`, then `aac speech nodes add-local`. |
| `node_unreachable` | The node isn't running or doesn't answer | `systemctl --user status aac-speech`; start it. The front door uses it again within a second of it coming back. |
| `node_rejected` | The node doesn't know this PC's key (it was enrolled again, or the code expired before `add-local`) | `enrol --local` and `add-local` again. |
| `no_engine` | The node runs, but no engine passed the self-test and the disk-clean check; or the node just said the engine is unavailable (for example its worker was restarting) | `selftest --canary`, then restart the node. After a worker restart nothing is needed: the front door tries that engine again within 5–30 s. |
| `engine_error` / `timeout` / `node_error` | The engine failed this time, the node took the audio but did not finish within 120 s, or the node answered something unexpected | `journalctl --user -u aac-speech -n 50`; phones try again later on their own. |

A busy node is not a 503: when the node keeps answering busy, or a request waits 120 s in the front door for a free node slot, the phone gets `429 busy` with `Retry-After` and tries again later. `aac speech status` counts these under "429".

## 6b. Archive re-pass (the PC re-transcribes recorded speech)

The front door can take each recording's audio from the archive and send the parts where the phone heard speech to the local node
again, with a stronger engine (on this PC: FireRedASR2-AED int8). The result is stored next to the phone's text (`qwenText`,
`qwenEngine = pc/<engine>`). The phone's own first pass (`text`) is never changed. It is **off** until someone picks an engine,
on the web page or here. Design: `docs/speech-service-design.md` §23.

Settings live in `data/speech/policy.json` (0600, numbers and engine names only). Change them with the command, not by hand.
The front door reads the file again within a minute, and no restart is needed:

```bash
aac speech engines                                        # engines in the catalog, as each node sees them (speed, usable or not)
aac speech policy set repass.engine=fireredasr2-aed-int8 repass.enabled=true
aac speech policy set repass.hoursPerDay=10               # node hours per day for archive work (0.5–24), on mains only
aac speech policy set repass.padMs=2000                   # extra audio before/after each sentence (0–3000), stops halfway to the next sentence
aac speech policy set repass.members=<member id> repass.days=1   # try it on one person and the last day first
aac speech policy show
aac speech admins add <member>                            # who may change these on the web page (after re-confirming)
```

Watching and steering it:

```bash
aac speech repass status            # state, today's budget, per person: captures done/pending/failed, days, changed/kept/suspicious
aac speech repass estimate          # hours of speech per day the current settings would send (reads only timestamps)
aac speech repass pause             # stops after the capture in hand; `resume` continues (and clears a "suspicious_rate" stop)
aac speech repass retry             # failed captures (6 failures) back to the queue
aac speech repass redo --engine <id> [--days N]     # do finished captures again (e.g. after changing padMs)
aac speech repass revert --engine <id> --yes        # take back everything that engine wrote (the previous version comes back)
aac speech repass align --sample 20                 # checks that phone sentence times line up with the audio (offset in ms)
```

- `retry`, `redo`, `revert` and `align` are carried out by the front door itself. They need its key to the archives. The command waits up to
  30 s for the result. If the front door is not running, the command is done when it next starts.
- Order: today and yesterday first, then older days, newest first. At most 5 older days are opened per day (`repass.bulkDaysPerDay`),
  so at most that many days of notes get rewritten per day.
- State words in `status`: `off` (no engine or disabled), `paused`, `budget` (today's hours used up; continues after 4 am),
  `engine_unavailable` (the chosen engine isn't usable on any node — the front door does **not** fall back to another engine),
  `paused_battery` (the node is on battery and its bulk lane is paused), `suspicious_rate` (more than 5 % of the last 1000 results looked
  wrong; check with `status`, then `resume`), `idle` (nothing to do), `running`.
- Results that look wrong (far too many characters per second, one phrase repeated, much shorter than the phone's, or collapsed to a few
  letters) are not written; the phone's text stays. They count as "suspicious".
- Forgetting a time span or erasing a person's archive stops their work in progress at once (and cancels the job on the node).
- The front door decodes audio in memory only; `LimitCORE=0` in `aac-frontdoor.service` keeps a crash from leaving a core dump.
  PyAV (`av`) must be in the front door's venv (it comes with `aiortc`; `requirements.txt` now pins it too).

---

## 7. Troubleshooting

| Symptom | Check | Fix |
|---|---|---|
| Phone says it can't reach the computer | `install.sh status`: are both services `active`? `logs 50`: did the link service say it is waiting at the meeting point? | `install.sh restart`. If the meeting point is down, `meeting-point/install.sh status` on its machine. |
| Phone reaches the PC but is refused | `admin devices list`: is the device revoked, or listed at all? | Pair it again with a new device code (§3.1). |
| Sync never starts | On the phone, 我的电脑 shows what is waiting and why (e.g. "音频等 Wi-Fi"). Has the person accepted the latest consent, and the "shared family computer" notice? | Join Wi-Fi, or allow text on mobile data. Open the app and accept consent and the notice. |
| A new phone's audio arrives slowly | `logs 50 frontdoor` shows "一段音频收齐" lines per piece | Keep it on Wi-Fi; rounds follow each other every ~30 s. Pressing 立即同步 starts a round at once. |
| No notes on the PC | `logs 100 frontdoor` for the note writer; `status` for the model address | Fix `AAC_COMPANION_MODEL_UPSTREAM`; check `AAC_COMPANION_NOTES` isn't 0; check the person allows a remote model if the model is remote. |
| Notes fail with "答复用完了 token" | `logs 100 frontdoor`: the "模型调用" lines show the finish reason and token counts of each call | The model keeps running out of tokens even with thinking off. Raise `AAC_COMPANION_NOTES_MAX_TOKENS`, or lower `AAC_COMPANION_NOTES_THINKING_BUDGET`, and restart. "关不了思考" means the server refused or ignored the thinking switch; "模型服务不理" lines say which field was ignored. |
| Web page says "unknown host" (421) | Which address did you open? | Use `http://localhost:8770` or `http://127.0.0.1:8770`. Other names, with their port, must be listed in `AAC_COMPANION_WEB_HOSTS` (§4.5). |
| Tailscale address doesn't load | `tailscale serve status`; is Tailscale on and signed in on the device you browse from? | Run the `tailscale serve` line in §4.5. Use `https://`, not `http://`. |
| Sign-in fails only on the Tailscale address | Is the front door the current version? | Upgrade (§8): older versions treated forwarded requests as plain HTTP and refused them. |
| Web page doesn't load | `status` shows the web address, or "off" | Set `AAC_COMPANION_WEB_PORT` (default 8770) and restart. |
| Email codes not offered | `admin mail show`; on the phone, is an email address set and confirmed? | `admin mail set`, then `admin mail test <address>`. |
| Email not arriving | `admin mail test <address>` prints the reason: connect, auth, refused or tls | Check host and port; use an app password; check the spam folder. |
| "用通行密钥登录" is missing | Are you at `127.0.0.1`? | Open `http://localhost:8770`. |
| Passkey not accepted | On the phone, is it still listed under 通行密钥, and was it added on this same address? | Add a new one (§4.3). |
| "Around this moment" says the audio can't be played | `logs 100 frontdoor` for a "听录音失败" line: status, reason class and the first 8 characters of the recording's id | 404 `FileNotFoundError`/`NoAudio`: the PC has no audio file for it (not uploaded yet, or deleted). 410 `InvalidTag`: the file is there but can't be decrypted (damaged, or restored from a backup with another key). No line at all: the session had ended (signed-out requests are not logged); the page goes back to sign-in. |
| The web page shows the wrong time zone | `admin people tz <person>` says which zone and where it comes from | `admin people tz <person> <zone>` to fix it; `auto` to go back. |
| Phones' PC transcription does nothing; front door log shows `/v1/transcribe … → 503` | `aac speech status` | See the `reason` table in §6a. |
| Services don't come back after a reboot | `status`: is "不登录也启动" yes? | `loginctl enable-linger "$USER"`. |

---

## 8. Upgrading safely

1. Pull or commit the new code in the repository.
2. `bash companion/link-service/install.sh install`. This restarts both services; phones are cut off for a few seconds.
3. `bash companion/link-service/install.sh status`, then `logs 30 frontdoor`, and check there are no tracebacks.
4. Update the phone app separately. An app update keeps the phone's recordings, transcripts, notes and settings; only uninstalling would lose them.
