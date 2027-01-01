package com.memory.context.engine.domain.brain.crypto;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Transparent per-user authenticated field encryption + keyed blind-index tokenizer.
 *
 * Format: "enc:v1:<keyVersion>:<saltB64>:<ivB64>:<ciphertextB64>"
 * - Zero-downtime dual-read: legacy plaintext values without the "enc:v1:" prefix pass through unchanged.
 * - Idempotent encrypt: already-encrypted values are never double-encrypted.
 * - Per-user HKDF-SHA256 DEK + strict AAD binding (blocks cross-tenant & cross-column swaps).
 * - Keyed blind-index tokens (HMAC-SHA256, 64-bit hex) allow O(log N) GIN keyword search without exposing plaintext.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FieldEncryptionService {

    public static final String PREFIX = "enc:v1:";
    public static final String JSON_ENC_KEY = "_enc";

    public static final String SCOPE_MEM_TITLE = "mem:title";
    public static final String SCOPE_MEM_CONTENT = "mem:content";
    public static final String SCOPE_MEM_CONTEXT = "mem:context";
    public static final String SCOPE_REL_REASON = "rel:reason";
    public static final String SCOPE_OUT_SUMMARY = "out:summary";
    public static final String SCOPE_MEDIA_NAME = "media:name";
    public static final String SCOPE_MEDIA_TEXT = "media:text";
    public static final String SCOPE_MEDIA_SUMMARY = "media:summary";

    private static final String BLIND_TOKEN_DOMAIN = "blind-search-v1";
    private static final int MAX_BLIND_TOKENS = 200;
    private static final int BLIND_HEX_CHARS = 16; // 64-bit keyed HMAC tag

    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "but", "by", "did", "do", "does",
            "for", "from", "had", "has", "have", "how", "i", "in", "is", "it", "know",
            "me", "my", "of", "on", "or", "should", "that", "the", "this", "to", "was",
            "we", "were", "what", "when", "where", "which", "who", "why", "with", "you", "your");

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final EnvelopeCryptoService cryptoService;
    private final ObjectMapper objectMapper;

    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    public static boolean isEncryptedJson(Map<String, Object> map) {
        return map != null
                && map.size() == 1
                && map.get(JSON_ENC_KEY) instanceof String s
                && isEncrypted(s);
    }

    /**
     * Encrypts a string using the user's HKDF-derived DEK. Idempotent & null/blank safe.
     */
    public String encrypt(String userId, String scope, String plaintext) {
        if (plaintext == null || plaintext.isEmpty() || userId == null || userId.isBlank()) {
            return plaintext;
        }
        if (isEncrypted(plaintext)) {
            return plaintext;
        }
        EnvelopeCryptoService.EncryptedBlob blob = cryptoService.encrypt(
                userId, scope, 1, plaintext.getBytes(StandardCharsets.UTF_8));
        Base64.Encoder enc = Base64.getEncoder();
        return PREFIX + blob.keyVersion()
                + ":" + enc.encodeToString(blob.hkdfSalt())
                + ":" + enc.encodeToString(blob.iv())
                + ":" + enc.encodeToString(blob.ciphertext());
    }

    /**
     * Decrypts a field encrypted with {@link #encrypt}. Transparently returns legacy plaintext unchanged.
     */
    public String decrypt(String userId, String scope, String stored) {
        if (stored == null || stored.isEmpty() || !isEncrypted(stored)) {
            return stored;
        }
        if (userId == null || userId.isBlank()) {
            return "";
        }
        try {
            String[] parts = stored.split(":", 6);
            if (parts.length != 6) {
                log.warn("Malformed encrypted field envelope for scope={}", scope);
                return "";
            }
            int kv = Integer.parseInt(parts[2]);
            Base64.Decoder dec = Base64.getDecoder();
            byte[] salt = dec.decode(parts[3]);
            byte[] iv = dec.decode(parts[4]);
            byte[] ct = dec.decode(parts[5]);
            byte[] plain = cryptoService.decrypt(
                    userId, scope, 1, new EnvelopeCryptoService.EncryptedBlob(ct, iv, salt, kv));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log.warn("Failed to decrypt field scope={} for user={}: {}", scope, userId, ex.getMessage());
            return "";
        }
    }

    public Map<String, Object> encryptJsonMap(String userId, String scope, Map<String, Object> map) {
        if (map == null || map.isEmpty() || userId == null || userId.isBlank()) {
            return map;
        }
        if (isEncryptedJson(map)) {
            return map;
        }
        try {
            String json = objectMapper.writeValueAsString(map);
            String token = encrypt(userId, scope, json);
            Map<String, Object> wrapped = new LinkedHashMap<>(1);
            wrapped.put(JSON_ENC_KEY, token);
            return wrapped;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encrypt JSON context for scope=" + scope, ex);
        }
    }

    public Map<String, Object> decryptJsonMap(String userId, String scope, Map<String, Object> stored) {
        if (stored == null || stored.isEmpty() || !isEncryptedJson(stored)) {
            return stored;
        }
        String enc = (String) stored.get(JSON_ENC_KEY);
        String json = decrypt(userId, scope, enc);
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            log.warn("Failed to parse decrypted JSON context scope={}: {}", scope, ex.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /**
     * Produces opaque per-user HMAC-SHA256 blind-index tokens for GIN search over encrypted memories.
     * Title tokens are weighted by adding a dedicated "t:" prefix token so search can rank title hits higher.
     */
    public String[] computeBlindTokens(String userId, String title, String content) {
        if (userId == null || userId.isBlank()) {
            return new String[0];
        }
        Set<String> tokens = new LinkedHashSet<>();
        for (String tok : tokenize(title)) {
            if (tokens.size() >= MAX_BLIND_TOKENS) break;
            tokens.add(cryptoService.hmacUserHex(userId, BLIND_TOKEN_DOMAIN, tok, BLIND_HEX_CHARS));
            if (tokens.size() >= MAX_BLIND_TOKENS) break;
            tokens.add(cryptoService.hmacUserHex(userId, BLIND_TOKEN_DOMAIN, "t:" + tok, BLIND_HEX_CHARS));
        }
        for (String tok : tokenize(content)) {
            if (tokens.size() >= MAX_BLIND_TOKENS) break;
            tokens.add(cryptoService.hmacUserHex(userId, BLIND_TOKEN_DOMAIN, tok, BLIND_HEX_CHARS));
        }
        return tokens.toArray(new String[0]);
    }

    public String[] computeQueryBlindTokens(String userId, String query) {
        if (userId == null || userId.isBlank() || query == null || query.isBlank()) {
            return new String[0];
        }
        Set<String> hashed = new LinkedHashSet<>();
        for (String tok : tokenize(query)) {
            if (hashed.size() >= 10) break;
            hashed.add(cryptoService.hmacUserHex(userId, BLIND_TOKEN_DOMAIN, tok, BLIND_HEX_CHARS));
        }
        return hashed.toArray(new String[0]);
    }

    public String[] computeQueryTitleBlindTokens(String userId, String query) {
        if (userId == null || userId.isBlank() || query == null || query.isBlank()) {
            return new String[0];
        }
        Set<String> hashed = new LinkedHashSet<>();
        for (String tok : tokenize(query)) {
            if (hashed.size() >= 10) break;
            hashed.add(cryptoService.hmacUserHex(userId, BLIND_TOKEN_DOMAIN, "t:" + tok, BLIND_HEX_CHARS));
        }
        return hashed.toArray(new String[0]);
    }

    public String blindHashHex(String userId, String domain, String value, int hexChars) {
        return cryptoService.hmacUserHex(userId, domain, value, hexChars);
    }

    private List<String> tokenize(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String[] parts = raw.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}+#._-]+");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            p = p.replaceAll("^[._-]+|[._-]+$", "");
            if (p.isEmpty()) continue;
            if (p.length() < 2 && !"c".equals(p)) continue;
            if (STOP_WORDS.contains(p)) continue;
            out.add(p.length() > 40 ? p.substring(0, 40) : p);
        }
        return out;
    }
}
