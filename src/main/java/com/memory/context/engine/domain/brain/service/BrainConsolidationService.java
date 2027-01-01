package com.memory.context.engine.domain.brain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import com.memory.context.engine.domain.brain.entity.BrainConsolidationState;
import com.memory.context.engine.domain.brain.entity.MemorySegment;
import com.memory.context.engine.domain.brain.entity.PersonalBrainModel;
import com.memory.context.engine.domain.brain.model.BrainModelPayload;
import com.memory.context.engine.domain.brain.repository.BrainConsolidationStateRepository;
import com.memory.context.engine.domain.brain.repository.MemorySegmentRepository;
import com.memory.context.engine.domain.brain.repository.PersonalBrainModelRepository;
import com.memory.context.engine.domain.common.exception.AccessDeniedException;
import com.memory.context.engine.domain.common.exception.ResourceNotFoundException;
import com.memory.context.engine.domain.intelligence.GeminiService;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.entity.MemoryOutcome;
import com.memory.context.engine.domain.memory.repository.MemoryOutcomeRepository;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.relationship.repository.MemoryRelationshipRepository;
import com.memory.context.engine.domain.topic.entity.Topic;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Core Engine for AES-256-GCM Encrypted Personal Brain Models ("You v1 -> vN")
 * and Personalized Memory Segments ("Cognitive Rooms").
 *
 * Architecture highlights:
 * - O(delta) incremental Sleep-Time Compute consolidation (processes only unseen memories).
 * - Zero DB connections held during remote Gemini HTTP calls (short TransactionTemplate blocks).
 * - Bi-temporal belief evolution (ADD / UPDATE / SUPERSEDE / NOOP) — never silently overwrites history.
 * - O(1) bounded Core Memory Blocks cached in Caffeine L1 (5m TTL) for sub-millisecond Ask AI injection.
 * - Multi-tenant AAD-bound envelope encryption + crypto-shredding on account deletion.
 */
@Slf4j
@Service
public class BrainConsolidationService {

    private static final int MAX_DELTA_BATCH = 24;
    private static final int INITIAL_SEED_LIMIT = 30;
    private static final int MAX_ACTIVE_PRINCIPLES = 12;
    private static final int MAX_ACTIVE_HABITS = 10;
    private static final int MAX_ACTIVE_BIASES = 8;
    private static final int MAX_ACTIVE_BLIND_SPOTS = 8;
    private static final int MAX_SUPERSEDED_PER_LIST = 12;
    private static final int MAX_CHANGELOG_ENTRIES = 60;

    private final PersonalBrainModelRepository modelRepository;
    private final BrainConsolidationStateRepository stateRepository;
    private final MemorySegmentRepository segmentRepository;
    private final MemoryRepository memoryRepository;
    private final MemoryOutcomeRepository outcomeRepository;
    private final MemoryRelationshipRepository relationshipRepository;
    private final EnvelopeCryptoService cryptoService;
    private final GeminiService geminiService;
    private final ObjectMapper objectMapper;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate readTxTemplate;

    private final Cache<String, DecryptedSnapshot> snapshotCache = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .build();

    private final Set<String> inFlightScopes = ConcurrentHashMap.newKeySet();

    private static final String REDIS_LOCK_PREFIX = "dme:consolidate-lock:";
    private static final java.time.Duration REDIS_LOCK_TTL = java.time.Duration.ofMinutes(5);
    private static final org.springframework.data.redis.core.script.DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT =
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                    "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
                    Long.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    private String tryAcquireScopeLock(String lockKey) {
        if (!inFlightScopes.add(lockKey)) {
            return null;
        }
        String token = UUID.randomUUID().toString();
        if (stringRedisTemplate != null) {
            try {
                Boolean ok = stringRedisTemplate.opsForValue()
                        .setIfAbsent(REDIS_LOCK_PREFIX + lockKey, token, REDIS_LOCK_TTL);
                if (!Boolean.TRUE.equals(ok)) {
                    inFlightScopes.remove(lockKey);
                    return null;
                }
            } catch (Exception e) {
                // Fail closed when Redis is configured so two replicas cannot consolidate concurrently.
                inFlightScopes.remove(lockKey);
                log.warn("Redis consolidation lock unavailable — skipping consolidation to avoid cross-replica race: {}", e.getMessage());
                return null;
            }
        }
        return token;
    }

    private void releaseScopeLock(String lockKey, String token) {
        inFlightScopes.remove(lockKey);
        if (stringRedisTemplate != null && token != null) {
            try {
                stringRedisTemplate.execute(RELEASE_LOCK_SCRIPT, List.of(REDIS_LOCK_PREFIX + lockKey), token);
            } catch (Exception e) {
                log.debug("Redis consolidation lock release skipped: {}", e.getMessage());
            }
        }
    }

    @Value("${app.brain.consolidation.enabled:true}")
    private boolean consolidationEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    public BrainConsolidationService(
            PersonalBrainModelRepository modelRepository,
            BrainConsolidationStateRepository stateRepository,
            MemorySegmentRepository segmentRepository,
            MemoryRepository memoryRepository,
            MemoryOutcomeRepository outcomeRepository,
            MemoryRelationshipRepository relationshipRepository,
            EnvelopeCryptoService cryptoService,
            GeminiService geminiService,
            ObjectMapper objectMapper,
            org.springframework.jdbc.core.JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto) {
        this.modelRepository = modelRepository;
        this.stateRepository = stateRepository;
        this.segmentRepository = segmentRepository;
        this.memoryRepository = memoryRepository;
        this.outcomeRepository = outcomeRepository;
        this.relationshipRepository = relationshipRepository;
        this.cryptoService = cryptoService;
        this.geminiService = geminiService;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.fieldCrypto = fieldCrypto;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.readTxTemplate = new TransactionTemplate(transactionManager);
        this.readTxTemplate.setReadOnly(true);
    }

