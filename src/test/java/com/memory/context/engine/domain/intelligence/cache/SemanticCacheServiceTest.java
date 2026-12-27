package com.memory.context.engine.domain.intelligence.cache;

import com.memory.context.engine.domain.intelligence.KeywordExtractionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SemanticCacheServiceTest {

    @Mock
    private KeywordExtractionService keywordExtractionService;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private ValueOperations<String, Object> valueOps;
    @Mock
    private SetOperations<String, Object> setOps;

    private SemanticCacheService semanticCacheService;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().when(redisTemplate.opsForSet()).thenReturn(setOps);
        semanticCacheService = new SemanticCacheService(keywordExtractionService, redisTemplate);

        ReflectionTestUtils.setField(semanticCacheService, "similarityThreshold", 0.70);
        ReflectionTestUtils.setField(semanticCacheService, "cacheEnabled", true);
        ReflectionTestUtils.setField(semanticCacheService, "ttlMinutes", 60L);
        ReflectionTestUtils.setField(semanticCacheService, "l1MaxSize", 100);
        semanticCacheService.init();
    }

    @Test
    void testNormalizeQuestionPreservesTechTerms() {
        Set<String> keywords = semanticCacheService.normalizeQuestion("What is the capital of France in C++?");

        assertTrue(keywords.contains("capital"));
        assertTrue(keywords.contains("france"));
        assertTrue(keywords.contains("c++"));
        assertFalse(keywords.contains("what"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testStoreUsesUserScopedNamespace() {
        org.springframework.data.redis.connection.RedisConnection conn =
                mock(org.springframework.data.redis.connection.RedisConnection.class);
        org.springframework.data.redis.connection.RedisStringCommands strCmd =
                mock(org.springframework.data.redis.connection.RedisStringCommands.class);
        org.springframework.data.redis.connection.RedisSetCommands setCmd =
                mock(org.springframework.data.redis.connection.RedisSetCommands.class);
        org.springframework.data.redis.connection.RedisKeyCommands keyCmd =
                mock(org.springframework.data.redis.connection.RedisKeyCommands.class);
        org.springframework.data.redis.serializer.RedisSerializer<Object> ser =
                mock(org.springframework.data.redis.serializer.RedisSerializer.class);
        when(conn.stringCommands()).thenReturn(strCmd);
        when(conn.setCommands()).thenReturn(setCmd);
        when(conn.keyCommands()).thenReturn(keyCmd);
        doReturn(ser).when(redisTemplate).getValueSerializer();
        when(ser.serialize(any())).thenAnswer(inv -> inv.getArgument(0).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(redisTemplate.executePipelined(any(org.springframework.data.redis.core.RedisCallback.class)))
                .thenAnswer(inv -> {
                    org.springframework.data.redis.core.RedisCallback<Object> cb = inv.getArgument(0);
                    cb.doInRedis(conn);
                    return List.of();
                });

        semanticCacheService.store("gemini-answers", "alice", "apple pie", "Apple pie is delicious.", 1.0);

        String ns = "gemini-answers:alice";
        String expectedEntryKey = "semantic:entry:" + ns + ":" + SemanticCacheService.hashToken(ns, "entry|apple_pie");
        String expectedAppleKey = "semantic:inverted:" + ns + ":" + SemanticCacheService.hashToken(ns, "apple");
        String expectedPieKey = "semantic:inverted:" + ns + ":" + SemanticCacheService.hashToken(ns, "pie");

        verify(redisTemplate, times(1)).executePipelined(any(org.springframework.data.redis.core.RedisCallback.class));
        verify(strCmd).setEx(
                argThat(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8).equals(expectedEntryKey)),
                anyLong(),
                any(byte[].class));
        byte[] expectedEntryBytes = expectedEntryKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        verify(setCmd).sAdd(
                argThat(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8).equals(expectedAppleKey)),
                eq(expectedEntryBytes));
        verify(setCmd).sAdd(
                argThat(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8).equals(expectedPieKey)),
                eq(expectedEntryBytes));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testLookupHitsSameUser() {
        org.springframework.data.redis.connection.RedisConnection conn =
                mock(org.springframework.data.redis.connection.RedisConnection.class);
        org.springframework.data.redis.connection.RedisSetCommands setCmd =
                mock(org.springframework.data.redis.connection.RedisSetCommands.class);
        when(conn.setCommands()).thenReturn(setCmd);
        String ns = "gemini-answers:alice";
        String entryKey = "semantic:entry:" + ns + ":" + SemanticCacheService.hashToken(ns, "entry|apple_pie");
        when(setCmd.sUnion(any(byte[][].class)))
                .thenReturn(Set.of(entryKey.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        when(redisTemplate.execute(any(org.springframework.data.redis.core.RedisCallback.class)))
                .thenAnswer(inv -> ((org.springframework.data.redis.core.RedisCallback<Object>) inv.getArgument(0)).doInRedis(conn));

        SemanticCacheEntry mockEntry = new SemanticCacheEntry(
                "apple pie is good", Set.of("apple", "pie"), "Alice Answer", 1.0);
        when(valueOps.multiGet(anyList())).thenReturn(List.of(mockEntry));

        SemanticCacheResult result = semanticCacheService.lookup("gemini-answers", "alice", "apple pie");

        assertTrue(result.isHit());
        assertEquals("Alice Answer", result.getCachedValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testCrossUserCacheIsolationPreventsLeak() {
        org.springframework.data.redis.connection.RedisConnection conn =
                mock(org.springframework.data.redis.connection.RedisConnection.class);
        org.springframework.data.redis.connection.RedisSetCommands setCmd =
                mock(org.springframework.data.redis.connection.RedisSetCommands.class);
        when(conn.setCommands()).thenReturn(setCmd);
        // Even if Redis somehow returned Alice's key, Bob's lookup must filter it out strictly.
        when(setCmd.sUnion(any(byte[][].class)))
                .thenReturn(Set.of("semantic:entry:gemini-answers:alice:deadbeef".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        when(redisTemplate.execute(any(org.springframework.data.redis.core.RedisCallback.class)))
                .thenAnswer(inv -> ((org.springframework.data.redis.core.RedisCallback<Object>) inv.getArgument(0)).doInRedis(conn));

        SemanticCacheResult bobResult = semanticCacheService.lookup("gemini-answers", "bob", "apple pie");

        assertFalse(bobResult.isHit());
        verify(valueOps, never()).multiGet(anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testLookupMissWhenInvertedIndexEmpty() {
        org.springframework.data.redis.connection.RedisConnection conn =
                mock(org.springframework.data.redis.connection.RedisConnection.class);
        org.springframework.data.redis.connection.RedisSetCommands setCmd =
                mock(org.springframework.data.redis.connection.RedisSetCommands.class);
        when(conn.setCommands()).thenReturn(setCmd);
        when(setCmd.sUnion(any(byte[][].class))).thenReturn(Collections.emptySet());
        when(redisTemplate.execute(any(org.springframework.data.redis.core.RedisCallback.class)))
                .thenAnswer(inv -> ((org.springframework.data.redis.core.RedisCallback<Object>) inv.getArgument(0)).doInRedis(conn));

        SemanticCacheResult result = semanticCacheService.lookup("gemini-answers", "alice", "unknown topic");

        assertFalse(result.isHit());
    }
}
