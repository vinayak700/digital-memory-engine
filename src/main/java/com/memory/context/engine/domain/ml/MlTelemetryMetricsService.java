package com.memory.context.engine.domain.ml;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Phase M0 shadow ranking metrics & M2 entry-gate readiness monitor.
 * Aggregates strictly anonymized numerical telemetry from ml_rank_impressions.
 * Zero plaintext queries, note text, or raw usernames are ever read or returned.
 */
@Slf4j
@Service
public class MlTelemetryMetricsService {

    public static final int M2_EVENT_THRESHOLD = 1000;

    public record RankerVersionMetric(
            String rankerVersion,
            long impressions,
            long labeledImpressions,
            double mrrAt5,
            double avgClickRank,
            double positiveRate,
            double negativeRate
    ) {}

    public record MlStatusSnapshot(
            String activeRankerVersion,
            boolean telemetryEnabled,
            boolean rerankerEnabled,
            boolean rerankerShadowMode,
            boolean nliEnabled,
            boolean banditEnabled,
            long userTotalImpressions,
            long userLabeledImpressions,
            double userMrrAt5,
            double userAvgClickRank,
            double userPositiveRate,
            double userNegativeRate,
            long globalLabeledEvents,
            int m2EventThreshold,
            double m2ProgressPct,
            boolean m2GateReady,
            List<RankerVersionMetric> rankerBreakdown
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final RankTelemetryService telemetryService;
    private final RerankerProvider rerankerProvider;
    private final HttpNliBeliefClassifier nliClassifier;
    private final LearnedRankerModel learnedRankerModel;
    private final ContextualBanditRrfRouter banditRouter;

    private final com.github.benmanes.caffeine.cache.Cache<String, Long> globalLabeledCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(4)
                    .expireAfterWrite(java.time.Duration.ofSeconds(60))
                    .build();

    private final String configuredRankerVersion;

    @Autowired
    public MlTelemetryMetricsService(
            JdbcTemplate jdbcTemplate,
            RankTelemetryService telemetryService,
            @Autowired(required = false) RerankerProvider rerankerProvider,
            @Autowired(required = false) HttpNliBeliefClassifier nliClassifier,
            @Autowired(required = false) LearnedRankerModel learnedRankerModel,
            @Autowired(required = false) ContextualBanditRrfRouter banditRouter,
            @Value("${app.ml.ranker.version:v0-heuristic}") String configuredRankerVersion) {
        this.jdbcTemplate = jdbcTemplate;
        this.telemetryService = telemetryService;
        this.rerankerProvider = rerankerProvider;
        this.nliClassifier = nliClassifier;
        this.learnedRankerModel = learnedRankerModel;
        this.banditRouter = banditRouter;
        this.configuredRankerVersion = configuredRankerVersion == null || configuredRankerVersion.isBlank()
                ? "v0-heuristic"
                : configuredRankerVersion.trim();
    }

    /** User-scoped ranking quality snapshot + aggregate M2 readiness gate progress. */
    public MlStatusSnapshot getStatusForUser(String userId) {
        Optional<String> optHash = telemetryService.hashTag("ml:user", userId);
        String activeVersion = (learnedRankerModel != null && learnedRankerModel.isActive())
                ? learnedRankerModel.getVersion()
                : configuredRankerVersion;
        boolean rerankerOn = rerankerProvider != null && rerankerProvider.isEnabled();
        boolean rerankerShadow = rerankerProvider != null && rerankerProvider.isShadowMode();
        boolean nliOn = nliClassifier != null && nliClassifier.isEnabled();
        boolean banditOn = banditRouter != null && banditRouter.isEnabled();

        long userTotal = 0L;
        long userLabeled = 0L;
        double userMrr5 = 0.0;
        double userAvgRank = 0.0;
        double userPosRate = 0.0;
        double userNegRate = 0.0;
        long globalLabeled = 0L;
        List<RankerVersionMetric> breakdown = new ArrayList<>();

        if (optHash.isPresent()) {
            String userHash = optHash.get();
            try {
                var totals = jdbcTemplate.query(
                        """
                                SELECT COUNT(*) AS total_rows,
                                       COUNT(*) FILTER (WHERE label_score <> 0) AS labeled_rows,
                                       COUNT(*) FILTER (WHERE label_score >= 2) AS pos_rows,
                                       COUNT(*) FILTER (WHERE label_score = -1) AS neg_rows,
                                       COALESCE(AVG(position_shown) FILTER (WHERE label_score >= 1), 0.0)::float8 AS avg_click_rank
                                FROM ml_rank_impressions
                                WHERE user_hash = ?
                                """,
                        rs -> rs.next() ? new double[]{
                                rs.getLong("total_rows"),
                                rs.getLong("labeled_rows"),
                                rs.getLong("pos_rows"),
                                rs.getLong("neg_rows"),
                                rs.getDouble("avg_click_rank")
                        } : new double[5],
                        userHash);
                userTotal = (long) totals[0];
                userLabeled = (long) totals[1];
                userPosRate = userTotal > 0 ? round3(totals[2] / userTotal) : 0.0;
                userNegRate = userTotal > 0 ? round3(totals[3] / userTotal) : 0.0;
                userAvgRank = round2(totals[4]);

                Double mrrObj = jdbcTemplate.queryForObject(
                        """
                                SELECT COALESCE(AVG(rr), 0.0)::float8
                                FROM (
                                    SELECT query_hash,
                                           MAX(CASE WHEN label_score >= 2 AND position_shown <= 5
                                                    THEN 1.0 / position_shown ELSE 0.0 END) AS rr
                                    FROM ml_rank_impressions
                                    WHERE user_hash = ?
                                    GROUP BY query_hash
                                    HAVING COUNT(*) FILTER (WHERE label_score <> 0) > 0
                                ) q
                                """,
                        Double.class,
                        userHash);
                userMrr5 = mrrObj != null ? round3(mrrObj) : 0.0;

                breakdown = jdbcTemplate.query(
                        """
                                WITH stats AS (
                                    SELECT ranker_version,
                                           COUNT(*) AS total_rows,
                                           COUNT(*) FILTER (WHERE label_score <> 0) AS labeled_rows,
                                           COUNT(*) FILTER (WHERE label_score >= 2) AS pos_rows,
                                           COUNT(*) FILTER (WHERE label_score = -1) AS neg_rows,
                                           COALESCE(AVG(position_shown) FILTER (WHERE label_score >= 1), 0.0)::float8 AS avg_click_rank
                                    FROM ml_rank_impressions
                                    WHERE user_hash = ?
                                    GROUP BY ranker_version
                                ),
                                q_mrr AS (
                                    SELECT ranker_version,
                                           query_hash,
                                           MAX(CASE WHEN label_score >= 2 AND position_shown <= 5
                                                    THEN 1.0 / position_shown ELSE 0.0 END) AS rr
                                    FROM ml_rank_impressions
                                    WHERE user_hash = ?
                                    GROUP BY ranker_version, query_hash
                                    HAVING COUNT(*) FILTER (WHERE label_score <> 0) > 0
                                ),
                                mrr_by_ver AS (
                                    SELECT ranker_version, COALESCE(AVG(rr), 0.0)::float8 AS mrr5
                                    FROM q_mrr
                                    GROUP BY ranker_version
                                )
                                SELECT s.ranker_version, s.total_rows, s.labeled_rows,
                                       s.pos_rows, s.neg_rows, s.avg_click_rank,
                                       COALESCE(m.mrr5, 0.0)::float8 AS mrr5
                                FROM stats s
                                LEFT JOIN mrr_by_ver m ON m.ranker_version = s.ranker_version
                                ORDER BY s.total_rows DESC
                                LIMIT 10
                                """,
                        (rs, i) -> {
                            long tot = rs.getLong("total_rows");
                            return new RankerVersionMetric(
                                    rs.getString("ranker_version"),
                                    tot,
                                    rs.getLong("labeled_rows"),
                                    round3(rs.getDouble("mrr5")),
                                    round2(rs.getDouble("avg_click_rank")),
                                    tot > 0 ? round3(rs.getLong("pos_rows") / (double) tot) : 0.0,
                                    tot > 0 ? round3(rs.getLong("neg_rows") / (double) tot) : 0.0);
                        },
                        userHash, userHash);
            } catch (Exception e) {
                log.debug("ML status user query skipped: {}", e.getMessage());
            }
        }

        try {
            Long cachedGlobal = globalLabeledCache.getIfPresent("global");
            if (cachedGlobal != null) {
                globalLabeled = cachedGlobal;
            } else {
                Long count = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM ml_rank_impressions WHERE label_score <> 0",
                        Long.class);
                globalLabeled = count != null ? count : 0L;
                globalLabeledCache.put("global", globalLabeled);
            }
        } catch (Exception e) {
            log.debug("ML status global count skipped: {}", e.getMessage());
        }

        double progress = round1(Math.min(100.0, (globalLabeled * 100.0) / M2_EVENT_THRESHOLD));
        return new MlStatusSnapshot(
                activeVersion,
                telemetryService.isEnabled(),
                rerankerOn,
                rerankerShadow,
                nliOn,
                banditOn,
                userTotal,
                userLabeled,
                userMrr5,
                userAvgRank,
                userPosRate,
                userNegRate,
                globalLabeled,
                M2_EVENT_THRESHOLD,
                progress,
                globalLabeled >= M2_EVENT_THRESHOLD,
                breakdown);
    }

