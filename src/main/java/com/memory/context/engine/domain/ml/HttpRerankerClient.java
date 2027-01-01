package com.memory.context.engine.domain.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Cloud-agnostic HTTP cross-encoder reranker client.
 * Speaks a minimal JSON contract compatible with any self-hosted ONNX/FastAPI/TEI or cloud rerank proxy:
 *   POST {url}  {"query": "...", "documents": ["...", ...]}
 *   Response:   {"scores": [0.91, 0.14, ...]}
 *
 * Disabled by default (app.ml.reranker.enabled=false). Strictly fail-open with hard wall-clock
 * timeout, SSRF/HTTPS validation, streaming response size cap, and cooldown circuit breaker.
 * Never logs query text, document text, URLs with credentials, or API keys.
 */
@Slf4j
@Component
public class HttpRerankerClient implements RerankerProvider {

    static final int MAX_DOCS = 20;
    private static final int MAX_DOC_CHARS = 1200;
    static final int MAX_RESPONSE_BYTES = 256 * 1024;
    static final int CIRCUIT_FAILURE_THRESHOLD = SafeOutboundHttpSupport.CIRCUIT_FAILURE_THRESHOLD;

    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final boolean shadowMode;
    private final URI endpointUri;
    private final String apiKey;
    private final String version;
    private final long timeoutMs;
    private final HttpClient httpClient;
    private final SafeOutboundHttpSupport.CircuitBreaker breaker =
            new SafeOutboundHttpSupport.CircuitBreaker(
                    "Reranker",
                    SafeOutboundHttpSupport.CIRCUIT_FAILURE_THRESHOLD,
                    SafeOutboundHttpSupport.CIRCUIT_COOLDOWN_NANOS);

    public HttpRerankerClient(
            ObjectMapper objectMapper,
            boolean enabled,
            boolean shadowMode,
            String endpointUrl,
            String apiKey,
            String version,
            long timeoutMs) {
        this(objectMapper, enabled, shadowMode, endpointUrl, false, apiKey, version, timeoutMs);
    }

    @Autowired
    public HttpRerankerClient(
            ObjectMapper objectMapper,
            @Value("${app.ml.reranker.enabled:false}") boolean enabled,
            @Value("${app.ml.reranker.shadow-mode:false}") boolean shadowMode,
            @Value("${app.ml.reranker.url:}") String endpointUrl,
            @Value("${app.ml.reranker.allow-private-endpoints:false}") boolean allowPrivateEndpoints,
            @Value("${app.ml.reranker.api-key:}") String apiKey,
            @Value("${app.ml.reranker.version:cross-encoder-v1}") String version,
            @Value("${app.ml.reranker.timeout-ms:500}") long timeoutMs) {
        this.objectMapper = objectMapper;
        this.endpointUri = enabled
                ? SafeOutboundHttpSupport.validateMlEndpoint(endpointUrl, allowPrivateEndpoints, "app.ml.reranker.url")
                : null;
        this.enabled = enabled && this.endpointUri != null;
        this.shadowMode = shadowMode;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.version = (version == null || version.isBlank()) ? "cross-encoder-v1" : version.trim();
        this.timeoutMs = Math.max(100L, Math.min(timeoutMs, 3000L));
        this.httpClient = this.enabled ? SafeOutboundHttpSupport.newClient(this.timeoutMs) : null;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public boolean isShadowMode() {
        return shadowMode;
    }

    @Override
    public String getVersion() {
        return version;
    }

    boolean isCircuitOpen() {
        return breaker.isOpen();
    }

    @Override
    public Optional<double[]> score(String query, List<String> documents) {
        if (!enabled || httpClient == null || query == null || query.isBlank() || documents == null || documents.isEmpty()) {
            return Optional.empty();
        }
        long epoch = breaker.tryAcquire();
        if (epoch < 0L) {
            return Optional.empty();
        }
        int count = Math.min(documents.size(), MAX_DOCS);
        List<String> trimmedDocs = documents.subList(0, count).stream()
                .map(d -> d == null ? "" : (d.length() > MAX_DOC_CHARS ? d.substring(0, MAX_DOC_CHARS) : d))
                .toList();
        CompletableFuture<HttpResponse<Optional<byte[]>>> future = null;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", query.length() > 400 ? query.substring(0, 400) : query);
            body.put("documents", trimmedDocs);
            String json = objectMapper.writeValueAsString(body);

            HttpRequest.Builder req = HttpRequest.newBuilder(endpointUri)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (!apiKey.isEmpty()) {
                req.header("Authorization", "Bearer " + apiKey);
            }

            future = httpClient.sendAsync(req.build(), info -> HttpResponse.BodySubscribers.mapping(
                    new SafeOutboundHttpSupport.BoundedByteSubscriber(MAX_RESPONSE_BYTES), bytes -> bytes));
            HttpResponse<Optional<byte[]>> resp = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                breaker.recordFailure(epoch);
                log.debug("Reranker HTTP {} — failing open to heuristic ranker", resp.statusCode());
                return Optional.empty();
            }
            Optional<byte[]> maybePayload = resp.body();
            if (maybePayload.isEmpty()) {
                breaker.recordFailure(epoch);
                log.debug("Reranker response exceeded {} bytes — failing open", MAX_RESPONSE_BYTES);
                return Optional.empty();
            }

            JsonNode scoresNode = objectMapper.readTree(maybePayload.get()).path("scores");
            if (!scoresNode.isArray() || scoresNode.size() != count) {
                breaker.recordFailure(epoch);
                log.debug("Reranker returned unexpected score array length — failing open");
                return Optional.empty();
            }
            double[] scores = new double[count];
            for (int i = 0; i < count; i++) {
                JsonNode n = scoresNode.get(i);
                if (!n.isNumber()) {
                    breaker.recordFailure(epoch);
                    return Optional.empty();
                }
                double v = n.asDouble();
                if (!Double.isFinite(v)) {
                    breaker.recordFailure(epoch);
                    return Optional.empty();
                }
                scores[i] = Math.max(0.0, Math.min(1.0, v));
            }
            breaker.recordSuccess(epoch);
            return Optional.of(scores);
        } catch (Exception e) {
            if (future != null) {
                future.cancel(true);
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            breaker.recordFailure(epoch);
            log.debug("Reranker call failed open: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }
}
