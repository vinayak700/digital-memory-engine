package com.memory.context.engine.domain.cognition;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.brain.service.BrainConsolidationService;
import com.memory.context.engine.domain.intelligence.GeminiService;
import com.memory.context.engine.domain.search.strategy.SearchStrategyFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class DecisionSimulatorServiceTest {

    private final DecisionSimulatorService service = new DecisionSimulatorService(
            mock(SearchStrategyFactory.class),
            mock(SpreadingActivationEngine.class),
            mock(BrainXRayService.class),
            mock(BrainConsolidationService.class),
            mock(GeminiService.class),
            mock(JdbcTemplate.class),
            new ObjectMapper());

    private Map<Long, DecisionSimulatorService.EvidenceNote> sampleEvidence() {
        Map<Long, DecisionSimulatorService.EvidenceNote> map = new LinkedHashMap<>();
        map.put(10L, new DecisionSimulatorService.EvidenceNote(10L, "Design spec saved release", "Clarified edge cases early", 8, null, 5.0, List.of("architecture")));
        map.put(20L, new DecisionSimulatorService.EvidenceNote(20L, "Rushed deploy caused outage", "Skipped load test before launch", 9, null, 1.0, List.of("backend")));
        return map;
    }

    @Test
    void stripsHallucinatedReceiptIdsAndOrdersBranches() {
        String raw = """
                ```json
                {
                  "verdict": "Write a 1-page spec first before merging.",
                  "branches": [
                    {
                      "kind": "HIDDEN_TRAP",
                      "title": "Repeat rushed outage",
                      "probabilityPct": 30,
                      "summary": "Skipping load test mirrors your past Friday outage.",
                      "steps": ["Rush merge", "Pool saturates"],
                      "guardrail": "Run k6 smoke test",
                      "receiptIds": [20, 999999]
                    },
                    {
                      "kind": "BEST_PATH",
                      "title": "Clean spec-first ship",
                      "probabilityPct": 50,
                      "summary": "Spec catches edge cases before rollout.",
                      "steps": ["Draft spec", "Verify load"],
                      "guardrail": "Block merge until spec reviewed",
                      "receiptIds": [10, 888888]
                    },
                    {
                      "kind": "LIKELY_DRIFT",
                      "title": "Partial review drift",
                      "probabilityPct": 40,
                      "summary": "Good intent fades near deadline.",
                      "steps": ["Start spec", "Skip load check"],
                      "guardrail": "Midpoint review check",
                      "receiptIds": [10, 20]
                    }
                  ]
                }
                ```
                """;

        var parsed = service.parseAndValidate(raw, sampleEvidence());
        assertThat(parsed).isNotNull();
        assertThat(parsed.branches()).extracting(DecisionSimulatorService.DecisionBranch::kind)
                .containsExactly("BEST_PATH", "LIKELY_DRIFT", "HIDDEN_TRAP");

        // Hallucinated IDs 888888 and 999999 MUST be stripped
        assertThat(parsed.branches().get(0).receipts())
                .extracting(DecisionSimulatorService.DecisionReceipt::id).containsExactly(10L);
        assertThat(parsed.branches().get(2).receipts())
                .extracting(DecisionSimulatorService.DecisionReceipt::id).containsExactly(20L);

        // Probabilities MUST normalize cleanly to 100
        var normalized = service.normalizeProbabilities(parsed.branches());
        assertThat(normalized.stream().mapToInt(DecisionSimulatorService.DecisionBranch::probabilityPct).sum())
                .isEqualTo(100);
    }

    @Test
    void returnsNullOnInvalidOrIncompleteJsonSoFallbackActivates() {
        assertThat(service.parseAndValidate("", sampleEvidence())).isNull();
        assertThat(service.parseAndValidate("not json at all", sampleEvidence())).isNull();
        assertThat(service.parseAndValidate("{\"verdict\":\"x\",\"branches\":[]}", sampleEvidence())).isNull();
    }

    @Test
    void buildsDeterministicFallbackFromRealOutcomesAndXRaySignals() {
        var evidence = sampleEvidence();
        var xray = new BrainXRayService.XRaySnapshot(
                List.of(new BrainXRayService.DominoInsight(10L, "Design spec saved release", "WIN_DRIVER", 60, 2, 0.9, "Drives wins", List.of(10L, 11L), List.of(1L))),
                List.of(),
                List.of(),
                List.of(),
                new BrainXRayService.XRaySummary(2, 1, 1, 0, 0, 0));
        var warnings = List.of(new DecisionSimulatorService.PreFlightWarning(
                "REPEATING_LOOP", "Loop", "Skipping checks repeats outages.", "/graph?xray=loops"));

        var fallback = service.buildDeterministicFallback("Skip load testing to ship today?", evidence, xray, warnings);
        assertThat(fallback.branches()).hasSize(3);
        assertThat(fallback.branches().get(0).receipts()).extracting(DecisionSimulatorService.DecisionReceipt::id).containsExactly(10L);
        assertThat(fallback.branches().get(2).receipts()).extracting(DecisionSimulatorService.DecisionReceipt::id).containsExactly(20L);
        assertThat(fallback.branches().get(2).summary()).contains("Skipping checks repeats outages.");
    }
}
