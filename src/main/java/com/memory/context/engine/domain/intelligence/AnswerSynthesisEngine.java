package com.memory.context.engine.domain.intelligence;

import com.memory.context.engine.domain.brain.service.BrainConsolidationService;
import com.memory.context.engine.domain.cognition.CognitiveDynamicsService;
import com.memory.context.engine.domain.cognition.CognitiveRecallRouter;
import com.memory.context.engine.domain.cognition.SpreadingActivationEngine;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.search.api.dto.SearchRequest;
import com.memory.context.engine.domain.search.api.dto.SearchResult;
import com.memory.context.engine.domain.search.strategy.SearchStrategyFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Cognitive Core v2 Answer Synthesis Engine:
 * - Stage 1 (Global Workspace Router): Classifies intent (<1ms) into
 *   PANORAMA | CAUSAL_TRACE | CONTRADICTION | DECISION_SIM | EXACT_RECALL
 * - Stage 2 (Circuit Retrieval):
 *   * PANORAMA skips filler-word embedding and pulls top ACT-R activation hubs +
 *     high-surprise (Predictive Coding) + recent memories via O(log n) covering indexes.
 *   * Other intents run Composite Hybrid RRF Retrieval (pgvector HNSW + FTS + trigram + signals).
 * - Stage 3 (HippoRAG-2 Spreading Activation): Weighted Personalized PageRank with
 *   ACT-R fan-effect normalization, Hebbian edge weighting, and intent-biased edge multipliers.
 * - Stage 4 (Neocortex Synthesis): Gemini 3.5 Flash-Lite with insight-first recall prompt
 *   and L1-cached Personal Brain Model prompt block.
 * - Stage 5 (Hebbian & FSRS Reinforcement): Async off-path reinforcement updates
 *   recall_count, stability_days, activation_score, and co_activation_count.
 */
@Slf4j
@Service
public class AnswerSynthesisEngine {

    private static final int MAX_DIRECT_MEMORIES = 6;
    private static final int MAX_ACTIVATED_NEIGHBORS = 5;
    private static final int MAX_CONTENT_CHARS_PER_MEMORY = 1400;
    private static final int MAX_TOTAL_CONTEXT_CHARS = 13500;

    private final MemoryRepository memoryRepository;
    private final SearchStrategyFactory searchStrategyFactory;
    private final GeminiService geminiService;
    private final BrainConsolidationService brainService;
    private final CognitiveRecallRouter recallRouter;
    private final SpreadingActivationEngine spreadingActivationEngine;
    private final CognitiveDynamicsService cognitiveDynamicsService;
    private final JdbcTemplate jdbcTemplate;
    private final java.util.concurrent.Executor taskExecutor;

    public AnswerSynthesisEngine(
            MemoryRepository memoryRepository,
            SearchStrategyFactory searchStrategyFactory,
            GeminiService geminiService,
            BrainConsolidationService brainService,
            CognitiveRecallRouter recallRouter,
            SpreadingActivationEngine spreadingActivationEngine,
            CognitiveDynamicsService cognitiveDynamicsService,
            JdbcTemplate jdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("taskExecutor") java.util.concurrent.Executor taskExecutor) {
        this.memoryRepository = memoryRepository;
        this.searchStrategyFactory = searchStrategyFactory;
        this.geminiService = geminiService;
        this.brainService = brainService;
        this.recallRouter = recallRouter;
        this.spreadingActivationEngine = spreadingActivationEngine;
        this.cognitiveDynamicsService = cognitiveDynamicsService;
        this.jdbcTemplate = jdbcTemplate;
        this.taskExecutor = taskExecutor;
    }

    public AnswerResponse ask(String question) {
        return ask(question, "STANDARD", null);
    }

    public AnswerResponse ask(String question, String personaMode, Long segmentId) {
        return ask(question, personaMode, segmentId, null);
    }

