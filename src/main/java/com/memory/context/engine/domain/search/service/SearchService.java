package com.memory.context.engine.domain.search.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.search.api.dto.SearchRequest;
import com.memory.context.engine.domain.search.api.dto.SearchResult;
import com.memory.context.engine.domain.search.strategy.SearchStrategyFactory;
import com.memory.context.engine.infrastructure.cache.CacheNames;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service for hybrid semantic + full-text similarity search.
 * Results are strictly user-scoped with:
 * 1. Bounded L1 Caffeine cache (sub-ms repeat reads, zero Upstash TLS hop)
 * 2. Single-flight per-key coalescing (prevents cache-stampede herds under concurrent identical queries)
 * 3. L2 Redis cache for cross-node sharing
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SearchService {

    private final SearchStrategyFactory searchStrategyFactory;
    private final JdbcTemplate jdbcTemplate;

    private final Cache<String, List<SearchResult>> l1Cache = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(Duration.ofSeconds(60))
            .build();

    private final ConcurrentHashMap<String, CompletableFuture<List<SearchResult>>> inFlight =
            new ConcurrentHashMap<>();

    @Cacheable(
            value = CacheNames.SEARCH,
            key = "'user:' + #root.target.getCurrentUser() + ':q:' + (#request.query == null ? '' : #request.query.trim().toLowerCase(T(java.util.Locale).ROOT)) + ':l:' + T(java.lang.Math).max(1, T(java.lang.Math).min(#request.limit, 50)) + ':t:' + (#request.similarityThreshold == null ? 0.0 : #request.similarityThreshold)")
    public List<SearchResult> search(SearchRequest request) {
        String userId = getCurrentUser();
        String normQ = request.getQuery() == null ? "" : request.getQuery().trim().toLowerCase(java.util.Locale.ROOT);
        int boundedLimit = Math.max(1, Math.min(request.getLimit(), 50));
        double normThreshold = request.getSimilarityThreshold() == null ? 0.0 : request.getSimilarityThreshold();
        String key = "user:" + userId + ":q:" + normQ + ":l:" + boundedLimit + ":t:" + normThreshold;

        List<SearchResult> l1Hit = l1Cache.getIfPresent(key);
        if (l1Hit != null) {
            return l1Hit;
        }

        // Single-flight coalescing: N concurrent identical misses execute 1 Gemini + DB query
        CompletableFuture<List<SearchResult>> created = new CompletableFuture<>();
        CompletableFuture<List<SearchResult>> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            return existing.join();
        }
        try {
            log.debug("Searching memories for user: {}, query: '{}'", userId, request.getQuery());
            List<SearchResult> res = new java.util.ArrayList<>(
                    searchStrategyFactory.getDefaultStrategy().search(request, userId));
            l1Cache.put(key, res);
            created.complete(res);
            return res;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(key, created);
        }
    }

    public void evictL1ForUser(String userId) {
        if (userId == null || userId.isBlank()) return;
        String prefix = "user:" + userId + ":";
        l1Cache.asMap().keySet().removeIf(k -> k.startsWith(prefix));
    }

    public List<SearchResult> findSimilar(Long memoryId, int limit) {
        return findSimilarForUser(memoryId, getCurrentUser(), limit);
    }

    public List<SearchResult> findSimilarForUser(Long memoryId, String userId, int limit) {
        log.debug("Finding similar memories to: {} for user: {}", memoryId, userId);

        return jdbcTemplate.query(
                """
                        SELECT m2.id, m2.title, m2.content,
                               1 - (m2.embedding <=> m1.embedding) AS similarity
                        FROM memories m1
                        JOIN memories m2 ON m1.id != m2.id
                            AND m2.user_id = ?
                            AND m2.archived = false
                            AND m2.embedding IS NOT NULL
                        WHERE m1.id = ?
                          AND m1.user_id = ?
                          AND m1.embedding IS NOT NULL
                        ORDER BY m2.embedding <=> m1.embedding ASC
                        LIMIT ?
                        """,
                (rs, rowNum) -> SearchResult.builder()
                        .id(rs.getLong("id"))
                        .title(rs.getString("title"))
                        .content(rs.getString("content"))
                        .similarityScore(rs.getDouble("similarity"))
                        .build(),
                userId, memoryId, userId, Math.max(1, Math.min(limit, 50)));
    }

    public String getCurrentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
