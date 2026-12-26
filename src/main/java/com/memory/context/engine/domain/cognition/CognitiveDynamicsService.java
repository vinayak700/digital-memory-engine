package com.memory.context.engine.domain.cognition;

import io.github.openspacedrepetition.Card;
import io.github.openspacedrepetition.CardAndReviewLog;
import io.github.openspacedrepetition.Rating;
import io.github.openspacedrepetition.Scheduler;
import io.github.openspacedrepetition.State;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Mathematical Cognitive Dynamics Engine implementing:
 * - ACT-R base-level activation: B_i = ln((1 + n) * (t + 0.5)^(-d))
 * - Official Open Spaced Repetition FSRS (java-fsrs 1.0.0) DSR (Difficulty, Stability, Retrievability) scheduler
 * - Predictive Coding surprise / prediction-error gating: surprise = clamp(1 - maxCosineSim, 0.05, 1.0)
 * - Hebbian plasticity: co-recalled memory pairs strengthen connecting edges asymptotically toward 0.98
 *
 * All writes execute asynchronously off the user-facing hot path via short TransactionTemplate blocks.
 */
@Slf4j
@Service
public class CognitiveDynamicsService {

    private static final double ACT_R_DECAY = 0.5;
    private static final double MAX_STABILITY_DAYS = 365.0;
    private static final double MIN_STABILITY_DAYS = 1.0;

    /** Shared immutable thread-safe FSRS scheduler (official Open Spaced Repetition weights). */
    private static final Scheduler FSRS_SCHEDULER = Scheduler.builder()
            .maximumInterval(365)
            .build();

    public record FsrsUpdate(double stabilityDays, double difficulty, double retrievabilityBefore) {}

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final java.util.concurrent.Executor taskExecutor;

    public CognitiveDynamicsService(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            @org.springframework.beans.factory.annotation.Qualifier("taskExecutor") java.util.concurrent.Executor taskExecutor) {
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.taskExecutor = taskExecutor;
    }

    // ==================== Pure Cognitive Equations (Unit-Testable) ====================

    /**
     * ACT-R inspired base-level activation (smooth, bounded, monotonically decays with time
     * and rises logarithmically with recall frequency).
     */
    public static double computeActRBaseActivation(int recallCount, double daysSinceLastAccess) {
        double safeN = Math.max(0, recallCount);
        double safeDays = Math.max(0.0, daysSinceLastAccess);
        double raw = Math.log((1.0 + safeN) * Math.pow(safeDays + 0.5, -ACT_R_DECAY));
        double norm = 1.0 / (1.0 + Math.exp(-raw * 0.9));
        return clamp(norm, 0.05, 1.0);
    }

    /**
     * FSRS power-law retrievability R(t, S) = (1 + t / (9 * S))^(-1).
     * At t = S days, R = 0.90 (exact FSRS calibration point).
     */
    public static double computeFsrsRetrievability(double daysElapsed, double stabilityDays) {
        double safeDays = Math.max(0.0, daysElapsed);
        double safeS = Math.max(MIN_STABILITY_DAYS, stabilityDays);
        return clamp(1.0 / (1.0 + safeDays / (9.0 * safeS)), 0.05, 1.0);
    }

