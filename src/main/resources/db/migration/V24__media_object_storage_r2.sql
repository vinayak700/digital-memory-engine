-- V24: Prepare memory_media for Cloudflare R2 / S3-compatible object storage
-- Keeps `data` column nullable for zero-downtime dual-read & gradual backfill from BYTEA to R2.

ALTER TABLE public.memory_media
    ALTER COLUMN data DROP NOT NULL;

ALTER TABLE public.memory_media
    ADD COLUMN IF NOT EXISTS storage_provider VARCHAR(16) NOT NULL DEFAULT 'POSTGRES',
    ADD COLUMN IF NOT EXISTS object_key VARCHAR(512),
    ADD COLUMN IF NOT EXISTS etag VARCHAR(128);

CREATE UNIQUE INDEX IF NOT EXISTS idx_memory_media_object_key
    ON public.memory_media (object_key)
    WHERE object_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_memory_media_storage_backfill
    ON public.memory_media (id)
    WHERE storage_provider = 'POSTGRES' AND data IS NOT NULL;
