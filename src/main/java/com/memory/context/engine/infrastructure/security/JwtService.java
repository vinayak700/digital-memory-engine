package com.memory.context.engine.infrastructure.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;

/**
 * Issues and verifies short-lived JWT access tokens and longer-lived refresh tokens.
 */
@Slf4j
@Service
public class JwtService {

    public static final String CLAIM_TYPE = "typ";
    public static final String TYPE_ACCESS = "access";
    public static final String TYPE_REFRESH = "refresh";
    public static final String CLAIM_ROLE = "role";

    @Autowired(required = false)
    private Environment environment;

    @Value("${app.jwt.secret:}")
    private String configuredSecret;

    @Value("${app.jwt.access-token-minutes:15}")
    private long accessTokenMinutes;

    @Value("${app.jwt.refresh-token-days:7}")
    private long refreshTokenDays;

    private SecretKey signingKey;

    @PostConstruct
    public void init() {
        if (configuredSecret == null || configuredSecret.isBlank()) {
            if (environment != null && Arrays.stream(environment.getActiveProfiles())
                    .anyMatch(p -> "prod".equalsIgnoreCase(p) || "production".equalsIgnoreCase(p))) {
                throw new IllegalStateException("JWT_SECRET must be configured in production.");
            }
            // Generate an ephemeral key for local dev so the app still starts without crashing,
            // while strongly warning operators to configure JWT_SECRET in production.
            byte[] randomKey = new byte[48];
            new SecureRandom().nextBytes(randomKey);
            this.signingKey = Keys.hmacShaKeyFor(randomKey);
            log.warn("JWT_SECRET is not configured! Using an ephemeral signing key — tokens will invalidate on restart.");
        } else {
            byte[] keyBytes;
            try {
                byte[] decoded = Base64.getDecoder().decode(configuredSecret);
                keyBytes = decoded.length >= 32 ? decoded : configuredSecret.getBytes(StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                keyBytes = configuredSecret.getBytes(StandardCharsets.UTF_8);
            }
            if (keyBytes.length < 32) {
                throw new IllegalStateException("JWT_SECRET must be at least 32 bytes (256 bits) for HS256.");
            }
            this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        }
    }

    public String generateAccessToken(String username, String role) {
        Instant now = Instant.now();
        Instant expiry = now.plusSeconds(accessTokenMinutes * 60);
        return Jwts.builder()
                .id(java.util.UUID.randomUUID().toString())
                .subject(username)
                .claim(CLAIM_TYPE, TYPE_ACCESS)
                .claim(CLAIM_ROLE, role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey)
                .compact();
    }

    public String generateRefreshToken(String username) {
        Instant now = Instant.now();
        Instant expiry = now.plusSeconds(refreshTokenDays * 24 * 60 * 60);
        return Jwts.builder()
                .id(java.util.UUID.randomUUID().toString())
                .subject(username)
                .claim(CLAIM_TYPE, TYPE_REFRESH)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey)
                .compact();
    }

    public Claims parseAndValidate(String token, String expectedType) {
        Claims claims = Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();

        String type = claims.get(CLAIM_TYPE, String.class);
        if (!expectedType.equals(type)) {
            throw new JwtException("Invalid token type: expected " + expectedType);
        }
        return claims;
    }

    public long getAccessTokenExpiresInSeconds() {
        return accessTokenMinutes * 60;
    }

    public long getRefreshTokenMaxAgeSeconds() {
        return refreshTokenDays * 24 * 60 * 60;
    }
}
