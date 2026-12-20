/**
 * Exam Translator — Device + Admin API  (v2; v0.22: optional admin login with ADMIN_PASSWORD, phones need no login)
 * Zero dependencies: Node.js 22.13+ built-in `http` and `node:sqlite`.
 *
 *   node server.js        env: PORT=8080 HOST=0.0.0.0 TRUST_PROXY=0 DB_FILE=./data/exam_translator.db
 *
 * Admin web page:  GET /admin
 *
 * Device (Android app):
 *   POST /api/device/register        { device_uid, device_name, model, app_version } -> device + assignment
 *   GET  /api/device/:uid/status     -> { device, candidate, session }   (app polls every 5 s)
 *   POST /api/device/:uid/sessions/:sid/lines   { lines:[{id, english, translated, at}] }  translated text (v0.8)
 *   POST /api/device/:uid/sessions/:sid/audio?part=<epoch ms>&duration_ms=<n>   body = .m4a bytes   (v0.8)
 *   POST /api/device/:uid/sessions/:sid/audio-tr?part=<epoch ms>&duration_ms=<n>   translated voice, same parts (v0.20)
 *   GET  /api/device/:uid/glossary   -> corrections + fixed translations (v0.10; app refetches when status.glossary_rev changes)
 *   POST /api/device/:uid/translate  { text, target } -> { translated, provider }   online translation (v0.14: Malayalam)
 *
 * Admin:
 *   GET  /api/admin/overview                    -> devices + candidates (admin page refresh)
 *   GET  /api/admin/candidates
 *   POST /api/admin/candidates                  { name, mobile, exam_date, language }
 *   POST /api/admin/candidates/:id/update       { name, mobile, exam_date, language }
 *   POST /api/admin/candidates/:id/delete
 *   GET  /api/admin/devices
 *   POST /api/admin/devices/:id/assign          { candidate_id }   (null = unassign)
 *   POST /api/admin/devices/:id/rename          { device_name }
 *   POST /api/admin/devices/:id/delete
 *   POST /api/admin/devices/:id/start           -> session in the assigned candidate's language
 *   POST /api/admin/devices/:id/stop
 *   POST /api/admin/start-all  |  POST /api/admin/stop-all
 *   GET  /api/admin/sessions?page=1&per_page=20&candidate_id=&device_id=&status=   -> paginated history
 *   GET  /api/admin/sessions/:id                -> session + audio parts
 *   GET  /api/admin/sessions/:id/lines?page=1&per_page=50   -> translated text (paginated)
 *   GET  /api/admin/sessions/:id/transcript.txt -> download all text
 *   GET  /api/admin/sessions/:id/audio/:part    -> play/download an audio part (supports Range)
 *   GET  /api/admin/sessions/:id/audio-tr/:part -> the translated voice of the same part (v0.20)
 *   POST /api/admin/sessions/:id/delete         -> delete an ENDED session + its text + audio files
 *   (v0.10 latency)
 *   POST /api/admin/sessions/:id/machine-delay  { ms }   T1−T0 measured on the test machine (null = clear)
 *   GET  /api/admin/sessions/:id/latency.csv    -> one row per sentence: T1, T2, T3 and the differences (Excel)
 *   (v0.10 glossary)
 *   GET  /api/admin/glossary  |  POST /api/admin/glossary  { english, heard, language, translation }
 *   POST /api/admin/glossary/:id/update  |  POST /api/admin/glossary/:id/delete
 *   (v0.16 debug log)
 *   POST /api/device/:uid/sessions/:sid/log?offset=N   raw text; appended only if N = current size of the log
 *   GET  /api/admin/sessions/:id/debug-log.txt  -> the phone's diagnostic log of that session
 *   GET  /api/device/:uid/status?in=<ok|silent|zero|nousb|closed>&db=<level>   input health while translating
 *   (v0.14)
 *   POST /api/admin/translate-test              { text, target }   try the online translation provider from the panel
 *   GET  /fonts/<name>.woff2                    Urdu (Nastaliq) / Arabic (Naskh) / Malayalam fonts for the admin page
 *
 * Latency points (client definition):  T0 text clicked (test machine, measured outside the app)
 *   T1 source speech starts · T2 source speech ends · T3 translated voice starts   — T1..T3 from the phone.
 */
'use strict';

const http = require('node:http');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');

const PORT = Number(process.env.PORT || 8080);
const HOST = process.env.HOST || '0.0.0.0';
const TRUST_PROXY = process.env.TRUST_PROXY === '1';
const DB_FILE = process.env.DB_FILE || path.join(__dirname, 'data', 'exam_translator.db');
const ONLINE_SECONDS = 20;                     // device counts as online if it polled within this time
// Add a language here + in MainActivity.kt `languages` (same code). Nothing else on the server needs to change.
// v0.14: Malayalam added; 'tl' is shown as Tagalog (Tagalog and Filipino are the same language for translation + voice).
const LANGUAGES = { hi: 'Hindi', tl: 'Tagalog (Filipino)', ja: 'Japanese', ar: 'Arabic', ur: 'Urdu', ml: 'Malayalam' };
const RTL_LANGUAGES = ['ar', 'ur'];            // written right-to-left (admin panel aligns these to the right)
// The phone has no on-device translation model for these (Google ML Kit does not support Malayalam),
// so the server translates them online — see "online translation" below.
const ONLINE_ONLY_LANGUAGES = ['ml'];
const ADMIN_HTML = path.join(__dirname, 'public', 'admin.html');
const FONT_DIR = path.join(__dirname, 'public', 'fonts');
// v0.14: 0 = a phone keeps translating while it cannot reach the server (default: a Wi-Fi drop must not stop an exam).
// N > 0 = a phone that has been offline for N seconds stops translating; it starts again by itself when it is back.
const OFFLINE_STOP_SEC = Math.max(0, Number(process.env.OFFLINE_STOP_SEC || 0) || 0);
// v0.21: a session whose phone has not polled for this many minutes is closed by the server (end_reason PHONE_OFFLINE,
// ended_at = the phone's last contact, so the duration is the real one). Session #168: the Xiaomi went offline at
// ~15:43, nobody pressed Stop, and the admin timer counted on for 7 h. 0 = never close automatically.
// Keep it longer than an exam: a phone that lost the network keeps translating offline and uploads later.
const OFFLINE_END_MIN = Math.max(0, Number(process.env.OFFLINE_END_MIN ?? 60) || 0);
const AUDIO_DIR = process.env.AUDIO_DIR || path.join(path.dirname(DB_FILE), 'audio');   // must be writable (inside data/)
// v0.17: sent to the phones with every status poll, so they can be tuned without a new APK.
// PAUSE_CUT_MS: a sentence ends after this much pause of the speaker (0 = only the speech model's own rule, as in v0.16).
//   Lower = shorter pieces and sooner translation; too low cuts inside sentences. 250–350 is the useful range.
// OPTION_LABELS=0: do not treat a piece of one short word ("be", "see", "d", "answer") as option letter A/B/C/D / "Answer".
const PAUSE_CUT_MS = (() => { const n = Number(process.env.PAUSE_CUT_MS ?? 280); return Number.isFinite(n) && n >= 0 && n <= 1500 ? Math.round(n) : 280; })();
const OPTION_LABELS = process.env.OPTION_LABELS !== '0';
// OPTION_JOIN=1 (v0.18): an option waits for the piece after it, so "A: observing front" + "sides" + "and rear" become
// one line. Every option is then heard about 0.9 s later. Default off (fastest).
const OPTION_JOIN = process.env.OPTION_JOIN === '1';
// v0.22 (session #169): the translated voice may fall at most this many seconds behind; above it the phone skips the
// waiting sentences and speaks the newest (they stay in the transcript). 0 = never skip.
const TTS_MAX_LAG_SEC = Math.max(0, Number(process.env.TTS_MAX_LAG_SEC ?? 15) || 0);
// v0.21 (session #164): REQUIRE_USB=1 (default): a phone whose capture is NOT on the USB sound card translates nothing —
// its own microphone hears the room (people talking, its own translated voice -> "Minnesota never give up in america").
// REQUIRE_USB=0 for demos without a card. ECHO_GUARD = auto (default: mute the recognizer while the voice speaks when the
// input can hear the speaker) | always (also on the USB card — cheap cards leak their output into mic-in) | off.
const REQUIRE_USB = process.env.REQUIRE_USB !== '0';
const ECHO_GUARD = ['auto', 'always', 'off'].includes(process.env.ECHO_GUARD) ? process.env.ECHO_GUARD : 'auto';
const MAX_LOG_BYTES = 8 * 1024 * 1024;          // v0.16: debug log of one session (the phone stops at ~3 MB)
const LOG_FILE = 'debug.log';
const MAX_AUDIO_BYTES = 40 * 1024 * 1024;      // one part (~5 min at 32 kbps is ~1.2 MB)
// v0.10: a silence longer than this between two sentences = a new source clip (a new "click" on the test machine)
const CLIP_GAP_MS = Number(process.env.CLIP_GAP_MS || 2500);

// ---------------------------------------------------------------- database
fs.mkdirSync(path.dirname(DB_FILE), { recursive: true });
fs.mkdirSync(AUDIO_DIR, { recursive: true });
const db = new DatabaseSync(DB_FILE);
db.exec('PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON;');
migrateLanguageCheck();
db.exec(fs.readFileSync(path.join(__dirname, 'db', 'schema.sql'), 'utf8'));
migrateColumns();

/** v0.10 — add the latency / glossary columns to databases created by v0.9 or older (rows are kept). */
function migrateColumns() {
  const add = {
    device_sessions: { machine_delay_ms: 'INTEGER', asr_model: 'TEXT', app_version: 'TEXT', tts_voice: 'TEXT',
      seen_at: 'TEXT', wait_reason: 'TEXT' },      // v0.19: did the phone ever see the session / why it did not translate
    session_lines: { english_raw: 'TEXT', src_start_ms: 'INTEGER', src_end_ms: 'INTEGER', asr_ms: 'INTEGER', tr_ms: 'INTEGER', tts_ms: 'INTEGER',
      in_db: 'REAL', clip_pct: 'REAL', tr_engine: 'TEXT' },
  };
  for (const [table, cols] of Object.entries(add)) {
    const have = db.prepare(`PRAGMA table_info(${table})`).all().map((c) => c.name);
    for (const [col, type] of Object.entries(cols)) {
      if (have.includes(col)) continue;
      db.exec(`ALTER TABLE ${table} ADD COLUMN ${col} ${type}`);
      console.log(`[migrate] ${table}.${col} added`);
    }
  }
}

/**
 * v0.9 — databases created by v0.8 or older only allow language 'hi','tl','ja' (CHECK constraint),
 * so saving an Arabic/Urdu candidate would fail. SQLite cannot alter a CHECK, so the two tables are
 * rebuilt once without it (all rows and ids are kept). A backup copy of the database is written first.
 */
