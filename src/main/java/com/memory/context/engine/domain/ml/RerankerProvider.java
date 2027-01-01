package com.memory.context.engine.domain.ml;

import java.util.List;
import java.util.Optional;

/**
 * Cloud-agnostic Stage-3 reranker contract (Phase M1a).
 * Implementations score candidate documents against a query in [0.0, 1.0].
 * Must be strictly fail-open: return Optional.empty() when disabled, timed out, or unavailable.
 */
public interface RerankerProvider {

    boolean isEnabled();

    boolean isShadowMode();

    String getVersion();

    /**
     * Scores candidate documents in input order, returning values in [0.0, 1.0].
     * Returns Optional.empty() if disabled, input is empty, or scoring fails/times out.
     */
    Optional<double[]> score(String query, List<String> documents);
}
