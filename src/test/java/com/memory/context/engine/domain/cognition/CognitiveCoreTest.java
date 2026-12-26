package com.memory.context.engine.domain.cognition;

import com.memory.context.engine.domain.relationship.entity.RelationshipType;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;

class CognitiveCoreTest {

    @Test
    void actRBaseActivationDecaysWithTimeAndRisesWithRecalls() {
        double freshLow = CognitiveDynamicsService.computeActRBaseActivation(0, 0.5);
        double oldLow = CognitiveDynamicsService.computeActRBaseActivation(0, 60.0);
        double oldReinforced = CognitiveDynamicsService.computeActRBaseActivation(10, 60.0);

        assertThat(freshLow).isGreaterThan(oldLow);
        assertThat(oldReinforced).isGreaterThan(oldLow);
    }

    @Test
    void fsrsRetrievabilityAndSpacingEffectFollowCalibration() {
        // Exact FSRS calibration: at t = S, retrievability R = 0.90
        double rAtS = CognitiveDynamicsService.computeFsrsRetrievability(10.0, 10.0);
        assertThat(rAtS).isCloseTo(0.90, within(0.001));

        // Spacing effect: recalling after 14 days boosts stability more than immediate recall
        double immediateBoost = CognitiveDynamicsService.updateStabilityOnRecall(7.0, 0.5, 0.1);
        double spacedBoost = CognitiveDynamicsService.updateStabilityOnRecall(7.0, 0.5, 14.0);
        assertThat(spacedBoost).isGreaterThan(immediateBoost);
    }

    @Test
    void predictiveCodingSurpriseAndHebbianPlasticityAreBounded() {
        assertThat(CognitiveDynamicsService.computeSurpriseScore(0.95)).isCloseTo(0.05, within(0.001));
        assertThat(CognitiveDynamicsService.computeSurpriseScore(0.10)).isCloseTo(0.90, within(0.001));

        double start = 0.65;
        double s = start;
        for (int i = 1; i <= 30; i++) {
            s = CognitiveDynamicsService.computeHebbianStrength(s, i);
        }
        assertThat(s).isGreaterThan(start + 0.08).isLessThanOrEqualTo(0.98);
    }

    @Test
    void spreadingActivationPrioritizesMultiHopCausalAndContradictionPaths() {
        SpreadingActivationEngine engine = new SpreadingActivationEngine(mock(JdbcTemplate.class));
        // Graph: seed=1 -> 2 (RELATED_TO), 1 -> 3 (CONTRADICTS), 3 -> 4 (CAUSED_BY, 2-hop!)
        List<SpreadingActivationEngine.GraphEdge> edges = List.of(
                new SpreadingActivationEngine.GraphEdge(10, 1, 2, RelationshipType.RELATED_TO, 0.70, "weak link", 0),
                new SpreadingActivationEngine.GraphEdge(11, 1, 3, RelationshipType.CONTRADICTS, 0.75, "conflicts", 3),
                new SpreadingActivationEngine.GraphEdge(12, 3, 4, RelationshipType.CAUSED_BY, 0.85, "root cause", 2));

        var result = engine.computePpr(edges, Map.of(1L, 1.0), CognitiveRecallRouter.RecallIntent.CONTRADICTION, 5);
        assertThat(result.activatedNodes()).isNotEmpty();
        // Node 3 (CONTRADICTS + Hebbian reinforced) must outrank node 2 (weak RELATED_TO)
        assertThat(result.activatedNodes().get(0).memoryId()).isEqualTo(3L);
        // 2-hop node 4 must be activated automatically via Personalized PageRank!
        assertThat(result.activatedNodes().stream().map(SpreadingActivationEngine.ActivatedNode::memoryId))
                .contains(4L);
        assertThat(result.activeEdgeIds()).contains(10L, 11L, 12L);
    }

    @Test
    void cognitiveRecallRouterClassifiesAllFiveBrainCircuits() {
        CognitiveRecallRouter router = new CognitiveRecallRouter();

        assertThat(router.route("what is in my memories")).isEqualTo(CognitiveRecallRouter.RecallIntent.PANORAMA);
        assertThat(router.route("hi")).isEqualTo(CognitiveRecallRouter.RecallIntent.PANORAMA);
        assertThat(router.route("why did checkout latency spike?")).isEqualTo(CognitiveRecallRouter.RecallIntent.CAUSAL_TRACE);
        assertThat(router.route("what mistakes or blind spots am I repeating?")).isEqualTo(CognitiveRecallRouter.RecallIntent.CONTRADICTION);
        assertThat(router.route("should I double the DB pool before testing?")).isEqualTo(CognitiveRecallRouter.RecallIntent.DECISION_SIM);
        assertThat(router.route("show me the exact benchmark numbers and pool size")).isEqualTo(CognitiveRecallRouter.RecallIntent.EXACT_RECALL);
        assertThat(router.route("how has my thinking changed from my earliest notes to my latest ones?")).isEqualTo(CognitiveRecallRouter.RecallIntent.TEMPORAL_EVOLUTION);
        assertThat(router.route("am I making the same mistake in two different areas?")).isEqualTo(CognitiveRecallRouter.RecallIntent.CONTRADICTION);
    }

