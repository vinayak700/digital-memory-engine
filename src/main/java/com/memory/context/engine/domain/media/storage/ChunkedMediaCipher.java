package com.memory.context.engine.domain.media.storage;

import com.memory.context.engine.domain.brain.crypto.EnvelopeCryptoService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Chunked authenticated encryption for media binaries stored in Cloudflare R2 (or Postgres BYTEA fallback).
 *
 * Wire format ("DMEE1" — 38-byte header + independent encrypted chunks):
 * - [0..4]   ASCII magic "DMEE1" (enables zero-downtime dual-read of legacy unencrypted blobs)
 * - [5]      format version (0x01)
 * - [6..9]   chunkSize (int32 BE, default 262,144 = 256 KB)
 * - [10..13] user keyVersion (int32 BE)
 * - [14..29] random 16-byte HKDF salt (per-object unique key)
 * - [30..37] plaintextSize (int64 BE)
 * - Each chunk i: [12-byte random IV][ciphertext + 16-byte GCM tag]
 *
 * Enables O(1) random-access HTTP Range (206 Partial Content) video/audio seeking
 * by fetching and decrypting ONLY the requested 256 KB chunk(s) from Cloudflare R2.
 */
@Component
@RequiredArgsConstructor
public class ChunkedMediaCipher {

    public static final byte[] MAGIC = "DMEE1".getBytes(StandardCharsets.US_ASCII);
    public static final byte FORMAT_VERSION = 1;
    public static final int DEFAULT_CHUNK_SIZE = 262_144; // 256 KB
    public static final int HEADER_BYTES = 38;
    public static final int CHUNK_OVERHEAD = EnvelopeCryptoService.IV_BYTES + EnvelopeCryptoService.TAG_BYTES; // 28 bytes
    private static final String MEDIA_KEY_DOMAIN = "media-object-v1";

    private final EnvelopeCryptoService cryptoService;

    public record Header(int version, int chunkSize, int keyVersion, byte[] salt, long plaintextSize) {
        public long chunkCount() {
            if (plaintextSize <= 0) return 0L;
            return (plaintextSize + chunkSize - 1L) / chunkSize;
        }
    }

    public record EncryptedSliceSpec(long firstChunk, long lastChunk, long encStartByte, long encEndByte) {}

    public boolean isEncrypted(byte[] bytes) {
        if (bytes == null || bytes.length < HEADER_BYTES) {
            return false;
        }
        return bytes[0] == MAGIC[0]
                && bytes[1] == MAGIC[1]
                && bytes[2] == MAGIC[2]
                && bytes[3] == MAGIC[3]
                && bytes[4] == MAGIC[4];
    }

    public Header parseHeader(byte[] bytes) {
        if (!isEncrypted(bytes)) {
            throw new IllegalArgumentException("Not a DMEE1 encrypted media object");
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes, 5, HEADER_BYTES - 5);
        int version = buf.get() & 0xFF;
        if (version != FORMAT_VERSION) {
            throw new IllegalStateException("Unsupported encrypted media format version: " + version);
        }
        int chunkSize = buf.getInt();
        int keyVersion = buf.getInt();
        byte[] salt = new byte[EnvelopeCryptoService.SALT_BYTES];
        buf.get(salt);
        long plaintextSize = buf.getLong();
        if (chunkSize <= 0 || plaintextSize < 0) {
            throw new IllegalStateException("Corrupted DMEE1 header metadata");
        }
        return new Header(version, chunkSize, keyVersion, salt, plaintextSize);
    }

    public byte[] encrypt(String userId, String objectKey, byte[] plaintext) {
        byte[] safePlain = plaintext == null ? new byte[0] : plaintext;
        int keyVersion = cryptoService.getOrCreateUserKeyVersion(userId);
        byte[] salt = cryptoService.randomBytes(EnvelopeCryptoService.SALT_BYTES);
        int chunkSize = DEFAULT_CHUNK_SIZE;
        long totalLen = safePlain.length;
        long chunks = totalLen == 0 ? 0L : (totalLen + chunkSize - 1L) / chunkSize;
        long outLen = HEADER_BYTES + totalLen + (chunks * CHUNK_OVERHEAD);

        byte[] output = new byte[Math.toIntExact(outLen)];
        ByteBuffer out = ByteBuffer.wrap(output);
        out.put(MAGIC);
        out.put(FORMAT_VERSION);
        out.putInt(chunkSize);
        out.putInt(keyVersion);
        out.put(salt);
        out.putLong(totalLen);

        byte[] rawKey = cryptoService.deriveUserDomainKey(userId, MEDIA_KEY_DOMAIN, salt, keyVersion);
        SecretKeySpec keySpec = new SecretKeySpec(rawKey, "AES");
        try {
            int offset = 0;
            int chunkIdx = 0;
            while (offset < safePlain.length) {
                int len = Math.min(chunkSize, safePlain.length - offset);
                byte[] chunkPlain = Arrays.copyOfRange(safePlain, offset, offset + len);
                byte[] iv = cryptoService.randomBytes(EnvelopeCryptoService.IV_BYTES);
                byte[] aad = chunkAad(userId, objectKey, chunkIdx, totalLen, keyVersion);
                byte[] ct = cryptoService.encryptWithKey(keySpec, iv, aad, chunkPlain);
                out.put(iv);
                out.put(ct);
                offset += len;
                chunkIdx++;
            }
            return output;
        } finally {
            Arrays.fill(rawKey, (byte) 0);
        }
    }

