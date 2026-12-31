package com.memory.context.engine.infrastructure.resilience;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.brain.crypto.FieldEncryptionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;

/**
 * Redis-backed HTTP Idempotency-Key store with atomic in-flight locking (SET NX EX)
 * to prevent duplicate writes on double-clicks, concurrent retries, or network races.
 * Fails open gracefully if Redis is unavailable.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IdempotencyService {

    private static final String PREFIX = "idem:";
    private static final String LOCK_PREFIX = "idem-lock:";
    private static final String ENCRYPTION_SCOPE = "dme-idemp-v1";
    private static final String GLOBAL_SCOPE_USER = "global";
    private static final Duration RESPONSE_TTL = Duration.ofHours(24);
    private static final Duration LOCK_TTL = Duration.ofSeconds(30);

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            """
                    if redis.call('GET', KEYS[1]) == ARGV[1] then
                        return redis.call('DEL', KEYS[1])
                    end
                    return 0
                    """,
            Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private FieldEncryptionService fieldEncryptionService;

    public <T> Optional<T> findCachedResponse(String userId, String key, Class<T> type) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        try {
            String stored = stringRedisTemplate.opsForValue().get(buildKey(PREFIX, userId, key));
            if (stored == null || stored.isBlank()) {
                return Optional.empty();
            }
            String json = stored;
            if (fieldEncryptionService != null) {
                if (!FieldEncryptionService.isEncrypted(stored)) {
                    return Optional.empty();
                }
                json = fieldEncryptionService.decrypt(effectiveScopeUser(userId), ENCRYPTION_SCOPE, stored);
                if (json == null || json.isBlank()) {
                    return Optional.empty();
                }
            }
            return Optional.of(objectMapper.readValue(json, type));
        } catch (Exception e) {
            log.debug("Idempotency lookup bypassed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Atomically attempts to claim the in-flight execution lock for an Idempotency-Key.
     * Returns a non-null lock token if acquired, empty string if Redis is unavailable (fail-open),
     * or null if another concurrent request is currently executing the same key.
     */
    public String tryAcquireLock(String userId, String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        String token = UUID.randomUUID().toString();
        try {
            Boolean acquired = stringRedisTemplate.opsForValue()
                    .setIfAbsent(buildKey(LOCK_PREFIX, userId, key), token, LOCK_TTL);
            return Boolean.TRUE.equals(acquired) ? token : null;
        } catch (Exception e) {
            log.debug("Idempotency lock bypassed (fail-open): {}", e.getMessage());
            return "";
        }
    }

    public void releaseLock(String userId, String key, String token) {
        if (key == null || key.isBlank() || token == null || token.isEmpty()) {
            return;
        }
        try {
            stringRedisTemplate.execute(
                    RELEASE_LOCK_SCRIPT,
                    Collections.singletonList(buildKey(LOCK_PREFIX, userId, key)),
                    token);
        } catch (Exception e) {
            log.debug("Idempotency lock release bypassed: {}", e.getMessage());
        }
    }

    public <T> Optional<T> awaitCachedResponse(String userId, String key, Class<T> type, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(60L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            Optional<T> found = findCachedResponse(userId, key, type);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    public void saveResponse(String userId, String key, Object response) {
        if (key == null || key.isBlank() || response == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(response);
            String payload = json;
            if (fieldEncryptionService != null) {
                String encrypted = fieldEncryptionService.encrypt(effectiveScopeUser(userId), ENCRYPTION_SCOPE, json);
                if (!FieldEncryptionService.isEncrypted(encrypted)) {
                    log.debug("Idempotency store bypassed: encryption unavailable");
                    return;
                }
                payload = encrypted;
            }
            stringRedisTemplate.opsForValue().set(buildKey(PREFIX, userId, key), payload, RESPONSE_TTL);
        } catch (Exception e) {
            log.debug("Idempotency store bypassed: {}", e.getMessage());
        }
    }

    private String buildKey(String prefix, String userId, String key) {
        String cleanKey = key.trim();
        if (cleanKey.length() > 128) {
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                byte[] digest = md.digest(cleanKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                cleanKey = "sha256:" + java.util.HexFormat.of().formatHex(digest);
            } catch (java.security.NoSuchAlgorithmException e) {
                cleanKey = Integer.toHexString(cleanKey.hashCode()) + ":" + cleanKey.length();
            }
        }
        return prefix + userId + ":" + cleanKey;
    }

    private String effectiveScopeUser(String userId) {
        return (userId == null || userId.isBlank()) ? GLOBAL_SCOPE_USER : userId;
    }
}
