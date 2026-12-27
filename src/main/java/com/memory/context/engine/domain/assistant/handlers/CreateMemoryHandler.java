package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.media.service.MediaService;
import com.memory.context.engine.domain.memory.api.dto.CreateMemoryRequest;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.memory.service.MemoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class CreateMemoryHandler implements AssistantActionHandler {

    private final MemoryService memoryService;
    private final MediaService mediaService;

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.CREATE_MEMORY;
    }

    @Override
    public AssistantModels.AssistantResponse execute(
            String requestId,
            AssistantModels.CommandContext context,
            AssistantModels.VoiceCommandPlan plan,
            long startedNanos) {

        String content = (plan.content() != null && !plan.content().isBlank())
                ? plan.content().trim()
                : (plan.transcript() == null ? "" : plan.transcript().trim());
        String title = deriveTitle(plan.title(), content);
        int importance = plan.importanceScore() != null
                ? Math.max(1, Math.min(10, plan.importanceScore()))
                : 5;
        List<String> tags = plan.tags() != null ? plan.tags() : List.of();

        Map<String, Object> ctxMeta = new LinkedHashMap<>();
        ctxMeta.put("source", "voice");
        if (context.screenshot() != null && context.screenshot().present()) {
            ctxMeta.put("hasScreenCapture", true);
        }

        MemoryResponse saved = memoryService.createMemory(CreateMemoryRequest.builder()
                .title(title)
                .content(content)
                .importanceScore(importance)
                .tags(tags)
                .context(ctxMeta)
                .build());

        // Attach screenshot (always persisted for screen-pin memories) and audio ONLY when keepAudio=true
        if (context.screenshot() != null && context.screenshot().present()) {
            try {
                mediaService.uploadRawBytes(
                        saved.getId(),
                        context.screenshot().bytes(),
                        context.screenshot().fileName() != null ? context.screenshot().fileName() : "screen-capture.jpg",
                        context.screenshot().mimeType() != null ? context.screenshot().mimeType() : "image/jpeg");
            } catch (Exception ex) {
                log.warn("Optional screen attachment failed for memoryId={}: {}", saved.getId(), ex.getMessage());
            }
        }
        if (context.keepAudio() && context.audio() != null && context.audio().present()) {
            try {
                mediaService.uploadRawBytes(
                        saved.getId(),
                        context.audio().bytes(),
                        context.audio().fileName() != null ? context.audio().fileName() : "voice-note.webm",
                        context.audio().mimeType() != null ? context.audio().mimeType() : "audio/webm");
            } catch (Exception ex) {
                log.warn("Optional audio attachment failed for memoryId={}: {}", saved.getId(), ex.getMessage());
            }
        }

        String spoken = (plan.spokenReply() != null && !plan.spokenReply().isBlank())
                ? plan.spokenReply()
                : (tags.isEmpty() ? "Saved to your memory." : "Saved under " + tags.get(0) + ".");

        return new AssistantModels.AssistantResponse(
                requestId,
                intent().name(),
                plan.confidence(),
                "executed",
                plan.transcript(),
                spoken,
                title,
                "/memories/" + saved.getId(),
                null,
                saved.getId(),
                tags,
                List.of(),
                null,
                List.of(),
                new AssistantModels.UndoPayload("DELETE_MEMORY", saved.getId(), 8),
                elapsedMs(startedNanos));
    }

    private String deriveTitle(String proposed, String content) {
        if (proposed != null && !proposed.isBlank()) {
            String t = proposed.trim();
            return t.length() <= 100 ? t : t.substring(0, 100).trim();
        }
        String firstLine = content.split("\\R", 2)[0].trim();
        if (firstLine.length() <= 64) return firstLine.isEmpty() ? "Voice note" : firstLine;
        return firstLine.substring(0, 61).trim() + "...";
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
