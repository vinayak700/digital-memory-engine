-- =========================================================================
-- V14: Typed, Directional, Explainable Knowledge Graph Edges + Outcome Index
-- Additive & idempotent.
-- =========================================================================

ALTER TABLE public.memory_relationships
    ADD COLUMN IF NOT EXISTS reason TEXT;

ALTER TABLE public.memory_relationships
    ADD COLUMN IF NOT EXISTS auto_generated BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE public.memory_relationships
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ DEFAULT NOW();

-- Backfill auto_generated for legacy AUTO_LINKED rows
UPDATE public.memory_relationships
SET auto_generated = TRUE
WHERE relationship_type = 'AUTO_LINKED' AND auto_generated = FALSE;

-- Drop any legacy CHECK constraint on relationship_type if present
DO $$
DECLARE
    c record;
BEGIN
    FOR c IN
        SELECT con.conname
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
        WHERE nsp.nspname = 'public'
          AND rel.relname = 'memory_relationships'
          AND con.contype = 'c'
    LOOP
        EXECUTE format('ALTER TABLE public.memory_relationships DROP CONSTRAINT IF EXISTS %I', c.conname);
    END LOOP;
END $$;

-- Fast index for outcome-weighted retrieval ranking
CREATE INDEX IF NOT EXISTS idx_memory_outcomes_memory_id
    ON public.memory_outcomes (memory_id);

-- Composite index for faster undirected graph scans
CREATE INDEX IF NOT EXISTS idx_relationships_type_strength
    ON public.memory_relationships (relationship_type, strength DESC);
