# Exam Translator Demo v0.24 (English -> Hindi / Tagalog / Japanese / Arabic / Urdu / Malayalam)

## v0.24 — from sessions #175 (Samsung, Malayalam) and #176 (Xiaomi, Tagalog)

**#175 Samsung S938B, Malayalam, 8 min, 168 sentences:** the voice kept up the whole time — end -> voice avg 1.9 s,
p90 3.2 s, max 5.3 s, queue never above 4 (v0.23 working). Problems found:
- **Desktop volume too high from 11:49:22**: 84 of 168 sentences clipped (1–29 %). The phone warned correctly. Lower the
  desktop volume 2–3 steps (aim at -15 dB).
- **MyMemory answers not in Malayalam**: "Boy." -> "The name of the female child voice", "Sides." -> "SIDES", and a stray
  "&". Fixed: for Hindi / Malayalam / Arabic / Urdu / Japanese an answer without one letter of that script is refused
  (not cached, not spoken; the phone logs it and is not marked "online translation down"); '&' is removed.
- **168 sentences used ~4,500 of MyMemory's ~5,000 free characters per day — in 8 minutes.** Set
  `GOOGLE_TRANSLATE_API_KEY` before any real exam.
- **Background model downloads on mobile data**: v0.23 queued the other languages as Wi-Fi-only downloads; on mobile
  data they waited, and when the admin then chose Tagalog, its download attached to that waiting entry (PENDING 0 MB for
  270 s). Fixed: nothing is queued for the other languages until the phone is on Wi-Fi (checked at every status poll);
  the exam language always downloads on any network.

**#176 Xiaomi M2003J15SC, Tagalog, "USB PnP Sound Device" card:** input -66 dB average, the loudest block -51 dB (the
Samsung's card: -12 to -20 dB). Speech still came through at times (26 sentences, end -> voice avg 2.3 s), but:
- the app's own speech detector had a fixed -50 dB line, so it saw NO speech at all: gain stayed 1.0× and real short
  phrases were dropped as "no real signal" ("interior lights", "overtaking", "parking", "trucks", "accelerate",
  "opposite direction"…). Fixed: the line is -62 dB; with a normal input nothing changes (floor + 12 dB decides). Test
  on audio at #176's levels: speech detected 0 % -> 91 %, gain 1.0× -> 8×; normal input and an unplugged card
  unchanged, no noise taken for speech (`tools/devsim/AgTest.kt`).
- the "BAHUT DHEEMI" warning was logged ~300 times (once a second, because the dB value in it changed). Now logged
  only when the kind of warning changes.
- **The real cause is still the signal: ~45 dB too weak.** Swap test: put this card + cable on the Samsung. Check the
  cable is in the PINK port, is a 3-ring (TRS) plug, and the laptop's output is Headphones. A different card is the
  quickest fix.


## v0.23 — the translated voice no longer falls behind (session #169)

Session #169 (Samsung S938B, Android 17, Arabic, app 0.21) showed the v0.21 fixes working: START did not wait for the
Arabic model (online fallback from the first second), the watchdog logged the download (`#886 RUNNING 0.5/33.3 MB` …
`28.6/33.3`), asked again at 60 s and 120 s, and at 156 s the phone switched to its own model by itself. Input was
perfect (-20 dB on the USB card, no clipping, recognizer wait 0.3 s, translation 1 s).

**The problem it showed:** the teacher in the video spoke almost without stopping, Arabic speech is longer than the
English, and the voice queue only grew — up to 15 pieces waiting. Time from the end of an English sentence to its
translated voice: 1 s at the start, **30–40 s after two minutes** (avg 19 s, max 39 s). v0.21 made the voice at most
25 % faster, which was not enough.

Fixed (VoiceBacklog in Resilience.kt, tested):
- the backlog is measured in **seconds of speech still to come**, with the voice's real speed learned while it talks
  (this Arabic voice: ~10 characters/s);
- the voice speeds up with the backlog: 1.0× up to 3 s, 1.15×, 1.3×, at most 1.5×;
- above `TTS_MAX_LAG_SEC` (server, default 15 s, 0 = never) the waiting sentences are skipped and the newest is spoken
  — a translation 40 s late is useless in a timed exam; skipped lines stay in the transcript and the admin panel;
- a sentence identical to one still waiting is not queued again ("Isn't he playing cricket." ×3, "Want." ×2).
- Replaying session #169's real timeline through it: end -> voice **avg 25 s / max 57 s -> avg 5 s / max 13 s**.

Also from #169:
- **Run-on sentences** (10–16 s, 50+ words, the speaker never paused 280 ms): the pause that ends a sentence now gets
  shorter the longer the sentence already is (280 ms, then 160 ms after 6 s, 100 ms after 10 s) — the voice starts
  sooner and the phone model translates shorter, better pieces.
- **MyMemory dictionary lists**: for one word ("Want.") it answered five synonyms "احتياج، ضيق، نقص، حاجة، عوز" and the
  candidate heard all five. A one-word input whose answer is a list now keeps the first item.
- Note: 34 sentences in 3 minutes used ~3,000 of MyMemory's ~5,000 free characters per day. Set
  `GOOGLE_TRANSLATE_API_KEY` before real exams.

New server setting: `TTS_MAX_LAG_SEC=15` (optional).


## v0.22 — full review of v0.21 + fixes

Found in the review and fixed:
- **Admin login (security).** The admin panel had NO login: anyone who opened `api.vtaai.in/admin` saw candidate names
  and mobile numbers and could Start / Stop / Delete. Set `ADMIN_PASSWORD` (and optionally `ADMIN_USER`, default
  `admin`) in `/etc/exam-api.env`: the browser asks for user + password. 10 wrong logins in 10 min -> that address is
  blocked for 10 min. Phones need no login. Without a password the server prints a warning at start.
- **A running session could be stopped by Android.** MainActivity was re-created on a configuration change (dark mode
  switching on at sunset, font size, a keyboard), and its onDestroy() stopped the exam session. It now handles those
  changes itself (`configChanges` in the manifest).
- **Phone going OFFLINE in the background** (session #168, Xiaomi): the app asks once to switch battery optimisation
  off for itself (one system dialog — tap Allow). The phone report in the debug log says "BATTERY OPTIMISATION ON"
  when it is still on. MIUI: also Settings > Apps > Exam Translator > Autostart ON, Battery saver "No restrictions".
- **Model download retry** now makes a fresh request (asking the same stuck client again could only join its stuck
  task). **Background download of all models**: Wi-Fi only (~30 MB each must not use mobile data), skipped below
  400 MB free, and a language that never answers no longer blocks the others (3 min each).
- **Admin panel:** header "translating" no longer counts offline phones; the Sessions list and the session viewer also
  stop the timer at the phone's last contact; the viewer says "Phone OFFLINE since …" instead of "Running"; long input
  badges wrap.
- The phone's input-warning decision moved into `Resilience.kt` (InputWarning) so it is tested with the rest.

Tests run for v0.22 (see `tools/`):
- `tools/devsim/DevSim2.kt` — 100 simulated phones × 10-minute exam, every fault mixed (mic busy / held, model
  stuck / callback lost, no card / wrong route, weak / unplugged / clipping input, network loss, app killed), through
  the app's real decision code. Seed 22: translating 52 -> 71 of 100 (the rest are, on purpose, phones without the USB
  card, a cable unplugged, a mic held all session or server down); sentences from the room / the phone's own voice
  923 -> 15; right input warning 45 -> 92 of 100 (the other 8: mic held all session, they show "input closed");
  admin timer wrong by > 1 h at the end of the day 100 -> 0.
