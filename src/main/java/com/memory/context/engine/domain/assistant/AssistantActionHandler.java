package com.memory.context.engine.domain.assistant;

/**
 * Strategy interface for isolated, pluggable Assistant action handlers.
 * Each handler delegates strictly to existing Phase 1 encrypted domain services.
 */
public interface AssistantActionHandler {

    AssistantIntentType intent();

    AssistantModels.AssistantResponse execute(
            String requestId,
            AssistantModels.CommandContext context,
            AssistantModels.VoiceCommandPlan plan,
            long startedNanos
    );
}
