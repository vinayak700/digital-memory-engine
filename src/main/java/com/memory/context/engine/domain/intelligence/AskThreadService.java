package com.memory.context.engine.domain.intelligence;

import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import com.memory.context.engine.domain.common.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * AES-256-GCM encrypted cross-device working memory store for Ask AI threads.
 * Every thread title and message body is envelope-encrypted using per-user HKDF keys
 * with AAD bound to userId + threadId. Zero plaintext conversation content hits Postgres.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AskThreadService {

    private static final String TITLE_AAD_PREFIX = "ask-thread-title:";
    private static final String MSG_AAD_PREFIX = "ask-thread-msg:";
    private static final int MAX_RECENT_TURNS = 6;
    private static final int MAX_TURN_CHARS = 1400;

    private final JdbcTemplate jdbcTemplate;
    private final EnvelopeCryptoService cryptoService;

    public record ThreadSummary(
            long id,
            String title,
            Long segmentId,
            int messageCount,
            Instant createdAt,
            Instant updatedAt) {}

    public record ThreadMessage(
            long id,
            String role,
            String content,
            String intent,
            int sourceCount,
            Instant createdAt) {}

    public record ThreadDetail(
            ThreadSummary thread,
            List<ThreadMessage> messages) {}

    public List<ThreadSummary> listThreads(String userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return jdbcTemplate.query(
                """
                        SELECT id, segment_id, title_ciphertext, title_iv, title_salt, key_version,
                               message_count, created_at, updated_at
                        FROM ask_threads
                        WHERE user_id = ?
                        ORDER BY updated_at DESC
                        LIMIT ?
                        """,
                (rs, rowNum) -> {
                    long id = rs.getLong("id");
                    long segRaw = rs.getLong("segment_id");
                    Long segmentId = rs.wasNull() ? null : segRaw;
                    String title = safeDecrypt(
                            userId,
                            TITLE_AAD_PREFIX + id,
                            rs.getBytes("title_ciphertext"),
                            rs.getBytes("title_iv"),
                            rs.getBytes("title_salt"),
                            rs.getInt("key_version"),
                            "Conversation");
                    Timestamp cAt = rs.getTimestamp("created_at");
                    Timestamp uAt = rs.getTimestamp("updated_at");
                    return new ThreadSummary(
                            id,
                            title,
                            segmentId,
                            rs.getInt("message_count"),
                            cAt != null ? cAt.toInstant() : Instant.now(),
                            uAt != null ? uAt.toInstant() : Instant.now());
                },
                userId, safeLimit);
    }

    @Transactional
    public ThreadSummary createThread(String userId, String rawTitle, Long segmentId) {
        String title = normalizeTitle(rawTitle);
        // Reserve row id first so AAD binds cleanly to userId + threadId
        EnvelopeCryptoService.EncryptedBlob placeholder = cryptoService.encrypt(
                userId, TITLE_AAD_PREFIX + "init", 1, "New conversation".getBytes(StandardCharsets.UTF_8));
        Long id = jdbcTemplate.queryForObject(
                """
                        INSERT INTO ask_threads (user_id, segment_id, title_ciphertext, title_iv, title_salt, key_version)
                        VALUES (?, ?, ?, ?, ?, ?)
                        RETURNING id
                        """,
                Long.class,
                userId, segmentId, placeholder.ciphertext(), placeholder.iv(), placeholder.hkdfSalt(), placeholder.keyVersion());

        EnvelopeCryptoService.EncryptedBlob bound = cryptoService.encrypt(
                userId, TITLE_AAD_PREFIX + id, 1, title.getBytes(StandardCharsets.UTF_8));
        jdbcTemplate.update(
                """
                        UPDATE ask_threads
                        SET title_ciphertext = ?, title_iv = ?, title_salt = ?, key_version = ?
                        WHERE id = ? AND user_id = ?
                        """,
                bound.ciphertext(), bound.iv(), bound.hkdfSalt(), bound.keyVersion(), id, userId);

        Instant now = Instant.now();
        return new ThreadSummary(id, title, segmentId, 0, now, now);
    }

    public ThreadDetail getThread(String userId, long threadId) {
        ThreadSummary summary = findThreadOwned(userId, threadId);
        List<ThreadMessage> messages = jdbcTemplate.query(
                """
                        SELECT id, role, content_ciphertext, content_iv, content_salt, key_version,
                               intent, source_count, created_at
                        FROM ask_messages
                        WHERE thread_id = ? AND user_id = ?
                        ORDER BY created_at ASC, id ASC
                        LIMIT 120
                        """,
                (rs, rowNum) -> {
                    String content = safeDecrypt(
                            userId,
                            MSG_AAD_PREFIX + threadId,
                            rs.getBytes("content_ciphertext"),
                            rs.getBytes("content_iv"),
                            rs.getBytes("content_salt"),
                            rs.getInt("key_version"),
                            "");
                    Timestamp cAt = rs.getTimestamp("created_at");
                    return new ThreadMessage(
                            rs.getLong("id"),
                            rs.getString("role"),
                            content,
                            rs.getString("intent"),
                            rs.getInt("source_count"),
                            cAt != null ? cAt.toInstant() : Instant.now());
                },
                threadId, userId);
        return new ThreadDetail(summary, messages);
    }

    /**
     * Loads up to the last 6 decrypted conversation turns for working-memory continuity across devices.
     */
    public List<AskRequest.HistoryTurn> loadRecentHistory(String userId, Long threadId) {
        if (threadId == null || threadId <= 0) return List.of();
        if (!existsOwned(userId, threadId)) return List.of();
        List<AskRequest.HistoryTurn> desc = jdbcTemplate.query(
                """
                        SELECT role, content_ciphertext, content_iv, content_salt, key_version
                        FROM ask_messages
                        WHERE thread_id = ? AND user_id = ?
                        ORDER BY created_at DESC, id DESC
                        LIMIT ?
                        """,
                (rs, rowNum) -> {
                    String content = safeDecrypt(
                            userId,
                            MSG_AAD_PREFIX + threadId,
                            rs.getBytes("content_ciphertext"),
                            rs.getBytes("content_iv"),
                            rs.getBytes("content_salt"),
                            rs.getInt("key_version"),
                            "");
                    if (content.isBlank()) return null;
                    String trimmed = content.length() > MAX_TURN_CHARS
                            ? content.substring(0, MAX_TURN_CHARS)
                            : content;
                    return new AskRequest.HistoryTurn(rs.getString("role"), trimmed);
                },
                threadId, userId, MAX_RECENT_TURNS);

        List<AskRequest.HistoryTurn> chronological = new ArrayList<>();
        for (int i = desc.size() - 1; i >= 0; i--) {
            if (desc.get(i) != null) chronological.add(desc.get(i));
        }
        return chronological;
    }

    @Transactional
    public void appendTurn(
            String userId,
            Long threadId,
            String question,
            String answer,
            String intent,
            int sourceCount) {
        if (threadId == null || threadId <= 0 || !existsOwned(userId, threadId)) {
            return;
        }
        insertEncryptedMessage(userId, threadId, "user", question, intent, 0);
        insertEncryptedMessage(userId, threadId, "assistant", answer, intent, sourceCount);
        jdbcTemplate.update(
                """
                        UPDATE ask_threads
                        SET message_count = message_count + 2, updated_at = NOW()
                        WHERE id = ? AND user_id = ?
                        """,
                threadId, userId);
    }

    @Transactional
    public void deleteThread(String userId, long threadId) {
        int deleted = jdbcTemplate.update("DELETE FROM ask_threads WHERE id = ? AND user_id = ?", threadId, userId);
        if (deleted == 0) {
            throw new ResourceNotFoundException("Conversation thread not found.");
        }
    }

    @Transactional
    public void cleanupUserData(String userId) {
        jdbcTemplate.update("DELETE FROM ask_messages WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM ask_threads WHERE user_id = ?", userId);
    }

    private void insertEncryptedMessage(
            String userId, long threadId, String role, String content, String intent, int sourceCount) {
        String safe = content == null ? "" : content;
        EnvelopeCryptoService.EncryptedBlob blob = cryptoService.encrypt(
                userId, MSG_AAD_PREFIX + threadId, 1, safe.getBytes(StandardCharsets.UTF_8));
        jdbcTemplate.update(
                """
                        INSERT INTO ask_messages (thread_id, user_id, role, content_ciphertext, content_iv, content_salt, key_version, intent, source_count)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                threadId, userId, role,
                blob.ciphertext(), blob.iv(), blob.hkdfSalt(), blob.keyVersion(),
                intent, sourceCount);
    }

    private boolean existsOwned(String userId, long threadId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ask_threads WHERE id = ? AND user_id = ?",
                Integer.class, threadId, userId);
        return count != null && count > 0;
    }

    private ThreadSummary findThreadOwned(String userId, long threadId) {
        List<ThreadSummary> rows = jdbcTemplate.query(
                """
                        SELECT id, segment_id, title_ciphertext, title_iv, title_salt, key_version,
                               message_count, created_at, updated_at
                        FROM ask_threads
                        WHERE id = ? AND user_id = ?
                        """,
                (rs, rowNum) -> {
                    long segRaw = rs.getLong("segment_id");
                    Long segmentId = rs.wasNull() ? null : segRaw;
                    String title = safeDecrypt(
                            userId,
                            TITLE_AAD_PREFIX + threadId,
                            rs.getBytes("title_ciphertext"),
                            rs.getBytes("title_iv"),
                            rs.getBytes("title_salt"),
                            rs.getInt("key_version"),
                            "Conversation");
                    Timestamp cAt = rs.getTimestamp("created_at");
                    Timestamp uAt = rs.getTimestamp("updated_at");
                    return new ThreadSummary(
                            threadId,
                            title,
                            segmentId,
                            rs.getInt("message_count"),
                            cAt != null ? cAt.toInstant() : Instant.now(),
                            uAt != null ? uAt.toInstant() : Instant.now());
                },
                threadId, userId);
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Conversation thread not found.");
        }
        return rows.get(0);
    }

    private String safeDecrypt(String userId, String aad, byte[] ct, byte[] iv, byte[] salt, int keyVersion, String fallback) {
        try {
            byte[] plain = cryptoService.decrypt(
                    userId, aad, keyVersion, new EnvelopeCryptoService.EncryptedBlob(ct, iv, salt, keyVersion));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log.debug("Failed to decrypt ask thread content aad={}: {}", aad, ex.getMessage());
            return fallback;
        }
    }

    private String normalizeTitle(String raw) {
        if (raw == null || raw.isBlank()) return "New conversation";
        String trimmed = raw.trim().replaceAll("\\s+", " ");
        return trimmed.length() > 72 ? trimmed.substring(0, 72) + "…" : trimmed;
    }
}
