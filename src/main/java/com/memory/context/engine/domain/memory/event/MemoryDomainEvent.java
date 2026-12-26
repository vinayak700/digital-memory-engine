package com.memory.context.engine.domain.memory.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import lombok.Getter;

import java.time.Instant;

/**
 * Base class for all memory domain events.
 * Includes polymorphic Jackson metadata for safe serialization in outbox and Kafka.
 */
@Getter
@lombok.NoArgsConstructor
@lombok.AllArgsConstructor
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "eventType", visible = true)
@JsonSubTypes({
        @JsonSubTypes.Type(value = MemoryCreatedEvent.class, name = "MEMORY_CREATED"),
        @JsonSubTypes.Type(value = MemoryUpdatedEvent.class, name = "MEMORY_UPDATED"),
        @JsonSubTypes.Type(value = MemoryArchivedEvent.class, name = "MEMORY_ARCHIVED")
})
public abstract class MemoryDomainEvent {

    private Long memoryId;
    private String userId;
    private Instant occurredAt;
    private String eventType;

    protected MemoryDomainEvent(Long memoryId, String userId, String eventType) {
        this.memoryId = memoryId;
        this.userId = userId;
        this.occurredAt = Instant.now();
        this.eventType = eventType;
    }
}
