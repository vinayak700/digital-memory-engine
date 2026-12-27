package com.memory.context.engine.infrastructure.cache;

import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Encrypts Redis cache payloads at rest using AES-256-GCM with an HKDF-derived cache subkey.
 * Format: "DMEC1" (5 bytes) + 12-byte random IV + ciphertext (includes 16-byte GCM tag).
 * Legacy unencrypted pre-deploy cache values cleanly miss (return null) so upgrades require zero Redis flush.
 */
public class EncryptedRedisSerializer implements RedisSerializer<Object> {

    private static final byte[] MAGIC = "DMEC1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] AAD = "dme-redis-val-v1".getBytes(StandardCharsets.UTF_8);

    private final RedisSerializer<Object> delegate;
    private final EnvelopeCryptoService cryptoService;

    public EncryptedRedisSerializer(RedisSerializer<Object> delegate, EnvelopeCryptoService cryptoService) {
        this.delegate = delegate;
        this.cryptoService = cryptoService;
    }

    @Override
    public byte[] serialize(Object value) throws SerializationException {
        if (value == null) {
            return new byte[0];
        }
        byte[] jsonBytes = delegate.serialize(value);
        if (jsonBytes == null || jsonBytes.length == 0) {
            return new byte[0];
        }
        byte[] iv = cryptoService.randomBytes(EnvelopeCryptoService.IV_BYTES);
        byte[] ct = cryptoService.encryptWithKey(cryptoService.getRedisCacheKey(), iv, AAD, jsonBytes);
        byte[] packed = new byte[MAGIC.length + iv.length + ct.length];
        System.arraycopy(MAGIC, 0, packed, 0, MAGIC.length);
        System.arraycopy(iv, 0, packed, MAGIC.length, iv.length);
        System.arraycopy(ct, 0, packed, MAGIC.length + iv.length, ct.length);
        return packed;
    }

    @Override
    public Object deserialize(byte[] bytes) throws SerializationException {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        if (!hasMagic(bytes)) {
            // Treat legacy plaintext or stale entries as a clean cache miss (fail-open zero-downtime upgrade)
            return null;
        }
        int ivStart = MAGIC.length;
        int ctStart = ivStart + EnvelopeCryptoService.IV_BYTES;
        if (bytes.length <= ctStart + EnvelopeCryptoService.TAG_BYTES) {
            return null;
        }
        try {
            byte[] iv = Arrays.copyOfRange(bytes, ivStart, ctStart);
            byte[] ct = Arrays.copyOfRange(bytes, ctStart, bytes.length);
            byte[] jsonBytes = cryptoService.decryptWithKey(cryptoService.getRedisCacheKey(), iv, AAD, ct);
            return delegate.deserialize(jsonBytes);
        } catch (RuntimeException ex) {
            // Key rotated or corrupted cache value -> treat as cache miss so app stays fail-open
            return null;
        }
    }

    private boolean hasMagic(byte[] bytes) {
        if (bytes.length < MAGIC.length) return false;
        for (int i = 0; i < MAGIC.length; i++) {
            if (bytes[i] != MAGIC[i]) return false;
        }
        return true;
    }
}
