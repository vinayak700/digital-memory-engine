package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.cognition.DecisionSimulatorService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
public class DecisionHandler implements AssistantActionHandler {

    private final DecisionSimulatorService decisionSimulatorService;

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.DECIDE;
    }

    @Override
    public AssistantModels.AssistantResponse execute(
            String requestId,
            AssistantModels.CommandContext context,
            AssistantModels.VoiceCommandPlan plan,
            long startedNanos) {

        String q = (plan.query() != null && !plan.query().isBlank())
                ? plan.query().trim()
                : (plan.transcript() == null ? "" : plan.transcript().trim());

        DecisionSimulatorService.DecisionSimulation sim = decisionSimulatorService.simulate(
                context.userId(),
                new DecisionSimulatorService.DecisionRequest(q, null, null));

        Map<String, Object> decisionMap = new LinkedHashMap<>();
        decisionMap.put("decision", sim.decision());
        decisionMap.put("verdict", sim.verdict());
        decisionMap.put("evidenceLabel", sim.evidenceLabel());
        decisionMap.put("evidenceCount", sim.evidenceCount());
        decisionMap.put("warnings", sim.preFlightWarnings() != null ? sim.preFlightWarnings().size() : 0);
        decisionMap.put("branches", sim.branches() != null ? sim.branches() : List.of());

        String verdict = sim.verdict() != null && !sim.verdict().isBlank()
                ? sim.verdict()
                : "Analyzed your decision against " + sim.evidenceCount() + " saved memories.";

        return new AssistantModels.AssistantResponse(
                requestId,
                intent().name(),
                plan.confidence(),
                "executed",
                plan.transcript(),
                verdict,
                verdict,
                "/decide",
                q,
                null,
                List.of(),
                List.of(),
                decisionMap,
                List.of(),
                null,
                Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L));
    }
}