function migrateLanguageCheck() {
  const tables = {
    candidates: `(
      id          INTEGER PRIMARY KEY AUTOINCREMENT,
      name        TEXT NOT NULL,
      mobile      TEXT NOT NULL UNIQUE,
      exam_date   TEXT NOT NULL,
      language    TEXT NOT NULL,
      created_at  TEXT NOT NULL DEFAULT (datetime('now')),
      updated_at  TEXT
    )`,
    device_sessions: `(
      id           INTEGER PRIMARY KEY AUTOINCREMENT,
      device_id    INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
      candidate_id INTEGER REFERENCES candidates(id) ON DELETE SET NULL,
      language     TEXT NOT NULL,
      status       TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','ENDED')),
      started_at   TEXT NOT NULL DEFAULT (datetime('now')),
      ended_at     TEXT,
      end_reason   TEXT,
      duration_sec INTEGER
    )`,
  };
  const old = Object.keys(tables).filter((t) => {
    const row = db.prepare("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?").get(t);
    return row && /CHECK\s*\(\s*language\s+IN/i.test(row.sql);
  });
  if (!old.length) return;

  const backup = `${DB_FILE}.before-v0.9-${Date.now()}.bak`;
  db.exec(`VACUUM INTO '${backup.replace(/'/g, "''")}'`);
  console.log(`[migrate] language list widened (Arabic, Urdu) — backup: ${backup}`);

  db.exec('PRAGMA foreign_keys = OFF');
  db.exec('BEGIN');
  try {
    for (const t of old) {
      db.exec(`DROP TABLE IF EXISTS ${t}__new`);
      db.exec(`CREATE TABLE ${t}__new ${tables[t]}`);
      const newCols = db.prepare(`PRAGMA table_info(${t}__new)`).all().map((c) => c.name);
      const cols = db.prepare(`PRAGMA table_info(${t})`).all().map((c) => c.name).filter((c) => newCols.includes(c)).join(', ');
      db.exec(`INSERT INTO ${t}__new (${cols}) SELECT ${cols} FROM ${t}`);
      db.exec(`DROP TABLE ${t}`);                       // also drops its indexes; schema.sql recreates them below
      db.exec(`ALTER TABLE ${t}__new RENAME TO ${t}`);
      console.log(`[migrate] ${t}: rebuilt`);
    }
    const broken = db.prepare('PRAGMA foreign_key_check').all();
    if (broken.length) throw new Error(`foreign key check failed (${broken.length} rows)`);
    db.exec('COMMIT');
  } catch (e) {
    db.exec('ROLLBACK');
    db.exec('PRAGMA foreign_keys = ON');
    throw e;
  }
  db.exec('PRAGMA foreign_keys = ON');
}

const q = {
  // candidates
  candById:      db.prepare('SELECT * FROM candidates WHERE id = ?'),
  candByMobile:  db.prepare('SELECT * FROM candidates WHERE mobile = ?'),
  candAll:       db.prepare(`SELECT c.*, d.id AS device_id, d.device_name FROM candidates c
                             LEFT JOIN devices d ON d.candidate_id = c.id ORDER BY c.exam_date DESC, c.id DESC`),
  candInsert:    db.prepare('INSERT INTO candidates (name, mobile, exam_date, language) VALUES (?, ?, ?, ?)'),
  candUpdate:    db.prepare("UPDATE candidates SET name = ?, mobile = ?, exam_date = ?, language = ?, updated_at = datetime('now') WHERE id = ?"),
  candDelete:    db.prepare('DELETE FROM candidates WHERE id = ?'),
  // devices
  devByUid:      db.prepare('SELECT * FROM devices WHERE device_uid = ?'),
  devById:       db.prepare('SELECT * FROM devices WHERE id = ?'),
  devByCand:     db.prepare('SELECT * FROM devices WHERE candidate_id = ?'),
  devAll:        db.prepare(`SELECT d.*, (strftime('%s','now') - strftime('%s', d.last_seen_at)) AS seen_ago FROM devices d ORDER BY d.id`),
  devInsert:     db.prepare("INSERT INTO devices (device_uid, device_name, model, app_version, last_seen_at) VALUES (?, ?, ?, ?, datetime('now'))"),
  devReRegister: db.prepare("UPDATE devices SET device_name = ?, model = ?, app_version = ?, last_seen_at = datetime('now') WHERE id = ?"),
  devSeen:       db.prepare("UPDATE devices SET last_seen_at = datetime('now') WHERE id = ?"),
  devAssign:     db.prepare('UPDATE devices SET candidate_id = ? WHERE id = ?'),
  devRename:     db.prepare('UPDATE devices SET device_name = ? WHERE id = ?'),
  devDelete:     db.prepare('DELETE FROM devices WHERE id = ?'),
  // sessions
  sessActive:    db.prepare("SELECT * FROM device_sessions WHERE device_id = ? AND status = 'ACTIVE'"),
  sessById:      db.prepare('SELECT * FROM device_sessions WHERE id = ?'),
  sessInsert:    db.prepare('INSERT INTO device_sessions (device_id, candidate_id, language) VALUES (?, ?, ?)'),
  sessEnd:       db.prepare(`UPDATE device_sessions SET status = 'ENDED', ended_at = datetime('now'), end_reason = ?,
                             duration_sec = CAST((julianday('now') - julianday(started_at)) * 86400 AS INTEGER)
                             WHERE id = ? AND status = 'ACTIVE'`),
  sessAllActive: db.prepare("SELECT * FROM device_sessions WHERE status = 'ACTIVE'"),
  // v0.21: end a session at a given time (the phone's last contact), not "now"
  sessEndAt:     db.prepare(`UPDATE device_sessions SET status = 'ENDED', ended_at = ?, end_reason = ?,
                             duration_sec = MAX(0, CAST((julianday(?) - julianday(started_at)) * 86400 AS INTEGER))
                             WHERE id = ? AND status = 'ACTIVE'`),
  staleActive:   db.prepare(`SELECT s.id, s.started_at, d.device_name, d.last_seen_at,
                               (strftime('%s','now') - strftime('%s', COALESCE(d.last_seen_at, s.started_at))) AS seen_ago
                             FROM device_sessions s JOIN devices d ON d.id = s.device_id WHERE s.status = 'ACTIVE'`),
  sessDetail:    db.prepare(`SELECT s.*, d.device_name, d.device_uid, c.name AS candidate_name, c.mobile AS candidate_mobile, c.exam_date,
                               (SELECT COUNT(*) FROM session_lines l WHERE l.session_id = s.id) AS line_count,
                               (SELECT COUNT(*) FROM session_audio a WHERE a.session_id = s.id) AS audio_count,
                               (SELECT COALESCE(SUM(bytes),0) FROM session_audio a WHERE a.session_id = s.id) AS audio_bytes,
                               (SELECT COUNT(*) FROM session_audio_tr a WHERE a.session_id = s.id) AS audio_tr_count,
                               (SELECT COALESCE(SUM(bytes),0) FROM session_audio_tr a WHERE a.session_id = s.id) AS audio_tr_bytes,
                               (SELECT AVG(l.tts_ms - l.src_end_ms) FROM session_lines l WHERE l.session_id = s.id
                                  AND l.tts_ms IS NOT NULL AND l.src_end_ms IS NOT NULL) AS avg_end_voice_ms
                             FROM device_sessions s JOIN devices d ON d.id = s.device_id
                             LEFT JOIN candidates c ON c.id = s.candidate_id WHERE s.id = ?`),
  sessDelete:    db.prepare('DELETE FROM device_sessions WHERE id = ?'),
  sessIdsByDev:  db.prepare('SELECT id FROM device_sessions WHERE device_id = ?'),
  // translated text
  lineInsert:    db.prepare(`INSERT OR IGNORE INTO session_lines (session_id, client_id, english, translated, spoken_at,
                             english_raw, src_start_ms, src_end_ms, asr_ms, tr_ms, tts_ms, in_db, clip_pct, tr_engine) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`),
  lineCount:     db.prepare('SELECT COUNT(*) AS n FROM session_lines WHERE session_id = ?'),
  linePage:      db.prepare(`SELECT id, english, english_raw, translated, spoken_at, src_start_ms, src_end_ms, asr_ms, tr_ms, tts_ms, in_db, clip_pct, tr_engine
                             FROM session_lines WHERE session_id = ? ORDER BY spoken_at, id LIMIT ? OFFSET ?`),
  lineAll:       db.prepare(`SELECT english, english_raw, translated, spoken_at, src_start_ms, src_end_ms, asr_ms, tr_ms, tts_ms, in_db, clip_pct, tr_engine
                             FROM session_lines WHERE session_id = ? ORDER BY spoken_at, id`),
  lineTimes:     db.prepare('SELECT src_start_ms, src_end_ms, asr_ms, tr_ms, tts_ms, in_db, clip_pct FROM session_lines WHERE session_id = ? ORDER BY spoken_at, id'),
  sessMeta:      db.prepare(`UPDATE device_sessions SET asr_model = COALESCE(?, asr_model), app_version = COALESCE(?, app_version),
                             tts_voice = COALESCE(?, tts_voice) WHERE id = ?`),
  sessDelay:     db.prepare('UPDATE device_sessions SET machine_delay_ms = ? WHERE id = ?'),
  // v0.19
  sessSeen:      db.prepare("UPDATE device_sessions SET seen_at = datetime('now') WHERE id = ? AND seen_at IS NULL"),
  sessWait:      db.prepare('UPDATE device_sessions SET wait_reason = ? WHERE id = ?'),
  // glossary
  glossAll:      db.prepare('SELECT * FROM glossary ORDER BY english COLLATE NOCASE, language, id'),
  glossById:     db.prepare('SELECT * FROM glossary WHERE id = ?'),
  glossInsert:   db.prepare('INSERT INTO glossary (english, heard, language, translation) VALUES (?, ?, ?, ?)'),
  glossUpdate:   db.prepare("UPDATE glossary SET english = ?, heard = ?, language = ?, translation = ?, updated_at = datetime('now') WHERE id = ?"),
  glossDelete:   db.prepare('DELETE FROM glossary WHERE id = ?'),
  glossRev:      db.prepare("SELECT COUNT(*) AS n, COALESCE(SUM(id), 0) AS s, COALESCE(MAX(COALESCE(updated_at, created_at)), '') AS m FROM glossary"),
  // audio
  audioUpsert:   db.prepare(`INSERT INTO session_audio (session_id, part, file_name, bytes, duration_ms) VALUES (?, ?, ?, ?, ?)
                             ON CONFLICT(session_id, part) DO UPDATE SET file_name = excluded.file_name, bytes = excluded.bytes,
                             duration_ms = excluded.duration_ms, created_at = datetime('now')`),
  audioBySess:   db.prepare('SELECT part, file_name, bytes, duration_ms, created_at FROM session_audio WHERE session_id = ? ORDER BY part'),
  audioOne:      db.prepare('SELECT * FROM session_audio WHERE session_id = ? AND part = ?'),
  // v0.20: translated voice, made by the phone after the session, cut at the same moments as the English parts
  audioTrUpsert: db.prepare(`INSERT INTO session_audio_tr (session_id, part, file_name, bytes, duration_ms) VALUES (?, ?, ?, ?, ?)
                             ON CONFLICT(session_id, part) DO UPDATE SET file_name = excluded.file_name, bytes = excluded.bytes,
                             duration_ms = excluded.duration_ms, created_at = datetime('now')`),
  audioTrBySess: db.prepare('SELECT part, file_name, bytes, duration_ms, created_at FROM session_audio_tr WHERE session_id = ? ORDER BY part'),
  audioTrOne:    db.prepare('SELECT * FROM session_audio_tr WHERE session_id = ? AND part = ?'),
};

// ---------------------------------------------------------------- validation
class ApiError extends Error {
  constructor(status, code, message, fields) { super(message); this.status = status; this.code = code; this.fields = fields; }
}

function vName(raw) {
  const n = String(raw ?? '').trim().replace(/\s+/g, ' ');
  if (!n) return { error: 'Name is required' };
  if (n.length < 2 || n.length > 50) return { error: 'Name must be 2 to 50 characters' };
  if (!/^\p{L}[\p{L}\p{M} .']*$/u.test(n)) return { error: 'Only letters, spaces, dot and apostrophe allowed' };
  return { value: n };
}
function vMobile(raw) {
  let m = String(raw ?? '').replace(/[\s-]/g, '');
  if (!m) return { error: 'Mobile number is required' };
  if (m.startsWith('+91')) m = m.slice(3);
  else if (m.length === 12 && m.startsWith('91')) m = m.slice(2);
  else if (m.length === 11 && m.startsWith('0')) m = m.slice(1);
  if (!/^\d+$/.test(m)) return { error: 'Digits only' };
  if (m.length !== 10) return { error: 'Mobile number must be 10 digits' };
  if (!/^[6-9]/.test(m)) return { error: 'Must start with 6, 7, 8 or 9' };
  if (/^(\d)\1{9}$/.test(m)) return { error: 'Enter a valid mobile number' };
  return { value: m };
}
function vDate(raw) {
  const d = String(raw ?? '').trim();
  if (!/^\d{4}-\d{2}-\d{2}$/.test(d)) return { error: 'Exam date is required (YYYY-MM-DD)' };
  const t = new Date(d + 'T00:00:00Z');
  if (isNaN(t) || t.toISOString().slice(0, 10) !== d) return { error: 'Invalid date' };
  return { value: d };
}
function vLang(raw) {
  const l = String(raw ?? '').toLowerCase();
  return LANGUAGES[l] ? { value: l } : { error: `Language must be one of: ${Object.values(LANGUAGES).join(', ')}` };
}
function vDeviceName(raw) {
  const n = String(raw ?? '').trim().replace(/\s+/g, ' ');
  if (!n) return { error: 'Device name is required' };
  if (n.length > 60) return { error: 'Device name max 60 characters' };
  return { value: n };
}
function collect(checks) {
  const fields = {}; const values = {};
  for (const [k, r] of Object.entries(checks)) { if (r.error) fields[k] = r.error; else values[k] = r.value; }
  if (Object.keys(fields).length) throw new ApiError(422, 'VALIDATION_ERROR', Object.values(fields)[0], fields);
  return values;
}
const intId = (v) => { const n = Number(v); if (!Number.isInteger(n) || n <= 0) throw new ApiError(400, 'BAD_ID', 'Invalid id'); return n; };

// ---------------------------------------------------------------- shaping
const pubCandidate = (c) => c ? ({
  id: c.id, name: c.name, mobile: c.mobile, exam_date: c.exam_date,
  language: c.language, language_name: LANGUAGES[c.language] || c.language,
}) : null;
const pubSession = (s) => s ? ({
  id: s.id, language: s.language, language_name: LANGUAGES[s.language] || s.language, status: s.status,
  started_at: s.started_at, ended_at: s.ended_at, end_reason: s.end_reason, duration_sec: s.duration_sec,
}) : null;
function pubDevice(d, withDetails = true) {
  if (!d) return null;
  const seenAgo = d.seen_ago ?? null;
  const out = {
    id: d.id, device_uid: d.device_uid, device_name: d.device_name, model: d.model, app_version: d.app_version,
    registered_at: d.registered_at, last_seen_at: d.last_seen_at,
    online: seenAgo !== null && seenAgo <= ONLINE_SECONDS,
    seen_ago: seenAgo,
  };
  // v0.16: what the phone said about its audio input in its last poll (only while it is translating)
  const inp = deviceInput.get(d.id);
  out.input = inp && Date.now() - inp.at < ONLINE_SECONDS * 1000 ? { state: inp.state, db: inp.db } : null;
  // v0.19: session started but the phone is not translating — why (app 0.19+)
  const w = deviceWait.get(d.id);
  out.wait = w && Date.now() - w.at < ONLINE_SECONDS * 1000 ? { code: w.code, text: WAIT_REASONS[w.code] } : null;
  // v0.21: language models on the phone ({ hi: '1', ar: 'd' }) and whether it translates online as a fallback now
  const m = deviceModels.get(d.id);
  out.models = m && Date.now() - m.at < ONLINE_SECONDS * 1000 ? m.models : null;
  out.fallback = !!(m && m.fallback && Date.now() - m.at < ONLINE_SECONDS * 1000);
  if (withDetails) {
    out.candidate = d.candidate_id ? pubCandidate(q.candById.get(d.candidate_id)) : null;
    out.session = pubSession(q.sessActive.get(d.id));
  }
  return out;
}

/** v0.16: device id -> { state, db, at } from the status poll. In memory only: it is live information. */
const deviceInput = new Map();
const INPUT_STATES = ['ok', 'silent', 'zero', 'nousb', 'closed', 'clip', 'paused', 'weak'];   // weak: v0.21, speech heard but very low   // paused: v0.21, not on USB card   // clip: v0.17, desktop volume too high
/**
 * v0.19: a session is ACTIVE but the phone is not translating — the phone says why in its status poll (?wait=code).
 * Session #78 ran 2 min 40 s like that and left nothing behind. device id -> { code, at }; the last reason is also
 * kept on the session row, so it is still known after the session ended.
 */
const deviceWait = new Map();
/** v0.21: device id -> { models: { hi: '1' | 'd' | 'f' | '0' }, fallback, at } from the status poll (app 0.21+). */
const deviceModels = new Map();
const WAIT_REASONS = {
  lang_unknown: 'the APK on the phone does not know this language — install the newest APK',
  input_test: 'INPUT TEST was running on the phone',
  lang_loading: 'the phone was switching to the session language',
  mic_permission: 'MICROPHONE PERMISSION is not allowed on the phone — tap Allow on the phone',
  speech_model: 'the English speech model was still unpacking / loading (first start of a new APK, slow phone)',
  speech_model_failed: 'the English speech model FAILED to load — free storage on the phone, reinstall the APK',
  tr_model: 'the translation model of this language was still DOWNLOADING (first time on this phone: ~30 MB, needs internet + Google Play services)',
  tr_model_failed: 'the translation model download FAILED — check the phone\'s internet / Google Play services / storage, reopen the app',
  tr_online: 'this language needs ONLINE translation and the server does not offer it (TRANSLATE_PROVIDER) or the phone cannot reach it',
  audio_failed: 'the audio input could not be opened — run INPUT TEST on the phone, then Stop + Start',
  recognizer_failed: 'the speech recognizer could not start on the phone (low memory?) — it tries again every 10 s; close other apps',
};

function getDevice(id) {
  const d = q.devById.get(intId(id));
  if (!d) throw new ApiError(404, 'DEVICE_NOT_FOUND', 'Device not found');
  return d;
}
function getCandidate(id) {
  const c = q.candById.get(intId(id));
  if (!c) throw new ApiError(404, 'CANDIDATE_NOT_FOUND', 'Candidate not found');
  return c;
}
/** v0.21: close sessions whose phone has been silent for OFFLINE_END_MIN minutes (runs every minute). */
function closeOfflineSessions() {
  if (!OFFLINE_END_MIN) return;
  for (const s of q.staleActive.all()) {
    if (s.seen_ago < OFFLINE_END_MIN * 60) continue;
    const at = s.last_seen_at && s.last_seen_at > s.started_at ? s.last_seen_at : s.started_at;
    q.sessEndAt.run(at, 'PHONE_OFFLINE', at, s.id);
    console.log(`${new Date().toISOString()} [session] #${s.id} on ${s.device_name} closed: phone offline ${Math.round(s.seen_ago / 60)} min (ended at its last contact ${at} UTC)`);
  }
}

function endActive(deviceId, reason) {
  const s = q.sessActive.get(deviceId);
  if (!s) return null;
  q.sessEnd.run(reason, s.id);
  return q.sessById.get(s.id);
}
function startOn(device) {
  if (!device.candidate_id) throw new ApiError(409, 'NO_CANDIDATE', `Assign a candidate to "${device.device_name}" first`);
  const cand = q.candById.get(device.candidate_id);
  const active = q.sessActive.get(device.id);
  if (active && active.language === cand.language) return { session: active, resumed: true };
  if (active) q.sessEnd.run('LANGUAGE_CHANGED', active.id);
  const { lastInsertRowid } = q.sessInsert.run(device.id, cand.id, cand.language);
  return { session: q.sessById.get(Number(lastInsertRowid)), resumed: false };
}
function tx(fn) {
  db.exec('BEGIN');
  try { const r = fn(); db.exec('COMMIT'); return r; } catch (e) { db.exec('ROLLBACK'); throw e; }
}
const deviceRow = (id) => q.devAll.all().find((x) => x.id === id);

const sessionDir = (sid) => path.join(AUDIO_DIR, 's' + Number(sid));
const removeSessionFiles = (sid) => { try { fs.rmSync(sessionDir(sid), { recursive: true, force: true }); } catch { /* ignore */ } };

/** Device upload: the session must belong to the device that sends it. */
function deviceSession(ctx) {
  const d = q.devByUid.get(decodeURIComponent(ctx.params.uid));
  if (!d) throw new ApiError(404, 'DEVICE_NOT_REGISTERED', 'Device not registered');
  const s = q.sessById.get(intId(ctx.params.sid));
  if (!s || s.device_id !== d.id) throw new ApiError(404, 'SESSION_NOT_FOUND', 'Session not found for this device');
  return { device: d, session: s };
}

/** Phone time (ISO or epoch ms) -> 'YYYY-MM-DD HH:MM:SS' UTC, same format as SQLite datetime('now'). */
function sqlTime(raw) {
  const t = typeof raw === 'number' ? new Date(raw) : new Date(String(raw ?? ''));
  return (isNaN(t) ? new Date() : t).toISOString().slice(0, 19).replace('T', ' ');
}

const pageArgs = (query, def = 20, max = 200) => {
  const per = Math.min(Math.max(parseInt(query.get('per_page'), 10) || def, 1), max);
  const page = Math.max(parseInt(query.get('page'), 10) || 1, 1);
  return { page, per, offset: (page - 1) * per };
};
const pageInfo = (page, per, total) => ({ page, per_page: per, total, pages: Math.max(1, Math.ceil(total / per)) });

const adminSession = (s) => ({
  ...pubSession(s), device_id: s.device_id, device_name: s.device_name, candidate_id: s.candidate_id,
  candidate_name: s.candidate_name, candidate_mobile: s.candidate_mobile, exam_date: s.exam_date,
  line_count: s.line_count ?? 0, audio_count: s.audio_count ?? 0, audio_bytes: s.audio_bytes ?? 0,
  audio_tr_count: s.audio_tr_count ?? 0, audio_tr_bytes: s.audio_tr_bytes ?? 0,
  avg_end_voice_ms: s.avg_end_voice_ms == null ? null : Math.round(s.avg_end_voice_ms),
  machine_delay_ms: s.machine_delay_ms ?? null, asr_model: s.asr_model ?? null, app_version: s.app_version ?? null,
  tts_voice: s.tts_voice ?? null,
  seen_at: s.seen_at ?? null, wait_reason: s.wait_reason ?? null, wait_text: WAIT_REASONS[s.wait_reason] ?? null,
});

// ---------------------------------------------------------------- latency (v0.10)
/** Epoch ms from the phone, or null. Sane range only (2020 .. 2100). */
const epochMs = (v) => { const n = Number(v); return Number.isFinite(n) && n > 1.5e12 && n < 4.1e12 ? Math.round(n) : null; };
const num = (v, lo, hi) => { if (v == null || v === '') return null; const n = Number(v); return Number.isFinite(n) && n >= lo && n <= hi ? n : null; };
const diff = (a, b) => (a != null && b != null ? a - b : null);

/**
 * Per sentence: T3−T2 (end→voice), T3−T1 (start→voice) and where the time went
 * (ASR wait = Vosk final − T2, translate, TTS start). `clipStart` marks the first sentence of a source clip
 * (silence > CLIP_GAP_MS before it): for that sentence T3−T0 = machine delay (T1−T0) + T3−T1.
 */
function lineLatency(l, prevEnd, machineDelay) {
  const clipStart = l.src_start_ms != null && (prevEnd == null || l.src_start_ms - prevEnd > CLIP_GAP_MS);
  const startToVoice = diff(l.tts_ms, l.src_start_ms);
  return {
    end_to_voice_ms: diff(l.tts_ms, l.src_end_ms),
    start_to_voice_ms: startToVoice,
    asr_wait_ms: diff(l.asr_ms, l.src_end_ms),
    translate_ms: diff(l.tr_ms, l.asr_ms),
    tts_start_ms: diff(l.tts_ms, l.tr_ms),
    source_ms: diff(l.src_end_ms, l.src_start_ms),
    clip_start: clipStart,
    click_to_voice_ms: clipStart && machineDelay != null && startToVoice != null ? machineDelay + startToVoice : null,
  };
}

function stats(arr) {
  const v = arr.filter((x) => x != null).sort((a, b) => a - b);
  if (!v.length) return null;
  const pct = (p) => v[Math.min(v.length - 1, Math.ceil((p / 100) * v.length) - 1)];
  return { n: v.length, avg: Math.round(v.reduce((a, b) => a + b, 0) / v.length), p50: pct(50), p90: pct(90), min: v[0], max: v[v.length - 1] };
}

const CLIP_WARN_PCT = 0.5;      // a sentence with more clipped speech samples than this is marked in the admin panel
function inputStats(rows) {
  const lv = rows.map((r) => r.in_db).filter((x) => x != null);
  const cl = rows.map((r) => r.clip_pct).filter((x) => x != null);
  if (!lv.length && !cl.length) return null;
  return {
    lines: Math.max(lv.length, cl.length),
    level_avg_db: lv.length ? Math.round((lv.reduce((a, b) => a + b, 0) / lv.length) * 10) / 10 : null,
    clipped_lines: cl.filter((x) => x >= CLIP_WARN_PCT).length,
    weak_lines: lv.filter((x) => x < -40).length,
    clip_warn_pct: CLIP_WARN_PCT,
  };
}

function sessionLatency(s) {
  const rows = q.lineTimes.all(s.id);
  let prevEnd = null; const all = [];
  for (const r of rows) { all.push(lineLatency(r, prevEnd, s.machine_delay_ms)); if (r.src_end_ms != null) prevEnd = r.src_end_ms; }
  const col = (k) => all.map((x) => x[k]);
  const clipFirst = all.filter((x) => x.clip_start);
  return {
    lines_timed: all.filter((x) => x.end_to_voice_ms != null).length,
    clips: clipFirst.length,
    clip_gap_ms: CLIP_GAP_MS,
    machine_delay_ms: s.machine_delay_ms ?? null,
    end_to_voice: stats(col('end_to_voice_ms')),
    start_to_voice: stats(col('start_to_voice_ms')),
    clip_start_to_voice: stats(clipFirst.map((x) => x.start_to_voice_ms)),
    click_to_voice: stats(clipFirst.map((x) => x.click_to_voice_ms)),
    asr_wait: stats(col('asr_wait_ms')),
    translate: stats(col('translate_ms')),
    tts_start: stats(col('tts_start_ms')),
    // v0.11 input quality (raw audio before the phone's gain): speech level + clipping (desktop volume too high)
    input: inputStats(rows),
  };
}

/** Lines in order with their latency; prevEnd = src_end of the sentence before the first row. */
function withLatency(rows, prevEnd, machineDelay) {
  return rows.map((l) => {
    const out = { ...l, ...lineLatency(l, prevEnd, machineDelay) };
    if (l.src_end_ms != null) prevEnd = l.src_end_ms;
    return out;
  });
}

const isoMs = (ms) => (ms == null ? '' : new Date(ms).toISOString().replace('T', ' ').replace('Z', ''));
const sec = (ms) => (ms == null ? '' : (ms / 1000).toFixed(2));

// ---------------------------------------------------------------- glossary (v0.10)
function vGlossary(b) {
  const english = String(b.english ?? '').trim().replace(/\s+/g, ' ');
  const heardList = String(b.heard ?? '').split(',').map((x) => x.trim().replace(/\s+/g, ' ').toLowerCase()).filter(Boolean);
  const language = String(b.language ?? '').toLowerCase() || null;
  const translation = String(b.translation ?? '').trim().replace(/\s+/g, ' ') || null;
  const fields = {};
  if (!english) fields.english = 'Correct English word / name is required';
  else if (english.length > 100) fields.english = 'Max 100 characters';
  if (heardList.length > 10) fields.heard = 'Max 10 variants';
  else if (heardList.some((h) => h.length > 60)) fields.heard = 'Each variant max 60 characters';
  else if (heardList.some((h) => h === english.toLowerCase())) fields.heard = 'Same as the correct word';
  if (language && !LANGUAGES[language]) fields.language = 'Unknown language';
  if (translation && !language) fields.language = 'Pick the language of the fixed translation';
  if (language && !translation) fields.translation = 'Enter the fixed translation (or choose no language)';
  if (translation && translation.length > 200) fields.translation = 'Max 200 characters';
  if (!heardList.length && !translation) fields.heard = 'Add a mis-hearing, a fixed translation, or both';
  if (Object.keys(fields).length) throw new ApiError(422, 'VALIDATION_ERROR', Object.values(fields)[0], fields);
  return { english, heard: heardList.length ? heardList.join(', ') : null, language: translation ? language : null, translation };
}
const pubGloss = (g) => ({
  id: g.id, english: g.english, heard: g.heard ? g.heard.split(',').map((x) => x.trim()).filter(Boolean) : [],
  language: g.language, language_name: g.language ? LANGUAGES[g.language] || g.language : null, translation: g.translation,
  updated_at: g.updated_at || g.created_at,
});
// changes on every glossary write (and on server restart) -> phones refetch the list
const BOOT = Date.now().toString(36);
let glossaryWrites = 0;
const glossaryRev = () => { const r = q.glossRev.get(); return `${BOOT}.${glossaryWrites}.${r.n}.${r.s}.${r.m}`; };

// ---------------------------------------------------------------- online translation (v0.14)
// Used for languages the phone cannot translate itself (Malayalam), and for any language listed in
// TRANSLATE_ONLINE_LANGS (the phone then falls back to its own ML Kit model if the server call fails).
//   TRANSLATE_PROVIDER = auto | google | azure | mymemory | off        (auto: google if a key is set, else azure, else mymemory)
//   GOOGLE_TRANSLATE_API_KEY                         Google Cloud Translation (Basic v2) API key
//   AZURE_TRANSLATOR_KEY + AZURE_TRANSLATOR_REGION   Azure AI Translator
//   MYMEMORY_EMAIL                                   optional; MyMemory free service: DEMO ONLY — about 5,000 characters/day
//                                                    without an email, 50,000 with one. An exam hour is ~50,000 characters.
//   TRANSLATE_ONLINE_LANGS = ml,ur | all             extra languages to translate online (default: only Malayalam)
//   TRANSLATE_FALLBACK     = 1 | 0                   v0.21: translate ANY language online while the phone's own model is
//                                                    not downloaded yet (session #166: Arabic model stuck 950 s). Default 1.
//   TRANSLATE_TIMEOUT_MS   = 3500
const TR_TIMEOUT_MS = Math.min(Math.max(Number(process.env.TRANSLATE_TIMEOUT_MS || 3500) || 3500, 500), 10000);
const TR_MAX_CHARS = 1000;
const TR_PROVIDER = (() => {
  const p = String(process.env.TRANSLATE_PROVIDER || 'auto').trim().toLowerCase();
  if (p === 'off' || p === 'none') return null;
  if (['google', 'azure', 'mymemory'].includes(p)) return p;
  if (process.env.GOOGLE_TRANSLATE_API_KEY) return 'google';
  if (process.env.AZURE_TRANSLATOR_KEY) return 'azure';
  return 'mymemory';
})();
const ONLINE_LANGUAGES = (() => {
  if (!TR_PROVIDER) return [];
  const raw = String(process.env.TRANSLATE_ONLINE_LANGS || '').trim().toLowerCase();
  const extra = raw === 'all' ? Object.keys(LANGUAGES) : raw.split(/[\s,]+/).filter((l) => LANGUAGES[l]);
  return [...new Set([...ONLINE_ONLY_LANGUAGES, ...extra])];
})();
// v0.21: languages the phone may send with fallback=true (its ML Kit model is still downloading / failed)
const FALLBACK_LANGUAGES = TR_PROVIDER && process.env.TRANSLATE_FALLBACK !== '0'
  ? Object.keys(LANGUAGES).filter((l) => !ONLINE_LANGUAGES.includes(l)) : [];
const TR_URL = {
  google: process.env.GOOGLE_TRANSLATE_URL || 'https://translation.googleapis.com/language/translate/v2',
  azure: process.env.AZURE_TRANSLATOR_URL || 'https://api.cognitive.microsofttranslator.com/translate',
  mymemory: process.env.MYMEMORY_URL || 'https://api.mymemory.translated.net/get',
};
const TR_CODES = { azure: { tl: 'fil' } };                 // provider language codes that differ from ours
const trCode = (provider, lang) => TR_CODES[provider]?.[lang] || lang;

class TranslateError extends Error { constructor(kind, message) { super(message); this.kind = kind; } }

async function trFetch(url, init) {
  let res;
  try { res = await fetch(url, { ...init, signal: AbortSignal.timeout(TR_TIMEOUT_MS) }); }
  catch (e) { throw new TranslateError(e.name === 'TimeoutError' ? 'TIMEOUT' : 'NETWORK', e.name === 'TimeoutError' ? `no answer in ${TR_TIMEOUT_MS} ms` : `cannot reach the translation service (${e.cause?.code || e.message})`); }
  const text = await res.text();
  let json = null; try { json = JSON.parse(text); } catch { /* not JSON */ }
  if (!res.ok) {
    const msg = json?.error?.message || json?.responseDetails || text.slice(0, 200) || res.statusText;
    const kind = res.status === 429 ? 'QUOTA' : res.status === 401 || res.status === 403 ? 'AUTH' : 'HTTP_' + res.status;
    throw new TranslateError(kind, `HTTP ${res.status}: ${msg}`);
  }
  return json;
}
const unescapeHtml = (t) => String(t).replace(/&#(\d+);/g, (_, d) => String.fromCodePoint(Number(d)))
  .replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');

const TR_PROVIDERS = {
  async google(text, target) {
    const key = process.env.GOOGLE_TRANSLATE_API_KEY;
    if (!key) throw new TranslateError('AUTH', 'GOOGLE_TRANSLATE_API_KEY is not set on the server');
    const j = await trFetch(`${TR_URL.google}?key=${encodeURIComponent(key)}`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ q: text, source: 'en', target: trCode('google', target), format: 'text' }),
    });
    return j?.data?.translations?.[0]?.translatedText;
  },
  async azure(text, target) {
    const key = process.env.AZURE_TRANSLATOR_KEY;
    if (!key) throw new TranslateError('AUTH', 'AZURE_TRANSLATOR_KEY is not set on the server');
    const headers = { 'Content-Type': 'application/json', 'Ocp-Apim-Subscription-Key': key };
    if (process.env.AZURE_TRANSLATOR_REGION) headers['Ocp-Apim-Subscription-Region'] = process.env.AZURE_TRANSLATOR_REGION;
    const j = await trFetch(`${TR_URL.azure}?api-version=3.0&from=en&to=${encodeURIComponent(trCode('azure', target))}`, {
      method: 'POST', headers, body: JSON.stringify([{ Text: text }]),
    });
    return j?.[0]?.translations?.[0]?.text;
  },
  // Free, no key: for DEMOS only (small daily limit, slower, lower quality). One request is limited to 500 bytes.
  async mymemory(text, target) {
    const parts = [];
    let rest = text;
    while (rest.length > 400) { let cut = rest.lastIndexOf(' ', 400); if (cut < 100) cut = 400; parts.push(rest.slice(0, cut)); rest = rest.slice(cut).trim(); }
    if (rest) parts.push(rest);
    const out = [];
    for (const part of parts) {
      const qs = new URLSearchParams({ q: part, langpair: `en|${trCode('mymemory', target)}` });
      if (process.env.MYMEMORY_EMAIL) qs.set('de', process.env.MYMEMORY_EMAIL);
      const j = await trFetch(`${TR_URL.mymemory}?${qs}`, { method: 'GET' });
      const t = j?.responseData?.translatedText;
      // when the daily limit is used up the service answers 200 with a WARNING text instead of a translation
      if (Number(j?.responseStatus) === 429 || j?.quotaFinished === true || /^MYMEMORY WARNING/i.test(String(t || '')))
        throw new TranslateError('QUOTA', 'MyMemory free daily limit is used up — set GOOGLE_TRANSLATE_API_KEY (or Azure) on the server');
      if (Number(j?.responseStatus) !== 200 || !t) throw new TranslateError('BAD_REPLY', `MyMemory: ${j?.responseDetails || 'no translation'}`);
      // v0.18: MyMemory answers from other people's stored translations, some with stray symbols
      // (session #65: "Refund." -> "റീഫണ്ട് %"). A symbol that is not in the English is removed.
      let clean = unescapeHtml(t);
      for (const sym of ['%', '#', '*', '_', '|', '<', '>', '&']) if (!part.includes(sym)) clean = clean.split(sym).join('');   // v0.24: '&' ("B. & വേഗത:")
      clean = oneWordAnswer(part, clean);
      out.push(clean.replace(/\s+/g, ' ').trim());
    }
    return out.join(' ');
  },
};

/**
 * v0.22 (session #169): for ONE English word MyMemory answers with a dictionary list — "Want." -> "احتياج، ضيق، نقص،
 * حاجة، عوز" (5 synonyms), and the candidate heard all five. A one-word input whose answer is a list of 3+ short
 * items keeps the first item only.
 */
function oneWordAnswer(english, translated) {
  const words = english.replace(/[^\p{L}\p{N}' ]/gu, ' ').trim().split(/\s+/).filter(Boolean);
  if (words.length !== 1) return translated;
  const items = translated.split(/\s*[،,;؛、]\s*/).map((x) => x.trim()).filter(Boolean);
  if (items.length < 3 || items.some((x) => x.split(/\s+/).length > 3)) return translated;
  const end = /[.?!؟。]$/.test(english.trim()) ? english.trim().slice(-1).replace('?', /[\u0600-\u06ff]/.test(items[0]) ? '؟' : '?') : '';
  return items[0].replace(/[.?!؟。]+$/, '') + end;
}

const trCache = new Map();                       // "<lang>\n<text>" -> translation (many phones hear the same sentence)
const trFlying = new Map();                      // same key -> request in progress
const trStats = { ok: 0, cached: 0, failed: 0, chars: 0, last_ok_at: null, last_error: null, last_error_at: null };
const TR_CACHE_MAX = 5000;

async function translateOnline(text, target) {
  if (!TR_PROVIDER) throw new TranslateError('OFF', 'Online translation is switched off on the server (TRANSLATE_PROVIDER)');
  const key = target + '\n' + text;
  const hit = trCache.get(key);
  if (hit !== undefined) { trStats.cached++; return { translated: hit, cached: true }; }
  let flying = trFlying.get(key);
  if (!flying) {
    flying = TR_PROVIDERS[TR_PROVIDER](text, target).then((t) => {
      const clean = String(t ?? '').trim();
      if (!clean) throw new TranslateError('BAD_REPLY', 'The translation service returned no text');
      if (!inTargetScript(clean, target)) throw new TranslateError('NOT_TRANSLATED', `answer is not in ${LANGUAGES[target] || target}: "${clean.slice(0, 60)}"`);
      return clean;
    }).finally(() => trFlying.delete(key));
    trFlying.set(key, flying);
    flying.then((t) => {
      trStats.ok++; trStats.chars += text.length; trStats.last_ok_at = new Date().toISOString();
      if (trCache.size >= TR_CACHE_MAX) trCache.delete(trCache.keys().next().value);
      trCache.set(key, t);
    }, (e) => {
      trStats.failed++; trStats.last_error = `${e.kind || 'ERROR'}: ${e.message}`; trStats.last_error_at = new Date().toISOString();
      console.error(`[translate] ${TR_PROVIDER} -> ${target} failed: ${trStats.last_error}`);
    });
  }
  return { translated: await flying, cached: false };
}

/**
 * v0.24 (session #175, Malayalam via MyMemory): "Boy." -> "The name of the female child voice", "Sides." -> "SIDES" —
 * answers from other people's stored "translations" that are not in the target language at all; the Malayalam voice
 * read English nonsense. For a language with its own script, an answer without a single letter of that script is
 * refused (not cached). Tagalog uses Latin letters: not checked.
 */
const TARGET_SCRIPT = { hi: /[\u0900-\u097f]/, ml: /[\u0d00-\u0d7f]/, ar: /[\u0600-\u06ff]/, ur: /[\u0600-\u06ff]/, ja: /[\u3040-\u30ff\u4e00-\u9fff]/ };
function inTargetScript(text, target) {
  const re = TARGET_SCRIPT[target];
  return !re || re.test(text);
}

/** Shared by the device and the admin test route. */
async function translateRequest(body) {
  const target = String(body.target ?? '').toLowerCase();
  const text = String(body.text ?? '').trim().replace(/\s+/g, ' ');
  if (!LANGUAGES[target]) throw new ApiError(422, 'VALIDATION_ERROR', 'Unknown target language', { target: 'Unknown language' });
  if (!text) throw new ApiError(422, 'VALIDATION_ERROR', 'Text is required', { text: 'Required' });
  if (text.length > TR_MAX_CHARS) throw new ApiError(422, 'VALIDATION_ERROR', `Text max ${TR_MAX_CHARS} characters`, { text: 'Too long' });
  if (!TR_PROVIDER) throw new ApiError(503, 'TRANSLATE_OFF', 'Online translation is switched off on the server (TRANSLATE_PROVIDER)');
  const started = Date.now();
  try {
    const r = await translateOnline(text, target);
    return { translated: r.translated, provider: TR_PROVIDER, cached: r.cached, ms: Date.now() - started };
  } catch (e) {
    // v0.24: NOT_TRANSLATED is a bad answer for one line, not a server failure (the phone stays quiet for that line)
    if (e instanceof TranslateError && e.kind === 'NOT_TRANSLATED') throw new ApiError(422, 'NOT_TRANSLATED', e.message);
    if (e instanceof TranslateError) throw new ApiError(502, 'TRANSLATE_' + e.kind, `Online translation failed — ${e.message}`);
    throw e;
  }
}

const translateInfo = () => ({
  provider: TR_PROVIDER, languages: ONLINE_LANGUAGES, online_only: ONLINE_ONLY_LANGUAGES, fallback_languages: FALLBACK_LANGUAGES,
  demo: TR_PROVIDER === 'mymemory', stats: trStats,
});

// ---------------------------------------------------------------- routes
const routes = [];
const route = (method, pattern, handler, opts = {}) => {
  const keys = [];
  const re = new RegExp('^' + pattern.replace(/\./g, '\\.').replace(/:(\w+)/g, (_, k) => { keys.push(k); return '([^/]+)'; }) + '/?$');
  routes.push({ method, re, keys, handler, opts });
};

route('GET', '/api/health', () => ({ status: 'ok', time: new Date().toISOString() }));

// ======== Device (Android app) ========
route('POST', '/api/device/register', (ctx) => {
  const uid = String(ctx.body.device_uid || '').trim();
  if (!/^[A-Za-z0-9._:-]{4,64}$/.test(uid)) throw new ApiError(422, 'VALIDATION_ERROR', 'Invalid device_uid', { device_uid: 'Invalid' });
  const { device_name } = collect({ device_name: vDeviceName(ctx.body.device_name) });
  const model = String(ctx.body.model || '').slice(0, 120);
  const appVersion = String(ctx.body.app_version || '').slice(0, 20);
  const existing = q.devByUid.get(uid);
  if (existing) {
    q.devReRegister.run(device_name, model, appVersion, existing.id);
    return { message: 'Device already registered (updated)', new_device: false, device: pubDevice(deviceRow(existing.id)) };
  }
  const { lastInsertRowid } = q.devInsert.run(uid, device_name, model, appVersion);
  return { _status: 201, message: 'Device registered', new_device: true, device: pubDevice(deviceRow(Number(lastInsertRowid))) };
});

route('GET', '/api/device/:uid/status', (ctx) => {
  const d = q.devByUid.get(decodeURIComponent(ctx.params.uid));
  if (!d) throw new ApiError(404, 'DEVICE_NOT_REGISTERED', 'Device not registered');
  q.devSeen.run(d.id);
  const inState = String(ctx.query.get('in') || '');
  if (INPUT_STATES.includes(inState)) {
    const db = Number(ctx.query.get('db'));
    const prev = deviceInput.get(d.id);
    if (prev?.state !== inState && (inState !== 'ok' || prev)) console.log(`${new Date().toISOString()} [input] ${d.device_name}: ${prev?.state || 'start'} -> ${inState} (${Number.isFinite(db) ? db : '?'} dB)`);
    deviceInput.set(d.id, { state: inState, db: Number.isFinite(db) ? Math.round(db) : null, at: Date.now() });
  } else deviceInput.delete(d.id);
  // v0.21: models on the phone ("hi:1,tl:1,ar:d") + online fallback in use
  const mRaw = String(ctx.query.get('m') || '');
  if (mRaw) {
    const models = {};
    for (const part of mRaw.split(',')) { const [k, v] = part.split(':'); if (LANGUAGES[k] && /^[01df]$/.test(v || '')) models[k] = v; }
    const fallback = ctx.query.get('tr') === 'fallback';
    const prev = deviceModels.get(d.id);
    if (fallback && !prev?.fallback) console.log(`${new Date().toISOString()} [translate] ${d.device_name}: phone model not ready — translating ONLINE (fallback)`);
    deviceModels.set(d.id, { models, fallback, at: Date.now() });
  }
  // v0.19: the phone has SEEN its active session (first poll after START), and why it is not translating yet
  const active = q.sessActive.get(d.id);
  const wait = String(ctx.query.get('wait') || '');
  if (active) {
    q.sessSeen.run(active.id);
    const v = String(ctx.query.get('v') || '').slice(0, 20);
    if (v && !active.app_version) q.sessMeta.run(null, v, null, active.id);
  }
  if (active && WAIT_REASONS[wait]) {
    const prev = deviceWait.get(d.id);
    if (prev?.code !== wait) {
      console.log(`${new Date().toISOString()} [wait] ${d.device_name} session #${active.id}: not translating — ${wait}`);
      q.sessWait.run(wait, active.id);
    }
    deviceWait.set(d.id, { code: wait, at: Date.now() });
  } else {
    deviceWait.delete(d.id);
    // the phone is translating now (it reports its input): the earlier waiting reason is solved
    if (active && active.wait_reason && INPUT_STATES.includes(inState)) q.sessWait.run(null, active.id);
  }
  const full = pubDevice(d);
  return {
    device: { id: d.id, device_uid: d.device_uid, device_name: d.device_name },
    candidate: full.candidate, session: full.session, server_time: new Date().toISOString(),
    glossary_rev: glossaryRev(),
    // v0.14: languages this server translates online for the phone, and the offline limit (0 = never stop)
    translate: { provider: TR_PROVIDER, languages: ONLINE_LANGUAGES, fallback_languages: FALLBACK_LANGUAGES },
    offline_stop_sec: OFFLINE_STOP_SEC,
    asr: { pause_cut_ms: PAUSE_CUT_MS, option_labels: OPTION_LABELS, option_join: OPTION_JOIN, require_usb: REQUIRE_USB, echo_guard: ECHO_GUARD, tts_max_lag_sec: TTS_MAX_LAG_SEC },
  };
});

// v0.14: online translation for the phone (Malayalam + TRANSLATE_ONLINE_LANGS). The phone sends one sentence.
route('POST', '/api/device/:uid/translate', async (ctx) => {
  if (!q.devByUid.get(decodeURIComponent(ctx.params.uid))) throw new ApiError(404, 'DEVICE_NOT_REGISTERED', 'Device not registered');
  const target = String(ctx.body.target ?? '').toLowerCase();
  const fallbackOk = ctx.body.fallback === true && FALLBACK_LANGUAGES.includes(target);   // v0.21
  if (TR_PROVIDER && LANGUAGES[target] && !ONLINE_LANGUAGES.includes(target) && !fallbackOk) {
    throw new ApiError(422, 'NOT_ONLINE_LANGUAGE', `${LANGUAGES[target]} is translated on the phone, not by the server (TRANSLATE_ONLINE_LANGS)`);
  }
  return translateRequest(ctx.body);
});

route('GET', '/api/device/:uid/glossary', (ctx) => {
  if (!q.devByUid.get(decodeURIComponent(ctx.params.uid))) throw new ApiError(404, 'DEVICE_NOT_REGISTERED', 'Device not registered');
  return { rev: glossaryRev(), entries: q.glossAll.all().map(pubGloss) };
});

// Translated text from the phone (batched; retries are safe because of client id)
route('POST', '/api/device/:uid/sessions/:sid/lines', (ctx) => {
  const { session } = deviceSession(ctx);
  const lines = Array.isArray(ctx.body.lines) ? ctx.body.lines.slice(0, 200) : [];
  let saved = 0;
  tx(() => {
    for (const l of lines) {
      const id = String(l?.id ?? '').slice(0, 40);
      const english = String(l?.english ?? '').trim().slice(0, 4000);
      if (!id || !english) continue;
      const tr = l.translated == null ? null : String(l.translated).trim().slice(0, 4000) || null;
      const raw = l.english_raw == null ? null : String(l.english_raw).trim().slice(0, 4000) || null;
      const engine = l.tr_engine ? String(l.tr_engine).slice(0, 30) : null;      // 'mlkit' | 'online:<provider>'
      saved += Number(q.lineInsert.run(session.id, id, english, tr, sqlTime(l.at), raw === english ? null : raw,
        epochMs(l.src_start), epochMs(l.src_end), epochMs(l.asr_at), epochMs(l.tr_at), epochMs(l.tts_at),
        num(l.in_db, -100, 0), num(l.clip_pct, 0, 100), engine).changes);
    }
    const asrModel = ctx.body.asr_model ? String(ctx.body.asr_model).slice(0, 60) : null;
    const appVersion = ctx.body.app_version ? String(ctx.body.app_version).slice(0, 20) : null;
    const ttsVoice = ctx.body.tts_voice ? String(ctx.body.tts_voice).slice(0, 60) : null;
    if (asrModel || appVersion || ttsVoice) q.sessMeta.run(asrModel, appVersion, ttsVoice, session.id);
  });
  return { saved, received: lines.length };
}, { bodyLimit: 512 * 1024 });

// Recorded audio part (raw .m4a body). Same part uploaded again = overwritten (safe retry).
// v0.20: kind 'tr' = the translated voice of the same part (file tr-<part>.m4a, table session_audio_tr).
route('POST', '/api/device/:uid/sessions/:sid/audio', (ctx) => saveAudioPart(ctx, 'en'), { raw: true });
route('POST', '/api/device/:uid/sessions/:sid/audio-tr', (ctx) => saveAudioPart(ctx, 'tr'), { raw: true });
async function saveAudioPart(ctx, kind) {
  const { session } = deviceSession(ctx);
  const part = Number(ctx.query.get('part'));
  if (!Number.isSafeInteger(part) || part <= 0) throw new ApiError(422, 'VALIDATION_ERROR', 'part must be a positive integer');
  const durRaw = Number(ctx.query.get('duration_ms'));
  const duration = Number.isFinite(durRaw) && durRaw > 0 ? Math.round(durRaw) : null;
  const declared = Number(ctx.req.headers['content-length'] || 0);
  if (declared > MAX_AUDIO_BYTES) throw new ApiError(413, 'TOO_LARGE', 'Audio part too large');

  const dir = sessionDir(session.id);
  fs.mkdirSync(dir, { recursive: true });
  const fileName = kind === 'tr' ? `tr-${part}.m4a` : `${part}.m4a`;
  const tmp = path.join(dir, `${fileName}.${process.pid}.${Date.now()}.tmp`);
  const bytes = await new Promise((resolve, reject) => {
    let size = 0; let failed = false;
    const out = fs.createWriteStream(tmp);
    const fail = (e) => { if (failed) return; failed = true; out.destroy(); fs.rm(tmp, { force: true }, () => {}); reject(e); };
    ctx.req.on('data', (c) => { size += c.length; if (size > MAX_AUDIO_BYTES) { fail(new ApiError(413, 'TOO_LARGE', 'Audio part too large')); ctx.req.destroy(); } });
    ctx.req.on('error', fail);
    out.on('error', fail);
    out.on('finish', () => { if (!failed) resolve(size); });
    ctx.req.pipe(out);
  });
  if (bytes === 0) { fs.rmSync(tmp, { force: true }); throw new ApiError(422, 'EMPTY', 'Empty audio'); }
  fs.renameSync(tmp, path.join(dir, fileName));
  (kind === 'tr' ? q.audioTrUpsert : q.audioUpsert).run(session.id, part, fileName, bytes, duration);
  return { _status: 201, message: kind === 'tr' ? 'Translated audio saved' : 'Audio saved', part, bytes };
}

// v0.16: diagnostic log of the phone (plain text, sent in pieces). A piece is appended only when its offset is
// exactly the current size of the file, so a piece that is sent twice (lost answer) can never be stored twice.
const sessionLogFile = (sid) => path.join(sessionDir(sid), LOG_FILE);
const logSize = (sid) => { try { return fs.statSync(sessionLogFile(sid)).size; } catch { return 0; } };
route('POST', '/api/device/:uid/sessions/:sid/log', async (ctx) => {
  const { session } = deviceSession(ctx);
  const offset = Number(ctx.query.get('offset'));
  if (!Number.isSafeInteger(offset) || offset < 0) throw new ApiError(422, 'VALIDATION_ERROR', 'offset must be a non-negative integer');
  const chunks = []; let got = 0;
  await new Promise((resolve, reject) => {
    ctx.req.on('data', (c) => { got += c.length; if (got > 1024 * 1024) { reject(new ApiError(413, 'TOO_LARGE', 'Log piece too large')); ctx.req.destroy(); } else chunks.push(c); });
    ctx.req.on('end', resolve);
    ctx.req.on('error', reject);
  });
  // v0.19: the log upload carries app version / speech model / voice — known even if no sentence was ever saved
  const meta = (k, n) => { const v = String(ctx.query.get(k) || '').slice(0, n); return v || null; };
  if (meta('app', 20) || meta('asr', 60) || meta('voice', 60)) q.sessMeta.run(meta('asr', 60), meta('app', 20), meta('voice', 60), session.id);
  const size = logSize(session.id);
  if (offset !== size) throw new ApiError(409, 'LOG_OFFSET', `Log is ${size} bytes on the server`, { size });
  if (size + got > MAX_LOG_BYTES) throw new ApiError(413, 'TOO_LARGE', 'Debug log is full for this session');
  if (got) {
    fs.mkdirSync(sessionDir(session.id), { recursive: true });
    fs.appendFileSync(sessionLogFile(session.id), Buffer.concat(chunks));
  }
  return { size: size + got };
}, { raw: true });

// ======== Admin ========
const candidateList = () => q.candAll.all().map((c) => ({ ...pubCandidate(c), device_id: c.device_id, device_name: c.device_name, created_at: c.created_at }));

route('GET', '/api/admin/overview', () => ({
  languages: LANGUAGES,
  rtl_languages: RTL_LANGUAGES,
  translate: translateInfo(),
  online_seconds: ONLINE_SECONDS,
  offline_end_min: OFFLINE_END_MIN,
  devices: q.devAll.all().map((d) => pubDevice(d)),
  candidates: candidateList(),
}));

route('GET', '/api/admin/candidates', () => ({ candidates: candidateList() }));

// v0.14: try the online translation provider from the admin panel (any language, not only the online ones)
route('POST', '/api/admin/translate-test', (ctx) => translateRequest(ctx.body));

route('POST', '/api/admin/candidates', (ctx) => {
  const v = collect({ name: vName(ctx.body.name), mobile: vMobile(ctx.body.mobile), exam_date: vDate(ctx.body.exam_date), language: vLang(ctx.body.language) });
  if (q.candByMobile.get(v.mobile)) throw new ApiError(409, 'MOBILE_EXISTS', 'A candidate with this mobile already exists', { mobile: 'Already exists' });
  const { lastInsertRowid } = q.candInsert.run(v.name, v.mobile, v.exam_date, v.language);
  return { _status: 201, message: 'Candidate saved', candidate: pubCandidate(q.candById.get(Number(lastInsertRowid))) };
});

route('POST', '/api/admin/candidates/:id/update', (ctx) => {
  const c = getCandidate(ctx.params.id);
  const v = collect({ name: vName(ctx.body.name), mobile: vMobile(ctx.body.mobile), exam_date: vDate(ctx.body.exam_date), language: vLang(ctx.body.language) });
  const other = q.candByMobile.get(v.mobile);
  if (other && other.id !== c.id) throw new ApiError(409, 'MOBILE_EXISTS', 'A candidate with this mobile already exists', { mobile: 'Already exists' });
  q.candUpdate.run(v.name, v.mobile, v.exam_date, v.language, c.id);
  const dev = q.devByCand.get(c.id);
  const note = dev && q.sessActive.get(dev.id) && v.language !== c.language
    ? 'Language changed — press Start again on that device to switch the running session' : undefined;
  return { message: 'Candidate updated', note, candidate: pubCandidate(q.candById.get(c.id)) };
});

route('POST', '/api/admin/candidates/:id/delete', (ctx) => {
  const c = getCandidate(ctx.params.id);
  const dev = q.devByCand.get(c.id);
  if (dev && q.sessActive.get(dev.id)) throw new ApiError(409, 'SESSION_RUNNING', `Stop the session on "${dev.device_name}" first`);
  tx(() => { if (dev) q.devAssign.run(null, dev.id); q.candDelete.run(c.id); });
  return { message: 'Candidate deleted' };
});

route('GET', '/api/admin/devices', () => ({ devices: q.devAll.all().map((d) => pubDevice(d)) }));

route('POST', '/api/admin/devices/:id/assign', (ctx) => {
  const d = getDevice(ctx.params.id);
  const raw = ctx.body.candidate_id;
  const candId = raw === null || raw === '' || raw === undefined ? null : intId(raw);
  if (candId === d.candidate_id) return { message: 'No change', device: pubDevice(deviceRow(d.id)) };
  if (q.sessActive.get(d.id)) throw new ApiError(409, 'SESSION_RUNNING', `Stop the session on "${d.device_name}" before changing the candidate`);
  tx(() => {
    if (candId !== null) {
      getCandidate(candId);
      const other = q.devByCand.get(candId);
      if (other) {
        if (q.sessActive.get(other.id)) throw new ApiError(409, 'SESSION_RUNNING', `Candidate is running on "${other.device_name}" — stop it first`);
        q.devAssign.run(null, other.id);   // move candidate from the other device
      }
    }
    q.devAssign.run(candId, d.id);
  });
  return { message: candId ? 'Candidate assigned' : 'Candidate unassigned', device: pubDevice(deviceRow(d.id)) };
});

route('POST', '/api/admin/devices/:id/rename', (ctx) => {
  const d = getDevice(ctx.params.id);
  const { device_name } = collect({ device_name: vDeviceName(ctx.body.device_name) });
  q.devRename.run(device_name, d.id);
  return { message: 'Device renamed' };
});

route('POST', '/api/admin/devices/:id/delete', (ctx) => {
  const d = getDevice(ctx.params.id);
  const sids = q.sessIdsByDev.all(d.id).map((r) => r.id);
  q.devDelete.run(d.id);                         // sessions, text, audio rows cascade
  sids.forEach(removeSessionFiles);
  return { message: 'Device removed (it registers again when the app opens)' };
});

route('POST', '/api/admin/devices/:id/start', (ctx) => {
  const d = getDevice(ctx.params.id);
  const { session, resumed } = tx(() => startOn(d));
  return { _status: resumed ? 200 : 201, message: resumed ? 'Session already running' : 'Session started', resumed, session: pubSession(session) };
});

route('POST', '/api/admin/devices/:id/stop', (ctx) => {
  const d = getDevice(ctx.params.id);
  const ended = endActive(d.id, 'ADMIN_STOP');
  if (!ended) throw new ApiError(404, 'NO_ACTIVE_SESSION', `No session running on "${d.device_name}"`);
  return { message: 'Session stopped', session: pubSession(ended) };
});

route('POST', '/api/admin/start-all', () => {
  let started = 0, already = 0, skipped = 0;
  tx(() => {
    for (const d of q.devAll.all()) {
      if (!d.candidate_id) { skipped++; continue; }
      const r = startOn(d);
      if (r.resumed) already++; else started++;
    }
  });
  return { message: `Started ${started}, already running ${already}, without candidate ${skipped}`, started, already_running: already, no_candidate: skipped };
});

route('POST', '/api/admin/stop-all', () => {
  const rows = q.sessAllActive.all();
  tx(() => { for (const s of rows) q.sessEnd.run('STOP_ALL', s.id); });
  return { message: `Stopped ${rows.length} session(s)`, stopped: rows.length };
});

route('GET', '/api/admin/sessions', (ctx) => {
  const qs = ctx.query;
  const { page, per, offset } = pageArgs(qs, Number(qs.get('limit')) || 20);
  const where = []; const args = [];
  const optId = (k) => { const v = qs.get(k); return v ? intId(v) : null; };
  const cand = optId('candidate_id'); if (cand) { where.push('s.candidate_id = ?'); args.push(cand); }
  const dev = optId('device_id'); if (dev) { where.push('s.device_id = ?'); args.push(dev); }
  const st = String(qs.get('status') || '').toUpperCase(); if (st === 'ACTIVE' || st === 'ENDED') { where.push('s.status = ?'); args.push(st); }
  const w = where.length ? 'WHERE ' + where.join(' AND ') : '';
  const total = Number(db.prepare(`SELECT COUNT(*) AS n FROM device_sessions s ${w}`).get(...args).n);
  const rows = db.prepare(`SELECT s.*, d.device_name, c.name AS candidate_name, c.mobile AS candidate_mobile, c.exam_date,
      (SELECT COUNT(*) FROM session_lines l WHERE l.session_id = s.id) AS line_count,
      (SELECT COUNT(*) FROM session_audio a WHERE a.session_id = s.id) AS audio_count,
      (SELECT COALESCE(SUM(bytes),0) FROM session_audio a WHERE a.session_id = s.id) AS audio_bytes,
      (SELECT COUNT(*) FROM session_audio_tr a WHERE a.session_id = s.id) AS audio_tr_count,
      (SELECT COALESCE(SUM(bytes),0) FROM session_audio_tr a WHERE a.session_id = s.id) AS audio_tr_bytes,
      (SELECT AVG(l.tts_ms - l.src_end_ms) FROM session_lines l WHERE l.session_id = s.id
         AND l.tts_ms IS NOT NULL AND l.src_end_ms IS NOT NULL) AS avg_end_voice_ms
    FROM device_sessions s JOIN devices d ON d.id = s.device_id LEFT JOIN candidates c ON c.id = s.candidate_id
    ${w} ORDER BY s.id DESC LIMIT ? OFFSET ?`).all(...args, per, offset);
  return { sessions: rows.map(adminSession), pagination: pageInfo(page, per, total) };
});

function getSession(id) {
  const s = q.sessDetail.get(intId(id));
  if (!s) throw new ApiError(404, 'SESSION_NOT_FOUND', 'Session not found');
  return s;
}

route('GET', '/api/admin/sessions/:id', (ctx) => {
  const s = getSession(ctx.params.id);
  return {
    session: adminSession(s),
    debug_log_bytes: logSize(s.id),
    diagnosis: sessionDiagnosis(s),
    latency: sessionLatency(s),
    audio: q.audioBySess.all(s.id).map((a, i) => ({ index: i + 1, part: a.part, bytes: a.bytes, duration_ms: a.duration_ms,
      started_at: sqlTime(Number(a.part)), uploaded_at: a.created_at, url: `/api/admin/sessions/${s.id}/audio/${a.part}` })),
    // v0.20: translated voice (same part keys as `audio` when the English was recorded)
    audio_tr: q.audioTrBySess.all(s.id).map((a) => ({ part: a.part, bytes: a.bytes, duration_ms: a.duration_ms,
      started_at: sqlTime(Number(a.part)), uploaded_at: a.created_at, url: `/api/admin/sessions/${s.id}/audio-tr/${a.part}` })),
  };
});

route('GET', '/api/admin/sessions/:id/lines', (ctx) => {
  const s = getSession(ctx.params.id);
  const { page, per, offset } = pageArgs(ctx.query, 50, 500);
  const total = Number(q.lineCount.get(s.id).n);
  // src_end of the sentence just before this page decides whether the first row starts a new clip
  const prev = offset > 0 ? q.linePage.all(s.id, 1, offset - 1)[0] : null;
  const lines = withLatency(q.linePage.all(s.id, per, offset), prev?.src_end_ms ?? null, s.machine_delay_ms);
  return { session_id: s.id, status: s.status, lines, pagination: pageInfo(page, per, total) };
});

route('GET', '/api/admin/sessions/:id/transcript.txt', (ctx) => {
  const s = getSession(ctx.params.id);
  const head = [
    `Exam Translator — session #${s.id}`,
    `Candidate: ${s.candidate_name || '-'} (${s.candidate_mobile || '-'})   Device: ${s.device_name}`,
    `Language: ${LANGUAGES[s.language] || s.language}   Started: ${s.started_at} UTC   Ended: ${s.ended_at || 'running'}`,
    ...latencyHeader(s),
    ''.padEnd(70, '='), '',
  ];
  const body = withLatency(q.lineAll.all(s.id), null, s.machine_delay_ms).map((l) => {
    const t = l.tts_ms != null
      ? `   T1 ${isoMs(l.src_start_ms).slice(11)}  T2 ${isoMs(l.src_end_ms).slice(11)}  T3 ${isoMs(l.tts_ms).slice(11)}` +
        `  | T3-T2 ${sec(l.end_to_voice_ms)}s  T3-T1 ${sec(l.start_to_voice_ms)}s` +
        (l.click_to_voice_ms != null ? `  T3-T0 ${sec(l.click_to_voice_ms)}s` : '') + '\n'
      : '';
    const raw = (l.english_raw ? `   (heard: ${l.english_raw})\n` : '') +
      (l.clip_pct != null && l.clip_pct >= CLIP_WARN_PCT ? `   (input clipped ${l.clip_pct}% — desktop volume too high)\n` : '');
    return `[${l.spoken_at}]\nEN: ${l.english}\n${raw}${s.language.toUpperCase()}: ${l.translated ?? '(not translated)'}\n${t}`;
  });
  const text = head.concat(body).join('\n');
  ctx.res.writeHead(200, {
    'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store',
    'Content-Disposition': `attachment; filename="session-${s.id}-transcript.txt"`,
  });
  ctx.res.end('\ufeff' + text);
  return { _handled: true };
});

/**
 * v0.19: what the SERVER knows about a session that has no sentences — did the phone ever see it, which app,
 * what it was waiting for. Printed in the debug-log header and shown in the admin panel (session view).
 */
function sessionDiagnosis(s) {
  if (Number(s.line_count ?? 0) > 0) return [];
  const d = q.devById.get(s.device_id);
  const out = ['WHY NO SENTENCES?'];
  if (!s.seen_at) {
    out.push('  - The phone NEVER asked the server for this session while it was running (or it runs an app older than 0.19).');
    out.push(`    Device last contact with the server: ${d?.last_seen_at ? d.last_seen_at + ' UTC' : 'never'}; app on the device: ${d?.app_version || '?'}.`);
    out.push('    -> app not open on the phone / no internet on the phone / wrong server address in the app / old APK.');
  } else {
    out.push(`  - The phone saw the session at ${s.seen_at} UTC (app ${s.app_version || d?.app_version || '?'}).`);
    if (s.wait_reason) out.push(`  - It did NOT start translating: ${WAIT_REASONS[s.wait_reason] || s.wait_reason}.`);
    else out.push('  - It reported no waiting reason: either translation started and nothing was spoken on the desktop (see LEVEL lines below), or the app is older than 0.19.');
  }
  return out;
}

// v0.16: the phone's diagnostic log + a header with what the server knows about the session
route('GET', '/api/admin/sessions/:id/debug-log.txt', (ctx) => {
  const s = getSession(ctx.params.id);
  const L = sessionLatency(s);
  const head = [
    `Exam Translator — DEBUG LOG, session #${s.id}`,
    `Candidate: ${s.candidate_name || '-'}   Device: ${s.device_name}   Language: ${LANGUAGES[s.language] || s.language}`,
    `Started: ${s.started_at} UTC   Ended: ${s.ended_at || 'running'}${s.end_reason ? ' (' + s.end_reason + ')' : ''}`,
    `App: ${s.app_version || '?'}   Speech model: ${s.asr_model || '?'}   Voice: ${s.tts_voice || '?'}`,
    `Sentences saved: ${s.line_count ?? 0}   Audio parts: ${s.audio_count ?? 0} (translated voice: ${s.audio_tr_count ?? 0})   Latency: ${JSON.stringify(L)}`,
    ...sessionDiagnosis(s),
    'Times below are the PHONE clock (local time of the phone). Tags: SESS session, AUDIO/LEVEL input, ASR speech recognition,',
    'JOIN fragments joined, EN sentence sent to translation, TR translation, TTS voice, NET server, WARN/ERR problems.',
    'v0.19: WAIT why the session is not translating yet, PHONE phone report, MODEL/LANG/PERM/APP set-up events (also from before START).',
    ''.padEnd(100, '='), '',
  ].join('\n');
  let body;
  try { body = fs.readFileSync(sessionLogFile(s.id)); }
  catch {
    body = Buffer.from('(the phone uploaded no debug log for this session — see "WHY" above. App 0.19+ starts the log as soon as it sees START,\n' +
      ' so an empty log from 0.19 means the phone never saw the session: no internet, app closed, or wrong server address.)\n');
  }
  ctx.res.writeHead(200, {
    'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store',
    'Content-Disposition': `attachment; filename="session-${s.id}-debug-log.txt"`,
  });
  ctx.res.end(Buffer.concat([Buffer.from('\ufeff' + head, 'utf8'), body]));
  return { _handled: true };
});

route('GET', '/api/admin/sessions/:id/audio/:part', (ctx) => sendAudioPart(ctx, 'en'));
route('GET', '/api/admin/sessions/:id/audio-tr/:part', (ctx) => sendAudioPart(ctx, 'tr'));
function sendAudioPart(ctx, kind) {
  const sid = intId(ctx.params.id);
  const a = (kind === 'tr' ? q.audioTrOne : q.audioOne).get(sid, Number(ctx.params.part));
  if (!a) throw new ApiError(404, 'AUDIO_NOT_FOUND', 'Audio part not found');
  const file = path.join(sessionDir(sid), path.basename(a.file_name));
  let stat; try { stat = fs.statSync(file); } catch { throw new ApiError(404, 'AUDIO_NOT_FOUND', 'Audio file missing on server'); }
  const headers = {
    'Content-Type': 'audio/mp4', 'Accept-Ranges': 'bytes', 'Cache-Control': 'private, max-age=3600',
    'Content-Disposition': `${ctx.query.get('download') ? 'attachment' : 'inline'}; filename="session-${sid}-part-${a.part}${kind === 'tr' ? '-translated' : ''}.m4a"`,
  };
  const range = /^bytes=(\d*)-(\d*)$/.exec(String(ctx.req.headers.range || ''));
  if (range && (range[1] || range[2])) {
    let start = range[1] ? Number(range[1]) : stat.size - Number(range[2]);
    let end = range[1] && range[2] ? Number(range[2]) : stat.size - 1;
    start = Math.max(0, start); end = Math.min(end, stat.size - 1);
    if (start > end) { ctx.res.writeHead(416, { 'Content-Range': `bytes */${stat.size}` }); ctx.res.end(); return { _handled: true }; }
    ctx.res.writeHead(206, { ...headers, 'Content-Range': `bytes ${start}-${end}/${stat.size}`, 'Content-Length': end - start + 1 });
    fs.createReadStream(file, { start, end }).pipe(ctx.res);
  } else {
    ctx.res.writeHead(200, { ...headers, 'Content-Length': stat.size });
    fs.createReadStream(file).pipe(ctx.res);
  }
  return { _handled: true };
}

function latencyHeader(s) {
  const L = sessionLatency(s);
  if (!L.lines_timed) return ['Latency: not recorded (needs app v0.10 or newer)'];
  const f = (st) => (st ? `avg ${sec(st.avg)}s  p90 ${sec(st.p90)}s  max ${sec(st.max)}s  (n=${st.n})` : '-');
  return [
    `Latency (phone clock, ${L.lines_timed} sentences, ${L.clips} clips; new clip after ${sec(CLIP_GAP_MS)}s silence)   ASR model: ${s.asr_model || '-'}`,
    `  Source end -> translation heard (T3-T2):   ${f(L.end_to_voice)}`,
    `  Source start -> translation heard (T3-T1): ${f(L.start_to_voice)}`,
    `  Test machine delay (T1-T0):                ${s.machine_delay_ms != null ? sec(s.machine_delay_ms) + 's (entered by admin)' : 'not entered'}`,
    `  Click -> translation heard (T3-T0):        ${f(L.click_to_voice)}`,
    `  Where the time goes: ASR wait ${f(L.asr_wait)} | translate ${f(L.translate)} | TTS start ${f(L.tts_start)}`,
    `  Translated voice: ${s.tts_voice || '-'}` + (L.input ? `   Input: avg ${L.input.level_avg_db ?? '-'} dBFS, ${L.input.clipped_lines} sentence(s) clipped, ${L.input.weak_lines} weak` : ''),
  ];
}

route('GET', '/api/admin/sessions/:id/latency.csv', (ctx) => {
  const s = getSession(ctx.params.id);
  const cell = (v) => (v == null ? '' : /[",\n\r]/.test(String(v)) ? `"${String(v).replace(/"/g, '""')}"` : String(v));
  const head = ['line', 'clip', 'english', 'heard_raw', 'translated', 'T1_source_start_utc', 'T2_source_end_utc', 'asr_final_utc',
    'translated_utc', 'T3_voice_start_utc', 'T3_minus_T2_s', 'T3_minus_T1_s', 'T1_minus_T0_s', 'T3_minus_T0_s',
    'asr_wait_s', 'translate_s', 'tts_start_s', 'source_length_s', 'input_level_db', 'input_clipped_pct', 'translated_by'];
  let clip = 0;
  const rows = withLatency(q.lineAll.all(s.id), null, s.machine_delay_ms).map((l, i) => {
    if (l.clip_start) clip++;
    return [i + 1, l.clip_start ? clip : '', l.english, l.english_raw, l.translated, isoMs(l.src_start_ms), isoMs(l.src_end_ms),
      isoMs(l.asr_ms), isoMs(l.tr_ms), isoMs(l.tts_ms), sec(l.end_to_voice_ms), sec(l.start_to_voice_ms),
      l.clip_start ? sec(s.machine_delay_ms) : '', sec(l.click_to_voice_ms),
      sec(l.asr_wait_ms), sec(l.translate_ms), sec(l.tts_start_ms), sec(l.source_ms), l.in_db, l.clip_pct, l.tr_engine].map(cell).join(',');
  });
  ctx.res.writeHead(200, {
    'Content-Type': 'text/csv; charset=utf-8', 'Cache-Control': 'no-store',
    'Content-Disposition': `attachment; filename="session-${s.id}-latency.csv"`,
  });
  ctx.res.end('\ufeff' + [head.join(','), ...rows].join('\r\n'));
  return { _handled: true };
});

route('POST', '/api/admin/sessions/:id/machine-delay', (ctx) => {
  const s = getSession(ctx.params.id);
  const raw = ctx.body.ms;
  let ms = null;
  if (raw !== null && raw !== undefined && raw !== '') {
    ms = Math.round(Number(raw));
    if (!Number.isFinite(ms) || ms < 0 || ms > 60000) throw new ApiError(422, 'VALIDATION_ERROR', 'Test machine delay must be 0 to 60 seconds', { ms: '0 – 60 s' });
  }
  q.sessDelay.run(ms, s.id);
  return { message: ms == null ? 'Test machine delay cleared' : `Test machine delay saved (${sec(ms)} s)`, machine_delay_ms: ms };
});

// ======== Glossary (v0.10) ========
route('GET', '/api/admin/glossary', () => ({ rev: glossaryRev(), entries: q.glossAll.all().map(pubGloss) }));

route('POST', '/api/admin/glossary', (ctx) => {
  const v = vGlossary(ctx.body);
  const { lastInsertRowid } = q.glossInsert.run(v.english, v.heard, v.language, v.translation);
  glossaryWrites++;
  return { _status: 201, message: 'Glossary entry saved — phones pick it up within ~5 s', entry: pubGloss(q.glossById.get(Number(lastInsertRowid))) };
});

route('POST', '/api/admin/glossary/:id/update', (ctx) => {
  const g = q.glossById.get(intId(ctx.params.id));
  if (!g) throw new ApiError(404, 'NOT_FOUND', 'Glossary entry not found');
  const v = vGlossary(ctx.body);
  q.glossUpdate.run(v.english, v.heard, v.language, v.translation, g.id);
  glossaryWrites++;
  return { message: 'Glossary entry updated', entry: pubGloss(q.glossById.get(g.id)) };
});

route('POST', '/api/admin/glossary/:id/delete', (ctx) => {
  const g = q.glossById.get(intId(ctx.params.id));
  if (!g) throw new ApiError(404, 'NOT_FOUND', 'Glossary entry not found');
  q.glossDelete.run(g.id);
  glossaryWrites++;
  return { message: 'Glossary entry deleted' };
});

route('POST', '/api/admin/sessions/:id/delete', (ctx) => {
  const s = getSession(ctx.params.id);
  if (s.status === 'ACTIVE') throw new ApiError(409, 'SESSION_RUNNING', 'Stop the session before deleting it');
  q.sessDelete.run(s.id);
  removeSessionFiles(s.id);
  return { message: `Session #${s.id} deleted (text + audio)` };
});

// ---------------------------------------------------------------- server
function clientIp(req) {
  if (TRUST_PROXY) {
    const fwd = req.headers['x-real-ip'] || String(req.headers['x-forwarded-for'] || '').split(',')[0].trim();
    if (fwd) return fwd;
  }
  return req.socket.remoteAddress || '?';
}

function send(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Headers': 'Content-Type',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
  });
  res.end(body);
}

function readJson(req, limit = 10_000) {
  return new Promise((resolve, reject) => {
    let size = 0; const chunks = [];
    req.on('data', (c) => { size += c.length; if (size > limit) { reject(new ApiError(413, 'TOO_LARGE', 'Body too large')); req.destroy(); } else chunks.push(c); });
    req.on('end', () => {
      if (!chunks.length) return resolve({});
      try { const v = JSON.parse(Buffer.concat(chunks).toString('utf8')); resolve(v && typeof v === 'object' ? v : {}); }
      catch { reject(new ApiError(400, 'BAD_JSON', 'Request body must be valid JSON')); }
    });
    req.on('error', reject);
  });
}

// v0.22: admin login. The admin panel showed candidate names + mobile numbers and could start/stop/delete WITHOUT any
// login to anyone who opened /admin. Set ADMIN_PASSWORD (and optionally ADMIN_USER, default "admin") in
// /etc/exam-api.env: the browser then asks for user + password (HTTP Basic, over HTTPS). Phones (/api/device/*) are
// not affected. Empty = open as before (a warning is printed at start).
const ADMIN_USER = process.env.ADMIN_USER || 'admin';
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD || '';
const loginFails = new Map();          // ip -> { n, since }: 10 wrong logins in 10 min -> blocked for the rest of it
const sha = (x) => crypto.createHash('sha256').update(String(x)).digest();
function adminAuth(req) {
  if (!ADMIN_PASSWORD) return 'ok';
  const ip = clientIp(req), now = Date.now();
  const f = loginFails.get(ip);
  if (f && now - f.since > 600_000) loginFails.delete(ip);
  if (f && now - f.since <= 600_000 && f.n >= 10) return 'blocked';
  const m = /^Basic\s+(.+)$/i.exec(String(req.headers.authorization || ''));
  if (!m) return 'ask';
  const raw = Buffer.from(m[1], 'base64').toString('utf8');
  const i = raw.indexOf(':');
  const userOk = crypto.timingSafeEqual(sha(i < 0 ? raw : raw.slice(0, i)), sha(ADMIN_USER));
  const passOk = crypto.timingSafeEqual(sha(i < 0 ? '' : raw.slice(i + 1)), sha(ADMIN_PASSWORD));
  if (userOk && passOk) { loginFails.delete(ip); return 'ok'; }
  const g = loginFails.get(ip) || { n: 0, since: now };
  g.n++; loginFails.set(ip, g);
  if (g.n === 10) console.warn(`${new Date().toISOString()} [admin] ${ip}: 10 wrong logins — blocked for 10 min`);
  return 'ask';
}

const QUIET = /^\/(fonts\/.+|api\/(device\/[^/]+\/status|device\/[^/]+\/glossary|device\/[^/]+\/translate|device\/[^/]+\/sessions\/\d+\/(lines|log)|admin\/overview|admin\/sessions(\/\d+(\/lines)?)?))$/;   // polled constantly -> don't log successes

const server = http.createServer(async (req, res) => {
  const started = Date.now();
  const url = new URL(req.url, 'http://x');
  const p = url.pathname;
  try {
    if (req.method === 'OPTIONS') return send(res, 204, {});
    if (req.method === 'GET' && p === '/') { res.writeHead(302, { Location: '/admin' }); return res.end(); }
    if (p === '/admin' || p === '/admin/' || p.startsWith('/api/admin/')) {
      const a = adminAuth(req);
      if (a === 'blocked') return send(res, 429, { success: false, error: { code: 'TOO_MANY_LOGINS', message: 'Too many wrong logins — try again in 10 minutes' } });
      if (a !== 'ok') {
        res.writeHead(401, { 'WWW-Authenticate': 'Basic realm="Exam Translator admin", charset="UTF-8"', 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' });
        return res.end('Login required');
      }
    }
    if (req.method === 'GET' && (p === '/admin' || p === '/admin/')) {
      const html = fs.readFileSync(ADMIN_HTML);
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
      return res.end(html);
    }
    // v0.14: fonts for the admin page (Urdu Nastaliq, Arabic Naskh, Malayalam) — fixed file names only
    const font = req.method === 'GET' ? /^\/fonts\/([a-z0-9-]+\.woff2)$/.exec(p) : null;
    if (font) {
      let data; try { data = fs.readFileSync(path.join(FONT_DIR, font[1])); } catch { throw new ApiError(404, 'NOT_FOUND', 'Font not found'); }
      res.writeHead(200, { 'Content-Type': 'font/woff2', 'Content-Length': data.length, 'Cache-Control': 'public, max-age=2592000' });
      return res.end(data);
    }
    let match = null, r = null;
    for (const rt of routes) {
      if (rt.method !== req.method) continue;
      const m = rt.re.exec(p);
      if (m) { r = rt; match = m; break; }
    }
    if (!r) throw new ApiError(404, 'NOT_FOUND', 'Route not found');
    const params = Object.fromEntries(r.keys.map((k, i) => [k, match[i + 1]]));
    const body = req.method === 'POST' && !r.opts.raw ? await readJson(req, r.opts.bodyLimit) : {};
    const { _status = 200, _handled = false, ...result } = (await r.handler({ req, res, body, params, query: url.searchParams })) || {};
    if (!_handled) send(res, _status, { success: true, ...result });
  } catch (e) {
    const status = e instanceof ApiError ? e.status : 500;
    if (status === 500) console.error(e);
    if (!res.headersSent) {
      send(res, status, { success: false, error: { code: e.code || 'SERVER_ERROR', message: status === 500 ? 'Server error' : e.message, ...(e.fields ? { fields: e.fields } : {}) } });
    }
  } finally {
    if (!(QUIET.test(p) && res.statusCode < 400)) {
      console.log(`${new Date().toISOString()} ${clientIp(req)} ${req.method} ${p} ${res.statusCode} ${Date.now() - started}ms`);
    }
  }
});

if (require.main === module) {
  closeOfflineSessions();
  setInterval(closeOfflineSessions, 60_000).unref();
  if (!ADMIN_PASSWORD) console.warn('[admin] NO ADMIN_PASSWORD set — the admin panel (candidate names, mobile numbers, Start/Stop/Delete) is open to anyone who knows the URL. Set ADMIN_PASSWORD in /etc/exam-api.env');
  server.listen(PORT, HOST, () => {
    console.log(`Exam Translator API on http://${HOST}:${PORT}  admin: /admin  (db: ${DB_FILE})`);
    const names = ONLINE_LANGUAGES.map((l) => LANGUAGES[l]).join(', ');
    if (!TR_PROVIDER) console.warn(`[translate] OFF — ${ONLINE_ONLY_LANGUAGES.map((l) => LANGUAGES[l]).join(', ')} cannot be translated (set TRANSLATE_PROVIDER / GOOGLE_TRANSLATE_API_KEY)`);
    else if (TR_PROVIDER === 'mymemory') console.warn(`[translate] ${names} -> MyMemory free service: DEMO ONLY (small daily limit; sentences are sent to api.mymemory.translated.net). For exams set GOOGLE_TRANSLATE_API_KEY or AZURE_TRANSLATOR_KEY.`);
    else console.log(`[translate] ${names} -> ${TR_PROVIDER}`);
  });
}
module.exports = { server };