- `tools/server-e2e.sh` — 30 backend checks against a throw-away server: fallback translation, require_usb /
  echo_guard, model + weak-input reporting, offline session closed at its last contact (1 h 9 min, not 7 h), late lines
  accepted, admin login, brute-force block, phones without login.
- Admin panel rendered in headless Chrome with login: offline badge, stopped timers, models line, VERY LOW badge, no JS
  errors. All Kotlin files compiled against stubs of the Android / ML Kit / Vosk APIs (the v0.21 GitHub build also
  compiled with the real SDK). **Not yet run on real phones** — check one session per phone model before an exam.

New in `/etc/exam-api.env` (all optional): `ADMIN_PASSWORD`, `ADMIN_USER`, `OFFLINE_END_MIN=60`, `TRANSLATE_FALLBACK=1`,
`REQUIRE_USB=1`, `ECHO_GUARD=auto` (see `backend/deploy/exam-api.env.example`).


## v0.21 — a session no longer gets stuck on the microphone or on a model download (sessions #164, #166)

**Session #164 (OPPO CPH2059, Android 11, Malayalam):** `ERR no audio input could be opened` at START. v0.20 tried
3 sources once, gave up, and waited for "INPUT TEST + admin Stop/Start" for ever (screenshot: "waiting for phone 0m 45s").
It only worked after the app was killed and opened again. Causes it can have: another app / the voice assistant /
a call holding the mic for a moment, the app not on the screen when START arrived (Android 11+ blocks the mic then
unless a microphone foreground service already runs — v0.20 started that service AFTER opening the mic), a ROM that
refuses the 3 s buffer or the forced USB route.
- The session **starts anyway** and the capture thread keeps re-opening the input (0.7 s → 3 s back-off): every source
  (saved, VOICE_RECOGNITION, MIC, DEFAULT, UNPROCESSED, CAMCORDER, VOICE_COMMUNICATION), then a small buffer without the
  forced USB route. The phone shows "Mic/audio input khul nahi raha — app khud try kar raha hai", the admin row shows
  "⚠ Audio input closed", and translation begins the moment the mic opens. No Stop/Start, no app restart.
- The **microphone foreground service runs from app start** (standby, notification "Exam Translator — ready"), so a
  START that arrives with the screen off can still open the mic.
- Before opening the mic the app waits for the previous session's capture to let go of it.
- The log now says WHY: every failed attempt (`VOICE_RECOGNITION/96000/usb: not initialised; …`), whether the app was on
  the screen, whether another recording / a call was active, mic muted.
- A speech recognizer that cannot start (low memory) is tried again every 10 s (was: never again for that session).

**Session #166 (Samsung SM-A075F, Android 16, Arabic) — and #78 (same model, Urdu):** ML Kit's Arabic model
"downloading" for 951 s; Hindi and Tagalog on that phone never finished either, while the OPPO on the same Wi-Fi had
its models. The ML Kit task never reported success or failure, and v0.20 waited for it for ever.
- **Online fallback:** while the phone's model is not ready (downloading, failed, stuck), the server translates the
  sentences online. START is never blocked by a download any more. When the model arrives the phone switches to it by
  itself (log: `phone model ready — sentences are translated on the phone from now on`). Admin row: "🌐 Online
  fallback (phone model downloading)". Lines translated this way have engine `fallback:<provider>`.
- **Watchdog:** every 10 s the app asks ML Kit whether the model is in fact on the phone and translates a test word —
  if yes it is used, even if the download callback never came. Every 60 s (max 6×) the download is requested again.
  Each check logs the state of Android's Download Manager for this app (`#41 PAUSED (waiting for network) 0.0/31.4 MB`,
  "Download Manager app DISABLED", "DATA SAVER is ON") — the next stuck phone will tell us exactly why.
- **All models are downloaded in the background at app start**, one after another, so a candidate of another language
  never waits for a download at START.
- **Admin panel, device row:** `Models: ar ⏳ · hi ✓ · ja – · tl ✓ · ur ✗` (✓ ready, ⏳ downloading, ✗ failed, – not on
  the phone). Check this before an exam: a ⏳ on the exam language means the phone will translate online.

**"The phone also hears other sounds" (session #164):** the OPPO had NO USB card (`dev=CPH2059(NOT USB)` in every
LEVEL line), so it listened through its own microphone, with auto-gain up to 7.8×. That mic hears the whole room:
- people talking next to the phone — lines 2, 5, 9: "this device that they have is listening to you", "it's taking in
  both from you and from me", "the sound card of this said device";
- **its own translated voice** from its speaker — 6 of 14 lines began 0.1–0.4 s after the Malayalam voice started
  ("Minnesota never give up in america" is the voice saying "മിനസോട്ട…" heard back): a feedback loop.
Fix (ListenGate in Resilience.kt):
- **REQUIRE_USB=1 (server, default):** when the capture is not on the USB card for 3 s, nothing is recognised. Phone:
  "⛔ TRANSLATION ROKA HAI — USB sound card par nahi…", admin row: "⛔ PAUSED — not on USB card". It resumes by itself
  when the card is plugged in. The admin audio recording keeps the real sound. `REQUIRE_USB=0` for demos without a card.
- **Echo guard, ECHO_GUARD=auto (default):** when the input can hear the phone's speaker (not on the USB card), the
  recognizer gets silence while the voice speaks and 0.4 s after. `always` also does it on the USB card (cheap cards
  leak their output into mic-in — try it if a session on the card still shows its own words coming back); `off`.
  The LEVEL lines show `muted=<ms>`.

