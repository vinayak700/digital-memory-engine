-- Encrypted cross-device working memory threads for Ask AI.
-- Title and message content are encrypted via EnvelopeCryptoService (AES-256-GCM + HKDF-SHA256)
-- and crypto-shredded automatically on account deletion.

CREATE TABLE IF NOT EXISTS ask_threads (
    id                  BIGSERIAL PRIMARY KEY,
    user_id             VARCHAR(128) NOT NULL,
    segment_id          BIGINT NULL,
    title_ciphertext    BYTEA NOT NULL,
    title_iv            BYTEA NOT NULL,
    title_salt          BYTEA NOT NULL,
    key_version         INT NOT NULL DEFAULT 1,
    message_count       INT NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ask_threads_user_updated
    ON ask_threads (user_id, updated_at DESC);

CREATE TABLE IF NOT EXISTS ask_messages (
    id                  BIGSERIAL PRIMARY KEY,
    thread_id           BIGINT NOT NULL REFERENCES ask_threads(id) ON DELETE CASCADE,
    user_id             VARCHAR(128) NOT NULL,
    role                VARCHAR(16) NOT NULL CHECK (role IN ('user', 'assistant')),
    content_ciphertext  BYTEA NOT NULL,
    content_iv          BYTEA NOT NULL,
    content_salt        BYTEA NOT NULL,
    key_version         INT NOT NULL DEFAULT 1,
    intent              VARCHAR(32) NULL,
    source_count        INT NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ask_messages_thread_created
    ON ask_messages (thread_id, created_at ASC, id ASC);

CREATE INDEX IF NOT EXISTS idx_ask_messages_user
    ON ask_messages (user_id);
