package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.assistant.VoiceIntentRouter;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.memory.service.MemoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

@Component
@RequiredArgsConstructor
public class BriefingRecentHandler implements AssistantActionHandler {

    private final MemoryService memoryService;
    private final VoiceIntentRouter router;

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.BRIEFING_RECENT;
    }

    @Override
    public AssistantModels.AssistantResponse execute(
            String requestId,
            AssistantModels.CommandContext context,
            AssistantModels.VoiceCommandPlan plan,
            long startedNanos) {

        String window = (plan.timeWindow() == null || plan.timeWindow().isBlank()) ? "latest" : plan.timeWindow();
        int limit = plan.limit() != null ? Math.max(1, Math.min(12, plan.limit())) : 6;
        ZoneId zone = parseZone(context.timezone());
        LocalDate today = LocalDate.now(zone);

        List<MemoryResponse> recent = memoryService.getActiveMemories(
                PageRequest.of(0, 30, Sort.by(Sort.Direction.DESC, "createdAt")));

        List<AssistantModels.BriefingItem> items = new ArrayList<>();
        for (MemoryResponse m : recent) {
            if (items.size() >= limit) break;
            if (!matchesWindow(m.getCreatedAt(), window, today, zone)) continue;
            items.add(new AssistantModels.BriefingItem(
                    m.getId(),
                    m.getTitle(),
                    truncate(m.getContent(), 180),
                    m.getImportanceScore(),
                    m.getTags() != null ? m.getTags() : List.of(),
                    m.getCreatedAt() != null ? m.getCreatedAt().toString() : null));
        }

        // If user asked "today" or "yesterday" and nothing matched, gracefully mention latest notes too
        String effectiveWindow = window;
        if (items.isEmpty() && !"latest".equals(window) && !recent.isEmpty()) {
            effectiveWindow = "latest";
            for (MemoryResponse m : recent) {
                if (items.size() >= Math.min(limit, 5)) break;
                items.add(new AssistantModels.BriefingItem(
                        m.getId(),
                        m.getTitle(),
                        truncate(m.getContent(), 180),
                        m.getImportanceScore(),
                        m.getTags() != null ? m.getTags() : List.of(),
                        m.getCreatedAt() != null ? m.getCreatedAt().toString() : null));
            }
        }

        String summary = router.synthesizeBriefing(items, effectiveWindow);
        if (!effectiveWindow.equals(window) && !items.isEmpty()) {
            summary = "Nothing new for " + window + ", so here are your latest saved memories. " + summary;
        }

        return new AssistantModels.AssistantResponse(
                requestId,
                intent().name(),
                plan.confidence(),
                "executed",
                plan.transcript(),
                summary,
                summary,
                "/timeline",
                null,
                null,
                List.of(),
                items,
                null,
                List.of(),
                null,
                elapsedMs(startedNanos));
    }

    private boolean matchesWindow(OffsetDateTime createdAt, String window, LocalDate today, ZoneId zone) {
        if ("latest".equals(window) || createdAt == null) return true;
        LocalDate d = createdAt.atZoneSameInstant(zone).toLocalDate();
        return switch (window) {
            case "today" -> d.equals(today);
            case "yesterday" -> d.equals(today.minusDays(1));
            case "week" -> !d.isBefore(today.minusDays(7));
            default -> true;
        };
    }

    private ZoneId parseZone(String tz) {
        if (tz == null || tz.isBlank()) return ZoneId.of("UTC");
        try {
            return ZoneId.of(tz.trim());
        } catch (Exception e) {
            return ZoneId.of("UTC");
        }
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max).trim() + "…";
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
