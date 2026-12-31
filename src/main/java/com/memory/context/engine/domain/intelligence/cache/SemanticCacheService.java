package com.memory.context.engine.domain.intelligence.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.intelligence.KeywordExtractionService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Strictly user-scoped Semantic Cache Service with:
 * 1. Caffeine L1 in-memory cache (sub-millisecond hits)
 * 2. User-namespaced Redis L2 inverted index (prevents cross-user data leaks)
 * 3. Pipelined batch Redis writes to minimize Upstash TLS round trips
 */
@Slf4j
@Service
public class SemanticCacheService {

    private final KeywordExtractionService keywordExtractionService;
    private final RedisTemplate<String, Object> redisTemplate;

    private Cache<String, SemanticCacheEntry> l1Cache;

    @Value("${semantic.cache.similarity-threshold:0.75}")
    private double similarityThreshold;

    @Value("${semantic.cache.enabled:true}")
    private boolean cacheEnabled;

    @Value("${semantic.cache.ttl-minutes:60}")
    private long ttlMinutes;

    @Value("${semantic.cache.l1-max-size:1000}")
    private int l1MaxSize;

    private static final String CACHE_INDEX_PREFIX = "semantic:index:";
    private static final String CACHE_ENTRY_PREFIX = "semantic:entry:";
    private static final String CACHE_INVERTED_INDEX_PREFIX = "semantic:inverted:";

    private static final Set<String> QUESTION_STOP_WORDS = Set.of(
            "did", "do", "does", "what", "when", "where", "which", "who", "why", "how",
            "is", "are", "was", "were", "will", "would", "could", "should", "can", "may",
            "i", "you", "we", "they", "he", "she", "it", "my", "your", "our", "their",
            "learn", "learned", "learning", "know", "knew", "knowing", "remember",
            "anything", "something", "nothing", "everything", "thing", "things",
            "related", "about", "regarding", "concerning", "to", "for", "with", "from",
            "a", "an", "the", "and", "or", "but", "have", "has", "had", "any", "some", "in");

    private static final Set<String> SHORT_TECH_TERMS = Set.of(
            "no", "r2", "s3", "ts", "js", "pg", "go", "ai", "ui", "ml", "db", "sql", "io", "git", "aws",
            "gcp", "c++", "c#");

    private static final Pattern NUMERIC_TOKEN_PATTERN = Pattern.compile("\\d+");
    private static final Pattern VERSION_TOKEN_PATTERN = Pattern.compile("^[vq]\\d+$");

    public SemanticCacheService(KeywordExtractionService keywordExtractionService,
            RedisTemplate<String, Object> redisTemplate) {
        this.keywordExtractionService = keywordExtractionService;
        this.redisTemplate = redisTemplate;
    }

    @PostConstruct
    public void init() {
        this.l1Cache = Caffeine.newBuilder()
                .maximumSize(l1MaxSize)
                .expireAfterWrite(ttlMinutes, TimeUnit.MINUTES)
                .recordStats()
                .build();
        log.info("Initialized L1 Caffeine semantic cache with maxSize={}, ttl={}min", l1MaxSize, ttlMinutes);
    }

    public Set<String> normalizeQuestion(String question) {
        if (question == null || question.isBlank()) {
            return Set.of();
        }

        String[] words = question.toLowerCase()
                .replaceAll("[^a-zA-Z0-9+#.\\s]", " ")
                .split("\\s+");

        Set<String> keywords = Arrays.stream(words)
                .map(String::trim)
                .filter(w -> !w.isEmpty())
                .filter(w -> w.length() > 2
                        || SHORT_TECH_TERMS.contains(w)
                        || NUMERIC_TOKEN_PATTERN.matcher(w).matches()
                        || VERSION_TOKEN_PATTERN.matcher(w).matches())
                .filter(w -> !QUESTION_STOP_WORDS.contains(w))
                .collect(Collectors.toCollection(HashSet::new));

        if (keywords.size() < 2) {
            List<String> rakeKeywords = keywordExtractionService.extractKeywords(question, 5);
            for (String kw : rakeKeywords) {
                keywords.addAll(Arrays.asList(kw.toLowerCase().split("\\s+")));
            }
            keywords.removeAll(QUESTION_STOP_WORDS);
        }

        return keywords;
    }

