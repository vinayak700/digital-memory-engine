package com.memory.context.engine.infrastructure.resilience;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ResilientAiExecutorTest {

    @Test
    void tripsOpenAfterThresholdAndFailsFast() {
        ResilientAiExecutor executor = new ResilientAiExecutor();
        AtomicInteger calls = new AtomicInteger(0);

        for (int i = 0; i < 4; i++) {
            String res = executor.execute(
                    "test-svc",
                    1,
                    5L,
                    () -> {
                        calls.incrementAndGet();
                        throw new ResourceAccessException("timeout");
                    },
                    () -> "fallback");
            assertEquals("fallback", res);
        }

        assertEquals(4, calls.get());
        assertEquals("OPEN", executor.snapshot().get("test-svc").get("state"));

        // Next call must fail fast without hitting the underlying supplier
        String fastFail = executor.execute(
                "test-svc",
                1,
                5L,
                () -> {
                    calls.incrementAndGet();
                    return "ok";
                },
                () -> "circuit-open");
        assertEquals("circuit-open", fastFail);
        assertEquals(4, calls.get());
    }

    @Test
    void retriesTransientErrorAndRecovers() {
        ResilientAiExecutor executor = new ResilientAiExecutor();
        AtomicInteger attempts = new AtomicInteger(0);

        String result = executor.execute(
                "retry-svc",
                3,
                10L,
                () -> {
                    if (attempts.incrementAndGet() < 3) {
                        throw new ResourceAccessException("transient 503");
                    }
                    return "recovered";
                },
                () -> "fallback");

        assertEquals("recovered", result);
        assertEquals(3, attempts.get());
        assertEquals("CLOSED", executor.snapshot().get("retry-svc").get("state"));
    }

    @Test
    void doesNotTripBreakerOnNonTransientError() {
        ResilientAiExecutor executor = new ResilientAiExecutor();

        for (int i = 0; i < 6; i++) {
            String res = executor.execute(
                    "bad-input-svc",
                    1,
                    5L,
                    () -> {
                        throw new IllegalArgumentException("bad input");
                    },
                    () -> "handled");
            assertEquals("handled", res);
        }

        assertEquals("CLOSED", executor.snapshot().get("bad-input-svc").get("state"));
    }
}
