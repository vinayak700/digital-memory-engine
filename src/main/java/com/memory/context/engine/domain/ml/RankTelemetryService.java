package com.memory.context.engine.domain.ml;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Phase M0 privacy-preserving ranking telemetry collector.
 * Logs ONLY numerical features + server-keyed HKDF-separated HMAC-SHA256 tags (16 hex chars) + key_version.
 * Zero query text, zero note text, zero raw usernames enter ml_rank_impressions.
 * Uses a dedicated bounded single-thread DiscardPolicy executor so:
 * - impression INSERTs execute strictly before subsequent signal UPDATEs
 * - HTTP search threads never block on DB telemetry writes
 * - synchronous account deletion fences in-flight/queued writes via tombstone + write lock
 */
@Slf4j
@Service
public class RankTelemetryService {

    public static final int MAX_IMPRESSIONS_PER_QUERY = 10;
    private static final int QUEUE_CAPACITY = 512;

    public record ImpressionFeatures(
            Long memoryId,
            int positionShown,
            double rrfNorm,
            double rawSim,
            double importanceNorm,
            double outcomeNorm,
            double salienceNorm,
            double centralityNorm,
            double recencyNorm,
            double adaptiveWeight,
            double heuristicScore,
            Double rerankerScore
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final EnvelopeCryptoService cryptoService;
    private final Executor telemetryExecutor;
    private final ExecutorService ownedExecutor;
    private final boolean enabled;
    private final short keyVersion;
    private final ReentrantLock dbWriteLock = new ReentrantLock();
    private final Cache<String, Long> userTombstones = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .build();

    @Autowired
    public RankTelemetryService(
            JdbcTemplate jdbcTemplate,
            EnvelopeCryptoService cryptoService,
            @Value("${app.ml.telemetry.enabled:true}") boolean enabled,
            @Value("${app.ml.telemetry.key-version:1}") int keyVersion) {
        this.jdbcTemplate = jdbcTemplate;
        this.cryptoService = cryptoService;
        this.enabled = enabled;
        this.keyVersion = validateKeyVersion(keyVersion);
        ExecutorService single = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                r -> {
                    Thread t = new Thread(r, "ml-rank-telemetry");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardPolicy());
        this.ownedExecutor = single;
        this.telemetryExecutor = single;
    }

    /** Constructor for deterministic unit tests (custom executor, no owned pool). */
    public RankTelemetryService(
            JdbcTemplate jdbcTemplate,
            EnvelopeCryptoService cryptoService,
            Executor executor,
            boolean enabled) {
        this(jdbcTemplate, cryptoService, executor, enabled, 1);
    }

    public RankTelemetryService(
            JdbcTemplate jdbcTemplate,
            EnvelopeCryptoService cryptoService,
            Executor executor,
            boolean enabled,
            int keyVersion) {
        this.jdbcTemplate = jdbcTemplate;
        this.cryptoService = cryptoService;
        this.telemetryExecutor = executor;
        this.ownedExecutor = null;
        this.enabled = enabled;
        this.keyVersion = validateKeyVersion(keyVersion);
    }

    private static short validateKeyVersion(int keyVersion) {
        if (keyVersion < 1 || keyVersion > Short.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "app.ml.telemetry.key-version must be between 1 and " + Short.MAX_VALUE);
        }
        return (short) keyVersion;
    }