    public double calculateSimilarity(Set<String> set1, Set<String> set2) {
        if (set1.isEmpty() && set2.isEmpty()) {
            return 1.0;
        }
        if (set1.isEmpty() || set2.isEmpty()) {
            return 0.0;
        }

        Set<String> intersection = new HashSet<>(set1);
        intersection.retainAll(set2);

        Set<String> union = new HashSet<>(set1);
        union.addAll(set2);

        return (double) intersection.size() / union.size();
    }

    public SemanticCacheResult lookup(String cacheName, String userId, String question) {
        if (!cacheEnabled || userId == null || userId.isBlank()) {
            return SemanticCacheResult.miss();
        }

        Set<String> queryKeywords = normalizeQuestion(question);
        if (queryKeywords.isEmpty()) {
            return SemanticCacheResult.miss();
        }

        String ns = namespace(cacheName, userId);

        try {
            List<byte[]> invertedKeyBytes = queryKeywords.stream()
                    .map(kw -> (CACHE_INVERTED_INDEX_PREFIX + ns + ":" + hashToken(ns, kw))
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .toList();

            Set<byte[]> rawCandidates = redisTemplate.execute((RedisCallback<Set<byte[]>>) connection ->
                    connection.setCommands().sUnion(invertedKeyBytes.toArray(new byte[0][])));
            if (rawCandidates == null || rawCandidates.isEmpty()) {
                return SemanticCacheResult.miss();
            }

            List<String> candidateKeys = rawCandidates.stream()
                    .filter(Objects::nonNull)
                    .map(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8))
                    .filter(key -> key.startsWith(CACHE_ENTRY_PREFIX + ns + ":"))
                    .limit(100)
                    .toList();

            if (candidateKeys.isEmpty()) {
                return SemanticCacheResult.miss();
            }

            List<SemanticCacheEntry> entries = new ArrayList<>();
            List<String> keysToFetch = new ArrayList<>();

            for (String key : candidateKeys) {
                SemanticCacheEntry l1Entry = l1Cache.getIfPresent(key);
                if (l1Entry != null) {
                    entries.add(l1Entry);
                } else {
                    keysToFetch.add(key);
                }
            }

            if (!keysToFetch.isEmpty()) {
                List<Object> redisResults = redisTemplate.opsForValue().multiGet(keysToFetch);
                if (redisResults != null) {
                    for (int i = 0; i < keysToFetch.size(); i++) {
                        Object result = redisResults.get(i);
                        String entryKey = keysToFetch.get(i);
                        if (result instanceof SemanticCacheEntry entry) {
                            entries.add(entry);
                            l1Cache.put(entryKey, entry);
                        } else if (result == null) {
                            cleanupStaleInvertedIndexEntriesAsync(ns, entryKey, queryKeywords);
                        }
                    }
                }
            }

            SemanticCacheEntry bestMatch = null;
            double bestSimilarity = 0.0;

            for (SemanticCacheEntry entry : entries) {
                double similarity = calculateSimilarity(queryKeywords, entry.getNormalizedKeywords());
                if (similarity > bestSimilarity) {
                    bestSimilarity = similarity;
                    bestMatch = entry;
                }
            }

            if (bestMatch != null && bestSimilarity >= similarityThreshold) {
                log.debug("Semantic cache HIT (ns={}, similarity={})", ns, String.format("%.2f", bestSimilarity));
                return SemanticCacheResult.hit(bestMatch.getCachedValue(), bestSimilarity,
                        bestMatch.getOriginalQuestion());
            }

            return SemanticCacheResult.miss();
        } catch (Exception e) {
            log.warn("Semantic cache lookup error (ns={}): {}", ns, e.getMessage());
            return SemanticCacheResult.miss();
        }
    }