    /**
     * Decrypts a complete encrypted blob, or transparently returns legacy unencrypted bytes unchanged.
     */
    public byte[] decryptFull(String userId, String objectKey, byte[] stored) {
        if (stored == null || stored.length == 0 || !isEncrypted(stored)) {
            return stored == null ? new byte[0] : stored;
        }
        Header header = parseHeader(stored);
        if (header.plaintextSize() == 0) {
            return new byte[0];
        }
        byte[] slice = Arrays.copyOfRange(stored, HEADER_BYTES, stored.length);
        return decryptRange(userId, objectKey, header, 0, header.plaintextSize() - 1, 0, slice);
    }

    /**
     * Computes exact encrypted byte offsets in R2 covering plaintext range [startInclusive, endInclusive].
     */
    public EncryptedSliceSpec computeEncryptedSlice(Header header, long startInclusive, long endInclusive) {
        long chunkSize = header.chunkSize();
        long firstChunk = startInclusive / chunkSize;
        long lastChunk = endInclusive / chunkSize;
        long encChunkStride = chunkSize + CHUNK_OVERHEAD;

        long encStart = HEADER_BYTES + (firstChunk * encChunkStride);
        long lastChunkPlainStart = lastChunk * chunkSize;
        long lastChunkPlainLen = Math.min(chunkSize, header.plaintextSize() - lastChunkPlainStart);
        long encEnd = HEADER_BYTES + (lastChunk * encChunkStride) + lastChunkPlainLen + CHUNK_OVERHEAD - 1L;
        return new EncryptedSliceSpec(firstChunk, lastChunk, encStart, encEnd);
    }

    /**
     * Decrypts only the encrypted chunks covering [startInclusive, endInclusive] and slices exact requested bytes.
     */
    public byte[] decryptRange(
            String userId,
            String objectKey,
            Header header,
            long startInclusive,
            long endInclusive,
            long firstChunk,
            byte[] encryptedSlice) {
        int requestedLen = Math.toIntExact(endInclusive - startInclusive + 1L);
        byte[] result = new byte[requestedLen];
        byte[] rawKey = cryptoService.deriveUserDomainKey(userId, MEDIA_KEY_DOMAIN, header.salt(), header.keyVersion());
        SecretKeySpec keySpec = new SecretKeySpec(rawKey, "AES");
        try {
            long chunkSize = header.chunkSize();
            long encOffset = 0;
            long chunkIdx = firstChunk;
            int outOffset = 0;

            while (outOffset < requestedLen) {
                long chunkPlainStart = chunkIdx * chunkSize;
                int chunkPlainLen = Math.toIntExact(Math.min(chunkSize, header.plaintextSize() - chunkPlainStart));
                int encChunkLen = chunkPlainLen + CHUNK_OVERHEAD;
                if (encOffset + encChunkLen > encryptedSlice.length) {
                    throw new IllegalStateException("Truncated encrypted media chunk " + chunkIdx);
                }
                byte[] iv = Arrays.copyOfRange(encryptedSlice, (int) encOffset, (int) encOffset + EnvelopeCryptoService.IV_BYTES);
                byte[] ct = Arrays.copyOfRange(encryptedSlice, (int) encOffset + EnvelopeCryptoService.IV_BYTES, (int) encOffset + encChunkLen);
                byte[] aad = chunkAad(userId, objectKey, chunkIdx, header.plaintextSize(), header.keyVersion());
                byte[] plainChunk = cryptoService.decryptWithKey(keySpec, iv, aad, ct);

                long copyStartInChunk = Math.max(0L, startInclusive - chunkPlainStart);
                long copyEndInChunk = Math.min(chunkPlainLen, endInclusive - chunkPlainStart + 1L);
                int copyLen = Math.toIntExact(copyEndInChunk - copyStartInChunk);
                System.arraycopy(plainChunk, (int) copyStartInChunk, result, outOffset, copyLen);

                outOffset += copyLen;
                encOffset += encChunkLen;
                chunkIdx++;
            }
            return result;
        } finally {
            Arrays.fill(rawKey, (byte) 0);
        }
    }

    private byte[] chunkAad(String userId, String objectKey, long chunkIdx, long plaintextSize, int keyVersion) {
        String keyPart = objectKey == null ? "pg" : objectKey;
        return ("user=" + userId + "|obj=" + keyPart + "|chunk=" + chunkIdx + "|total=" + plaintextSize + "|kv=" + keyVersion)
                .getBytes(StandardCharsets.UTF_8);
    }
}
