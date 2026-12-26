package com.memory.context.engine.domain.search.service;

import com.memory.context.engine.domain.search.api.dto.SearchResult;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HybridRerankerTest {

    private final HybridReranker reranker = new HybridReranker();
    private final Instant now = Instant.now();

    private HybridReranker.RerankCandidate candidate(
            long id, String title, String content, double rrf, double rawSim,
            int importance, Double outcome, int degree, List<String> tags, int daysAgo) {
        return new HybridReranker.RerankCandidate(
                SearchResult.builder().id(id).title(title).content(content).similarityScore(rawSim).build(),
                rrf, rawSim, importance, outcome, degree, tags,
                now.minus(daysAgo, ChronoUnit.DAYS));
    }

    @Test
    void promotesExactTitleAndPhraseMatchOverGenericBodyHit() {
        var generic = candidate(1, "Weekly engineering sync", "We talked briefly about latency and caching.", 0.85, 0.72, 6, null, 2, List.of("notes"), 5);
        var exact = candidate(2, "HikariCP pool exhaustion fix", "Exact notes on HikariCP pool exhaustion during flash sale.", 0.80, 0.70, 6, null, 2, List.of("backend"), 5);

        List<SearchResult> ranked = reranker.rerank("HikariCP pool exhaustion", List.of(generic, exact), 5, now);

        assertEquals(2L, ranked.get(0).getId());
        assertTrue(ranked.get(0).getSimilarityScore() > ranked.get(1).getSimilarityScore());
    }

    @Test
    void preservesTechnicalTokensLikeCppAndDotNet() {
        var noise = candidate(1, "Team coffee chat", "Great meeting discussing upcoming travel plans.", 0.70, 0.60, 5, null, 1, List.of("misc"), 2);
        var tech = candidate(2, "Migrating C++ and .NET gateway", "Optimized C++ parser and .NET worker throughput.", 0.68, 0.58, 5, null, 1, List.of("dotnet", "cpp"), 2);

        List<SearchResult> ranked = reranker.rerank("C++ .NET gateway", List.of(noise, tech), 5, now);

        assertEquals(2L, ranked.get(0).getId());
    }

    @Test
    void boostsProvenFiveStarOutcomeOverUnratedOrPoorOutcome() {
        var poor = candidate(1, "Redis caching attempt", "Caching plan notes.", 0.82, 0.75, 7, 1.5, 2, List.of("redis"), 4);
        var proven = candidate(2, "Redis caching attempt", "Caching plan notes.", 0.82, 0.75, 7, 5.0, 2, List.of("redis"), 4);

        List<SearchResult> ranked = reranker.rerank("Redis caching", List.of(poor, proven), 5, now);

        assertEquals(2L, ranked.get(0).getId());
        assertTrue(ranked.get(0).getSimilarityScore() > ranked.get(1).getSimilarityScore());
    }

    @Test
    void respectsRequestedLimitAndBoundsScoresToUnitInterval() {
        var c1 = candidate(1, "Alpha beta", "Alpha beta gamma", 1.0, 1.0, 10, 5.0, 20, List.of("alpha", "beta"), 0);
        var c2 = candidate(2, "Alpha", "Something", 0.5, 0.5, 5, null, 0, List.of(), 100);
        var c3 = candidate(3, "Unrelated", "Nothing here", 0.0, 0.0, 1, 1.0, 0, List.of(), 500);

        List<SearchResult> ranked = reranker.rerank("alpha beta", List.of(c1, c2, c3), 2, now);

        assertEquals(2, ranked.size());
        assertTrue(ranked.get(0).getSimilarityScore() <= 1.0 && ranked.get(0).getSimilarityScore() >= 0.0);
        assertTrue(ranked.get(1).getSimilarityScore() <= 1.0 && ranked.get(1).getSimilarityScore() >= 0.0);
    }

    @Test
    void mmrDampensNearDuplicatesToKeepDistinctAngles() {
        var dup1 = candidate(1, "Redis cache timeout fix", "Redis cache timeout happened under load and was fixed with TTL.", 0.90, 0.85, 7, null, 2, List.of("redis"), 2);
        var dup2 = candidate(2, "Redis cache timeout fix copy", "Redis cache timeout happened under load and was fixed with TTL.", 0.89, 0.84, 7, null, 2, List.of("redis"), 2);
        var distinct = candidate(3, "Redis timeout circuit breaker fallback", "Added fail-open fallback when Redis cluster hits a timeout during spikes.", 0.86, 0.81, 7, null, 2, List.of("resilience"), 2);

        List<SearchResult> ranked = reranker.rerank("Redis timeout", List.of(dup1, dup2, distinct), 2, now);

        assertEquals(2, ranked.size());
        assertTrue(ranked.stream().anyMatch(r -> r.getId() == 3L));
        assertFalse(ranked.stream().anyMatch(r -> r.getId() == 2L));
    }
}
