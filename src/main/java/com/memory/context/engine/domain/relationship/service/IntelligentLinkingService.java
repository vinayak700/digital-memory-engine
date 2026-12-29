package com.memory.context.engine.domain.relationship.service;

import com.memory.context.engine.domain.cognition.CognitiveDynamicsService;
import com.memory.context.engine.domain.intelligence.GeminiService;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.relationship.entity.MemoryRelationship;
import com.memory.context.engine.domain.relationship.entity.RelationshipType;
import com.memory.context.engine.domain.relationship.repository.MemoryRelationshipRepository;
import com.memory.context.engine.domain.search.event.EmbeddingGeneratedEvent;
import com.memory.context.engine.domain.search.service.SearchService;
import com.memory.context.engine.domain.topic.entity.Topic;
import com.memory.context.engine.infrastructure.cache.CacheNames;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Production-grade Multi-Factor Intelligent Linking Engine:
 * - Strictly O(1) bounded candidate pool (pgvector top-15 + recent-20 + highest-activation-15) — never loads all user memories into RAM.
 * - Zero DB connections held during remote Gemini LLM calls (short TransactionTemplate read/write blocks).
 * - Updates Predictive-Coding surprise score (1 - maxVectorSimilarity) on every indexed memory.
 * - Produces typed, directional, explainable edges (CAUSED_BY, MITIGATES, RESOLVES, SUPERSEDES, CONTRADICTS, etc.).
 */
@Slf4j
@Service
public class IntelligentLinkingService {

    private static final int VECTOR_CANDIDATE_LIMIT = 15;
    private static final int RECENT_CANDIDATE_LIMIT = 20;
    private static final int ACTIVE_CANDIDATE_LIMIT = 15;
    private static final double MIN_LINK_CONFIDENCE = 0.65;
    private static final long MIN_LINK_SPACING_MS = 450L;
    public static final String OUTBOX_EVENT_TYPE_LINK = "LINK_MEMORY";

    private final SearchService searchService;
    private final GeminiService geminiService;
    private final MemoryRepository memoryRepository;
    private final MemoryRelationshipRepository relationshipRepository;
    private final CognitiveDynamicsService cognitiveDynamicsService;
    private final com.memory.context.engine.infrastructure.cache.UserCacheEvictor userCacheEvictor;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final java.util.concurrent.atomic.AtomicLong nextAllowedCallMs = new java.util.concurrent.atomic.AtomicLong(0L);

    @Value("${intelligent.linking.min-score:0.42}")
    private double minCandidateScore;

    @Value("${intelligent.linking.max-links:6}")
    private int maxLinksPerMemory;

    public IntelligentLinkingService(
            SearchService searchService,
            GeminiService geminiService,
            MemoryRepository memoryRepository,
            MemoryRelationshipRepository relationshipRepository,
            CognitiveDynamicsService cognitiveDynamicsService,
            com.memory.context.engine.infrastructure.cache.UserCacheEvictor userCacheEvictor,
            org.springframework.jdbc.core.JdbcTemplate jdbcTemplate,
            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto,
            PlatformTransactionManager transactionManager) {
        this.searchService = searchService;
        this.geminiService = geminiService;
        this.memoryRepository = memoryRepository;
        this.relationshipRepository = relationshipRepository;
        this.cognitiveDynamicsService = cognitiveDynamicsService;
        this.userCacheEvictor = userCacheEvictor;
        this.jdbcTemplate = jdbcTemplate;
        this.fieldCrypto = fieldCrypto;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.writeTx = new TransactionTemplate(transactionManager);
    }

    public record LinkingStatus(int pendingCount, int failedCount, int deadLetterCount, boolean inProgress) {}

    public static class TransientLinkingException extends RuntimeException {
        public TransientLinkingException(String message) {
            super(message);
        }
    }

    @EventListener
    public void onEmbeddingGenerated(EmbeddingGeneratedEvent event) {
        // Durable enqueue into outbox_events instead of unthrottled fire-and-forget @Async bursts
        // so HTTP 429 rate limits retry cleanly with exponential backoff instead of losing graph edges.
        enqueueLinkJob(event.getMemoryId(), event.getUserId());
    }

