package com.memory.context.engine.infrastructure.kafka;

import com.memory.context.engine.domain.memory.event.MemoryDomainEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Kafka producer for memory domain events.
 * Publishes events to Kafka topics for async processing.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = false)
public class MemoryEventProducer {

    private final KafkaTemplate<String, Object> kafkaTemplate;

    private static final long SEND_TIMEOUT_SECONDS = 5L;

    /**
     * Publishes a memory domain event to Kafka and waits for broker ACK (acks=all).
     * Keyed by userId to preserve causal ordering per tenant while scaling across partitions.
     */
    public void publishEventSync(MemoryDomainEvent event) {
        String key = partitionKey(event);
        try {
            var result = kafkaTemplate.send(KafkaConfig.Topics.MEMORY_EVENTS, key, event)
                    .get(SEND_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            log.debug("Event ACKed: type={}, memoryId={}, partition={}, offset={}",
                    event.getEventType(),
                    event.getMemoryId(),
                    result.getRecordMetadata().partition(),
                    result.getRecordMetadata().offset());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Kafka ACK for memoryId=" + event.getMemoryId(), ie);
        } catch (Exception ex) {
            throw new IllegalStateException("Kafka publish failed for memoryId=" + event.getMemoryId() + ": " + ex.getMessage(), ex);
        }
    }

    /**
     * Publishes an event to the audit topic and waits for broker ACK.
     */
    public void publishAuditEventSync(MemoryDomainEvent event) {
        String key = partitionKey(event);
        try {
            kafkaTemplate.send(KafkaConfig.Topics.MEMORY_AUDIT, key, event)
                    .get(SEND_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Kafka audit ACK for memoryId=" + event.getMemoryId(), ie);
        } catch (Exception ex) {
            throw new IllegalStateException("Kafka audit publish failed for memoryId=" + event.getMemoryId() + ": " + ex.getMessage(), ex);
        }
    }

    public void publishEvent(MemoryDomainEvent event) {
        publishEventSync(event);
    }

    public void publishAuditEvent(MemoryDomainEvent event) {
        publishAuditEventSync(event);
    }

    private String partitionKey(MemoryDomainEvent event) {
        if (event.getUserId() != null && !event.getUserId().isBlank()) {
            return event.getUserId();
        }
        return String.valueOf(event.getMemoryId());
    }
}
