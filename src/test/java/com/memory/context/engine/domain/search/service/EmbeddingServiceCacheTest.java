package com.memory.context.engine.domain.search.service;

import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmbeddingServiceCacheTest {

    @Test
    void encodeDecodeRoundTripPreservesFloatsAndRejectsBadLength() {
        float[] vec = new float[768];
        for (int i = 0; i < vec.length; i++) {
            vec[i] = (i - 384) * 0.00125f;
        }
        String encoded = EmbeddingService.encodeFloats(vec);
        float[] decoded = EmbeddingService.decodeFloats(encoded, 768);
        assertNotNull(decoded);
        assertArrayEquals(vec, decoded, 1e-7f);
        assertNull(EmbeddingService.decodeFloats(encoded, 512));
    }

    @Test
    void embedQueryCachesNormalizedQueriesInL1() {
        EmbeddingProvider provider = mock(EmbeddingProvider.class);
        when(provider.getProviderName()).thenReturn("gemini");
        when(provider.getDimension()).thenReturn(768);
        float[] sample = new float[768];
        sample[0] = 0.42f;
        when(provider.embedQuery(anyString())).thenReturn(Optional.of(sample));

        EmbeddingService service = new EmbeddingService(
                mock(JdbcTemplate.class),
                mock(ApplicationEventPublisher.class),
                mock(MemoryRepository.class),
                provider);

        var r1 = service.embedQuery("  HikariCP   Pool  ");
        var r2 = service.embedQuery("hikaricp pool");

        assertTrue(r1.isPresent());
        assertTrue(r2.isPresent());
        assertEquals(0.42f, r2.get()[0], 1e-6f);
        verify(provider, times(1)).embedQuery(anyString());
    }

    @Test
    void embedQuerySkipsBlankInput() {
        EmbeddingProvider provider = mock(EmbeddingProvider.class);
        EmbeddingService service = new EmbeddingService(
                mock(JdbcTemplate.class),
                mock(ApplicationEventPublisher.class),
                mock(MemoryRepository.class),
                provider);
        assertTrue(service.embedQuery("   ").isEmpty());
        verifyNoInteractions(provider);
    }
}
