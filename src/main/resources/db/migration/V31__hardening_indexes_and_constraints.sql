-- V31: Drop dead trigram indexes, add NOT VALID CHECK constraints, and add missing FK/query indexes.

DROP INDEX IF EXISTS idx_memories_title_trgm;
DROP INDEX IF EXISTS idx_memories_content_trgm;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_reminders_status') THEN
        ALTER TABLE public.reminders
            ADD CONSTRAINT chk_reminders_status
            CHECK (status IN ('PENDING', 'DONE', 'CANCELLED')) NOT VALID;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_reminders_repeat_rule') THEN
        ALTER TABLE public.reminders
            ADD CONSTRAINT chk_reminders_repeat_rule
            CHECK (repeat_rule IN ('NONE', 'DAILY', 'WEEKLY')) NOT VALID;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_memories_adaptive_weight') THEN
        ALTER TABLE public.memories
            ADD CONSTRAINT chk_memories_adaptive_weight
            CHECK (adaptive_weight >= 0.50 AND adaptive_weight <= 2.00) NOT VALID;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_relationships_usage_boost') THEN
        ALTER TABLE public.memory_relationships
            ADD CONSTRAINT chk_relationships_usage_boost
            CHECK (usage_boost >= 0.00 AND usage_boost <= 0.50) NOT VALID;
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_reminders_user_due_all
    ON public.reminders (user_id, due_at);

CREATE INDEX IF NOT EXISTS idx_reminders_memory_id
    ON public.reminders (memory_id)
    WHERE memory_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_signal_events_memory_id
    ON public.memory_signal_events (memory_id)
    WHERE memory_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_signal_events_edge_id
    ON public.memory_signal_events (edge_id)
    WHERE edge_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_signal_events_created_at
    ON public.memory_signal_events (created_at);

CREATE INDEX IF NOT EXISTS idx_memories_title_trgm_plain
    ON public.memories USING gin (LOWER(title) gin_trgm_ops)
    WHERE title NOT LIKE 'enc:v1:%' AND archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_content_trgm_plain
    ON public.memories USING gin (LOWER(content) gin_trgm_ops)
    WHERE title NOT LIKE 'enc:v1:%' AND archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_relationships_strength_coact
    ON public.memory_relationships (strength DESC, co_activation_count DESC);

CREATE INDEX IF NOT EXISTS idx_outbox_dead_letter_created_at
    ON public.outbox_events (created_at)
    WHERE status = 'DEAD_LETTER';
