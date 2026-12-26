package com.memory.context.engine.infrastructure.resilience;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Lightweight, zero-dependency resilience utility providing:
 * - Independent per-service Circuit Breakers (CLOSED -> OPEN -> HALF_OPEN)
 * - Retry with Exponential Backoff + Full Jitter for transient HTTP/IO errors
 * - Live state snapshots for observability endpoints
 */
@Slf4j
@Component
public class ResilientAiExecutor {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private static final int FAILURE_THRESHOLD = 4;
    private static final long OPEN_DURATION_MS = 30_000L;

    private final com.github.benmanes.caffeine.cache.Cache<String, Breaker> breakers =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(500)
                    .expireAfterAccess(java.time.Duration.ofHours(1))
                    .build();

    private Breaker getBreaker(String serviceName) {
        return breakers.get(serviceName, Breaker::new);
    }

    public <T> T execute(
            String serviceName,
            int maxAttempts,
            long baseDelayMs,
            Supplier<T> action,
            Supplier<T> fallback) {
        Breaker breaker = getBreaker(serviceName);

        if (!breaker.allowRequest()) {
            log.warn("Circuit breaker '{}' is OPEN — failing fast to fallback", serviceName);
            return fallback.get();
        }

        int attempts = Math.max(1, maxAttempts);
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                T result = action.get();
                breaker.recordSuccess();
                return result;
            } catch (Exception e) {
                boolean transientErr = isTransient(e);
                if (transientErr && attempt < attempts) {
                    long maxSleep = baseDelayMs * (1L << Math.min(attempt - 1, 5));
                    long jitteredMs = ThreadLocalRandom.current().nextLong(baseDelayMs / 2, maxSleep + 1);
                    log.warn("Transient failure on '{}' (attempt {}/{}): {} — retrying in {}ms",
                            serviceName, attempt, attempts, e.getMessage(), jitteredMs);
                    try {
                        Thread.sleep(jitteredMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return fallback.get();
                    }
                    continue;
                }

                // Count 5xx/timeouts/429/network failures toward circuit breaker (not user 400 validation errors)
                if (transientErr) {
                    breaker.recordFailure();
                } else {
                    breaker.releaseHalfOpenProbe();
                }
                log.warn("Call failed on '{}' after {}/{} attempts: {}", serviceName, attempt, attempts, e.getMessage());
                return fallback.get();
            }
        }
        return fallback.get();
    }

    public boolean allowStreamRequest(String serviceName) {
        return getBreaker(serviceName).allowRequest();
    }

    public void recordSuccess(String serviceName) {
        getBreaker(serviceName).recordSuccess();
    }

    public void recordFailure(String serviceName) {
        getBreaker(serviceName).recordFailure();
    }

    public Map<String, Map<String, Object>> snapshot() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Breaker b : breakers.asMap().values()) {
            out.put(b.name, b.toMap());
        }
        return out;
    }

    private boolean isTransient(Throwable e) {
        if (e instanceof RestClientResponseException rce) {
            int code = rce.getStatusCode().value();
            return code == 408 || code == 429 || code == 500 || code == 502 || code == 503 || code == 504;
        }
        return e instanceof ResourceAccessException
                || e instanceof java.io.IOException
                || e instanceof java.net.http.HttpTimeoutException;
    }

    private static final class Breaker {
        private final String name;
        private final AtomicReference<State> state = new AtomicReference<>(State.CLOSED);
        private final java.util.concurrent.atomic.AtomicBoolean halfOpenProbeInFlight =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        private final AtomicLong openedAtMs = new AtomicLong(0);
        private final AtomicLong totalCalls = new AtomicLong(0);
        private final AtomicLong totalFailures = new AtomicLong(0);

        private Breaker(String name) {
            this.name = name;
        }

        private boolean allowRequest() {
            totalCalls.incrementAndGet();
            State current = state.get();
            if (current == State.CLOSED) {
                return true;
            }
            if (current == State.OPEN) {
                long elapsed = System.currentTimeMillis() - openedAtMs.get();
                if (elapsed >= OPEN_DURATION_MS && state.compareAndSet(State.OPEN, State.HALF_OPEN)) {
                    return halfOpenProbeInFlight.compareAndSet(false, true);
                }
                return false;
            }
            // HALF_OPEN admits strictly one probe request at a time
            return halfOpenProbeInFlight.compareAndSet(false, true);
        }

        private void releaseHalfOpenProbe() {
            if (state.get() == State.HALF_OPEN) {
                halfOpenProbeInFlight.set(false);
            }
        }

        private void recordSuccess() {
            consecutiveFailures.set(0);
            halfOpenProbeInFlight.set(false);
            State prev = state.getAndSet(State.CLOSED);
            if (prev != State.CLOSED) {
                log.info("Circuit breaker '{}' recovered: {} -> CLOSED", name, prev);
            }
        }

        private void recordFailure() {
            totalFailures.incrementAndGet();
            halfOpenProbeInFlight.set(false);
            int fails = consecutiveFailures.incrementAndGet();
            State current = state.get();
            if (current == State.HALF_OPEN || fails >= FAILURE_THRESHOLD) {
                openedAtMs.set(System.currentTimeMillis());
                if (state.getAndSet(State.OPEN) != State.OPEN) {
                    log.warn("Circuit breaker '{}' TRIPPED OPEN after {} consecutive failures (cooldown {}ms)",
                            name, fails, OPEN_DURATION_MS);
                }
            }
        }

        private Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("state", state.get().name());
            map.put("consecutiveFailures", consecutiveFailures.get());
            map.put("totalCalls", totalCalls.get());
            map.put("totalFailures", totalFailures.get());
            long opened = openedAtMs.get();
            if (opened > 0 && state.get() == State.OPEN) {
                map.put("retryAt", Instant.ofEpochMilli(opened + OPEN_DURATION_MS).toString());
            }
            return map;
        }
    }
}
