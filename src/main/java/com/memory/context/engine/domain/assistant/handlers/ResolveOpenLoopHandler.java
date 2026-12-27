package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.cognition.BrainXRayService;
import com.memory.context.engine.domain.memory.service.MemoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class ResolveOpenLoopHandler implements AssistantActionHandler {

    private final BrainXRayService brainXRayService;
    private final MemoryService memoryService;

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.RESOLVE_OPEN_LOOP;
    }

    @Override
    public AssistantModels.AssistantResponse execute(
            String requestId,
            AssistantModels.CommandContext context,
            AssistantModels.VoiceCommandPlan plan,
            long startedNanos) {

        String query = (plan.query() != null && !plan.query().isBlank())
                ? plan.query().trim()
                : (plan.transcript() == null ? "" : plan.transcript().trim());

        BrainXRayService.XRaySnapshot xray = brainXRayService.analyzeForUser(context.userId());
        List<BrainXRayService.OpenLoopInsight> openLoops = xray != null && xray.openLoops() != null
                ? xray.openLoops()
                : List.of();

        if (openLoops.isEmpty()) {
            String msg = "You don't have any active open loops right now.";
            return new AssistantModels.AssistantResponse(
                    requestId, intent().name(), plan.confidence(), "executed",
                    plan.transcript(), msg, msg, "/brain", null, null,
                    List.of(), List.of(), null, List.of(), null, elapsedMs(startedNanos));
        }

        record ScoredLoop(BrainXRayService.OpenLoopInsight loop, double score) {}
        Set<String> qTokens = tokenize(query);
        List<ScoredLoop> ranked = openLoops.stream()
                .map(loop -> new ScoredLoop(loop, similarity(qTokens, tokenize(loop.title()))))
                .sorted(Comparator.comparingDouble(ScoredLoop::score).reversed())
                .toList();

        ScoredLoop best = ranked.get(0);
        boolean confident = best.score() >= 0.45 && (ranked.size() == 1 || best.score() - ranked.get(1).score() >= 0.12);

        if (confident && context.autoExecute()) {
            memoryService.resolveOpenLoop(best.loop().memoryId(), null);
            String msg = "Marked \"" + best.loop().title() + "\" as resolved.";
            return new AssistantModels.AssistantResponse(
                    requestId, intent().name(), plan.confidence(), "executed",
                    plan.transcript(), msg, msg, "/memories/" + best.loop().memoryId(),
                    null, best.loop().memoryId(), List.of("resolved"), List.of(), null, List.of(),
                    new AssistantModels.UndoPayload("REOPEN_OPEN_LOOP", best.loop().memoryId(), 8),
                    elapsedMs(startedNanos));
        }

        List<AssistantModels.SuggestedAction> choices = new ArrayList<>();
        for (int i = 0; i < Math.min(3, ranked.size()); i++) {
            BrainXRayService.OpenLoopInsight loop = ranked.get(i).loop();
            choices.add(new AssistantModels.SuggestedAction(
                    "resolve-" + loop.memoryId(),
                    "Resolve: " + loop.title(),
                    "RESOLVE_OPEN_LOOP",
                    loop.title()));
        }

        String prompt = "Which open loop did you finish?";
        return new AssistantModels.AssistantResponse(
                requestId, intent().name(), Math.min(plan.confidence(), 0.65), "clarify",
                plan.transcript(), prompt, prompt, null, null, null,
                List.of(), List.of(), null, choices, null, elapsedMs(startedNanos));
    }

    private Set<String> tokenize(String s) {
        Set<String> out = new HashSet<>();
        if (s == null) return out;
        String clean = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ");
        for (String tok : clean.split("\\s+")) {
            if (tok.length() >= 3 && !Set.of("mark", "done", "the", "with", "that", "this", "resolve", "close", "finish", "finished", "completed", "task", "loop").contains(tok)) {
                out.add(tok);
            }
        }
        return out;
    }

    private double similarity(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        int overlap = 0;
        for (String tok : a) {
            if (b.contains(tok)) overlap++;
        }
        return (double) overlap / Math.min(a.size(), b.size());
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
