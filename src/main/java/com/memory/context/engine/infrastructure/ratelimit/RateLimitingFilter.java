package com.memory.context.engine.infrastructure.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Atomic Redis-based rate limiting filter.
 * Keys on authenticated principal (never spoofable X-User-Id header) or client IP for public endpoints.
 * Falls back to a bounded local Caffeine limiter if Redis is unavailable.
 */
@Slf4j
@Component
public class RateLimitingFilter extends OncePerRequestFilter {

    private static final String RATE_LIMIT_KEY_PREFIX = "rate-limit:";
    private static final int READ_MAX_REQUESTS_PER_MINUTE = 300;
    private static final int WRITE_MAX_REQUESTS_PER_MINUTE = 120;
    private static final int AUTH_MAX_REQUESTS_PER_MINUTE = 20;
    private static final long WINDOW_SECONDS = 60L;
    private static final int LOCAL_FALLBACK_MAX_SIZE = 10_000;

    // Atomic INCR + self-healing EXPIRE returning {currentCount, ttlSeconds}
    private static final DefaultRedisScript<List> INCREMENT_SCRIPT = new DefaultRedisScript<>(
            """
                    local current = redis.call('INCR', KEYS[1])
                    local ttl = redis.call('TTL', KEYS[1])
                    if current == 1 or ttl < 0 then
                        redis.call('EXPIRE', KEYS[1], ARGV[1])
                        ttl = tonumber(ARGV[1])
                        if current > 1 then
                            redis.call('SET', KEYS[1], 1, 'EX', ARGV[1])
                            current = 1
                        end
                    end
                    return {current, ttl}
                    """,
            List.class);

    private final org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final Cache<String, LocalWindow> localFallbackLimiter = Caffeine.newBuilder()
            .maximumSize(LOCAL_FALLBACK_MAX_SIZE)
            .expireAfterWrite(Duration.ofSeconds(WINDOW_SECONDS))
            .build();

    public RateLimitingFilter(
            org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate,
            ObjectMapper objectMapper) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "OPTIONS".equalsIgnoreCase(request.getMethod())
                || path.equals("/")
                || path.startsWith("/actuator")
                || path.equals("/error");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String path = request.getRequestURI();
        String method = request.getMethod();
        boolean isAuthEndpoint = path.startsWith("/api/v1/auth/login")
                || path.startsWith("/api/v1/auth/signup")
                || path.equals("/api/v1/auth/google")
                || path.startsWith("/api/v1/auth/forgot-password")
                || path.startsWith("/api/v1/auth/reset-password")
                || path.startsWith("/api/v1/auth/change-password")
                || path.startsWith("/api/v1/auth/refresh")
                || path.startsWith("/api/v1/auth/logout")
                || path.startsWith("/api/v1/auth/sessions/resolve-limit");
        boolean isReadOnly = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        int limit = isAuthEndpoint
                ? AUTH_MAX_REQUESTS_PER_MINUTE
                : (isReadOnly ? READ_MAX_REQUESTS_PER_MINUTE : WRITE_MAX_REQUESTS_PER_MINUTE);

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String subject;
        if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())) {
            subject = "user:" + auth.getName();
        } else {
            subject = "ip:" + resolveClientIp(request);
        }

        String bucket = isAuthEndpoint ? "auth:" : (isReadOnly ? "api-read:" : "api-write:");
        String key = RATE_LIMIT_KEY_PREFIX + bucket + subject;

        long currentCount;
        long ttl;
        try {
            @SuppressWarnings("unchecked")
            List<Object> result = stringRedisTemplate.execute(
                    INCREMENT_SCRIPT,
                    Collections.singletonList(key),
                    String.valueOf(WINDOW_SECONDS));

            currentCount = 1L;
            ttl = WINDOW_SECONDS;
            if (result != null && result.size() >= 2) {
                if (result.get(0) instanceof Number n) {
                    currentCount = n.longValue();
                }
                if (result.get(1) instanceof Number n && n.longValue() > 0) {
                    ttl = n.longValue();
                }
            }
        } catch (Exception e) {
            log.warn("Redis rate limiting unavailable, using local fallback: {}", e.getMessage());
            long nowSec = Instant.now().getEpochSecond();
            LocalWindow window = localFallbackLimiter.get(key, k -> new LocalWindow(nowSec));
            currentCount = window.count.incrementAndGet();
            long elapsed = Math.max(0L, nowSec - window.windowStartEpochSecond);
            ttl = Math.max(1L, WINDOW_SECONDS - elapsed);
        }

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, limit - currentCount)));
        response.setHeader("X-RateLimit-Reset", String.valueOf(Instant.now().plusSeconds(ttl).getEpochSecond()));

        if (currentCount > limit) {
            log.warn("Rate limit exceeded for {} (count={}, limit={})", key, currentCount, limit);
            sendRateLimitResponse(response, ttl);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private String resolveClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String[] parts = forwarded.split(",");
            for (int i = parts.length - 1; i >= 0; i--) {
                String candidate = parts[i].trim();
                if (!candidate.isEmpty()) {
                    return candidate;
                }
            }
        }
        return request.getRemoteAddr();
    }

    private void sendRateLimitResponse(HttpServletResponse response, long ttlSeconds) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1L, ttlSeconds)));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);

        Map<String, Object> errorBody = Map.of(
                "code", "RATE_LIMIT_EXCEEDED",
                "message", "Too many requests. Please try again later.",
                "retryAfterSeconds", ttlSeconds);

        response.getWriter().write(objectMapper.writeValueAsString(errorBody));
    }

    private static final class LocalWindow {
        private final long windowStartEpochSecond;
        private final AtomicLong count = new AtomicLong(0);

        private LocalWindow(long windowStartEpochSecond) {
            this.windowStartEpochSecond = windowStartEpochSecond;
        }
    }
}