    public BrainConsolidationService(
            PersonalBrainModelRepository modelRepository,
            BrainConsolidationStateRepository stateRepository,
            MemorySegmentRepository segmentRepository,
            MemoryRepository memoryRepository,
            MemoryOutcomeRepository outcomeRepository,
            MemoryRelationshipRepository relationshipRepository,
            EnvelopeCryptoService cryptoService,
            GeminiService geminiService,
            ObjectMapper objectMapper,
            org.springframework.jdbc.core.JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager) {
        this(modelRepository, stateRepository, segmentRepository, memoryRepository, outcomeRepository,
                relationshipRepository, cryptoService, geminiService, objectMapper, jdbcTemplate, transactionManager, null);
    }

    public static String scopeKeyFor(Long segmentId) {
        return segmentId == null ? "GLOBAL" : "SEG:" + segmentId;
    }

    public BrainViewResponse getCurrentBrain(String userId, Long segmentId) {
        String scopeKey = validateAndResolveScope(userId, segmentId);
        DecryptedSnapshot snap = getCurrentSnapshot(userId, segmentId, scopeKey);
        BrainConsolidationState state = readTxTemplate.execute(s ->
                stateRepository.findByUserIdAndScopeKey(userId, scopeKey).orElse(null));
        long totalMemories = countMemories(userId, segmentId);
        long pendingDelta = countPendingMemories(userId, segmentId, state != null ? state.getLastSourceMemoryId() : 0L);

        return new BrainViewResponse(
                scopeKey,
                segmentId,
                snap.version(),
                snap.keyVersion(),
                EnvelopeCryptoService.ALGORITHM,
                snap.deltaSummary(),
                snap.sourceMemoryCount(),
                totalMemories,
                pendingDelta,
                snap.createdAt(),
                state != null ? state.getStatus() : "IDLE",
                state != null ? state.getLastConsolidatedAt() : null,
                state != null ? state.getTotalConsolidations() : 0,
                state != null ? state.getLastDeltaOps() : 0,
                snap.payload());
    }

    public List<PersonalBrainModelRepository.VersionSummaryView> listVersions(String userId, Long segmentId) {
        String scopeKey = validateAndResolveScope(userId, segmentId);
        List<PersonalBrainModelRepository.VersionSummaryView> detached = readTxTemplate.execute(s -> {
            List<PersonalBrainModelRepository.VersionSummaryView> rows = modelRepository.findVersionSummaries(userId, scopeKey);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            return rows.stream()
                    .map(v -> (PersonalBrainModelRepository.VersionSummaryView) new VersionSummarySnapshot(
                            v.getVersion(),
                            v.getScopeKey(),
                            decryptSummary(userId, v.getDeltaSummary()),
                            v.getSourceMemoryCount(),
                            v.getKeyVersion(),
                            v.isCurrent(),
                            v.getCreatedAt()))
                    .toList();
        });
        return detached == null ? List.of() : detached;
    }

    private record VersionSummarySnapshot(
            int version,
            String scopeKey,
            String deltaSummary,
            int sourceMemoryCount,
            int keyVersion,
            boolean current,
            Instant createdAt) implements PersonalBrainModelRepository.VersionSummaryView {
        @Override public int getVersion() { return version; }
        @Override public String getScopeKey() { return scopeKey; }
        @Override public String getDeltaSummary() { return deltaSummary; }
        @Override public int getSourceMemoryCount() { return sourceMemoryCount; }
        @Override public int getKeyVersion() { return keyVersion; }
        @Override public boolean isCurrent() { return current; }
        @Override public Instant getCreatedAt() { return createdAt; }
    }

    public BrainViewResponse getVersion(String userId, Long segmentId, int version) {
        String scopeKey = validateAndResolveScope(userId, segmentId);
        PersonalBrainModel row = readTxTemplate.execute(s ->
                modelRepository.findByUserIdAndScopeKeyAndVersion(userId, scopeKey, version)
                        .orElseThrow(() -> new ResourceNotFoundException("Brain model version v" + version + " not found")));
        BrainModelPayload payload = decryptModel(row);
        long totalMemories = countMemories(userId, segmentId);
        return new BrainViewResponse(
                scopeKey,
                segmentId,
                row.getVersion(),
                row.getKeyVersion(),
                EnvelopeCryptoService.ALGORITHM,
                decryptSummary(userId, row.getDeltaSummary()),
                row.getSourceMemoryCount(),
                totalMemories,
                0L,
                row.getCreatedAt(),
                "SNAPSHOT",
                row.getCreatedAt(),
                0,
                0,
                payload);
    }

    /**
     * Sub-millisecond L1-cached prompt block for Ask AI & Mirror Mode.
     */
    public String getCompactPromptBlock(String userId, String personaMode, Long segmentId) {
        try {
            String scopeKey = scopeKeyFor(segmentId);
            DecryptedSnapshot snap = getCurrentSnapshot(userId, segmentId, scopeKey);
            if (snap.version() == 0 && "STANDARD".equalsIgnoreCase(personaMode)) {
                return "";
            }
            return snap.payload().toCompactPromptBlock(personaMode);
        } catch (Exception e) {
            log.debug("Fail-open brain prompt block skipped for user={}: {}", userId, e.getMessage());
            return "";
        }
    }

    public Map<String, Object> exportEncryptedBrain(String userId, Long segmentId, String passphrase) {
        String scopeKey = validateAndResolveScope(userId, segmentId);
        DecryptedSnapshot snap = getCurrentSnapshot(userId, segmentId, scopeKey);
        try {
            Map<String, Object> bundle = new LinkedHashMap<>();
            bundle.put("schema", "dme.brain-model.v1");
            bundle.put("scopeKey", scopeKey);
            bundle.put("version", snap.version());
            bundle.put("exportedAt", Instant.now().toString());
            bundle.put("model", snap.payload());
            byte[] json = objectMapper.writeValueAsBytes(bundle);
            return cryptoService.exportWithPassphrase(json, passphrase);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to export encrypted brain model", e);
        }
    }

