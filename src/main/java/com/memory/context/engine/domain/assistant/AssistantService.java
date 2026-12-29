package com.memory.context.engine.domain.assistant;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine;
import com.memory.context.engine.domain.intelligence.AnswerResponse;
import com.memory.context.engine.domain.memory.api.dto.CreateMemoryRequest;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.memory.service.MemoryService;
import com.memory.context.engine.domain.topic.service.TopicService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Orchestrates Quick Command routing, Gemini Live tool execution, Undo, and Live Summary saving.
 * Zero DB transactions wrap external Gemini HTTP calls. Logs emit anonymized metadata only.
 */
@Slf4j
@Service
public class AssistantService {

    private static final double MIN_AUTO_EXECUTE_CONFIDENCE = 0.70;

    private final VoiceIntentRouter router;
    private final Map<AssistantIntentType, AssistantActionHandler> handlers;
    private final MemoryService memoryService;
    private final AnswerSynthesisEngine answerSynthesisEngine;
    private final TopicService topicService;
    private final Cache<String, AssistantModels.AssistantResponse> idempotencyCache;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.reminder.service.ReminderService> reminderServiceProvider;

    public AssistantService(
            VoiceIntentRouter router,
            List<AssistantActionHandler> handlerBeans,
            MemoryService memoryService,
            AnswerSynthesisEngine answerSynthesisEngine,
            TopicService topicService) {
        this.router = router;
        this.memoryService = memoryService;
        this.answerSynthesisEngine = answerSynthesisEngine;
        this.topicService = topicService;
        this.handlers = new EnumMap<>(AssistantIntentType.class);
        if (handlerBeans != null) {
            for (AssistantActionHandler h : handlerBeans) {
                this.handlers.put(h.intent(), h);
            }
        }
        this.idempotencyCache = Caffeine.newBuilder()
                .maximumSize(5_000)
                .expireAfterWrite(Duration.ofSeconds(60))
                .build();
    }

    public AssistantModels.AssistantResponse handleCommand(
            String rawRequestId,
            AssistantModels.CommandContext context,
            String typedText) {

        long startNanos = System.nanoTime();
        String requestId = (rawRequestId == null || rawRequestId.isBlank())
                ? UUID.randomUUID().toString()
                : rawRequestId.trim();
        String cacheKey = context.userId() + ":" + requestId;

        AssistantModels.AssistantResponse cached = idempotencyCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        List<String> tagHints = safeTagHints();
        AssistantModels.VoiceCommandPlan plan = router.route(
                context.audio(),
                context.screenshot(),
                typedText,
                context.timezone(),
                tagHints);

        AssistantModels.AssistantResponse response;
        if (plan.intent() == AssistantIntentType.NAVIGATE
                && plan.confidence() >= MIN_AUTO_EXECUTE_CONFIDENCE
                && plan.targetRoute() != null && !plan.targetRoute().isBlank()) {
            String spoken = (plan.spokenReply() != null && !plan.spokenReply().isBlank())
                    ? plan.spokenReply()
                    : "Opening " + plan.targetRoute().replace("/", "") + ".";
            response = new AssistantModels.AssistantResponse(
                    requestId, plan.intent().name(), plan.confidence(), "navigate",
                    plan.transcript(), spoken, spoken, plan.targetRoute(), null, null,
                    List.of(), List.of(), null, List.of(), null, elapsedMs(startNanos));
        } else if (plan.intent() == AssistantIntentType.CLARIFY
                || plan.confidence() < MIN_AUTO_EXECUTE_CONFIDENCE
                || !context.autoExecute() && plan.intent().getRiskTier() == AssistantIntentType.RiskTier.REVERSIBLE_WRITE) {
            response = buildClarifyResponse(requestId, plan, startNanos);
        } else {
            AssistantActionHandler handler = handlers.get(plan.intent());
            if (handler == null) {
                response = buildClarifyResponse(requestId, plan, startNanos);
            } else {
                response = handler.execute(requestId, context, plan, startNanos);
            }
        }

        idempotencyCache.put(cacheKey, response);
        log.info("assistant_cmd user={} intent={} status={} conf={} audioBytes={} hasImg={} latencyMs={}",
                context.userId(),
                response.intent(),
                response.status(),
                String.format(Locale.ROOT, "%.2f", response.confidence()),
                context.audio() != null && context.audio().present() ? context.audio().bytes().length : 0,
                context.screenshot() != null && context.screenshot().present(),
                response.latencyMs());
        return response;
    }

