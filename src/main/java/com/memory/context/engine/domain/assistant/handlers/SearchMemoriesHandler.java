package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.search.api.dto.SearchRequest;
import com.memory.context.engine.domain.search.api.dto.SearchResult;
import com.memory.context.engine.domain.search.service.SearchService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class SearchMemoriesHandler implements AssistantActionHandler {

    private final SearchService searchService;

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.SEARCH_MEMORIES;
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
        int limit = plan.limit() != null ? Math.max(1, Math.min(8, plan.limit())) : 5;

        List<SearchResult> results = q.isEmpty()
                ? List.of()
                : searchService.search(SearchRequest.builder().query(q).limit(limit).build());

        List<AssistantModels.BriefingItem> items = results.stream()
                .map(r -> new AssistantModels.BriefingItem(
                        r.getId(),
                        r.getTitle(),
                        truncate(r.getContent(), 160),
                        r.getImportanceScore() != null ? r.getImportanceScore() : 5,
                        r.getTags() != null ? r.getTags() : List.of(),
                        null))
                .toList();

        String spoken = items.isEmpty()
                ? "I didn't find any matching memories for " + q + "."
                : "Found " + items.size() + (items.size() == 1 ? " memory" : " memories") + " matching " + q + ".";

        return new AssistantModels.AssistantResponse(
                requestId,
                intent().name(),
                plan.confidence(),
                "executed",
                plan.transcript(),
                spoken,
                spoken,
                "/memories",
                q,
                null,
                List.of(),
                items,
                null,
                List.of(),
                null,
                Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L));
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max).trim() + "…";
    }
}
