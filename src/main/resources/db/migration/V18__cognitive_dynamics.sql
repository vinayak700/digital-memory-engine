-- V18: Cognitive Dynamics Engine (ACT-R Activation, FSRS Stability/Difficulty,
-- Predictive-Coding Surprise Score, and Hebbian Co-Activation Plasticity)

ALTER TABLE memories
    ADD COLUMN IF NOT EXISTS recall_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS last_recalled_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS stability_days DOUBLE PRECISION NOT NULL DEFAULT 7.0,
    ADD COLUMN IF NOT EXISTS difficulty DOUBLE PRECISION NOT NULL DEFAULT 0.5,
    ADD COLUMN IF NOT EXISTS surprise_score DOUBLE PRECISION NOT NULL DEFAULT 0.5,
    ADD COLUMN IF NOT EXISTS activation_score DOUBLE PRECISION NOT NULL DEFAULT 0.5;

ALTER TABLE memory_relationships
    ADD COLUMN IF NOT EXISTS co_activation_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS last_activated_at TIMESTAMPTZ;

-- Covering indexes for O(log n) Cognitive Recall Router scans (PANORAMA & Surprise feeds)
CREATE INDEX IF NOT EXISTS idx_memories_user_activation
    ON memories (user_id, activation_score DESC, created_at DESC)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_memories_user_surprise
    ON memories (user_id, surprise_score DESC, created_at DESC)
    WHERE archived = FALSE;

CREATE INDEX IF NOT EXISTS idx_relationships_active_strength
    ON memory_relationships (source_memory_id, strength DESC, co_activation_count DESC);
