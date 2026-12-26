package com.memory.context.engine.domain.brain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import com.memory.context.engine.domain.brain.model.BrainModelPayload;
import com.memory.context.engine.domain.brain.repository.BrainConsolidationStateRepository;
import com.memory.context.engine.domain.brain.repository.MemorySegmentRepository;
import com.memory.context.engine.domain.brain.repository.PersonalBrainModelRepository;
import com.memory.context.engine.domain.intelligence.GeminiService;
import com.memory.context.engine.domain.memory.repository.MemoryOutcomeRepository;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.relationship.repository.MemoryRelationshipRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class BrainConsolidationServiceTest {

    private BrainConsolidationService service;

    @BeforeEach
    void setUp() {
        service = new BrainConsolidationService(
                mock(PersonalBrainModelRepository.class),
                mock(BrainConsolidationStateRepository.class),
                mock(MemorySegmentRepository.class),
                mock(MemoryRepository.class),
                mock(MemoryOutcomeRepository.class),
                mock(MemoryRelationshipRepository.class),
                mock(EnvelopeCryptoService.class),
                mock(GeminiService.class),
                new ObjectMapper(),
                mock(org.springframework.jdbc.core.JdbcTemplate.class),
                mock(PlatformTransactionManager.class));
    }

    @Test
    void applyConsolidationPlanHandlesAddUpdateSupersedeAndFiltersHallucinatedReceipts() {
        BrainModelPayload model = BrainModelPayload.empty();

        // v1 ADD with one valid receipt (10) and one hallucinated receipt (999)
        var plan1 = new GeminiService.BrainConsolidationPlan(
                List.of(
                        new GeminiService.AtomicBrainOp(
                                "ADD", "PRINCIPLE", null,
                                "Always benchmark before scaling pools.",
                                "POSITIVE", 0.80, List.of(10L, 999L), "Initial evidence"),
                        new GeminiService.AtomicBrainOp(
                                "ADD", "BLIND_SPOT", null,
                                "Skipping specs under deadline pressure.",
                                "FRICTION", 0.72, List.of(11L), "Recurring friction")),
                BrainModelPayload.StyleSignature.builder()
                        .tone("Direct & engineering-first")
                        .decisionStyle("Data-backed")
                        .reasoningDepth("Deep")
                        .summary("Thinks in trade-offs, benchmarks, and causal chains.")
                        .vocabularyMarkers(List.of("p99", "benchmark"))
                        .build(),
                "Initial brain model v1.",
                true);

        int applied1 = service.applyConsolidationPlan(model, plan1, Set.of(10L, 11L), "2026-01-01T00:00:00Z");
        assertThat(applied1).isEqualTo(2);
        assertThat(model.getPrinciples()).hasSize(1);
        assertThat(model.getPrinciples().get(0).getReceiptIds()).containsExactly(10L); // 999 filtered out!

        String oldPrincipleId = model.getPrinciples().get(0).getId();

        // v2 UPDATE + SUPERSEDE
        var plan2 = new GeminiService.BrainConsolidationPlan(
                List.of(
                        new GeminiService.AtomicBrainOp(
                                "SUPERSEDE", "PRINCIPLE", oldPrincipleId,
                                "Measure p99 AND contention before touching pool size.",
                                "POSITIVE", 0.93, List.of(25L), "Refined after incident")),
                null,
                "Refined scaling principle after p99 incident.",
                true);

        int applied2 = service.applyConsolidationPlan(model, plan2, Set.of(25L), "2026-01-02T00:00:00Z");
        assertThat(applied2).isEqualTo(1);
        assertThat(model.getPrinciples()).hasSize(2);

        BrainModelPayload.CognitiveItem active = model.getPrinciples().stream()
                .filter(i -> "ACTIVE".equals(i.getStatus())).findFirst().orElseThrow();
        BrainModelPayload.CognitiveItem old = model.getPrinciples().stream()
                .filter(i -> "SUPERSEDED".equals(i.getStatus())).findFirst().orElseThrow();

        assertThat(old.getId()).isEqualTo(oldPrincipleId);
        assertThat(old.getInvalidAt()).isEqualTo("2026-01-02T00:00:00Z");
        assertThat(old.getSupersededById()).isEqualTo(active.getId());

        // Prompt block in Mirror Critic mode must include ONLY active items, never superseded ones
        String prompt = model.toCompactPromptBlock("MIRROR_CRITIC");
        assertThat(prompt).contains("Devil's Advocate");
        assertThat(prompt).contains("Measure p99 AND contention");
        assertThat(prompt).contains("Skipping specs under deadline pressure.");
        assertThat(prompt).doesNotContain("Always benchmark before scaling pools.");
    }
}
