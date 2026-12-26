package com.memory.context.engine.domain.audit.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.audit.entity.AuditEvent;
import com.memory.context.engine.domain.audit.repository.AuditRepository;
import com.memory.context.engine.domain.memory.event.MemoryDomainEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists immutable audit trail records for memory domain events.
 * Invoked reliably by the Transactional Outbox processor (no hard Kafka requirement).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuditService {

    private final AuditRepository auditRepository;
    private final ObjectMapper objectMapper;

    @Transactional
    public void recordAuditEvent(MemoryDomainEvent event) {
        try {
            AuditEvent auditEvent = AuditEvent.builder()
                    .memoryId(event.getMemoryId())
                    .userId(event.getUserId())
                    .eventType(event.getEventType())
                    .eventData(serializeEventData(event))
                    .occurredAt(event.getOccurredAt())
                    .build();

            auditRepository.save(auditEvent);
            log.debug("Audit event recorded: id={}, type={}, memoryId={}",
                    auditEvent.getId(), event.getEventType(), event.getMemoryId());
        } catch (Exception e) {
            log.error("Failed to record audit event: type={}, memoryId={}",
                    event.getEventType(), event.getMemoryId(), e);
        }
    }

    private String serializeEventData(MemoryDomainEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize audit event data: {}", e.getMessage());
            return "{}";
        }
    }
}