    /** Nightly anonymized shadow ranking metrics snapshot log (zero PII). */
    @Scheduled(initialDelay = 600_000L, fixedDelay = 86_400_000L)
    public void logNightlyShadowMetrics() {
        if (!telemetryService.isEnabled()) return;
        try {
            List<String> lines = jdbcTemplate.query(
                    """
                            SELECT ranker_version,
                                   COUNT(*) AS total_rows,
                                   COUNT(*) FILTER (WHERE label_score <> 0) AS labeled_rows,
                                   COALESCE(AVG(position_shown) FILTER (WHERE label_score >= 1), 0.0)::float8 AS avg_rank
                            FROM ml_rank_impressions
                            WHERE created_at >= NOW() - INTERVAL '30 days'
                            GROUP BY ranker_version
                            ORDER BY total_rows DESC
                            LIMIT 10
                            """,
                    (rs, i) -> "%s[rows=%d labeled=%d avgClickRank=%.2f]".formatted(
                            rs.getString("ranker_version"),
                            rs.getLong("total_rows"),
                            rs.getLong("labeled_rows"),
                            rs.getDouble("avg_rank")));
            if (!lines.isEmpty()) {
                log.info("Nightly ML shadow metrics (30d): {}", String.join(", ", lines));
            }
        } catch (Exception e) {
            log.debug("Nightly ML shadow metrics skipped: {}", e.getMessage());
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