    public AnswerResponse ask(
            String question,
            String personaMode,
            Long segmentId,
            List<AskRequest.HistoryTurn> recentHistory) {
        String userId = getCurrentUser();
        long start = System.currentTimeMillis();
        CognitiveRecallRouter.RecallIntent intent = recallRouter.route(question);
        String retrievalQuery = buildRetrievalQuery(question, recentHistory);

        RetrievalContext ctx = retrieveContext(retrievalQuery, userId, intent, segmentId);

        if (ctx.directMemories.isEmpty()) {
            return AnswerResponse.builder()
                    .question(question)
                    .answer("Nothing really comes to mind for that in your notes yet.")
                    .sources(List.of())
                    .relatedMemories(List.of())
                    .confidence(0.0)
                    .cacheStatus("EMPTY")
                    .timings(AnswerResponse.TimingBreakdown.builder()
                            .retrieveMs(ctx.retrieveMs)
                            .graphMs(ctx.graphMs)
                            .llmMs(0)
                            .totalMs(System.currentTimeMillis() - start)
                            .build())
                    .build();
        }

        String brainPromptBlock = brainService.getCompactPromptBlock(userId, personaMode, segmentId);
        String recallDirective = recallRouter.directiveFor(intent);

        long llmStart = System.currentTimeMillis();
        GeminiService.AnswerGenerationResult generated = geminiService.generateAnswer(
                userId, question, ctx.promptContexts, personaMode, brainPromptBlock, recallDirective, recentHistory, segmentId);
        long llmMs = System.currentTimeMillis() - llmStart;
        long totalMs = System.currentTimeMillis() - start;

        // Async off-path ACT-R / FSRS + Hebbian plasticity reinforcement
        cognitiveDynamicsService.recordRecallAndReinforceAsync(userId, ctx.recalledIds, ctx.activeEdgeIds);

        log.info("ASK user={} intent={} mode={} cache={} retrieveMs={} pprMs={} llmMs={} totalMs={} sources={} related={} hebbianEdges={}",
                userId, intent, personaMode, generated.cacheStatus(), ctx.retrieveMs, ctx.graphMs, llmMs, totalMs,
                ctx.sources.size(), ctx.relatedIds.size(), ctx.activeEdgeIds.size());

        return AnswerResponse.builder()
                .question(question)
                .answer(generated.answer())
                .sources(ctx.sources)
                .relatedMemories(ctx.relatedIds)
                .confidence(calculateConfidence(ctx.directMemories))
                .cacheStatus(generated.cacheStatus())
                .timings(AnswerResponse.TimingBreakdown.builder()
                        .retrieveMs(ctx.retrieveMs)
                        .graphMs(ctx.graphMs)
                        .llmMs(llmMs)
                        .totalMs(totalMs)
                        .build())
                .build();
    }

    public SseEmitter askStream(String question) {
        return askStream(question, "STANDARD", null, null);
    }

    public SseEmitter askStream(String question, String personaMode, Long segmentId) {
        return askStream(question, personaMode, segmentId, null);
    }