    public boolean enqueueLinkJob(Long memoryId, String userId) {
        if (memoryId == null || userId == null || userId.isBlank()) return false;
        Integer existing = jdbcTemplate.queryForObject(
                """
                        SELECT COUNT(*) FROM outbox_events
                        WHERE event_type = ? AND aggregate_id = ? AND user_id = ?
                          AND status IN ('PENDING', 'PROCESSING')
                        """,
                Integer.class, OUTBOX_EVENT_TYPE_LINK, memoryId, userId);
        if (existing != null && existing > 0) {
            return false;
        }
        String payload = "{\"type\":\"LINK_MEMORY\",\"memoryId\":" + memoryId + "}";
        jdbcTemplate.update(
                """
                        INSERT INTO outbox_events (aggregate_type, aggregate_id, user_id, event_type, payload, status, retry_count, created_at)
                        VALUES ('MEMORY', ?, ?, ?, ?::jsonb, 'PENDING', 0, NOW())
                        """,
                memoryId, userId, OUTBOX_EVENT_TYPE_LINK, payload);
        return true;
    }

    public LinkingStatus getLinkingStatus(String userId) {
        int pending = 0, failed = 0, dead = 0;
        var rows = jdbcTemplate.queryForList(
                """
                        SELECT status, COUNT(*)::int AS cnt
                        FROM outbox_events
                        WHERE event_type = ? AND user_id = ?
                          AND status IN ('PENDING', 'PROCESSING', 'FAILED', 'DEAD_LETTER')
                        GROUP BY status
                        """,
                OUTBOX_EVENT_TYPE_LINK, userId);
        for (var row : rows) {
            String st = String.valueOf(row.get("status"));
            int cnt = ((Number) row.get("cnt")).intValue();
            if ("PENDING".equals(st) || "PROCESSING".equals(st)) pending += cnt;
            else if ("FAILED".equals(st)) failed += cnt;
            else if ("DEAD_LETTER".equals(st)) dead += cnt;
        }
        return new LinkingStatus(pending, failed, dead, pending > 0);
    }

    /**
     * Re-queues DEAD_LETTER and FAILED LINK_MEMORY jobs for a single user back to PENDING
     * with staggered readiness so retries drain smoothly without tripping provider rate limits.
     */
    public int retryFailedLinks(String userId) {
        if (userId == null || userId.isBlank() || !geminiService.hasConfiguredLlm(userId)) {
            return 0;
        }
        return jdbcTemplate.update(
                """
                        WITH ranked AS (
                            SELECT id, ROW_NUMBER() OVER (ORDER BY created_at ASC) - 1 AS rn
                            FROM outbox_events
                            WHERE event_type = ? AND user_id = ?
                              AND status IN ('DEAD_LETTER', 'FAILED')
                        )
                        UPDATE outbox_events o
                        SET status = 'FAILED',
                            retry_count = 0,
                            locked_at = NULL,
                            last_error = NULL,
                            next_retry_at = NOW() + ((ranked.rn * 3) || ' seconds')::interval
                        FROM ranked
                        WHERE o.id = ranked.id
                        """,
                OUTBOX_EVENT_TYPE_LINK, userId);
    }

    /**
     * Durable worker entry point invoked by OutboxProcessor.
     * Throws TransientLinkingException on HTTP 429/503 so Outbox retries with exponential backoff.
     */
    public int processDurableLinkJob(Long memoryId, String userId) {
        if (!geminiService.hasConfiguredLlm(userId)) {
            return 0;
        }
        return relinkMemoryInternal(memoryId, userId, new HashSet<>(), true);
    }

    @Async
    public void relinkMemoryAsync(Long memoryId, String userId) {
        relinkMemoryInternal(memoryId, userId, new HashSet<>(), false);
    }

    public int relinkMemoryInternal(Long memoryId, String userId) {
        return relinkMemoryInternal(memoryId, userId, new HashSet<>(), false);
    }

