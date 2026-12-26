package com.memory.context.engine.domain.search.service;

import java.util.Optional;

/**
 * Pluggable dense embedding provider.
 * Default Phase 1 implementation uses Gemini API; Phase 2/3 can swap in a local Python FastAPI sidecar.
 */
public interface EmbeddingProvider {

    /**
     * Generates a dense embedding for a document being stored/indexed.
     */
    Optional<float[]> embedDocument(String text);

    /**
     * Generates a dense embedding for a user search query.
     */
    Optional<float[]> embedQuery(String query);

    /**
     * Expected vector dimensionality matching the pgvector column.
     */
    int getDimension();

    /**
     * Provider identifier for logging and diagnostics.
     */
    String getProviderName();
}