    public SseEmitter askStream(
            String question,
            String personaMode,
            Long segmentId,
            List<AskRequest.HistoryTurn> recentHistory) {
        String userId = getCurrentUser();
        SseEmitter emitter = new SseEmitter(60_000L);
        java.util.concurrent.atomic.AtomicBoolean clientClosed = new java.util.concurrent.atomic.AtomicBoolean(false);
        emitter.onTimeout(() -> {
            clientClosed.set(true);
            emitter.complete();
        });
        emitter.onCompletion(() -> clientClosed.set(true));
        emitter.onError(ex -> clientClosed.set(true));

        CompletableFuture.runAsync(() -> {
            long start = System.currentTimeMillis();
            CognitiveRecallRouter.RecallIntent intent = recallRouter.route(question);
            String retrievalQuery = buildRetrievalQuery(question, recentHistory);
            try {
                RetrievalContext ctx = retrieveContext(retrievalQuery, userId, intent, segmentId);
                if (clientClosed.get()) return;

                sendEvent(emitter, "sources", Map.of(
                        "sources", ctx.sources,
                        "relatedMemories", ctx.relatedIds,
                        "confidence", calculateConfidence(ctx.directMemories),
                        "retrieveMs", ctx.retrieveMs,
                        "graphMs", ctx.graphMs,
                        "intent", intent.name()));

                if (ctx.directMemories.isEmpty()) {
                    log.info("ASK_STREAM_EMPTY user={} intent={} query='{}' retrieveMs={}",
                            userId, intent, truncate(retrievalQuery, 80), ctx.retrieveMs);
                    sendEvent(emitter, "delta", Map.of(
                            "text", "Nothing really comes to mind for that in your notes yet."));
                    sendEvent(emitter, "done", Map.of(
                            "cacheStatus", "EMPTY",
                            "timings", Map.of(
                                    "retrieveMs", ctx.retrieveMs,
                                    "graphMs", ctx.graphMs,
                                    "llmMs", 0L,
                                    "totalMs", System.currentTimeMillis() - start)));
                    emitter.complete();
                    return;
                }

                String brainPromptBlock = brainService.getCompactPromptBlock(userId, personaMode, segmentId);
                String recallDirective = recallRouter.directiveFor(intent);

                long llmStart = System.currentTimeMillis();
                String cacheStatus = geminiService.streamAnswer(
                        userId, question, ctx.promptContexts, personaMode, brainPromptBlock, recallDirective, recentHistory, segmentId, delta -> {
                            if (clientClosed.get()) {
                                throw new RuntimeException("Client disconnected during SSE stream");
                            }
                            try {
                                sendEvent(emitter, "delta", Map.of("text", delta));
                            } catch (IOException ioEx) {
                                clientClosed.set(true);
                                throw new RuntimeException("Client disconnected during SSE stream", ioEx);
                            }
                        });
                long llmMs = System.currentTimeMillis() - llmStart;
                long totalMs = System.currentTimeMillis() - start;

                // Async off-path ACT-R / FSRS + Hebbian plasticity reinforcement
                cognitiveDynamicsService.recordRecallAndReinforceAsync(userId, ctx.recalledIds, ctx.activeEdgeIds);

                log.info("ASK_STREAM user={} intent={} mode={} cache={} retrieveMs={} pprMs={} llmMs={} totalMs={} sources={} related={} hebbianEdges={}",
                        userId, intent, personaMode, cacheStatus, ctx.retrieveMs, ctx.graphMs, llmMs, totalMs,
                        ctx.sources.size(), ctx.relatedIds.size(), ctx.activeEdgeIds.size());

                if (!clientClosed.get()) {
                    sendEvent(emitter, "done", Map.of(
                            "cacheStatus", cacheStatus,
                            "timings", Map.of(
                                    "retrieveMs", ctx.retrieveMs,
                                    "graphMs", ctx.graphMs,
                                    "llmMs", llmMs,
                                    "totalMs", totalMs)));
                    emitter.complete();
                }
            } catch (Exception e) {
                if (clientClosed.get()) {
                    log.debug("SSE client disconnected for user={} intent={}", userId, intent);
                    return;
                }
                log.warn("SSE askStream failed for user={} intent={}: {}", userId, intent, e.getMessage());
                try {
                    sendEvent(emitter, "error", Map.of("message", "Failed to generate answer. Please try again."));
                } catch (IOException ignored) {
                }
                emitter.completeWithError(e);
            }
        }, taskExecutor);

        return emitter;
    }

    /**
     * Working-memory cue carry-over: when the user sends a short follow-up ("why?", "numbers?",
     * "show me the exact details"), anchor retrieval to the active topic from the prior turn.
     */
    private String buildRetrievalQuery(String question, List<AskRequest.HistoryTurn> recentHistory) {
        if (question == null || recentHistory == null || recentHistory.isEmpty()) {
            return question;
        }
        String trimmed = question.trim();
        int words = trimmed.split("\\s+").length;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        boolean looksLikeFollowUp = words <= 7
                || lower.contains("exact details")
                || lower.contains("that")
                || lower.contains("those")
                || lower.contains("more on")
                || lower.contains("go deeper");
        if (!looksLikeFollowUp) {
            return question;
        }
        for (int i = recentHistory.size() - 1; i >= 0; i--) {
            AskRequest.HistoryTurn turn = recentHistory.get(i);
            if ("user".equalsIgnoreCase(turn.role()) && turn.content() != null && !turn.content().isBlank()) {
                return truncate(turn.content(), 220) + " " + trimmed;
            }
        }
        return question;
    }

