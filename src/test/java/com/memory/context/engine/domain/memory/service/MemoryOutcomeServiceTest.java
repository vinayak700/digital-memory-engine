package com.memory.context.engine.domain.memory.service;

import com.memory.context.engine.domain.common.exception.AccessDeniedException;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.entity.MemoryOutcome;
import com.memory.context.engine.domain.memory.repository.MemoryOutcomeRepository;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MemoryOutcomeServiceTest {

    @Mock
    private MemoryOutcomeRepository outcomeRepository;
    @Mock
    private MemoryRepository memoryRepository;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private com.memory.context.engine.infrastructure.cache.UserCacheEvictor userCacheEvictor;
    @Mock
    private com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;

    @InjectMocks
    private MemoryOutcomeService outcomeService;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void persistsFeedbackForOwner() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", null, List.of()));
        Memory memory = Memory.builder().id(10L).userId("alice").title("Decision").content("Use HNSW").build();
        when(memoryRepository.findById(10L)).thenReturn(Optional.of(memory));
        when(fieldCrypto.encrypt(eq("alice"), anyString(), eq("Worked great")))
                .thenReturn("enc:v1:1:salt:iv:ct");

        outcomeService.recordFeedback(10L, 5, "Worked great");

        ArgumentCaptor<MemoryOutcome> captor = ArgumentCaptor.forClass(MemoryOutcome.class);
        verify(outcomeRepository).save(captor.capture());
        verify(userCacheEvictor).evictDiscoveryForUser("alice");
        assertEquals(5, captor.getValue().getSatisfactionScore());
        assertEquals("enc:v1:1:salt:iv:ct", captor.getValue().getOutcomeSummary());
        assertEquals(10L, captor.getValue().getMemory().getId());
    }

    @Test
    void rejectsFeedbackFromOtherUser() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("bob", null, List.of()));
        Memory memory = Memory.builder().id(10L).userId("alice").title("Decision").content("Use HNSW").build();
        when(memoryRepository.findById(10L)).thenReturn(Optional.of(memory));

        assertThrows(AccessDeniedException.class, () -> outcomeService.recordFeedback(10L, 4, "Nope"));
        verify(outcomeRepository, never()).save(any());
    }
}
