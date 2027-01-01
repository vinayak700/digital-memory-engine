package com.memory.context.engine.domain.cognition;

import com.memory.context.engine.domain.brain.crypto.FieldEncryptionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Closed-loop adaptive learning engine (LTP/LTD inspired):
 * - Captures lightweight behavioral signals (OPEN, PIN, SEARCH_CLICK, ASK_HIT, OUTCOME_POS, OUTCOME_NEG, RESOLVE)
 * - Adjusts memories.adaptive_weight smoothly inside [0.50, 2.00]
 * - Adjusts memory_relationships.usage_boost [0.0, 0.50] and strength [0.10, 1.00] when connected notes are co-used
 * - Maintains encrypted canonical entity aliases keyed by HMAC blind hash
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdaptiveLearningService {

    public static final double MIN_ADAPTIVE_WEIGHT = 0.50;
    public static final double MAX_ADAPTIVE_WEIGHT = 2.00;
    public static final double MAX_USAGE_BOOST = 0.50;

    private static final Map<String, Double> SIGNAL_DELTAS = Map.of(
            "OPEN", 0.02,
            "SEARCH_CLICK", 0.05,
            "ASK_HIT", 0.04,
            "PIN", 0.08,
            "RESOLVE", 0.06,
            "OUTCOME_POS", 0.14,
            "OUTCOME_NEG", -0.10);

    private static final Set<String> VALID_SIGNALS = SIGNAL_DELTAS.keySet();

    private final JdbcTemplate jdbcTemplate;
    private final FieldEncryptionService fieldCrypto;
    private final org.springframework.transaction.PlatformTransactionManager transactionManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.infrastructure.cache.UserCacheEvictor> userCacheEvictorProvider;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.ml.RankTelemetryService> telemetryProvider;

    private void runAfterCommitOrNow(Runnable work) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            if (status == STATUS_COMMITTED) {
                                work.run();
                            }
                        }
                    });
        } else {
            work.run();
        }
    }

    private <T> T inNewTx(java.util.function.Supplier<T> work, T fallback) {
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            return tx.execute(status -> work.get());
        } catch (Exception ex) {
            log.debug("Adaptive learning tx skipped: {}", ex.getMessage());
            return fallback;
        }
    }

    /** Pure deterministic weight update formula (shared by production + golden eval suite). */
    public static double applyAdaptiveDelta(double currentWeight, String signalType) {
        double delta = SIGNAL_DELTAS.getOrDefault(
                signalType == null ? "" : signalType.toUpperCase(Locale.ROOT), 0.0);
        if (delta == 0.0) return clamp(currentWeight, MIN_ADAPTIVE_WEIGHT, MAX_ADAPTIVE_WEIGHT);
        // Diminishing returns near bounds so frequent opens never blow out retrieval balance
        double effective = delta > 0
                ? delta * ((MAX_ADAPTIVE_WEIGHT - currentWeight) / (MAX_ADAPTIVE_WEIGHT - 1.0 + 0.5))
                : delta * ((currentWeight - MIN_ADAPTIVE_WEIGHT) / (1.0 - MIN_ADAPTIVE_WEIGHT + 0.5));
        return round3(clamp(currentWeight + effective, MIN_ADAPTIVE_WEIGHT, MAX_ADAPTIVE_WEIGHT));
    }

    /** Pure deterministic Hebbian edge boost update when two linked memories are co-retrieved or rated. */
    public static double applyEdgeBoost(double currentBoost, boolean positive) {
        double delta = positive ? 0.05 : -0.04;
        return round3(clamp(currentBoost + delta, 0.0, MAX_USAGE_BOOST));
    }

    public boolean recordSignal(String userId, Long memoryId, Long edgeId, String rawSignalType) {
        return recordSignal(userId, memoryId, edgeId, rawSignalType, null);
    }

    public boolean recordSignal(String userId, Long memoryId, Long edgeId, String rawSignalType, String rawQuery) {
        if (userId == null || userId.isBlank() || rawSignalType == null) return false;
        if (memoryId == null && edgeId == null) return false;
        String signal = rawSignalType.trim().toUpperCase(Locale.ROOT);
        if (!VALID_SIGNALS.contains(signal)) return false;

        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            runAfterCommitOrNow(() -> executeSignal(userId, memoryId, edgeId, signal, rawQuery));
            return true;
        }
        return executeSignal(userId, memoryId, edgeId, signal, rawQuery);
    }

    private boolean executeSignal(String userId, Long memoryId, Long edgeId, String signal, String rawQuery) {
        double delta = SIGNAL_DELTAS.getOrDefault(signal, 0.0);
        boolean applied = Boolean.TRUE.equals(inNewTx(() -> {
            if (memoryId != null) {
                Integer owned = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM memories WHERE id = ? AND user_id = ?",
                        Integer.class, memoryId, userId);
                if (owned == null || owned == 0) return false;
            }

            if (edgeId != null) {
                Integer ownedEdge = jdbcTemplate.queryForObject(
                        """
                                SELECT COUNT(*)
                                FROM memory_relationships r
                                JOIN memories ms ON ms.id = r.source_memory_id
                                JOIN memories mt ON mt.id = r.target_memory_id
                                WHERE r.id = ? AND ms.user_id = ? AND mt.user_id = ?
                                """,
                        Integer.class, edgeId, userId, userId);
                if (ownedEdge == null || ownedEdge == 0) return false;
            }

            String lockKey = userId + ":" + memoryId + ":" + edgeId + ":" + signal;
            jdbcTemplate.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?))", Object.class, lockKey);

            int inserted = jdbcTemplate.update(
                    """
                            INSERT INTO memory_signal_events (user_id, memory_id, edge_id, signal_type, weight_delta, created_at)
                            SELECT ?, ?, ?, ?, ?, NOW()
                            WHERE NOT EXISTS (
                                SELECT 1
                                FROM memory_signal_events
                                WHERE user_id = ?
                                  AND memory_id IS NOT DISTINCT FROM ?
                                  AND edge_id IS NOT DISTINCT FROM ?
                                  AND signal_type = ?
                                  AND created_at >= NOW() - INTERVAL '30 seconds'
                            )
                            """,
                    userId, memoryId, edgeId, signal, delta,
                    userId, memoryId, edgeId, signal);
            if (inserted == 0) return false;

            if (memoryId != null) {
                Double current = jdbcTemplate.query(
                        "SELECT adaptive_weight FROM memories WHERE id = ? AND user_id = ?",
                        rs -> rs.next() ? rs.getDouble(1) : null,
                        memoryId, userId);
                if (current != null) {
                    double updated = applyAdaptiveDelta(current, signal);
                    jdbcTemplate.update(
                            "UPDATE memories SET adaptive_weight = ? WHERE id = ? AND user_id = ?",
                            updated, memoryId, userId);
                }

                // Hebbian co-strengthening on adjacent edges for high-value signals
                if ("OUTCOME_POS".equals(signal) || "OUTCOME_NEG".equals(signal) || "SEARCH_CLICK".equals(signal) || "PIN".equals(signal)) {
                    boolean pos = !"OUTCOME_NEG".equals(signal);
                    double edgeDelta = pos ? 0.03 : -0.025;
                    jdbcTemplate.update(
                            """
                                    UPDATE memory_relationships
                                    SET usage_boost = LEAST(?, GREATEST(0.0, usage_boost + ?)),
                                        strength = LEAST(1.00, GREATEST(0.10, strength + ?)),
                                        co_activation_count = co_activation_count + 1,
                                        last_activated_at = NOW()
                                    WHERE (source_memory_id = ? OR target_memory_id = ?)
                                      AND source_memory_id IN (SELECT id FROM memories WHERE user_id = ?)
                                      AND target_memory_id IN (SELECT id FROM memories WHERE user_id = ?)
                                    """,
                            MAX_USAGE_BOOST, edgeDelta, edgeDelta, memoryId, memoryId, userId, userId);
                }
            }

            if (edgeId != null) {
                boolean pos = !"OUTCOME_NEG".equals(signal);
                double edgeDelta = pos ? 0.05 : -0.04;
                jdbcTemplate.update(
                        """
                                UPDATE memory_relationships
                                SET usage_boost = LEAST(?, GREATEST(0.0, usage_boost + ?)),
                                    strength = LEAST(1.00, GREATEST(0.10, strength + ?)),
                                    co_activation_count = co_activation_count + 1,
                                    last_activated_at = NOW()
                                WHERE id = ?
                                """,
                        MAX_USAGE_BOOST, edgeDelta, edgeDelta, edgeId);
            }
            return true;
        }, false));
        if (applied && memoryId != null && telemetryProvider != null) {
            try {
                var telemetry = telemetryProvider.getIfAvailable();
                if (telemetry != null) {
                    telemetry.recordSignalLabel(userId, memoryId, signal, rawQuery);
                }
            } catch (Exception ex) {
                log.debug("ML telemetry label skipped: {}", ex.getMessage());
            }
        }
        if (applied && userCacheEvictorProvider != null) {
            try {
                var evictor = userCacheEvictorProvider.getIfAvailable();
                if (evictor != null) {
                    evictor.evictDiscoveryForUser(userId);
                }
            } catch (Exception ex) {
                log.debug("Adaptive learning cache eviction skipped: {}", ex.getMessage());
            }
        }
        return applied;
    }

    /**
     * Stores/increments canonical entity aliases encrypted per user, keyed by HMAC-SHA256 blind token.
     */
    public void recordCanonicalEntities(String userId, Collection<String> rawEntities) {
        if (userId == null || userId.isBlank() || rawEntities == null || rawEntities.isEmpty()) return;
        List<String> deduped = EntityCanonicalizer.deduplicate(rawEntities);
        List<Object[]> batch = new java.util.ArrayList<>(deduped.size());
        for (String display : deduped) {
            String key = EntityCanonicalizer.canonicalKey(display);
            if (key.isEmpty()) continue;
            String blindKey = fieldCrypto.blindHashHex(userId, "entity:alias", key, 16);
            if (blindKey == null || blindKey.isBlank()) continue;
            String encName = fieldCrypto.encrypt(userId, "entity:name", display);
            batch.add(new Object[]{userId, blindKey, encName});
        }
        if (batch.isEmpty()) return;
        runAfterCommitOrNow(() -> inNewTx(() -> {
            jdbcTemplate.batchUpdate(
                    """
                            INSERT INTO entity_aliases (user_id, canonical_key, display_name_enc, mention_count, updated_at)
                            VALUES (?, ?, ?, 1, NOW())
                            ON CONFLICT (user_id, canonical_key)
                            DO UPDATE SET mention_count = entity_aliases.mention_count + 1, updated_at = NOW()
                            """,
                    batch);
            return null;
        }, null));
    }

    public void cleanupUserData(String userId) {
        jdbcTemplate.update("DELETE FROM memory_signal_events WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM entity_aliases WHERE user_id = ?", userId);
        if (telemetryProvider != null) {
            var telemetry = telemetryProvider.getIfAvailable();
            if (telemetry != null) {
                telemetry.deleteForUserNow(userId);
            }
        }
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