    public void store(String cacheName, String userId, String question, String value, double relevanceScore) {
        if (!cacheEnabled || userId == null || userId.isBlank()) {
            return;
        }

        Set<String> keywords = normalizeQuestion(question);
        if (keywords.isEmpty()) {
            return;
        }

        String ns = namespace(cacheName, userId);

        try {
            SemanticCacheEntry entry = new SemanticCacheEntry(question, keywords, value, relevanceScore);
            String joinedSorted = keywords.stream().sorted().collect(Collectors.joining("_"));
            String entryKey = CACHE_ENTRY_PREFIX + ns + ":" + hashToken(ns, "entry|" + joinedSorted);
            String indexKey = CACHE_INDEX_PREFIX + ns;
            Duration ttl = Duration.ofMinutes(ttlMinutes);

            // Single Redis pipeline batch collapses ~15 sequential Upstash TLS round trips into 1.
            // Entry values are AES-256-GCM encrypted by EncryptedRedisSerializer; set members are opaque blind-hashed keys.
            long ttlSeconds = ttl.toSeconds();
            redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                byte[] idxKeyBytes = indexKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                @SuppressWarnings("unchecked")
                var valSerializer = (org.springframework.data.redis.serializer.RedisSerializer<Object>) redisTemplate.getValueSerializer();
                byte[] entryKeyBytes = entryKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                byte[] entryValBytes = valSerializer.serialize(entry);
                byte[] entryRefBytes = entryKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);

                if (entryValBytes != null) {
                    connection.stringCommands().setEx(entryKeyBytes, ttlSeconds, entryValBytes);
                }
                connection.setCommands().sAdd(idxKeyBytes, entryRefBytes);
                connection.keyCommands().expire(idxKeyBytes, ttlSeconds);
                for (String keyword : keywords) {
                    byte[] invKeyBytes = (CACHE_INVERTED_INDEX_PREFIX + ns + ":" + hashToken(ns, keyword))
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    connection.setCommands().sAdd(invKeyBytes, entryRefBytes);
                    connection.keyCommands().expire(invKeyBytes, ttlSeconds);
                }
                return null;
            });

            l1Cache.put(entryKey, entry);
        } catch (Exception e) {
            log.warn("Semantic cache store error (ns={}): {}", ns, e.getMessage());
        }
    }

    public void clearUserCache(String cacheName, String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String ns = namespace(cacheName, userId);
        String indexKey = CACHE_INDEX_PREFIX + ns;

        // Always clear L1 entries for this user
        String entryPrefix = CACHE_ENTRY_PREFIX + ns + ":";
        l1Cache.asMap().keySet().removeIf(k -> k.startsWith(entryPrefix));

        try {
            byte[] idxBytes = indexKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Set<byte[]> entryKeysRaw = redisTemplate.execute((RedisCallback<Set<byte[]>>) connection ->
                    connection.setCommands().sMembers(idxBytes));
            if (entryKeysRaw != null && !entryKeysRaw.isEmpty()) {
                List<String> keysToDelete = entryKeysRaw.stream()
                        .filter(Objects::nonNull)
                        .map(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8))
                        .toList();
                redisTemplate.delete(keysToDelete);
            }
            redisTemplate.delete(indexKey);

            Set<String> invertedKeys = scanKeys(CACHE_INVERTED_INDEX_PREFIX + ns + ":*");
            if (!invertedKeys.isEmpty()) {
                redisTemplate.delete(invertedKeys);
            }
        } catch (Exception e) {
            log.warn("Error clearing semantic cache (ns={}): {}", ns, e.getMessage());
        }
    }

    public void clearUserNamespacesByPrefixL1Only(String cacheName, String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String basePrefix = cacheName + ":" + userId;
        String entryExactPrefix = CACHE_ENTRY_PREFIX + basePrefix + ":";
        String entrySuffixPrefix = CACHE_ENTRY_PREFIX + basePrefix + "|";
        l1Cache.asMap().keySet().removeIf(
                k -> k.startsWith(entryExactPrefix) || k.startsWith(entrySuffixPrefix));
    }

    /**
     * Clears ALL namespaces belonging to a userId (exact base userId plus any |mode:* or |llm:* suffixes)
     * across both L1 Caffeine and L2 Redis. Eliminates stale BYOK cached answers.
     */
    public void clearUserNamespacesByPrefix(String cacheName, String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        clearUserNamespacesByPrefixL1Only(cacheName, userId);
        String basePrefix = cacheName + ":" + userId;

        try {
            String escaped = escapeGlob(basePrefix);
            Set<String> keys = new HashSet<>();
            keys.addAll(scanKeys(CACHE_INDEX_PREFIX + escaped));
            keys.addAll(scanKeys(CACHE_INDEX_PREFIX + escaped + "|*"));
            keys.addAll(scanKeys(CACHE_ENTRY_PREFIX + escaped + ":*"));
            keys.addAll(scanKeys(CACHE_ENTRY_PREFIX + escaped + "|*"));
            keys.addAll(scanKeys(CACHE_INVERTED_INDEX_PREFIX + escaped + ":*"));
            keys.addAll(scanKeys(CACHE_INVERTED_INDEX_PREFIX + escaped + "|*"));
            if (!keys.isEmpty()) {
                redisTemplate.delete(keys);
            }
        } catch (Exception e) {
            log.warn("Error clearing semantic cache prefix (cache={}, user={}): {}", cacheName, userId, e.getMessage());
        }
    }

    @Async
    public void cleanupStaleInvertedIndexEntriesAsync(String namespace, String entryKey, Set<String> keywords) {
        if (keywords == null || keywords.isEmpty()) {
            return;
        }
        try {
            byte[] member = entryKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
                for (String kw : keywords) {
                    byte[] invKey = (CACHE_INVERTED_INDEX_PREFIX + namespace + ":" + hashToken(namespace, kw))
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    connection.setCommands().sRem(invKey, member);
                }
                return null;
            });
        } catch (Exception e) {
            log.debug("Failed async cleanup of stale cache entry: {}", e.getMessage());
        }
    }

    private String namespace(String cacheName, String userId) {
        return cacheName + ":" + userId;
    }

    /**
     * One-way SHA-256 hash scoped to namespace so zero plaintext question words appear in Redis keys.
     */
    static String hashToken(String ns, String token) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((ns + "|" + token).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString((ns + "|" + token).hashCode());
        }
    }

    private static String escapeGlob(String input) {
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

    private Set<String> scanKeys(String pattern) {
        Set<String> keys = new HashSet<>();
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            try (Cursor<byte[]> cursor = connection.keyCommands().scan(
                    ScanOptions.scanOptions().match(pattern).count(100).build())) {
                while (cursor.hasNext()) {
                    keys.add(new String(cursor.next(), java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                log.warn("Error scanning cache keys: {}", e.getMessage());
            }
            return null;
        });
        return keys;
    }

    public Map<String, Object> getStats(String cacheName, String userId) {
        String indexKey = CACHE_INDEX_PREFIX + namespace(cacheName, userId);
        Map<String, Object> stats = new HashMap<>();
        try {
            Long redisSize = redisTemplate.opsForSet().size(indexKey);
            stats.put("redisEntryCount", redisSize != null ? redisSize : 0);
            stats.put("l1CacheSize", l1Cache.estimatedSize());
            stats.put("l1HitRate", l1Cache.stats().hitRate());
            stats.put("enabled", cacheEnabled);
            stats.put("similarityThreshold", similarityThreshold);
        } catch (Exception e) {
            stats.put("error", e.getMessage());
        }
        return stats;
    }
}