    @Test
    void answerSanitizerStripsLeakedLabelsAndAbsenceGateCatchesMisses() {
        String leaked = com.memory.context.engine.domain.intelligence.GeminiService.sanitizeAnswer(
                "VERBATIM RECALL — Flash sale outage metrics:\n- **p99:** 4.8s");
        assertThat(leaked).doesNotContain("VERBATIM RECALL");
        assertThat(leaked).contains("4.8s");

        String clean = com.memory.context.engine.domain.intelligence.GeminiService.sanitizeAnswer(
                "Your perspective shifted away from vertical scaling.");
        assertThat(clean).isEqualTo("Your perspective shifted away from vertical scaling.");

        assertThat(com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine.isAbsenceAnswer(
                "Nothing really comes to mind for that in your notes yet.")).isTrue();
        assertThat(com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine.isAbsenceAnswer(
                "Tokyo relocation is not in your notes.")).isTrue();
        assertThat(com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine.isAbsenceAnswer(
                "Your flash sale p99 jumped to 4.8s due to pool starvation.")).isFalse();
    }

    @Test
    void semanticCircuitPickerRoutesByVectorCosineSimilarity() {
        var prototypes = Map.of(
                CognitiveRecallRouter.RecallIntent.CONTRADICTION, new float[]{1f, 0f, 0f},
                CognitiveRecallRouter.RecallIntent.TEMPORAL_EVOLUTION, new float[]{0f, 1f, 0f},
                CognitiveRecallRouter.RecallIntent.EXACT_RECALL, new float[]{0f, 0f, 1f});

        assertThat(CognitiveRecallRouter.pickSemanticCircuit(new float[]{0.92f, 0.2f, 0f}, prototypes, 0.56))
                .isEqualTo(CognitiveRecallRouter.RecallIntent.CONTRADICTION);
        assertThat(CognitiveRecallRouter.pickSemanticCircuit(new float[]{0.1f, 0.95f, 0f}, prototypes, 0.56))
                .isEqualTo(CognitiveRecallRouter.RecallIntent.TEMPORAL_EVOLUTION);
        assertThat(CognitiveRecallRouter.pickSemanticCircuit(new float[]{0.1f, 0.1f, 0.1f}, prototypes, 0.85))
                .isNull();
    }

    @Test
    void amygdalaSalienceClassifierWeightsHighStakesMemories() {
        var regret = SalienceClassifier.classify("Mistake on deploy", "Lesson learned, should have tested pool size", 7);
        var breakthrough = SalienceClassifier.classify("Breakthrough on HNSW", "Slashed warm read latency to 95ms", 8);
        var friction = SalienceClassifier.classify("Checkout outage", "500 spike and HikariCP starvation incident", 7);
        var decision = SalienceClassifier.classify("Storage migration", "Decided to move media to Cloudflare R2", 6);
        var routine = SalienceClassifier.classify("Team standup", "Normal Tuesday update with no blockers", 3);

        assertThat(regret.type()).isEqualTo(SalienceClassifier.SalienceType.REGRET);
        assertThat(breakthrough.type()).isEqualTo(SalienceClassifier.SalienceType.BREAKTHROUGH);
        assertThat(friction.type()).isEqualTo(SalienceClassifier.SalienceType.FRICTION);
        assertThat(decision.type()).isEqualTo(SalienceClassifier.SalienceType.DECISION);
        assertThat(routine.type()).isEqualTo(SalienceClassifier.SalienceType.ROUTINE);

        assertThat(regret.weight()).isGreaterThan(decision.weight());
        assertThat(decision.weight()).isGreaterThan(routine.weight());
    }

    @Test
    void officialFsrsUpdatesDifficultyAndStabilityByOutcome() {
        var easy = CognitiveDynamicsService.reviewWithFsrs(10.0, 0.5, 10.0, 5.0);
        var hard = CognitiveDynamicsService.reviewWithFsrs(10.0, 0.5, 10.0, 1.5);

        assertThat(easy.stabilityDays()).isGreaterThan(hard.stabilityDays());
        assertThat(easy.difficulty()).isLessThan(hard.difficulty());
        assertThat(easy.retrievabilityBefore()).isCloseTo(0.90, within(0.02));
    }
}
