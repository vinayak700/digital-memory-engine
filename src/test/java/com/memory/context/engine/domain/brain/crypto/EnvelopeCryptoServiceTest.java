package com.memory.context.engine.domain.brain.crypto;

import com.memory.context.engine.domain.brain.entity.UserEncryptionKey;
import com.memory.context.engine.domain.brain.repository.UserEncryptionKeyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class EnvelopeCryptoServiceTest {

    private Map<String, UserEncryptionKey> keyStore;
    private EnvelopeCryptoService cryptoService;

    @BeforeEach
    void setUp() {
        keyStore = new ConcurrentHashMap<>();
        UserEncryptionKeyRepository repo = mock(UserEncryptionKeyRepository.class);
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(keyStore.get(inv.getArgument(0))));
        when(repo.save(any(UserEncryptionKey.class))).thenAnswer(inv -> {
            UserEncryptionKey k = inv.getArgument(0);
            keyStore.put(k.getUserId(), k);
            return k;
        });
        doAnswer(inv -> {
            keyStore.remove((String) inv.getArgument(0));
            return null;
        }).when(repo).deleteById(anyString());

        cryptoService = new EnvelopeCryptoService(repo);
        ReflectionTestUtils.setField(cryptoService, "configuredMasterKey",
                Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        cryptoService.init();
    }

    @Test
    void roundTripEncryptDecryptAndUniqueIvPerWrite() {
        byte[] plaintext = "{\"principle\":\"Always write specs before coding\"}".getBytes(StandardCharsets.UTF_8);

        var blob1 = cryptoService.encrypt("alice", "GLOBAL", 1, plaintext);
        var blob2 = cryptoService.encrypt("alice", "GLOBAL", 1, plaintext);

        assertThat(blob1.ciphertext()).isNotEqualTo(blob2.ciphertext());
        assertThat(blob1.iv()).isNotEqualTo(blob2.iv());
        assertThat(blob1.hkdfSalt()).isNotEqualTo(blob2.hkdfSalt());

        byte[] decrypted = cryptoService.decrypt("alice", "GLOBAL", 1, blob1);
        assertThat(decrypted).isEqualTo(plaintext);
    }

    @Test
    void aadTamperingRejectsCrossTenantScopeOrVersionSwap() {
        byte[] plaintext = "Secret cognitive weights".getBytes(StandardCharsets.UTF_8);
        var blob = cryptoService.encrypt("alice", "GLOBAL", 2, plaintext);

        // Wrong user
        assertThatThrownBy(() -> cryptoService.decrypt("bob", "GLOBAL", 2, blob))
                .isInstanceOf(IllegalStateException.class);
        // Wrong scope
        assertThatThrownBy(() -> cryptoService.decrypt("alice", "SEG:99", 2, blob))
                .isInstanceOf(IllegalStateException.class);
        // Wrong version
        assertThatThrownBy(() -> cryptoService.decrypt("alice", "GLOBAL", 3, blob))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cryptoShreddingPermanentlyPreventsDecryption() {
        byte[] plaintext = "Will become unrecoverable".getBytes(StandardCharsets.UTF_8);
        var blob = cryptoService.encrypt("charlie", "GLOBAL", 1, plaintext);

        cryptoService.shredUserKey("charlie");

        assertThat(keyStore).doesNotContainKey("charlie");
        assertThatThrownBy(() -> cryptoService.decrypt("charlie", "GLOBAL", 1, blob))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("crypto-shredded");
    }

    @Test
    void passphraseExportProducesDecryptableZeroKnowledgeEnvelope() throws Exception {
        byte[] plaintext = "{\"brain\":\"v3\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> env = cryptoService.exportWithPassphrase(plaintext, "StrongPassphrase!42");

        assertThat(env.get("format")).isEqualTo("dme.encrypted-brain.v1");
        assertThat(env.get("cipher")).isEqualTo("AES-256-GCM");
        assertThat(env.get("kdf")).isEqualTo("PBKDF2WithHmacSHA256");

        byte[] salt = Base64.getDecoder().decode((String) env.get("saltB64"));
        byte[] iv = Base64.getDecoder().decode((String) env.get("ivB64"));
        byte[] ct = Base64.getDecoder().decode((String) env.get("ciphertextB64"));
        int iters = (Integer) env.get("iterations");

        PBEKeySpec spec = new PBEKeySpec("StrongPassphrase!42".toCharArray(), salt, iters, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD("dme-brain-export-v1".getBytes(StandardCharsets.UTF_8));
        assertThat(cipher.doFinal(ct)).isEqualTo(plaintext);
    }

    @Test
    void passphraseExportRejectsShortPassphrase() {
        assertThatThrownBy(() -> cryptoService.exportWithPassphrase("x".getBytes(StandardCharsets.UTF_8), "short"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unwrapsLegacyJwtDerivedUserKeyAfterDedicatedMasterKeyIsAdded() {
        UserEncryptionKeyRepository repo = mock(UserEncryptionKeyRepository.class);
        Map<String, UserEncryptionKey> sharedStore = new ConcurrentHashMap<>();
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(sharedStore.get(inv.getArgument(0))));
        when(repo.save(any(UserEncryptionKey.class))).thenAnswer(inv -> {
            UserEncryptionKey k = inv.getArgument(0);
            sharedStore.put(k.getUserId(), k);
            return k;
        });

        String jwtSecret = "legacy-jwt-secret-value-at-least-32-chars-long";
        String dedicatedKey = Base64.getEncoder().encodeToString(
                "abcdef0123456789abcdef0123456789".getBytes(StandardCharsets.UTF_8));

        EnvelopeCryptoService legacySvc = new EnvelopeCryptoService(repo);
        ReflectionTestUtils.setField(legacySvc, "jwtSecretFallback", jwtSecret);
        legacySvc.init();

        byte[] legacyPlain = "pre-master-key memory".getBytes(StandardCharsets.UTF_8);
        var legacyBlob = legacySvc.encrypt("legacy-user", "mem:content", 1, legacyPlain);
        byte[] oldWrappedDek = sharedStore.get("legacy-user").getWrappedDek().clone();

        EnvelopeCryptoService upgradedSvc = new EnvelopeCryptoService(repo);
        ReflectionTestUtils.setField(upgradedSvc, "configuredMasterKey", dedicatedKey);
        ReflectionTestUtils.setField(upgradedSvc, "jwtSecretFallback", jwtSecret);
        upgradedSvc.init();

        assertThat(upgradedSvc.decrypt("legacy-user", "mem:content", 1, legacyBlob)).isEqualTo(legacyPlain);
        // Read-only fallback must not mutate stored wrapped_dek.
        assertThat(sharedStore.get("legacy-user").getWrappedDek()).isEqualTo(oldWrappedDek);

        // Encrypting new data for legacy user reuses same unwrapped UMK; new user wraps under dedicated master key.
        byte[] newPlainForLegacy = "post-upgrade note".getBytes(StandardCharsets.UTF_8);
        var newBlobForLegacy = upgradedSvc.encrypt("legacy-user", "mem:content", 1, newPlainForLegacy);
        assertThat(legacySvc.decrypt("legacy-user", "mem:content", 1, newBlobForLegacy)).isEqualTo(newPlainForLegacy);

        byte[] newUserPlain = "fresh user note".getBytes(StandardCharsets.UTF_8);
        var newUserBlob = upgradedSvc.encrypt("new-user", "mem:content", 1, newUserPlain);
        assertThatThrownBy(() -> legacySvc.decrypt("new-user", "mem:content", 1, newUserBlob))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AES-256-GCM decryption/authentication failed");
    }

    @Test
    void rejectsLegacyJwtDerivedUserKeyWhenFallbackDisabled() {
        UserEncryptionKeyRepository repo = mock(UserEncryptionKeyRepository.class);
        Map<String, UserEncryptionKey> sharedStore = new ConcurrentHashMap<>();
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(sharedStore.get(inv.getArgument(0))));
        when(repo.save(any(UserEncryptionKey.class))).thenAnswer(inv -> {
            UserEncryptionKey k = inv.getArgument(0);
            sharedStore.put(k.getUserId(), k);
            return k;
        });

        String jwtSecret = "legacy-jwt-secret-value-at-least-32-chars-long";
        String dedicatedKey = Base64.getEncoder().encodeToString(
                "abcdef0123456789abcdef0123456789".getBytes(StandardCharsets.UTF_8));

        EnvelopeCryptoService legacySvc = new EnvelopeCryptoService(repo);
        ReflectionTestUtils.setField(legacySvc, "jwtSecretFallback", jwtSecret);
        legacySvc.init();
        var legacyBlob = legacySvc.encrypt("legacy-user", "mem:content", 1, "secret".getBytes(StandardCharsets.UTF_8));

        EnvelopeCryptoService strictSvc = new EnvelopeCryptoService(repo);
        ReflectionTestUtils.setField(strictSvc, "configuredMasterKey", dedicatedKey);
        ReflectionTestUtils.setField(strictSvc, "jwtSecretFallback", jwtSecret);
        ReflectionTestUtils.setField(strictSvc, "allowLegacyJwtKekFallback", false);
        strictSvc.init();

        assertThatThrownBy(() -> strictSvc.decrypt("legacy-user", "mem:content", 1, legacyBlob))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AES-256-GCM decryption/authentication failed");
    }
}
