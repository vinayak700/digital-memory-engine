-- V22: Infinite-scale keyset/cursor pagination & retention purge indexes.
-- Ensures page 1 and page 100,000 execute in O(log N) constant time with zero OFFSET scan.

CREATE INDEX IF NOT EXISTS idx_memories_user_active_created_id
    ON public.memories (user_id, created_at DESC, id DESC)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_user_segment_active_created_id
    ON public.memories (user_id, segment_id, created_at DESC, id DESC)
    WHERE archived = FALSE;

-- Fast bounded retention purge for processed outbox rows (prevents infinite table bloat).
CREATE INDEX IF NOT EXISTS idx_outbox_processed_at
    ON public.outbox_events (processed_at)
    WHERE status = 'PROCESSED';

-- Fast cleanup for expired/used password reset tokens.
CREATE INDEX IF NOT EXISTS idx_password_reset_expires_at
    ON public.password_reset_tokens (expires_at);
