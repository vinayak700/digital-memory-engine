-- V29: Blind-index HMAC-SHA256 token array for encrypted memory keyword search
-- Allows fast GIN-indexed keyword lookup without storing plaintext words in SQL indexes.

ALTER TABLE public.memories
    ADD COLUMN IF NOT EXISTS search_tokens TEXT[];

CREATE INDEX IF NOT EXISTS idx_memories_search_tokens_gin
    ON public.memories USING GIN (search_tokens)
    WHERE search_tokens IS NOT NULL AND archived = FALSE;
