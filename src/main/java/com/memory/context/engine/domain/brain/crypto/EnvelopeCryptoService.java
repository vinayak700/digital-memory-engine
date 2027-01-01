package com.memory.context.engine.domain.brain.crypto;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.brain.entity.UserEncryptionKey;
import com.memory.context.engine.domain.brain.repository.UserEncryptionKeyRepository;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Production-grade multi-tenant Envelope Encryption engine:
 * - 3-tier hierarchy: Server Master KEK -> Wrapped Per-User Master Key (UMK) -> HKDF-SHA256 Per-Record DEK
 * - AES-256-GCM with fresh 96-bit random IV per write and strict 128-bit authentication tag
 * - Mandatory AAD binding (userId|scopeKey|version|keyVersion) to block cross-tenant ciphertext swaps
 * - True crypto-shredding via shredUserKey(userId) on account deletion
 * - Bounded Caffeine L1 cache for unwrapped UMKs + ThreadLocal Cipher reuse (sub-millisecond batch crypto)
 * - Fail-fast in production profile when BRAIN_MASTER_KEY is missing
 * - Zero-knowledge passphrase-encrypted .brain export using PBKDF2WithHmacSHA256 (120k iterations)
 */
@Slf4j
@Service
public class EnvelopeCryptoService {

    public static final String ALGORITHM = "AES-256-GCM + HKDF-SHA256";
    private static final String CIPHER_ALGO = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    public static final int IV_BYTES = 12;
    public static final int TAG_BYTES = 16;
    public static final int SALT_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final int PBKDF2_ITERATIONS = 120_000;

