-- =========================================================================
-- V11: Phase 1 Schema Alignment, Hybrid Search Indexes & Transactional Outbox
-- Additive & idempotent to preserve all existing Supabase data.
-- =========================================================================

-- 1. Required PostgreSQL extensions
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- 2. Align memories table columns with JPA entity
ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS context_json JSONB;

ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS archived BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ DEFAULT NOW();

ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ DEFAULT NOW();

-- If a legacy "context" column exists alongside "context_json", backfill null rows
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = 'public'
          AND table_name = 'memories'
          AND column_name = 'context'
    ) THEN
        EXECUTE 'UPDATE public.memories SET context_json = context WHERE context_json IS NULL AND context IS NOT NULL';
    END IF;
END $$;

-- Backfill NULL timestamps/versions/flags safely
UPDATE public.memories SET version = 0 WHERE version IS NULL;
UPDATE public.memories SET archived = FALSE WHERE archived IS NULL;
UPDATE public.memories SET created_at = NOW() WHERE created_at IS NULL;
UPDATE public.memories SET updated_at = COALESCE(created_at, NOW()) WHERE updated_at IS NULL;

-- 3. Upgrade embedding column to 768-dim (Gemini embedding) with HNSW index.
--    Previous embeddings were random pseudo-vectors so clearing them preserves all memory text.
DO $$
DECLARE
    current_typmod integer;
BEGIN
    SELECT a.atttypmod INTO current_typmod
    FROM pg_attribute a
    JOIN pg_class c ON a.attrelid = c.oid
    JOIN pg_namespace n ON c.relnamespace = n.oid
    WHERE n.nspname = 'public'
      AND c.relname = 'memories'
      AND a.attname = 'embedding'
      AND NOT a.attisdropped;

    IF current_typmod IS NULL THEN
        EXECUTE 'ALTER TABLE public.memories ADD COLUMN embedding vector(768)';
    ELSIF current_typmod <> 768 THEN
        EXECUTE 'DROP INDEX IF EXISTS public.idx_memories_embedding';
        EXECUTE 'UPDATE public.memories SET embedding = NULL';
        EXECUTE 'ALTER TABLE public.memories ALTER COLUMN embedding TYPE vector(768) USING NULL';
    END IF;
END $$;

DROP INDEX IF EXISTS public.idx_memories_embedding;
CREATE INDEX IF NOT EXISTS idx_memories_embedding_hnsw
    ON public.memories
    USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

COMMENT ON COLUMN public.memories.embedding IS 'Dense semantic embedding vector (768-dim, Gemini embedding model)';

-- 4. Hybrid search indexes (multilingual simple FTS + trigram fuzzy matching)
CREATE INDEX IF NOT EXISTS idx_memories_search_vector_simple
    ON public.memories
    USING GIN (to_tsvector('simple', COALESCE(title, '') || ' ' || COALESCE(content, '')));

CREATE INDEX IF NOT EXISTS idx_memories_title_trgm
    ON public.memories
    USING GIN (LOWER(title) gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_memories_content_trgm
    ON public.memories
    USING GIN (LOWER(content) gin_trgm_ops);

-- Composite index for active memory listing per user
CREATE INDEX IF NOT EXISTS idx_memories_user_active_created
    ON public.memories (user_id, created_at DESC)
    WHERE archived = FALSE;

-- 5. Transactional Outbox table for reliable async processing (embeddings, audit, optional Kafka)
CREATE TABLE IF NOT EXISTS public.outbox_events (
    id BIGSERIAL PRIMARY KEY,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id BIGINT NOT NULL,
    user_id VARCHAR(255) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    retry_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    processed_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_outbox_status_created
    ON public.outbox_events (status, created_at ASC)
    WHERE status IN ('PENDING', 'FAILED');

COMMENT ON TABLE public.outbox_events IS 'Transactional outbox for reliable async embedding, audit, and optional Kafka publishing';

-- 6. Ensure users username index exists
CREATE UNIQUE INDEX IF NOT EXISTS idx_users_username ON public.users (username);
