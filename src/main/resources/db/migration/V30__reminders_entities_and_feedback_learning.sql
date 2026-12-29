-- V30: Smart Reminders & Habits, Entity Canonicalization Aliases, and Closed-Loop Adaptive Feedback Signals
-- Zero plaintext stored in DB indexes; reminder titles & entity display names are AES-256-GCM encrypted per user.

CREATE TABLE IF NOT EXISTS public.reminders (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(255) NOT NULL,
    memory_id BIGINT NULL REFERENCES public.memories(id) ON DELETE SET NULL,
    title_enc TEXT NOT NULL,
    due_at TIMESTAMPTZ NOT NULL,
    repeat_rule VARCHAR(20) NOT NULL DEFAULT 'NONE',
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ NULL
);

CREATE INDEX IF NOT EXISTS idx_reminders_user_due
    ON public.reminders (user_id, due_at)
    WHERE status = 'PENDING';

CREATE TABLE IF NOT EXISTS public.memory_signal_events (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(255) NOT NULL,
    memory_id BIGINT NULL REFERENCES public.memories(id) ON DELETE CASCADE,
    edge_id BIGINT NULL REFERENCES public.memory_relationships(id) ON DELETE CASCADE,
    signal_type VARCHAR(32) NOT NULL,
    weight_delta DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_signal_events_user_created
    ON public.memory_signal_events (user_id, created_at DESC);

CREATE TABLE IF NOT EXISTS public.entity_aliases (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(255) NOT NULL,
    canonical_key VARCHAR(64) NOT NULL,
    display_name_enc TEXT NOT NULL,
    mention_count INT NOT NULL DEFAULT 1,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_entity_alias_user_key UNIQUE (user_id, canonical_key)
);

ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS adaptive_weight DOUBLE PRECISION NOT NULL DEFAULT 1.0;

ALTER TABLE public.memory_relationships
    ADD COLUMN IF NOT EXISTS usage_boost DOUBLE PRECISION NOT NULL DEFAULT 0.0;
