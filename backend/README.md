# Exam Translator — Device + Admin API (v2, demo)

No npm install needed. It uses only Node.js built-ins (`http`, `node:sqlite`). It needs Node **22.13 or newer**.
**Demo mode:** there is no login and there are no API keys. Anyone who can open the URL can use the admin panel.

## Flow
1. **App first start:** the device registers itself (device name + device ID). It then appears in the admin panel.
2. **Admin panel (`/admin`):** add a candidate (name, mobile, exam date, language), then assign the candidate to a device.
3. **App dashboard:** shows the assigned candidate's name, mobile, exam date and language.
4. **Admin presses Start:** the device starts translating in that language within about 5 seconds. **Stop** stops it.
5. The app checks `GET /api/device/{id}/status` every 5 seconds the whole time it's open.

**Device ID:** Android does not let normal apps read the IMEI on Android 10 and later, so the app uses the **Android ID** instead. It is unique per device and stays the same if the app is reinstalled.

## Run
```bash
npm start        # http://0.0.0.0:8080   admin page: http://<server>:8080/admin
```
Environment variables: `PORT`, `HOST`, `TRUST_PROXY=1` (behind Nginx), `DB_FILE`.
Tables are created automatically on first start from `db/schema.sql`. The MySQL version is in `db/schema-mysql.sql`.

## Tables
| Table | Columns |
|---|---|
| `candidates` | name, mobile (unique), exam_date, language (`hi`/`tl`/`ja`/`ar`/`ur`/`ml`) |
| `devices` | device_uid (Android ID, unique), device_name, model, app_version, **candidate_id** (assignment, one candidate per device), registered_at, last_seen_at (used for online/offline) |
| `device_sessions` | device_id, candidate_id, language, status `ACTIVE`/`ENDED`, started_at, ended_at, end_reason (`ADMIN_STOP`, `STOP_ALL`, `LANGUAGE_CHANGED`), duration_sec. Only one ACTIVE session per device |
| `session_lines` (v0.8) | session_id, client_id (unique per session, so retries never duplicate), english, translated, spoken_at |
| `session_audio` (v0.8) | session_id, part (start time, epoch ms), file_name, bytes, duration_ms. Files are stored in `data/audio/s<session_id>/<part>.m4a` |
| `session_audio_tr` (v0.20) | same columns: the translated voice of the same part (same `part` key). Files: `data/audio/s<session_id>/tr-<part>.m4a`. Created by itself on start |

## Endpoints
Responses look like `{ "success": true, ... }` or `{ "success": false, "error": { "code", "message", "fields"? } }`.

**Device (app)**
| Method | Path | Body |
|---|---|---|
| POST | `/api/device/register` | `{device_uid, device_name, model, app_version}` (calling it again updates the device) |
| GET | `/api/device/{device_uid}/status` | returns `{device, candidate, session}` |
| POST | `/api/device/{device_uid}/sessions/{session_id}/lines` | `{lines:[{id, english, translated, at}]}` translated text, batched |
| POST | `/api/device/{device_uid}/sessions/{session_id}/audio?part=<epoch ms>&duration_ms=<n>` | raw `.m4a` body (audio/mp4), max 40 MB |
| POST | `/api/device/{device_uid}/sessions/{session_id}/audio-tr?part=<epoch ms>&duration_ms=<n>` | (v0.20) translated voice of the same part, raw `.m4a` body |

**Admin**
| Method | Path | Body / notes |
|---|---|---|
| GET | `/api/admin/overview` | devices (with candidate, session, online) + candidates |
| POST | `/api/admin/candidates` | `{name, mobile, exam_date: "YYYY-MM-DD", language}` |
| POST | `/api/admin/candidates/{id}/update` | same body |
| POST | `/api/admin/candidates/{id}/delete` | |
| POST | `/api/admin/devices/{id}/assign` | `{candidate_id}` (`null` to unassign; not allowed while a session is running) |
| POST | `/api/admin/devices/{id}/rename` | `{device_name}` |
| POST | `/api/admin/devices/{id}/delete` | |
| POST | `/api/admin/devices/{id}/start` | starts a session in the assigned candidate's language |
| POST | `/api/admin/devices/{id}/stop` | |
| POST | `/api/admin/start-all` | every device that has a candidate |
| POST | `/api/admin/stop-all` | |
| GET | `/api/admin/sessions?page=1&per_page=20&candidate_id=&device_id=&status=ACTIVE\|ENDED` | paginated history, with `line_count`, `audio_count`, `audio_bytes` and `pagination {page, per_page, total, pages}` |
| GET | `/api/admin/sessions/{id}` | session + list of audio parts (`audio`) + translated voice parts (`audio_tr`, v0.20) |
| GET | `/api/admin/sessions/{id}/lines?page=1&per_page=50` | translated text, paginated |
| GET | `/api/admin/sessions/{id}/transcript.txt` | download all text |
| GET | `/api/admin/sessions/{id}/audio/{part}` | play an audio part (Range supported); add `?download=1` to download |
| GET | `/api/admin/sessions/{id}/audio-tr/{part}` | (v0.20) play / download the translated voice of that part |
| POST | `/api/admin/sessions/{id}/delete` | delete an ended session with its text and audio |