**Offline phone, timer running for hours (session #168, Xiaomi M2003J15SC):** the phone stopped contacting the server
at ~15:43 (app closed / Wi-Fi off) and nobody pressed Stop, so the session stayed ACTIVE and the admin timer counted
from its start: "7h 9m". Now:
- the device row shows "● Phone offline", the timer **stops at the phone's last contact** ("1h 08m 59s (stopped)") and
  the badge says "⚠ Phone OFFLINE for 6h 9m — last contact 17 Dec 15:43. Press Stop if the exam is over";
- the server **closes the session by itself** after `OFFLINE_END_MIN` minutes without contact (default 60, `0` = never),
  with `ended_at` = the last contact and end reason `PHONE_OFFLINE`, so the duration is the real one. Keep it longer
  than an exam: a phone without network keeps translating and uploads its lines later (still accepted after the close).

**"30+ sec no desktop sound" while the phone hears "Question twenty one" (session #168):** the input was -65 dB, under
the -55 dB silence line, but the speech recognizer still found words — the desktop audio arrived, far too low (laptop
volume low / output not on the headphone jack / cable in the wrong port). The phone now says "⚠ Desktop ki awaaz BAHUT
DHEEMI hai (input -65 dB) — volume 70–100% karo", admin: "🔉 Desktop audio VERY LOW". Good level: -30 to -10 dB.

Server: `TRANSLATE_FALLBACK=1` (default) allows the fallback; `0` switches it off. **The fallback uses the online
provider — with the free MyMemory service (no key) the daily limit is ~5,000 characters (~50,000 with
MYMEMORY_EMAIL): set `GOOGLE_TRANSLATE_API_KEY` (or Azure) for real exams.** Malayalam always uses it.

Deploy: `backend/server.js`, `backend/public/admin.html` (no database change) and APK 0.21. Old app + new server and
new app + old server both keep working (an old server offers no fallback: the phone waits for the model as before).

Tested here: the decision code (`Resilience.kt`: StartGate, TranslateRoute, MicPlan, Backoff, ModelWatchdog) runs in
`tools/devsim` against 100 simulated phones with mic / model / server faults — v0.20 logic: ~50/100 translating within
10 min, v0.21: 86–94/100 over 4 random sets; the rest are faults no app can fix (another app holds the mic the whole
session, or server down AND model stuck — both shown as a warning). All edited Kotlin files compiled against stubs of
the Android / ML Kit / Vosk APIs; server routes run (fallback accepted only with `fallback:true`, models + fallback in
`/api/admin/devices`); admin JS syntax-checked. **Not built or run on a real phone** (no Android SDK here) — build with
the GitHub workflow and check one session on the OPPO and the Samsung before an exam.


## v0.20 — the translated voice can be played in the admin panel, next to the English

Until now the admin panel had only the recorded English (what the phone heard). Now every session also has the
**translated voice** — what the candidate heard — and the two can be compared.

**Admin panel → Sessions → View → "🎧 Audio — English heard + Hindi voice":**
- every 5-minute part has two players: **English — heard** and **<language> — spoken**. Both cover the same
  minutes, so the same position in both players is the same moment of the exam.
- English and the translation are **separate files and never play together**: starting one player stops the other.
  Play the English first, then the translation.
- in the sentence list every line has **▶ English** (plays that sentence from the English recording, T1→T2),
  **▶ Hindi** (plays its translated voice from T3) and **▶▶** (English, then the translation).
- Sessions list: "+ 🔊 N transl." in the Audio column.

**How it is made (the phone):** the voice is played by Google's TTS engine — another app — and Android does not let
this app record another app's sound (only with a screen-capture permission the user has to confirm every time).
So, during the session, the app writes down every piece the voice spoke: the text, the speech rate and the exact
moment it started and ended (a piece cut by STOP keeps only the part that was heard). **After the session**, the
same voice on the same phone speaks those pieces again into a file (same voice, same speed) and puts each one at
the moment it was heard, with silence between them. It is cut at the same moments as the English parts and
uploaded like them. This is **not done while a session runs** (it would delay the live voice); if the admin starts
a new session meanwhile, the work stops at once and is done again later. A session of one hour takes about
1–2 minutes on a normal phone. Until then the panel shows "⏳ Being made on the phone".

Limits: it is the same voice speaking the same text at the same speed, put at the measured start times (T3, the
voice's onStart) — not a microphone recording of the phone's output, so the volume setting, the USB card and
anything else in the room are not in it. With an online-only voice ("(network)" in the session header) the phone
needs internet for this too. Sessions made with app 0.19 or older have no translated voice.

Deploy: `backend/server.js`, `backend/public/admin.html`, `backend/db/schema.sql` (the new table
`session_audio_tr` is created by itself on start) and APK 0.20. An old app with the new server: no translated
voice, everything else as before. The new app with an old server: the translated parts are refused (404) and
dropped on the phone, nothing else changes.

Tested here: server upload / play / Range / download / delete with generated audio, the admin panel in Chromium
(players, ⇄ Together sync, per-sentence ▶ buttons, "being made" state), the new Kotlin file compiled against
stubs of the Android classes it uses and its WAV reader / resampler run on test files. **Not built or run on a
phone** (no Android SDK here) — check one session on a phone before an exam.

## v0.19 — a log that explains a phone that does not work (session #78)

Session #78 (Samsung SM-A075F, Urdu) ran 2 min 40 s and left an EMPTY debug log, "App: ?", 0 sentences, while the
same APK worked on another phone (session #80, SM-S938B, Hindi). The log only began when translation began — and
that phone never got that far (first use of a language downloads its ~30 MB model; microphone permission; speech
model unpack). Nothing said which one. Now:

- **The log starts when the phone SEES the session**, not when translation starts. First lines: `PHONE` (Android,
  free RAM / storage, Google Play services, network), then the **set-up history from before START** (app opened,
  speech model unpack time, language model download time or error, voice engine / missing voice, mic permission).
- **`WAIT` lines**: while a started session is not translating, the log says what it waits for and shows every
  requirement in one line (`[speech model: … | ur translation: … | mic permission: … | voice: … | USB card … |
  network: … | storage …]`) — when the reason changes and every 30 s. If the admin stops first:
  `session #N was STOPPED before translation started — after 160s it was still waiting for: …`.
- **Admin panel, device row**: instead of "● Translating" a waiting phone shows "● Started — waiting for phone"
  and the reason (`⏳ NOT translating: the translation model … was still DOWNLOADING`). Offline phone: "⚠ Phone is
  OFFLINE — it cannot see START".
- **Admin panel, session view + debug-log header: "WHY NO SENTENCES?"** — did the phone ever see the session (and
  when), which app, what it was waiting for. A phone that was offline can upload nothing, so this part comes from
  the server.
- **Crashes** are written to the log (or into the next session's log). App left the screen / closed, server not
  reachable, permission allowed / denied are logged too.
- "App / Speech model / Voice" in the header are filled from the log upload, not only from saved sentences.

Deploy: the server must be updated too (`backend/server.js`, `backend/public/admin.html`; the two new columns
`seen_at`, `wait_reason` are added to the database by itself on start). An old app with the new server, and the
new app with an old server, both keep working — only the new information is missing.

Before an exam on a NEW phone: open the app on Wi-Fi, allow the microphone, assign a candidate of the exam
language and wait for "Ready — waiting for admin START" (that downloads the language model). Check the voice:
Settings > Text-to-speech > Google > Install voice data.

## v0.18 — fixes from session #64 (English -> Hindi, app 0.17)

Session #64 confirmed v0.17 on the phone: 103 lines, translation heard on average 3.4 s after the piece started
(session #63: 7.1 s, up to 19 s), option letters kept as labels, and the input re-opened by itself when the USB
card was plugged in 9 s after START. What was still wrong, and what changed:

- **A letter spoken alone, its option without the letter** ("D." … "Reducing risk and anticipating hazards.", also
  "Answer D." / "C." / "Answer."): the letter waited 2.5 s for its option, but an option of 2.7 s arrives later.
  The letter now waits as long as somebody is speaking (limit 9 s; 2.5 s only in silence).
- **Letter glued to the text** ("a driving street", "he only barking", "…manage risk by a"): the pause after the
  letter was 0.12–0.15 s, shorter than the cut. `OptionLabels.split` finds it from the word times — a spoken letter
  is 0.36–0.39 s long with a gap next to it, an article "a"/"the" 0.03–0.15 s with no gap (all cases of the
  recording separate cleanly) — and splits the piece: "A: Driving …", "A: Only …", question + "A: Speeding up."
- **"A" heard as a weak "be"** ("B: Shortcuts." then "B: Time."): a "be" with low confidence where an A is due
  (first letter after a question) is A. A clear "be" is left as B — a wrong letter would be worse than a double B.
- **"Answer" + "the"** ("the" = D was dropped as noise): after "Answer" the next short word is a letter.
- Voice: the queue of short pieces is spoken a little faster sooner (6 % / 12 % / 18 % / 25 %).
- Replay of the session #64 recording through the new pipeline: every "letter alone" line is gone
  ("D: Reducing risk and anticipating hazards.", "Answer D: …").

Not fixable in the app — the speech model hears these wrong: "Woot signs" (road signs), "Lean change" (lane),
"Hans signal" (hand), "Meters only" (mirrors), "Dr" (drive), "Foster" (faster), "Patients" (patience).
- `backend/deploy/glossary-driving-test.sh` (optional) adds 18 such corrections to Admin -> Glossary. Read the list
  first: the right-hand side is what the audio most probably said.
- Better: build the APK with `vosk-model-en-us-0.22-lgraph` (Actions -> Run workflow). The SM-S938B is fast enough.
- 23:06:51–57 two lines of other speech at a lower level (−17 dB: "As a copywriter…", "Congrats my view") came in
  between option D and "Answer" — another sound on the desktop or a voice near it, not the exam audio.
- 6 lines had 0.5–0.8 % clipping: desktop volume one step lower.

### From session #65 (English -> Malayalam, app 0.17, translated online by MyMemory)
- **Option A was lost**: "A" … "any time" (confidence 0.52) was dropped as "short + unsure", so only "A." was spoken.
  Right after a letter a short piece is expected: it is now dropped only below 0.30.
- **Slow**: translation 1.0 s on average, up to 2.6 s (on-phone ML Kit: 0.03 s), and one sentence waited for the one
  before it. Two translations now run at the same time (order is still kept). The real fix is the service:
  **MyMemory is a free demo service** (about 5,000 characters a day — one exam hour is ~50,000 — and it answers from
  other people's stored translations: "Refund." came back as "റീഫണ്ട് %"). For Malayalam in an exam set
  `GOOGLE_TRANSLATE_API_KEY` (or Azure) in `/etc/exam-api.env`.
- Stray symbols (% # * …) that are not in the English are removed from a MyMemory answer.
- **Bug**: with an online-only language the phone set the language up again on every 5 s poll while idle — a test
  sentence to the translation service and a silent "1 2 3" from the voice, for hours (`languageSetUp`).
- "Answer" … "the" … "Mandatory" -> "Answer: Mandatory" is the "the = D after Answer" case fixed above.
- The Malayalam voice is slower than the English source (voice start up to 3 s behind, 4–5 pieces waiting); the
  faster-when-behind steps above apply to it.

### From session #66 (English -> Arabic, app 0.17, on-phone ML Kit)
- **Voice up to 4 s behind** (voice start avg 1.8 s; translation itself 0.02 s): every option was two utterances,
  "A." and the text, and the letter alone took 0.6–0.75 s. A short label is now spoken in ONE utterance with its
  option (`TtsChunker`), and the voice speeds up sooner when it is behind (10 % / 18 % / 25 %).
- "Answer" + "see it" + "eighty seven meters" -> "Answer: See it.": after "Answer" the first word is the letter, glued
  or not -> "Answer C: Eighty seven meters."
- "A: Always follow rules be." + "Perfect.": the B was glued to the end of option A -> "A: Always follow rules." +
  "B: Perfect." (the glued-letter split above; checked on the recording).
- "A" + "seem" (0.29, dropped) -> "A." alone: the option right after a letter is kept down to 0.20.
- **Wrong translations** are of two kinds, and neither is changed by this version:
  1. the speech model heard another word: "Via leads to", "Dez domination and failure", "Better breaks" (brakes),
     "Lula", "Me make mistakes" (may), "high v drivers" -> Glossary or the bigger speech model;
  2. ML Kit translated a correct short phrase wrongly, because a phrase of two words has no context:
     "Drive slowly" -> "دفع ببطء" (push slowly), "Crash risk" -> "خطر التعطل" (breakdown risk),
     "Eighty seven meters" -> "ثمانون سبعة أمتار", Hindi "Checking speed" -> "जाँच की गति". The on-phone model cannot do
     better. For correct translations in every language use the online service: `GOOGLE_TRANSLATE_API_KEY=…` and
     `TRANSLATE_ONLINE_LANGS=all` in `/etc/exam-api.env` (the phone falls back to ML Kit when the server fails).
     A fixed translation for a phrase can also be set per language in Admin -> Glossary.

### From session #67 (English -> Urdu, app 0.17, on-phone ML Kit)
Fastest of the four: translation heard 2.6 s after the piece started.
- **An option read with commas is split**: "A: Observing front." / "Sides." / "Andrea." (= "observing front, sides
  and rear"). Each comma pause ends a piece and only the first has the letter. A comma pause and the pause before
  the next letter cannot be told apart at once (speech resumes 0.00 s vs 0.03–0.11 s after the cut), so there is a
  choice, **server setting `OPTION_JOIN`** (sent to the phones, no new APK):
  - `OPTION_JOIN=0` (default): as now — fastest, a comma option comes in parts.
  - `OPTION_JOIN=1`: an option waits for what comes next and is spoken whole ("A: Observing front sides and rear.").
    Replayed on sessions #64/#66/#67: every option about 0.7–0.9 s later; a long comma option only when it is complete.
- "Answer" + "some" (letter not recognised) -> "Answer." alone: one short unknown word after "Answer" is the letter
  mis-heard; it is left out and the option follows -> "Answer: Increasing speed and slowing down."
- "Answer: See." / "Answer: Increased risk." are the "letter after Answer" cases fixed above.
- **The red clipping warning came at 0.1 % clipping** and the volume was turned down to −22 dB for nothing
  (recognition was fine before and after). It now needs 1 % of the samples; the small grey line shows less.
- Wrong Urdu from ML Kit (English was heard correctly): "Is harmless" -> "نقصان دہ ہے" (= is harmful, the opposite),
  "A vehicle in poor condition" -> "غریب حالت" (poor = not rich), "Close following" -> "مندرجہ ذیل قریب",
  "Scanning the road means" -> "سڑک کا مطلب سکین". See "Wrong translations" above: this needs the online service.

Tested here: the audio of sessions #64, #66 and #67 replayed through the same speech model on a PC and its pieces through the app's
`SegmentPipeline`; unit tests (now incl. the session #64 cases); Kotlin compile against the Android 34 API.
Not built or run on a phone.

## v0.17 — fixes from the session #63 debug log (clipping, 19-second sentences, option letters, zero audio)

**Upgrade:** replace `backend/` and restart (no database change). Install APK 0.17 on every phone
(it asks nothing new; a "session chal raha hai" notification appears while a session runs).

What the log, the latency file and the two audio parts of session #63 showed, and what changed:

### 1. First 3 minutes were garbage: the input was clipping (not a software fault)
35 of 43 sentences had 25–45 % of their samples clipped (level −2 dBFS). The speech model cannot recognise that:
"Jonathan still be a movie…". At 22:30:15 the desktop volume was lowered (−11 dBFS, 0.1 % clipped) and from that
second the words were right (confidence 1.00). The app did warn, but only in the small grey line.
- Now a **permanent red warning** on the phone ("AWAAZ PHAT RAHI HAI — desktop volume KAM karo") and on the admin
  device row (**🔊 Input TOO LOUD (clipping)**) while it lasts.
- **Set the desktop volume so the phone shows about "Input −10 dB" during speech and no clipping warning.**
  The PINK port is a microphone input; a headphone output at 100 % is far too strong for it.

### 2. Translation came up to 19 s late, as one huge sentence
The test audio reads "question · A · option · B · option · C · option · D · option" with pauses of only
0.32–0.6 s. The speech model ends a sentence after 0.5–1.0 s of silence, so a question with its four options was
ONE sentence of 13–18 s; the candidate heard it after it was over, and the next question was already running.
- `PauseCutter.kt`: a pause of **0.28 s** ends the piece. The phone then gives the model one second of the same
  quiet audio at once, so the model closes the sentence by its own rule (its speaker adaptation is kept).
- Replayed on the session #63 recording with the same model: 28 pieces instead of 6, text ready **2–4 s** after the
  piece started (was 13–19 s), and several words that were wrong became right ("deciliter" → "test later",
  "driving all week is" → "driving all vehicles").
- Server setting `PAUSE_CUT_MS` (default 280, 0 = off) is sent to the phones — no new APK to change it.

### 3. Option letters were translated as words
A/B/C/D are heard as "a"/"he", "be", "see", "d"; "Answer" as "unser". Inside one long sentence they became
"… theory test **be** completing lessons one and **to see** completing…".
- `OptionLabels.kt` + `SegmentPipeline.kt`: a piece of ONE short word of that kind is a label. It is not translated;
  it is put in front of the option that follows: **"B: Allowed in pocket." → "B. जेब में अनुमति है।"**,
  "Answer" + "C" + text → "उत्तर C. …". A letter with nothing after it for 2.5 s is spoken alone.
- From the session #63 recording the app now produces: "Bringing a … phone to the test." / "A: Allowed … switched
  off." / "B: Allowed in pocket." / "C: Not allowed inside." / "D: Allowed for time check." / "Answer C: Not allowed
  inside."
- Server setting `OPTION_LABELS=0` switches it off.

### 4. Twice ~10 s of pure ZERO audio + "server not reachable"
Both times (22:28:40 and 22:31:29) are when the app was left to send a screenshot. Android gives an app that is
not on the screen silence instead of microphone audio.
- `CaptureService.kt`: a foreground service of type "microphone" runs during a session, so the audio and the network
  continue when another app is opened or the screen changes. Still: keep the app open during an exam.

### 5. Smaller things
- An unfinished fragment was held up to 6 s while speech continued ("Should." 7.3 s late) — now at most 3 s.
- The clipping line is written to the debug log once when it starts (session #63: 180 identical lines).

### Not changed — your decisions
- **Translation quality.** The Hindi is from the on-phone ML Kit model. Short, clean pieces translate far better than
  the 30-word run-ons of session #63, but for exam quality use Google: `GOOGLE_TRANSLATE_API_KEY=…` and
  `TRANSLATE_ONLINE_LANGS=hi` in `/etc/exam-api.env` (the phone falls back to ML Kit if the server call fails).
- Words the small model still gets wrong ("more by phone" = mobile phone, "lonely" = only, "wanting" = warning):
  add them in Admin → Glossary, or build with `vosk-model-en-us-0.22-lgraph` — the SM-S938B is fast enough for it.
- The letters are spoken as "A", "B", "C", "D" by the candidate's voice. Check on a phone how the Hindi / Urdu /
  Arabic voice says them.

### What was tested
Tested here: the real session #63 audio replayed through `vosk-model-small-en-us` on a PC with the same pause rule
(Python), then its pieces through the app's own `SegmentPipeline` (Kotlin); the Kotlin `PauseCutter` gives the same
54 cut points as the reference on that audio; unit tests of AsrFilter, SentenceJoiner, OptionLabels,
SegmentPipeline, PauseCutter; a Kotlin compile of the app against the Android 34 API (ML Kit / Vosk / AndroidX as
stubs); backend status + admin page.
**Not tested here:** the APK was not built or run on a phone. So the foreground service, the timing of the extra
quiet audio on a real phone, and the spoken letters are unverified on hardware — run one session and send the debug
log again.

## v0.16 — desktop audio that repairs itself, whole lines, debug log

**Upgrade:** replace `backend/` and restart (no database change). Install APK 0.16 on every phone.
Built on the v0.14 source. (The phone in the 23-Nov photo ran a newer build than v0.14 — it already showed the
"30+ sec se desktop ki koi awaaz nahi aa rahi" line. That warning is in 0.16 too; anything else that build had and
that is not in the v0.14 zip is NOT in here.)

### 1. Desktop audio not arriving (session #52: "input -62 dB" with the USB card connected)
What was wrong in the code — any one of these gave a session that hears nothing until STOP/START:
- **USB card re-plugged / loose USB-C plug.** The capture was opened once at START and never again. After the card
  drops out for a moment Android gives the old capture silence, or moves it to the phone's own mic. Now the capture
  is opened again by itself when the card disappears / comes back (`audioDevicesChanged`).
- **Capture on the phone mic although the card is there.** Checked every second (`routedDevice`); after 3 s it is
  opened again on the card, every second attempt with another audio source.
- **Read errors were ignored** (`if (n <= 0) continue` — an endless loop on a dead capture) and the result of
  `startRecording()` was never checked (mic held by another app). Both now re-open the input.
- **A source that gives no signal.** If nothing above −55 dB arrives for 12 s and no speech was heard yet in the
  session, the next source is tried (VOICE_RECOGNITION / MIC / UNPROCESSED), once each. If all are silent the log
  says so — then it is the cable / PINK port / desktop output, not the app.
- The phone shows a permanent warning under "Translating" (no audio 30+ s, zero audio, not on the USB card, input
  closed) and **the admin panel shows it on the device row** ("🔇 No desktop audio · −62 dB"), so the operator
  sees it without looking at the phone. A healthy phone shows "🎧 input −28 dB".
- If the warning stays with the card connected and "every input source is silent" in the debug log: test the desktop
  jack with an earphone, push the aux cable fully into the **PINK** port, try another aux cable, desktop output =
  Headphones, desktop volume ~60–70%.

### 2. One line broken into pieces / last word missing / late single words (session #60)
- **"d give way to the"** — the last word was removed by the v0.14 noise filter (confidence under 0.35). A normal
  word at the edge is now removed only below 0.15 and never from a sentence of 4+ words; function words ("the",
  "a", "and"…) are still cleaned at the edges.
- **Fragments.** Vosk ends a sentence at every short pause. A result that is clearly unfinished (ends in "the",
  "to", "of", "and", "is", "your"…) now waits up to 1.3 s for the rest and both go to the translator as ONE
  sentence (`SentenceJoiner.kt`). Complete sentences are not delayed.
- **"no" / "this" spoken ~5 s late.** 5 s is Vosk's "nothing was said" timeout: those are ghost words from noise.
  A 1–2 word result that Vosk needed 3.5 s+ to end is dropped (`AsrFilter`, rule 4).
- For fewer splits still: build with endpoint `default` (not `fast` / `faster`).

### 3. Debug log (send this when something is wrong)
Admin -> Sessions -> View -> **⬇ Debug log**. One text file per session, written by the phone and uploaded every
15 s (kept on the phone and sent later if there is no internet). It has: phone / app / speech model, every audio
device Android sees, the input source and device really used, **input level every 5 s** (min/avg/max dB, speech %,
clipping, gain, lag), every Vosk result **with per-word confidence**, what the filter removed and why, joined
fragments, translation time + engine + errors, voice start, USB re-plugs, every automatic repair, server drops.
With this file + the session's audio the cause of a bad session can be read without the phone in hand.

### 4. Phone screen
- "USB card: USB PnP Sound Device" and "INPUT TEST" fit on one line (they wrapped).

### What was tested
Tested here: unit tests of `AsrFilter` and `SentenceJoiner` (including the session #60 cases), a Kotlin compile of
the app code against the Android 34 API (ML Kit / Vosk / AndroidX replaced by stubs), the backend end to end
(input status, log upload with repeated and wrong offsets, download, delete), the admin page in a browser.
**Not tested here:** the APK was not built or run on a phone, so the USB re-plug / re-route repair and the real
audio were not exercised on hardware. Before an exam, on one phone: START with the aux cable out (warning on phone
and panel within ~30 s), plug it in (warning goes), pull the USB card and push it back during speech (translation
continues by itself), then download the debug log.

## v0.14 — Malayalam + Tagalog, and fixes for extra words, speaking after STOP, Urdu/Arabic fonts, voice and English quality

**Upgrade:** replace `backend/` (it now has a `public/fonts/` folder) and restart — the database is upgraded automatically.
Install APK 0.14 on every phone. A phone still on 0.13 keeps working for the old languages but cannot do Malayalam.

### Languages
- **Malayalam (മലയാളം)** is new. Google ML Kit (the on-phone translator) has **no Malayalam model**, so the **server**
  translates Malayalam online: the phone sends each English sentence to `POST /api/device/:uid/translate`.
  The phone needs internet during a Malayalam session. On each phone: Settings > Text-to-speech > Google > Install voice
  data: **Malayalam**.
- Which service the server uses (`/etc/exam-api.env`, see `backend/deploy/exam-api.env.example`):
  | Setting | Service | Note |
  |---|---|---|
  | `GOOGLE_TRANSLATE_API_KEY=...` | Google Cloud Translation (Basic v2) | recommended for exams |
  | `AZURE_TRANSLATOR_KEY=...` + `AZURE_TRANSLATOR_REGION=...` | Azure AI Translator | |
  | nothing set | MyMemory (free, no key) | **demo only**: about 5,000 characters/day (50,000 with `MYMEMORY_EMAIL`). One exam hour is about 50,000 characters. Sentences go to `api.mymemory.translated.net`. |
  | `TRANSLATE_PROVIDER=off` | none | Malayalam cannot be translated |
  The admin panel shows the service in use above "Add candidate", with a **Test** button and the last error.
- `TRANSLATE_ONLINE_LANGS=ur,ar` (or `all`) also sends those languages to the online service — usually a better
  translation than ML Kit. If the server call fails, the phone uses its own ML Kit model for that sentence.
- **Tagalog**: the code `tl` was already there but was shown as "Filipino". It is now shown as **Tagalog (Filipino)**
  everywhere (they are the same language for translation and voice; the Google voice is called Filipino, `fil-PH`).

### Issue 1 — extra words in the translation
- Small Vosk models turn hiss, clicks and breath into words: mostly "the", also "huh", "a", "oh", "and". Every one was
  translated and spoken. New `AsrFilter.kt` uses Vosk's per-word confidence and the input level: filler sounds are
  removed, low-confidence words at the start/end of a sentence are removed, and a result that is only a function word,
  or 1–2 unsure words, or 1–2 words with no real signal, is dropped. The phone's debug line shows "Noise ignored: …".
- Vosk gives lower-case text without punctuation ("what is your name"). Translation models guess more on such text and
  add or repeat words. New `TextPrep.kt` makes a normal sentence first ("What is your name?"). The admin panel shows
  this form too.
- Translations are now delivered in the order the sentences were heard (they could overtake each other).
- The thresholds are constants at the top of `AsrFilter.kt` if a real word is dropped or noise still gets through.

### Issue 2 — the device kept speaking after the session stopped
- Cause: at STOP the app emptied the voice queue, but the sentence still inside Vosk and translations that were on
  their way arrived afterwards and were spoken. Now each sentence remembers the session run it belongs to; after STOP
  its text is still saved for the admin, but it is not spoken.
- The phone asks the server every **2 s** while translating (was 5 s), so STOP reaches it sooner.
- If the voice falls behind the exam audio (3 or more pieces waiting), the next sentences are spoken up to 22% faster
  until it has caught up, so there is less left to say when the audio ends.
- A phone that loses the server keeps translating (a Wi-Fi drop must not stop an exam) — the admin cannot stop it until
  it is back. To change that set `OFFLINE_STOP_SEC=60` on the server: the phone then stops after 60 s without the
  server and starts again by itself when it is back.

### Issue 3 — Urdu shown in Arabic style and Arabic in Urdu style (admin panel)
- Both languages used one font list. A computer without Noto fonts (Windows) drew Urdu in Arabic Naskh; a computer that
  only had the Urdu font drew Arabic in Urdu Nastaliq. The server now ships the fonts (`backend/public/fonts/`,
  SIL Open Font License) and the page picks by language: **Urdu = Noto Nastaliq Urdu, Arabic = Noto Naskh Arabic**,
  plus Noto Sans Malayalam. Same in the Glossary table. No internet needed for the fonts.

### Issue 4 — voice quality and English recognition
- **Lost audio (English).** The capture buffer was 0.26 s. While Vosk finishes a sentence it is busy for a few hundred
  ms; audio arriving in that time was dropped, so the start of the next sentence was cut. The buffer is now 3 s
  (adds no delay). If a phone is too slow for the speech model, the debug line shows "Phone slow: recognition X s peeche".
- **Hum / DC from the sound card.** The PINK port is a mic input: it adds a DC offset and picks up mains hum from the aux
  cable. `AutoGain.kt` now has a 90 Hz high-pass filter in front (clipping is still measured on the raw input).
- **Voice engine.** The app used the phone's default TTS engine. On some phones (for example Samsung) that is the
  maker's own engine, so the Google voice data you installed was not used. It now uses Google's engine when installed. If a session ran on
  another engine, the admin panel says so next to the voice name.
- **Voice choice.** v0.12 took the voice with the lowest latency first. Now: the voice set in the phone's Google TTS
  settings if it is an offline voice, else the best-quality offline voice.
- **Choppy voice.** v0.13 cut the first piece after about 6 words; each piece ended like a sentence. Pieces are now cut
  only at sentence ends, at commas with 4+ words on both sides, and in clauses longer than 18 words. Trade-off: a long
  sentence without a comma starts about 0.3–0.6 s later than in v0.13.
- The phone warns at START if the media volume is under 30%.
- Not changed, try these if English is still wrong: build with `vosk-model-en-us-0.22-lgraph` (more accurate, 128 MB)
  and endpoint `default` (Actions -> Run workflow). `fast`/`faster` split sentences at short pauses, which hurts both
  recognition and translation.

### What was tested
Tested here: backend end to end with a stand-in translation service (upgrade of a v0.13 database, Malayalam session,
Google/Azure/MyMemory request formats, wrong key, quota, timeout), the admin page in a browser (Urdu/Arabic/Malayalam
fonts), unit tests of `AsrFilter`, `TextPrep`, `TtsChunker`, `AutoGain`, and a Kotlin type-check of the app code.
**Not tested here:** the APK was not built or run on a phone, and the real Google/Azure/MyMemory services were not
called. Check on one phone before an exam: a Malayalam session, STOP while audio is playing, and the voice.


## v0.13 — translated voice starts sooner on long sentences
- Sessions #38/#40 (Arabic offline voice): TTS start ~0.3 s for 1 word, ~0.9 s for 17–20 words, and 1.88 s for the
  first long sentence of a session. The translation is now spoken in pieces (`TtsChunker.kt`): first piece = first clause
  or ~6 words, then up to ~14 words per piece (split at . , ، ؛ ؟ ۔ । 、 。 first). T3 = start of the first piece.
  There can be a very short gap between pieces.
- Warm-up now speaks "1 2 3" at volume 0 (v0.12 only wrote it to a file), so the voice AND the USB audio output are open
  before the first real sentence.

## Build option: endpoint profile (shorter ASR wait)
Session #38 (en-in model, v0.12): T3−T2 avg 2.03 s = ASR wait 1.11 + translate 0.22 + TTS start 0.70.
The ASR wait is Vosk waiting for silence before it closes a sentence (rules in the model's conf/model.conf:
0.5 s when confident / 1.0 s normal / 2.0 s). Actions -> Run workflow -> **endpoint**: `default`, `fast` (0.3/0.6/1.2 s)
or `faster` (0.25/0.45/0.9 s). The admin panel shows it in the model name, e.g. `small-en-in-0.4+fast`.
Trade-off: a pause inside a long sentence may split it in two (two shorter translations).

## v0.12 — faster first sentence (from session #35 numbers)
- Session #35 (Arabic, 1 sentence): T3−T2 3.74 s = ASR wait 1.17 + translate 0.68 + TTS start 1.89. Translate and TTS
  were "cold" (first use after loading). Now the translation model and the TTS voice are warmed up when the language is
  set and again at START (nothing is played).
- The app picks an **installed (offline) TTS voice with the lowest latency**; setLanguage() alone could pick a network
  voice. The admin panel shows the exact voice name, and warns "online voice" if no offline voice is installed.

## v0.11 — English recognition fixes, Arabic/Urdu voice check
- **Auto-gain fixed.** The old gain rose up to 8x in every pause and then hard-clipped the first word of the next
  sentence before Vosk heard it (simulation: ~2% of all samples clipped, all at word starts). New `AutoGain.kt`:
  adapts only during speech and limits itself per block, so the software never clips.
- **Clipping before the phone is detected.** The sound card's PINK port is a *mic* input; desktop volume at 90–100%
  overloads it. Live dashboard warning "INPUT CLIPPING — desktop volume kam karo", Input Test shows CLIP % per source,
  and every sentence carries its input level + clipping % to the admin panel ("⚠ input clipped 3.2%" under the English,
  summary card "Input audio", CSV columns). Input Test no longer says "volume 90–100%".
- **Input Test** prefers UNPROCESSED / VOICE_RECOGNITION over MIC (Android's own AGC/noise suppression distorts desktop audio).
- **Arabic / Urdu voice.** If the phone has no voice for the candidate's language it used to read the text with the
  previous language's voice (e.g. Arabic voice reading Urdu) after a 3-second toast. Now nothing wrong is spoken,
  the dashboard shows a permanent red warning, and the admin session shows "⚠ translated VOICE MISSING".
- Upgrade: replace `backend/`, restart (new columns added automatically), install APK 0.11.

## v0.10 — Latency (T0–T3), glossary, choice of speech model
**Latency per sentence** (Admin -> Sessions -> open a session -> ⏱ Latency):
| Point | Meaning | Where it comes from |
|---|---|---|
| T0 | text clicked on the test machine | **not visible to the phone** — measure T1−T0 on the test machine and type it into the session (seconds) |
| T1 | source speech starts | Vosk word timestamps (energy VAD as fallback) |
| T2 | source speech ends | Vosk word timestamps (energy VAD as fallback) |
| T3 | translated voice starts | TTS `onStart` on the phone |

- Shown: **T3−T2** (source end → translation heard, coloured), **T3−T1**, **T3−T0 = (T1−T0) + (T3−T1)**, and where the time goes
  (ASR wait = Vosk final − T2, translate, TTS start incl. queue). Avg / p50 / p90 / max per session; Sessions list shows avg T3−T2.
- A **clip** = one click on the test machine. A new clip starts after 2.5 s of silence (`CLIP_GAP_MS` env on the server).
  T3−T0 is shown for the first sentence of each clip.
- Downloads: **⬇ Latency (.csv)** (one row per sentence, opens in Excel) and the .txt transcript now has T1/T2/T3 too.
- T3 is when Android starts speaking; the sound reaches the headset ~0.1–0.3 s later. To calibrate once, record the test
  machine audio and the headset on one recorder and compare with the panel.
- Measuring T1−T0 on the test machine: record the screen + desktop audio with OBS (60 fps). T0 = frame where the click
  happens, T1 = where the audio waveform starts.

**Glossary** (Admin -> Glossary): fix names / words Vosk mis-hears (“need kumar” -> “Puneet Kumar”) before translation,
and optionally give a **fixed translation** per language (e.g. Arabic “بونيت كومار”) so ML Kit cannot mangle a name.
Phones download it within ~5 s and keep a copy offline. The session viewer shows the original under a corrected sentence (“heard: …”).

**Speech model (A/B test)**: GitHub -> Actions -> Build Demo APK -> **Run workflow** -> choose
`vosk-model-small-en-us-0.15` (old default), `vosk-model-small-en-in-0.4` (Indian English) or `vosk-model-en-us-0.22-lgraph`
(more accurate, ~128 MB, first start takes longer). The model name is shown on the phone dashboard and per session in the admin panel.

**Upgrade**: replace `backend/` files and restart — the database gets the new columns automatically (old rows kept).
Install APK 0.10 on the phones. Phones still on 0.9 keep working (no latency, no glossary for them).

## v0.9 — Arabic + Urdu
- Two new translation languages: **Arabic (العربية)** and **Urdu (اردو)**. Admin panel -> Add candidate -> Language now lists 5 languages.
- Admin session viewer shows Arabic/Urdu text right-to-left.
- **Server**: replace `backend/` files and restart. On first start the existing database is upgraded automatically
  (old databases only accepted hi/tl/ja); a backup `exam_translator.db.before-v0.9-<time>.bak` is written next to it.
- **Phones**: install the new APK (0.9-demo) on every device. A phone still on 0.8 cannot translate Arabic/Urdu
  (Hindi/Filipino/Japanese keep working on it).
- On each phone that will use them: Settings > Text-to-speech > Google Speech Services > Install voice data: **Arabic**, **Urdu**.
  The translation model (~30 MB each) downloads when a candidate with that language is assigned — keep internet on.
- Adding another language later = one line in `backend/server.js` (`LANGUAGES`) + one line in `MainActivity.kt` (`languages`).
  (v0.14: if ML Kit has no model for it, also add the code to `ONLINE_ONLY_LANGUAGES` in `server.js` and use `mlkit = null` in the app.)

## v0.8 — Session audio + translated text in admin panel
- While the admin session runs, the app records the exam audio it hears (AAC .m4a, 32 kbps, ~14 MB/hour)
  in 5-minute parts and uploads each part to the server. The last part is uploaded when the admin presses Stop.
- Every translated sentence (English heard + translation) is uploaded within a few seconds.
- If the internet is down, text and audio wait on the phone and upload automatically later
  (the dashboard shows "⬆ N upload pending").
- Admin panel -> **Sessions**: pagination, filters (candidate / device / status), Text + Audio columns.
  Click a row -> play/download audio parts, read the translated text (live while running), download .txt.
  Candidates table: pagination + **Sessions** button per candidate.

## v0.5 — Login, Signup, Dashboard, Session API
- **Signup**: only Name + Mobile (validated: 10 digits, starts with 6-9). The candidate is logged in straight away.
- **Login**: with the registered mobile number. If the number is not registered, the app offers Signup.
- **Dashboard**: shows the candidate's name, mobile and session status, with a LOGOUT button.
- **START** -> `POST /api/session/start`; translation begins only after the server says OK.
  **STOP** -> stops locally first, then `POST /api/session/end` (retries if the network fails).
- While translating, the app checks `/api/session/active` every 10 sec. If the server/admin ended the session, the app stops automatically.
- **Logout** -> ends the active session on the server and revokes the token.
- Languages: **Hindi, Filipino (Tagalog), Japanese** (v0.9 adds Arabic, Urdu).
- Backend + database: `backend/` folder (setup steps in `backend/README.md`).

### Server address
- Login screen -> tap "Server: ..." at the bottom -> `http://<PC-IP>:8080/` (phone and PC on the same WiFi).
- Or set it at build time: `gradle assembleDebug -PAPI_BASE_URL=http://192.168.1.10:8080/`
  (GitHub Actions: repo variable `API_BASE_URL`).

## Kaise chalayein
1. Android Studio (Koala ya naya) mein **File > Open** karke `ExamTranslatorDemo` folder kholo.
2. Gradle sync hone do (wrapper jar missing ho to Android Studio khud download kar lega).
3. Phone USB debugging se connect karo, **Run** dabao. Ya **Build > Build APK(s)** se APK banao
   (`app/build/outputs/apk/debug/app-debug.apk`).

## Pehli baar phone pe
- App khulte hi Hindi model download hoga (~30 MB, internet chahiye). Filipino / Japanese select karoge to woh download hoga.
- Settings > Text-to-speech > Google Speech Services > Install voice data: **Hindi**, **Filipino** aur **Japanese** voice install karo.
- Mic permission allow karo.

## Test (bina hardware)
Neeche "Demo test" box mein English sentence type karo, "Translate + Speak" dabao.

## Test (setup sheet wala hardware)
Desktop jack -> aux -> sound card PINK port, sound card -> phone, headphones -> GREEN port.
Upar "USB sound card connected" dikhna chahiye. START dabao, desktop pe English audio chalao.

## Free stack
- Speech-to-text: Android SpeechRecognizer (Google, free; internet chahiye)
- Translation: Google ML Kit Translate (free, on-device, offline after download)
- Speech output: Android TextToSpeech (free)

## Bina Android Studio ke APK (GitHub Actions, free)
1. github.com pe naya repository banao (private bhi chalega).
2. Is folder ki saari files upload karo (`.github` folder bhi, woh hidden ho sakta hai).
3. Repo mein **Actions** tab kholo; "Build Demo APK" apne aap chalega (~5-8 min).
4. Green tick aane ke baad us run pe click karo, neeche **Artifacts** mein `ExamTranslatorDemo-apk` download karo.
5. Zip kholo, `app-debug.apk` phone pe bhejo, install karo ("Install unknown apps" allow karna padega).
