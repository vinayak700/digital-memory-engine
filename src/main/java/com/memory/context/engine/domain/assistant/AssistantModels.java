package com.memory.context.engine.domain.assistant;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Immutable DTOs and records shared across VoiceIntentRouter, action handlers,
 * Gemini Live tool execution, and AssistantController.
 */
public final class AssistantModels {

    private AssistantModels() {}

    public record MediaAttachmentInput(
            byte[] bytes,
            String mimeType,
            String fileName
    ) {
        public boolean present() {
            return bytes != null && bytes.length > 0;
        }
    }

    public record CommandContext(
            String userId,
            String timezone,
            boolean autoExecute,
            boolean keepAudio,
            MediaAttachmentInput audio,
            MediaAttachmentInput screenshot
    ) {}

    /**
     * Structured output produced by single-pass Gemini multimodal routing (or rule fallback).
     */
    public record VoiceCommandPlan(
            AssistantIntentType intent,
            double confidence,
            String transcript,
            String title,
            String content,
            List<String> tags,
            Integer importanceScore,
            String timeWindow,      // today | yesterday | week | latest
            Integer limit,
            String query,
            String targetRoute,     // /, /memories, /timeline, /topics, /brain, /decide, /graph, /ask, /settings
            String spokenReply
    ) {}

    public record BriefingItem(
            Long memoryId,
            String title,
            String excerpt,
            int importanceScore,
            List<String> tags,
            String createdAt
    ) {}

    public record SuggestedAction(
            String id,
            String label,
            String intent,
            String query
    ) {}

    public record UndoPayload(
            String actionType, // DELETE_MEMORY | REOPEN_OPEN_LOOP
            Long memoryId,
            int expiresInSeconds
    ) {}

    public record AssistantResponse(
            String requestId,
            String intent,
            double confidence,
            String status,          // executed | stream | navigate | clarify | error
            String transcript,
            String spokenReply,
            String displayText,
            String route,           // optional client navigation or "ask_stream"
            String refinedQuery,    // used when status=stream (ASK_BRAIN SSE handoff)
            Long createdMemoryId,
            List<String> tags,
            List<BriefingItem> items,
            Map<String, Object> decision,
            List<SuggestedAction> suggestions,
            UndoPayload undo,
            long latencyMs
    ) {}

    public record TextCommandRequest(
            String text,
            String timezone,
            Boolean autoExecute
    ) {}

    public record UndoRequest(
            String actionType,
            Long memoryId
    ) {}

    public record LiveTokenRequest(
            String voice,
            String timezone
    ) {}

    public record LiveTokenResponse(
            String mode,            // live | fallback
            String token,
            String wsUrl,
            String model,
            String voice,
            Instant expiresAt,
            String systemInstruction,
            String fallbackReason
    ) {}

    public record ToolExecuteRequest(
            String callId,
            String toolName,
            Map<String, Object> args,
            String timezone
    ) {}

    public record ToolExecuteResponse(
            String callId,
            String toolName,
            boolean ok,
            Map<String, Object> result,
            AssistantResponse uiEvent
    ) {}

    public record LiveSaveSummaryRequest(
            String title,
            String transcript,
            List<String> highlights,
            List<String> tags
    ) {}
}
