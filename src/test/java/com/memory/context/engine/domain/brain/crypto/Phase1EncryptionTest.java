package com.memory.context.engine.domain.brain.crypto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.brain.entity.UserEncryptionKey;
import com.memory.context.engine.domain.brain.repository.UserEncryptionKeyRepository;
import com.memory.context.engine.domain.media.storage.ChunkedMediaCipher;
import com.memory.context.engine.infrastructure.cache.EncryptedRedisSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class Phase1EncryptionTest {

    private UserEncryptionKeyRepository keyRepo;
    private EnvelopeCryptoService cryptoService;
    private FieldEncryptionService fieldCrypto;
    private ChunkedMediaCipher mediaCipher;

    @BeforeEach
    void setUp() {
        Map<String, UserEncryptionKey> store = new ConcurrentHashMap<>();
        keyRepo = mock(UserEncryptionKeyRepository.class);
        when(keyRepo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0))));
        when(keyRepo.save(any(UserEncryptionKey.class))).thenAnswer(inv -> {
            UserEncryptionKey k = inv.getArgument(0);
            store.put(k.getUserId(), k);
            return k;
        });
        doAnswer(inv -> {
            store.remove((String) inv.getArgument(0));
            return null;
        }).when(keyRepo).deleteById(anyString());

        cryptoService = new EnvelopeCryptoService(keyRepo, new MockEnvironment());
        ReflectionTestUtils.setField(cryptoService, "configuredMasterKey",
                Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        cryptoService.init();

        fieldCrypto = new FieldEncryptionService(cryptoService, new ObjectMapper());
        mediaCipher = new ChunkedMediaCipher(cryptoService);
    }

    @Test
    void prodProfileFailsFastWhenMasterKeyMissingOrShort() {
        MockEnvironment prodEnv = new MockEnvironment().withProperty("dummy", "1");
        prodEnv.setActiveProfiles("prod");

        EnvelopeCryptoService missing = new EnvelopeCryptoService(keyRepo, prodEnv);
        assertThatThrownBy(missing::init)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BRAIN_MASTER_KEY");

        EnvelopeCryptoService tooShort = new EnvelopeCryptoService(keyRepo, prodEnv);
        ReflectionTestUtils.setField(tooShort, "configuredMasterKey", "short-key");
        assertThatThrownBy(tooShort::init)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("too short");
    }

    @Test
    void fieldEncryptionRoundTripIdempotencyDualReadAndBlindTokens() {
        String plain = "Deep work architecture specification with Postgres HNSW";
        String enc = fieldCrypto.encrypt("alice", FieldEncryptionService.SCOPE_MEM_CONTENT, plain);

        assertThat(enc).startsWith(FieldEncryptionService.PREFIX);
        assertThat(enc).doesNotContain("Postgres");
        assertThat(enc).doesNotContain("architecture");
        // Idempotent: re-encrypting never double-wraps
        assertThat(fieldCrypto.encrypt("alice", FieldEncryptionService.SCOPE_MEM_CONTENT, enc)).isEqualTo(enc);
        // Decrypt succeeds for matching user + scope
        assertThat(fieldCrypto.decrypt("alice", FieldEncryptionService.SCOPE_MEM_CONTENT, enc)).isEqualTo(plain);
        // Wrong user or wrong column scope rejected cleanly
        assertThat(fieldCrypto.decrypt("bob", FieldEncryptionService.SCOPE_MEM_CONTENT, enc)).isEmpty();
        assertThat(fieldCrypto.decrypt("alice", FieldEncryptionService.SCOPE_MEM_TITLE, enc)).isEmpty();
        // Legacy plaintext passes through unchanged
        assertThat(fieldCrypto.decrypt("alice", FieldEncryptionService.SCOPE_MEM_TITLE, "Legacy note")).isEqualTo("Legacy note");

        // JSON map encryption
        Map<String, Object> ctx = Map.of("keywords", List.of("postgres", "hnsw"), "mediaType", "text");
        Map<String, Object> encCtx = fieldCrypto.encryptJsonMap("alice", FieldEncryptionService.SCOPE_MEM_CONTEXT, ctx);
        assertThat(FieldEncryptionService.isEncryptedJson(encCtx)).isTrue();
        assertThat(encCtx.toString()).doesNotContain("postgres");
        assertThat(fieldCrypto.decryptJsonMap("alice", FieldEncryptionService.SCOPE_MEM_CONTEXT, encCtx)).isEqualTo(ctx);

        // Keyed blind-index search tokens are deterministic per user and isolated across users
        String[] aliceDocTokens = fieldCrypto.computeBlindTokens("alice", "Postgres HNSW", "vector search");
        String[] aliceQueryTokens = fieldCrypto.computeQueryBlindTokens("alice", "hnsw search");
        String[] bobQueryTokens = fieldCrypto.computeQueryBlindTokens("bob", "hnsw search");
        assertThat(aliceDocTokens).doesNotContain("hnsw", "postgres", "vector");
        assertThat(Arrays.asList(aliceDocTokens)).containsAll(Arrays.asList(aliceQueryTokens));
        assertThat(aliceQueryTokens).doesNotContainAnyElementsOf(Arrays.asList(bobQueryTokens));
    }

    @Test
    void chunkedMediaCipherSupportsMultiChunkRangeSeekingAndTamperRejection() {
        // 600 KB payload spanning 3 chunks (256 KB + 256 KB + 88 KB)
        byte[] payload = new byte[600_000];
        new Random(42).nextBytes(payload);
        String key = "media/opaque-uuid.enc";

        byte[] encrypted = mediaCipher.encrypt("alice", key, payload);
        assertThat(mediaCipher.isEncrypted(encrypted)).isTrue();
        assertThat(encrypted.length).isEqualTo(
                ChunkedMediaCipher.HEADER_BYTES + payload.length + (3 * ChunkedMediaCipher.CHUNK_OVERHEAD));

        // Full decrypt matches byte-for-byte
        assertThat(mediaCipher.decryptFull("alice", key, encrypted)).isEqualTo(payload);

        // Cross-chunk range seek (bytes 260,000 .. 530,000 touches chunks 0, 1, 2)
        ChunkedMediaCipher.Header hdr = mediaCipher.parseHeader(encrypted);
        long start = 260_000;
        long end = 530_000;
        var spec = mediaCipher.computeEncryptedSlice(hdr, start, end);
        assertThat(spec.firstChunk()).isEqualTo(0);
        assertThat(spec.lastChunk()).isEqualTo(2);
        byte[] encSlice = Arrays.copyOfRange(encrypted, (int) spec.encStartByte(), (int) spec.encEndByte() + 1);
        byte[] rangePlain = mediaCipher.decryptRange("alice", key, hdr, start, end, spec.firstChunk(), encSlice);
        assertThat(rangePlain).isEqualTo(Arrays.copyOfRange(payload, (int) start, (int) end + 1));

        // Mid-single-chunk seek fetches ONLY chunk 1 (~256 KB instead of 600 KB)
        long s2 = 300_000;
        long e2 = 300_127;
        var spec2 = mediaCipher.computeEncryptedSlice(hdr, s2, e2);
        assertThat(spec2.firstChunk()).isEqualTo(1);
        assertThat(spec2.lastChunk()).isEqualTo(1);
        byte[] encSlice2 = Arrays.copyOfRange(encrypted, (int) spec2.encStartByte(), (int) spec2.encEndByte() + 1);
        assertThat(mediaCipher.decryptRange("alice", key, hdr, s2, e2, spec2.firstChunk(), encSlice2))
                .isEqualTo(Arrays.copyOfRange(payload, (int) s2, (int) e2 + 1));

        // Cross-tenant & cross-object key binding reject decryption
        assertThatThrownBy(() -> mediaCipher.decryptFull("bob", key, encrypted))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mediaCipher.decryptFull("alice", "media/other.enc", encrypted))
                .isInstanceOf(IllegalStateException.class);

        // Legacy unencrypted bytes pass through unchanged
        byte[] legacy = "legacy-png-bytes".getBytes(StandardCharsets.UTF_8);
        assertThat(mediaCipher.decryptFull("alice", "legacy/file.png", legacy)).isEqualTo(legacy);
    }

    @Test
    void encryptedRedisSerializerProtectsValuesAndMissesOnLegacyOrTamperedData() {
        EncryptedRedisSerializer ser = new EncryptedRedisSerializer(
                new GenericJackson2JsonRedisSerializer(), cryptoService);

        Map<String, String> value = new HashMap<>(Map.of("secret", "Sensitive user memory answer"));
        byte[] encoded1 = ser.serialize(value);
        byte[] encoded2 = ser.serialize(value);

        assertThat(encoded1).isNotEqualTo(encoded2); // fresh random IV per write
        assertThat(new String(encoded1, StandardCharsets.UTF_8)).doesNotContain("Sensitive");
        assertThat(ser.deserialize(encoded1)).isEqualTo(value);

        // Legacy plaintext JSON value gracefully returns null (cache miss)
        assertThat(ser.deserialize("{\"secret\":\"legacy\"}".getBytes(StandardCharsets.UTF_8))).isNull();

        // Tampered ciphertext gracefully returns null (fail-open cache miss)
        byte[] tampered = encoded1.clone();
        tampered[tampered.length - 1] ^= 0x55;
        assertThat(ser.deserialize(tampered)).isNull();
    }
}
