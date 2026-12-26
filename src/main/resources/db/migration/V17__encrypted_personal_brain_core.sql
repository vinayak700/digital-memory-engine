-- V17: AES-256-GCM Encrypted Personal Brain Model Core + Memory Segments (Cognitive Rooms)

-- 1. Per-user wrapped master encryption keys (enables true crypto-shredding on account deletion)
CREATE TABLE IF NOT EXISTS user_encryption_keys (
    user_id VARCHAR(255) PRIMARY KEY,
    wrapped_dek BYTEA NOT NULL,
    wrap_iv BYTEA NOT NULL,
    key_version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 2. Personalized Memory Segments ("Cognitive Rooms" with privacy firewalls & custom outcome lenses)
CREATE TABLE IF NOT EXISTS memory_segments (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(255) NOT NULL,
    name VARCHAR(80) NOT NULL,
    slug VARCHAR(80) NOT NULL,
    icon VARCHAR(32) NOT NULL DEFAULT 'layers',
    color VARCHAR(24) NOT NULL DEFAULT '#6366f1',
    outcome_lens VARCHAR(160) NOT NULL DEFAULT 'Usefulness & real-world impact',
    decay_days INTEGER NOT NULL DEFAULT 90,
    privacy_level VARCHAR(24) NOT NULL DEFAULT 'PRIVATE',
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_memory_segments_user_slug UNIQUE (user_id, slug)
);

CREATE INDEX IF NOT EXISTS idx_memory_segments_user
    ON memory_segments (user_id);

-- 3. Additive bi-temporal + segment columns on memories (preserves all existing rows)
ALTER TABLE memories
    ADD COLUMN IF NOT EXISTS segment_id BIGINT REFERENCES memory_segments(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS valid_from TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS valid_until TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_memories_user_segment_active
    ON memories (user_id, segment_id, created_at DESC)
    WHERE archived = FALSE;

-- 4. Immutable, versioned, AES-256-GCM encrypted Personal Brain Model snapshots
CREATE TABLE IF NOT EXISTS personal_brain_models (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(255) NOT NULL,
    segment_id BIGINT REFERENCES memory_segments(id) ON DELETE CASCADE,
    scope_key VARCHAR(64) NOT NULL DEFAULT 'GLOBAL',
    version INTEGER NOT NULL,
    ciphertext BYTEA NOT NULL,
    iv BYTEA NOT NULL,
    hkdf_salt BYTEA NOT NULL,
    key_version INTEGER NOT NULL DEFAULT 1,
    is_current BOOLEAN NOT NULL DEFAULT TRUE,
    delta_summary TEXT,
    source_memory_count INTEGER NOT NULL DEFAULT 0,
    last_source_memory_id BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_brain_user_scope_version UNIQUE (user_id, scope_key, version)
);

CREATE INDEX IF NOT EXISTS idx_brain_models_lookup
    ON personal_brain_models (user_id, scope_key, is_current, version DESC);

-- 5. Incremental sleep-time consolidation state (O(delta) processing)
CREATE TABLE IF NOT EXISTS brain_consolidation_state (
    id BIGSERIAL PRIMARY KEY,
    user_id VARCHAR(255) NOT NULL,
    scope_key VARCHAR(64) NOT NULL DEFAULT 'GLOBAL',
    last_source_memory_id BIGINT NOT NULL DEFAULT 0,
    last_consolidated_at TIMESTAMPTZ,
    total_consolidations INTEGER NOT NULL DEFAULT 0,
    last_delta_ops INTEGER NOT NULL DEFAULT 0,
    status VARCHAR(24) NOT NULL DEFAULT 'IDLE',
    last_error TEXT,
    CONSTRAINT uq_brain_consolidation_user_scope UNIQUE (user_id, scope_key)
);
