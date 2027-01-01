package com.memory.context.engine.domain.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Cloud-agnostic HTTP NLI / temporal belief-evolution classifier (Phase M1b).
 * Contract:
 *   POST {url}  {"premise": "...", "hypothesis": "...", "edgeHint": "..."}
 *   Response:   {"label": "CONTRADICTION|TEMPORAL_UPDATE|ENTAILMENT|NEUTRAL", "confidence": 0.91, "reason": "..."}
 *
 * Disabled by default (app.ml.nli.enabled=false). Strictly fail-open to DeterministicBeliefClassifier.
 * Never logs note text, URLs with credentials, or API keys.
 */
@Slf4j
@Primary
@Component
public class HttpNliBeliefClassifier implements BeliefEvolutionClassifier {

    private static final int MAX_TEXT_CHARS = 1200;
    static final int MAX_RESPONSE_BYTES = 64 * 1024;

    private final ObjectMapper objectMapper;
    private final DeterministicBeliefClassifier fallback;
    private final boolean enabled;
    private final URI endpointUri;
    private final String apiKey;
    private final String version;
    private final long timeoutMs;
    private final HttpClient httpClient;
    private final SafeOutboundHttpSupport.CircuitBreaker breaker =
            new SafeOutboundHttpSupport.CircuitBreaker(
                    "NLI classifier",
                    SafeOutboundHttpSupport.CIRCUIT_FAILURE_THRESHOLD,
                    SafeOutboundHttpSupport.CIRCUIT_COOLDOWN_NANOS);

    @Autowired
    public HttpNliBeliefClassifier(
            ObjectMapper objectMapper,
            DeterministicBeliefClassifier fallback,
            @Value("${app.ml.nli.enabled:false}") boolean enabled,
            @Value("${app.ml.nli.url:}") String endpointUrl,
            @Value("${app.ml.nli.allow-private-endpoints:false}") boolean allowPrivateEndpoints,
            @Value("${app.ml.nli.api-key:}") String apiKey,
            @Value("${app.ml.nli.version:deberta-mnli-v1}") String version,
            @Value("${app.ml.nli.timeout-ms:800}") long timeoutMs) {
        this.objectMapper = objectMapper;
        this.fallback = fallback != null ? fallback : new DeterministicBeliefClassifier();
        this.endpointUri = enabled
                ? SafeOutboundHttpSupport.validateMlEndpoint(endpointUrl, allowPrivateEndpoints, "app.ml.nli.url")
                : null;
        this.enabled = enabled && this.endpointUri != null;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.version = (version == null || version.isBlank()) ? "deberta-mnli-v1" : version.trim();
        this.timeoutMs = Math.max(100L, Math.min(timeoutMs, 3000L));
        this.httpClient = this.enabled ? SafeOutboundHttpSupport.newClient(this.timeoutMs) : null;
    }

    public boolean isEnabled() {
        return enabled;
    }

    boolean isCircuitOpen() {
        return breaker.isOpen();
    }

    @Override
    public BeliefClassification classify(String sourceText, String targetText, String edgeHint) {
        if (!enabled || httpClient == null
                || sourceText == null || sourceText.isBlank()
                || targetText == null || targetText.isBlank()) {
            return fallback.classify(sourceText, targetText, edgeHint);
        }
        long epoch = breaker.tryAcquire();
        if (epoch < 0L) {
            return fallback.classify(sourceText, targetText, edgeHint);
        }
        CompletableFuture<HttpResponse<Optional<byte[]>>> future = null;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("premise", cap(targetText));
            body.put("hypothesis", cap(sourceText));
            if (edgeHint != null && !edgeHint.isBlank()) {
                body.put("edgeHint", edgeHint.trim().toUpperCase(Locale.ROOT));
            }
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
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body().isEmpty()) {
                breaker.recordFailure(epoch);
                return fallback.classify(sourceText, targetText, edgeHint);
            }
            JsonNode root = objectMapper.readTree(resp.body().get());
            BeliefRelation relation = parseRelation(root.path("label").asText(""));
            JsonNode confNode = root.path("confidence");
            if (relation == null || !confNode.isNumber()) {
                breaker.recordFailure(epoch);
                return fallback.classify(sourceText, targetText, edgeHint);
            }
            double conf = confNode.asDouble();
            if (!Double.isFinite(conf)) {
                breaker.recordFailure(epoch);
                return fallback.classify(sourceText, targetText, edgeHint);
            }
            double clamped = Math.round(Math.max(0.0, Math.min(1.0, conf)) * 100.0) / 100.0;
            // Strip control chars/newlines because reason may be surfaced in prompts and UI.
            String rawReason = root.path("reason").asText("");
            String reason = rawReason.replaceAll("[\\p{Cntrl}]+", " ").replaceAll("\\s+", " ").trim();
            if (reason.isBlank()) {
                reason = switch (relation) {
                    case TEMPORAL_UPDATE -> "Belief or approach evolved over time.";
                    case CONTRADICTION -> "These two notes express conflicting claims.";
                    case ENTAILMENT -> "Both notes reinforce the same point.";
                    case NEUTRAL -> "No conflict or evolution detected.";
                };
            } else if (reason.length() > 240) {
                reason = reason.substring(0, 240);
            }
            breaker.recordSuccess(epoch);
            return new BeliefClassification(relation, clamped, reason, version);
        } catch (Exception e) {
            if (future != null) {
                future.cancel(true);
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            breaker.recordFailure(epoch);
            log.debug("NLI classifier failed open: {}", e.getClass().getSimpleName());
            return fallback.classify(sourceText, targetText, edgeHint);
        }
    }

    private static BeliefRelation parseRelation(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "ENTAILMENT" -> BeliefRelation.ENTAILMENT;
            case "NEUTRAL" -> BeliefRelation.NEUTRAL;
            case "CONTRADICTION" -> BeliefRelation.CONTRADICTION;
            case "TEMPORAL_UPDATE", "SUPERSEDES" -> BeliefRelation.TEMPORAL_UPDATE;
            default -> null;
        };
    }

    private static String cap(String s) {
        return s.length() <= MAX_TEXT_CHARS ? s : s.substring(0, MAX_TEXT_CHARS);
    }
}
