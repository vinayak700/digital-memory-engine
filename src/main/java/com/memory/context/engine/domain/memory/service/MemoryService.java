package com.memory.context.engine.domain.memory.service;

import com.memory.context.engine.domain.audit.repository.AuditRepository;
import com.memory.context.engine.domain.common.exception.AccessDeniedException;
import com.memory.context.engine.domain.common.exception.InvalidMemoryStateException;
import com.memory.context.engine.domain.common.exception.ResourceNotFoundException;
import com.memory.context.engine.domain.intelligence.GeminiService;
import com.memory.context.engine.domain.intelligence.KeywordExtractionService;
import com.memory.context.engine.domain.memory.api.dto.CreateMemoryRequest;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.memory.api.dto.UpdateMemoryRequest;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.event.MemoryArchivedEvent;
import com.memory.context.engine.domain.memory.event.MemoryCreatedEvent;
import com.memory.context.engine.domain.memory.event.MemoryUpdatedEvent;
import com.memory.context.engine.domain.memory.mapper.MemoryMapper;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.media.repository.MemoryMediaRepository;
import com.memory.context.engine.domain.media.storage.MediaObjectStorageService;
import com.memory.context.engine.domain.relationship.repository.MemoryRelationshipRepository;
import com.memory.context.engine.domain.topic.entity.Topic;
import com.memory.context.engine.domain.topic.repository.TopicRepository;
import com.memory.context.engine.infrastructure.cache.CacheNames;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Service layer for Memory CRUD operations with strict multi-tenancy,
 * user-scoped fail-open caching, topic/tag syncing, and transactional outbox events.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryService {

    private final MemoryRepository memoryRepository;
    private final MemoryRelationshipRepository relationshipRepository;
    private final MemoryMediaRepository mediaRepository;
    private final MediaObjectStorageService mediaObjectStorageService;
    private final AuditRepository auditRepository;
    private final TopicRepository topicRepository;
    private final MemoryMapper memoryMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final KeywordExtractionService keywordExtractionService;
    private final com.memory.context.engine.infrastructure.cache.UserCacheEvictor userCacheEvictor;
    private final com.memory.context.engine.domain.brain.service.BrainConsolidationService brainService;
    private final com.memory.context.engine.domain.llm.UserLlmConnectionService llmConnectionService;
    private final com.memory.context.engine.domain.intelligence.AskThreadService askThreadService;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.memory.context.engine.domain.cognition.AdaptiveLearningService adaptiveLearningService;

    @Transactional
    public MemoryResponse createMemory(CreateMemoryRequest request) {
        String userId = currentUser();
        String plainTitle = request.getTitle().trim();
        String plainContent = request.getContent();
        log.info("Creating memory for user={}, titleLen={}, contentLen={}",
                userId, plainTitle.length(), plainContent == null ? 0 : plainContent.length());

        if (request.getSegmentId() != null) {
            brainService.validateSegmentOwnership(userId, request.getSegmentId());
        }

        Map<String, Object> context = request.getContext();
        if (context == null || context.isEmpty()) {
            context = keywordExtractionService.extractContextMetadata(plainTitle, plainContent);
        }

        var salience = com.memory.context.engine.domain.cognition.SalienceClassifier.classify(
                plainTitle, plainContent, request.getImportanceScore());

        Memory memory = Memory.builder()
                .userId(userId)
                .title(fieldCrypto.encrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, plainTitle))
                .content(fieldCrypto.encrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, plainContent))
                .importanceScore(request.getImportanceScore())
                .salienceType(salience.type().name())
                .salienceWeight(salience.weight())
                .searchTokens(fieldCrypto.computeBlindTokens(userId, plainTitle, plainContent))
                .context(fieldCrypto.encryptJsonMap(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT, context))
                .archived(false)
                .segmentId(request.getSegmentId())
                .validFrom(java.time.Instant.now())
                .topics(resolveTopics(userId, request.getTags()))
                .build();

        Memory saved = memoryRepository.save(memory);
        recordEntitiesQuietly(userId, context, request.getTags());

        eventPublisher.publishEvent(new MemoryCreatedEvent(
                saved.getId(),
                userId,
                "",
                saved.getImportanceScore()));

        evictUserCaches(userId, null);
        return memoryMapper.toResponse(saved);
    }

    @Transactional(readOnly = true)
    @Cacheable(value = CacheNames.MEMORIES, key = "'user:' + #root.target.currentUser() + ':id:' + #id")
    public MemoryResponse getMemory(Long id) {
        Memory memory = loadAndAuthorize(id);
        return memoryMapper.toResponse(memory);
    }

    @Transactional(readOnly = true)
    @Cacheable(
            value = CacheNames.MEMORY_LISTS,
            key = "'user:' + #root.target.currentUser() + ':p:' + #pageable.pageNumber + ':s:' + #pageable.pageSize + ':sort:' + #pageable.sort.toString()")
    public List<MemoryResponse> getActiveMemories(Pageable pageable) {
        String userId = currentUser();
        return new ArrayList<>(memoryRepository
                .findByUserIdAndArchivedFalse(userId, pageable)
                .map(memoryMapper::toResponse)
                .getContent());
    }

    public record CursorPage(
            List<MemoryResponse> items,
            String nextCursor,
            boolean hasMore
    ) {}

    /**
     * O(log N) Keyset / Cursor pagination — page 1 and page 100,000 execute in identical B-tree seek time
     * with zero OFFSET discard scan and zero COUNT(*) full scan.
     * Cursor format: "<epochMillis>:<id>"
     */
    @Transactional(readOnly = true)
    public CursorPage getActiveMemoriesCursor(String cursor, int size, Long segmentId) {
        return getActiveMemoriesCursor(cursor, size, segmentId, null, null);
    }

    @Transactional(readOnly = true)
    public CursorPage getActiveMemoriesCursor(String cursor, int size, Long segmentId, String tag, Integer minImportance) {
        String userId = currentUser();
        if (segmentId != null) {
            brainService.validateSegmentOwnership(userId, segmentId);
        }
        int safeSize = Math.max(1, Math.min(size, 100));
        int fetchLimit = safeSize + 1;

        java.time.Instant afterTime = null;
        Long afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            String[] parts = cursor.trim().split(":");
            if (parts.length != 2) {
                throw new IllegalArgumentException("Invalid cursor format");
            }
            try {
                long epochMicros = Long.parseLong(parts[0]);
                long secs = Math.floorDiv(epochMicros, 1_000_000L);
                long nanos = Math.floorMod(epochMicros, 1_000_000L) * 1_000L;
                afterTime = java.time.Instant.ofEpochSecond(secs, nanos);
                afterId = Long.parseLong(parts[1]);
                if (afterTime.isAfter(java.time.Instant.parse("3000-01-01T00:00:00Z"))
                        || afterTime.isBefore(java.time.Instant.parse("1970-01-01T00:00:00Z"))) {
                    throw new IllegalArgumentException("Invalid cursor timestamp range");
                }
            } catch (NumberFormatException | java.time.DateTimeException | ArithmeticException e) {
                throw new IllegalArgumentException("Invalid cursor format");
            }
        }

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT m.id FROM memories m WHERE m.user_id = ? AND m.archived = FALSE ");
        params.add(userId);

        if (segmentId != null) {
            sql.append("AND m.segment_id = ? ");
            params.add(segmentId);
        }
        if (minImportance != null && minImportance > 0) {
            sql.append("AND m.importance_score >= ? ");
            params.add(Math.min(10, minImportance));
        }
        if (tag != null && !tag.isBlank()) {
            String normTag = tag.trim().toLowerCase(Locale.ROOT).replaceAll("^#+", "");
            if (!normTag.isEmpty()) {
                sql.append("AND EXISTS (SELECT 1 FROM memory_topics mt JOIN topics t ON t.id = mt.topic_id " +
                        "WHERE mt.memory_id = m.id AND t.user_id = ? AND LOWER(t.name) = ?) ");
                params.add(userId);
                params.add(normTag);
            }
        }
        if (afterTime != null && afterId != null) {
            sql.append("AND (m.created_at, m.id) < (?, ?) ");
            params.add(java.sql.Timestamp.from(afterTime));
            params.add(afterId);
        }
        sql.append("ORDER BY m.created_at DESC, m.id DESC LIMIT ?");
        params.add(fetchLimit);

        List<Long> ids = jdbcTemplate.queryForList(sql.toString(), Long.class, params.toArray());
        boolean hasMore = ids.size() > safeSize;
        if (hasMore) {
            ids = ids.subList(0, safeSize);
        }
        if (ids.isEmpty()) {
            return new CursorPage(List.of(), null, false);
        }

        Map<Long, Memory> byId = new HashMap<>();
        for (Memory m : memoryRepository.findAllById(ids)) {
            byId.put(m.getId(), m);
        }
        List<MemoryResponse> items = new ArrayList<>(ids.size());
        Memory last = null;
        for (Long id : ids) {
            Memory m = byId.get(id);
            if (m != null) {
                items.add(memoryMapper.toResponse(m));
                last = m;
            }
        }
        String nextCursor = null;
        if (hasMore && last != null && last.getCreatedAt() != null) {
            long micros = last.getCreatedAt().getEpochSecond() * 1_000_000L
                    + last.getCreatedAt().getNano() / 1_000L;
            nextCursor = micros + ":" + last.getId();
        }
        return new CursorPage(items, nextCursor, hasMore);
    }

    @Transactional(readOnly = true)
    public List<MemoryResponse> getActiveMemories(Pageable pageable, Long segmentId) {
        if (segmentId == null) {
            return getActiveMemories(pageable);
        }
        String userId = currentUser();
        brainService.validateSegmentOwnership(userId, segmentId);
        return memoryRepository
                .findByUserIdAndSegmentIdAndArchivedFalse(userId, segmentId, pageable)
                .map(memoryMapper::toResponse)
                .getContent();
    }

    @Transactional
    public MemoryResponse updateMemory(Long id, UpdateMemoryRequest request) {
        String userId = currentUser();
        Memory memory = loadAndAuthorize(id);

        if (memory.isArchived()) {
            throw new InvalidMemoryStateException("Archived memory cannot be modified");
        }

        Set<String> updatedFields = new HashSet<>();
        boolean textChanged = false;

        String plainTitle = fieldCrypto.decrypt(userId,
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE,
                memory.getTitle());
        String plainContent = fieldCrypto.decrypt(userId,
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT,
                memory.getContent());
        Map<String, Object> decryptedCtx = fieldCrypto.decryptJsonMap(userId,
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT,
                memory.getContext());

        if (request.getTitle() != null) {
            plainTitle = request.getTitle().trim();
            memory.setTitle(fieldCrypto.encrypt(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE,
                    plainTitle));
            updatedFields.add("title");
            textChanged = true;
        }
        if (request.getContent() != null) {
            plainContent = request.getContent();
            memory.setContent(fieldCrypto.encrypt(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT,
                    plainContent));
            updatedFields.add("content");
            textChanged = true;
        }
        if (request.getImportanceScore() != null) {
            memory.setImportanceScore(request.getImportanceScore());
            updatedFields.add("importanceScore");
        }
        Map<String, Object> mergedContext = decryptedCtx != null
                ? new LinkedHashMap<>(decryptedCtx)
                : new LinkedHashMap<>();
        boolean contextModified = false;

        if (request.getContext() != null) {
            // Preserve server-managed attachments unless explicitly provided
            Object existingAttachments = mergedContext.get("attachments");
            mergedContext.putAll(request.getContext());
            if (!request.getContext().containsKey("attachments") && existingAttachments != null) {
                mergedContext.put("attachments", existingAttachments);
            }
            contextModified = true;
        }
        if (textChanged) {
            Map<String, Object> keywords = keywordExtractionService.extractContextMetadata(
                    plainTitle, plainContent);
            if (keywords != null) {
                mergedContext.putAll(keywords);
                contextModified = true;
            }
            memory.setSearchTokens(fieldCrypto.computeBlindTokens(userId, plainTitle, plainContent));
        }
        if (contextModified) {
            memory.setContext(fieldCrypto.encryptJsonMap(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT,
                    mergedContext));
            updatedFields.add("context");
        }
        if (request.getTags() != null) {
            memory.getTopics().clear();
            memory.getTopics().addAll(resolveTopics(userId, request.getTags()));
            updatedFields.add("tags");
        }
        if (Boolean.TRUE.equals(request.getClearSegment())) {
            memory.setSegmentId(null);
            updatedFields.add("segmentId");
        } else if (request.getSegmentId() != null) {
            brainService.validateSegmentOwnership(userId, request.getSegmentId());
            memory.setSegmentId(request.getSegmentId());
            updatedFields.add("segmentId");
        }

        if (textChanged || request.getImportanceScore() != null) {
            var salience = com.memory.context.engine.domain.cognition.SalienceClassifier.classify(
                    plainTitle, plainContent, memory.getImportanceScore());
            memory.setSalienceType(salience.type().name());
            memory.setSalienceWeight(salience.weight());
        }

        Memory saved = memoryRepository.save(memory);
        if (contextModified || request.getTags() != null) {
            recordEntitiesQuietly(userId, mergedContext, request.getTags());
        }

        eventPublisher.publishEvent(new MemoryUpdatedEvent(id, userId, updatedFields));

        evictUserCaches(userId, id);
        return memoryMapper.toResponse(saved);
    }

    @Transactional
    public void archiveMemory(Long id) {
        String userId = currentUser();
        Memory memory = loadAndAuthorize(id);

        if (memory.isArchived()) {
            return;
        }

        memory.setArchived(true);
        memoryRepository.save(memory);

        eventPublisher.publishEvent(new MemoryArchivedEvent(id, userId));

        evictUserCaches(userId, id);
    }

    @Transactional
    public void cleanupUserData(String userId) {
        log.info("Cleaning up all data for user={}", userId);

        // Zero-heap DB-side deletes so account deletion never OOMs even at 100k+ memories/user
        jdbcTemplate.update(
                "DELETE FROM memory_relationships WHERE source_memory_id IN (SELECT id FROM memories WHERE user_id = ?) " +
                        "OR target_memory_id IN (SELECT id FROM memories WHERE user_id = ?)",
                userId, userId);
        jdbcTemplate.update(
                "DELETE FROM memory_outcomes WHERE memory_id IN (SELECT id FROM memories WHERE user_id = ?)",
                userId);
        jdbcTemplate.update(
                "DELETE FROM memory_topics WHERE memory_id IN (SELECT id FROM memories WHERE user_id = ?)",
                userId);

        List<String> r2Keys = mediaRepository.findR2ObjectKeysByUserId(userId);
        mediaRepository.deleteByUserId(userId);
        mediaRepository.flush();
        memoryRepository.deleteByUserId(userId);
        memoryRepository.flush();
        // Delete encrypted LLM keys, brain models, segments, state, ask threads, and crypto-shred the user's master key
        llmConnectionService.cleanupUserData(userId);
        brainService.cleanupUserBrainData(userId);
        askThreadService.cleanupUserData(userId);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM reminders WHERE user_id = ?", userId);
        if (adaptiveLearningService != null) {
            adaptiveLearningService.cleanupUserData(userId);
        } else {
            jdbcTemplate.update("DELETE FROM memory_signal_events WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM entity_aliases WHERE user_id = ?", userId);
        }
        topicRepository.deleteByUserId(userId);
        auditRepository.deleteByUserId(userId);

        if (!r2Keys.isEmpty()) {
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                mediaObjectStorageService.deleteObjectsQuietly(r2Keys);
                            }
                        });
            } else {
                mediaObjectStorageService.deleteObjectsQuietly(r2Keys);
            }
        }

        evictUserCaches(userId, null);
    }

    /**
     * Persists resolution of an X-Ray open loop:
     * - Tags the target memory with "resolved" so X-Ray/Digest immediately clear it (zero clutter on 1-click resolve)
     * - If a resolution note is provided, also creates a linked resolution memory with a RESOLVES edge
     */
    @Transactional
    public Map<String, Object> resolveOpenLoop(Long memoryId, String note) {
        Memory target = loadAndAuthorize(memoryId);
        String userId = currentUser();

        Set<Topic> topics = target.getTopics() == null ? new HashSet<>() : new HashSet<>(target.getTopics());
        topics.addAll(resolveTopics(userId, List.of("resolved")));
        target.setTopics(topics);
        memoryRepository.save(target);

        Long resolutionMemoryId = null;
        String trimmedNote = note == null ? "" : note.trim();
        if (!trimmedNote.isEmpty()) {
            String plainTargetTitle = fieldCrypto.decrypt(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE,
                    target.getTitle());
            String baseTitle = (plainTargetTitle == null || plainTargetTitle.isBlank()) ? "Open loop" : plainTargetTitle.trim();
            String resTitle = "Resolved: " + (baseTitle.length() > 72 ? baseTitle.substring(0, 72) : baseTitle);
            Map<String, Object> ctx = keywordExtractionService.extractContextMetadata(resTitle, trimmedNote);
            var salience = com.memory.context.engine.domain.cognition.SalienceClassifier.classify(resTitle, trimmedNote, 7);

            Memory resolution = Memory.builder()
                    .userId(userId)
                    .title(fieldCrypto.encrypt(userId,
                            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, resTitle))
                    .content(fieldCrypto.encrypt(userId,
                            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, trimmedNote))
                    .importanceScore(7)
                    .salienceType(salience.type().name())
                    .salienceWeight(salience.weight())
                    .searchTokens(fieldCrypto.computeBlindTokens(userId, resTitle, trimmedNote))
                    .context(fieldCrypto.encryptJsonMap(userId,
                            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT, ctx))
                    .archived(false)
                    .segmentId(target.getSegmentId())
                    .validFrom(java.time.Instant.now())
                    .topics(resolveTopics(userId, List.of("resolved", "resolution")))
                    .build();
            Memory savedRes = memoryRepository.save(resolution);
            resolutionMemoryId = savedRes.getId();

            var rel = com.memory.context.engine.domain.relationship.entity.MemoryRelationship.builder()
                    .sourceMemory(savedRes)
                    .targetMemory(target)
                    .relationshipType(com.memory.context.engine.domain.relationship.entity.RelationshipType.RESOLVES)
                    .strength(java.math.BigDecimal.valueOf(0.95))
                    .reason(fieldCrypto.encrypt(userId,
                            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_REL_REASON,
                            "Closed open loop"))
                    .autoGenerated(false)
                    .build();
            relationshipRepository.save(rel);

            eventPublisher.publishEvent(new MemoryCreatedEvent(
                    savedRes.getId(),
                    userId,
                    "",
                    savedRes.getImportanceScore()));
        }

        if (adaptiveLearningService != null) {
            adaptiveLearningService.recordSignal(userId, memoryId, null, "RESOLVE");
        }
        evictUserCaches(userId, memoryId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resolved", true);
        result.put("memoryId", memoryId);
        if (resolutionMemoryId != null) {
            result.put("resolutionMemoryId", resolutionMemoryId);
        }
        return result;
    }

    private Set<Topic> resolveTopics(String userId, List<String> rawTags) {
        Set<Topic> topics = new HashSet<>();
        if (rawTags == null || rawTags.isEmpty()) {
            return topics;
        }

        Set<String> normalizedNames = new LinkedHashSet<>();
        for (String raw : rawTags) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            for (String piece : raw.split(",")) {
                String normalized = piece.trim().toLowerCase(Locale.ROOT).replaceAll("^#+", "");
                if (normalized.isEmpty()) {
                    continue;
                }
                if (normalized.length() > 60) {
                    normalized = normalized.substring(0, 60);
                }
                normalizedNames.add(normalized);
            }
        }
        if (normalizedNames.isEmpty()) {
            return topics;
        }

        List<String> namesList = new ArrayList<>(normalizedNames);
        jdbcTemplate.batchUpdate(
                "INSERT INTO topics (user_id, name, created_at) VALUES (?, ?, NOW()) ON CONFLICT (user_id, name) DO NOTHING",
                namesList,
                namesList.size(),
                (ps, name) -> {
                    ps.setString(1, userId);
                    ps.setString(2, name);
                });

        String placeholders = namesList.stream().map(n -> "?").collect(java.util.stream.Collectors.joining(","));
        List<Object> params = new ArrayList<>(namesList.size() + 1);
        params.add(userId);
        params.addAll(namesList);
        List<Long> topicIds = jdbcTemplate.queryForList(
                "SELECT id FROM topics WHERE user_id = ? AND name IN (" + placeholders + ")",
                Long.class,
                params.toArray());
        if (!topicIds.isEmpty()) {
            topics.addAll(topicRepository.findAllById(topicIds));
        }
        return topics;
    }

    private void recordEntitiesQuietly(String userId, Map<String, Object> context, List<String> tags) {
        if (adaptiveLearningService == null) return;
        try {
            List<String> raw = new ArrayList<>();
            if (tags != null) {
                raw.addAll(tags);
            }
            if (context != null) {
                Object ents = context.get("entities");
                if (ents instanceof Collection<?> col) {
                    for (Object o : col) {
                        if (o != null) raw.add(o.toString());
                    }
                }
            }
            if (!raw.isEmpty()) {
                adaptiveLearningService.recordCanonicalEntities(userId, raw);
            }
        } catch (Exception ex) {
            log.debug("Skipping canonical entity recording: {}", ex.getMessage());
        }
    }

    private void evictUserCaches(String userId, Long memoryId) {
        userCacheEvictor.evictAllForUser(userId, memoryId);
    }

    private Memory loadAndAuthorize(Long memoryId) {
        Memory memory = memoryRepository.findById(memoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));

        String userId = currentUser();
        if (!memory.getUserId().equals(userId)) {
            throw new AccessDeniedException("You do not have access to this memory");
        }
        return memory;
    }

    @Transactional
    public void reopenOpenLoop(Long memoryId) {
        Memory target = loadAndAuthorize(memoryId);
        String userId = currentUser();
        if (target.getTopics() != null && !target.getTopics().isEmpty()) {
            Set<Topic> updated = new HashSet<>();
            for (Topic t : target.getTopics()) {
                if (t.getName() == null || !"resolved".equalsIgnoreCase(t.getName().trim())) {
                    updated.add(t);
                }
            }
            target.setTopics(updated);
            memoryRepository.save(target);
        }
        evictUserCaches(userId, memoryId);
    }

    public String currentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}