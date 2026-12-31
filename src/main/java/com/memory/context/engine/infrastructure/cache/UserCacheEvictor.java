package com.memory.context.engine.infrastructure.cache;

import com.memory.context.engine.domain.intelligence.cache.SemanticCacheService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Strictly user-scoped, post-commit, fail-open cache invalidator.
 * - Eliminates cross-tenant cache.clear() / allEntries=true wipes
 * - Eliminates pre-commit stale cache repopulation races via TransactionSynchronization.afterCommit()
 * - Runs off the HTTP write path on the bounded application taskExecutor (never ForkJoinPool.commonPool())
 * - Escapes Redis glob characters in userId before SCAN MATCH
 * - Clears ALL semantic answer cache namespaces for the user (including BYOK |llm:* and |mode:*)
 */
@Slf4j
@Component
public class UserCacheEvictor {

    public static final String ANSWERS_CACHE = CacheNames.ANSWERS;

    private final CacheManager cacheManager;
    private final RedisTemplate<String, Object> redisTemplate;
    private final org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;
    private final SemanticCacheService semanticCacheService;
    private final Executor taskExecutor;
    private final org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.search.service.SearchService> searchServiceProvider;
    private final org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.cognition.BrainXRayService> xrayServiceProvider;
    private final org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.cognition.BrainDigestService> digestServiceProvider;

    public UserCacheEvictor(
            CacheManager cacheManager,
            RedisTemplate<String, Object> redisTemplate,
            org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate,
            SemanticCacheService semanticCacheService,
            @Qualifier("taskExecutor") Executor taskExecutor,
            org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.search.service.SearchService> searchServiceProvider,
            org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.cognition.BrainXRayService> xrayServiceProvider,
            org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.cognition.BrainDigestService> digestServiceProvider) {
        this.cacheManager = cacheManager;
        this.redisTemplate = redisTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
        this.semanticCacheService = semanticCacheService;
        this.taskExecutor = taskExecutor;
        this.searchServiceProvider = searchServiceProvider;
        this.xrayServiceProvider = xrayServiceProvider;
        this.digestServiceProvider = digestServiceProvider;
    }

    /**
     * Evicts all user-scoped caches (memories, lists, search, graph, xray, semantic answers).
     * If called inside an active Spring transaction, defers execution until afterCommit().
     */
    public void evictAllForUser(String userId, Long memoryId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        runAfterCommit(() -> {
            evictSingleMemory(userId, memoryId);
            evictL1SearchAndXRay(userId);
            taskExecutor.execute(() -> {
                String escaped = escapeRedisGlob(userId);
                safeDeletePattern(() -> {
                    if (memoryId == null) {
                        deleteKeysByPattern(CacheNames.MEMORIES + "::user:" + escaped + ":*");
                    }
                    deleteKeysByPattern(CacheNames.MEMORY_LISTS + "::user:" + escaped + ":*");
                    deleteKeysByPattern(CacheNames.SEARCH + "::user:" + escaped + ":*");
                    deleteKeysByPattern(CacheNames.GRAPH + "::user:" + escaped + ":*");
                }, userId);
                safeClearAnswers(userId);
                CacheInvalidationPubSubConfig.publish(stringRedisTemplate, "ALL", userId);
            });
        });
    }

    /**
     * Evicts only graph & X-Ray caches for a user (post-commit, non-blocking).
     */
    public void evictGraphForUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        runAfterCommit(() -> {
            var xray = xrayServiceProvider.getIfAvailable();
            if (xray != null) xray.evictL1ForUser(userId);
            var digest = digestServiceProvider.getIfAvailable();
            if (digest != null) digest.evict(userId);
            taskExecutor.execute(() -> {
                String escaped = escapeRedisGlob(userId);
                safeDeletePattern(() -> deleteKeysByPattern(CacheNames.GRAPH + "::user:" + escaped + ":*"), userId);
                CacheInvalidationPubSubConfig.publish(stringRedisTemplate, "GRAPH", userId);
            });
        });
    }

    /**
     * Evicts search, graph, X-Ray, and semantic answer caches (e.g. after outcome feedback changes rankings).
     */
    public void evictDiscoveryForUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        runAfterCommit(() -> {
            evictL1SearchAndXRay(userId);
            taskExecutor.execute(() -> {
                String escaped = escapeRedisGlob(userId);
                safeDeletePattern(() -> {
                    deleteKeysByPattern(CacheNames.SEARCH + "::user:" + escaped + ":*");
                    deleteKeysByPattern(CacheNames.GRAPH + "::user:" + escaped + ":*");
                }, userId);
                safeClearAnswers(userId);
                CacheInvalidationPubSubConfig.publish(stringRedisTemplate, "DISCOVERY", userId);
            });
        });
    }

    private void evictL1SearchAndXRay(String userId) {
        var search = searchServiceProvider.getIfAvailable();
        if (search != null) search.evictL1ForUser(userId);
        var xray = xrayServiceProvider.getIfAvailable();
        if (xray != null) xray.evictL1ForUser(userId);
        var digest = digestServiceProvider.getIfAvailable();
        if (digest != null) digest.evict(userId);
    }

    private void evictSingleMemory(String userId, Long memoryId) {
        if (memoryId == null) {
            return;
        }
        try {
            Cache memoriesCache = cacheManager.getCache(CacheNames.MEMORIES);
            if (memoriesCache != null) {
                memoriesCache.evict("user:" + userId + ":id:" + memoryId);
            }
        } catch (Exception e) {
            log.warn("Fail-open cache eviction skipped for memory={}: {}", memoryId, e.getMessage());
        }
    }

    private void safeClearAnswers(String userId) {
        try {
            semanticCacheService.clearUserNamespacesByPrefix(ANSWERS_CACHE, userId);
        } catch (Exception e) {
            log.warn("Fail-open semantic cache invalidation skipped for user={}: {}", userId, e.getMessage());
        }
    }

    private void safeDeletePattern(Runnable action, String userId) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("Fail-open async cache eviction skipped for user={}: {}", userId, e.getMessage());
        }
    }

    private void deleteKeysByPattern(String pattern) {
        Set<String> keys = new HashSet<>();
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            try (Cursor<byte[]> cursor = connection.keyCommands().scan(
                    ScanOptions.scanOptions().match(pattern).count(100).build())) {
                while (cursor.hasNext()) {
                    keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
                }
            }
            return null;
        });
        if (!keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    public static String escapeRedisGlob(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\\' || c == '*' || c == '?' || c == '[' || c == ']') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
