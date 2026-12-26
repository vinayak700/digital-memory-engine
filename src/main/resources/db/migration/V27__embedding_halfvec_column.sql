-- V27: Convert memories.embedding column from full-precision vector(768) (TOASTed, ~78 MB / 20k rows)
-- to halfvec(768) (IEEE-754 float16, ~50% smaller RAM/disk/TOAST with near-zero recall loss).
-- Also replaces the expression HNSW index with a direct column halfvec HNSW index.

DROP INDEX IF EXISTS idx_memories_embedding_hnsw_halfvec;
DROP INDEX IF EXISTS idx_memories_embedding_hnsw;

ALTER TABLE memories
    ALTER COLUMN embedding TYPE halfvec(768)
    USING embedding::halfvec(768);

CREATE INDEX idx_memories_embedding_hnsw_halfvec
    ON memories USING hnsw (embedding halfvec_cosine_ops)
    WITH (m = 16, ef_construction = 64)
    WHERE (archived = false AND embedding IS NOT NULL);
