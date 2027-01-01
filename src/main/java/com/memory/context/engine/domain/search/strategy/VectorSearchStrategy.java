package com.memory.context.engine.domain.search.strategy;

import com.memory.context.engine.domain.search.api.dto.SearchRequest;
import com.memory.context.engine.domain.search.api.dto.SearchResult;
import com.memory.context.engine.domain.search.service.EmbeddingService;
import com.memory.context.engine.domain.search.service.HybridReranker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Composite Hybrid Retrieval Strategy:
 * Stage 1 (Recall): Dense pgvector HNSW + PostgreSQL websearch_to_tsquery('simple') + pg_trgm fuzzy fallback
 * Stage 2 (Fusion): Reciprocal Rank Fusion (RRF)
 * Stage 3 (Reranking): Deterministic cross-signal HybridReranker (exact phrase, IDF-weighted title/tag/body
 *   coverage, tech-symbol preservation, proven outcome satisfaction, importance, centrality, and recency)
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorSearchStrategy implements SearchStrategy {

    private static final double RRF_K = 60.0;
    private static final double WEIGHT_VECTOR = 1.2;
    private static final double WEIGHT_FTS = 1.0;
    private static final double WEIGHT_TRGM = 0.6;

    private final JdbcTemplate jdbcTemplate;
    private final EmbeddingService embeddingService;
    private final HybridReranker hybridReranker;
    private final PlatformTransactionManager transactionManager;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.ml.RankTelemetryService> telemetryProvider;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.ml.RerankerProvider> rerankerProvider;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.ml.ContextualBanditRrfRouter> banditRouterProvider;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.ml.LearnedRankerModel> learnedRankerProvider;

    private TransactionTemplate readOnlyTx() {
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setReadOnly(true);
        return tt;
    }

    @Override
    public String getName() {
        return "hybrid";
    }

    @Override
    public List<SearchResult> search(SearchRequest request, String userId) {
        String query = request.getQuery() == null ? "" : request.getQuery().trim();
        int limit = Math.max(1, Math.min(request.getLimit(), 50));
        if (query.isEmpty() || isStopWordOnlyQuery(query)) {
            return List.of();
        }

        var bandit = banditRouterProvider != null ? banditRouterProvider.getIfAvailable() : null;
        var fusionWeights = bandit != null
                ? bandit.routeWeights(query)
                : com.memory.context.engine.domain.ml.ContextualBanditRrfRouter.DEFAULT_WEIGHTS;
        double wVector = fusionWeights.vectorWeight();
        double wFts = fusionWeights.ftsWeight();
        double wTrgm = fusionWeights.trgmWeight();

        int candidateLimit = Math.max(limit * 4, 24);
        Map<Long, FusedCandidate> fused = new LinkedHashMap<>();

        // 1. Dense vector search
        Optional<float[]> queryEmbedding = embeddingService.embedQuery(query);
        if (queryEmbedding.isPresent()) {
            try {
                String vectorLiteral = EmbeddingService.arrayToVectorString(queryEmbedding.get());
                List<SearchResult> vectorResults = executeVectorSearch(vectorLiteral, userId, candidateLimit);
                accumulateRrf(fused, vectorResults, wVector);
            } catch (Exception e) {
                log.warn("Vector search failed, continuing with blind-index/FTS: {}", e.getMessage());
            }
        }

        // 2. Encrypted blind-index GIN keyword search (O(log N), zero plaintext in SQL index)
        try {
            List<SearchResult> blindResults = executeBlindTokenSearch(query, userId, candidateLimit);
            accumulateRrf(fused, blindResults, wFts);
        } catch (Exception e) {
            log.debug("Blind-index search skipped: {}", e.getMessage());
        }

        // 3. Multilingual-safe Full-Text Search (dual-read support for legacy unencrypted rows)
        if (fused.size() < Math.min(limit * 2, 12)) {
            try {
                List<SearchResult> ftsResults = executeFullTextSearch(query, userId, candidateLimit);
                accumulateRrf(fused, ftsResults, wFts);
            } catch (Exception e) {
                log.warn("FTS search failed, falling back to trigram/ILIKE: {}", e.getMessage());
            }
        }

        // 4. Trigram fuzzy search for extra recall only when vector + blind-index + FTS are sparse
        if (fused.size() < Math.min(limit, 5)) {
            try {
                List<SearchResult> trgmResults = executeTrigramSearch(query, userId, candidateLimit);
                accumulateRrf(fused, trgmResults, wTrgm);
            } catch (Exception e) {
                log.warn("Trigram search failed, falling back to ILIKE: {}", e.getMessage());
            }
        }

        // 5. Last-resort keyword OR LIKE fallback (matches legacy plaintext rows only)
        if (fused.isEmpty()) {
            try {
                List<SearchResult> likeResults = executeFallbackLikeSearch(query, userId, candidateLimit);
                accumulateRrf(fused, likeResults, wTrgm);
            } catch (Exception e) {
                log.warn("Fallback LIKE search failed: {}", e.getMessage());
            }
        }

        if (fused.isEmpty()) {
            return List.of();
        }

        // 4. Batched enrichment + Stage-2 cross-signal reranking
        Map<Long, EnrichmentSignals> signalsMap = fetchEnrichmentSignals(userId, fused.keySet());
        double maxRrf = fused.values().stream().mapToDouble(c -> c.rrfScore).max().orElse(1.0);
        List<HybridReranker.RerankCandidate> rerankCandidates = fused.values().stream()
                .map(c -> {
                    EnrichmentSignals sig = signalsMap.getOrDefault(c.result.getId(), EnrichmentSignals.EMPTY);
                    double normRrf = maxRrf > 0 ? c.rrfScore / maxRrf : 0.0;
                    return new HybridReranker.RerankCandidate(
                            c.result,
                            normRrf,
                            c.rawSimilarity,
                            sig.importanceScore,
                            sig.avgOutcome,
                            sig.degree,
                            sig.tags,
                            sig.createdAt,
                            sig.salienceWeight,
                            sig.adaptiveWeight);
                })
                .toList();

        com.memory.context.engine.domain.ml.RerankerProvider reranker =
                rerankerProvider != null ? rerankerProvider.getIfAvailable() : null;
        boolean rerankerActive = reranker != null && reranker.isEnabled();
        List<HybridReranker.RankedEntry> rankedEntries;
        String rankerVersion = "v0-heuristic";
        Map<Long, Double> ceById = Map.of();

        boolean hasNonShadowUnscoredTail = false;
        if (rerankerActive) {
            int stage3PoolSize = Math.max(limit, 20);
            List<HybridReranker.RankedEntry> poolEntries = new ArrayList<>(
                    hybridReranker.rerankWithFeaturesNoMmr(query, rerankCandidates, stage3PoolSize, Instant.now()));
            if (poolEntries.size() > 1) {
                List<String> docs = poolEntries.stream()
                        .map(e -> {
                            String t = e.result().getTitle() == null ? "" : e.result().getTitle();
                            String c = e.result().getContent() == null ? "" : e.result().getContent();
                            return t + "\n" + c;
                        })
                        .toList();
                Optional<double[]> maybeScores = reranker.score(query, docs);
                if (maybeScores.isPresent() && maybeScores.get().length > 0) {
                    double[] scores = maybeScores.get();
                    int scoredCount = Math.min(scores.length, poolEntries.size());
                    Map<Long, Double> scoredMap = new HashMap<>(scoredCount);
                    for (int i = 0; i < scoredCount; i++) {
                        double s = scores[i];
                        if (Double.isFinite(s)) {
                            scoredMap.put(poolEntries.get(i).result().getId(), s);
                        }
                    }
                    ceById = scoredMap;
                    if (!reranker.isShadowMode() && !scoredMap.isEmpty()) {
                        rankerVersion = reranker.getVersion();
                        List<HybridReranker.RankedEntry> scoredPrefix = new ArrayList<>(scoredCount);
                        List<HybridReranker.RankedEntry> unscoredTail = new ArrayList<>();
                        for (int i = 0; i < poolEntries.size(); i++) {
                            HybridReranker.RankedEntry e = poolEntries.get(i);
                            Double ce = i < scoredCount ? scoredMap.get(e.result().getId()) : null;
                            if (ce != null) {
                                double mixed = Math.max(0.0, Math.min(1.0,
                                        Math.round((0.65 * ce + 0.35 * e.heuristicScore()) * 1000.0) / 1000.0));
                                e.result().setSimilarityScore(mixed);
                                scoredPrefix.add(e);
                            } else {
                                unscoredTail.add(e);
                            }
                        }
                        scoredPrefix.sort(Comparator.comparingDouble(
                                (HybridReranker.RankedEntry e) -> e.result().getSimilarityScore()).reversed());
                        if (unscoredTail.isEmpty()) {
                            rankedEntries = hybridReranker.applyMmr(scoredPrefix, limit);
                        } else {
                            hasNonShadowUnscoredTail = true;
                            // Keep unscored tail strictly behind scored prefix while applying diversity to both
                            int prefixLimit = Math.min(limit, scoredPrefix.size());
                            List<HybridReranker.RankedEntry> mmrPrefix = hybridReranker.applyMmr(scoredPrefix, prefixLimit);
                            List<HybridReranker.RankedEntry> combined = new ArrayList<>(Math.min(limit, poolEntries.size()));
                            combined.addAll(mmrPrefix);
                            int remainingSlots = limit - combined.size();
                            if (remainingSlots > 0) {
                                combined.addAll(hybridReranker.applyMmr(
                                        unscoredTail, Math.min(remainingSlots, unscoredTail.size())));
                            }
                            rankedEntries = combined;
                        }
                    } else {
                        rankedEntries = hybridReranker.applyMmr(poolEntries, limit);
                    }
                } else {
                    rankedEntries = hybridReranker.applyMmr(poolEntries, limit);
                }
            } else {
                rankedEntries = poolEntries.stream().limit(limit).toList();
            }
        } else {
            var learnedModel = learnedRankerProvider != null ? learnedRankerProvider.getIfAvailable() : null;
            if (learnedModel != null && learnedModel.isActive()) {
                List<HybridReranker.RankedEntry> scored = new ArrayList<>(
                        hybridReranker.rerankWithFeaturesNoMmr(query, rerankCandidates, rerankCandidates.size(), Instant.now()));
                for (HybridReranker.RankedEntry e : scored) {
                    e.result().setSimilarityScore(learnedModel.score(e));
                }
                scored.sort(Comparator.comparingDouble(
                        (HybridReranker.RankedEntry e) -> e.result().getSimilarityScore()).reversed());
                rankedEntries = hybridReranker.applyMmr(scored, limit);
                rankerVersion = learnedModel.getVersion();
            } else {
                rankedEntries = new ArrayList<>(
                        hybridReranker.rerankWithFeatures(query, rerankCandidates, limit, Instant.now()));
            }
        }

        // Apply similarityThreshold BEFORE assigning position_shown and logging impressions.
        List<HybridReranker.RankedEntry> shownEntries = rankedEntries;
        Double thresholdObj = request.getSimilarityThreshold();
        if (thresholdObj != null && Double.isFinite(thresholdObj) && thresholdObj > 0.0) {
            double threshold = thresholdObj;
            if (hasNonShadowUnscoredTail) {
                List<HybridReranker.RankedEntry> filtered = new ArrayList<>();
                boolean droppedScored = false;
                for (HybridReranker.RankedEntry e : rankedEntries) {
                    boolean scored = ceById.containsKey(e.result().getId());
                    if (scored) {
                        if (e.result().getSimilarityScore() >= threshold) {
                            filtered.add(e);
                        } else {
                            droppedScored = true;
                        }
                    } else if (!droppedScored && e.result().getSimilarityScore() >= threshold) {
                        filtered.add(e);
                    }
                }
                shownEntries = filtered;
            } else {
                shownEntries = rankedEntries.stream()
                        .filter(e -> e.result().getSimilarityScore() >= threshold)
                        .toList();
            }
        }

        com.memory.context.engine.domain.ml.RankTelemetryService telemetry =
                telemetryProvider != null ? telemetryProvider.getIfAvailable() : null;
        if (telemetry != null && telemetry.isEnabled() && !shownEntries.isEmpty()) {
            List<com.memory.context.engine.domain.ml.RankTelemetryService.ImpressionFeatures> rows = new ArrayList<>();
            int cap = Math.min(shownEntries.size(), com.memory.context.engine.domain.ml.RankTelemetryService.MAX_IMPRESSIONS_PER_QUERY);
            for (int i = 0; i < cap; i++) {
                HybridReranker.RankedEntry e = shownEntries.get(i);
                Double ceScore = ceById.get(e.result().getId());
                rows.add(new com.memory.context.engine.domain.ml.RankTelemetryService.ImpressionFeatures(
                        e.result().getId(), i + 1, e.rrfNorm(), e.rawSimilarity(),
                        e.importanceNorm(), e.outcomeNorm(), e.salienceNorm(),
                        e.centralityNorm(), e.recencyNorm(), e.adaptiveWeight(),
                        e.heuristicScore(), ceScore));
            }
            telemetry.recordImpressions(userId, query, rankerVersion, rows);
        }

        return shownEntries.stream().map(HybridReranker.RankedEntry::result).toList();
    }

    private Map<Long, EnrichmentSignals> fetchEnrichmentSignals(String userId, Set<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> params = new ArrayList<>(ids.size() + 1);
        params.addAll(ids);
        params.add(userId);
        Object[] idParams = params.toArray();

        String sql = """
                SELECT m.id,
                       m.importance_score,
                       m.salience_weight,
                       m.adaptive_weight,
                       m.created_at,
                       (SELECT AVG(o.satisfaction_score)::float8
                          FROM memory_outcomes o
                         WHERE o.memory_id = m.id) AS avg_outcome,
                       (SELECT COUNT(*)
                          FROM memory_relationships r
                         WHERE r.source_memory_id = m.id OR r.target_memory_id = m.id) AS degree,
                       COALESCE((
                           SELECT array_agg(t.name ORDER BY t.name)
                             FROM memory_topics mt
                             JOIN topics t ON t.id = mt.topic_id
                            WHERE mt.memory_id = m.id
                       ), ARRAY[]::text[]) AS tags
                FROM memories m
                WHERE m.id IN (%s)
                  AND m.user_id = ?
                """.formatted(placeholders);

        Map<Long, EnrichmentSignals> map = new HashMap<>();
        jdbcTemplate.query(sql, rs -> {
            long id = rs.getLong("id");
            int imp = rs.getInt("importance_score");
            double salW = rs.getDouble("salience_weight");
            if (rs.wasNull() || salW <= 0.0) salW = 1.0;
            double adaptW = rs.getDouble("adaptive_weight");
            if (rs.wasNull() || adaptW <= 0.0) adaptW = 1.0;
            var ts = rs.getTimestamp("created_at");
            Instant created = ts != null ? ts.toInstant() : null;
            double avgVal = rs.getDouble("avg_outcome");
            Double avgOutcome = rs.wasNull() ? null : Math.round(avgVal * 100.0) / 100.0;
            int degree = rs.getInt("degree");
            java.sql.Array tagArray = rs.getArray("tags");
            List<String> tags = List.of();
            if (tagArray != null) {
                Object raw = tagArray.getArray();
                if (raw instanceof String[] arr) {
                    tags = Arrays.asList(arr);
                }
            }
            map.put(id, new EnrichmentSignals(imp, created, avgOutcome, degree, tags, salW, adaptW));
        }, idParams);

        return map;
    }

    private void accumulateRrf(Map<Long, FusedCandidate> fused, List<SearchResult> ranked, double weight) {
        for (int i = 0; i < ranked.size(); i++) {
            SearchResult item = ranked.get(i);
            double contribution = weight / (RRF_K + i + 1);
            FusedCandidate candidate = fused.computeIfAbsent(item.getId(), id -> new FusedCandidate(item));
            candidate.rrfScore += contribution;
            candidate.rawSimilarity = Math.max(candidate.rawSimilarity, item.getSimilarityScore());
        }
    }

    private List<SearchResult> executeVectorSearch(String vectorLiteral, String userId, int limit) {
        // Enable pgvector 0.8+ iterative HNSW scan inside a short read-only tx so multi-tenant
        // post-filtering (WHERE user_id = ?) never starves results (fixed 13/24 -> 24/24 live!).
        return readOnlyTx().execute(status -> {
            jdbcTemplate.execute("SAVEPOINT hnsw_opt");
            try {
                jdbcTemplate.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
                jdbcTemplate.execute("SET LOCAL hnsw.ef_search = 64");
                jdbcTemplate.execute("RELEASE SAVEPOINT hnsw_opt");
            } catch (Exception ignored) {
                jdbcTemplate.execute("ROLLBACK TO SAVEPOINT hnsw_opt");
                jdbcTemplate.execute("RELEASE SAVEPOINT hnsw_opt");
            }
            return jdbcTemplate.query(
                    """
                            SELECT id, title, content,
                                   1 - (embedding <=> (?::halfvec(768))) AS similarity
                            FROM memories
                            WHERE user_id = ?
                              AND archived = false
                              AND embedding IS NOT NULL
                            ORDER BY embedding <=> (?::halfvec(768)) ASC
                            LIMIT ?
                            """,
                    (rs, rowNum) -> SearchResult.builder()
                            .id(rs.getLong("id"))
                            .title(decryptTitle(userId, rs.getString("title")))
                            .content(decryptContent(userId, rs.getString("content")))
                            .similarityScore(Math.max(0.0, rs.getDouble("similarity")))
                            .build(),
                    vectorLiteral, userId, vectorLiteral, limit);
        });
    }

    private List<SearchResult> executeBlindTokenSearch(String query, String userId, int limit) {
        String[] queryTokens = fieldCrypto.computeQueryBlindTokens(userId, query);
        if (queryTokens.length == 0) {
            return List.of();
        }
        String[] titleTokens = fieldCrypto.computeQueryTitleBlindTokens(userId, query);
        double maxPossibleScore = 1.5 * queryTokens.length;
        return jdbcTemplate.query(
                connection -> {
                    var ps = connection.prepareStatement(
                            """
                                    SELECT id, title, content,
                                           ((SELECT COUNT(*)::float8
                                               FROM unnest(search_tokens) tok
                                              WHERE tok = ANY(?))
                                            + 0.5 * (SELECT COUNT(*)::float8
                                                       FROM unnest(search_tokens) tok
                                                      WHERE tok = ANY(?))) / ? AS overlap
                                    FROM memories
                                    WHERE user_id = ?
                                      AND archived = false
                                      AND search_tokens IS NOT NULL
                                      AND search_tokens && ?
                                    ORDER BY overlap DESC, importance_score DESC, created_at DESC
                                    LIMIT ?
                                    """);
                    var sqlArr = connection.createArrayOf("text", queryTokens);
                    var titleSqlArr = connection.createArrayOf("text", titleTokens);
                    ps.setArray(1, sqlArr);
                    ps.setArray(2, titleSqlArr);
                    ps.setDouble(3, maxPossibleScore);
                    ps.setString(4, userId);
                    ps.setArray(5, sqlArr);
                    ps.setInt(6, limit);
                    return ps;
                },
                (rs, rowNum) -> SearchResult.builder()
                        .id(rs.getLong("id"))
                        .title(decryptTitle(userId, rs.getString("title")))
                        .content(decryptContent(userId, rs.getString("content")))
                        .similarityScore(Math.min(1.0, rs.getDouble("overlap")))
                        .build());
    }

    private static final Set<String> FTS_STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "but", "by", "did", "do", "does",
            "for", "from", "had", "has", "have", "how", "i", "in", "is", "it", "know",
            "me", "my", "of", "on", "or", "should", "that", "the", "this", "to", "was",
            "we", "were", "what", "when", "where", "which", "who", "why", "with", "you", "your"
    );

    private boolean isStopWordOnlyQuery(String rawQuery) {
        String lower = rawQuery.toLowerCase(Locale.ROOT);
        String[] tokens = lower.split("[^\\p{L}\\p{N}+#._-]+");
        boolean sawWord = false;
        for (String t : tokens) {
            if (t.isEmpty()) continue;
            sawWord = true;
            if (!FTS_STOP_WORDS.contains(t) && (t.length() >= 2 || t.equals("c"))) {
                return false;
            }
        }
        // Only treat as stop-word-only when actual ASCII/letter tokens were present and all were stop words
        return sawWord;
    }

    private String buildFtsQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return "";
        String[] allTokens = rawQuery.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}+#._-]+");
        List<String> meaningful = Arrays.stream(allTokens)
                .filter(t -> t.length() >= 2 || t.equals("c"))
                .filter(t -> !FTS_STOP_WORDS.contains(t))
                .distinct()
                .limit(10)
                .toList();
        if (meaningful.isEmpty()) {
            // Skip FTS entirely for pure English stop-word queries (avoids returning noisy junk)
            return "";
        }
        return String.join(" or ", meaningful);
    }

    private List<SearchResult> executeFullTextSearch(String query, String userId, int limit) {
        String ftsQuery = buildFtsQuery(query);
        if (ftsQuery.isEmpty()) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                        SELECT id, title, content,
                               ts_rank_cd(
                                   setweight(to_tsvector('simple', COALESCE(title, '')), 'A') ||
                                   setweight(to_tsvector('simple', COALESCE(content, '')), 'B'),
                                   websearch_to_tsquery('simple', ?)
                               ) AS rank
                        FROM memories
                        WHERE user_id = ?
                          AND archived = false
                          AND title NOT LIKE 'enc:v1:%'
                          AND to_tsvector('simple', COALESCE(title, '') || ' ' || COALESCE(content, ''))
                              @@ websearch_to_tsquery('simple', ?)
                        ORDER BY rank DESC, importance_score DESC, created_at DESC
                        LIMIT ?
                        """,
                (rs, rowNum) -> SearchResult.builder()
                        .id(rs.getLong("id"))
                        .title(decryptTitle(userId, rs.getString("title")))
                        .content(decryptContent(userId, rs.getString("content")))
                        .similarityScore(Math.min(1.0, rs.getDouble("rank")))
                        .build(),
                ftsQuery, userId, ftsQuery, limit);
    }

    private List<SearchResult> executeTrigramSearch(String query, String userId, int limit) {
        String lowerQuery = query.toLowerCase(Locale.ROOT);
        String likePattern = "%" + escapeLike(lowerQuery) + "%";
        int wordCount = lowerQuery.trim().split("\\s+").length;
        boolean fuzzyContent = lowerQuery.length() <= 32 && wordCount <= 3;

        // Use the GIN-indexed `%` operator with SET LOCAL pg_trgm.similarity_threshold = 0.12.
        // Skip LOWER(content) % on long multi-word queries and skip encrypted rows (`enc:v1:%`).
        return readOnlyTx().execute(status -> {
            jdbcTemplate.execute("SET LOCAL pg_trgm.similarity_threshold = 0.12");
            String sql = fuzzyContent
                    ? """
                            SELECT id, title, content,
                                   GREATEST(similarity(LOWER(title), ?), similarity(LOWER(content), ?)) AS sim
                            FROM memories
                            WHERE user_id = ?
                              AND archived = false
                              AND title NOT LIKE 'enc:v1:%'
                              AND (
                                  LOWER(title) LIKE ? ESCAPE '\\'
                                  OR LOWER(content) LIKE ? ESCAPE '\\'
                                  OR LOWER(title) % ?
                                  OR LOWER(content) % ?
                              )
                            ORDER BY sim DESC, importance_score DESC, created_at DESC
                            LIMIT ?
                            """
                    : """
                            SELECT id, title, content,
                                   GREATEST(similarity(LOWER(title), ?), similarity(LOWER(content), ?)) AS sim
                            FROM memories
                            WHERE user_id = ?
                              AND archived = false
                              AND title NOT LIKE 'enc:v1:%'
                              AND (
                                  LOWER(title) LIKE ? ESCAPE '\\'
                                  OR LOWER(content) LIKE ? ESCAPE '\\'
                                  OR LOWER(title) % ?
                              )
                            ORDER BY sim DESC, importance_score DESC, created_at DESC
                            LIMIT ?
                            """;
            Object[] params = fuzzyContent
                    ? new Object[]{lowerQuery, lowerQuery, userId, likePattern, likePattern, lowerQuery, lowerQuery, limit}
                    : new Object[]{lowerQuery, lowerQuery, userId, likePattern, likePattern, lowerQuery, limit};
            return jdbcTemplate.query(
                    sql,
                    (rs, rowNum) -> SearchResult.builder()
                            .id(rs.getLong("id"))
                            .title(decryptTitle(userId, rs.getString("title")))
                            .content(decryptContent(userId, rs.getString("content")))
                            .similarityScore(rs.getDouble("sim"))
                            .build(),
                    params);
        });
    }

    private List<SearchResult> executeFallbackLikeSearch(String query, String userId, int limit) {
        String[] terms = Arrays.stream(query.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}+#._-]+"))
                .filter(t -> t.length() >= 2 && !FTS_STOP_WORDS.contains(t))
                .distinct()
                .limit(12)
                .toArray(String[]::new);
        if (terms.length == 0) {
            terms = Arrays.stream(query.toLowerCase(Locale.ROOT).split("\\s+"))
                    .filter(t -> !t.isBlank())
                    .limit(12)
                    .toArray(String[]::new);
        }
        if (terms.length == 0) {
            return List.of();
        }

        StringBuilder whereClause = new StringBuilder();
        List<Object> params = new ArrayList<>();
        params.add(userId);

        for (int i = 0; i < terms.length; i++) {
            if (i > 0) whereClause.append(" OR ");
            whereClause.append("(LOWER(title) LIKE ? ESCAPE '\\' OR LOWER(content) LIKE ? ESCAPE '\\')");
            String pattern = "%" + escapeLike(terms[i]) + "%";
            params.add(pattern);
            params.add(pattern);
        }
        params.add(limit);

        String sql = """
                SELECT id, title, content, 0.5 AS similarity
                FROM memories
                WHERE user_id = ? AND archived = false AND title NOT LIKE 'enc:v1:%' AND (%s)
                ORDER BY importance_score DESC, created_at DESC
                LIMIT ?
                """.formatted(whereClause);

        return jdbcTemplate.query(sql,
                (rs, rowNum) -> SearchResult.builder()
                        .id(rs.getLong("id"))
                        .title(decryptTitle(userId, rs.getString("title")))
                        .content(decryptContent(userId, rs.getString("content")))
                        .similarityScore(rs.getDouble("similarity"))
                        .build(),
                params.toArray());
    }

    private String decryptTitle(String userId, String raw) {
        return fieldCrypto.decrypt(userId,
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, raw);
    }

    private String decryptContent(String userId, String raw) {
        return fieldCrypto.decrypt(userId,
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, raw);
    }

    private static String escapeLike(String input) {
        return input
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static final class FusedCandidate {
        final SearchResult result;
        double rrfScore;
        double rawSimilarity;

        FusedCandidate(SearchResult result) {
            this.result = result;
        }
    }

    private record EnrichmentSignals(
            int importanceScore,
            Instant createdAt,
            Double avgOutcome,
            int degree,
            List<String> tags,
            double salienceWeight,
            double adaptiveWeight) {
        static final EnrichmentSignals EMPTY = new EnrichmentSignals(5, null, null, 0, List.of(), 1.0, 1.0);
    }
}
