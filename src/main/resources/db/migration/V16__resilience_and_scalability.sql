-- V16: Resilience (outbox backoff + stale-lock recovery + dead-letter) & indefinite-growth indexes

-- 1. Outbox backoff & worker lease columns
ALTER TABLE outbox_events
    ADD COLUMN IF NOT EXISTS next_retry_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS locked_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_outbox_pending_ready
    ON outbox_events (status, next_retry_at, created_at)
    WHERE status IN ('PENDING', 'FAILED', 'PROCESSING');

-- 2. Covering B-tree indexes for O(log N) pagination & sorting as per-user memories grow indefinitely
CREATE INDEX IF NOT EXISTS idx_memories_user_active_created
    ON memories (user_id, created_at DESC)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_user_active_importance
    ON memories (user_id, importance_score DESC, created_at DESC)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_user_active_updated
    ON memories (user_id, updated_at DESC)
    WHERE archived = FALSE;

-- 3. Fast per-user media lookup without touching BYTEA pages
CREATE INDEX IF NOT EXISTS idx_memory_media_user_type
    ON memory_media (user_id, media_type);
