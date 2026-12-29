package com.memory.context.engine.domain.memory.service;

import com.memory.context.engine.domain.common.exception.AccessDeniedException;
import com.memory.context.engine.domain.common.exception.ResourceNotFoundException;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.entity.MemoryOutcome;
import com.memory.context.engine.domain.memory.repository.MemoryOutcomeRepository;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryOutcomeService {

    private final MemoryOutcomeRepository outcomeRepository;
    private final MemoryRepository memoryRepository;
    private final JdbcTemplate jdbcTemplate;
    private final com.memory.context.engine.infrastructure.cache.UserCacheEvictor userCacheEvictor;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.cognition.AdaptiveLearningService> adaptiveLearningProvider;

    public record CheckInItem(
            Long memoryId,
            String title,
            String excerpt,
            int importanceScore,
            List<String> tags,
            boolean isDecision,
            long daysOld,
            Instant createdAt
    ) {}

    public record FeedbackEntry(
            Long id,
            int score,
            String summary,
            Instant recordedAt
    ) {}

    @Transactional
    public void recordFeedback(Long memoryId, int satisfactionScore, String summary) {
        String currentUser = SecurityContextHolder.getContext().getAuthentication().getName();
        log.info("Recording feedback for memory {} by user {}: score={}", memoryId, currentUser, satisfactionScore);

        Memory memory = memoryRepository.findById(memoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));

        if (!memory.getUserId().equals(currentUser)) {
            throw new AccessDeniedException("You do not have access to this memory");
        }
        if (memory.isArchived()) {
            throw new com.memory.context.engine.domain.common.exception.InvalidMemoryStateException(
                    "Cannot submit feedback on an archived memory");
        }

        if (satisfactionScore < 1 || satisfactionScore > 5) {
            throw new IllegalArgumentException("Satisfaction score must be between 1 and 5");
        }

        String encryptedSummary = fieldCrypto.encrypt(
                currentUser,
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_OUT_SUMMARY,
                summary);

        MemoryOutcome outcome = MemoryOutcome.builder()
                .memory(memory)
                .satisfactionScore(satisfactionScore)
                .outcomeSummary(encryptedSummary)
                .recordedAt(Instant.now())
                .build();

        outcomeRepository.save(outcome);
        if (adaptiveLearningProvider != null) {
            var al = adaptiveLearningProvider.getIfAvailable();
            if (al != null && (satisfactionScore >= 4 || satisfactionScore <= 2)) {
                al.recordSignal(currentUser, memoryId, null,
                        satisfactionScore >= 4 ? "OUTCOME_POS" : "OUTCOME_NEG");
            }
        }
        userCacheEvictor.evictDiscoveryForUser(currentUser);
        log.debug("Saved MemoryOutcome id={} for memoryId={}", outcome.getId(), memoryId);
    }

    /**
     * Returns unrated decisions & high-importance notes ready for a calm outcome check-in.
     * Prioritizes saved decisions first, then higher importance, then older notes.
     */
    @Transactional(readOnly = true)
    public List<CheckInItem> listPendingCheckIns(int limit, int minAgeDays) {
        String currentUser = SecurityContextHolder.getContext().getAuthentication().getName();
        int boundedLimit = Math.max(1, Math.min(limit, 20));
        int boundedDays = Math.max(0, Math.min(minAgeDays, 365));
        Instant cutoff = Instant.now().minus(boundedDays, ChronoUnit.DAYS);

        // Fetch full m.content (never SQL LEFT() on AES-GCM ciphertext) and truncate after decryption
        String sql = """
                SELECT m.id,
                       m.title,
                       m.content AS excerpt,
                       m.importance_score,
                       m.created_at,
                       COALESCE((
                           SELECT array_agg(t.name ORDER BY t.name)
                           FROM memory_topics mt
                           JOIN topics t ON t.id = mt.topic_id
                           WHERE mt.memory_id = m.id
                       ), ARRAY[]::text[]) AS tags,
                       EXISTS (
                           SELECT 1
                           FROM memory_topics mt2
                           JOIN topics t2 ON t2.id = mt2.topic_id
                           WHERE mt2.memory_id = m.id AND LOWER(t2.name) = 'decision'
                       ) AS is_decision
                FROM memories m
                WHERE m.user_id = ?
                  AND m.archived = FALSE
                  AND m.created_at <= ?
                  AND NOT EXISTS (
                      SELECT 1 FROM memory_outcomes o WHERE o.memory_id = m.id
                  )
                  AND (
                      m.importance_score >= 7
                      OR EXISTS (
                          SELECT 1
                          FROM memory_topics mt3
                          JOIN topics t3 ON t3.id = mt3.topic_id
                          WHERE mt3.memory_id = m.id AND LOWER(t3.name) = 'decision'
                      )
                  )
                ORDER BY is_decision DESC, m.importance_score DESC, m.created_at ASC
                LIMIT ?
                """;

        Instant now = Instant.now();
        return jdbcTemplate.query(sql, (rs, rowNum) -> {
            var ts = rs.getTimestamp("created_at");
            Instant created = ts != null ? ts.toInstant() : now;
            long daysOld = Math.max(0, ChronoUnit.DAYS.between(created, now));
            java.sql.Array arr = rs.getArray("tags");
            List<String> tags = List.of();
            if (arr != null && arr.getArray() instanceof String[] strs) {
                tags = Arrays.asList(strs);
            }
            String title = fieldCrypto.decrypt(currentUser,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE,
                    rs.getString("title"));
            String rawExcerpt = fieldCrypto.decrypt(currentUser,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT,
                    rs.getString("excerpt"));
            String excerpt = rawExcerpt != null && rawExcerpt.length() > 200
                    ? rawExcerpt.substring(0, 200)
                    : rawExcerpt;
            return new CheckInItem(
                    rs.getLong("id"),
                    title,
                    excerpt,
                    rs.getInt("importance_score"),
                    tags,
                    rs.getBoolean("is_decision"),
                    daysOld,
                    created
            );
        }, currentUser, java.sql.Timestamp.from(cutoff), boundedLimit);
    }

    @Transactional(readOnly = true)
    public List<FeedbackEntry> getFeedbackHistory(Long memoryId) {
        String currentUser = SecurityContextHolder.getContext().getAuthentication().getName();
        Memory memory = memoryRepository.findById(memoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));
        if (!memory.getUserId().equals(currentUser)) {
            throw new AccessDeniedException("You do not have access to this memory");
        }
        return jdbcTemplate.query(
                """
                        SELECT id, satisfaction_score, outcome_summary, recorded_at
                        FROM memory_outcomes
                        WHERE memory_id = ?
                        ORDER BY recorded_at DESC
                        LIMIT 20
                        """,
                (rs, rowNum) -> {
                    var ts = rs.getTimestamp("recorded_at");
                    return new FeedbackEntry(
                            rs.getLong("id"),
                            rs.getInt("satisfaction_score"),
                            fieldCrypto.decrypt(currentUser,
                                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_OUT_SUMMARY,
                                    rs.getString("outcome_summary")),
                            ts != null ? ts.toInstant() : null
                    );
                },
                memoryId);
    }
}
