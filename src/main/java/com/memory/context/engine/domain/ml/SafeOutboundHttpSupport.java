package com.memory.context.engine.domain.ml;

import com.memory.context.engine.domain.llm.LlmUrlValidator;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared SSRF/HTTPS validation, streaming byte-cap subscriber, and HALF_OPEN-aware
 * lock-free circuit breaker for cloud-agnostic outbound ML HTTP clients.
 * Note: endpoint URLs are operator-configured (never end-user input); DNS validation runs
 * at bean startup (JDK HttpClient does not expose custom per-socket DNS hooks without TLS SNI churn).
 */
@Slf4j
final class SafeOutboundHttpSupport {

    static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    static final long CIRCUIT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30);

    private SafeOutboundHttpSupport() {}

    static URI validateMlEndpoint(String rawUrl, boolean allowPrivateEndpoints, String configPropertyName) {
        try {
            URI candidate = LlmUrlValidator.validateEndpointUrl(rawUrl, true, allowPrivateEndpoints);
            String host = candidate.getHost() == null ? "" : candidate.getHost().toLowerCase(Locale.ROOT);
            if (!allowPrivateEndpoints && "host.docker.internal".equals(host)) {
                throw new IllegalArgumentException("host.docker.internal requires allow-private-endpoints=true.");
            }
            return candidate;
        } catch (IllegalArgumentException ex) {
            log.warn("ML client disabled due to invalid or disallowed {}: {}", configPropertyName, ex.getMessage());
            return null;
        }
    }

    static HttpClient newClient(long timeoutMs) {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * Thread-safe CLOSED -> OPEN -> HALF_OPEN single-probe circuit breaker with epoch guard
     * so stale in-flight successes never prematurely close a freshly opened circuit.
     */
    static final class CircuitBreaker {
        private enum State { CLOSED, OPEN, HALF_OPEN }

        private final String name;
        private final int threshold;
        private final long cooldownNanos;
        private final AtomicReference<State> state = new AtomicReference<>(State.CLOSED);
        private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        private final AtomicLong openUntilNanos = new AtomicLong(0L);
        private final AtomicLong epoch = new AtomicLong(0L);

        CircuitBreaker(String name, int threshold, long cooldownNanos) {
            this.name = name;
            this.threshold = threshold;
            this.cooldownNanos = cooldownNanos;
        }

        /** Returns permit epoch >= 0 if allowed to proceed, or -1L if blocked by OPEN/HALF_OPEN. */
        long tryAcquire() {
            State current = state.get();
            if (current == State.CLOSED) {
                return epoch.get();
            }
            if (current == State.OPEN) {
                long until = openUntilNanos.get();
                if ((System.nanoTime() - until) >= 0L && state.compareAndSet(State.OPEN, State.HALF_OPEN)) {
                    return epoch.incrementAndGet();
                }
                return -1L;
            }
            // HALF_OPEN: single probe already in flight.
            return -1L;
        }

        boolean isOpen() {
            return state.get() == State.OPEN && (System.nanoTime() - openUntilNanos.get()) < 0L;
        }

        void recordSuccess(long acquiredEpoch) {
            if (acquiredEpoch < 0L || epoch.get() != acquiredEpoch) {
                return;
            }
            consecutiveFailures.set(0);
            openUntilNanos.set(0L);
            state.set(State.CLOSED);
        }

        void recordFailure(long acquiredEpoch) {
            if (acquiredEpoch < 0L) {
                return;
            }
            State current = state.get();
            if (current == State.HALF_OPEN && epoch.get() == acquiredEpoch) {
                openCircuit();
                return;
            }
            if (current == State.CLOSED && epoch.get() == acquiredEpoch) {
                int fails = consecutiveFailures.incrementAndGet();
                if (fails >= threshold) {
                    openCircuit();
                }
            }
        }

        private void openCircuit() {
            epoch.incrementAndGet();
            openUntilNanos.set(System.nanoTime() + cooldownNanos);
            state.set(State.OPEN);
            log.debug("{} circuit opened for {}s", name, TimeUnit.NANOSECONDS.toSeconds(cooldownNanos));
        }
    }

    /** Streaming subscriber that cancels immediately once cumulative bytes exceed maxBytes. */
    static final class BoundedByteSubscriber implements HttpResponse.BodySubscriber<Optional<byte[]>> {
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