    /**
     * Executes O(delta) incremental consolidation outside any long-running DB transaction.
     */
    public BrainConsolidationResult consolidate(String userId, Long segmentId, boolean force) {
        String scopeKey = validateAndResolveScope(userId, segmentId);
        String lockKey = userId + ":" + scopeKey;
        String lockToken = tryAcquireScopeLock(lockKey);
        if (lockToken == null) {
            throw new IllegalStateException("Brain model consolidation is already running for this scope.");
        }

        try {
            // Stage 1: Short read transaction to load snapshot + unseen delta memories
            ConsolidationContext ctx = readTxTemplate.execute(status -> loadConsolidationContext(userId, segmentId, scopeKey, force));
            if (ctx == null || ctx.deltaMemories.isEmpty()) {
                return new BrainConsolidationResult(
                        ctx != null ? ctx.currentVersion : 0,
                        0,
                        false,
                        "Already up to date — no new memories since the last evolution.");
            }

            // Stage 2: Call Gemini outside any DB transaction (prevents HikariCP starvation)
            String currentSummary = buildCompactModelSummary(ctx.currentPayload);
            String deltaText = buildDeltaMemoriesPrompt(ctx.deltaMemories, ctx.outcomesByMemory);
            GeminiService.BrainConsolidationPlan plan = geminiService.consolidateBrainModel(
                    userId,
                    ctx.scopeName,
                    ctx.outcomeLens,
                    currentSummary,
                    deltaText);

            if (!plan.success()) {
                markStateError(userId, scopeKey, "AI consolidation unavailable; will retry on next run.");
                return new BrainConsolidationResult(
                        ctx.currentVersion,
                        0,
                        false,
                        "AI service temporarily unavailable — your existing encrypted brain model is unchanged.");
            }

            // Stage 3: Pure-Java atomic bi-temporal merge + deterministic calibration
            Set<Long> validDeltaIds = ctx.deltaMemories.stream().map(DeltaMemorySnapshot::id).collect(Collectors.toSet());
            BrainModelPayload nextPayload = deepCopy(ctx.currentPayload);
            int opsApplied = applyConsolidationPlan(nextPayload, plan, validDeltaIds, Instant.now().toString());
            BrainModelPayload.CalibrationMetrics metrics = buildCalibration(
                    ctx.totalMemoryCount, ctx.edgeCount, ctx.deltaMemories, ctx.outcomesByMemory, opsApplied, nextPayload);
            nextPayload.setCalibration(metrics);

            int nextVersion = ctx.currentVersion + 1;
            long maxMemoryId = ctx.deltaMemories.stream().mapToLong(DeltaMemorySnapshot::id).max().orElse(ctx.lastSourceMemoryId);
            long newLastId = Math.max(ctx.lastSourceMemoryId, maxMemoryId);

            byte[] plaintext;
            try {
                plaintext = objectMapper.writeValueAsBytes(nextPayload);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to serialize BrainModelPayload", e);
            }

            // Stage 4: Encrypt with per-user UMK -> HKDF-SHA256 DEK -> AES-256-GCM + AAD binding
            EnvelopeCryptoService.EncryptedBlob encrypted = cryptoService.encrypt(userId, scopeKey, nextVersion, plaintext);
            Arrays.fill(plaintext, (byte) 0);

            String summaryText = (plan.deltaSummary() != null && !plan.deltaSummary().isBlank())
                    ? plan.deltaSummary()
                    : "Evolved from " + ctx.deltaMemories.size() + " memories (" + opsApplied + " atomic ops).";

            if (fieldCrypto == null || userId == null || userId.isBlank()) {
                throw new IllegalStateException("Field encryption service is required to persist brain model delta summary.");
            }
            String storedSummary = fieldCrypto.encrypt(userId, "brain:summary", summaryText);
            if (storedSummary == null || !com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.isEncrypted(storedSummary)) {
                throw new IllegalStateException("Failed to encrypt brain model delta summary.");
            }

            // Stage 5: Short write transaction to commit immutable vN snapshot + state
            PersonalBrainModel saved = txTemplate.execute(status -> {
                modelRepository.clearCurrentFlag(userId, scopeKey);
                PersonalBrainModel row = PersonalBrainModel.builder()
                        .userId(userId)
                        .segmentId(segmentId)
                        .scopeKey(scopeKey)
                        .version(nextVersion)
                        .ciphertext(encrypted.ciphertext())
                        .iv(encrypted.iv())
                        .hkdfSalt(encrypted.hkdfSalt())
                        .keyVersion(encrypted.keyVersion())
                        .current(true)
                        .deltaSummary(storedSummary)
                        .sourceMemoryCount(ctx.totalMemoryCount)
                        .lastSourceMemoryId(newLastId)
                        .build();
                PersonalBrainModel persisted = modelRepository.save(row);

                BrainConsolidationState st = stateRepository.findByUserIdAndScopeKey(userId, scopeKey)
                        .orElseGet(() -> BrainConsolidationState.builder()
                                .userId(userId)
                                .scopeKey(scopeKey)
                                .build());
                st.setLastSourceMemoryId(newLastId);
                st.setLastConsolidatedAt(Instant.now());
                st.setTotalConsolidations(st.getTotalConsolidations() + 1);
                st.setLastDeltaOps(opsApplied);
                st.setStatus("IDLE");
                st.setLastError(null);
                stateRepository.save(st);
                return persisted;
            });

            // Stage 6: Refresh L1 cache + invalidate Ask AI caches so Mirror Mode reflects vN immediately
            snapshotCache.put(cacheKey(userId, scopeKey), new DecryptedSnapshot(
                    saved.getVersion(),
                    saved.getKeyVersion(),
                    summaryText,
                    saved.getSourceMemoryCount(),
                    saved.getCreatedAt(),
                    nextPayload));
            try {
                geminiService.invalidateUserAnswers(userId);
            } catch (Exception ignored) {
            }

            log.info("Brain Model evolved user={} scope={} v{} ops={} deltaMemories={}",
                    userId, scopeKey, nextVersion, opsApplied, ctx.deltaMemories.size());

            return new BrainConsolidationResult(nextVersion, opsApplied, true, summaryText);
        } finally {
            releaseScopeLock(lockKey, lockToken);
        }
    }

