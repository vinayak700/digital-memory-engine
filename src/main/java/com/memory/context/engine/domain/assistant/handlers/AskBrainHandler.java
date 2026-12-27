package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Returns immediately with status="stream" so the UI opens the existing low-latency
 * POST /api/v1/ask/stream SSE connection directly (zero double-buffering).
 */
@Component
public class AskBrainHandler implements AssistantActionHandler {

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.ASK_BRAIN;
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

        return new AssistantModels.AssistantResponse(
                requestId,
                intent().name(),
                plan.confidence(),
                "stream",
                plan.transcript(),
                "",
                q,
                "ask_stream",
                q,
                null,
                List.of(),
                List.of(),
                null,
                List.of(),
                null,
                Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L));
    }
}
