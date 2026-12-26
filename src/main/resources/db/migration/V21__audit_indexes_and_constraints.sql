-- V21: High-impact composite/covering/FK indexes and dead index cleanup identified during full-stack audit.

-- 1. Align FTS GIN index with VectorSearchStrategy (queries use 'simple' dictionary, not 'english').
DROP INDEX IF EXISTS public.idx_memories_search_vector;
CREATE INDEX IF NOT EXISTS idx_memories_search_vector_simple
    ON public.memories
    USING GIN (to_tsvector('simple', COALESCE(title, '') || ' ' || COALESCE(content, '')))
    WHERE archived = FALSE;

-- 2. Drop duplicate/superseded indexes to reduce write amplification.
DROP INDEX IF EXISTS public.idx_memory_topics_memory;
DROP INDEX IF EXISTS public.idx_outbox_status_created;

-- 3. Covering & history indexes for memory_outcomes (hot across Search, Graph, X-Ray, Decide, Check-ins, Detail).
CREATE INDEX IF NOT EXISTS idx_memory_outcomes_memory_covering
    ON public.memory_outcomes (memory_id)
    INCLUDE (satisfaction_score);

CREATE INDEX IF NOT EXISTS idx_memory_outcomes_memory_recorded_desc
    ON public.memory_outcomes (memory_id, recorded_at DESC);

-- 4. Segment & delta consolidation indexes on memories.
CREATE INDEX IF NOT EXISTS idx_memories_user_active_id
    ON public.memories (user_id, id)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_user_segment_active_id
    ON public.memories (user_id, segment_id, id)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_user_segment_imp_created
    ON public.memories (user_id, segment_id, importance_score DESC, created_at DESC)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_segment_id_fk
    ON public.memories (segment_id)
    WHERE segment_id IS NOT NULL;

-- 5. Reverse edge lookup index for undirected graph walks & degree counts.
CREATE INDEX IF NOT EXISTS idx_memory_rel_target_strength
    ON public.memory_relationships (target_memory_id, strength DESC, co_activation_count DESC);

-- 6. FK index for segment deletion cascades on personal_brain_models.
CREATE INDEX IF NOT EXISTS idx_brain_models_segment_id
    ON public.personal_brain_models (segment_id)
    WHERE segment_id IS NOT NULL;

-- 7. Outbox stale-lock recovery & account-deletion cleanup indexes.
CREATE INDEX IF NOT EXISTS idx_outbox_processing_locked_at
    ON public.outbox_events (locked_at)
    WHERE status = 'PROCESSING';

CREATE INDEX IF NOT EXISTS idx_outbox_user_id
    ON public.outbox_events (user_id);

-- 8. Refresh token active session & expiry cleanup indexes.
CREATE INDEX IF NOT EXISTS idx_refresh_tokens_user_active
    ON public.refresh_tokens (user_id, created_at DESC)
    WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_refresh_tokens_expires_at
    ON public.refresh_tokens (expires_at);

-- 9. Media listing & case-insensitive topic lookup & audit timeline indexes.
CREATE INDEX IF NOT EXISTS idx_memory_media_memory_user_created
    ON public.memory_media (memory_id, user_id, created_at);

CREATE INDEX IF NOT EXISTS idx_topics_user_lower_name
    ON public.topics (user_id, LOWER(name));

CREATE INDEX IF NOT EXISTS idx_audit_events_user_occurred_desc
    ON public.audit_events (user_id, occurred_at DESC);