    private void paceExternalCall() {
        long now = System.currentTimeMillis();
        long slot = nextAllowedCallMs.getAndUpdate(prev -> Math.max(now, prev) + MIN_LINK_SPACING_MS);
        long wait = slot - now;
        if (wait > 0 && wait <= 5_000L) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private int relinkMemoryInternal(Long memoryId, String userId, Set<String> processedPairs, boolean throwOnTransient) {
        // Stage 1: Short read transaction — snapshot source + bounded candidate pool
        LinkingContext ctx = readTx.execute(s -> loadLinkingContext(memoryId, userId));
        if (ctx == null || ctx.candidates.isEmpty()) {
            // Even with no candidates (first memory!), surprise score is maximally novel (1.0)
            if (ctx != null) {
                cognitiveDynamicsService.updateSurpriseScore(memoryId, userId, 0.0);
            }
            return 0;
        }

        // Update Predictive-Coding surprise score using max vector similarity to existing memories
        double maxVecSim = ctx.vectorSims.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
        cognitiveDynamicsService.updateSurpriseScore(memoryId, userId, maxVecSim);

        if (!geminiService.hasConfiguredLlm(userId)) {
            return 0;
        }

        // Stage 2: Pure-Java multi-factor candidate ranking (outside DB tx)
        record ScoredCandidate(MemorySnapshot snapshot, double score, double vectorSim) {}
        List<ScoredCandidate> ranked = ctx.candidates.stream()
                .map(cand -> {
                    double vecSim = ctx.vectorSims.getOrDefault(cand.id(), 0.0);
                    double tagOverlap = jaccard(ctx.source.tags(), cand.tags());
                    double kwOverlap = jaccard(ctx.source.keywords(), cand.keywords());
                    double recency = temporalProximity(ctx.source.createdAt(), cand.createdAt());

                    double composite = 0.55 * vecSim + 0.20 * tagOverlap + 0.15 * kwOverlap + 0.10 * recency;
                    return new ScoredCandidate(cand, composite, vecSim);
                })
                .filter(c -> c.score >= minCandidateScore || c.vectorSim >= 0.62)
                .sorted(Comparator.comparingDouble(ScoredCandidate::score).reversed())
                .limit(Math.max(maxLinksPerMemory + 2, 8))
                .toList();

        int linksCreated = 0;
        int transientFailures = 0;
        Memory sourceShell = toShell(ctx.source);

        for (ScoredCandidate cand : ranked) {
            if (linksCreated >= maxLinksPerMemory) break;
            MemorySnapshot targetSnap = cand.snapshot;
            String pairKey = Math.min(ctx.source.id(), targetSnap.id()) + ":" + Math.max(ctx.source.id(), targetSnap.id());
            if (!processedPairs.add(pairKey)) continue;

            // Short read check for existing manual/typed links
            Boolean hasManualOrTyped = readTx.execute(s ->
                    relationshipRepository.findBetween(ctx.source.id(), targetSnap.id()).stream()
                            .anyMatch(r -> !r.isAutoGenerated() && r.getRelationshipType() != RelationshipType.AUTO_LINKED));
            if (Boolean.TRUE.equals(hasManualOrTyped)) continue;

            // Stage 3: Rate-paced remote Gemini LLM classification OUTSIDE any DB transaction
            paceExternalCall();
            GeminiService.LinkAnalysis analysis = geminiService.analyzeRelationship(sourceShell, toShell(targetSnap));
            if (analysis.transientError()) {
                transientFailures++;
                if (throwOnTransient) {
                    throw new TransientLinkingException("Rate-limited or transient LLM failure while linking memory " + memoryId);
                }
                if (transientFailures >= 2) {
                    log.warn("Stopping synchronous relink early for memory={} after {} transient LLM errors", memoryId, transientFailures);
                    break;
                }
                continue;
            }
            if (!analysis.shouldLink() || analysis.confidence() < MIN_LINK_CONFIDENCE) continue;

            double finalStrength = Math.min(1.0, 0.55 * analysis.confidence() + 0.45 * Math.max(cand.vectorSim, cand.score));
            long edgeSourceId = analysis.reverseDirection() ? targetSnap.id() : ctx.source.id();
            long edgeTargetId = analysis.reverseDirection() ? ctx.source.id() : targetSnap.id();

            // Stage 4: Short write transaction to replace stale auto edge and persist new typed edge
            Boolean saved;
            try {
                saved = writeTx.execute(s -> {
                    if (!memoryRepository.existsById(edgeSourceId) || !memoryRepository.existsById(edgeTargetId)) {
                        return false;
                    }
                    List<MemoryRelationship> existing = relationshipRepository.findBetween(ctx.source.id(), targetSnap.id());
                    boolean manualNow = existing.stream()
                            .anyMatch(r -> !r.isAutoGenerated() && r.getRelationshipType() != RelationshipType.AUTO_LINKED);
                    if (manualNow) return false;
                    // Avoid overwriting a stronger specific typed edge with a weaker generic RELATED_TO
                    boolean strongerSpecificExists = existing.stream()
                            .anyMatch(r -> r.getRelationshipType() != RelationshipType.RELATED_TO
                                    && r.getRelationshipType() != RelationshipType.AUTO_LINKED
                                    && analysis.type() == RelationshipType.RELATED_TO
                                    && r.getStrength() != null && r.getStrength().doubleValue() >= finalStrength);
                    if (strongerSpecificExists) return false;

                    if (!existing.isEmpty()) {
                        for (MemoryRelationship old : existing) {
                            if (old.isAutoGenerated() || old.getRelationshipType() == RelationshipType.AUTO_LINKED) {
                                relationshipRepository.delete(old);
                            }
                        }
                        relationshipRepository.flush();
                    }

                    Memory srcRef = memoryRepository.getReferenceById(edgeSourceId);
                    Memory tgtRef = memoryRepository.getReferenceById(edgeTargetId);
                    MemoryRelationship rel = MemoryRelationship.builder()
                            .sourceMemory(srcRef)
                            .targetMemory(tgtRef)
                            .relationshipType(analysis.type())
                            .strength(BigDecimal.valueOf(finalStrength).setScale(2, RoundingMode.HALF_UP))
                            .reason(fieldCrypto.encrypt(userId,
                                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_REL_REASON,
                                    analysis.reason()))
                            .autoGenerated(true)
                            .build();
                    relationshipRepository.saveAndFlush(rel);
                    return true;
                });
            } catch (org.springframework.dao.DataIntegrityViolationException dive) {
                log.debug("Skipping auto-link ({} -> {}) due to concurrent delete/update: {}",
                        edgeSourceId, edgeTargetId, dive.getMostSpecificCause().getMessage());
                saved = false;
            }

            if (Boolean.TRUE.equals(saved)) {
                linksCreated++;
                log.info("Typed link: {} --[{}]--> {} (strength={})",
                        edgeSourceId, analysis.type(), edgeTargetId,
                        BigDecimal.valueOf(finalStrength).setScale(2, RoundingMode.HALF_UP));
            }
        }

        if (linksCreated > 0) {
            evictGraphCache(userId);
        }
        return linksCreated;
    }

    /**
     * Non-destructively enqueues durable, rate-paced LINK_MEMORY Outbox jobs for the user's
     * recent active memories (fast-fails in <20ms when no LLM key is configured!).
     * Existing auto-links remain intact until a new higher-quality edge succeeds.
     */
    public int relinkAllForUser(String userId) {
        if (!geminiService.hasConfiguredLlm(userId)) {
            log.debug("Fast-failing relinkAll for user={} (no LLM configured)", userId);
            return 0;
        }
        List<Long> activeIds = readTx.execute(s ->
                memoryRepository.findByUserIdAndArchivedFalseOrderByCreatedAtDesc(userId, PageRequest.of(0, 40))
                        .stream()
                        .map(Memory::getId)
                        .toList());

        if (activeIds == null || activeIds.isEmpty()) {
            return 0;
        }

        int queued = 0;
        for (Long id : activeIds) {
            if (enqueueLinkJob(id, userId)) {
                queued++;
            }
        }
        log.info("Queued {} durable LINK_MEMORY jobs for user={} (total active scanned={})",
                queued, userId, activeIds.size());
        return queued;
    }

    private LinkingContext loadLinkingContext(Long memoryId, String userId) {
        Memory source = memoryRepository.findById(memoryId).orElse(null);
        if (source == null || source.isArchived() || !userId.equals(source.getUserId())) {
            return null;
        }
        MemorySnapshot sourceSnap = snapshot(source);

        // Bounded candidate pool: pgvector top-15 + recent-20 + highest-activation-15
        Map<Long, Double> vectorSims = new HashMap<>();
        Map<Long, MemorySnapshot> candidateMap = new LinkedHashMap<>();
        Set<Long> vectorIds = new LinkedHashSet<>();

        try {
            var vecHits = searchService.findSimilarForUser(memoryId, userId, VECTOR_CANDIDATE_LIMIT);
            for (var hit : vecHits) {
                vectorSims.put(hit.getId(), Math.max(0.0, hit.getSimilarityScore()));
                vectorIds.add(hit.getId());
            }
        } catch (Exception e) {
            log.debug("Vector candidate lookup skipped for memory {}: {}", memoryId, e.getMessage());
        }

        if (!vectorIds.isEmpty()) {
            for (Memory m : memoryRepository.findAllById(vectorIds)) {
                if (!m.isArchived() && userId.equals(m.getUserId()) && !m.getId().equals(memoryId)) {
                    candidateMap.putIfAbsent(m.getId(), snapshot(m));
                }
            }
        }
        for (Memory m : memoryRepository.findByUserIdAndArchivedFalseOrderByCreatedAtDesc(
                userId, PageRequest.of(0, RECENT_CANDIDATE_LIMIT))) {
            if (!m.getId().equals(memoryId)) {
                candidateMap.putIfAbsent(m.getId(), snapshot(m));
            }
        }
        for (Memory m : memoryRepository.findByUserIdAndArchivedFalseOrderByActivationScoreDescCreatedAtDesc(
                userId, PageRequest.of(0, ACTIVE_CANDIDATE_LIMIT))) {
            if (!m.getId().equals(memoryId)) {
                candidateMap.putIfAbsent(m.getId(), snapshot(m));
            }
        }

        return new LinkingContext(sourceSnap, new ArrayList<>(candidateMap.values()), vectorSims);
    }

    private MemorySnapshot snapshot(Memory m) {
        String uid = m.getUserId();
        return new MemorySnapshot(
                m.getId(),
                uid,
                fieldCrypto.decrypt(uid, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, m.getTitle()),
                fieldCrypto.decrypt(uid, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, m.getContent()),
                m.getCreatedAt(),
                extractTagNames(m),
                extractKeywords(m));
    }

    private Memory toShell(MemorySnapshot s) {
        return Memory.builder()
                .id(s.id())
                .userId(s.userId())
                .title(s.title())
                .content(s.content())
                .createdAt(s.createdAt())
                .build();
    }

    private void evictGraphCache(String userId) {
        userCacheEvictor.evictGraphForUser(userId);
    }

    private Set<String> extractTagNames(Memory m) {
        if (m.getTopics() == null || m.getTopics().isEmpty()) {
            return Set.of();
        }
        return m.getTopics().stream()
                .map(Topic::getName)
                .filter(Objects::nonNull)
                .map(com.memory.context.engine.domain.cognition.EntityCanonicalizer::canonicalKey)
                .filter(k -> !k.isEmpty())
                .collect(Collectors.toSet());
    }

    private Set<String> extractKeywords(Memory m) {
        Map<String, Object> ctx = fieldCrypto.decryptJsonMap(
                m.getUserId(),
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT,
                m.getContext());
        if (ctx == null) return Set.of();
        Set<String> tokens = new HashSet<>();
        Object raw = ctx.get("keywords");
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item == null) continue;
                for (String w : item.toString().toLowerCase().split("\\s+")) {
                    if (w.length() >= 3) {
                        String ck = com.memory.context.engine.domain.cognition.EntityCanonicalizer.canonicalKey(w);
                        tokens.add(ck.isEmpty() ? w : ck);
                    }
                }
            }
        }
        Object entities = ctx.get("entities");
        if (entities instanceof Collection<?> ecol) {
            for (Object item : ecol) {
                if (item == null) continue;
                String ck = com.memory.context.engine.domain.cognition.EntityCanonicalizer.canonicalKey(item.toString());
                if (!ck.isEmpty()) tokens.add(ck);
            }
        }
        return tokens;
    }

    private double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        if (inter.isEmpty()) return 0.0;
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return (double) inter.size() / union.size();
    }

    private double temporalProximity(Instant a, Instant b) {
        if (a == null || b == null) return 0.0;
        long days = Math.abs(Duration.between(a, b).toDays());
        return Math.exp(-days / 14.0);
    }

    private record MemorySnapshot(
            long id,
            String userId,
            String title,
            String content,
            Instant createdAt,
            Set<String> tags,
            Set<String> keywords) {}

    private record LinkingContext(
            MemorySnapshot source,
            List<MemorySnapshot> candidates,
            Map<Long, Double> vectorSims) {}
}
