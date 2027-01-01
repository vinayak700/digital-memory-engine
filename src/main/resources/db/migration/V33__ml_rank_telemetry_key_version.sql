-- V33: Add HMAC key_version to ml_rank_impressions (Phase M0 hardening).
-- Enables distinguishing rows across future BRAIN_MASTER_KEY / HMAC key rotations.

ALTER TABLE public.ml_rank_impressions
    ADD COLUMN IF NOT EXISTS key_version SMALLINT NOT NULL DEFAULT 1;

CREATE INDEX IF NOT EXISTS idx_ml_rank_impr_user_kv_mem_recent
    ON public.ml_rank_impressions (user_hash, key_version, memory_id_hash, created_at DESC);