    /**
     * Computes an official java-fsrs 1.0.0 DSR review update.
     * Maps internal difficulty [0.1, 1.0] <-> FSRS scale [1.0, 10.0], and outcome score -> Rating.
     */
    public static FsrsUpdate reviewWithFsrs(
            double currentStability,
            double internalDifficulty,
            double daysSinceLastAccess,
            Double avgOutcome) {
        double safeS = clamp(currentStability, MIN_STABILITY_DAYS, MAX_STABILITY_DAYS);
        double fsrsDiff = clamp(1.0 + clamp(internalDifficulty, 0.1, 1.0) * 9.0, 1.0, 10.0);
        double safeDays = Math.max(0.0, daysSinceLastAccess);

        Instant now = Instant.now();
        Instant lastReview = now.minusSeconds(Math.round(safeDays * 86_400.0));
        Card card = Card.builder()
                .state(State.REVIEW)
                .stability(safeS)
                .difficulty(fsrsDiff)
                .lastReview(lastReview)
                .due(lastReview.plusSeconds(Math.round(safeS * 86_400.0)))
                .build();

        double rBefore = FSRS_SCHEDULER.getCardRetrievability(card, now);
        Rating rating = Rating.GOOD;
        if (avgOutcome != null) {
            if (avgOutcome >= 4.5) rating = Rating.EASY;
            else if (avgOutcome <= 2.0) rating = Rating.HARD;
        }

        CardAndReviewLog res = FSRS_SCHEDULER.reviewCard(card, rating, now);
        Card next = res.card();
        double nextStab = clamp(Math.round(next.getStability() * 100.0) / 100.0, MIN_STABILITY_DAYS, MAX_STABILITY_DAYS);
        double nextInternalDiff = clamp(Math.round(((next.getDifficulty() - 1.0) / 9.0) * 1000.0) / 1000.0, 0.1, 1.0);
        return new FsrsUpdate(nextStab, nextInternalDiff, clamp(rBefore, 0.05, 1.0));
    }

    /**
     * Spaced reinforcement backed by official java-fsrs 1.0.0: recalling a memory after a real gap
     * increases stability much more than recalling it immediately after creation (spacing effect).
     */
    public static double updateStabilityOnRecall(double currentStability, double difficulty, double daysSinceLastAccess) {
        return reviewWithFsrs(currentStability, difficulty, daysSinceLastAccess, null).stabilityDays();
    }

    /**
     * Predictive Coding surprise / novelty score based on max cosine similarity to existing memories.
     */
    public static double computeSurpriseScore(double maxVectorSimilarity) {
        return clamp(Math.round((1.0 - Math.max(0.0, Math.min(1.0, maxVectorSimilarity))) * 1000.0) / 1000.0, 0.05, 1.0);
    }

    /**
     * Hebbian edge plasticity ("neurons that fire together wire together").
     * Asymptotically approaches 0.98 so repeated co-recall strengthens real mental highways without overflow.
     */
    public static double computeHebbianStrength(double currentStrength, int nextCoActivationCount) {
        double base = clamp(currentStrength, 0.1, 0.98);
        double delta = 0.06 / (1.0 + 0.18 * Math.max(0, nextCoActivationCount - 1));
        return clamp(Math.round((base + delta * (0.98 - base)) * 100.0) / 100.0, 0.1, 0.98);
    }

    /**
     * Composite live activation salience combining ACT-R, FSRS, importance, surprise, and outcome weight.
     */
    public static double computeCompositeActivation(
            double actRBase,
            double fsrsRetrievability,
            int importanceScore,
            double surpriseScore,
            Double avgOutcome) {
        double imp = clamp(importanceScore / 10.0, 0.1, 1.0);
        double surp = clamp(surpriseScore, 0.05, 1.0);
        double outcomeBoost = avgOutcome != null ? clamp(avgOutcome / 5.0, 0.2, 1.0) : 0.55;
        double composite = 0.30 * actRBase
                + 0.25 * fsrsRetrievability
                + 0.20 * imp
                + 0.15 * surp
                + 0.10 * outcomeBoost;
        return clamp(Math.round(composite * 1000.0) / 1000.0, 0.05, 1.0);
    }

    // ==================== Async Non-Blocking Plasticity Updates ====================

