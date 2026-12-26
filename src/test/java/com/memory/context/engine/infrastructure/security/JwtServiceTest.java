package com.memory.context.engine.infrastructure.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

class JwtServiceTest {

    private JwtService jwtService;

    @BeforeEach
    void setUp() {
        jwtService = new JwtService();
        ReflectionTestUtils.setField(jwtService, "configuredSecret",
                "super-secret-test-key-that-is-at-least-32-bytes-long!");
        ReflectionTestUtils.setField(jwtService, "accessTokenMinutes", 15L);
        ReflectionTestUtils.setField(jwtService, "refreshTokenDays", 7L);
        jwtService.init();
    }

    @Test
    void generatesAndValidatesAccessToken() {
        String token = jwtService.generateAccessToken("vinayak", "ROLE_USER");
        Claims claims = jwtService.parseAndValidate(token, JwtService.TYPE_ACCESS);

        assertEquals("vinayak", claims.getSubject());
        assertEquals("ROLE_USER", claims.get(JwtService.CLAIM_ROLE, String.class));
    }

    @Test
    void rejectsRefreshTokenUsedAsAccessToken() {
        String refresh = jwtService.generateRefreshToken("vinayak");
        assertThrows(JwtException.class, () -> jwtService.parseAndValidate(refresh, JwtService.TYPE_ACCESS));
    }

    @Test
    void rejectsAccessTokenUsedAsRefreshToken() {
        String access = jwtService.generateAccessToken("vinayak", "ROLE_USER");
        assertThrows(JwtException.class, () -> jwtService.parseAndValidate(access, JwtService.TYPE_REFRESH));
    }
}
