-- Exam Translator v2 — device-based (no candidate login). SQLite; MySQL version in schema-mysql.sql
-- (Tables from v1 — users, auth_tokens, exam_sessions — are no longer used and can stay or be dropped.)

-- 1. Candidates, created by the admin
CREATE TABLE IF NOT EXISTS candidates (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    name        TEXT NOT NULL,
    mobile      TEXT NOT NULL UNIQUE,                                   -- 10-digit Indian mobile
    exam_date   TEXT NOT NULL,                                          -- YYYY-MM-DD
    language    TEXT NOT NULL,                                          -- hi | tl | ja | ar | ur | ml (validated by server.js LANGUAGES)
    created_at  TEXT NOT NULL DEFAULT (datetime('now')),
    updated_at  TEXT
);

-- 2. Devices (phones/tablets). Registered by the app on first start.
CREATE TABLE IF NOT EXISTS devices (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    device_uid    TEXT NOT NULL UNIQUE,               -- Android ID (IMEI is not readable on Android 10+)
    device_name   TEXT NOT NULL,                      -- e.g. "Seat 12" or "Samsung SM-A155F"
    model         TEXT,
    app_version   TEXT,
    candidate_id  INTEGER UNIQUE REFERENCES candidates(id) ON DELETE SET NULL,  -- one candidate per device
    registered_at TEXT NOT NULL DEFAULT (datetime('now')),
    last_seen_at  TEXT                                 -- updated on every status poll -> online/offline
);

-- 3. Translation sessions, started/stopped by the admin
CREATE TABLE IF NOT EXISTS device_sessions (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id    INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    candidate_id INTEGER REFERENCES candidates(id) ON DELETE SET NULL,
    language     TEXT NOT NULL,                       -- same codes as candidates.language
    status       TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','ENDED')),
    started_at   TEXT NOT NULL DEFAULT (datetime('now')),
    ended_at     TEXT,
    end_reason   TEXT,                                -- ADMIN_STOP | STOP_ALL | REASSIGNED | ...
    duration_sec INTEGER,
    machine_delay_ms INTEGER,                         -- (v0.10) T1−T0 measured on the test machine, entered by admin
    asr_model    TEXT,                                -- (v0.10) Vosk model the phone used (reported with the text upload)
    app_version  TEXT,                                -- (v0.10) app version that ran this session
    tts_voice    TEXT,                                -- (v0.11) phone TTS voice, e.g. 'ur-PK', or 'missing:ur'
    seen_at      TEXT,                                -- (v0.19) first status poll of the phone while the session was ACTIVE
    wait_reason  TEXT                                 -- (v0.19) last reason the phone gave for NOT translating (server.js WAIT_REASONS)
);
CREATE INDEX IF NOT EXISTS idx_dsess_device ON device_sessions(device_id, status);
CREATE UNIQUE INDEX IF NOT EXISTS uq_one_active_per_device ON device_sessions(device_id) WHERE status = 'ACTIVE';

-- 4. (v0.8) Translated text, one row per sentence the device heard + translated
CREATE TABLE IF NOT EXISTS session_lines (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id  INTEGER NOT NULL REFERENCES device_sessions(id) ON DELETE CASCADE,
    client_id   TEXT NOT NULL,                       -- random id from the app (retries never duplicate)
    english     TEXT NOT NULL,
    translated  TEXT,                                -- NULL if translation failed on the phone
    spoken_at   TEXT NOT NULL,                       -- phone time, UTC 'YYYY-MM-DD HH:MM:SS'
    created_at  TEXT NOT NULL DEFAULT (datetime('now')),
    -- (v0.10) latency, phone clock, epoch ms. NULL for lines from older apps.
    english_raw TEXT,                                -- what Vosk heard, if a glossary correction changed it
    src_start_ms INTEGER,                            -- T1: source speech starts (first word)
    src_end_ms  INTEGER,                             -- T2: source speech ends (last word)
    asr_ms      INTEGER,                             -- Vosk gave the final sentence
    tr_ms       INTEGER,                             -- ML Kit translation ready
    tts_ms      INTEGER,                             -- T3: translated voice starts (TTS onStart)
    in_db       REAL,                                -- (v0.11) raw speech level of the sentence, dBFS (before gain)
    clip_pct    REAL,                                -- (v0.11) % speech samples clipped before the phone (desktop too loud)
    tr_engine   TEXT,                                -- (v0.14) who translated: 'mlkit' (phone) or 'online:<provider>' (server)
    UNIQUE (session_id, client_id)
);
CREATE INDEX IF NOT EXISTS idx_lines_session ON session_lines(session_id, spoken_at, id);

-- 5. (v0.8) Recorded exam audio, uploaded by the app in ~5 minute .m4a parts
--    Files live in  <DB folder>/audio/s<session_id>/<part>.m4a
CREATE TABLE IF NOT EXISTS session_audio (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id  INTEGER NOT NULL REFERENCES device_sessions(id) ON DELETE CASCADE,
    part        INTEGER NOT NULL,                    -- part start time (epoch ms) from the phone
    file_name   TEXT NOT NULL,
    bytes       INTEGER NOT NULL,
    duration_ms INTEGER,
    created_at  TEXT NOT NULL DEFAULT (datetime('now')),
    UNIQUE (session_id, part)
);

-- 5b. (v0.20) Translated voice, made by the phone after the session (same voice + rate, put at the moments it was
--     heard) and cut at the same moments as the English parts -> same `part` key.  File: audio/s<id>/tr-<part>.m4a
CREATE TABLE IF NOT EXISTS session_audio_tr (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id  INTEGER NOT NULL REFERENCES device_sessions(id) ON DELETE CASCADE,
    part        INTEGER NOT NULL,                    -- part start time (epoch ms), = the English part it belongs to
    file_name   TEXT NOT NULL,
    bytes       INTEGER NOT NULL,
    duration_ms INTEGER,
    created_at  TEXT NOT NULL DEFAULT (datetime('now')),
    UNIQUE (session_id, part)
);

-- 6. (v0.10) Glossary, managed in the admin panel, downloaded by the app
--    heard       -> Vosk mis-hearings, replaced by `english` before translation ("need kumar" -> "Puneet Kumar")
--    translation -> fixed translation of `english` for `language` (names, companies), instead of machine translation
CREATE TABLE IF NOT EXISTS glossary (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    english     TEXT NOT NULL,
    heard       TEXT,                                -- comma-separated
    language    TEXT,                                -- NULL = correction only (all languages)
    translation TEXT,
    created_at  TEXT NOT NULL DEFAULT (datetime('now')),
    updated_at  TEXT
);