    /**
     * Reinforces recalled memories (ACT-R + official java-fsrs DSR) and strengthens connecting edges
     * (Hebbian plasticity) asynchronously off the Ask AI critical path. Fail-open on any transient DB error.
     */
    public void recordRecallAndReinforceAsync(String userId, Collection<Long> memoryIds, Collection<Long> activeEdgeIds) {
        if (userId == null || (memoryIds == null || memoryIds.isEmpty())) {
            return;
        }
        List<Long> uniqueMemIds = memoryIds.stream().filter(Objects::nonNull).distinct().sorted().limit(24).toList();
        List<Long> uniqueEdgeIds = activeEdgeIds == null
                ? List.of()
                : activeEdgeIds.stream().filter(Objects::nonNull).distinct().sorted().limit(40).toList();

        CompletableFuture.runAsync(() -> {
            try {
                txTemplate.executeWithoutResult(status -> {
                    Instant now = Instant.now();
                    // Acquire locks in canonical order (memory_relationships THEN memories, ORDER BY id)
                    // matching MemoryService.cleanupUserData to prevent PostgreSQL 40P01 deadlocks.
                    if (!uniqueEdgeIds.isEmpty()) {
                        String edgePh = String.join(",", Collections.nCopies(uniqueEdgeIds.size(), "?"));
                        List<Map<String, Object>> edges = jdbcTemplate.queryForList(
                                "SELECT r.id, r.strength, r.co_activation_count FROM memory_relationships r " +
                                        "JOIN memories ms ON ms.id = r.source_memory_id " +
                                        "JOIN memories mt ON mt.id = r.target_memory_id " +
                                        "WHERE ms.user_id = ? AND mt.user_id = ? AND r.id IN (" + edgePh + ") " +
                                        "ORDER BY r.id ASC",
                                concatParams(userId, userId, uniqueEdgeIds));

                        for (Map<String, Object> e : edges) {
                            long edgeId = ((Number) e.get("id")).longValue();
                            double str = e.get("strength") != null ? ((Number) e.get("strength")).doubleValue() : 0.7;
                            int coCount = ((Number) e.get("co_activation_count")).intValue() + 1;
                            double nextStr = computeHebbianStrength(str, coCount);
                            jdbcTemplate.update(
                                    "UPDATE memory_relationships SET co_activation_count = co_activation_count + 1, last_activated_at = ?, strength = ? WHERE id = ?",
                                    java.sql.Timestamp.from(now), java.math.BigDecimal.valueOf(nextStr), edgeId);
                        }
                    }

                    String placeholders = String.join(",", Collections.nCopies(uniqueMemIds.size(), "?"));
                    Object[] params = new Object[uniqueMemIds.size() + 1];
                    params[0] = userId;
                    for (int i = 0; i < uniqueMemIds.size(); i++) {
                        params[i + 1] = uniqueMemIds.get(i);
                    }

                    List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                            "SELECT id, recall_count, last_recalled_at, created_at, stability_days, difficulty, " +
                                    "importance_score, surprise_score, " +
                                    "(SELECT AVG(o.satisfaction_score)::float8 FROM memory_outcomes o WHERE o.memory_id = memories.id) AS avg_outcome " +
                                    "FROM memories WHERE user_id = ? AND id IN (" + placeholders + ") " +
                                    "ORDER BY id ASC",
                            params);

                    for (Map<String, Object> r : rows) {
                        long id = ((Number) r.get("id")).longValue();
                        int recalls = ((Number) r.get("recall_count")).intValue() + 1;
                        double stab = ((Number) r.get("stability_days")).doubleValue();
                        double diff = ((Number) r.get("difficulty")).doubleValue();
                        int imp = ((Number) r.get("importance_score")).intValue();
                        double surp = ((Number) r.get("surprise_score")).doubleValue();
                        Double avgOut = r.get("avg_outcome") != null ? ((Number) r.get("avg_outcome")).doubleValue() : null;

                        java.sql.Timestamp lastTs = (java.sql.Timestamp) r.get("last_recalled_at");
                        java.sql.Timestamp createdTs = (java.sql.Timestamp) r.get("created_at");
                        Instant refTime = lastTs != null ? lastTs.toInstant() : (createdTs != null ? createdTs.toInstant() : now);
                        double daysElapsed = Math.max(0.0, Duration.between(refTime, now).toMinutes() / 1440.0);

                        FsrsUpdate fsrs = reviewWithFsrs(stab, diff, daysElapsed, avgOut);
                        double actR = computeActRBaseActivation(recalls, 0.0);
                        double retr = computeFsrsRetrievability(0.0, fsrs.stabilityDays());
                        double actScore = computeCompositeActivation(actR, retr, imp, surp, avgOut);

                        jdbcTemplate.update(
                                "UPDATE memories SET recall_count = recall_count + 1, last_recalled_at = ?, " +
                                        "stability_days = ?, difficulty = ?, activation_score = ? " +
                                        "WHERE id = ? AND user_id = ?",
                                java.sql.Timestamp.from(now), fsrs.stabilityDays(), fsrs.difficulty(), actScore, id, userId);
                    }
                });
            } catch (Exception e) {
                log.debug("Fail-open cognitive reinforcement skipped for user={}: {}", userId, e.getMessage());
            }
        }, taskExecutor);
    }

    /**
     * Updates Predictive Coding surprise score & initial activation after embeddings are generated.
     */
    public void updateSurpriseScore(Long memoryId, String userId, double maxVectorSimilarity) {
        if (memoryId == null || userId == null) return;
        try {
            double surprise = computeSurpriseScore(maxVectorSimilarity);
            txTemplate.executeWithoutResult(status -> {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT recall_count, importance_score, stability_days FROM memories WHERE id = ? AND user_id = ?",
                        memoryId, userId);
                if (rows.isEmpty()) return;
                Map<String, Object> r = rows.get(0);
                int recalls = ((Number) r.get("recall_count")).intValue();
                int imp = ((Number) r.get("importance_score")).intValue();
                double stab = ((Number) r.get("stability_days")).doubleValue();
                double act = computeCompositeActivation(
                        computeActRBaseActivation(recalls, 0.0),
                        computeFsrsRetrievability(0.0, stab),
                        imp,
                        surprise,
                        null);
                jdbcTemplate.update(
                        "UPDATE memories SET surprise_score = ?, activation_score = ? WHERE id = ? AND user_id = ?",
                        surprise, act, memoryId, userId);
            });
        } catch (Exception e) {
            log.debug("Fail-open surprise update skipped for memory={}: {}", memoryId, e.getMessage());
        }
    }

    /**
     * Exposes live cognitive engine metrics for observability and the My Brain UI.
     */
    public DynamicsSnapshot getDynamicsSnapshot(String userId) {
        try {
            Map<String, Object> stats = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS total, " +
                            "COALESCE(AVG(activation_score), 0)::float8 AS avg_act, " +
                            "COALESCE(AVG(stability_days), 7)::float8 AS avg_stab, " +
                            "COALESCE(AVG(surprise_score), 0.5)::float8 AS avg_surp, " +
                            "COALESCE(SUM(recall_count), 0) AS total_recalls, " +
                            "COUNT(*) FILTER (WHERE surprise_score >= 0.45) AS novel_count " +
                            "FROM memories WHERE user_id = ? AND archived = false",
                    userId);

            Long reinforcedEdges = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM memory_relationships r " +
                            "JOIN memories ms ON ms.id = r.source_memory_id " +
                            "WHERE ms.user_id = ? AND r.co_activation_count > 0",
                    Long.class, userId);

            return new DynamicsSnapshot(
                    ((Number) stats.get("total")).longValue(),
                    round2(((Number) stats.get("avg_act")).doubleValue()),
                    round2(((Number) stats.get("avg_stab")).doubleValue()),
                    round2(((Number) stats.get("avg_surp")).doubleValue()),
                    ((Number) stats.get("total_recalls")).longValue(),
                    ((Number) stats.get("novel_count")).longValue(),
                    reinforcedEdges == null ? 0L : reinforcedEdges);
        } catch (Exception e) {
            log.debug("Dynamics snapshot fallback for user={}: {}", userId, e.getMessage());
            return new DynamicsSnapshot(0, 0.5, 7.0, 0.5, 0, 0, 0);
        }
    }

    private Object[] concatParams(String a, String b, List<Long> ids) {
        Object[] out = new Object[2 + ids.size()];
        out[0] = a;
        out[1] = b;
        for (int i = 0; i < ids.size(); i++) {
            out[2 + i] = ids.get(i);
        }
        return out;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public record DynamicsSnapshot(
            long activeMemories,
            double avgActivation,
            double avgStabilityDays,
            double avgSurprise,
            long totalRecalls,
            long highSurpriseCount,
            long hebbianReinforcedEdges) {}
}
