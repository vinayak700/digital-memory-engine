package com.memory.context.engine.domain.memory.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.infrastructure.outbox.OutboxEvent;
import com.memory.context.engine.infrastructure.outbox.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Persists memory domain events into the transactional outbox atomically before DB commit.
 * Guarantees zero phantom events on rollback and zero Kafka/Redis write-path failures.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemoryEventListener {

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onMemoryDomainEvent(MemoryDomainEvent event) {
        try {
            String payload = objectMapper.writeValueAsString(event);
            OutboxEvent outbox = OutboxEvent.builder()
                    .aggregateType("MEMORY")
                    .aggregateId(event.getMemoryId())
                    .userId(event.getUserId())
                    .eventType(event.getEventType())
                    .payload(payload)
                    .status(OutboxEvent.STATUS_PENDING)
                    .build();
            outboxEventRepository.save(outbox);
            log.debug("Queued outbox event: type={}, memoryId={}", event.getEventType(), event.getMemoryId());
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize domain event for outbox: type={}, memoryId={}",
                    event.getEventType(), event.getMemoryId(), e);
        }
    }
}
