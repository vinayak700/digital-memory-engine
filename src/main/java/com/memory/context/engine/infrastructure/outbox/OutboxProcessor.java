package com.memory.context.engine.infrastructure.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.audit.service.AuditService;
import com.memory.context.engine.domain.memory.event.MemoryCreatedEvent;
import com.memory.context.engine.domain.memory.event.MemoryDomainEvent;
import com.memory.context.engine.domain.memory.event.MemoryUpdatedEvent;
import com.memory.context.engine.domain.search.service.EmbeddingService;
import com.memory.context.engine.infrastructure.kafka.MemoryEventProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

/**
 * Reliable, non-blocking Transactional Outbox worker:
 * 1. Claims a batch & marks PROCESSING inside a tiny DB transaction (lease recovery after 5m).
 * 2. Releases the DB connection BEFORE calling external Gemini/Kafka HTTP endpoints.
 * 3. Commits PROCESSED, or FAILED with exponential backoff (15s -> 60s -> 240s), or DEAD_LETTER.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "app.outbox.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxProcessor {

    private static final int BATCH_SIZE = 20;
    private static final int MAX_RETRIES = 4;
    private static final int LINK_MAX_RETRIES = 8;
    private static final int MAX_PARALLEL_EVENTS = 4;
    private static final int MAX_PARALLEL_LINK_EVENTS = 2;

    private final OutboxEventRepository outboxEventRepository;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final EmbeddingService embeddingService;
    private final ObjectProvider<com.memory.context.engine.domain.relationship.service.IntelligentLinkingService> linkingServiceProvider;
    private final ObjectProvider<MemoryEventProducer> kafkaProducerProvider;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    private final java.util.concurrent.Executor taskExecutor;

    public OutboxProcessor(
            OutboxEventRepository outboxEventRepository,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            AuditService auditService,
            EmbeddingService embeddingService,
            ObjectProvider<com.memory.context.engine.domain.relationship.service.IntelligentLinkingService> linkingServiceProvider,
            ObjectProvider<MemoryEventProducer> kafkaProducerProvider,
            org.springframework.jdbc.core.JdbcTemplate jdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("taskExecutor") java.util.concurrent.Executor taskExecutor) {
        this.outboxEventRepository = outboxEventRepository;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
        this.embeddingService = embeddingService;
        this.linkingServiceProvider = linkingServiceProvider;
        this.kafkaProducerProvider = kafkaProducerProvider;
        this.jdbcTemplate = jdbcTemplate;
        this.taskExecutor = taskExecutor;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:4000}")
    public void processPendingEvents() {
        List<OutboxEvent> batch;
        try {
            batch = transactionTemplate.execute(status -> {
                List<OutboxEvent> claimed = outboxEventRepository.claimNextBatch(BATCH_SIZE, MAX_RETRIES, LINK_MAX_RETRIES);
                Instant now = Instant.now();
                for (OutboxEvent row : claimed) {
                    row.setStatus(OutboxEvent.STATUS_PROCESSING);
                    row.setLockedAt(now);
                }
                return outboxEventRepository.saveAll(claimed);
            });
        } catch (Exception e) {
            log.debug("Outbox poll skipped: {}", e.getMessage());
            return;
        }

        if (batch == null || batch.isEmpty()) {
            return;
        }

        MemoryEventProducer kafkaProducer = kafkaProducerProvider.getIfAvailable();

        // Process up to 4 events concurrently (external HTTP/Kafka calls run outside DB tx)
        // Eliminates head-of-line blocking during write bursts (~4x ingestion throughput).
        if (batch.size() == 1) {
            processSingleEvent(batch.get(0), kafkaProducer);
            return;
        }

        java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(MAX_PARALLEL_EVENTS);
        java.util.concurrent.Semaphore linkPermits = new java.util.concurrent.Semaphore(MAX_PARALLEL_LINK_EVENTS);
        List<java.util.concurrent.CompletableFuture<Void>> futures = batch.stream()
                .map(row -> java.util.concurrent.CompletableFuture.runAsync(() -> {
                    boolean isLink = com.memory.context.engine.domain.relationship.service.IntelligentLinkingService
                            .OUTBOX_EVENT_TYPE_LINK.equals(row.getEventType());
                    boolean acquired = false;
                    boolean acquiredLink = false;
                    try {
                        permits.acquire();
                        acquired = true;
                        if (isLink) {
                            linkPermits.acquire();
                            acquiredLink = true;
                        }
                        processSingleEvent(row, kafkaProducer);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        if (acquiredLink) {
                            linkPermits.release();
                        }
                        if (acquired) {
                            permits.release();
                        }
                    }
                }, taskExecutor))
                .toList();

        java.util.concurrent.CompletableFuture.allOf(
                futures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
    }

    private void processSingleEvent(OutboxEvent row, MemoryEventProducer kafkaProducer) {
        boolean isLink = com.memory.context.engine.domain.relationship.service.IntelligentLinkingService
                .OUTBOX_EVENT_TYPE_LINK.equals(row.getEventType());
        try {
            // External HTTP work runs OUTSIDE any DB transaction — zero HikariCP pool starvation
            if (isLink) {
                var linkingService = linkingServiceProvider.getIfAvailable();
                if (linkingService != null) {
                    linkingService.processDurableLinkJob(row.getAggregateId(), row.getUserId());
                }
            } else {
                MemoryDomainEvent event = objectMapper.readValue(row.getPayload(), MemoryDomainEvent.class);

                auditService.recordAuditEvent(event);

                if (event instanceof MemoryCreatedEvent created) {
                    embeddingService.generateEmbedding(created.getMemoryId(), created.getUserId());
                } else if (event instanceof MemoryUpdatedEvent updated
                        && updated.getUpdatedFields() != null
                        && (updated.getUpdatedFields().contains("title")
                                || updated.getUpdatedFields().contains("content"))) {
                    embeddingService.generateEmbedding(updated.getMemoryId(), updated.getUserId());
                }

                if (kafkaProducer != null) {
                    kafkaProducer.publishEventSync(event);
                    kafkaProducer.publishAuditEventSync(event);
                }
            }

            transactionTemplate.executeWithoutResult(status -> {
                if (!outboxEventRepository.existsById(row.getId())) {
                    return;
                }
                row.setStatus(OutboxEvent.STATUS_PROCESSED);
                row.setProcessedAt(Instant.now());
                row.setLockedAt(null);
                row.setNextRetryAt(null);
                row.setLastError(null);
                outboxEventRepository.save(row);
            });
        } catch (org.springframework.orm.ObjectOptimisticLockingFailureException stale) {
            log.debug("Outbox event id={} was deleted concurrently (e.g. account deletion)", row.getId());
        } catch (Exception e) {
            int attempts = row.getRetryCount() + 1;
            boolean isTransientLink = isLink
                    && e instanceof com.memory.context.engine.domain.relationship.service.IntelligentLinkingService.TransientLinkingException;
            int maxAllowed = isLink ? LINK_MAX_RETRIES : MAX_RETRIES;
            long baseBackoff = isTransientLink
                    ? Math.min(600L, 30L * (1L << Math.min(attempts - 1, 5))) // 30s, 60s, 120s, 240s, 480s, 600s
                    : 15L * (1L << Math.min(attempts - 1, 4)); // 15s, 30s, 60s, 120s, 240s
            long jitter = isTransientLink
                    ? java.util.concurrent.ThreadLocalRandom.current().nextLong(0L, 16L)
                    : 0L;
            long backoffSeconds = baseBackoff + jitter;
            String nextStatus = attempts >= maxAllowed
                    ? OutboxEvent.STATUS_DEAD_LETTER
                    : OutboxEvent.STATUS_FAILED;
            String err = truncate(e.getMessage(), 500);
            if (isTransientLink && !OutboxEvent.STATUS_DEAD_LETTER.equals(nextStatus)) {
                log.info("Outbox LINK_MEMORY id={} rate-limited, retrying in {}s (attempt {}/{})",
                        row.getId(), backoffSeconds, attempts, maxAllowed);
            } else {
                log.warn("Outbox event id={} {} (attempt {}/{}): {}",
                        row.getId(), nextStatus, attempts, maxAllowed, err);
            }

            try {
                transactionTemplate.executeWithoutResult(status -> {
                    if (!outboxEventRepository.existsById(row.getId())) {
                        return;
                    }
                    row.setRetryCount(attempts);
                    row.setStatus(nextStatus);
                    row.setLockedAt(null);
                    row.setNextRetryAt(Instant.now().plusSeconds(backoffSeconds));
                    row.setLastError(err);
                    outboxEventRepository.save(row);
                });
            } catch (org.springframework.orm.ObjectOptimisticLockingFailureException stale) {
                log.debug("Outbox event id={} was deleted concurrently during retry update", row.getId());
            }
        }
    }

    /**
     * Bounded retention & hygiene job preventing infinite bloat in outbox_events and token tables.
     * Deletes in small indexed chunks (<= 2000 rows) so locks stay sub-millisecond.
     */
    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 120_000L)
    public void purgeStaleOperationalRows() {
        try {
            int outboxDeleted = jdbcTemplate.update(
                    """
                            DELETE FROM outbox_events
                            WHERE id IN (
                                SELECT id FROM outbox_events
                                WHERE status = 'PROCESSED'
                                  AND processed_at < NOW() - INTERVAL '7 days'
                                LIMIT 2000
                            )
                            """);
            int refreshDeleted = jdbcTemplate.update(
                    """
                            DELETE FROM refresh_tokens
                            WHERE id IN (
                                SELECT id FROM refresh_tokens
                                WHERE expires_at < NOW() - INTERVAL '1 day'
                                LIMIT 2000
                            )
                            """);
            int resetDeleted = jdbcTemplate.update(
                    """
                            DELETE FROM password_reset_tokens
                            WHERE id IN (
                                SELECT id FROM password_reset_tokens
                                WHERE expires_at < NOW() - INTERVAL '1 day'
                                LIMIT 2000
                            )
                            """);
            if (outboxDeleted + refreshDeleted + resetDeleted > 0) {
                log.info("Retention purge completed: outbox={} refreshTokens={} resetTokens={}",
                        outboxDeleted, refreshDeleted, resetDeleted);
            }
        } catch (Exception e) {
            log.debug("Retention purge skipped: {}", e.getMessage());
        }
        try {
            int deadLetterDeleted = jdbcTemplate.update(
                    """
                            DELETE FROM outbox_events
                            WHERE id IN (
                                SELECT id FROM outbox_events
                                WHERE status = 'DEAD_LETTER'
                                  AND created_at < NOW() - INTERVAL '14 days'
                                LIMIT 2000
                            )
                            """);
            if (deadLetterDeleted > 0) {
                log.info("Retention purge completed: deadLetterOutbox={}", deadLetterDeleted);
            }
        } catch (Exception e) {
            log.debug("Dead-letter outbox purge skipped: {}", e.getMessage());
        }
        try {
            int signalEventsDeleted = jdbcTemplate.update(
                    """
                            DELETE FROM memory_signal_events
                            WHERE id IN (
                                SELECT id FROM memory_signal_events
                                WHERE created_at < NOW() - INTERVAL '90 days'
                                LIMIT 2000
                            )
                            """);
            if (signalEventsDeleted > 0) {
                log.info("Retention purge completed: memorySignalEvents={}", signalEventsDeleted);
            }
        } catch (Exception e) {
            log.debug("Memory signal event purge skipped: {}", e.getMessage());
        }
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
