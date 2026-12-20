-- Exam Translator v2 — MySQL 8 schema (same tables as schema.sql)

CREATE TABLE IF NOT EXISTS candidates (
    id          BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    name        VARCHAR(50)  NOT NULL,
    mobile      CHAR(10)     NOT NULL,
    exam_date   DATE         NOT NULL,
    language    ENUM('hi','tl','ja','ar','ur','ml') NOT NULL,
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     NULL,
    UNIQUE KEY uq_candidates_mobile (mobile)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS devices (
    id            BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    device_uid    VARCHAR(64)  NOT NULL,
    device_name   VARCHAR(60)  NOT NULL,
    model         VARCHAR(120) NULL,
    app_version   VARCHAR(20)  NULL,
    candidate_id  BIGINT UNSIGNED NULL,
    registered_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_seen_at  DATETIME     NULL,
    UNIQUE KEY uq_device_uid (device_uid),
    UNIQUE KEY uq_device_candidate (candidate_id),
    CONSTRAINT fk_device_candidate FOREIGN KEY (candidate_id) REFERENCES candidates(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS device_sessions (
    id           BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    device_id    BIGINT UNSIGNED NOT NULL,
    candidate_id BIGINT UNSIGNED NULL,
    language     ENUM('hi','tl','ja','ar','ur','ml') NOT NULL,
    status       ENUM('ACTIVE','ENDED') NOT NULL DEFAULT 'ACTIVE',
    started_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at     DATETIME NULL,
    end_reason   VARCHAR(20) NULL,
    duration_sec INT UNSIGNED NULL,
    machine_delay_ms INT UNSIGNED NULL,
    asr_model    VARCHAR(60) NULL,
    app_version  VARCHAR(20) NULL,
    tts_voice    VARCHAR(60) NULL,
    seen_at      DATETIME    NULL,
    wait_reason  VARCHAR(30) NULL,
    active_flag  BIGINT UNSIGNED AS (IF(status = 'ACTIVE', device_id, NULL)) STORED,
    UNIQUE KEY uq_one_active_per_device (active_flag),
    KEY idx_dsess_device (device_id, status),
    CONSTRAINT fk_dsess_device FOREIGN KEY (device_id) REFERENCES devices(id) ON DELETE CASCADE,
    CONSTRAINT fk_dsess_candidate FOREIGN KEY (candidate_id) REFERENCES candidates(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- v0.8: translated text per sentence
CREATE TABLE IF NOT EXISTS session_lines (
    id          BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    session_id  BIGINT UNSIGNED NOT NULL,
    client_id   VARCHAR(40) NOT NULL,
    english     TEXT NOT NULL,
    translated  TEXT NULL,
    spoken_at   DATETIME NOT NULL,
    created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    english_raw TEXT NULL,
    src_start_ms BIGINT NULL,
    src_end_ms  BIGINT NULL,
    asr_ms      BIGINT NULL,
    tr_ms       BIGINT NULL,
    tts_ms      BIGINT NULL,
    in_db       FLOAT NULL,
    clip_pct    FLOAT NULL,
    tr_engine   VARCHAR(30) NULL,                     -- (v0.14) 'mlkit' or 'online:<provider>'
    UNIQUE KEY uq_line (session_id, client_id),
    KEY idx_lines_session (session_id, spoken_at, id),
    CONSTRAINT fk_lines_session FOREIGN KEY (session_id) REFERENCES device_sessions(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- v0.8: recorded audio parts (.m4a files on disk)
CREATE TABLE IF NOT EXISTS session_audio (
    id          BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    session_id  BIGINT UNSIGNED NOT NULL,
    part        BIGINT UNSIGNED NOT NULL,
    file_name   VARCHAR(120) NOT NULL,
    bytes       BIGINT UNSIGNED NOT NULL,
    duration_ms INT UNSIGNED NULL,
    created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uq_audio (session_id, part),
    CONSTRAINT fk_audio_session FOREIGN KEY (session_id) REFERENCES device_sessions(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- v0.20: translated voice parts (same part keys as session_audio)
CREATE TABLE IF NOT EXISTS session_audio_tr (
    id          BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    session_id  BIGINT UNSIGNED NOT NULL,
    part        BIGINT UNSIGNED NOT NULL,
    file_name   VARCHAR(120) NOT NULL,
    bytes       BIGINT UNSIGNED NOT NULL,
    duration_ms INT UNSIGNED NULL,
    created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uq_audio_tr (session_id, part),
    CONSTRAINT fk_audio_tr_session FOREIGN KEY (session_id) REFERENCES device_sessions(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- v0.10: glossary (ASR corrections + fixed translations)
CREATE TABLE IF NOT EXISTS glossary (
    id          BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    english     VARCHAR(100) NOT NULL,
    heard       VARCHAR(600) NULL,
    language    ENUM('hi','tl','ja','ar','ur','ml') NULL,
    translation VARCHAR(200) NULL,
    created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Upgrading to v0.14 (Malayalam + who translated a line):
--   ALTER TABLE candidates      MODIFY language ENUM('hi','tl','ja','ar','ur','ml') NOT NULL;
--   ALTER TABLE device_sessions MODIFY language ENUM('hi','tl','ja','ar','ur','ml') NOT NULL;
--   ALTER TABLE glossary        MODIFY language ENUM('hi','tl','ja','ar','ur','ml') NULL;
--   ALTER TABLE session_lines   ADD tr_engine VARCHAR(30) NULL;

-- Upgrading to v0.11 (input quality + TTS voice):
--   ALTER TABLE device_sessions ADD tts_voice VARCHAR(60) NULL;
--   ALTER TABLE session_lines ADD in_db FLOAT NULL, ADD clip_pct FLOAT NULL;

-- Upgrading an existing MySQL database to v0.10 (latency + glossary):
--   ALTER TABLE device_sessions ADD machine_delay_ms INT UNSIGNED NULL, ADD asr_model VARCHAR(60) NULL, ADD app_version VARCHAR(20) NULL;
--   ALTER TABLE session_lines ADD english_raw TEXT NULL, ADD src_start_ms BIGINT NULL, ADD src_end_ms BIGINT NULL,
--     ADD asr_ms BIGINT NULL, ADD tr_ms BIGINT NULL, ADD tts_ms BIGINT NULL;

-- Upgrading an existing MySQL database (v0.9: Arabic + Urdu added):
--   ALTER TABLE candidates      MODIFY language ENUM('hi','tl','ja','ar','ur') NOT NULL;
--   ALTER TABLE device_sessions MODIFY language ENUM('hi','tl','ja','ar','ur') NOT NULL;

-- Upgrading to v0.19 (did the phone see the session / why it did not translate):
--   ALTER TABLE device_sessions ADD seen_at DATETIME NULL, ADD wait_reason VARCHAR(30) NULL;
