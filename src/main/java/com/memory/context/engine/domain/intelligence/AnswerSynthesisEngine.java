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
    private final com.memory.context.engine.domain.cognition.BrainXRayService brainXRayService;
    private final com.memory.context.engine.domain.search.service.EmbeddingService embeddingService;
    private final AskThreadService askThreadService;
    private final CognitiveRecallRouter recallRouter;
    private final SpreadingActivationEngine spreadingActivationEngine;
    private final CognitiveDynamicsService cognitiveDynamicsService;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;
    private final JdbcTemplate jdbcTemplate;
    private final java.util.concurrent.Executor taskExecutor;

    public AnswerSynthesisEngine(
            MemoryRepository memoryRepository,
            SearchStrategyFactory searchStrategyFactory,
            GeminiService geminiService,
            BrainConsolidationService brainService,
            com.memory.context.engine.domain.cognition.BrainXRayService brainXRayService,
            com.memory.context.engine.domain.search.service.EmbeddingService embeddingService,
            AskThreadService askThreadService,
            CognitiveRecallRouter recallRouter,
            SpreadingActivationEngine spreadingActivationEngine,
            CognitiveDynamicsService cognitiveDynamicsService,
            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto,
            JdbcTemplate jdbcTemplate,
            @org.springframework.beans.factory.annotation.Qualifier("taskExecutor") java.util.concurrent.Executor taskExecutor) {
        this.memoryRepository = memoryRepository;
        this.searchStrategyFactory = searchStrategyFactory;
        this.geminiService = geminiService;
        this.brainService = brainService;
        this.brainXRayService = brainXRayService;
        this.embeddingService = embeddingService;
        this.askThreadService = askThreadService;
        this.recallRouter = recallRouter;
        this.spreadingActivationEngine = spreadingActivationEngine;
        this.cognitiveDynamicsService = cognitiveDynamicsService;
        this.fieldCrypto = fieldCrypto;
        this.jdbcTemplate = jdbcTemplate;
        this.taskExecutor = taskExecutor;
    }

    public AnswerResponse ask(String question) {
        return ask(question, "STANDARD", null);
    }

    public AnswerResponse ask(String question, String personaMode, Long segmentId) {
        return ask(question, personaMode, segmentId, null, null);
    }

    public AnswerResponse ask(
            String question,
            String personaMode,
            Long segmentId,
            List<AskRequest.HistoryTurn> recentHistory) {
        return ask(question, personaMode, segmentId, recentHistory, null);
    }

    public AnswerResponse ask(
            String question,
            String personaMode,
            Long segmentId,
            List<AskRequest.HistoryTurn> recentHistory,
            Long threadId) {
        String userId = getCurrentUser();
        long start = System.currentTimeMillis();
        List<AskRequest.HistoryTurn> effectiveHistory = resolveEffectiveHistory(userId, threadId, recentHistory);
        CognitiveRecallRouter.RecallIntent intent = recallRouter.routeSemantic(question, embeddingService);
        String retrievalQuery = buildRetrievalQuery(question, effectiveHistory);

        RetrievalContext ctx = retrieveContext(retrievalQuery, userId, intent, segmentId);

        if (ctx.directMemories.isEmpty()) {
            String emptyReply = "Nothing really comes to mind for that in your notes yet.";
            persistTurnSafe(userId, threadId, question, emptyReply, intent.name(), 0);
            return AnswerResponse.builder()
                    .question(question)
                    .answer(emptyReply)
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
        List<String> enrichedContexts = enrichWithStructuralSignals(userId, intent, ctx.promptContexts);

        long llmStart = System.currentTimeMillis();
        GeminiService.AnswerGenerationResult generated = geminiService.generateAnswer(
                userId, question, enrichedContexts, personaMode, brainPromptBlock, recallDirective, effectiveHistory, segmentId);
        long llmMs = System.currentTimeMillis() - llmStart;
        long totalMs = System.currentTimeMillis() - start;

        String cleanAnswer = GeminiService.sanitizeAnswer(generated.answer());
        boolean absence = isAbsenceAnswer(cleanAnswer);

        List<SourceReference> finalSources = absence ? List.of() : ctx.sources;
        List<Long> finalRelated = absence ? List.of() : ctx.relatedIds;
        double finalConfidence = absence ? 0.0 : calculateConfidence(ctx.directMemories);

        persistTurnSafe(userId, threadId, question, cleanAnswer, intent.name(), finalSources.size());

        // Only reinforce ACT-R / FSRS / Hebbian edges on real recall hits — NEVER on absence misses!
        if (!absence) {
            cognitiveDynamicsService.recordRecallAndReinforceAsync(userId, ctx.recalledIds, ctx.activeEdgeIds);
        }

        log.info("ASK user={} intent={} mode={} cache={} absence={} threadId={} retrieveMs={} pprMs={} llmMs={} totalMs={} sources={} related={} hebbianEdges={}",
                userId, intent, personaMode, generated.cacheStatus(), absence, threadId, ctx.retrieveMs, ctx.graphMs, llmMs, totalMs,
                finalSources.size(), finalRelated.size(), absence ? 0 : ctx.activeEdgeIds.size());

        return AnswerResponse.builder()
                .question(question)
                .answer(cleanAnswer)
                .sources(finalSources)
                .relatedMemories(finalRelated)
                .confidence(finalConfidence)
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
        return askStream(question, personaMode, segmentId, recentHistory, null);
    }

    public SseEmitter askStream(
            String question,
            String personaMode,
            Long segmentId,
            List<AskRequest.HistoryTurn> recentHistory,
            Long threadId) {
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
            List<AskRequest.HistoryTurn> effectiveHistory = resolveEffectiveHistory(userId, threadId, recentHistory);
            CognitiveRecallRouter.RecallIntent intent = recallRouter.routeSemantic(question, embeddingService);
            String retrievalQuery = buildRetrievalQuery(question, effectiveHistory);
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
                    String emptyReply = "Nothing really comes to mind for that in your notes yet.";
                    persistTurnSafe(userId, threadId, question, emptyReply, intent.name(), 0);
                    log.info("ASK_STREAM_EMPTY user={} intent={} qLen={} retrieveMs={}",
                            userId, intent, retrievalQuery == null ? 0 : retrievalQuery.length(), ctx.retrieveMs);
                    sendEvent(emitter, "delta", Map.of("text", emptyReply));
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
                List<String> enrichedContexts = enrichWithStructuralSignals(userId, intent, ctx.promptContexts);
                StringBuilder assembled = new StringBuilder();
                boolean[] firstChunkChecked = {false};

                long llmStart = System.currentTimeMillis();
                String cacheStatus = geminiService.streamAnswer(
                        userId, question, enrichedContexts, personaMode, brainPromptBlock, recallDirective, effectiveHistory, segmentId, delta -> {
                            if (clientClosed.get()) {
                                throw new RuntimeException("Client disconnected during SSE stream");
                            }
                            String emitText = delta;
                            if (!firstChunkChecked[0] && delta != null && !delta.isBlank()) {
                                firstChunkChecked[0] = true;
                                emitText = GeminiService.sanitizeAnswer(delta);
                                if (emitText.isEmpty()) return;
                            }
                            assembled.append(emitText);
                            try {
                                sendEvent(emitter, "delta", Map.of("text", emitText));
                            } catch (IOException ioEx) {
                                clientClosed.set(true);
                                throw new RuntimeException("Client disconnected during SSE stream", ioEx);
                            }
                        });
                long llmMs = System.currentTimeMillis() - llmStart;
                long totalMs = System.currentTimeMillis() - start;

                String fullAnswer = assembled.toString();
                boolean absence = isAbsenceAnswer(fullAnswer);
                persistTurnSafe(userId, threadId, question, fullAnswer, intent.name(), absence ? 0 : ctx.sources.size());
                if (!absence) {
                    cognitiveDynamicsService.recordRecallAndReinforceAsync(userId, ctx.recalledIds, ctx.activeEdgeIds);
                }

                log.info("ASK_STREAM user={} intent={} mode={} cache={} absence={} threadId={} retrieveMs={} pprMs={} llmMs={} totalMs={} sources={} related={} hebbianEdges={}",
                        userId, intent, personaMode, cacheStatus, absence, threadId, ctx.retrieveMs, ctx.graphMs, llmMs, totalMs,
                        absence ? 0 : ctx.sources.size(), absence ? 0 : ctx.relatedIds.size(), absence ? 0 : ctx.activeEdgeIds.size());

                if (!clientClosed.get()) {
                    if (absence) {
                        sendEvent(emitter, "sources", Map.of(
                                "sources", List.of(),
                                "relatedMemories", List.of(),
                                "confidence", 0.0,
                                "retrieveMs", ctx.retrieveMs,
                                "graphMs", ctx.graphMs,
                                "intent", intent.name()));
                    }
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
        } else if (intent == CognitiveRecallRouter.RecallIntent.TEMPORAL_EVOLUTION) {
            // Longitudinal drift recall: explicitly pair earliest notes (t0) against latest notes (t1)!
            direct = retrieveTemporalEvolution(userId, segmentId, MAX_DIRECT_MEMORIES);
        } else {
            int searchLimit = segmentId != null ? Math.max(MAX_DIRECT_MEMORIES * 6, 36) : MAX_DIRECT_MEMORIES;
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
            double minFloor = (!rawDirect.isEmpty() && rawDirect.get(0).getSimilarityScore() >= 0.65) ? 0.28 : 0.25;
            direct = rawDirect.stream()
                    .filter(sr -> sr.getSimilarityScore() >= minFloor)
                    .toList();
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

            String nbTitle = fieldCrypto.decrypt(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, nb.getTitle());
            String nbContent = fieldCrypto.decrypt(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, nb.getContent());
            String reasonPart = (an.reason() != null && !an.reason().isBlank())
                    ? " — \"" + an.reason() + "\""
                    : "";
            String content = truncate(nbContent, 850);
            String block = "[%d] (Activated via %s%s) Title: %s\n%s"
                    .formatted(idx++, an.edgeType(), reasonPart, nbTitle, content);
            if (totalChars + block.length() <= MAX_TOTAL_CONTEXT_CHARS) {
                promptContexts.add(block);
                totalChars += block.length();
                sources.add(new SourceReference(nb.getId(), nbTitle,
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
                SELECT m.id, m.title, m.content, m.importance_score, m.activation_score, m.surprise_score, m.salience_weight, m.adaptive_weight,
                       (SELECT AVG(o.satisfaction_score)::float8 FROM memory_outcomes o WHERE o.memory_id = m.id) AS avg_outcome,
                       COALESCE((
                           SELECT array_agg(t.name ORDER BY t.name)
                           FROM memory_topics mt JOIN topics t ON t.id = mt.topic_id
                           WHERE mt.memory_id = m.id
                       ), ARRAY[]::text[]) AS tags
                FROM memories m
                WHERE m.user_id = ? AND m.archived = false %s
                ORDER BY ((0.42 * m.activation_score + 0.22 * m.surprise_score + 0.18 * (m.importance_score / 10.0) + 0.18 * GREATEST(0.0, LEAST(1.0, (m.salience_weight - 0.85) / 0.60))) * LEAST(1.25, GREATEST(0.80, COALESCE(m.adaptive_weight, 1.0)))) DESC,
                         m.created_at DESC
                LIMIT ?
                """.formatted(segClause);
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            double act = rs.getDouble("activation_score");
            double surp = rs.getDouble("surprise_score");
            int imp = rs.getInt("importance_score");
            double salW = rs.getDouble("salience_weight");
            double salNorm = rs.wasNull() ? 0.25 : Math.max(0.0, Math.min(1.0, (salW - 0.85) / 0.60));
            double adaptiveW = rs.getDouble("adaptive_weight");
            double adaptiveFactor = rs.wasNull() ? 1.0 : Math.min(1.25, Math.max(0.80, adaptiveW));
            double score = Math.min(1.0, Math.round((0.42 * act + 0.22 * surp + 0.18 * (imp / 10.0) + 0.18 * salNorm) * adaptiveFactor * 1000.0) / 1000.0);
            double avgVal = rs.getDouble("avg_outcome");
            Double avgOutcome = rs.wasNull() ? null : Math.round(avgVal * 100.0) / 100.0;
            java.sql.Array tagArr = rs.getArray("tags");
            List<String> tags = (tagArr != null && tagArr.getArray() instanceof String[] arr)
                    ? Arrays.asList(arr)
                    : List.of();
            return SearchResult.builder()
                    .id(rs.getLong("id"))
                    .title(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, rs.getString("title")))
                    .content(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, rs.getString("content")))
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

    private static final java.util.regex.Pattern ABSENCE_PATTERN = java.util.regex.Pattern.compile(
            "(nothing\\s+really\\s+comes\\s+to\\s+mind"
                    + "|not\\s+(?:mentioned\\s+)?in\\s+your\\s+(?:saved\\s+)?notes"
                    + "|no\\s+mention\\s+of"
                    + "|(?:don'?t|do\\s+not)\\s+have\\s+any\\s+(?:notes|record|records|memories)"
                    + "|(?:don'?t|do\\s+not)\\s+see\\s+anything"
                    + "|couldn'?t\\s+find\\s+(?:any|anything)"
                    + "|no\\s+relevant\\s+(?:notes|memories)"
                    + "|no\\s+saved\\s+notes"
                    + "|haven'?t\\s+(?:saved|recorded|written|mentioned)"
                    + "|nothing\\s+in\\s+your\\s+(?:saved\\s+)?notes"
                    + "|no\\s+records?\\s+of"
                    + "|doesn'?t\\s+appear\\s+in\\s+your\\s+(?:saved\\s+)?notes)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern CITATION_MARKER_PATTERN =
            java.util.regex.Pattern.compile("\\[\\d+(?:\\s*,\\s*\\d+)*\\]");

    /**
     * Metacognitive citation gate: strips irrelevant citations when the synthesized answer
     * honestly concludes the user's memory has nothing on the topic.
     */
    public static boolean isAbsenceAnswer(String answer) {
        if (answer == null || answer.isBlank()) return true;
        if (CITATION_MARKER_PATTERN.matcher(answer).find()) return false;
        return ABSENCE_PATTERN.matcher(answer).find();
    }

    /**
     * Enriches prompt context with structural graph signals (repeating causal echoes & contradictions)
     * when the router picks CONTRADICTION so the neocortex sees real cross-domain mistakes directly.
     */
    private List<String> enrichWithStructuralSignals(
            String userId,
            CognitiveRecallRouter.RecallIntent intent,
            List<String> baseContexts) {
        if (intent != CognitiveRecallRouter.RecallIntent.CONTRADICTION) {
            return baseContexts;
        }
        try {
            var xray = brainXRayService.analyzeForUser(userId);
            if (xray.echoes().isEmpty() && xray.contradictions().isEmpty()) {
                return baseContexts;
            }
            StringBuilder sb = new StringBuilder("[GRAPH STRUCTURAL SIGNALS — verified patterns across your memories]\n");
            for (int i = 0; i < Math.min(2, xray.echoes().size()); i++) {
                var e = xray.echoes().get(i);
                sb.append("- Repeating causal pattern (").append(e.patternLabel()).append(") across ")
                        .append(e.domainA()).append(" and ").append(e.domainB()).append(": ")
                        .append("Set A: ").append(String.join(" -> ", e.titlesA()))
                        .append(" | Set B: ").append(String.join(" -> ", e.titlesB())).append("\n");
            }
            for (int i = 0; i < Math.min(2, xray.contradictions().size()); i++) {
                var c = xray.contradictions().get(i);
                sb.append("- Direct contradiction: \"").append(c.sourceTitle())
                        .append("\" vs \"").append(c.targetTitle()).append("\"");
                if (c.explanation() != null && !c.explanation().isBlank()) {
                    sb.append(" (").append(c.explanation()).append(")");
                }
                sb.append("\n");
            }
            List<String> enriched = new ArrayList<>(baseContexts.size() + 1);
            enriched.add(sb.toString().trim());
            enriched.addAll(baseContexts);
            return enriched;
        } catch (Exception ex) {
            log.debug("Skipping X-Ray signal enrichment: {}", ex.getMessage());
            return baseContexts;
        }
    }

    /**
     * Longitudinal recall: pairs earliest memories (t0) against most recent memories (t1)
     * so temporal evolution answers reflect true before/after drift rather than keyword matches.
     */
    private List<SearchResult> retrieveTemporalEvolution(String userId, Long segmentId, int limit) {
        int half = Math.max(2, limit / 2);
        String segClause = segmentId != null ? "AND m.segment_id = ?" : "";
        String sqlTemplate = """
                SELECT m.id, m.title, m.content, m.importance_score, m.created_at,
                       (SELECT AVG(o.satisfaction_score)::float8 FROM memory_outcomes o WHERE o.memory_id = m.id) AS avg_outcome,
                       COALESCE((
                           SELECT array_agg(t.name ORDER BY t.name)
                           FROM memory_topics mt JOIN topics t ON t.id = mt.topic_id
                           WHERE mt.memory_id = m.id
                       ), ARRAY[]::text[]) AS tags
                FROM memories m
                WHERE m.user_id = ? AND m.archived = false %s
                ORDER BY m.created_at %s, m.id %s
                LIMIT ?
                """;
        List<SearchResult> earliest = queryTemporalSlice(sqlTemplate.formatted(segClause, "ASC", "ASC"), userId, segmentId, half, "EARLIEST");
        List<SearchResult> latest = queryTemporalSlice(sqlTemplate.formatted(segClause, "DESC", "DESC"), userId, segmentId, half, "RECENT");

        Map<Long, SearchResult> merged = new LinkedHashMap<>();
        for (SearchResult r : earliest) merged.put(r.getId(), r);
        for (SearchResult r : latest) merged.putIfAbsent(r.getId(), r);
        return new ArrayList<>(merged.values());
    }

    private List<SearchResult> queryTemporalSlice(String sql, String userId, Long segmentId, int limit, String epochLabel) {
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (segmentId != null) params.add(segmentId);
        params.add(limit);
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            double avgVal = rs.getDouble("avg_outcome");
            Double avgOutcome = rs.wasNull() ? null : Math.round(avgVal * 100.0) / 100.0;
            java.sql.Array tagArr = rs.getArray("tags");
            List<String> tags = (tagArr != null && tagArr.getArray() instanceof String[] arr)
                    ? new ArrayList<>(Arrays.asList(arr))
                    : new ArrayList<>();
            java.sql.Timestamp ts = rs.getTimestamp("created_at");
            String dateTag = ts != null ? ts.toInstant().toString().substring(0, 10) : "";
            tags.add(0, epochLabel + (dateTag.isEmpty() ? "" : " " + dateTag));
            return SearchResult.builder()
                    .id(rs.getLong("id"))
                    .title(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, rs.getString("title")))
                    .content(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, rs.getString("content")))
                    .similarityScore(0.75)
                    .importanceScore(rs.getInt("importance_score"))
                    .avgOutcome(avgOutcome)
                    .tags(tags)
                    .build();
        }, params.toArray());
    }

    private List<AskRequest.HistoryTurn> resolveEffectiveHistory(
            String userId, Long threadId, List<AskRequest.HistoryTurn> clientHistory) {
        if (threadId != null && threadId > 0) {
            try {
                List<AskRequest.HistoryTurn> dbTurns = askThreadService.loadRecentHistory(userId, threadId);
                if (!dbTurns.isEmpty()) {
                    return dbTurns;
                }
            } catch (Exception ex) {
                log.debug("Failed to load encrypted thread history id={}: {}", threadId, ex.getMessage());
            }
        }
        return clientHistory;
    }

    private void persistTurnSafe(
            String userId, Long threadId, String question, String answer, String intent, int sourceCount) {
        if (threadId == null || threadId <= 0) return;
        try {
            askThreadService.appendTurn(userId, threadId, question, answer, intent, sourceCount);
        } catch (Exception ex) {
            log.warn("Failed to persist encrypted ask turn for threadId={}: {}", threadId, ex.getMessage());
        }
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
