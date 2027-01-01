package com.memory.context.engine.domain.ml;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import com.memory.context.engine.domain.cognition.BrainXRayService;
import com.memory.context.engine.domain.relationship.entity.RelationshipType;
import com.memory.context.engine.domain.search.api.dto.SearchResult;
import com.memory.context.engine.domain.search.service.HybridReranker;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;

import javax.crypto.spec.SecretKeySpec;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiMlGateStackTest {

    @Test
    void deterministicBeliefClassifierSeparatesTemporalUpdatesContradictionsAndEntailment() {
        DeterministicBeliefClassifier clf = new DeterministicBeliefClassifier();

        var temporal = clf.classify(
                "Switched from PostgreSQL 15 to PostgreSQL 17 for faster HNSW scans.",
                "We run PostgreSQL 15 for primary memory storage.",
                "CONTRADICTS");
        assertEquals(BeliefRelation.TEMPORAL_UPDATE, temporal.relation());

        var conflict = clf.classify(
                "Always disable caching for search endpoints to avoid stale data.",
                "Always enable caching for search endpoints to lower read latency.",
                "");
        assertEquals(BeliefRelation.CONTRADICTION, conflict.relation());

        var entail = clf.classify(
                "Redis two-tier caching slashes warm read latency under 100ms.",
                "Redis L1 L2 caching cuts warm read latency cleanly.",
                "");
        assertEquals(BeliefRelation.ENTAILMENT, entail.relation());

        var neutral = clf.classify(
                "Booked Tokyo sunset tickets for Shibuya Sky.",
                "Buy spinach, oats, and almond milk tomorrow.",
                "");
        assertEquals(BeliefRelation.NEUTRAL, neutral.relation());
    }

    @Test
    void httpNliClassifierParsesValidResponseAndFailsOpenWithCircuitBreaker() throws Exception {
        ObjectMapper om = new ObjectMapper();
        DeterministicBeliefClassifier fallback = new DeterministicBeliefClassifier();
        AtomicInteger errHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/nli-ok", ex -> send(ex, 200,
                "{\"label\":\"TEMPORAL_UPDATE\",\"confidence\":0.93,\"reason\":\"Migrated to newer version.\"}"));
        server.createContext("/nli-err", ex -> {
            errHits.incrementAndGet();
            send(ex, 503, "{}");
        });
        server.start();
        try {
            // Remote http:// rejected and falls back cleanly
            HttpNliBeliefClassifier rejected = new HttpNliBeliefClassifier(
                    om, fallback, true, "http://remote.example.com/nli", false, "", "nli-v1", 500);
            assertFalse(rejected.isEnabled());
            assertEquals(BeliefRelation.TEMPORAL_UPDATE,
                    rejected.classify("Switched from Postgres 15 to 17", "Using Postgres 15", "").relation());

            HttpNliBeliefClassifier ok = new HttpNliBeliefClassifier(
                    om, fallback, true, "http://127.0.0.1:" + port + "/nli-ok", false, "secret", "nli-test", 800);
            var res = ok.classify("Now using v2", "Used v1", "");
            assertEquals(BeliefRelation.TEMPORAL_UPDATE, res.relation());
            assertEquals(0.93, res.confidence(), 1e-6);
            assertEquals("nli-test", res.classifierVersion());

            HttpNliBeliefClassifier failing = new HttpNliBeliefClassifier(
                    om, fallback, true, "http://127.0.0.1:" + port + "/nli-err", false, "", "nli-test", 500);
            for (int i = 0; i < 4; i++) {
                var fb = failing.classify("Enable redis cache", "Disable redis cache", "");
                assertEquals(BeliefRelation.CONTRADICTION, fb.relation());
                assertEquals(DeterministicBeliefClassifier.VERSION, fb.classifierVersion());
            }
            assertTrue(failing.isCircuitOpen());
            assertEquals(SafeOutboundHttpSupport.CIRCUIT_FAILURE_THRESHOLD, errHits.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void embeddingClusteringDiscoversThemesUnlinkedPairsAndSoftAliases() {
        EmbeddingClusteringService svc = new EmbeddingClusteringService();
        assertArrayEquals(new float[]{0.5f, -0.5f, 0.25f, 0.75f},
                EmbeddingClusteringService.parseVectorLiteral("[0.5, -0.5, 0.25, 0.75]"), 1e-6f);
        assertNull(EmbeddingClusteringService.parseVectorLiteral("[NaN,0.1,0.2,0.3]"));

        var notes = List.of(
                new EmbeddingClusteringService.EmbeddedNote(1, "Redis TTL rule", List.of("cache", "redis"), new float[]{0.9f, 0.1f, 0.0f, 0.0f}),
                new EmbeddingClusteringService.EmbeddedNote(2, "Caffeine L1 cache", List.of("cache", "l1-store"), new float[]{0.88f, 0.12f, 0.0f, 0.0f}),
                new EmbeddingClusteringService.EmbeddedNote(3, "Priya Sharma pricing", List.of("priya"), new float[]{0.0f, 0.0f, 0.95f, 0.05f}),
                new EmbeddingClusteringService.EmbeddedNote(4, "My manager review", List.of("manager"), new float[]{0.0f, 0.0f, 0.94f, 0.06f}),
                new EmbeddingClusteringService.EmbeddedNote(5, "Tokyo flight", List.of("travel"), new float[]{0.0f, 0.99f, 0.0f, 0.0f})
        );
        var themes = svc.discoverThemes(notes, Set.of(), 0.74);
        assertEquals(2, themes.size());
        assertTrue(themes.stream().allMatch(EmbeddingClusteringService.ThemeCluster::hasOpenConnection));
        assertTrue(themes.stream().allMatch(t -> t.unlinkedPairs() == 1));

        var aliases = svc.suggestAliases(notes, 0.82);
        assertFalse(aliases.isEmpty());
        assertTrue(aliases.stream().allMatch(EmbeddingClusteringService.AliasSuggestion::requiresConfirmation));
        assertTrue(aliases.stream().anyMatch(a ->
                (a.entityA().equalsIgnoreCase("priya") && a.entityB().equalsIgnoreCase("manager"))
                        || (a.entityA().equalsIgnoreCase("manager") && a.entityB().equalsIgnoreCase("priya"))));
    }

    @Test
    void learnedRankerModelLoadsVerifiedArtifactsSupportsStumpsAndRollsBack(@TempDir Path dir) throws Exception {
        ObjectMapper om = new ObjectMapper();
        String linearJson = """
                {
                  "version": "m2-linear-v1",
                  "model_type": "linear",
                  "bias": -0.5,
                  "weights": {
                    "rrf_norm": 2.0,
                    "heuristic_score": 1.5
                  }
                }
                """;
        Path linearPath = dir.resolve("linear.json");
        Files.writeString(linearPath, linearJson);
        String sha = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(linearJson.getBytes(StandardCharsets.UTF_8)));

        LearnedRankerModel active = new LearnedRankerModel(om, "m2-linear-v1", linearPath.toString(), sha);
        assertTrue(active.isActive());
        assertEquals("m2-linear-v1", active.getVersion());

        var entryHigh = new HybridReranker.RankedEntry(
                SearchResult.builder().id(1L).build(), 0.95, 0.9, 0.8, 0.7, 0.6, 0.5, 0.9, 1.1, 0.9);
        var entryLow = new HybridReranker.RankedEntry(
                SearchResult.builder().id(2L).build(), 0.1, 0.1, 0.2, 0.5, 0.2, 0.0, 0.2, 0.9, 0.1);
        assertTrue(active.score(entryHigh) > active.score(entryLow));

        // Blank SHA-256 fails closed and stays on v0-heuristic
        LearnedRankerModel missingHash = new LearnedRankerModel(om, "m2-linear-v1", linearPath.toString(), "");
        assertFalse(missingHash.isActive());
        assertEquals(LearnedRankerModel.HEURISTIC_VERSION, missingHash.getVersion());

        // Bad SHA-256 refuses artifact and stays on v0-heuristic
        LearnedRankerModel badHash = new LearnedRankerModel(om, "m2-linear-v1", linearPath.toString(), "deadbeef");
        assertFalse(badHash.isActive());
        assertEquals(LearnedRankerModel.HEURISTIC_VERSION, badHash.getVersion());

        // Instant rollback flag disables learned model even with valid file
        LearnedRankerModel rollback = new LearnedRankerModel(om, "v0-heuristic", linearPath.toString(), sha);
        assertFalse(rollback.isActive());
        assertEquals(0.9, rollback.score(entryHigh), 1e-6);

        // Stump ensemble from LightGBM dump format
        String stumpJson = """
                {
                  "version": "m2-lgb-v1",
                  "model_type": "stump_ensemble",
                  "bias": 0.0,
                  "stumps": [
                    {"feature": "raw_sim", "threshold": 0.5, "left_value": -1.2, "right_value": 1.4}
                  ]
                }
                """;
        var stumpArtifact = LearnedRankerModel.parseAndValidate(om, stumpJson.getBytes(StandardCharsets.UTF_8));
        LearnedRankerModel stumpModel = new LearnedRankerModel(stumpArtifact);
        assertTrue(stumpModel.score(entryHigh) > 0.75);
        assertTrue(stumpModel.score(entryLow) < 0.30);
    }

    @Test
    void contextualBanditRrfRouterRoutesQueryClassesWithSafeBounds() {
        ContextualBanditRrfRouter disabled = new ContextualBanditRrfRouter(false);
        assertEquals(ContextualBanditRrfRouter.DEFAULT_WEIGHTS, disabled.routeWeights("HikariCP pool_size"));

        ContextualBanditRrfRouter enabled = new ContextualBanditRrfRouter(true);
        var tech = enabled.routeWeights("spring-boot redis_ttl 91ms");
        assertEquals(ContextualBanditRrfRouter.QueryClass.EXACT_TECH, tech.queryClass());
        assertTrue(tech.ftsWeight() > tech.vectorWeight());
        assertEquals(ContextualBanditRrfRouter.QueryClass.EXACT_TECH, ContextualBanditRrfRouter.classify("95%"));

        var temporal = enabled.routeWeights("What changed since last week?");
        assertEquals(ContextualBanditRrfRouter.QueryClass.TEMPORAL, temporal.queryClass());

        var reflective = enabled.routeWeights("Why did I make that mistake?");
        assertEquals(ContextualBanditRrfRouter.QueryClass.REFLECTIVE, reflective.queryClass());
        assertTrue(reflective.vectorWeight() > reflective.ftsWeight());
    }

    @Test
    @SuppressWarnings("unchecked")
    void mlTelemetryMetricsServiceReportsUserScopedStatusAndGateProgress() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EnvelopeCryptoService crypto = mock(EnvelopeCryptoService.class);
        when(crypto.getMlTelemetryHmacKey()).thenReturn(new SecretKeySpec(new byte[32], "HmacSHA256"));
        RankTelemetryService telemetry = new RankTelemetryService(jdbc, crypto, Runnable::run, true, 1);

        when(jdbc.query(contains("total_rows"), any(ResultSetExtractor.class), anyString()))
                .thenReturn(new double[]{20, 6, 4, 1, 2.0});
        when(jdbc.queryForObject(contains("AVG(rr)"), eq(Double.class), anyString())).thenReturn(0.75);
        when(jdbc.query(contains("q_mrr"), any(RowMapper.class), anyString(), anyString()))
                .thenReturn(List.of(new MlTelemetryMetricsService.RankerVersionMetric("v0-heuristic", 20, 6, 0.75, 2.0, 0.2, 0.05)));
        when(jdbc.queryForObject(eq("SELECT COUNT(*) FROM ml_rank_impressions WHERE label_score <> 0"), eq(Long.class)))
                .thenReturn(250L);

        MlTelemetryMetricsService metrics = new MlTelemetryMetricsService(
                jdbc, telemetry, null, null, null, new ContextualBanditRrfRouter(false), "v0-heuristic");
        var snap = metrics.getStatusForUser("alice");
        assertEquals("v0-heuristic", snap.activeRankerVersion());
        assertEquals(20L, snap.userTotalImpressions());
        assertEquals(0.75, snap.userMrrAt5(), 1e-6);
        assertEquals(250L, snap.globalLabeledEvents());
        assertEquals(25.0, snap.m2ProgressPct(), 0.1);
        assertFalse(snap.m2GateReady());
    }

    @Test
    void brainXRayEnrichesTemporalUpdatesAndPreservesContradictions() {
        BrainXRayService xray = new BrainXRayService(mock(JdbcTemplate.class));
        var nodes = List.of(
                new BrainXRayService.NodeInfo(1L, "Switched from Postgres 15 to 17", 8, null, 0.9, 4.5, List.of("db")),
                new BrainXRayService.NodeInfo(2L, "Using Postgres 15", 7, null, 0.8, 3.0, List.of("db")),
                new BrainXRayService.NodeInfo(3L, "Enable Redis caching", 8, null, 0.9, 4.0, List.of("cache")),
                new BrainXRayService.NodeInfo(4L, "Disable Redis caching", 8, null, 0.9, 2.0, List.of("cache"))
        );
        var edges = List.of(
                new BrainXRayService.EdgeInfo(10L, 1L, 2L, RelationshipType.CONTRADICTS, 0.85, ""),
                new BrainXRayService.EdgeInfo(11L, 3L, 4L, RelationshipType.CONTRADICTS, 0.90, "")
        );
        var snap = xray.analyze(nodes, edges, Map.of(), List.of(), List.of());
        assertEquals(1, snap.contradictions().size());
        assertEquals(1, snap.temporalUpdates().size());
        assertEquals(11L, snap.contradictions().get(0).edgeId());
        assertEquals("CONTRADICTION", snap.contradictions().get(0).classification());
        assertEquals(10L, snap.temporalUpdates().get(0).edgeId());
        assertEquals("TEMPORAL_UPDATE", snap.temporalUpdates().get(0).classification());
        assertEquals("SUPERSEDES", snap.temporalUpdates().get(0).type());
    }

    private static void send(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }
}