## Audio storage (v0.8)
The app records about 14 MB of audio per hour per device (AAC, 32 kbps), uploaded in 5-minute parts.
From v0.20 the translated voice adds about 22 MB per hour (AAC 24 kHz, 48 kbps; silence between sentences is almost free).
Nginx must allow the upload size: `client_max_body_size 50m;` (see `deploy/nginx-exam-api.conf`).
Check disk usage with `du -sh /opt/exam-api/data/audio`. Delete old sessions from the admin panel (Sessions -> View -> Delete).

## Latency + glossary (v0.10)
- `session_lines` got `english_raw, src_start_ms (T1), src_end_ms (T2), asr_ms, tr_ms, tts_ms (T3)` (phone clock, epoch ms);
  `device_sessions` got `machine_delay_ms` (T1−T0, typed by the admin), `asr_model`, `app_version`. New table `glossary`.
  All added automatically on start (`migrateColumns()` in server.js); MySQL: see the ALTERs at the end of `db/schema-mysql.sql`.
- New endpoints: `GET /api/admin/sessions/:id/latency.csv`, `POST /api/admin/sessions/:id/machine-delay {ms}`,
  `GET|POST /api/admin/glossary`, `POST /api/admin/glossary/:id/update|delete`, `GET /api/device/:uid/glossary`.
  `GET /api/admin/sessions/:id` now also returns `latency` (avg/p50/p90/max). Device status returns `glossary_rev`.
- `CLIP_GAP_MS` (default 2500): silence that starts a new source clip.

## Online translation, fonts (v0.14)
- Languages: `hi`, `tl` (Tagalog/Filipino), `ja`, `ar`, `ur`, `ml` (Malayalam). Malayalam has no on-device model, so the
  server translates it: `POST /api/device/{device_uid}/translate` `{text, target}` -> `{translated, provider, cached, ms}`
  (502 `TRANSLATE_*` if the service fails, 503 `TRANSLATE_OFF` if switched off).
  `POST /api/admin/translate-test` `{text, target}` is the same call for the admin panel's Test button.
- Environment: `TRANSLATE_PROVIDER` (`auto`|`google`|`azure`|`mymemory`|`off`), `GOOGLE_TRANSLATE_API_KEY`,
  `AZURE_TRANSLATOR_KEY`, `AZURE_TRANSLATOR_REGION`, `MYMEMORY_EMAIL`, `TRANSLATE_ONLINE_LANGS` (`ml,ur` or `all`),
  `TRANSLATE_TIMEOUT_MS` (3500), `OFFLINE_STOP_SEC` (0). With no key the free MyMemory service is used: demo only.
- The server needs outbound HTTPS to the chosen service. Translations are cached in memory (5,000 sentences), and
  phones that hear the same sentence at the same time share one request.
- Device status now also returns `translate {provider, languages}` and `offline_stop_sec`; `/api/admin/overview`
  returns `translate` with request counts and the last error.
- `session_lines.tr_engine` (`mlkit` or `online:<provider>`) is added automatically; it is in the latency CSV as `translated_by`.
- `GET /fonts/<name>.woff2` serves the Urdu / Arabic / Malayalam fonts in `public/fonts/` to the admin page.
  Copy the whole `backend/` folder when you deploy, including `public/fonts/`.

## Before going live
Put the admin page behind a login, or at least Nginx basic auth, and add a check so that only your own devices can register.