    /**
     * Executes a structured tool call invoked by Gemini Live directly against Phase 1 encrypted services.
     */
    public AssistantModels.ToolExecuteResponse executeLiveTool(
            String userId,
            AssistantModels.ToolExecuteRequest req) {

        long startNanos = System.nanoTime();
        String callId = req.callId() == null ? UUID.randomUUID().toString() : req.callId();
        String tool = req.toolName() == null ? "" : req.toolName().trim();
        Map<String, Object> args = req.args() == null ? Map.of() : req.args();
        AssistantModels.CommandContext ctx = new AssistantModels.CommandContext(
                userId, req.timezone(), true, false, null, null);

        try {
            return switch (tool) {
                case "create_memory" -> {
                    String title = str(args, "title", "");
                    String content = str(args, "content", "");
                    List<String> tags = strList(args, "tags");
                    int imp = intArg(args, "importanceScore", 5);
                    if (content.isBlank()) {
                        yield errTool(callId, tool, "Memory content cannot be empty.");
                    }
                    AssistantModels.VoiceCommandPlan plan = new AssistantModels.VoiceCommandPlan(
                            AssistantIntentType.CREATE_MEMORY, 1.0, content, title, content, tags,
                            imp, "latest", 6, "", "", "");
                    AssistantModels.AssistantResponse ui = handlers.get(AssistantIntentType.CREATE_MEMORY)
                            .execute(callId, ctx, plan, startNanos);
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, Map.of(
                            "saved", true,
                            "memoryId", ui.createdMemoryId(),
                            "title", ui.displayText(),
                            "tags", ui.tags()), ui);
                }
                case "get_recent_briefing" -> {
                    String window = str(args, "window", "latest").toLowerCase(Locale.ROOT);
                    int limit = intArg(args, "limit", 6);
                    AssistantModels.VoiceCommandPlan plan = new AssistantModels.VoiceCommandPlan(
                            AssistantIntentType.BRIEFING_RECENT, 1.0, "", "", "", List.of(),
                            5, window, limit, "", "", "");
                    AssistantModels.AssistantResponse ui = handlers.get(AssistantIntentType.BRIEFING_RECENT)
                            .execute(callId, ctx, plan, startNanos);
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, Map.of(
                            "summary", ui.displayText(),
                            "count", ui.items().size(),
                            "items", ui.items()), ui);
                }
                case "search_memories" -> {
                    String query = str(args, "query", "");
                    int limit = intArg(args, "limit", 5);
                    AssistantModels.VoiceCommandPlan plan = new AssistantModels.VoiceCommandPlan(
                            AssistantIntentType.SEARCH_MEMORIES, 1.0, query, "", "", List.of(),
                            5, "latest", limit, query, "", "");
                    AssistantModels.AssistantResponse ui = handlers.get(AssistantIntentType.SEARCH_MEMORIES)
                            .execute(callId, ctx, plan, startNanos);
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, Map.of(
                            "count", ui.items().size(),
                            "items", ui.items()), ui);
                }
                case "ask_brain_deep" -> {
                    String question = str(args, "question", "");
                    if (question.isBlank()) {
                        yield errTool(callId, tool, "Question cannot be empty.");
                    }
                    AnswerResponse ans = answerSynthesisEngine.ask(question, "STANDARD", null);
                    List<Map<String, Object>> srcs = ans.getSources() == null ? List.of() :
                            ans.getSources().stream().limit(5).map(s -> Map.<String, Object>of(
                                    "memoryId", s.getMemoryId(),
                                    "title", s.getTitle() == null ? "" : s.getTitle())).toList();
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, Map.of(
                            "answer", ans.getAnswer() == null ? "" : ans.getAnswer(),
                            "confidence", ans.getConfidence(),
                            "sources", srcs), null);
                }
                case "resolve_open_loop" -> {
                    String query = str(args, "query", "");
                    AssistantModels.VoiceCommandPlan plan = new AssistantModels.VoiceCommandPlan(
                            AssistantIntentType.RESOLVE_OPEN_LOOP, 1.0, query, "", "", List.of(),
                            5, "latest", 6, query, "", "");
                    AssistantModels.AssistantResponse ui = handlers.get(AssistantIntentType.RESOLVE_OPEN_LOOP)
                            .execute(callId, ctx, plan, startNanos);
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("status", ui.status());
                    res.put("message", ui.displayText());
                    if (ui.createdMemoryId() != null) res.put("memoryId", ui.createdMemoryId());
                    if (!ui.suggestions().isEmpty()) res.put("choices", ui.suggestions());
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, res, ui);
                }
                case "simulate_decision" -> {
                    String decision = str(args, "decision", "");
                    AssistantModels.VoiceCommandPlan plan = new AssistantModels.VoiceCommandPlan(
                            AssistantIntentType.DECIDE, 1.0, decision, "", "", List.of(),
                            5, "latest", 6, decision, "", "");
                    AssistantModels.AssistantResponse ui = handlers.get(AssistantIntentType.DECIDE)
                            .execute(callId, ctx, plan, startNanos);
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true,
                            ui.decision() != null ? ui.decision() : Map.of("verdict", ui.displayText()), ui);
                }
                case "set_reminder" -> {
                    String title = str(args, "title", "Reminder");
                    String dueIso = str(args, "dueIso", "");
                    int inMin = intArg(args, "inMinutes", 0);
                    String repeat = str(args, "repeatRule", "NONE");
                    java.time.Instant due;
                    if (!dueIso.isBlank()) {
                        try {
                            due = java.time.Instant.parse(dueIso);
                        } catch (Exception e) {
                            due = java.time.Instant.now().plus(java.time.Duration.ofMinutes(inMin > 0 ? inMin : 60));
                        }
                    } else {
                        due = java.time.Instant.now().plus(java.time.Duration.ofMinutes(inMin > 0 ? inMin : 60));
                    }
                    if (reminderServiceProvider == null || reminderServiceProvider.getIfAvailable() == null) {
                        yield errTool(callId, tool, "Reminders unavailable.");
                    }
                    var rem = reminderServiceProvider.getIfAvailable().create(userId,
                            new com.memory.context.engine.domain.reminder.service.ReminderService.CreateReminderRequest(title, due, repeat, null));
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, Map.of(
                            "saved", true, "id", rem.id(), "title", rem.title(), "dueAt", rem.dueAt().toString()), null);
                }
                case "list_reminders" -> {
                    if (reminderServiceProvider == null || reminderServiceProvider.getIfAvailable() == null) {
                        yield errTool(callId, tool, "Reminders unavailable.");
                    }
                    var rems = reminderServiceProvider.getIfAvailable().listForUser(userId, true);
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, Map.of(
                            "count", rems.size(), "reminders", rems), null);
                }
                case "pin_screen_note" -> {
                    // Signals client to upload current screen JPEG frame along with the memory
                    String title = str(args, "title", "Screen capture");
                    String observation = str(args, "observation", "");
                    List<String> tags = new ArrayList<>(strList(args, "tags"));
                    if (tags.stream().noneMatch(t -> t.equalsIgnoreCase("screen"))) {
                        tags.add("screen");
                    }
                    yield new AssistantModels.ToolExecuteResponse(callId, tool, true, Map.of(
                            "action", "client_upload_screen_frame",
                            "title", title,
                            "observation", observation,
                            "tags", tags), null);
                }
                default -> errTool(callId, tool, "Unsupported tool: " + tool);
            };
        } catch (Exception ex) {
            log.warn("assistant_tool_err user={} tool={} err={}", userId, tool, ex.getMessage());
            return errTool(callId, tool, ex.getMessage() == null ? "Tool execution failed" : ex.getMessage());
        } finally {
            log.info("assistant_tool user={} tool={} latencyMs={}", userId, tool, elapsedMs(startNanos));
        }
    }

    public Map<String, Object> undo(AssistantModels.UndoRequest req) {
        if (req == null || req.memoryId() == null || req.actionType() == null) {
            throw new IllegalArgumentException("actionType and memoryId are required");
        }
        String action = req.actionType().trim().toUpperCase(Locale.ROOT);
        switch (action) {
            case "DELETE_MEMORY" -> memoryService.archiveMemory(req.memoryId());
            case "REOPEN_OPEN_LOOP" -> memoryService.reopenOpenLoop(req.memoryId());
            default -> throw new IllegalArgumentException("Unsupported undo action: " + action);
        }
        return Map.of("undone", true, "actionType", action, "memoryId", req.memoryId());
    }

    public MemoryResponse saveLiveSummary(AssistantModels.LiveSaveSummaryRequest req) {
        String title = (req.title() != null && !req.title().isBlank())
                ? req.title().trim()
                : "Live conversation recap";
        StringBuilder body = new StringBuilder();
        if (req.highlights() != null && !req.highlights().isEmpty()) {
            body.append("### Key Takeaways\n");
            for (String h : req.highlights()) {
                if (h != null && !h.isBlank()) {
                    body.append("- ").append(h.trim()).append("\n");
                }
            }
            body.append("\n");
        }
        if (req.transcript() != null && !req.transcript().isBlank()) {
            body.append("### Transcript\n").append(req.transcript().trim());
        }
        String content = body.toString().trim();
        if (content.isEmpty()) {
            throw new IllegalArgumentException("Conversation summary is empty");
        }
        List<String> tags = new ArrayList<>();
        if (req.tags() != null) {
            tags.addAll(req.tags().stream().limit(5).toList());
        }
        if (tags.stream().noneMatch(t -> t.equalsIgnoreCase("live-session"))) {
            tags.add("live-session");
        }
        return memoryService.createMemory(CreateMemoryRequest.builder()
                .title(title.length() > 100 ? title.substring(0, 100).trim() : title)
                .content(content)
                .importanceScore(6)
                .tags(tags)
                .context(Map.of("source", "voice"))
                .build());
    }

    private AssistantModels.AssistantResponse buildClarifyResponse(
            String requestId,
            AssistantModels.VoiceCommandPlan plan,
            long startNanos) {

        String transcript = plan.transcript() == null ? "" : plan.transcript().trim();
        List<AssistantModels.SuggestedAction> suggestions = new ArrayList<>();
        if (!transcript.isEmpty()) {
            suggestions.add(new AssistantModels.SuggestedAction("save", "Save as note", "CREATE_MEMORY", transcript));
            suggestions.add(new AssistantModels.SuggestedAction("ask", "Ask AI", "ASK_BRAIN", transcript));
            suggestions.add(new AssistantModels.SuggestedAction("search", "Search notes", "SEARCH_MEMORIES", transcript));
        }
        String reply = (plan.spokenReply() != null && !plan.spokenReply().isBlank())
                ? plan.spokenReply()
                : (transcript.isEmpty() ? "I didn't catch that — try holding the mic and speaking clearly." : "What would you like to do with this?");

        return new AssistantModels.AssistantResponse(
                requestId,
                AssistantIntentType.CLARIFY.name(),
                plan.confidence(),
                "clarify",
                transcript,
                reply,
                reply,
                null,
                transcript.isEmpty() ? null : transcript,
                null,
                List.of(),
                List.of(),
                null,
                suggestions,
                null,
                elapsedMs(startNanos));
    }

    private AssistantModels.ToolExecuteResponse errTool(String callId, String tool, String msg) {
        return new AssistantModels.ToolExecuteResponse(callId, tool, false, Map.of("error", msg), null);
    }

    private List<String> safeTagHints() {
        try {
            return topicService.getTopics().stream()
                    .map(t -> t.getName())
                    .filter(n -> n != null && !n.isBlank())
                    .limit(20)
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private String str(Map<String, Object> m, String k, String fallback) {
        Object v = m.get(k);
        return v == null ? fallback : String.valueOf(v).trim();
    }

    private int intArg(Map<String, Object> m, String k, int fallback) {
        Object v = m.get(k);
        if (v instanceof Number n) return n.intValue();
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private List<String> strList(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof List<?> list) {
            return list.stream().filter(java.util.Objects::nonNull).map(x -> String.valueOf(x).trim())
                    .filter(s -> !s.isEmpty()).limit(6).toList();
        }
        return List.of();
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