    private static final ThreadLocal<Cipher> AES_GCM_CIPHER = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance(CIPHER_ALGO);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize AES/GCM/NoPadding cipher", e);
        }
    });

    private static final ThreadLocal<Mac> HMAC_SHA256 = ThreadLocal.withInitial(() -> {
        try {
            return Mac.getInstance("HmacSHA256");
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize HmacSHA256", e);
        }
    });

    private final UserEncryptionKeyRepository keyRepository;
    private final Environment environment;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Cache<String, CachedUserKey> umkCache = Caffeine.newBuilder()
            .maximumSize(2000)
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .build();
    private final Cache<String, SecretKeySpec> derivedSubkeyCache = Caffeine.newBuilder()
            .maximumSize(4000)
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .build();

    @Value("${app.crypto.master-key:}")
    private String configuredMasterKey;

    @Value("${app.crypto.require-master-key:false}")
    private boolean requireMasterKey;

    @Value("${app.jwt.secret:}")
    private String jwtSecretFallback;

    @Value("${app.crypto.allow-legacy-jwt-kek-fallback:true}")
    private boolean allowLegacyJwtKekFallback = true;

    private volatile byte[] masterKek;
    private volatile byte[] legacyJwtKek;
    private volatile SecretKeySpec redisCacheKeySpec;
    private volatile SecretKeySpec mlTelemetryHmacKeySpec;

    public EnvelopeCryptoService(UserEncryptionKeyRepository keyRepository) {
        this(keyRepository, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public EnvelopeCryptoService(UserEncryptionKeyRepository keyRepository, Environment environment) {
        this.keyRepository = keyRepository;
        this.environment = environment;
    }

    @PostConstruct
    public void init() {
        boolean prodActive = isProdProfile();
        boolean hasDedicated = configuredMasterKey != null && !configuredMasterKey.isBlank();
        this.legacyJwtKek = null;

        if (hasDedicated) {
            String trimmed = configuredMasterKey.trim();
            if ((prodActive || requireMasterKey) && trimmed.length() < 32) {
                throw new IllegalStateException(
                        "BRAIN_MASTER_KEY is too short for production (minimum 32 characters / 256-bit Base64 key required).");
            }
            this.masterKek = decodeOrDeriveKek(trimmed, "dme-master-kek-v1");
            if (allowLegacyJwtKekFallback && jwtSecretFallback != null && !jwtSecretFallback.isBlank()) {
                this.legacyJwtKek = decodeOrDeriveKek(jwtSecretFallback, "dme-dev-kek-derived-v1");
                log.info("EnvelopeCryptoService initialized with dedicated BRAIN_MASTER_KEY ({}); legacy JWT_SECRET KEK unwrap fallback enabled", ALGORITHM);
            } else {
                log.info("EnvelopeCryptoService initialized with dedicated BRAIN_MASTER_KEY ({})", ALGORITHM);
            }
        } else if (prodActive || requireMasterKey) {
            throw new IllegalStateException(
                    "BRAIN_MASTER_KEY is required when running in production (or app.crypto.require-master-key=true). "
                            + "Generate one with: openssl rand -base64 32");
        } else if (jwtSecretFallback != null && !jwtSecretFallback.isBlank()) {
            this.masterKek = decodeOrDeriveKek(jwtSecretFallback, "dme-dev-kek-derived-v1");
            log.warn("BRAIN_MASTER_KEY not set — deriving KEK via HKDF from JWT_SECRET (dev only). Set BRAIN_MASTER_KEY in production!");
        } else {
            byte[] ephemeral = new byte[KEY_BYTES];
            secureRandom.nextBytes(ephemeral);
            this.masterKek = ephemeral;
            log.warn("No BRAIN_MASTER_KEY or JWT_SECRET configured — using ephemeral KEK (local dev only).");
        }

        byte[] redisKey = hkdfSha256(
                this.masterKek,
                "dme-redis-cache-salt-v1".getBytes(StandardCharsets.UTF_8),
                "dme-redis-cache-v1");
        this.redisCacheKeySpec = new SecretKeySpec(redisKey, "AES");

        byte[] mlTelemetryKey = hkdfSha256(
                this.masterKek,
                "dme-ml-telemetry-hmac-salt-v1".getBytes(StandardCharsets.UTF_8),
                "dme-ml-telemetry-hmac-v1");
        this.mlTelemetryHmacKeySpec = new SecretKeySpec(mlTelemetryKey, "HmacSHA256");
    }

    private boolean isProdProfile() {
        if (environment == null) return false;
        for (String profile : environment.getActiveProfiles()) {
            if ("prod".equalsIgnoreCase(profile) || "production".equalsIgnoreCase(profile)) {
                return true;
            }
        }
        return false;
    }

    public SecretKeySpec getRedisCacheKey() {
        if (this.redisCacheKeySpec == null) {
            init();
        }
        return this.redisCacheKeySpec;
    }

    public SecretKeySpec getMlTelemetryHmacKey() {
        if (this.mlTelemetryHmacKeySpec == null) {
            init();
        }
        return this.mlTelemetryHmacKeySpec;
    }

    /**
     * Derives and caches a per-user domain-separated key (e.g. for blind-index HMAC or chunked media)
     * strictly isolated from record encryption DEKs.
     */
    public byte[] deriveUserDomainKey(String userId, String domain, byte[] salt, int keyVersion) {
        CachedUserKey umk = (keyVersion <= 0)
                ? getOrCreateUserMasterKey(userId)
                : getUserMasterKeyForRead(userId, keyVersion);
        if (umk == null) {
            throw new IllegalStateException("Encryption key not found (key may have been crypto-shredded)");
        }
        return hkdfSha256(umk.keyBytes(), salt, "user=" + userId + "|domain=" + domain + "|kv=" + umk.keyVersion());
    }

    public int getOrCreateUserKeyVersion(String userId) {
        return getOrCreateUserMasterKey(userId).keyVersion();
    }

    /**
     * Fast cached per-user HMAC-SHA256 hex digest using a domain-separated UMK subkey.
     */
    public String hmacUserHex(String userId, String domain, String input, int hexChars) {
        if (userId == null || userId.isBlank() || input == null) {
            return "";
        }
        String cacheKey = userId + "|" + domain;
        SecretKeySpec hmacSpec = derivedSubkeyCache.get(cacheKey, k -> {
            CachedUserKey umk = getOrCreateUserMasterKey(userId);
            byte[] keyBytes = hkdfSha256(
                    umk.keyBytes(),
                    ("dme-hmac-salt|" + domain).getBytes(StandardCharsets.UTF_8),
                    "user=" + userId + "|hmac=" + domain + "|kv=" + umk.keyVersion());
            return new SecretKeySpec(keyBytes, "HmacSHA256");
        });
        try {
            Mac mac = HMAC_SHA256.get();
            mac.init(hmacSpec);
            byte[] digest = mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            return hexChars > 0 && hexChars < hex.length() ? hex.substring(0, hexChars) : hex;
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 failed", e);
        }
    }

    public byte[] randomBytes(int len) {
        byte[] out = new byte[len];
        secureRandom.nextBytes(out);
        return out;
    }

    public byte[] encryptWithKey(SecretKeySpec keySpec, byte[] iv, byte[] aad, byte[] plaintext) {
        return aesGcmEncrypt(keySpec, iv, aad, plaintext);
    }

    public byte[] decryptWithKey(SecretKeySpec keySpec, byte[] iv, byte[] aad, byte[] ciphertext) {
        return aesGcmDecrypt(keySpec, iv, aad, ciphertext);
    }

    public EncryptedBlob encrypt(String userId, String scopeKey, int version, byte[] plaintext) {
        CachedUserKey umk = getOrCreateUserMasterKey(userId);
        byte[] salt = new byte[SALT_BYTES];
        secureRandom.nextBytes(salt);

        String aad = buildAad(userId, scopeKey, version, umk.keyVersion());
        byte[] dek = hkdfSha256(umk.keyBytes(), salt, aad);
        byte[] iv = new byte[IV_BYTES];
        secureRandom.nextBytes(iv);

        byte[] ciphertext = aesGcmEncrypt(new SecretKeySpec(dek, "AES"), iv, aad.getBytes(StandardCharsets.UTF_8), plaintext);
        Arrays.fill(dek, (byte) 0); // Best-effort zeroization of transient DEK
        return new EncryptedBlob(ciphertext, iv, salt, umk.keyVersion());
    }

    public byte[] decrypt(String userId, String scopeKey, int version, EncryptedBlob blob) {
        CachedUserKey umk = getExistingUserMasterKey(userId);
        if (umk == null) {
            throw new IllegalStateException("Encryption key not found (key may have been crypto-shredded)");
        }
        String aad = buildAad(userId, scopeKey, version, blob.keyVersion());
        byte[] dek = hkdfSha256(umk.keyBytes(), blob.hkdfSalt(), aad);
        try {
            return aesGcmDecrypt(new SecretKeySpec(dek, "AES"), blob.iv(), aad.getBytes(StandardCharsets.UTF_8), blob.ciphertext());
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    private CachedUserKey getUserMasterKeyForRead(String userId, int expectedKeyVersion) {
        return getExistingUserMasterKey(userId);
    }

    /**
     * Permanently destroys a user's wrapped master key (crypto-shredding).
     * Every encrypted Brain Model, Memory, Ask Thread, LLM Key, and Media blob becomes mathematically unrecoverable.
     */
    @Transactional
    public void shredUserKey(String userId) {
        umkCache.invalidate(userId);
        derivedSubkeyCache.asMap().keySet().removeIf(k -> k.startsWith(userId + "|"));
        keyRepository.deleteById(userId);
        log.info("Crypto-shredded encryption key for user={}", userId);
    }

    /**
     * Zero-knowledge portable export encrypted strictly with a user-supplied passphrase.
     */
    public Map<String, Object> exportWithPassphrase(byte[] plaintext, String passphrase) {
        if (passphrase == null || passphrase.length() < 8) {
            throw new IllegalArgumentException("Export passphrase must be at least 8 characters");
        }
        byte[] salt = new byte[SALT_BYTES];
        byte[] iv = new byte[IV_BYTES];
        secureRandom.nextBytes(salt);
        secureRandom.nextBytes(iv);

        byte[] key = pbkdf2(passphrase, salt);
        byte[] aad = "dme-brain-export-v1".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = aesGcmEncrypt(new SecretKeySpec(key, "AES"), iv, aad, plaintext);
        Arrays.fill(key, (byte) 0);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("format", "dme.encrypted-brain.v1");
        envelope.put("cipher", "AES-256-GCM");
        envelope.put("kdf", "PBKDF2WithHmacSHA256");
        envelope.put("iterations", PBKDF2_ITERATIONS);
        envelope.put("saltB64", Base64.getEncoder().encodeToString(salt));
        envelope.put("ivB64", Base64.getEncoder().encodeToString(iv));
        envelope.put("ciphertextB64", Base64.getEncoder().encodeToString(ciphertext));
        return envelope;
    }

    private CachedUserKey getOrCreateUserMasterKey(String userId) {
        CachedUserKey cached = umkCache.getIfPresent(userId);
        if (cached != null) return cached;

        CachedUserKey existing = getExistingUserMasterKey(userId);
        if (existing != null) return existing;

        byte[] rawUmk = new byte[KEY_BYTES];
        secureRandom.nextBytes(rawUmk);
        byte[] wrapIv = new byte[IV_BYTES];
        secureRandom.nextBytes(wrapIv);
        byte[] wrapAad = ("wrap|" + userId + "|v1").getBytes(StandardCharsets.UTF_8);
        byte[] wrapped = aesGcmEncrypt(new SecretKeySpec(masterKek, "AES"), wrapIv, wrapAad, rawUmk);

        try {
            UserEncryptionKey saved = keyRepository.save(UserEncryptionKey.builder()
                    .userId(userId)
                    .wrappedDek(wrapped)
                    .wrapIv(wrapIv)
                    .keyVersion(1)
                    .build());
            CachedUserKey result = new CachedUserKey(rawUmk, saved.getKeyVersion());
            umkCache.put(userId, result);
            return result;
        } catch (org.springframework.dao.DataIntegrityViolationException concurrent) {
            Arrays.fill(rawUmk, (byte) 0);
            CachedUserKey reload = getExistingUserMasterKey(userId);
            if (reload != null) return reload;
            throw concurrent;
        }
    }

    private CachedUserKey getExistingUserMasterKey(String userId) {
        CachedUserKey cached = umkCache.getIfPresent(userId);
        if (cached != null) return cached;

        UserEncryptionKey row = keyRepository.findById(userId).orElse(null);
        if (row == null) return null;

        byte[] wrapAad = ("wrap|" + userId + "|v" + row.getKeyVersion()).getBytes(StandardCharsets.UTF_8);
        byte[] rawUmk;
        try {
            rawUmk = aesGcmDecrypt(new SecretKeySpec(masterKek, "AES"), row.getWrapIv(), wrapAad, row.getWrappedDek());
        } catch (IllegalStateException ex) {
            if (legacyJwtKek == null || !(ex.getCause() instanceof javax.crypto.AEADBadTagException)) {
                throw ex;
            }
            rawUmk = aesGcmDecrypt(new SecretKeySpec(legacyJwtKek, "AES"), row.getWrapIv(), wrapAad, row.getWrappedDek());
            log.warn("Unwrapped user={} kv={} using legacy JWT_SECRET-derived KEK (pre-BRAIN_MASTER_KEY row). "
                    + "Keep JWT_SECRET unchanged until all user keys are re-wrapped onto BRAIN_MASTER_KEY.",
                    userId, row.getKeyVersion());
        }
        CachedUserKey result = new CachedUserKey(rawUmk, row.getKeyVersion());
        umkCache.put(userId, result);
        return result;
    }

    private String buildAad(String userId, String scopeKey, int version, int keyVersion) {
        return "user=" + userId + "|scope=" + scopeKey + "|ver=" + version + "|kv=" + keyVersion;
    }

    private byte[] decodeOrDeriveKek(String raw, String info) {
        byte[] material;
        try {
            byte[] decoded = Base64.getDecoder().decode(raw.trim());
            material = decoded.length >= 32 ? decoded : raw.getBytes(StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            material = raw.getBytes(StandardCharsets.UTF_8);
        }
        return hkdfSha256(material, "dme-static-kek-salt".getBytes(StandardCharsets.UTF_8), info);
    }

    /**
     * RFC 5869 HKDF-HMAC-SHA256 returning 32 bytes for AES-256 (reuses ThreadLocal Mac).
     */
    byte[] hkdfSha256(byte[] ikm, byte[] salt, String info) {
        try {
            Mac mac = HMAC_SHA256.get();
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);

            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0x01);
            byte[] out = Arrays.copyOf(mac.doFinal(), KEY_BYTES);
            Arrays.fill(prk, (byte) 0);
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("HKDF-SHA256 derivation failed", e);
        }
    }

    private byte[] pbkdf2(String passphrase, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 derivation failed", e);
        }
    }

    private byte[] aesGcmEncrypt(SecretKeySpec keySpec, byte[] iv, byte[] aad, byte[] plaintext) {
        try {
            Cipher cipher = AES_GCM_CIPHER.get();
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) cipher.updateAAD(aad);
            return cipher.doFinal(plaintext);
        } catch (Exception e) {
            throw new IllegalStateException("AES-256-GCM encryption failed", e);
        }
    }

    private byte[] aesGcmDecrypt(SecretKeySpec keySpec, byte[] iv, byte[] aad, byte[] ciphertext) {
        try {
            Cipher cipher = AES_GCM_CIPHER.get();
            cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) cipher.updateAAD(aad);
            return cipher.doFinal(ciphertext);
        } catch (Exception e) {
            throw new IllegalStateException("AES-256-GCM decryption/authentication failed", e);
        }
    }

    public record EncryptedBlob(byte[] ciphertext, byte[] iv, byte[] hkdfSalt, int keyVersion) {}
    private record CachedUserKey(byte[] keyBytes, int keyVersion) {}
}
