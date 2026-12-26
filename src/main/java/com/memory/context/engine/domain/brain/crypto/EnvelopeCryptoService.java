package com.memory.context.engine.domain.brain.crypto;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.brain.entity.UserEncryptionKey;
import com.memory.context.engine.domain.brain.repository.UserEncryptionKeyRepository;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Production-grade multi-tenant Envelope Encryption engine:
 * - 3-tier hierarchy: Server Master KEK -> Wrapped Per-User Master Key (UMK) -> HKDF-SHA256 Per-Record DEK
 * - AES-256-GCM with fresh 96-bit random IV per write and strict 128-bit authentication tag
 * - Mandatory AAD binding (userId|scopeKey|version|keyVersion) to block cross-tenant ciphertext swaps
 * - True crypto-shredding via shredUserKey(userId) on account deletion
 * - Bounded Caffeine L1 cache for unwrapped UMKs (5-min TTL, sub-millisecond encryption/decryption)
 * - Zero-knowledge passphrase-encrypted .brain export using PBKDF2WithHmacSHA256 (120k iterations)
 */
@Slf4j
@Service
public class EnvelopeCryptoService {

    public static final String ALGORITHM = "AES-256-GCM + HKDF-SHA256";
    private static final String CIPHER_ALGO = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_BYTES = 12;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final int PBKDF2_ITERATIONS = 120_000;

    private final UserEncryptionKeyRepository keyRepository;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Cache<String, CachedUserKey> umkCache = Caffeine.newBuilder()
            .maximumSize(2000)
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .build();

    @Value("${app.crypto.master-key:}")
    private String configuredMasterKey;

    @Value("${app.jwt.secret:}")
    private String jwtSecretFallback;

    private byte[] masterKek;

    public EnvelopeCryptoService(UserEncryptionKeyRepository keyRepository) {
        this.keyRepository = keyRepository;
    }

    @PostConstruct
    public void init() {
        if (configuredMasterKey != null && !configuredMasterKey.isBlank()) {
            this.masterKek = decodeOrDeriveKek(configuredMasterKey, "dme-master-kek-v1");
            log.info("EnvelopeCryptoService initialized with dedicated BRAIN_MASTER_KEY ({})", ALGORITHM);
        } else if (jwtSecretFallback != null && !jwtSecretFallback.isBlank()) {
            this.masterKek = decodeOrDeriveKek(jwtSecretFallback, "dme-dev-kek-derived-v1");
            log.warn("BRAIN_MASTER_KEY not set — deriving KEK via HKDF from JWT_SECRET. Set BRAIN_MASTER_KEY in production!");
        } else {
            byte[] ephemeral = new byte[KEY_BYTES];
            secureRandom.nextBytes(ephemeral);
            this.masterKek = ephemeral;
            log.warn("No BRAIN_MASTER_KEY or JWT_SECRET configured — using ephemeral KEK (local dev only).");
        }
    }

    public EncryptedBlob encrypt(String userId, String scopeKey, int version, byte[] plaintext) {
        CachedUserKey umk = getOrCreateUserMasterKey(userId);
        byte[] salt = new byte[SALT_BYTES];
        secureRandom.nextBytes(salt);

        String aad = buildAad(userId, scopeKey, version, umk.keyVersion());
        byte[] dek = hkdfSha256(umk.keyBytes(), salt, aad);
        byte[] iv = new byte[IV_BYTES];
        secureRandom.nextBytes(iv);

        byte[] ciphertext = aesGcmEncrypt(dek, iv, aad.getBytes(StandardCharsets.UTF_8), plaintext);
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
            return aesGcmDecrypt(dek, blob.iv(), aad.getBytes(StandardCharsets.UTF_8), blob.ciphertext());
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    /**
     * Permanently destroys a user's wrapped master key (crypto-shredding).
     * Every encrypted Brain Model snapshot for that user becomes mathematically unrecoverable.
     */
    @Transactional
    public void shredUserKey(String userId) {
        umkCache.invalidate(userId);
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
        byte[] ciphertext = aesGcmEncrypt(key, iv, aad, plaintext);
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
        byte[] wrapped = aesGcmEncrypt(masterKek, wrapIv, wrapAad, rawUmk);

        UserEncryptionKey saved = keyRepository.save(UserEncryptionKey.builder()
                .userId(userId)
                .wrappedDek(wrapped)
                .wrapIv(wrapIv)
                .keyVersion(1)
                .build());

        CachedUserKey result = new CachedUserKey(rawUmk, saved.getKeyVersion());
        umkCache.put(userId, result);
        return result;
    }

    private CachedUserKey getExistingUserMasterKey(String userId) {
        CachedUserKey cached = umkCache.getIfPresent(userId);
        if (cached != null) return cached;

        UserEncryptionKey row = keyRepository.findById(userId).orElse(null);
        if (row == null) return null;

        byte[] wrapAad = ("wrap|" + userId + "|v" + row.getKeyVersion()).getBytes(StandardCharsets.UTF_8);
        byte[] rawUmk = aesGcmDecrypt(masterKek, row.getWrapIv(), wrapAad, row.getWrappedDek());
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
     * RFC 5869 HKDF-HMAC-SHA256 returning 32 bytes for AES-256.
     */
    byte[] hkdfSha256(byte[] ikm, byte[] salt, String info) {
        try {
            Mac extract = Mac.getInstance("HmacSHA256");
            extract.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] prk = extract.doFinal(ikm);

            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            expand.update(info.getBytes(StandardCharsets.UTF_8));
            expand.update((byte) 0x01);
            return Arrays.copyOf(expand.doFinal(), KEY_BYTES);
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

    private byte[] aesGcmEncrypt(byte[] key, byte[] iv, byte[] aad, byte[] plaintext) {
        try {
            Cipher cipher = Cipher.getInstance(CIPHER_ALGO);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) cipher.updateAAD(aad);
            return cipher.doFinal(plaintext);
        } catch (Exception e) {
            throw new IllegalStateException("AES-256-GCM encryption failed", e);
        }
    }

    private byte[] aesGcmDecrypt(byte[] key, byte[] iv, byte[] aad, byte[] ciphertext) {
        try {
            Cipher cipher = Cipher.getInstance(CIPHER_ALGO);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null && aad.length > 0) cipher.updateAAD(aad);
            return cipher.doFinal(ciphertext);
        } catch (Exception e) {
            throw new IllegalStateException("AES-256-GCM decryption/authentication failed", e);
        }
    }

    public record EncryptedBlob(byte[] ciphertext, byte[] iv, byte[] hkdfSalt, int keyVersion) {}
    private record CachedUserKey(byte[] keyBytes, int keyVersion) {}
}