    private RetrievalContext retrieveContext(
            String question,
            String userId,
            CognitiveRecallRouter.RecallIntent intent,
            Long segmentId) {
        long retrieveStart = System.currentTimeMillis();

        List<SearchResult> direct;
        if (intent == CognitiveRecallRouter.RecallIntent.PANORAMA) {
            // Skip embedding filler phrases like "what is in my memories" — pull live salience hubs instead!
            direct = retrievePanoramaSalience(userId, segmentId, MAX_DIRECT_MEMORIES);
        } else {
            int searchLimit = segmentId != null ? MAX_DIRECT_MEMORIES * 4 : MAX_DIRECT_MEMORIES;
            List<SearchResult> rawDirect = searchStrategyFactory.getDefaultStrategy().search(
                    SearchRequest.builder()
                            .query(question)
                            .limit(searchLimit)
                            .similarityThreshold(0.0)
                            .build(),
                    userId);
            if (segmentId != null && !rawDirect.isEmpty()) {
                Set<Long> allowedIds = filterIdsBySegment(userId, segmentId, rawDirect.stream().map(SearchResult::getId).toList());
                rawDirect = rawDirect.stream()
                        .filter(sr -> allowedIds.contains(sr.getId()))
                        .limit(MAX_DIRECT_MEMORIES)
                        .toList();
            }
            if (!rawDirect.isEmpty() && rawDirect.get(0).getSimilarityScore() >= 0.65) {
                direct = rawDirect.stream()
                        .filter(sr -> sr.getSimilarityScore() >= 0.28)
                        .toList();
            } else {
                direct = rawDirect;
            }
        }
        long retrieveMs = System.currentTimeMillis() - retrieveStart;

        long graphStart = System.currentTimeMillis();
        Map<Long, Double> seedWeights = new LinkedHashMap<>();
        for (int i = 0; i < direct.size(); i++) {
            SearchResult sr = direct.get(i);
            double weight = Math.max(0.15, sr.getSimilarityScore()) * (1.0 / (1.0 + 0.12 * i));
            seedWeights.put(sr.getId(), weight);
        }

        SpreadingActivationEngine.SpreadingResult spread = direct.isEmpty()
                ? new SpreadingActivationEngine.SpreadingResult(List.of(), List.of())
                : spreadingActivationEngine.spread(userId, seedWeights, intent, MAX_ACTIVATED_NEIGHBORS);

        Map<Long, Memory> activatedMemories = loadActivatedMemories(userId, spread.activatedNodes());
        long graphMs = System.currentTimeMillis() - graphStart;

        List<SourceReference> sources = new ArrayList<>();
        List<String> promptContexts = new ArrayList<>();
        List<Long> recalledIds = new ArrayList<>();
        int totalChars = 0;

        for (int i = 0; i < direct.size(); i++) {
            SearchResult m = direct.get(i);
            String outcomeTag = m.getAvgOutcome() != null ? " | AvgOutcome: " + m.getAvgOutcome() + "/5" : "";
            String tagsStr = (m.getTags() != null && !m.getTags().isEmpty())
                    ? " | Tags: " + String.join(", ", m.getTags())
                    : "";
            String content = truncate(m.getContent(), MAX_CONTENT_CHARS_PER_MEMORY);
            String block = "[%d] Title: %s%s%s\n%s".formatted(i + 1, m.getTitle(), tagsStr, outcomeTag, content);
            if (totalChars + block.length() <= MAX_TOTAL_CONTEXT_CHARS || promptContexts.isEmpty()) {
                promptContexts.add(block);
                totalChars += block.length();
                recalledIds.add(m.getId());
                sources.add(new SourceReference(m.getId(), m.getTitle(), m.getSimilarityScore()));
            }
        }

        List<Long> relatedIds = new ArrayList<>();
        int idx = direct.size() + 1;
        for (SpreadingActivationEngine.ActivatedNode an : spread.activatedNodes()) {
            Memory nb = activatedMemories.get(an.memoryId());
            if (nb == null || nb.isArchived()) continue;
            if (segmentId != null && !segmentId.equals(nb.getSegmentId())) continue;
            relatedIds.add(nb.getId());
            recalledIds.add(nb.getId());

            String reasonPart = (an.reason() != null && !an.reason().isBlank())
                    ? " — \"" + an.reason() + "\""
                    : "";
            String content = truncate(nb.getContent(), 850);
            String block = "[%d] (Activated via %s%s) Title: %s\n%s"
                    .formatted(idx++, an.edgeType(), reasonPart, nb.getTitle(), content);
            if (totalChars + block.length() <= MAX_TOTAL_CONTEXT_CHARS) {
                promptContexts.add(block);
                totalChars += block.length();
                sources.add(new SourceReference(nb.getId(), nb.getTitle(),
                        Math.min(1.0, Math.round(an.activationScore() * 200.0) / 100.0)));
            }
        }

        return new RetrievalContext(direct, sources, relatedIds, recalledIds, spread.activeEdgeIds(), promptContexts, retrieveMs, graphMs);
    }