    /**
     * Pure-Java atomic bi-temporal merger (extracted for deterministic unit testing).
     */
    public int applyConsolidationPlan(
            BrainModelPayload target,
            GeminiService.BrainConsolidationPlan plan,
            Set<Long> validDeltaIds,
            String nowIso) {
        int opsApplied = 0;

        if (plan.styleSignature() != null
                && plan.styleSignature().getSummary() != null
                && !plan.styleSignature().getSummary().isBlank()) {
            target.setStyleSignature(plan.styleSignature());
            addChangelog(target, "UPDATE", "STYLE", "Refined reasoning & communication style signature", List.of(), nowIso);
        }

        if (plan.ops() != null) {
            for (GeminiService.AtomicBrainOp op : plan.ops()) {
                String action = op.op() == null ? "NOOP" : op.op().toUpperCase();
                if ("NOOP".equals(action) || op.statement() == null || op.statement().isBlank()) {
                    continue;
                }
                List<MemoryModelRef> listRef = List.of();
                List<BrainModelPayload.CognitiveItem> bucket = bucketForCategory(target, op.category());
                List<Long> safeReceipts = op.receiptIds() == null
                        ? List.of()
                        : op.receiptIds().stream()
                        .filter(validDeltaIds::contains)
                        .distinct()
                        .limit(8)
                        .toList();

                switch (action) {
                    case "ADD" -> {
                        boolean duplicate = bucket.stream()
                                .filter(i -> !"SUPERSEDED".equalsIgnoreCase(i.getStatus()))
                                .anyMatch(i -> i.getStatement() != null
                                        && i.getStatement().equalsIgnoreCase(op.statement().trim()));
                        if (duplicate) continue;

                        BrainModelPayload.CognitiveItem item = BrainModelPayload.CognitiveItem.builder()
                                .id(newItemId(op.category()))
                                .statement(op.statement().trim())
                                .polarity(normalizePolarity(op.polarity()))
                                .confidence(op.confidence())
                                .evidenceCount(Math.max(1, safeReceipts.size()))
                                .receiptIds(new ArrayList<>(safeReceipts))
                                .validAt(nowIso)
                                .status("ACTIVE")
                                .build();
                        bucket.add(0, item);
                        addChangelog(target, "ADD", op.category(), item.getStatement(), safeReceipts, nowIso);
                        opsApplied++;
                    }
                    case "UPDATE" -> {
                        Optional<BrainModelPayload.CognitiveItem> found = findById(bucket, op.targetId());
                        if (found.isEmpty()) continue;
                        BrainModelPayload.CognitiveItem item = found.get();
                        item.setStatement(op.statement().trim());
                        item.setConfidence(Math.min(0.99, Math.max(item.getConfidence(), op.confidence())));
                        item.setEvidenceCount(item.getEvidenceCount() + Math.max(1, safeReceipts.size()));
                        Set<Long> merged = new LinkedHashSet<>(item.getReceiptIds() != null ? item.getReceiptIds() : List.of());
                        merged.addAll(safeReceipts);
                        item.setReceiptIds(merged.stream().limit(12).collect(Collectors.toCollection(ArrayList::new)));
                        addChangelog(target, "UPDATE", op.category(), item.getStatement(), safeReceipts, nowIso);
                        opsApplied++;
                    }
                    case "SUPERSEDE" -> {
                        Optional<BrainModelPayload.CognitiveItem> found = findById(bucket, op.targetId());
                        String newId = newItemId(op.category());
                        BrainModelPayload.CognitiveItem replacement = BrainModelPayload.CognitiveItem.builder()
                                .id(newId)
                                .statement(op.statement().trim())
                                .polarity(normalizePolarity(op.polarity()))
                                .confidence(op.confidence())
                                .evidenceCount(Math.max(1, safeReceipts.size()))
                                .receiptIds(new ArrayList<>(safeReceipts))
                                .validAt(nowIso)
                                .status("ACTIVE")
                                .build();
                        if (found.isPresent()) {
                            BrainModelPayload.CognitiveItem old = found.get();
                            old.setStatus("SUPERSEDED");
                            old.setInvalidAt(nowIso);
                            old.setSupersededById(newId);
                        }
                        bucket.add(0, replacement);
                        addChangelog(target, "SUPERSEDE", op.category(), replacement.getStatement(), safeReceipts, nowIso);
                        opsApplied++;
                    }
                    default -> {
                    }
                }
                // keep compiler happy
                if (!listRef.isEmpty()) log.trace("unused");
            }
        }

        boundBucket(target.getPrinciples(), MAX_ACTIVE_PRINCIPLES);
        boundBucket(target.getHabits(), MAX_ACTIVE_HABITS);
        boundBucket(target.getBiases(), MAX_ACTIVE_BIASES);
        boundBucket(target.getBlindSpots(), MAX_ACTIVE_BLIND_SPOTS);
        if (target.getChangelog().size() > MAX_CHANGELOG_ENTRIES) {
            target.setChangelog(new ArrayList<>(target.getChangelog().subList(0, MAX_CHANGELOG_ENTRIES)));
        }
        return opsApplied;
    }

