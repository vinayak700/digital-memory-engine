-- V34: Partial index for fast labeled-event gate counts and breakdown scans (Phase M0/M2).

CREATE INDEX IF NOT EXISTS idx_ml_rank_impr_labeled
    ON public.ml_rank_impressions (id)
    WHERE label_score <> 0;
