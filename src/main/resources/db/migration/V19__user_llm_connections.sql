-- V19: Encrypted BYOK Multi-LLM Connections & Smart Task Routing
-- API keys are encrypted at rest via AES-256-GCM + per-user HKDF-SHA256 DEK + AAD binding
-- (reusing EnvelopeCryptoService; crypto-shredded automatically on account deletion).

CREATE TABLE IF NOT EXISTS user_llm_connections (
    id                    BIGSERIAL PRIMARY KEY,
    user_id               VARCHAR(120) NOT NULL,
    label                 VARCHAR(120) NOT NULL,
    preset                VARCHAR(40)  NOT NULL,
    provider_type         VARCHAR(30)  NOT NULL, -- GEMINI | OPENAI_COMPAT | ANTHROPIC
    base_url              VARCHAR(500) NOT NULL,
    model_id              VARCHAR(180) NOT NULL,
    is_local              BOOLEAN      NOT NULL DEFAULT FALSE,
    fallback_to_platform  BOOLEAN      NOT NULL DEFAULT TRUE,
    is_main               BOOLEAN      NOT NULL DEFAULT FALSE,
    is_fast               BOOLEAN      NOT NULL DEFAULT FALSE,
    api_key_mask          VARCHAR(32),
    api_key_ciphertext    BYTEA,
    api_key_iv            BYTEA,
    api_key_salt          BYTEA,
    api_key_key_version   INT          NOT NULL DEFAULT 1,
    last_tested_at        TIMESTAMPTZ,
    last_test_ok          BOOLEAN,
    last_test_latency_ms  INT,
    last_test_error       VARCHAR(400),
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_user_llm_conn_user
    ON user_llm_connections (user_id, is_main DESC, is_fast DESC, updated_at DESC);

-- Guarantee at most one MAIN and one FAST active connection per user
CREATE UNIQUE INDEX IF NOT EXISTS uq_user_llm_main
    ON user_llm_connections (user_id) WHERE is_main = TRUE;

CREATE UNIQUE INDEX IF NOT EXISTS uq_user_llm_fast
    ON user_llm_connections (user_id) WHERE is_fast = TRUE;