    @PreDestroy
    public void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
            try {
                if (!ownedExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    ownedExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                ownedExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public short getKeyVersion() {
        return keyVersion;
    }

    /** Maps behavioral feedback events into ordinal relevance labels for Learning-to-Rank. */
    public static int labelScoreForSignal(String signalType) {
        if (signalType == null) return 0;
        return switch (signalType.trim().toUpperCase(Locale.ROOT)) {
            case "OUTCOME_NEG" -> -1;
            case "OPEN", "ASK_HIT" -> 1;
            case "SEARCH_CLICK", "PIN", "RESOLVE" -> 2;
            case "OUTCOME_POS" -> 3;
            default -> 0;
        };
    }

    /**
     * Deterministic 16-hex-char server-keyed HMAC tag derived from a dedicated HKDF telemetry subkey.
     * Length-prefixes domain and value to avoid delimiter ambiguity.
     * Returns Optional.empty() on blank input or crypto failure — never emits a shared sentinel.
     */
    public Optional<String> hashTag(String domain, String value) {
        if (domain == null || domain.isBlank() || value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            var key = cryptoService.getMlTelemetryHmacKey();
            if (key == null) {
                return Optional.empty();
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            String payload = domain.length() + ":" + domain + ":" + value.length() + ":" + value;
            byte[] tag = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Optional.of(HexFormat.of().formatHex(tag).substring(0, 16));
        } catch (Exception e) {
            log.debug("ML telemetry HMAC failed: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public void recordImpressions(String userId, String rawQuery, String rankerVersion, List<ImpressionFeatures> rows) {
        if (!enabled || userId == null || userId.isBlank() || rows == null || rows.isEmpty()) {
            return;
        }
        String normQuery = normalizeQuery(rawQuery);
        Optional<String> optUserHash = hashTag("ml:user", userId);
        Optional<String> optQueryHash = hashTag("ml:query", userId.length() + ":" + userId + ":" + normQuery);
        if (optUserHash.isEmpty() || optQueryHash.isEmpty()) {
            return;
        }
        String userHash = optUserHash.get();
        String queryHash = optQueryHash.get();
        String version = (rankerVersion == null || rankerVersion.isBlank()) ? "v0-heuristic" : rankerVersion.trim();
        String cappedVersion = version.length() > 32 ? version.substring(0, 32) : version;
        int cap = Math.min(rows.size(), MAX_IMPRESSIONS_PER_QUERY);
        List<Object[]> batch = new ArrayList<>(cap);
        for (int i = 0; i < cap; i++) {
            ImpressionFeatures r = rows.get(i);
            if (r.memoryId() == null) continue;
            Optional<String> optMemHash = hashTag("ml:mem", String.valueOf(r.memoryId()));
            if (optMemHash.isEmpty()) continue;
            batch.add(new Object[]{
                    userHash,
                    keyVersion,
                    queryHash,
                    optMemHash.get(),
                    cappedVersion,
                    r.positionShown(),
                    sanitize(r.rrfNorm()),
                    sanitize(r.rawSim()),
                    sanitize(r.importanceNorm()),
                    sanitize(r.outcomeNorm()),
                    sanitize(r.salienceNorm()),
                    sanitize(r.centralityNorm()),
                    sanitize(r.recencyNorm()),
                    sanitize(r.adaptiveWeight()),
                    sanitize(r.heuristicScore()),
                    r.rerankerScore() != null && Double.isFinite(r.rerankerScore()) ? r.rerankerScore() : null
            });
        }
        if (batch.isEmpty()) return;
        long enqueuedNanos = System.nanoTime();
        telemetryExecutor.execute(() -> {
            dbWriteLock.lock();
            try {
                if (isTombstoned(userHash, enqueuedNanos)) {
                    return;
                }
                jdbcTemplate.batchUpdate(
                        """
                                INSERT INTO ml_rank_impressions (
                                    user_hash, key_version, query_hash, memory_id_hash, ranker_version, position_shown,
                                    rrf_norm, raw_sim, importance_norm, outcome_norm, salience_norm,
                                    centrality_norm, recency_norm, adaptive_weight, heuristic_score,
                                    reranker_score, label_score, created_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, NOW())
                                """,
                        batch);
            } catch (Exception e) {
                log.debug("Fail-open ML telemetry batch insert skipped: {}", e.getMessage());
            } finally {
                dbWriteLock.unlock();
            }
        });
    }

    public void recordSignalLabel(String userId, Long memoryId, String signalType) {
        recordSignalLabel(userId, memoryId, signalType, null);
    }

    /**
     * Records a relevance label on the single most recent matching impression (within 2h),
     * optionally scoped to the originating query.
     * Precedence (symmetric):
     * - Explicit outcome signals (OUTCOME_NEG=-1, OUTCOME_POS=3) update any prior label.
     * - Implicit interaction signals (OPEN/ASK_HIT=1, SEARCH_CLICK/PIN/RESOLVE=2) never
     *   overwrite OUTCOME_NEG (-1) and never downgrade stronger positive labels.
     */
    public void recordSignalLabel(String userId, Long memoryId, String signalType, String rawQuery) {
        if (!enabled || userId == null || userId.isBlank() || memoryId == null) {
            return;
        }
        int label = labelScoreForSignal(signalType);
        if (label == 0) return;
        Optional<String> optUserHash = hashTag("ml:user", userId);
        Optional<String> optMemHash = hashTag("ml:mem", String.valueOf(memoryId));
        if (optUserHash.isEmpty() || optMemHash.isEmpty()) {
            return;
        }
        Optional<String> optQueryHash = Optional.empty();
        if (rawQuery != null && !rawQuery.isBlank()) {
            optQueryHash = hashTag("ml:query", userId.length() + ":" + userId + ":" + normalizeQuery(rawQuery));
            if (optQueryHash.isEmpty()) {
                return;
            }
        }
        String userHash = optUserHash.get();
        String memHash = optMemHash.get();
        String queryHash = optQueryHash.orElse(null);
        boolean isExplicitOutcome = (label == -1 || label == 3);
        long enqueuedNanos = System.nanoTime();
        telemetryExecutor.execute(() -> {
            dbWriteLock.lock();
            try {
                if (isTombstoned(userHash, enqueuedNanos)) {
                    return;
                }
                if (queryHash != null) {
                    if (isExplicitOutcome) {
                        jdbcTemplate.update(
                                """
                                        UPDATE ml_rank_impressions
                                        SET label_score = ?
                                        WHERE id = (
                                            SELECT id FROM ml_rank_impressions
                                            WHERE user_hash = ?
                                              AND key_version = ?
                                              AND memory_id_hash = ?
                                              AND query_hash = ?
                                              AND created_at >= NOW() - INTERVAL '2 hours'
                                            ORDER BY created_at DESC, id DESC
                                            LIMIT 1
                                        )
                                        """,
                                label, userHash, keyVersion, memHash, queryHash);
                    } else {
                        jdbcTemplate.update(
                                """
                                        UPDATE ml_rank_impressions
                                        SET label_score = ?
                                        WHERE id = (
                                            SELECT id FROM ml_rank_impressions
                                            WHERE user_hash = ?
                                              AND key_version = ?
                                              AND memory_id_hash = ?
                                              AND query_hash = ?
                                              AND created_at >= NOW() - INTERVAL '2 hours'
                                            ORDER BY created_at DESC, id DESC
                                            LIMIT 1
                                        )
                                          AND label_score >= 0
                                          AND label_score < ?
                                        """,
                                label, userHash, keyVersion, memHash, queryHash, label);
                    }
                } else {
                    if (isExplicitOutcome) {
                        jdbcTemplate.update(
                                """
                                        UPDATE ml_rank_impressions
                                        SET label_score = ?
                                        WHERE id = (
                                            SELECT id FROM ml_rank_impressions
                                            WHERE user_hash = ?
                                              AND key_version = ?
                                              AND memory_id_hash = ?
                                              AND created_at >= NOW() - INTERVAL '2 hours'
                                            ORDER BY created_at DESC, id DESC
                                            LIMIT 1
                                        )
                                        """,
                                label, userHash, keyVersion, memHash);
                    } else {
                        jdbcTemplate.update(
                                """
                                        UPDATE ml_rank_impressions
                                        SET label_score = ?
                                        WHERE id = (
                                            SELECT id FROM ml_rank_impressions
                                            WHERE user_hash = ?
                                              AND key_version = ?
                                              AND memory_id_hash = ?
                                              AND created_at >= NOW() - INTERVAL '2 hours'
                                            ORDER BY created_at DESC, id DESC
                                            LIMIT 1
                                        )
                                          AND label_score >= 0
                                          AND label_score < ?
                                        """,
                                label, userHash, keyVersion, memHash, label);
                    }
                }
            } catch (Exception e) {
                log.debug("Fail-open ML telemetry label update skipped: {}", e.getMessage());
            } finally {
                dbWriteLock.unlock();
            }
        });
    }

    /**
     * Synchronous erasure path for account deletion (runs inside caller's DB transaction).
     * Tombstones queued pre-deletion writes, waits for any in-flight telemetry DB write,
     * and deletes rows directly without swallowing failures so erasure rolls back loudly on error.
     * Deletes across all key_version values sharing user_hash so bumping key-version without
     * rotating BRAIN_MASTER_KEY never orphans prior-version rows.
     * Note: userTombstones and dbWriteLock are JVM-local (single-instance); multi-replica
     * deployments require a shared tombstone/sweep mechanism.
     */
    public int deleteForUserNow(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId is required for ML telemetry deletion");
        }
        String userHash = hashTag("ml:user", userId)
                .orElseThrow(() -> new IllegalStateException("Unable to compute ML telemetry hash for account deletion"));
        userTombstones.put(userHash, System.nanoTime());
        boolean locked = false;
        try {
            locked = dbWriteLock.tryLock(5, TimeUnit.SECONDS);
            if (!locked) {
                throw new IllegalStateException("Timed out waiting for in-flight ML telemetry write during account deletion");
            }
            return jdbcTemplate.update(
                    "DELETE FROM ml_rank_impressions WHERE user_hash = ?",
                    userHash);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while erasing ML telemetry for account deletion", e);
        } finally {
            if (locked) {
                dbWriteLock.unlock();
            }
        }
    }

    /** Daily 90-day retention sweep keeps telemetry table bounded. */
    @Scheduled(initialDelay = 300_000L, fixedDelay = 86_400_000L)
    public void purgeExpiredImpressions() {
        if (!enabled) return;
        try {
            int deleted = jdbcTemplate.update(
                    "DELETE FROM ml_rank_impressions WHERE created_at < NOW() - INTERVAL '90 days'");
            if (deleted > 0) {
                log.info("Purged {} expired ml_rank_impressions rows (>90d)", deleted);
            }
        } catch (Exception e) {
            log.debug("ML telemetry retention sweep skipped: {}", e.getMessage());
        }
    }

    private boolean isTombstoned(String userHash, long enqueuedNanos) {
        Long tomb = userTombstones.getIfPresent(userHash);
        return tomb != null && enqueuedNanos - tomb <= 0L;
    }

    private static String normalizeQuery(String rawQuery) {
        return rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static double sanitize(double v) {
        return Double.isFinite(v) ? Math.round(v * 10000.0) / 10000.0 : 0.0;
    }
}
