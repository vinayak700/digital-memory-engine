-- V23: 1) Compress HNSW vector index to halfvec(768) (cuts RAM & storage by ~50% with near-zero recall loss)
--      2) Safely remove default V10 admin/admin123 account ONLY if it still uses the hardcoded default hash.

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_type WHERE typname = 'halfvec') THEN
        CREATE INDEX IF NOT EXISTS idx_memories_embedding_hnsw_halfvec
            ON public.memories
            USING hnsw ((embedding::halfvec(768)) halfvec_cosine_ops)
            WITH (m = 16, ef_construction = 64)
            WHERE archived = FALSE AND embedding IS NOT NULL;
        DROP INDEX IF EXISTS public.idx_memories_embedding_hnsw;
        DROP INDEX IF EXISTS public.memories_embedding_idx;
        RAISE NOTICE 'Migrated HNSW index to compressed halfvec(768)';
    ELSE
        RAISE NOTICE 'pgvector halfvec type not present; keeping existing vector(768) index';
    END IF;
END $$;

DELETE FROM public.users
WHERE username = 'admin'
  AND password = '$2a$10$dXJ3SW6G7P50lGmMkkmwe.20cQQubK3.HZWzG3YB1tlRy.fqvM/BG';
