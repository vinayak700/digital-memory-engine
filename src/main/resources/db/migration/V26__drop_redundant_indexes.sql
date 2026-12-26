-- V26: Drop strictly shadowed redundant indexes discovered during 20,000-memory chaos audit.
-- Reduces index write amplification, RAM footprint, and vacuum overhead with zero query plan regressions.

-- Shadowed by idx_memories_user_active_created_id (user_id, created_at DESC, id DESC)
DROP INDEX IF EXISTS idx_memories_user_active_created;

-- Shadowed by idx_memories_user_segment_active_created_id (user_id, segment_id, created_at DESC, id DESC)
DROP INDEX IF EXISTS idx_memories_user_segment_active;

-- Shadowed by idx_memory_outcomes_memory_covering (memory_id) INCLUDE (satisfaction_score)
DROP INDEX IF EXISTS idx_memory_outcomes_memory_id;

-- Shadowed by idx_relationships_active_strength (source_memory_id, strength DESC, co_activation_count DESC)
DROP INDEX IF EXISTS idx_relationships_source;

-- Shadowed by idx_memory_rel_target_strength (target_memory_id, strength DESC, co_activation_count DESC)
DROP INDEX IF EXISTS idx_relationships_target;

-- Shadowed by idx_relationships_type_strength (relationship_type, strength DESC)
DROP INDEX IF EXISTS idx_relationships_type;