    /**
     * Gentle background Sleep-Time Compute sweep (runs every 15 min when enabled).
     * Never blocks user requests; only touches users who have unseen memories.
     */
    @Scheduled(
            initialDelay = 180_000L,
            fixedDelayString = "${app.brain.consolidation.interval-ms:900000}")
    public void scheduledSleepTimeSweep() {
        if (!consolidationEnabled) return;
        try {
            List<String> activeUsers = readTxTemplate.execute(s -> memoryRepository.findDistinctActiveUserIds());
            if (activeUsers == null || activeUsers.isEmpty()) return;

            int processed = 0;
            for (String userId : activeUsers) {
                if (processed >= 5) break;
                try {
                    BrainConsolidationState st = readTxTemplate.execute(s ->
                            stateRepository.findByUserIdAndScopeKey(userId, "GLOBAL").orElse(null));
                    long lastId = st != null ? st.getLastSourceMemoryId() : 0L;
                    long pending = countPendingMemories(userId, null, lastId);
                    if (pending >= 3 || (st == null && countMemories(userId, null) >= 3)) {
                        consolidate(userId, null, false);
                        processed++;
                    }
                } catch (Exception e) {
                    log.debug("Sleep-time sweep skipped user={}: {}", userId, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("Sleep-time brain consolidation sweep skipped: {}", e.getMessage());
        }
    }

    // ==================== Memory Segments ("Cognitive Rooms") ====================

    @Transactional(readOnly = true)
    public List<SegmentResponse> listSegments(String userId) {
        List<MemorySegment> segments = segmentRepository.findByUserIdOrderByIsDefaultDescCreatedAtAsc(userId);
        if (segments.isEmpty()) {
            return List.of();
        }
        Map<Long, Long> counts = new HashMap<>();
        jdbcTemplate.query(
                "SELECT segment_id, COUNT(*) AS cnt FROM memories " +
                        "WHERE user_id = ? AND archived = FALSE AND segment_id IS NOT NULL " +
                        "GROUP BY segment_id",
                rs -> {
                    counts.put(rs.getLong("segment_id"), rs.getLong("cnt"));
                },
                userId);
        return segments.stream()
                .map(seg -> toSegmentResponse(seg, counts.getOrDefault(seg.getId(), 0L)))
                .toList();
    }

    @Transactional
    public SegmentResponse createSegment(String userId, SegmentRequest req) {
        if (req.name() == null || req.name().isBlank()) {
            throw new IllegalArgumentException("Segment name is required");
        }
        String slug = toSlug(req.name());
        String uniqueSlug = slug;
        int suffix = 2;
        while (segmentRepository.findByUserIdAndSlug(userId, uniqueSlug).isPresent()) {
            uniqueSlug = slug + "-" + suffix++;
        }

        MemorySegment saved = segmentRepository.save(MemorySegment.builder()
                .userId(userId)
                .name(req.name().trim())
                .slug(uniqueSlug)
                .icon(req.icon() != null && !req.icon().isBlank() ? req.icon().trim() : "layers")
                .color(req.color() != null && !req.color().isBlank() ? req.color().trim() : "#6366f1")
                .outcomeLens(req.outcomeLens() != null && !req.outcomeLens().isBlank()
                        ? req.outcomeLens().trim()
                        : "Usefulness & real-world impact")
                .decayDays(req.decayDays() != null && req.decayDays() > 0 ? Math.min(3650, req.decayDays()) : 90)
                .privacyLevel(normalizePrivacy(req.privacyLevel()))
                .isDefault(Boolean.TRUE.equals(req.isDefault()))
                .build());

        return toSegmentResponse(saved, 0L);
    }

    @Transactional
    public SegmentResponse updateSegment(String userId, Long segmentId, SegmentRequest req) {
        MemorySegment seg = segmentRepository.findByIdAndUserId(segmentId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Segment not found"));
        if (req.name() != null && !req.name().isBlank()) seg.setName(req.name().trim());
        if (req.icon() != null && !req.icon().isBlank()) seg.setIcon(req.icon().trim());
        if (req.color() != null && !req.color().isBlank()) seg.setColor(req.color().trim());
        if (req.outcomeLens() != null && !req.outcomeLens().isBlank()) seg.setOutcomeLens(req.outcomeLens().trim());
        if (req.decayDays() != null && req.decayDays() > 0) seg.setDecayDays(Math.min(3650, req.decayDays()));
        if (req.privacyLevel() != null && !req.privacyLevel().isBlank()) seg.setPrivacyLevel(normalizePrivacy(req.privacyLevel()));
        MemorySegment saved = segmentRepository.save(seg);
        long count = memoryRepository.countByUserIdAndSegmentIdAndArchivedFalse(userId, saved.getId());
        return toSegmentResponse(saved, count);
    }

    @Transactional
    public void deleteSegment(String userId, Long segmentId) {
        MemorySegment seg = segmentRepository.findByIdAndUserId(segmentId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Segment not found"));
        String scopeKey = scopeKeyFor(segmentId);
        memoryRepository.clearSegmentAssignment(userId, segmentId);
        stateRepository.findByUserIdAndScopeKey(userId, scopeKey).ifPresent(stateRepository::delete);
        segmentRepository.delete(seg);
        snapshotCache.invalidate(cacheKey(userId, scopeKey));
    }

    public void validateSegmentOwnership(String userId, Long segmentId) {
        if (segmentId == null) return;
        segmentRepository.findByIdAndUserId(segmentId, userId)
                .orElseThrow(() -> new AccessDeniedException("Memory segment not found or access denied"));
    }

    /**
     * Deletes all encrypted brain models, consolidation state, segments, L1 cache,
     * and permanently crypto-shreds the user's wrapped UMK.
     */
    @Transactional
    public void cleanupUserBrainData(String userId) {
        stateRepository.deleteByUserId(userId);
        modelRepository.deleteByUserId(userId);
        modelRepository.flush();
        segmentRepository.deleteByUserId(userId);
        segmentRepository.flush();
        snapshotCache.asMap().keySet().removeIf(k -> k.startsWith(userId + ":"));
        cryptoService.shredUserKey(userId);
    }

    // ==================== Helpers ====================

    private DecryptedSnapshot getCurrentSnapshot(String userId, Long segmentId, String scopeKey) {
        String key = cacheKey(userId, scopeKey);
        DecryptedSnapshot cached = snapshotCache.getIfPresent(key);
        if (cached != null) return cached;

        boolean[] cacheable = {true};
        DecryptedSnapshot loaded = readTxTemplate.execute(s ->
                modelRepository.findFirstByUserIdAndScopeKeyAndCurrentTrueOrderByVersionDesc(userId, scopeKey)
                        .map(row -> {
                            String rawSummary = row.getDeltaSummary();
                            String summary = decryptSummary(userId, rawSummary);
                            if (com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.isEncrypted(rawSummary)
                                    && (summary == null || summary.isEmpty())) {
                                log.warn("Encrypted brain delta_summary failed to decrypt for user={} scope={} v{}; skipping L1 cache",
                                        userId, scopeKey, row.getVersion());
                                cacheable[0] = false;
                            }
                            return new DecryptedSnapshot(
                                    row.getVersion(),
                                    row.getKeyVersion(),
                                    summary,
                                    row.getSourceMemoryCount(),
                                    row.getCreatedAt(),
                                    decryptModel(row));
                        })
                        .orElseGet(() -> new DecryptedSnapshot(
                                0, 1, "Not evolved yet — click Evolve Brain Now to compile your first encrypted version.",
                                0, null, BrainModelPayload.empty())));

        if (cacheable[0]) {
            snapshotCache.put(key, loaded);
        }
        return loaded;
    }

    private String decryptSummary(String userId, String raw) {
        if (raw == null) return null;
        if (fieldCrypto == null) {
            if (com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.isEncrypted(raw)) {
                throw new IllegalStateException("Field encryption service is required to decrypt brain model delta summary.");
            }
            return raw;
        }
        return fieldCrypto.decrypt(userId, "brain:summary", raw);
    }

    private BrainModelPayload decryptModel(PersonalBrainModel row) {
        try {
            byte[] plaintext = cryptoService.decrypt(
                    row.getUserId(),
                    row.getScopeKey(),
                    row.getVersion(),
                    new EnvelopeCryptoService.EncryptedBlob(
                            row.getCiphertext(),
                            row.getIv(),
                            row.getHkdfSalt(),
                            row.getKeyVersion()));
            try {
                return objectMapper.readValue(plaintext, BrainModelPayload.class);
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to decrypt Personal Brain Model v" + row.getVersion(), e);
        }
    }

    private ConsolidationContext loadConsolidationContext(String userId, Long segmentId, String scopeKey, boolean force) {
        PersonalBrainModel currentRow = modelRepository
                .findFirstByUserIdAndScopeKeyAndCurrentTrueOrderByVersionDesc(userId, scopeKey)
                .orElse(null);
        int currentVersion = currentRow != null ? currentRow.getVersion() : 0;
        BrainModelPayload currentPayload = currentRow != null ? decryptModel(currentRow) : BrainModelPayload.empty();

        BrainConsolidationState st = stateRepository.findByUserIdAndScopeKey(userId, scopeKey).orElse(null);
        long lastId = (st != null && !force) ? st.getLastSourceMemoryId() : 0L;

        String scopeName = "Global Second Brain";
        String outcomeLens = "Usefulness, clarity, & real-world outcomes";
        if (segmentId != null) {
            MemorySegment seg = segmentRepository.findByIdAndUserId(segmentId, userId)
                    .orElseThrow(() -> new ResourceNotFoundException("Memory segment not found"));
            scopeName = seg.getName();
            outcomeLens = seg.getOutcomeLens();
        }

        int totalCount = (int) countMemories(userId, segmentId);
        List<Memory> delta = null;
        if (lastId == 0L && totalCount <= INITIAL_SEED_LIMIT) {
            delta = segmentId == null
                    ? memoryRepository.findByUserIdAndArchivedFalseOrderByImportanceScoreDescCreatedAtDesc(
                    userId, PageRequest.of(0, INITIAL_SEED_LIMIT + 1))
                    : memoryRepository.findByUserIdAndSegmentIdAndArchivedFalseOrderByImportanceScoreDescCreatedAtDesc(
                    userId, segmentId, PageRequest.of(0, INITIAL_SEED_LIMIT + 1));
            if (delta.size() > INITIAL_SEED_LIMIT) {
                delta = null;
            }
        }
        if (delta == null) {
            delta = segmentId == null
                    ? memoryRepository.findByUserIdAndArchivedFalseAndIdGreaterThanOrderByIdAsc(
                    userId, lastId, PageRequest.of(0, MAX_DELTA_BATCH))
                    : memoryRepository.findByUserIdAndSegmentIdAndArchivedFalseAndIdGreaterThanOrderByIdAsc(
                    userId, segmentId, lastId, PageRequest.of(0, MAX_DELTA_BATCH));
        }
        Integer edgeCountObj = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM memory_relationships r " +
                        "JOIN memories ms ON ms.id = r.source_memory_id " +
                        "JOIN memories mt ON mt.id = r.target_memory_id " +
                        "WHERE ms.user_id = ? AND mt.user_id = ? AND ms.archived = FALSE AND mt.archived = FALSE",
                Integer.class,
                userId, userId);
        int edgeCount = edgeCountObj != null ? edgeCountObj : 0;

        Map<Long, List<OutcomeSnapshot>> outcomesByMemory = new HashMap<>();
        if (!delta.isEmpty()) {
            List<Long> ids = delta.stream().map(Memory::getId).toList();
            for (MemoryOutcome o : outcomeRepository.findByMemoryIdIn(ids)) {
                String rawSum = o.getOutcomeSummary();
                String sum = fieldCrypto != null
                        ? fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_OUT_SUMMARY, rawSum)
                        : rawSum;
                outcomesByMemory.computeIfAbsent(o.getMemory().getId(), k -> new ArrayList<>())
                        .add(new OutcomeSnapshot(o.getSatisfactionScore(), sum));
            }
        }

        List<DeltaMemorySnapshot> deltaSnapshots = delta.stream()
                .map(m -> {
                    String t = fieldCrypto != null
                            ? fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, m.getTitle())
                            : m.getTitle();
                    String c = fieldCrypto != null
                            ? fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, m.getContent())
                            : m.getContent();
                    return new DeltaMemorySnapshot(
                            m.getId(),
                            t,
                            c,
                            m.getImportanceScore(),
                            m.getTopics() == null ? List.of() : m.getTopics().stream().map(Topic::getName).sorted().toList());
                })
                .toList();

        return new ConsolidationContext(
                scopeName, outcomeLens, currentVersion, currentPayload,
                lastId,
                deltaSnapshots, outcomesByMemory, totalCount, edgeCount);
    }

    private BrainModelPayload.CalibrationMetrics buildCalibration(
            int totalMemories,
            int edgeCount,
            List<DeltaMemorySnapshot> deltaMemories,
            Map<Long, List<OutcomeSnapshot>> outcomesByMemory,
            int opsApplied,
            BrainModelPayload payload) {
        double avgImp = deltaMemories.stream().mapToInt(DeltaMemorySnapshot::importanceScore).average().orElse(0.0);
        List<OutcomeSnapshot> allOutcomes = outcomesByMemory.values().stream().flatMap(List::stream).toList();
        double avgOut = allOutcomes.isEmpty()
                ? (payload.getCalibration() != null ? payload.getCalibration().getAvgOutcome() : 0.0)
                : allOutcomes.stream().mapToInt(OutcomeSnapshot::score).average().orElse(0.0);
        double highRatio = allOutcomes.isEmpty()
                ? (payload.getCalibration() != null ? payload.getCalibration().getHighOutcomeRatio() : 0.0)
                : (double) allOutcomes.stream().filter(o -> o.score() >= 4).count() / allOutcomes.size();

        Map<String, Long> tagFreq = deltaMemories.stream()
                .flatMap(m -> m.tags().stream())
                .collect(Collectors.groupingBy(t -> t, Collectors.counting()));
        String topDomain = tagFreq.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(payload.getCalibration() != null ? payload.getCalibration().getTopDomain() : "General");

        double density = totalMemories > 1
                ? Math.round((edgeCount / (double) totalMemories) * 100.0) / 100.0
                : 0.0;

        return BrainModelPayload.CalibrationMetrics.builder()
                .totalMemories(totalMemories)
                .avgImportance(Math.round(avgImp * 100.0) / 100.0)
                .avgOutcome(Math.round(avgOut * 100.0) / 100.0)
                .highOutcomeRatio(Math.round(highRatio * 100.0) / 100.0)
                .graphDensity(density)
                .topDomain(topDomain)
                .lastDeltaOps(opsApplied)
                .build();
    }

    private String buildCompactModelSummary(BrainModelPayload p) {
        StringBuilder sb = new StringBuilder();
        appendSummarySection(sb, "PRINCIPLE", p.getPrinciples());
        appendSummarySection(sb, "HABIT", p.getHabits());
        appendSummarySection(sb, "BIAS", p.getBiases());
        appendSummarySection(sb, "BLIND_SPOT", p.getBlindSpots());
        return sb.isEmpty() ? "(Empty — this is the initial v1 compilation.)" : sb.toString();
    }

    private void appendSummarySection(StringBuilder sb, String cat, List<BrainModelPayload.CognitiveItem> items) {
        if (items == null) return;
        items.stream()
                .filter(i -> !"SUPERSEDED".equalsIgnoreCase(i.getStatus()))
                .forEach(i -> sb.append("[").append(cat).append(" id=").append(i.getId())
                        .append(" conf=").append(String.format(Locale.US, "%.2f", i.getConfidence()))
                        .append("] ").append(i.getStatement()).append("\n"));
    }

    private String buildDeltaMemoriesPrompt(List<DeltaMemorySnapshot> delta, Map<Long, List<OutcomeSnapshot>> outcomes) {
        StringBuilder sb = new StringBuilder();
        for (DeltaMemorySnapshot m : delta) {
            String tags = m.tags().isEmpty()
                    ? ""
                    : " | tags=" + String.join(",", m.tags());
            List<OutcomeSnapshot> mo = outcomes.getOrDefault(m.id(), List.of());
            String outcomeStr = mo.isEmpty()
                    ? ""
                    : " | outcomes=" + mo.stream()
                    .map(o -> o.score() + "/5" + (o.summary() != null ? ":" + o.summary() : ""))
                    .collect(Collectors.joining("; "));
            String content = m.content() == null ? "" : m.content().replaceAll("\\s+", " ").trim();
            if (content.length() > 550) content = content.substring(0, 550) + "...";

            sb.append("#").append(m.id())
                    .append(" [imp=").append(m.importanceScore()).append("/10").append(tags).append(outcomeStr).append("] ")
                    .append(m.title()).append(": ").append(content).append("\n");
        }
        return sb.toString();
    }

    private void markStateError(String userId, String scopeKey, String message) {
        txTemplate.executeWithoutResult(status -> {
            BrainConsolidationState st = stateRepository.findByUserIdAndScopeKey(userId, scopeKey)
                    .orElseGet(() -> BrainConsolidationState.builder().userId(userId).scopeKey(scopeKey).build());
            st.setStatus("ERROR");
            st.setLastError(message);
            stateRepository.save(st);
        });
    }

    private String validateAndResolveScope(String userId, Long segmentId) {
        if (segmentId != null) {
            validateSegmentOwnership(userId, segmentId);
        }
        return scopeKeyFor(segmentId);
    }

    private long countMemories(String userId, Long segmentId) {
        Long count = readTxTemplate.execute(s ->
                segmentId == null
                        ? memoryRepository.countByUserIdAndArchivedFalse(userId)
                        : memoryRepository.countByUserIdAndSegmentIdAndArchivedFalse(userId, segmentId));
        return count == null ? 0L : count;
    }

    private long countPendingMemories(String userId, Long segmentId, long lastId) {
        List<Memory> pending = readTxTemplate.execute(s ->
                segmentId == null
                        ? memoryRepository.findByUserIdAndArchivedFalseAndIdGreaterThanOrderByIdAsc(
                        userId, lastId, PageRequest.of(0, 50))
                        : memoryRepository.findByUserIdAndSegmentIdAndArchivedFalseAndIdGreaterThanOrderByIdAsc(
                        userId, segmentId, lastId, PageRequest.of(0, 50)));
        return pending == null ? 0L : pending.size();
    }

    private List<BrainModelPayload.CognitiveItem> bucketForCategory(BrainModelPayload target, String category) {
        return switch (category == null ? "PRINCIPLE" : category.toUpperCase()) {
            case "HABIT" -> target.getHabits();
            case "BIAS" -> target.getBiases();
            case "BLIND_SPOT" -> target.getBlindSpots();
            default -> target.getPrinciples();
        };
    }

    private Optional<BrainModelPayload.CognitiveItem> findById(List<BrainModelPayload.CognitiveItem> list, String id) {
        if (id == null || id.isBlank()) return Optional.empty();
        return list.stream().filter(i -> id.equals(i.getId())).findFirst();
    }

    private void boundBucket(List<BrainModelPayload.CognitiveItem> list, int maxActive) {
        List<BrainModelPayload.CognitiveItem> active = list.stream()
                .filter(i -> !"SUPERSEDED".equalsIgnoreCase(i.getStatus()))
                .sorted(Comparator.comparingDouble(BrainModelPayload.CognitiveItem::getConfidence).reversed())
                .limit(maxActive)
                .toList();
        List<BrainModelPayload.CognitiveItem> superseded = list.stream()
                .filter(i -> "SUPERSEDED".equalsIgnoreCase(i.getStatus()))
                .limit(MAX_SUPERSEDED_PER_LIST)
                .toList();
        list.clear();
        list.addAll(active);
        list.addAll(superseded);
    }

    private void addChangelog(BrainModelPayload target, String op, String category, String summary, List<Long> receipts, String ts) {
        target.getChangelog().add(0, BrainModelPayload.EvolutionOp.builder()
                .op(op)
                .category(category)
                .summary(summary)
                .receiptIds(new ArrayList<>(receipts))
                .timestamp(ts)
                .build());
    }

    private BrainModelPayload deepCopy(BrainModelPayload src) {
        try {
            return objectMapper.readValue(objectMapper.writeValueAsBytes(src), BrainModelPayload.class);
        } catch (Exception e) {
            return BrainModelPayload.empty();
        }
    }

    private String newItemId(String category) {
        String prefix = switch (category == null ? "PRINCIPLE" : category.toUpperCase()) {
            case "HABIT" -> "h";
            case "BIAS" -> "b";
            case "BLIND_SPOT" -> "s";
            default -> "p";
        };
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    private String normalizePolarity(String p) {
        if (p == null) return "NEUTRAL";
        return switch (p.toUpperCase()) {
            case "POSITIVE" -> "POSITIVE";
            case "FRICTION" -> "FRICTION";
            default -> "NEUTRAL";
        };
    }

    private String normalizePrivacy(String p) {
        if (p == null) return "PRIVATE";
        return switch (p.toUpperCase()) {
            case "INTERNAL" -> "INTERNAL";
            case "PUBLISHABLE" -> "PUBLISHABLE";
            default -> "PRIVATE";
        };
    }

    private String toSlug(String name) {
        String s = name.toLowerCase(Locale.ROOT).trim()
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return s.isEmpty() ? "room" : (s.length() > 60 ? s.substring(0, 60) : s);
    }

    private String cacheKey(String userId, String scopeKey) {
        return userId + ":" + scopeKey;
    }

    private SegmentResponse toSegmentResponse(MemorySegment seg, long memoryCount) {
        return new SegmentResponse(
                seg.getId(),
                seg.getName(),
                seg.getSlug(),
                seg.getIcon(),
                seg.getColor(),
                seg.getOutcomeLens(),
                seg.getDecayDays(),
                seg.getPrivacyLevel(),
                seg.isDefault(),
                memoryCount,
                seg.getCreatedAt(),
                seg.getUpdatedAt());
    }

    private record MemoryModelRef() {}

    private record DecryptedSnapshot(
            int version,
            int keyVersion,
            String deltaSummary,
            int sourceMemoryCount,
            Instant createdAt,
            BrainModelPayload payload) {}

    private record DeltaMemorySnapshot(long id, String title, String content, int importanceScore, List<String> tags) {}
    private record OutcomeSnapshot(int score, String summary) {}

    private record ConsolidationContext(
            String scopeName,
            String outcomeLens,
            int currentVersion,
            BrainModelPayload currentPayload,
            long lastSourceMemoryId,
            List<DeltaMemorySnapshot> deltaMemories,
            Map<Long, List<OutcomeSnapshot>> outcomesByMemory,
            int totalMemoryCount,
            int edgeCount) {}

    public record BrainViewResponse(
            String scopeKey,
            Long segmentId,
            int version,
            int keyVersion,
            String encryptionAlgorithm,
            String deltaSummary,
            int sourceMemoryCount,
            long totalMemoriesInScope,
            long pendingDeltaMemories,
            Instant lastEvolvedAt,
            String status,
            Instant lastConsolidatedAt,
            int totalConsolidations,
            int lastDeltaOps,
            BrainModelPayload model) {}

    public record BrainConsolidationResult(
            int version,
            int opsApplied,
            boolean evolved,
            String message) {}

    public record SegmentRequest(
            String name,
            String icon,
            String color,
            String outcomeLens,
            Integer decayDays,
            String privacyLevel,
            Boolean isDefault) {}

    public record SegmentResponse(
            Long id,
            String name,
            String slug,
            String icon,
            String color,
            String outcomeLens,
            int decayDays,
            String privacyLevel,
            boolean isDefault,
            long memoryCount,
            Instant createdAt,
            Instant updatedAt) {}
}
