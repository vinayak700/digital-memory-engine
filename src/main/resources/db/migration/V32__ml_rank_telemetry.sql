-- V32: Anonymized numerical ranking telemetry for offline Learning-to-Rank (Phase M0).
-- Stores ZERO plaintext query text, ZERO note content, and ZERO raw usernames.
-- All identifiers are server-keyed HMAC-SHA256 tags (16 hex chars).

CREATE TABLE IF NOT EXISTS public.ml_rank_impressions (
    id              BIGSERIAL PRIMARY KEY,
    user_hash       CHAR(16)         NOT NULL,
    query_hash      CHAR(16)         NOT NULL,
    memory_id_hash  CHAR(16)         NOT NULL,
    ranker_version  VARCHAR(32)      NOT NULL DEFAULT 'v0-heuristic',
    position_shown  SMALLINT         NOT NULL CHECK (position_shown >= 1),
    rrf_norm        DOUBLE PRECISION NOT NULL,
    raw_sim         DOUBLE PRECISION NOT NULL,
    importance_norm DOUBLE PRECISION NOT NULL,
    outcome_norm    DOUBLE PRECISION NOT NULL,
    salience_norm   DOUBLE PRECISION NOT NULL,
    centrality_norm DOUBLE PRECISION NOT NULL,
    recency_norm    DOUBLE PRECISION NOT NULL,
    adaptive_weight DOUBLE PRECISION NOT NULL,
    heuristic_score DOUBLE PRECISION NOT NULL,
    reranker_score  DOUBLE PRECISION,
    label_score     SMALLINT         NOT NULL DEFAULT 0 CHECK (label_score BETWEEN -1 AND 3),
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ml_rank_impr_created_at
    ON public.ml_rank_impressions (created_at);

CREATE INDEX IF NOT EXISTS idx_ml_rank_impr_user_mem_recent
    ON public.ml_rank_impressions (user_hash, memory_id_hash, created_at DESC);
