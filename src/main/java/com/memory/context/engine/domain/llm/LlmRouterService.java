package com.memory.context.engine.domain.llm;

import com.memory.context.engine.infrastructure.resilience.ResilientAiExecutor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.function.Consumer;

/**
 * Pure User-Owned BYOK Universal AI Router (NO built-in server model fallback).
 * - Slot MAIN: Ask AI (sync + SSE streaming), Test a Decision, My Brain Evolution.
 * - Slot FAST: Background auto-linking (falls back to user's own MAIN model if unset).
 * - Per-connection bulkhead circuit breakers isolate failing providers cleanly.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmRouterService {

    public static final String NO_MODEL_MESSAGE =
            "No AI model is connected yet. Connect your own API key (OpenAI, Claude, Gemini, Groq, Grok, OpenRouter) or a local Ollama server in Settings → AI Models.";

    private final UserLlmConnectionService connectionService;
    private final LlmHttpAdapters adapters;
    private final ResilientAiExecutor resilientAiExecutor;

    public enum TaskSlot { MAIN, FAST }

    public record RoutedResult(boolean handled, String text, boolean fellBack, String providerLabel) {}

    public UserLlmConnectionService.ActiveTarget resolveTarget(String userId, TaskSlot slot) {
        if (userId == null || userId.isBlank()) return null;
        UserLlmConnectionService.ActiveRouting routing = connectionService.getActiveRouting(userId);
        if (slot == TaskSlot.FAST) {
            return routing.fast() != null ? routing.fast() : routing.main();
        }
        return routing.main();
    }

    /**
     * Always handles the request strictly using the user's own connected model(s).
     * Never falls back silently to any built-in server key.
     */
    public RoutedResult tryGenerate(
            String userId,
            TaskSlot slot,
            String prompt,
            double temperature,
            int maxTokens,
            boolean jsonMode) {
        UserLlmConnectionService.ActiveTarget target = resolveTarget(userId, slot);
        if (target == null) {
            if (slot == TaskSlot.FAST) {
                return new RoutedResult(true, "", false, "none");
            }
            return new RoutedResult(true, jsonMode ? "" : NO_MODEL_MESSAGE, false, "none");
        }

        String breaker = "byok-" + target.preset().toLowerCase() + "-" + target.connectionId();
        String label = target.preset() + ":" + target.modelId();
        try {
            String reply = resilientAiExecutor.execute(
                    breaker,
                    slot == TaskSlot.FAST ? 1 : 2,
                    300L,
                    () -> {
                        String out = adapters.generateText(target.toHttpTarget(), prompt, temperature, maxTokens, jsonMode);
                        if (out == null || out.isBlank()) {
                            throw new IllegalStateException("Empty response from " + label);
                        }
                        return out;
                    },
                    () -> null);

            if (reply != null && !reply.isBlank()) {
                return new RoutedResult(true, reply, false, label);
            }
        } catch (Exception ex) {
            log.warn("BYOK call failed user={} slot={} target={}: {}", userId, slot, label, ex.getMessage());
        }

        // Optional fallback ONLY to another user-owned saved connection (never a hidden built-in key)
        if (target.fallbackToPlatform()) {
            UserLlmConnectionService.ActiveTarget secondary = findSecondaryUserTarget(userId, target.connectionId());
            if (secondary != null) {
                String secLabel = secondary.preset() + ":" + secondary.modelId();
                try {
                    String secReply = adapters.generateText(secondary.toHttpTarget(), prompt, temperature, maxTokens, jsonMode);
                    if (secReply != null && !secReply.isBlank()) {
                        log.info("BYOK failover succeeded using user's secondary connection {} -> {}", label, secLabel);
                        return new RoutedResult(true, secReply, true, secLabel);
                    }
                } catch (Exception secEx) {
                    log.warn("Secondary BYOK failover {} also failed: {}", secLabel, secEx.getMessage());
                }
            }
        }

        if (jsonMode || slot == TaskSlot.FAST) {
            return new RoutedResult(true, "", false, label);
        }
        return new RoutedResult(true,
                "Your connected model (" + target.label() + ") couldn't respond right now. Verify your API key or server status in Settings → AI Models.",
                false, label);
    }

    /**
     * Streams strictly from the user's own connected model(s) — zero built-in fallback.
     */
    public boolean tryStream(
            String userId,
            String prompt,
            double temperature,
            int maxTokens,
            Consumer<String> onDelta) {
        UserLlmConnectionService.ActiveTarget target = resolveTarget(userId, TaskSlot.MAIN);
        if (target == null) {
            onDelta.accept(NO_MODEL_MESSAGE);
            return true;
        }

        final StringBuilder emitted = new StringBuilder();
        try {
            adapters.streamText(target.toHttpTarget(), prompt, temperature, maxTokens, delta -> {
                emitted.append(delta);
                onDelta.accept(delta);
            });
            if (emitted.length() > 0) {
                return true;
            }
        } catch (Exception ex) {
            log.warn("BYOK streaming failed user={} target={}:{}: {}",
                    userId, target.preset(), target.modelId(), ex.getMessage());
            if (emitted.length() > 0) {
                return true;
            }
        }

        if (target.fallbackToPlatform()) {
            UserLlmConnectionService.ActiveTarget secondary = findSecondaryUserTarget(userId, target.connectionId());
            if (secondary != null) {
                try {
                    adapters.streamText(secondary.toHttpTarget(), prompt, temperature, maxTokens, delta -> {
                        emitted.append(delta);
                        onDelta.accept(delta);
                    });
                    if (emitted.length() > 0) {
                        return true;
                    }
                } catch (Exception secEx) {
                    log.warn("Secondary BYOK stream failed: {}", secEx.getMessage());
                }
            }
        }

        onDelta.accept("Your connected model (" + target.label() + ") couldn't respond right now. Verify your API key or server status in Settings → AI Models.");
        return true;
    }

    private UserLlmConnectionService.ActiveTarget findSecondaryUserTarget(String userId, long excludeConnectionId) {
        UserLlmConnectionService.ActiveRouting routing = connectionService.getActiveRouting(userId);
        if (routing.fast() != null && routing.fast().connectionId() != excludeConnectionId) {
            return routing.fast();
        }
        return connectionService.findAnyHealthyAlternateTarget(userId, excludeConnectionId);
    }
}
