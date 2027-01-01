package com.memory.context.engine.domain.ml;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import com.memory.context.engine.domain.brain.crypto.FieldEncryptionService;
import com.memory.context.engine.domain.cognition.AdaptiveLearningService;
import com.memory.context.engine.domain.search.api.dto.SearchRequest;
import com.memory.context.engine.domain.search.api.dto.SearchResult;
import com.memory.context.engine.domain.search.service.EmbeddingService;
import com.memory.context.engine.domain.search.service.HybridReranker;
import com.memory.context.engine.domain.search.strategy.VectorSearchStrategy;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import javax.crypto.spec.SecretKeySpec;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RankTelemetryAndRerankerTest {

    private static EnvelopeCryptoService mockCryptoWithTelemetryKey(byte keyByte) {
        EnvelopeCryptoService crypto = mock(EnvelopeCryptoService.class);
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) (keyByte + i);
        when(crypto.getMlTelemetryHmacKey()).thenReturn(new SecretKeySpec(key, "HmacSHA256"));
        return crypto;
    }

    @Test
    void labelScoreMappingCoversBehavioralSignals() {
        assertEquals(-1, RankTelemetryService.labelScoreForSignal("OUTCOME_NEG"));
        assertEquals(0, RankTelemetryService.labelScoreForSignal("UNKNOWN"));
        assertEquals(1, RankTelemetryService.labelScoreForSignal("OPEN"));
        assertEquals(1, RankTelemetryService.labelScoreForSignal("ask_hit"));
        assertEquals(2, RankTelemetryService.labelScoreForSignal("SEARCH_CLICK"));
        assertEquals(2, RankTelemetryService.labelScoreForSignal("PIN"));
        assertEquals(2, RankTelemetryService.labelScoreForSignal("RESOLVE"));
        assertEquals(3, RankTelemetryService.labelScoreForSignal("OUTCOME_POS"));
    }

    @Test
    void hashTagUsesDedicatedKeyIsDeterministicAndNeverReturnsSentinel() {
        EnvelopeCryptoService crypto = mockCryptoWithTelemetryKey((byte) 7);
        Executor direct = Runnable::run;
        RankTelemetryService svc = new RankTelemetryService(mock(JdbcTemplate.class), crypto, direct, true, 2);

        String h1 = svc.hashTag("ml:user", "alice_secret_username").orElseThrow();
        String h2 = svc.hashTag("ml:user", "alice_secret_username").orElseThrow();
        String hOtherDomain = svc.hashTag("ml:query", "alice_secret_username").orElseThrow();

        assertEquals(16, h1.length());
        assertEquals(h1, h2);
        assertNotEquals(h1, hOtherDomain);
        assertFalse(h1.contains("alice"));
        assertNotEquals("0000000000000000", h1);

        // Blank inputs return empty Optional (no shared sentinel)
        assertTrue(svc.hashTag("ml:user", "").isEmpty());
        assertTrue(svc.hashTag("ml:user", "   ").isEmpty());
        assertTrue(svc.hashTag("", "alice").isEmpty());

        // Crypto failures return empty Optional (no shared sentinel)
        EnvelopeCryptoService broken = mock(EnvelopeCryptoService.class);
        when(broken.getMlTelemetryHmacKey()).thenThrow(new IllegalStateException("key unavailable"));
        RankTelemetryService brokenSvc = new RankTelemetryService(mock(JdbcTemplate.class), broken, direct, true);
        assertTrue(brokenSvc.hashTag("ml:user", "alice").isEmpty());

        verify(crypto, never()).getRedisCacheKey();
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordImpressionsInsertsKeyVersionAndSkipsOnCryptoFailure() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RankTelemetryService svc = new RankTelemetryService(jdbc, mockCryptoWithTelemetryKey((byte) 11), Runnable::run, true, 3);
        var row = new RankTelemetryService.ImpressionFeatures(
                42L, 1, 0.9, 0.85, 0.7, 0.5, 0.6, 0.2, 0.95, 1.0, 0.82, null);

        svc.recordImpressions("alice", "redis cache", "v0-heuristic", List.of(row));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<Object[]>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(sqlCaptor.capture(), batchCaptor.capture());
        assertTrue(sqlCaptor.getValue().contains("key_version"));
        assertEquals(1, batchCaptor.getValue().size());
        Object[] params = batchCaptor.getValue().get(0);
        assertEquals((short) 3, params[1]);
        assertNull(params[15]); // nullable reranker_score

        // On crypto failure, no INSERT runs
        JdbcTemplate jdbcBroken = mock(JdbcTemplate.class);
        EnvelopeCryptoService broken = mock(EnvelopeCryptoService.class);
        when(broken.getMlTelemetryHmacKey()).thenReturn(null);
        RankTelemetryService brokenSvc = new RankTelemetryService(jdbcBroken, broken, Runnable::run, true);
        brokenSvc.recordImpressions("alice", "redis cache", "v0-heuristic", List.of(row));
        verifyNoInteractions(jdbcBroken);
    }

    @Test
    void recordSignalLabelScopesLatestRowAndAppliesSymmetricPrecedence() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RankTelemetryService svc = new RankTelemetryService(jdbc, mockCryptoWithTelemetryKey((byte) 13), Runnable::run, true, 2);

        // Implicit signal with query scope: scoped to latest matching row and guarded against overwriting -1 or higher
        svc.recordSignalLabel("alice", 99L, "OPEN", "redis cache");
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sqlCaptor.capture(), eq(1), anyString(), eq((short) 2), anyString(), anyString(), eq(1));
        String implicitSql = sqlCaptor.getValue();
        assertTrue(implicitSql.contains("ORDER BY created_at DESC, id DESC"));
        assertTrue(implicitSql.contains("LIMIT 1"));
        assertTrue(implicitSql.contains("query_hash = ?"));
        assertTrue(implicitSql.contains("label_score >= 0"));
        assertTrue(implicitSql.contains("label_score < ?"));

        reset(jdbc);
        // Explicit OUTCOME_NEG updates latest matching row regardless of prior label
        svc.recordSignalLabel("alice", 99L, "OUTCOME_NEG");
        ArgumentCaptor<String> explicitNegCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(explicitNegCaptor.capture(), eq(-1), anyString(), eq((short) 2), anyString());
        assertTrue(explicitNegCaptor.getValue().contains("LIMIT 1"));
        assertFalse(explicitNegCaptor.getValue().contains("label_score >= 0"));

        reset(jdbc);
        // Explicit OUTCOME_POS also updates latest matching row regardless of prior label
        svc.recordSignalLabel("alice", 99L, "OUTCOME_POS");
        verify(jdbc).update(anyString(), eq(3), anyString(), eq((short) 2), anyString());
    }

    @Test
    void deleteForUserNowAndAdaptiveCleanupFailLoudlyAndTombstoneQueuedWrites() {
        // Invalid keyVersion fails fast instead of silently clamping
        assertThrows(IllegalArgumentException.class, () -> new RankTelemetryService(
                mock(JdbcTemplate.class), mockCryptoWithTelemetryKey((byte) 1), Runnable::run, true, 0));
        assertThrows(IllegalArgumentException.class, () -> new RankTelemetryService(
                mock(JdbcTemplate.class), mockCryptoWithTelemetryKey((byte) 1), Runnable::run, true, 40_000));

        // Fails loudly on missing crypto key (never deletes sentinel)
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EnvelopeCryptoService broken = mock(EnvelopeCryptoService.class);
        when(broken.getMlTelemetryHmacKey()).thenReturn(null);
        RankTelemetryService brokenSvc = new RankTelemetryService(jdbc, broken, Runnable::run, true);
        assertThrows(IllegalStateException.class, () -> brokenSvc.deleteForUserNow("alice"));
        verifyNoInteractions(jdbc);

        // Tombstone drops pre-deletion queued write when drained after deleteForUserNow
        List<Runnable> queue = new ArrayList<>();
        JdbcTemplate tombJdbc = mock(JdbcTemplate.class);
        RankTelemetryService tombSvc = new RankTelemetryService(
                tombJdbc, mockCryptoWithTelemetryKey((byte) 19), queue::add, true, 1);
        var row = new RankTelemetryService.ImpressionFeatures(
                7L, 1, 0.9, 0.85, 0.7, 0.5, 0.6, 0.2, 0.95, 1.0, 0.82, null);
        tombSvc.recordImpressions("alice", "redis", "v0-heuristic", List.of(row));
        assertEquals(1, queue.size());
        tombSvc.deleteForUserNow("alice");
        queue.forEach(Runnable::run);
        verify(tombJdbc, never()).batchUpdate(anyString(), anyList());
        verify(tombJdbc).update(eq("DELETE FROM ml_rank_impressions WHERE user_hash = ?"), anyString());

        // Propagates DB failure through AdaptiveLearningService.cleanupUserData
        JdbcTemplate failingJdbc = mock(JdbcTemplate.class);
        RankTelemetryService failingTelemetry = new RankTelemetryService(
                failingJdbc, mockCryptoWithTelemetryKey((byte) 17), Runnable::run, true, 1);
        when(failingJdbc.update(eq("DELETE FROM ml_rank_impressions WHERE user_hash = ?"), anyString()))
                .thenThrow(new RuntimeException("db down"));

        AdaptiveLearningService learning = new AdaptiveLearningService(
                failingJdbc, mock(FieldEncryptionService.class), mock(PlatformTransactionManager.class));
        @SuppressWarnings("unchecked")
        ObjectProvider<RankTelemetryService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(failingTelemetry);
        ReflectionTestUtils.setField(learning, "telemetryProvider", provider);

        assertThrows(RuntimeException.class, () -> learning.cleanupUserData("alice"));
        verify(failingJdbc).update("DELETE FROM memory_signal_events WHERE user_id = ?", "alice");
        verify(failingJdbc).update("DELETE FROM entity_aliases WHERE user_id = ?", "alice");
        verify(failingJdbc).update(eq("DELETE FROM ml_rank_impressions WHERE user_hash = ?"), anyString());
    }

    @Test
    void httpRerankerEnforcesHttpsSsrfPortAndLogsInvalidConfig() {
        ObjectMapper om = new ObjectMapper();
        assertFalse(new HttpRerankerClient(om, false, false, "http://127.0.0.1:9999/rerank", "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "ftp://example.com/rerank", "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "http://remote.example.com/rerank", "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "http://host.docker.internal:8000/rerank", false, "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "https://user:pass@remote.example.com/rerank", "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "https://remote.example.com:99999/rerank", "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "https://10.0.0.5/rerank", false, "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "https://reranker.internal/rerank", false, "", "v1", 500).isEnabled());
        assertFalse(new HttpRerankerClient(om, true, false, "https://169.254.169.254/latest", false, "", "v1", 500).isEnabled());
        assertTrue(new HttpRerankerClient(om, true, false, "http://127.0.0.1:9999/rerank", false, "", "v1", 500).isEnabled());
        assertTrue(new HttpRerankerClient(om, true, false, "http://host.docker.internal:8000/rerank", true, "", "v1", 500).isEnabled());
        assertTrue(new HttpRerankerClient(om, true, false, "https://10.0.0.5/rerank", true, "", "v1", 500).isEnabled());
    }

    @Test
    void httpRerankerHandlesValidationLimitsOversizedBodyAndCircuitBreaker() throws Exception {
        AtomicInteger capturedDocCount = new AtomicInteger();
        AtomicInteger failHits = new AtomicInteger();
        ObjectMapper om = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();

        server.createContext("/ok", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            int docs = om.readTree(reqBytes).path("documents").size();
            capturedDocCount.set(docs);
            StringBuilder sb = new StringBuilder("{\"scores\":[");
            for (int i = 0; i < docs; i++) {
                if (i > 0) sb.append(',');
                sb.append(i == 0 ? "0.92" : "0.14");
            }
            sb.append("]}");
            byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/mismatch", exchange -> sendJson(exchange, 200, "{\"scores\":[0.5]}"));
        // Valid JSON number that overflows IEEE-754 double to Infinity (exercises !Double.isFinite(v))
        server.createContext("/inf", exchange -> sendJson(exchange, 200, "{\"scores\":[1e309,0.2]}"));
        server.createContext("/err", exchange -> {
            failHits.incrementAndGet();
            sendJson(exchange, 503, "{\"error\":\"unavailable\"}");
        });
        server.createContext("/huge", exchange -> {
            String huge = "{\"scores\":[0.5,0.5],\"pad\":\"" + "x".repeat(HttpRerankerClient.MAX_RESPONSE_BYTES + 1024) + "\"}";
            sendJson(exchange, 200, huge);
        });
        server.start();
        try {
            HttpRerankerClient okClient = new HttpRerankerClient(om, true, true, "http://127.0.0.1:" + port + "/ok", "tok", "ce-test", 1000);
            Optional<double[]> scores = okClient.score("redis cache", List.of("doc1", "doc2"));
            assertTrue(scores.isPresent());
            assertArrayEquals(new double[]{0.92, 0.14}, scores.get(), 1e-6);

            // Truncates >20 docs down to MAX_DOCS (20)
            List<String> twentyFive = new ArrayList<>();
            for (int i = 0; i < 25; i++) twentyFive.add("doc-" + i);
            Optional<double[]> capped = okClient.score("redis cache", twentyFive);
            assertTrue(capped.isPresent());
            assertEquals(HttpRerankerClient.MAX_DOCS, capturedDocCount.get());
            assertEquals(HttpRerankerClient.MAX_DOCS, capped.get().length);

            assertTrue(new HttpRerankerClient(om, true, false, "http://127.0.0.1:" + port + "/mismatch", "", "ce-test", 1000)
                    .score("q", List.of("a", "b")).isEmpty());
            assertTrue(new HttpRerankerClient(om, true, false, "http://127.0.0.1:" + port + "/inf", "", "ce-test", 1000)
                    .score("q", List.of("a", "b")).isEmpty());
            assertTrue(new HttpRerankerClient(om, true, false, "http://127.0.0.1:" + port + "/huge", "", "ce-test", 1000)
                    .score("q", List.of("a", "b")).isEmpty());

            // Circuit breaker opens after 3 consecutive failures and stops hitting upstream
            HttpRerankerClient errClient = new HttpRerankerClient(om, true, false, "http://127.0.0.1:" + port + "/err", "", "ce-test", 1000);
            assertTrue(errClient.score("q", List.of("a")).isEmpty());
            assertTrue(errClient.score("q", List.of("a")).isEmpty());
            assertTrue(errClient.score("q", List.of("a")).isEmpty());
            assertTrue(errClient.isCircuitOpen());
            assertTrue(errClient.score("q", List.of("a")).isEmpty());
            assertEquals(HttpRerankerClient.CIRCUIT_FAILURE_THRESHOLD, failHits.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void vectorSearchStrategyKeepsUnscoredTailBehindScoredPrefixAndLogsNullRerankerScore() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmbeddingService embedding = mock(EmbeddingService.class);
        FieldEncryptionService fieldCrypto = mock(FieldEncryptionService.class);
        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(embedding.embedQuery(anyString())).thenReturn(Optional.of(new float[]{0.1f, 0.2f}));
        when(fieldCrypto.computeQueryBlindTokens(anyString(), anyString())).thenReturn(new String[0]);

        List<SearchResult> vectorRows = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            vectorRows.add(SearchResult.builder()
                    .id((long) i)
                    .title("Note " + i)
                    .content("Distinct topic token" + i + " alpha beta")
                    .similarityScore(0.95 - (i * 0.01))
                    .build());
        }
        when(jdbc.query(contains("halfvec(768)"), any(org.springframework.jdbc.core.RowMapper.class), any(), any(), any(), any()))
                .thenReturn(vectorRows);
        doNothing().when(jdbc).query(contains("FROM memories m"), any(RowCallbackHandler.class), any(Object[].class));

        VectorSearchStrategy strategy = new VectorSearchStrategy(jdbc, embedding, new HybridReranker(), txMgr, fieldCrypto);

        // Return 20 cross-encoder scores all equal to 0.05 (so blended top-20 scores drop far below tail heuristic scores)
        RerankerProvider reranker = mock(RerankerProvider.class);
        when(reranker.isEnabled()).thenReturn(true);
        when(reranker.isShadowMode()).thenReturn(false);
        when(reranker.getVersion()).thenReturn("ce-v2");
        double[] lowScores = new double[20];
        for (int i = 0; i < 20; i++) lowScores[i] = 0.05;
        lowScores[19] = 0.99; // item 20 boosted to #1
        when(reranker.score(anyString(), anyList())).thenReturn(Optional.of(lowScores));

        RankTelemetryService telemetry = mock(RankTelemetryService.class);
        when(telemetry.isEnabled()).thenReturn(true);

        ObjectProvider<RerankerProvider> rerankerProvider = mock(ObjectProvider.class);
        when(rerankerProvider.getIfAvailable()).thenReturn(reranker);
        ObjectProvider<RankTelemetryService> telemetryProvider = mock(ObjectProvider.class);
        when(telemetryProvider.getIfAvailable()).thenReturn(telemetry);
        ReflectionTestUtils.setField(strategy, "rerankerProvider", rerankerProvider);
        ReflectionTestUtils.setField(strategy, "telemetryProvider", telemetryProvider);

        List<SearchResult> results = strategy.search(SearchRequest.builder().query("alpha").limit(25).build(), "alice");
        assertEquals(25, results.size());
        assertEquals(20L, results.get(0).getId());
        // Tail items (21..25) must stay strictly behind all 20 scored items
        for (int i = 20; i < 25; i++) {
            assertTrue(results.get(i).getId() > 20L);
        }

        ArgumentCaptor<String> verCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<RankTelemetryService.ImpressionFeatures>> rowsCaptor = ArgumentCaptor.forClass(List.class);
        verify(telemetry).recordImpressions(eq("alice"), eq("alpha"), verCaptor.capture(), rowsCaptor.capture());
        assertEquals("ce-v2", verCaptor.getValue());
        assertEquals(0.99, rowsCaptor.getValue().get(0).rerankerScore(), 1e-6);

        // Threshold filters out lowered scored items AND drops unscored tail so tail cannot bypass threshold
        reset(telemetry);
        when(telemetry.isEnabled()).thenReturn(true);
        List<SearchResult> thresholded = strategy.search(
                SearchRequest.builder().query("alpha").limit(25).similarityThreshold(0.50).build(), "alice");
        assertEquals(1, thresholded.size());
        assertEquals(20L, thresholded.get(0).getId());
        verify(telemetry).recordImpressions(eq("alice"), eq("alpha"), eq("ce-v2"), rowsCaptor.capture());
        assertEquals(1, rowsCaptor.getValue().size());
        assertEquals(1, rowsCaptor.getValue().get(0).positionShown());

        // Now verify empty score array bails out without switching rankerVersion or logging 0.0
        reset(telemetry);
        when(telemetry.isEnabled()).thenReturn(true);
        when(reranker.score(anyString(), anyList())).thenReturn(Optional.of(new double[0]));
        strategy.search(SearchRequest.builder().query("alpha").limit(5).build(), "alice");
        verify(telemetry).recordImpressions(eq("alice"), eq("alpha"), eq("v0-heuristic"), rowsCaptor.capture());
        assertNull(rowsCaptor.getValue().get(0).rerankerScore());
    }

    @Test
    void hybridRerankerWithFeaturesMatchesRerankOrderingAndBounds() {
        HybridReranker reranker = new HybridReranker();
        Instant now = Instant.now();
        List<HybridReranker.RerankCandidate> pool = List.of(
                new HybridReranker.RerankCandidate(
                        SearchResult.builder().id(1L).title("Redis cache").content("Two-tier TTL").similarityScore(0.8).build(),
                        0.9, 0.8, 8, 4.5, 3, List.of("cache"), now, 1.1, 1.2),
                new HybridReranker.RerankCandidate(
                        SearchResult.builder().id(2L).title("Grocery").content("Buy milk").similarityScore(0.3).build(),
                        0.2, 0.3, 2, null, 0, List.of("personal"), now, 0.9, 1.0));

        List<SearchResult> plain = reranker.rerank("redis cache", pool, 2, now);
        List<HybridReranker.RankedEntry> detailed = reranker.rerankWithFeatures("redis cache", pool, 2, now);

        assertEquals(plain.stream().map(SearchResult::getId).toList(), detailed.stream().map(e -> e.result().getId()).toList());
        assertEquals(1L, detailed.get(0).result().getId());
        assertTrue(detailed.get(0).heuristicScore() > detailed.get(1).heuristicScore());
        assertTrue(detailed.get(0).importanceNorm() >= 0.0 && detailed.get(0).importanceNorm() <= 1.0);
        assertTrue(detailed.get(0).recencyNorm() >= 0.0 && detailed.get(0).recencyNorm() <= 1.0);
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }
}
