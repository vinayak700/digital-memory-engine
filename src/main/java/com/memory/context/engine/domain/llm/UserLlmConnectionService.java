package com.memory.context.engine.domain.llm;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * AES-256-GCM encrypted vault for per-user BYOK LLM connections.
 * - API keys are encrypted via EnvelopeCryptoService (HKDF-SHA256 DEK + AAD binding).
 * - Plaintext keys NEVER leave this service (DTOs expose only masked previews).
 * - Active MAIN / FAST routing is cached in L1 Caffeine and evicted immediately on write
 *   for zero-restart hot-swap.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserLlmConnectionService {

    private static final String AAD_PREFIX = "llm-api-key:";

    private final JdbcTemplate jdbcTemplate;
    private final EnvelopeCryptoService cryptoService;
    private final LlmHttpAdapters adapters;

    @Value("${app.llm.allow-local-endpoints:true}")
    private boolean allowLocalEndpoints = true;

    private final Cache<String, ActiveRouting> routingCache = Caffeine.newBuilder()
            .maximumSize(2000)
            .expireAfterWrite(Duration.ofMinutes(15))
            .build();

    public record ActiveTarget(
            long connectionId,
            String label,
            String preset,
            String providerType,
            String baseUrl,
            String modelId,
            String apiKey,
            boolean isLocal,
            boolean fallbackToPlatform) {
        public LlmHttpAdapters.LlmTarget toHttpTarget() {
            return new LlmHttpAdapters.LlmTarget(providerType, preset, baseUrl, modelId, apiKey, isLocal);
        }
    }

    public record ActiveRouting(ActiveTarget main, ActiveTarget fast) {
        public static final ActiveRouting PLATFORM_DEFAULT = new ActiveRouting(null, null);
    }

    public record ConnectionView(
            long id,
            String label,
            String preset,
            String providerType,
            String baseUrl,
            String modelId,
            boolean isLocal,
            boolean fallbackToPlatform,
            boolean isMain,
            boolean isFast,
            boolean hasApiKey,
            String apiKeyMask,
            OffsetDateTime lastTestedAt,
            Boolean lastTestOk,
            Integer lastTestLatencyMs,
            String lastTestError,
            OffsetDateTime updatedAt) {}

    public record SaveConnectionRequest(
            String label,
            String preset,
            String providerType,
            String baseUrl,
            String modelId,
            String apiKey,
            Boolean isLocal,
            Boolean fallbackToPlatform,
            Boolean setAsMain,
            Boolean setAsFast) {}

    public record TestConnectionRequest(
            Long connectionId,
            String preset,
            String providerType,
            String baseUrl,
            String modelId,
            String apiKey,
            Boolean isLocal) {}

    public List<ConnectionView> listConnections(String userId) {
        return jdbcTemplate.query(
                """
                        SELECT id, label, preset, provider_type, base_url, model_id,
                               is_local, fallback_to_platform, is_main, is_fast,
                               api_key_mask, last_tested_at, last_test_ok, last_test_latency_ms,
                               last_test_error, updated_at
                        FROM user_llm_connections
                        WHERE user_id = ?
                        ORDER BY is_main DESC, is_fast DESC, updated_at DESC
                        """,
                this::mapView,
                userId);
    }

    public ActiveRouting getActiveRouting(String userId) {
        if (userId == null || userId.isBlank()) return ActiveRouting.PLATFORM_DEFAULT;
        ActiveRouting cached = routingCache.getIfPresent(userId);
        if (cached != null) return cached;

        List<ActiveTargetSlot> slots = jdbcTemplate.query(
                """
                        SELECT id, label, preset, provider_type, base_url, model_id, is_local,
                               fallback_to_platform, is_main, is_fast,
                               api_key_ciphertext, api_key_iv, api_key_salt, api_key_key_version
                        FROM user_llm_connections
                        WHERE user_id = ? AND (is_main = TRUE OR is_fast = TRUE)
                        """,
                (rs, rowNum) -> {
                    boolean isMain = rs.getBoolean("is_main");
                    boolean isFast = rs.getBoolean("is_fast");
                    String preset = rs.getString("preset");
                    String key = decryptKey(userId, preset,
                            rs.getBytes("api_key_ciphertext"),
                            rs.getBytes("api_key_iv"),
                            rs.getBytes("api_key_salt"),
                            rs.getInt("api_key_key_version"));
                    return new ActiveTargetSlot(
                            new ActiveTarget(
                                    rs.getLong("id"),
                                    rs.getString("label"),
                                    preset,
                                    rs.getString("provider_type"),
                                    rs.getString("base_url"),
                                    rs.getString("model_id"),
                                    key,
                                    rs.getBoolean("is_local"),
                                    rs.getBoolean("fallback_to_platform")),
                            isMain, isFast);
                },
                userId);

        ActiveTarget main = null;
        ActiveTarget fast = null;
        for (ActiveTargetSlot slot : slots) {
            if (slot.isMain) main = slot.target;
            if (slot.isFast) fast = slot.target;
        }
        ActiveRouting routing = new ActiveRouting(main, fast);
        routingCache.put(userId, routing);
        return routing;
    }

    @Transactional
    public ConnectionView createConnection(String userId, SaveConnectionRequest req) {
        PresetResolution res = resolvePreset(req.preset(), req.providerType(), req.baseUrl(), req.isLocal());
        String modelId = requireModelId(req.modelId(), res.defaultModel());
        String label = (req.label() == null || req.label().isBlank())
                ? res.displayName() + " · " + shortenModel(modelId)
                : req.label().trim();
        boolean fallback = req.fallbackToPlatform() == null || req.fallbackToPlatform();
        boolean setMain = Boolean.TRUE.equals(req.setAsMain());
        boolean setFast = Boolean.TRUE.equals(req.setAsFast());

        String rawKey = req.apiKey() == null ? "" : req.apiKey().trim();
        if (res.requiresApiKey() && rawKey.isEmpty()) {
            throw new IllegalArgumentException("API key is required for " + res.displayName() + ".");
        }

        String mask = rawKey.isEmpty() ? null : maskApiKey(rawKey);
        EnvelopeCryptoService.EncryptedBlob blob = rawKey.isEmpty()
                ? null
                : cryptoService.encrypt(userId, AAD_PREFIX + res.preset(), 1, rawKey.getBytes(StandardCharsets.UTF_8));

        if (setMain) {
            jdbcTemplate.update("UPDATE user_llm_connections SET is_main = FALSE WHERE user_id = ? AND is_main = TRUE", userId);
        }
        if (setFast) {
            jdbcTemplate.update("UPDATE user_llm_connections SET is_fast = FALSE WHERE user_id = ? AND is_fast = TRUE", userId);
        }

        Long id = jdbcTemplate.queryForObject(
                """
                        INSERT INTO user_llm_connections (
                            user_id, label, preset, provider_type, base_url, model_id,
                            is_local, fallback_to_platform, is_main, is_fast,
                            api_key_mask, api_key_ciphertext, api_key_iv, api_key_salt, api_key_key_version
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        RETURNING id
                        """,
                Long.class,
                userId, label, res.preset(), res.providerType(), res.baseUrl(), modelId,
                res.isLocal(), fallback, setMain, setFast,
                mask,
                blob != null ? blob.ciphertext() : null,
                blob != null ? blob.iv() : null,
                blob != null ? blob.hkdfSalt() : null,
                blob != null ? blob.keyVersion() : 1);

        routingCache.invalidate(userId);
        log.info("Created encrypted LLM connection id={} user={} preset={} model={} main={} fast={}",
                id, userId, res.preset(), modelId, setMain, setFast);
        return findViewById(userId, id);
    }

    @Transactional
    public ConnectionView updateConnection(String userId, long id, SaveConnectionRequest req) {
        ConnectionView existing = findViewById(userId, id);
        String targetPreset = req.preset() != null ? req.preset() : existing.preset();
        String targetType = req.providerType() != null ? req.providerType() : existing.providerType();
        String targetUrl = req.baseUrl() != null ? req.baseUrl() : existing.baseUrl();
        Boolean targetLocal = req.isLocal() != null ? req.isLocal() : existing.isLocal();

        PresetResolution res = resolvePreset(targetPreset, targetType, targetUrl, targetLocal);
        String modelId = (req.modelId() != null && !req.modelId().isBlank())
                ? req.modelId().trim()
                : existing.modelId();
        String label = (req.label() != null && !req.label().isBlank())
                ? req.label().trim()
                : existing.label();
        boolean fallback = req.fallbackToPlatform() != null ? req.fallbackToPlatform() : existing.fallbackToPlatform();

        boolean hostOrPresetChanged = !existing.baseUrl().equals(res.baseUrl())
                || !existing.preset().equals(res.preset());
        boolean endpointChanged = hostOrPresetChanged
                || !existing.modelId().equals(modelId);
        boolean hasNewKey = req.apiKey() != null && !req.apiKey().trim().isEmpty();

        if (hostOrPresetChanged && !hasNewKey && !res.isLocal()) {
            throw new IllegalArgumentException(
                    "Please re-enter your API key when changing the provider or endpoint URL.");
        }

        if (hasNewKey) {
            String rawKey = req.apiKey().trim();
            EnvelopeCryptoService.EncryptedBlob blob = cryptoService.encrypt(
                    userId, AAD_PREFIX + res.preset(), 1, rawKey.getBytes(StandardCharsets.UTF_8));
            jdbcTemplate.update(
                    """
                            UPDATE user_llm_connections
                            SET label=?, preset=?, provider_type=?, base_url=?, model_id=?,
                                is_local=?, fallback_to_platform=?,
                                api_key_mask=?, api_key_ciphertext=?, api_key_iv=?, api_key_salt=?, api_key_key_version=?,
                                last_tested_at=NULL, last_test_ok=NULL, last_test_latency_ms=NULL, last_test_error=NULL,
                                updated_at=NOW()
                            WHERE id=? AND user_id=?
                            """,
                    label, res.preset(), res.providerType(), res.baseUrl(), modelId,
                    res.isLocal(), fallback,
                    maskApiKey(rawKey), blob.ciphertext(), blob.iv(), blob.hkdfSalt(), blob.keyVersion(),
                    id, userId);
        } else if (endpointChanged) {
            jdbcTemplate.update(
                    """
                            UPDATE user_llm_connections
                            SET label=?, preset=?, provider_type=?, base_url=?, model_id=?,
                                is_local=?, fallback_to_platform=?,
                                last_tested_at=NULL, last_test_ok=NULL, last_test_latency_ms=NULL, last_test_error=NULL,
                                updated_at=NOW()
                            WHERE id=? AND user_id=?
                            """,
                    label, res.preset(), res.providerType(), res.baseUrl(), modelId,
                    res.isLocal(), fallback, id, userId);
        } else {
            jdbcTemplate.update(
                    """
                            UPDATE user_llm_connections
                            SET label=?, preset=?, provider_type=?, base_url=?, model_id=?,
                                is_local=?, fallback_to_platform=?, updated_at=NOW()
                            WHERE id=? AND user_id=?
                            """,
                    label, res.preset(), res.providerType(), res.baseUrl(), modelId,
                    res.isLocal(), fallback, id, userId);
        }

        routingCache.invalidate(userId);
        return findViewById(userId, id);
    }

    @Transactional
    public ConnectionView activateSlot(String userId, long id, String slot) {
        findViewById(userId, id); // Verify ownership
        String normSlot = slot == null ? "MAIN" : slot.trim().toUpperCase();
        if ("FAST".equals(normSlot)) {
            jdbcTemplate.update("UPDATE user_llm_connections SET is_fast = FALSE WHERE user_id = ? AND is_fast = TRUE", userId);
            jdbcTemplate.update("UPDATE user_llm_connections SET is_fast = TRUE, updated_at = NOW() WHERE id = ? AND user_id = ?", id, userId);
        } else {
            jdbcTemplate.update("UPDATE user_llm_connections SET is_main = FALSE WHERE user_id = ? AND is_main = TRUE", userId);
            jdbcTemplate.update("UPDATE user_llm_connections SET is_main = TRUE, updated_at = NOW() WHERE id = ? AND user_id = ?", id, userId);
        }
        routingCache.invalidate(userId);
        log.info("Activated LLM connection id={} user={} slot={}", id, userId, normSlot);
        return findViewById(userId, id);
    }

    @Transactional
    public void usePlatformDefault(String userId, String slot) {
        String normSlot = slot == null ? "ALL" : slot.trim().toUpperCase();
        if ("FAST".equals(normSlot)) {
            jdbcTemplate.update("UPDATE user_llm_connections SET is_fast = FALSE WHERE user_id = ? AND is_fast = TRUE", userId);
        } else if ("MAIN".equals(normSlot)) {
            jdbcTemplate.update("UPDATE user_llm_connections SET is_main = FALSE WHERE user_id = ? AND is_main = TRUE", userId);
        } else {
            jdbcTemplate.update("UPDATE user_llm_connections SET is_main = FALSE, is_fast = FALSE WHERE user_id = ?", userId);
        }
        routingCache.invalidate(userId);
        log.info("Reverted LLM slot={} to platform default for user={}", normSlot, userId);
    }

    @Transactional
    public void deleteConnection(String userId, long id) {
        int rows = jdbcTemplate.update("DELETE FROM user_llm_connections WHERE id = ? AND user_id = ?", id, userId);
        if (rows == 0) {
            throw new com.memory.context.engine.domain.common.exception.ResourceNotFoundException("Connection not found.");
        }
        routingCache.invalidate(userId);
    }

    public LlmHttpAdapters.PingResult testConnection(String userId, TestConnectionRequest req) {
        LlmHttpAdapters.LlmTarget target = resolveHttpTarget(userId, req);
        LlmHttpAdapters.PingResult result = adapters.testConnection(target);

        if (req.connectionId() != null) {
            jdbcTemplate.update(
                    """
                            UPDATE user_llm_connections
                            SET last_tested_at = NOW(), last_test_ok = ?, last_test_latency_ms = ?, last_test_error = ?, updated_at = NOW()
                            WHERE id = ? AND user_id = ?
                            """,
                    result.ok(), result.latencyMs(), result.error(), req.connectionId(), userId);
        }
        return result;
    }

    public List<String> fetchModels(String userId, TestConnectionRequest req) {
        LlmHttpAdapters.LlmTarget target = resolveHttpTarget(userId, req);
        return adapters.fetchModels(target);
    }

    public ActiveTarget findAnyHealthyAlternateTarget(String userId, long excludeConnectionId) {
        List<ActiveTarget> alts = jdbcTemplate.query(
                """
                        SELECT id, label, preset, provider_type, base_url, model_id, is_local,
                               fallback_to_platform,
                               api_key_ciphertext, api_key_iv, api_key_salt, api_key_key_version
                        FROM user_llm_connections
                        WHERE user_id = ? AND id != ?
                        ORDER BY COALESCE(last_test_ok, TRUE) DESC, updated_at DESC
                        LIMIT 1
                        """,
                (rs, rowNum) -> {
                    String preset = rs.getString("preset");
                    String key = decryptKey(userId, preset,
                            rs.getBytes("api_key_ciphertext"),
                            rs.getBytes("api_key_iv"),
                            rs.getBytes("api_key_salt"),
                            rs.getInt("api_key_key_version"));
                    return new ActiveTarget(
                            rs.getLong("id"),
                            rs.getString("label"),
                            preset,
                            rs.getString("provider_type"),
                            rs.getString("base_url"),
                            rs.getString("model_id"),
                            key,
                            rs.getBoolean("is_local"),
                            rs.getBoolean("fallback_to_platform"));
                },
                userId, excludeConnectionId);
        return alts.isEmpty() ? null : alts.get(0);
    }

    @Transactional
    public void cleanupUserData(String userId) {
        routingCache.invalidate(userId);
        jdbcTemplate.update("DELETE FROM user_llm_connections WHERE user_id = ?", userId);
    }

    private LlmHttpAdapters.LlmTarget resolveHttpTarget(String userId, TestConnectionRequest req) {
        if (req.connectionId() != null && (req.apiKey() == null || req.apiKey().isBlank())) {
            List<LlmHttpAdapters.LlmTarget> found = jdbcTemplate.query(
                    """
                            SELECT preset, provider_type, base_url, model_id, is_local,
                                   api_key_ciphertext, api_key_iv, api_key_salt, api_key_key_version
                            FROM user_llm_connections
                            WHERE id = ? AND user_id = ?
                            """,
                    (rs, rowNum) -> {
                        String preset = rs.getString("preset");
                        String key = decryptKey(userId, preset,
                                rs.getBytes("api_key_ciphertext"),
                                rs.getBytes("api_key_iv"),
                                rs.getBytes("api_key_salt"),
                                rs.getInt("api_key_key_version"));
                        String model = (req.modelId() != null && !req.modelId().isBlank())
                                ? req.modelId().trim()
                                : rs.getString("model_id");
                        return new LlmHttpAdapters.LlmTarget(
                                rs.getString("provider_type"),
                                preset,
                                rs.getString("base_url"),
                                model,
                                key,
                                rs.getBoolean("is_local"));
                    },
                    req.connectionId(), userId);
            if (found.isEmpty()) {
                throw new com.memory.context.engine.domain.common.exception.ResourceNotFoundException("Connection not found.");
            }
            return found.get(0);
        }

        PresetResolution res = resolvePreset(req.preset(), req.providerType(), req.baseUrl(), req.isLocal());
        String model = (req.modelId() == null || req.modelId().isBlank()) ? res.defaultModel() : req.modelId().trim();
        String key = req.apiKey() == null ? "" : req.apiKey().trim();
        return new LlmHttpAdapters.LlmTarget(res.providerType(), res.preset(), res.baseUrl(), model, key, res.isLocal());
    }

    private ConnectionView findViewById(String userId, long id) {
        List<ConnectionView> rows = jdbcTemplate.query(
                """
                        SELECT id, label, preset, provider_type, base_url, model_id,
                               is_local, fallback_to_platform, is_main, is_fast,
                               api_key_mask, last_tested_at, last_test_ok, last_test_latency_ms,
                               last_test_error, updated_at
                        FROM user_llm_connections
                        WHERE id = ? AND user_id = ?
                        """,
                this::mapView,
                id, userId);
        if (rows.isEmpty()) {
            throw new com.memory.context.engine.domain.common.exception.ResourceNotFoundException("Connection not found.");
        }
        return rows.get(0);
    }

    private ConnectionView mapView(ResultSet rs, int rowNum) throws SQLException {
        String mask = rs.getString("api_key_mask");
        boolean lastOk = rs.getBoolean("last_test_ok");
        Boolean lastTestOk = rs.wasNull() ? null : lastOk;
        int latency = rs.getInt("last_test_latency_ms");
        Integer latencyObj = rs.wasNull() ? null : latency;
        return new ConnectionView(
                rs.getLong("id"),
                rs.getString("label"),
                rs.getString("preset"),
                rs.getString("provider_type"),
                rs.getString("base_url"),
                rs.getString("model_id"),
                rs.getBoolean("is_local"),
                rs.getBoolean("fallback_to_platform"),
                rs.getBoolean("is_main"),
                rs.getBoolean("is_fast"),
                mask != null && !mask.isBlank(),
                mask,
                rs.getObject("last_tested_at", OffsetDateTime.class),
                lastTestOk,
                latencyObj,
                rs.getString("last_test_error"),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private String decryptKey(String userId, String preset, byte[] ct, byte[] iv, byte[] salt, int keyVersion) {
        if (ct == null || iv == null || salt == null) return "";
        try {
            byte[] plain = cryptoService.decrypt(
                    userId, AAD_PREFIX + preset, 1,
                    new EnvelopeCryptoService.EncryptedBlob(ct, iv, salt, keyVersion));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log.warn("Failed to decrypt API key for user={} preset={}: {}", userId, preset, ex.getMessage());
            return "";
        }
    }

    static String maskApiKey(String key) {
        String k = key.trim();
        if (k.length() <= 8) return "••••" + k.substring(Math.max(0, k.length() - 2));
        return k.substring(0, 4) + "••••" + k.substring(k.length() - 4);
    }

    private PresetResolution resolvePreset(String rawPreset, String rawType, String rawBaseUrl, Boolean rawLocal) {
        Optional<LlmProviderPreset.PresetInfo> presetOpt = LlmProviderPreset.find(rawPreset);
        String preset = presetOpt.map(LlmProviderPreset.PresetInfo::id).orElse("CUSTOM");
        String displayName = presetOpt.map(LlmProviderPreset.PresetInfo::name).orElse("Custom Endpoint");
        String providerType = (rawType != null && !rawType.isBlank())
                ? rawType.trim().toUpperCase()
                : presetOpt.map(LlmProviderPreset.PresetInfo::providerType).orElse("OPENAI_COMPAT");
        if (!List.of("GEMINI", "OPENAI_COMPAT", "ANTHROPIC").contains(providerType)) {
            throw new IllegalArgumentException("Unsupported provider type: " + providerType);
        }
        boolean isLocal = rawLocal != null
                ? rawLocal
                : presetOpt.map(LlmProviderPreset.PresetInfo::isLocal).orElse(false);
        boolean requiresKey = presetOpt.map(LlmProviderPreset.PresetInfo::requiresApiKey).orElse(false);
        String defaultModel = presetOpt.map(LlmProviderPreset.PresetInfo::defaultModel).orElse("");
        String chosenUrl = (rawBaseUrl != null && !rawBaseUrl.isBlank())
                ? rawBaseUrl
                : presetOpt.map(LlmProviderPreset.PresetInfo::defaultBaseUrl).orElse("");

        String validatedUrl = LlmUrlValidator.validateAndNormalize(chosenUrl, allowLocalEndpoints && isLocal);
        boolean looksLocal = validatedUrl.contains("localhost") || validatedUrl.contains("127.0.0.1") || validatedUrl.contains("host.docker.internal");
        return new PresetResolution(preset, displayName, providerType, validatedUrl, defaultModel, requiresKey && !looksLocal, isLocal || looksLocal);
    }

    private String requireModelId(String requested, String fallback) {
        String chosen = (requested != null && !requested.isBlank()) ? requested.trim() : fallback;
        if (chosen == null || chosen.isBlank()) {
            throw new IllegalArgumentException("Model ID is required.");
        }
        return chosen;
    }

    private String shortenModel(String model) {
        if (model == null) return "";
        int slash = model.lastIndexOf('/');
        String s = slash >= 0 ? model.substring(slash + 1) : model;
        return s.length() > 28 ? s.substring(0, 28) + "…" : s;
    }

    private record ActiveTargetSlot(ActiveTarget target, boolean isMain, boolean isFast) {}

    private record PresetResolution(
            String preset,
            String displayName,
            String providerType,
            String baseUrl,
            String defaultModel,
            boolean requiresApiKey,
            boolean isLocal) {}
}