    private Set<Long> filterIdsBySegment(String userId, Long segmentId, List<Long> candidateIds) {
        if (candidateIds == null || candidateIds.isEmpty()) return Set.of();
        Long[] arr = candidateIds.toArray(new Long[0]);
        List<Long> matched = jdbcTemplate.query(
                connection -> {
                    var ps = connection.prepareStatement(
                            "SELECT id FROM memories WHERE user_id = ? AND segment_id = ? AND archived = false AND id = ANY(?)");
                    ps.setString(1, userId);
                    ps.setLong(2, segmentId);
                    ps.setArray(3, connection.createArrayOf("bigint", arr));
                    return ps;
                },
                (rs, rowNum) -> rs.getLong(1));
        return new HashSet<>(matched);
    }

    /**
     * O(log n) PANORAMA recall using covering indexes:
     * blends top ACT-R/FSRS activation hubs + highest Predictive-Coding surprise + most recent notes.
     */
    private List<SearchResult> retrievePanoramaSalience(String userId, Long segmentId, int limit) {
        String segClause = segmentId != null ? "AND m.segment_id = ?" : "";
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (segmentId != null) params.add(segmentId);
        params.add(limit);
        String sql = """
                SELECT m.id, m.title, m.content, m.importance_score, m.activation_score, m.surprise_score, m.salience_weight,
                       (SELECT AVG(o.satisfaction_score)::float8 FROM memory_outcomes o WHERE o.memory_id = m.id) AS avg_outcome,
                       COALESCE((
                           SELECT array_agg(t.name ORDER BY t.name)
                           FROM memory_topics mt JOIN topics t ON t.id = mt.topic_id
                           WHERE mt.memory_id = m.id
                       ), ARRAY[]::text[]) AS tags
                FROM memories m
                WHERE m.user_id = ? AND m.archived = false %s
                ORDER BY (0.42 * m.activation_score + 0.22 * m.surprise_score + 0.18 * (m.importance_score / 10.0) + 0.18 * LEAST(1.0, (m.salience_weight - 0.85) / 0.60)) DESC,
                         m.created_at DESC
                LIMIT ?
                """.formatted(segClause);
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            double act = rs.getDouble("activation_score");
            double surp = rs.getDouble("surprise_score");
            int imp = rs.getInt("importance_score");
            double salW = rs.getDouble("salience_weight");
            double salNorm = rs.wasNull() ? 0.25 : Math.max(0.0, Math.min(1.0, (salW - 0.85) / 0.60));
            double score = Math.min(1.0, Math.round((0.42 * act + 0.22 * surp + 0.18 * (imp / 10.0) + 0.18 * salNorm) * 1000.0) / 1000.0);
            double avgVal = rs.getDouble("avg_outcome");
            Double avgOutcome = rs.wasNull() ? null : Math.round(avgVal * 100.0) / 100.0;
            java.sql.Array tagArr = rs.getArray("tags");
            List<String> tags = (tagArr != null && tagArr.getArray() instanceof String[] arr)
                    ? Arrays.asList(arr)
                    : List.of();
            return SearchResult.builder()
                    .id(rs.getLong("id"))
                    .title(rs.getString("title"))
                    .content(rs.getString("content"))
                    .similarityScore(score)
                    .importanceScore(imp)
                    .avgOutcome(avgOutcome)
                    .tags(tags)
                    .build();
        }, params.toArray());
    }

    private Map<Long, Memory> loadActivatedMemories(String userId, List<SpreadingActivationEngine.ActivatedNode> nodes) {
        if (nodes == null || nodes.isEmpty()) return Map.of();
        List<Long> ids = nodes.stream().map(SpreadingActivationEngine.ActivatedNode::memoryId).toList();
        return memoryRepository.findAllById(ids).stream()
                .filter(m -> userId.equals(m.getUserId()) && !m.isArchived())
                .collect(Collectors.toMap(Memory::getId, m -> m));
    }

    private void sendEvent(SseEmitter emitter, String eventName, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(eventName).data(data));
    }

    private double calculateConfidence(List<SearchResult> memories) {
        if (memories.isEmpty()) return 0.0;
        double avg = memories.stream().mapToDouble(SearchResult::getSimilarityScore).average().orElse(0.0);
        return Math.min(1.0, Math.round(avg * 100.0) / 100.0);
    }

    private String truncate(String text, int maxChars) {
        if (text == null) return "";
        return text.length() <= maxChars ? text : text.substring(0, maxChars) + "...";
    }

    private String getCurrentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    private record RetrievalContext(
            List<SearchResult> directMemories,
            List<SourceReference> sources,
            List<Long> relatedIds,
            List<Long> recalledIds,
            List<Long> activeEdgeIds,
            List<String> promptContexts,
            long retrieveMs,
            long graphMs) {
    }
}
