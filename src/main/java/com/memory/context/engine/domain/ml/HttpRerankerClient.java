package com.memory.context.engine.domain.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.llm.LlmUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
    static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    private static final long CIRCUIT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final boolean shadowMode;
    private final URI endpointUri;
    private final String apiKey;
    private final String version;
    private final long timeoutMs;
    private final HttpClient httpClient;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong circuitOpenUntilNanos = new AtomicLong(0L);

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
        URI validated = null;
        if (enabled) {
            try {
                URI candidate = LlmUrlValidator.validateEndpointUrl(endpointUrl, true, allowPrivateEndpoints);
                String host = candidate.getHost() == null ? "" : candidate.getHost().toLowerCase(Locale.ROOT);
                if (!allowPrivateEndpoints && "host.docker.internal".equals(host)) {
                    throw new IllegalArgumentException("host.docker.internal requires allow-private-endpoints=true.");
                }
                validated = candidate;
            } catch (IllegalArgumentException ex) {
                log.warn("ML reranker disabled due to invalid or disallowed app.ml.reranker.url: {}", ex.getMessage());
            }
        }
        this.endpointUri = validated;
        this.enabled = enabled && validated != null;
        this.shadowMode = shadowMode;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.version = (version == null || version.isBlank()) ? "cross-encoder-v1" : version.trim();
        this.timeoutMs = Math.max(100L, Math.min(timeoutMs, 3000L));
        // Avoid spawning selector threads when the reranker is disabled.
        this.httpClient = this.enabled
                ? HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(this.timeoutMs))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build()
                : null;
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
        long openUntil = circuitOpenUntilNanos.get();
        return openUntil != 0L && (System.nanoTime() - openUntil) < 0L;
    }

    @Override
    public Optional<double[]> score(String query, List<String> documents) {
        if (!enabled || httpClient == null || query == null || query.isBlank() || documents == null || documents.isEmpty()) {
            return Optional.empty();
        }
        if (isCircuitOpen()) {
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

            // Streaming bounded subscriber enforces byte cap as chunks arrive; .get(timeoutMs) bounds full body read.
            future = httpClient.sendAsync(req.build(), info -> HttpResponse.BodySubscribers.mapping(
                    new BoundedByteSubscriber(MAX_RESPONSE_BYTES), bytes -> bytes));
            HttpResponse<Optional<byte[]>> resp = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                recordFailure();
                log.debug("Reranker HTTP {} — failing open to heuristic ranker", resp.statusCode());
                return Optional.empty();
            }
            Optional<byte[]> maybePayload = resp.body();
            if (maybePayload.isEmpty()) {
                recordFailure();
                log.debug("Reranker response exceeded {} bytes — failing open", MAX_RESPONSE_BYTES);
                return Optional.empty();
            }

            JsonNode scoresNode = objectMapper.readTree(maybePayload.get()).path("scores");
            if (!scoresNode.isArray() || scoresNode.size() != count) {
                recordFailure();
                log.debug("Reranker returned unexpected score array length — failing open");
                return Optional.empty();
            }
            double[] scores = new double[count];
            for (int i = 0; i < count; i++) {
                JsonNode n = scoresNode.get(i);
                if (!n.isNumber()) {
                    recordFailure();
                    return Optional.empty();
                }
                double v = n.asDouble();
                if (!Double.isFinite(v)) {
                    recordFailure();
                    return Optional.empty();
                }
                scores[i] = Math.max(0.0, Math.min(1.0, v));
            }
            consecutiveFailures.set(0);
            circuitOpenUntilNanos.set(0L);
            return Optional.of(scores);
        } catch (Exception e) {
            if (future != null) {
                future.cancel(true);
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            recordFailure();
            log.debug("Reranker call failed open: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private void recordFailure() {
        int fails = consecutiveFailures.incrementAndGet();
        if (fails >= CIRCUIT_FAILURE_THRESHOLD) {
            circuitOpenUntilNanos.set(System.nanoTime() + CIRCUIT_COOLDOWN_NANOS);
            log.debug("Reranker circuit opened for {}s after {} consecutive failures",
                    TimeUnit.NANOSECONDS.toSeconds(CIRCUIT_COOLDOWN_NANOS), fails);
        }
    }

    /** Streaming subscriber that cancels immediately once cumulative bytes exceed maxBytes. */
    private static final class BoundedByteSubscriber implements HttpResponse.BodySubscriber<Optional<byte[]>> {
        private final int maxBytes;
        private final ByteArrayOutputStream buffer;
        private final CompletableFuture<Optional<byte[]>> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int total;
        private boolean overflowed;

        BoundedByteSubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
            this.buffer = new ByteArrayOutputStream(Math.min(4096, maxBytes));
        }

        @Override
        public CompletionStage<Optional<byte[]>> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (overflowed) return;
            for (ByteBuffer bb : items) {
                int remaining = bb.remaining();
                if (remaining > maxBytes - total) {
                    overflowed = true;
                    subscription.cancel();
                    result.complete(Optional.empty());
                    return;
                }
                byte[] chunk = new byte[remaining];
                bb.get(chunk);
                buffer.write(chunk, 0, remaining);
                total += remaining;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!overflowed) {
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!overflowed) {
                result.complete(Optional.of(buffer.toByteArray()));
            }
        }
    }
}
