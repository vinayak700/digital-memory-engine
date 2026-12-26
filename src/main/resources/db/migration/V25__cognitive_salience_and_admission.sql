-- V25: Amygdala-inspired emotional/stakes salience tagging + covering index
-- Helps high-stakes breakthroughs, incidents, regrets, and decisions rise above routine logs.

ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS salience_type VARCHAR(20) NOT NULL DEFAULT 'ROUTINE',
    ADD COLUMN IF NOT EXISTS salience_weight DOUBLE PRECISION NOT NULL DEFAULT 1.0;

-- One-shot deterministic backfill for existing memories based on importance & content cues
UPDATE public.memories
SET salience_type = CASE
        WHEN LOWER(title || ' ' || content) ~ '\m(incident|outage|crash|bug|failure|failed|broke|starvation|timeout|spike|500|deadlock|regression|leak|bottleneck)\M' THEN 'FRICTION'
        WHEN LOWER(title || ' ' || content) ~ '\m(regret|mistake|should have|wrong|lesson|postmortem|never again|avoid)\M' THEN 'REGRET'
        WHEN LOWER(title || ' ' || content) ~ '\m(decided|decision|chose|trade-off|tradeoff|switched|migrated|architecture|strategy|plan)\M' THEN 'DECISION'
        WHEN LOWER(title || ' ' || content) ~ '\m(breakthrough|slashed|solved|fixed|resolved|dropped|faster|optimization|discovered|realized|aha)\M' THEN 'BREAKTHROUGH'
        WHEN importance_score >= 8 THEN 'INSIGHT'
        ELSE 'ROUTINE'
    END,
    salience_weight = CASE
        WHEN LOWER(title || ' ' || content) ~ '\m(regret|mistake|should have|wrong|lesson|postmortem|never again|avoid)\M' THEN 1.38
        WHEN LOWER(title || ' ' || content) ~ '\m(breakthrough|slashed|solved|fixed|resolved|dropped|faster|optimization|discovered|realized|aha)\M' THEN 1.32
        WHEN LOWER(title || ' ' || content) ~ '\m(incident|outage|crash|bug|failure|failed|broke|starvation|timeout|spike|500|deadlock|regression|leak|bottleneck)\M' THEN 1.28
        WHEN LOWER(title || ' ' || content) ~ '\m(decided|decision|chose|trade-off|tradeoff|switched|migrated|architecture|strategy|plan)\M' THEN 1.22
        WHEN importance_score >= 8 THEN 1.18
        WHEN importance_score <= 3 THEN 0.88
        ELSE 1.0
    END
WHERE salience_type = 'ROUTINE' AND salience_weight = 1.0;

CREATE INDEX IF NOT EXISTS idx_memories_salience_active
    ON public.memories (user_id, salience_weight DESC, activation_score DESC)
    WHERE archived = FALSE;
