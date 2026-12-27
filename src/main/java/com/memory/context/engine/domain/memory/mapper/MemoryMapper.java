package com.memory.context.engine.domain.memory.mapper;

import com.memory.context.engine.domain.brain.crypto.FieldEncryptionService;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.topic.entity.Topic;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.ZoneOffset;
import java.util.List;

/**
 * Maps between Memory entity and DTOs, decrypting per-user encrypted fields transparently.
 */
@Component
@RequiredArgsConstructor
public class MemoryMapper {

    private final FieldEncryptionService fieldCrypto;

    public MemoryResponse toResponse(Memory memory) {
        String userId = memory.getUserId();
        List<String> tags = memory.getTopics() == null
                ? List.of()
                : memory.getTopics().stream()
                        .map(Topic::getName)
                        .sorted()
                        .toList();

        return MemoryResponse.builder()
                .id(memory.getId())
                .title(fieldCrypto.decrypt(userId, FieldEncryptionService.SCOPE_MEM_TITLE, memory.getTitle()))
                .content(fieldCrypto.decrypt(userId, FieldEncryptionService.SCOPE_MEM_CONTENT, memory.getContent()))
                .context(fieldCrypto.decryptJsonMap(userId, FieldEncryptionService.SCOPE_MEM_CONTEXT, memory.getContext()))
                .importanceScore(memory.getImportanceScore())
                .archived(memory.isArchived())
                .createdAt(memory.getCreatedAt() != null
                        ? memory.getCreatedAt().atOffset(ZoneOffset.UTC)
                        : null)
                .updatedAt(memory.getUpdatedAt() != null
                        ? memory.getUpdatedAt().atOffset(ZoneOffset.UTC)
                        : null)
                .tags(tags)
                .segmentId(memory.getSegmentId())
                .validFrom(memory.getValidFrom() != null
                        ? memory.getValidFrom().atOffset(ZoneOffset.UTC)
                        : null)
                .validUntil(memory.getValidUntil() != null
                        ? memory.getValidUntil().atOffset(ZoneOffset.UTC)
                        : null)
                .build();
    }
}
