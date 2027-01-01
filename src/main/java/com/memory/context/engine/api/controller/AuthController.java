package com.memory.context.engine.api.controller;

import com.memory.context.engine.domain.memory.service.MemoryService;
import com.memory.context.engine.domain.user.entity.PasswordResetToken;
import com.memory.context.engine.domain.user.entity.RefreshToken;
import com.memory.context.engine.domain.user.entity.User;
import com.memory.context.engine.domain.user.repository.PasswordResetTokenRepository;
import com.memory.context.engine.domain.user.repository.RefreshTokenRepository;
import com.memory.context.engine.domain.user.repository.UserRepository;
import com.memory.context.engine.infrastructure.security.CustomUserDetailsService;
import com.memory.context.engine.infrastructure.security.JwtService;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private static final String REFRESH_COOKIE_NAME = "dme_refresh_token";
    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final Duration LOCKOUT_DURATION = Duration.ofMinutes(15);
    private static final Duration RESET_TOKEN_TTL = Duration.ofMinutes(30);
    private static final Set<String> COMMON_PASSWORDS = Set.of(
            "password1!", "password123!", "qwerty123!", "welcome1!", "admin123!", "letmein1!");

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final MemoryService memoryService;
    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;
    private final com.memory.context.engine.infrastructure.security.GoogleAuthService googleAuthService;
    private final SecureRandom secureRandom = new SecureRandom();

    @Value("${app.jwt.cookie-secure:false}")
    private boolean cookieSecure;

    @Value("${app.jwt.cookie-same-site:Lax}")
    private String cookieSameSite;

    @Value("${app.auth.expose-dev-reset-token:false}")
    private boolean exposeDevResetToken;

    @Value("${app.auth.max-devices:2}")
    private int maxDevices;

    @Value("${app.cors.allowed-origins:http://localhost:5173,http://localhost:3000}")
    private String allowedOrigins;

    private static final String REDIS_SESSION_LIMIT_PREFIX = "dme:sesslimit:";
    private static final Duration SESSION_LIMIT_TTL = Duration.ofMinutes(5);
    private static final java.util.regex.Pattern CHALLENGE_VALUE_PATTERN = java.util.regex.Pattern.compile("^(\\d+):(true|false)$");

    private record PendingSessionChallenge(Long userId, boolean rememberMe) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    private final com.github.benmanes.caffeine.cache.Cache<String, PendingSessionChallenge> sessionLimitChallenges =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(5_000)
                    .expireAfterWrite(SESSION_LIMIT_TTL)
                    .build();

    private static String challengeKeyHash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void putSessionChallenge(String token, PendingSessionChallenge challenge) {
        String keyHash = challengeKeyHash(token);
        if (stringRedisTemplate != null) {
            try {
                stringRedisTemplate.opsForValue().set(
                        REDIS_SESSION_LIMIT_PREFIX + keyHash,
                        challenge.userId() + ":" + challenge.rememberMe(),
                        SESSION_LIMIT_TTL);
                return; // Never mirror into L1 when Redis succeeds (prevents cross-replica replay).
            } catch (Exception e) {
                log.debug("Redis session-limit challenge store fell back to L1: {}", e.getMessage());
            }
        }
        sessionLimitChallenges.put(keyHash, challenge);
    }

    /** Atomically claims and removes a single-use challenge token to block concurrent replay bypasses. */
    private PendingSessionChallenge claimSessionChallenge(String token) {
        if (token == null || token.length() < 16 || token.length() > 160) {
            return null;
        }
        String keyHash = challengeKeyHash(token);
        if (stringRedisTemplate != null) {
            try {
                String raw = stringRedisTemplate.opsForValue().getAndDelete(REDIS_SESSION_LIMIT_PREFIX + keyHash);
                if (raw == null) {
                    // Redis is healthy and token was absent/already consumed — never fall back to L1.
                    return null;
                }
                var matcher = CHALLENGE_VALUE_PATTERN.matcher(raw);
                if (!matcher.matches()) {
                    return null;
                }
                return new PendingSessionChallenge(Long.parseLong(matcher.group(1)), Boolean.parseBoolean(matcher.group(2)));
            } catch (Exception e) {
                log.debug("Redis session-limit challenge claim fell back to L1: {}", e.getMessage());
            }
        }
        return sessionLimitChallenges.asMap().remove(keyHash);
    }

    @GetMapping("/google/config")
    public ResponseEntity<Map<String, Object>> googleConfig() {
        return ResponseEntity.ok(Map.of(
                "enabled", googleAuthService.isEnabled(),
                "clientId", googleAuthService.getClientId()));
    }

    @PostMapping("/google")
    @Transactional
    public ResponseEntity<?> googleAuth(
            @RequestBody GoogleAuthRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse response) {
        try {
            var profile = googleAuthService.verifyIdToken(request != null ? request.getCredential() : null);

            User user = userRepository.findByGoogleSub(profile.sub()).orElse(null);
            boolean isNew = false;

            if (user == null) {
                // Safe auto-link if an account with the exact verified Google email already exists
                user = userRepository.findByEmailIgnoreCase(profile.email()).orElse(null);
                if (user != null) {
                    if (user.getGoogleSub() != null && !user.getGoogleSub().equals(profile.sub())) {
                        return ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of("message", "That email is already linked to a different Google account."));
                    }
                    if (!user.isEmailVerified()) {
                        return ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(Map.of("message", "An unverified account already uses this email. Sign in with your password and link Google in Account Settings."));
                    }
                    user.setGoogleSub(profile.sub());
                    user.setGoogleEmail(profile.email());
                    user.setEmailVerified(true);
                    if (profile.pictureUrl() != null) user.setAvatarUrl(profile.pictureUrl());
                    user.setAuthProvider(user.isHasPassword() ? "LINKED" : "GOOGLE");
                } else {
                    String username = generateUniqueUsername(profile.email());
                    String randomSecret = UUID.randomUUID().toString() + UUID.randomUUID();
                    user = User.builder()
                            .username(username)
                            .email(profile.email())
                            .displayName(profile.name())
                            .emailVerified(true)
                            .googleSub(profile.sub())
                            .googleEmail(profile.email())
                            .avatarUrl(profile.pictureUrl())
                            .authProvider("GOOGLE")
                            .hasPassword(false)
                            .password(passwordEncoder.encode(randomSecret))
                            .role("ROLE_USER")
                            .enabled(true)
                            .lastLoginAt(Instant.now())
                            .build();
                    isNew = true;
                }
            } else {
                user.setGoogleEmail(profile.email());
                if (profile.pictureUrl() != null) user.setAvatarUrl(profile.pictureUrl());
            }

            if (!user.isEnabled()) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(Map.of("message", "This account has been disabled."));
            }

            user.setLastLoginAt(Instant.now());
            user.setFailedLoginAttempts(0);
            user.setLockedUntil(null);
            user = userRepository.save(user);
            userDetailsService.evict(user);

            boolean rememberMe = request == null || !Boolean.FALSE.equals(request.getRememberMe());
            ResponseEntity<?> limitResp = checkDeviceLimit(user, rememberMe);
            if (limitResp != null) {
                return limitResp;
            }
            AuthResponse auth = issueSession(user, rememberMe, httpRequest, response);
            log.info("Google auth succeeded: username={} isNew={}", user.getUsername(), isNew);
            return ResponseEntity.status(isNew ? HttpStatus.CREATED : HttpStatus.OK).body(auth);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/google/link")
    @Transactional
    public ResponseEntity<?> linkGoogle(
            @AuthenticationPrincipal User user,
            @RequestBody GoogleAuthRequest request) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not authenticated"));
        }
        try {
            var profile = googleAuthService.verifyIdToken(request != null ? request.getCredential() : null);
            User existingOwner = userRepository.findByGoogleSub(profile.sub()).orElse(null);
            if (existingOwner != null && !existingOwner.getId().equals(user.getId())) {
                return ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(Map.of("message", "This Google account is already linked to another user."));
            }
            user.setGoogleSub(profile.sub());
            user.setGoogleEmail(profile.email());
            user.setEmailVerified(true);
            if (profile.pictureUrl() != null) user.setAvatarUrl(profile.pictureUrl());
            if (user.getEmail() == null || user.getEmail().isBlank()) user.setEmail(profile.email());
            user.setAuthProvider(user.isHasPassword() ? "LINKED" : "GOOGLE");
            user = userRepository.save(user);
            userDetailsService.evict(user);
            return ResponseEntity.ok(UserDto.from(user));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", ex.getMessage()));
        }
    }

    @DeleteMapping("/google/link")
    @Transactional
    public ResponseEntity<?> unlinkGoogle(@AuthenticationPrincipal User user) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not authenticated"));
        }
        if (user.getGoogleSub() == null) {
            return ResponseEntity.ok(UserDto.from(user));
        }
        if (!user.isHasPassword()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Set a password first before unlinking Google so you don't lock yourself out."));
        }
        user.setGoogleSub(null);
        user.setGoogleEmail(null);
        user.setAuthProvider("LOCAL");
        user = userRepository.save(user);
        userDetailsService.evict(user);
        return ResponseEntity.ok(UserDto.from(user));
    }

    private String generateUniqueUsername(String email) {
        String base = email.split("@")[0].replaceAll("[^a-zA-Z0-9_]", "").toLowerCase();
        if (base.length() < 3) base = "user";
        if (base.length() > 24) base = base.substring(0, 24);
        String candidate = base;
        int n = 1;
        while (userRepository.existsByUsernameIgnoreCase(candidate)) {
            candidate = base + (n++);
        }
        return candidate;
    }

    @PostMapping("/signup")
    @Transactional
    public ResponseEntity<?> signup(
            @Valid @RequestBody SignupRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse response) {
        String username = request.getUsername().trim().toLowerCase(Locale.ROOT);
        String email = request.getEmail().trim().toLowerCase(Locale.ROOT);

        if (username.startsWith("__")) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "That username is reserved"));
        }

        if (userRepository.existsByUsernameIgnoreCase(username)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "That username is already taken"));
        }
        if (userRepository.existsByEmailIgnoreCase(email)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "An account with that email already exists"));
        }

        String passwordError = validateStrongPassword(request.getPassword(), username, email);
        if (passwordError != null) {
            return ResponseEntity.badRequest().body(Map.of("message", passwordError));
        }

        String displayName = (request.getDisplayName() != null && !request.getDisplayName().isBlank())
                ? request.getDisplayName().trim()
                : username;

        User user = User.builder()
                .username(username)
                .email(email)
                .displayName(displayName)
                .emailVerified(false)
                .password(passwordEncoder.encode(request.getPassword()))
                .role("ROLE_USER")
                .enabled(true)
                .lastLoginAt(Instant.now())
                .build();

        user = userRepository.save(user);
        log.info("New user registered: username={}", user.getUsername());

        // Auto-login immediately after signup for modern UX
        AuthResponse auth = issueSession(user, true, httpRequest, response);
        return ResponseEntity.status(HttpStatus.CREATED).body(auth);
    }

    @PostMapping("/login")
    @Transactional
    public ResponseEntity<?> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse response) {
        String rawId = request.resolvedIdentifier();
        if (rawId == null || rawId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "Email or username is required"));
        }

        if (request.getPassword() == null || request.getPassword().length() > 128) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid email/username or password"));
        }

        User user = userRepository.findByIdentifier(rawId.trim()).orElse(null);
        if (user == null) {
            // Timing mitigation: match BCrypt work factor on missing user
            passwordEncoder.matches(request.getPassword(), "$2a$10$7EqJtq98hPqEX7fNZaFWoOhi5E0tF.M5J6y5vT9fJ4V2r4t9z6x0u");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid email/username or password"));
        }

        if (!user.isEnabled()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "This account is disabled"));
        }

        if (user.isCurrentlyLocked()) {
            long minsLeft = Math.max(1, Duration.between(Instant.now(), user.getLockedUntil()).toMinutes() + 1);
            return ResponseEntity.status(HttpStatus.LOCKED)
                    .body(Map.of(
                            "message", "Account temporarily locked due to too many failed attempts. Try again in " + minsLeft + " min.",
                            "lockedUntil", user.getLockedUntil().toString()));
        }

        if (!passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            int attempts = user.getFailedLoginAttempts() + 1;
            user.setFailedLoginAttempts(attempts);
            if (attempts >= MAX_FAILED_ATTEMPTS) {
                user.setLockedUntil(Instant.now().plus(LOCKOUT_DURATION));
                user.setFailedLoginAttempts(0);
                userRepository.save(user);
                userDetailsService.evict(user);
                log.warn("Account locked after {} failed logins: username={}", MAX_FAILED_ATTEMPTS, user.getUsername());
                return ResponseEntity.status(HttpStatus.LOCKED)
                        .body(Map.of("message", "Too many failed attempts. Account locked for 15 minutes."));
            }
            userRepository.save(user);
            userDetailsService.evict(user);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid email/username or password"));
        }

        user.setFailedLoginAttempts(0);
        user.setLockedUntil(null);
        user.setLastLoginAt(Instant.now());
        userRepository.save(user);
        userDetailsService.evict(user);

        boolean rememberMe = request.getRememberMe() == null || request.getRememberMe();
        ResponseEntity<?> limitResp = checkDeviceLimit(user, rememberMe);
        if (limitResp != null) {
            return limitResp;
        }
        return ResponseEntity.ok(issueSession(user, rememberMe, httpRequest, response));
    }

    @PostMapping("/refresh")
    @Transactional
    public ResponseEntity<?> refresh(
            @RequestBody(required = false) Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response) {
        String cookieRefresh = extractRefreshCookie(request);
        if (!isTrustedCookieOrigin(request, cookieRefresh != null && !cookieRefresh.isBlank())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Untrusted request origin"));
        }
        String rawRefresh = cookieRefresh;
        if ((rawRefresh == null || rawRefresh.isBlank()) && body != null) {
            String fromBody = body.get("refreshToken");
            if (fromBody != null && !fromBody.isBlank()) {
                rawRefresh = fromBody.trim();
            }
        }
        if (rawRefresh == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Missing refresh token"));
        }

        try {
            Claims claims = jwtService.parseAndValidate(rawRefresh, JwtService.TYPE_REFRESH);
            String username = claims.getSubject();
            String tokenHash = sha256(rawRefresh);

            RefreshToken stored = refreshTokenRepository.findByTokenHash(tokenHash).orElse(null);
            if (stored == null) {
                // Legacy token issued prior to V15 or unknown token — reject cleanly
                clearRefreshCookie(response);
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("message", "Session expired. Please sign in again."));
            }

            if (stored.getRevokedAt() != null) {
                // Reuse detection: revoke all sessions for safety
                refreshTokenRepository.revokeAllForUser(stored.getUserId(), Instant.now());
                clearRefreshCookie(response);
                log.warn("Refresh token reuse detected for userId={} — revoked all sessions", stored.getUserId());
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("message", "Session invalidated for security. Please sign in again."));
            }

            if (!stored.getExpiresAt().isAfter(Instant.now())) {
                clearRefreshCookie(response);
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("message", "Session expired. Please sign in again."));
            }

            User user = userRepository.findByUsername(username).orElse(null);
            if (user == null || !user.isEnabled()) {
                clearRefreshCookie(response);
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("message", "Account not found or disabled"));
            }

            // Rotate refresh token
            stored.setRevokedAt(Instant.now());
            refreshTokenRepository.save(stored);

            AuthResponse auth = issueSession(user, stored.isRememberMe(), request, response);
            return ResponseEntity.ok(auth);
        } catch (JwtException e) {
            clearRefreshCookie(response);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Invalid or expired refresh token"));
        }
    }

    @PostMapping("/logout")
    @Transactional
    public ResponseEntity<Map<String, String>> logout(
            @RequestBody(required = false) Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response) {
        String cookieRefresh = extractRefreshCookie(request);
        if (!isTrustedCookieOrigin(request, cookieRefresh != null && !cookieRefresh.isBlank())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Untrusted request origin"));
        }
        String rawRefresh = cookieRefresh;
        if ((rawRefresh == null || rawRefresh.isBlank()) && body != null) {
            String fromBody = body.get("refreshToken");
            if (fromBody != null && !fromBody.isBlank()) {
                rawRefresh = fromBody.trim();
            }
        }
        if (rawRefresh != null) {
            refreshTokenRepository.findByTokenHash(sha256(rawRefresh)).ifPresent(rt -> {
                rt.setRevokedAt(Instant.now());
                refreshTokenRepository.save(rt);
            });
        }
        clearRefreshCookie(response);
        return ResponseEntity.ok(Map.of("message", "Logged out successfully"));
    }

    @PostMapping("/logout-all")
    @Transactional
    public ResponseEntity<?> logoutAll(@AuthenticationPrincipal User user, HttpServletResponse response) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not authenticated"));
        }
        refreshTokenRepository.revokeAllForUser(user.getId(), Instant.now());
        clearRefreshCookie(response);
        return ResponseEntity.ok(Map.of("message", "Signed out from all devices"));
    }

    @GetMapping("/sessions")
    public ResponseEntity<?> listSessions(@AuthenticationPrincipal User user, HttpServletRequest request) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not authenticated"));
        }
        String currentRaw = extractRefreshCookie(request);
        String currentHash = currentRaw != null ? sha256(currentRaw) : "";

        List<SessionDto> sessions = refreshTokenRepository
                .findByUserIdAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(user.getId(), Instant.now())
                .stream()
                .map(rt -> SessionDto.builder()
                        .id(rt.getId())
                        .deviceInfo(rt.getDeviceInfo() != null ? rt.getDeviceInfo() : "Browser session")
                        .ipAddress(rt.getIpAddress())
                        .createdAt(rt.getCreatedAt())
                        .expiresAt(rt.getExpiresAt())
                        .current(currentHash.equals(rt.getTokenHash()))
                        .build())
                .toList();
        return ResponseEntity.ok(sessions);
    }

    @DeleteMapping("/sessions/{id}")
    @Transactional
    public ResponseEntity<?> revokeSession(
            @AuthenticationPrincipal User user,
            @PathVariable Long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not authenticated"));
        }
        RefreshToken rt = refreshTokenRepository.findById(id).orElse(null);
        if (rt == null || !rt.getUserId().equals(user.getId())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Session not found"));
        }
        rt.setRevokedAt(Instant.now());
        refreshTokenRepository.save(rt);

        String currentRaw = extractRefreshCookie(request);
        if (currentRaw != null && sha256(currentRaw).equals(rt.getTokenHash())) {
            clearRefreshCookie(response);
        }
        return ResponseEntity.ok(Map.of("message", "Session revoked"));
    }

    @GetMapping("/me")
    public ResponseEntity<?> getCurrentUser(@AuthenticationPrincipal User user) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Not authenticated"));
        }
        User fresh = userRepository.findById(user.getId()).orElse(user);
        return ResponseEntity.ok(UserDto.from(fresh));
    }

    @PatchMapping("/me")
    @Transactional
    public ResponseEntity<?> updateProfile(
            @AuthenticationPrincipal User principal,
            @Valid @RequestBody UpdateProfileRequest request) {
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not authenticated"));
        }
        User user = userRepository.findById(principal.getId()).orElse(null);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Account not found"));
        }

        if (request.getDisplayName() != null && !request.getDisplayName().isBlank()) {
            user.setDisplayName(request.getDisplayName().trim());
        }
        if (request.getEmail() != null && !request.getEmail().isBlank()) {
            String nextEmail = request.getEmail().trim().toLowerCase();
            if (!nextEmail.equalsIgnoreCase(user.getEmail())) {
                if (userRepository.existsByEmailIgnoreCase(nextEmail)) {
                    return ResponseEntity.status(HttpStatus.CONFLICT)
                            .body(Map.of("message", "That email is already linked to another account"));
                }
                userDetailsService.evict(user);
                user.setEmail(nextEmail);
                user.setEmailVerified(false);
            }
        }

        user = userRepository.save(user);
        userDetailsService.evict(user);
        return ResponseEntity.ok(UserDto.from(user));
    }

    @PostMapping("/change-password")
    @Transactional
    public ResponseEntity<?> changePassword(
            @AuthenticationPrincipal User principal,
            @Valid @RequestBody ChangePasswordRequest request,
            HttpServletRequest httpRequest) {
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not authenticated"));
        }
        User user = userRepository.findById(principal.getId()).orElse(null);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Account not found"));
        }

        if (!passwordEncoder.matches(request.getCurrentPassword(), user.getPassword())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("message", "Current password is incorrect"));
        }

        String err = validateStrongPassword(request.getNewPassword(), user.getUsername(), user.getEmail());
        if (err != null) {
            return ResponseEntity.badRequest().body(Map.of("message", err));
        }

        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        userRepository.save(user);
        userDetailsService.evict(user);

        String currentRaw = extractRefreshCookie(httpRequest);
        if (currentRaw != null) {
            refreshTokenRepository.revokeOtherSessionsForUser(user.getId(), sha256(currentRaw), Instant.now());
        } else {
            refreshTokenRepository.revokeAllForUser(user.getId(), Instant.now());
        }

        return ResponseEntity.ok(Map.of("message", "Password updated successfully. Other devices signed out."));
    }

    @PostMapping("/forgot-password")
    @Transactional
    public ResponseEntity<?> forgotPassword(@Valid @RequestBody ForgotPasswordRequest request) {
        String identifier = request.getIdentifier().trim();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("message", "If an account matches that email or username, a reset token has been generated.");

        userRepository.findByIdentifier(identifier).ifPresent(user -> {
            byte[] rawBytes = new byte[24];
            secureRandom.nextBytes(rawBytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes);

            passwordResetTokenRepository.save(PasswordResetToken.builder()
                    .userId(user.getId())
                    .tokenHash(sha256(token))
                    .expiresAt(Instant.now().plus(RESET_TOKEN_TTL))
                    .build());

            log.info("Password reset requested for username={} (expires in 30m)", user.getUsername());
            if (exposeDevResetToken) {
                response.put("devResetToken", token);
                response.put("deliveryMode", "dev-inline");
            }
        });

        return ResponseEntity.ok(response);
    }

    @PostMapping("/reset-password")
    @Transactional
    public ResponseEntity<?> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        String hash = sha256(request.getToken().trim());
        PasswordResetToken resetToken = passwordResetTokenRepository.findByTokenHash(hash).orElse(null);
        if (resetToken == null || !resetToken.isValid()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Invalid or expired reset token"));
        }

        User user = userRepository.findById(resetToken.getUserId()).orElse(null);
        if (user == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "Account no longer exists"));
        }

        String err = validateStrongPassword(request.getNewPassword(), user.getUsername(), user.getEmail());
        if (err != null) {
            return ResponseEntity.badRequest().body(Map.of("message", err));
        }

        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        user.setHasPassword(true);
        if (user.getGoogleSub() != null) {
            user.setAuthProvider("LINKED");
        }
        user.setFailedLoginAttempts(0);
        user.setLockedUntil(null);
        userRepository.save(user);

        resetToken.setUsedAt(Instant.now());
        passwordResetTokenRepository.save(resetToken);

        refreshTokenRepository.revokeAllForUser(user.getId(), Instant.now());
        userDetailsService.evict(user);

        return ResponseEntity.ok(Map.of("message", "Password has been reset. You can now sign in."));
    }

    @DeleteMapping("/me")
    @Transactional
    public ResponseEntity<?> deleteAccount(@AuthenticationPrincipal User user, HttpServletResponse response) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Not authenticated"));
        }

        refreshTokenRepository.revokeAllForUser(user.getId(), Instant.now());
        memoryService.cleanupUserData(user.getUsername());
        userRepository.deleteById(user.getId());
        userDetailsService.evict(user);
        clearRefreshCookie(response);
        log.info("User deleted account: {}", user.getUsername());
        return ResponseEntity.ok(Map.of("message", "Account deleted successfully"));
    }

    private AuthResponse issueSession(
            User user,
            boolean rememberMe,
            HttpServletRequest request,
            HttpServletResponse response) {
        String accessToken = jwtService.generateAccessToken(user.getUsername(), user.getRole());
        String refreshToken = jwtService.generateRefreshToken(user.getUsername());

        Duration refreshDuration = rememberMe
                ? Duration.ofSeconds(jwtService.getRefreshTokenMaxAgeSeconds())
                : Duration.ofHours(24);

        refreshTokenRepository.save(RefreshToken.builder()
                .userId(user.getId())
                .tokenHash(sha256(refreshToken))
                .deviceInfo(summarizeUserAgent(request.getHeader("User-Agent")))
                .ipAddress(extractClientIp(request))
                .rememberMe(rememberMe)
                .expiresAt(Instant.now().plus(refreshDuration))
                .build());

        // Session cookie when rememberMe is false (maxAge = -1)
        Duration cookieMaxAge = rememberMe ? refreshDuration : Duration.ofSeconds(-1);
        addRefreshCookie(response, refreshToken, cookieMaxAge);

        return AuthResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .tokenType("Bearer")
                .expiresIn(jwtService.getAccessTokenExpiresInSeconds())
                .user(UserDto.from(user))
                .build();
    }

    private ResponseEntity<?> checkDeviceLimit(User user, boolean rememberMe) {
        if (maxDevices <= 0) {
            return null;
        }
        List<RefreshToken> active = refreshTokenRepository
                .findByUserIdAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(user.getId(), Instant.now());
        if (active.size() < maxDevices) {
            return null;
        }
        String challengeToken = UUID.randomUUID().toString() + "-" + Long.toHexString(secureRandom.nextLong());
        putSessionChallenge(challengeToken, new PendingSessionChallenge(user.getId(), rememberMe));

        List<SessionDto> sessionDtos = active.stream()
                .map(rt -> SessionDto.builder()
                        .id(rt.getId())
                        .deviceInfo(rt.getDeviceInfo() != null ? rt.getDeviceInfo() : "Unknown device")
                        .ipAddress(rt.getIpAddress())
                        .createdAt(rt.getCreatedAt())
                        .expiresAt(rt.getExpiresAt())
                        .current(false)
                        .build())
                .toList();

        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "code", "SESSION_LIMIT_REACHED",
                "message", "You are already signed in on " + active.size() + " devices (limit: " + maxDevices + "). Sign out of one device to continue.",
                "maxSessions", maxDevices,
                "challengeToken", challengeToken,
                "sessions", sessionDtos));
    }

    @PostMapping("/sessions/resolve-limit")
    @Transactional
    public ResponseEntity<?> resolveSessionLimit(
            @RequestBody ResolveSessionLimitRequest req,
            HttpServletRequest httpRequest,
            HttpServletResponse response) {
        if (req == null || req.getChallengeToken() == null || req.getChallengeToken().isBlank()
                || req.getRevokeSessionId() == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Choose a device to sign out before continuing."));
        }
        String tokenKey = req.getChallengeToken().trim();
        PendingSessionChallenge challenge = claimSessionChallenge(tokenKey);
        if (challenge == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "This sign-in check expired. Please sign in again."));
        }
        RefreshToken target = refreshTokenRepository.findById(req.getRevokeSessionId()).orElse(null);
        if (target == null || !target.getUserId().equals(challenge.userId()) || target.getRevokedAt() != null) {
            // Re-issue a fresh single-use challenge if the selected session was already stale.
            String retryToken = UUID.randomUUID().toString() + "-" + Long.toHexString(secureRandom.nextLong());
            putSessionChallenge(retryToken, challenge);
            return ResponseEntity.badRequest()
                    .body(Map.of(
                            "message", "Selected session is no longer active.",
                            "challengeToken", retryToken));
        }

        target.setRevokedAt(Instant.now());
        refreshTokenRepository.save(target);

        User user = userRepository.findById(challenge.userId()).orElse(null);
        if (user == null || !user.isEnabled()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Account not found or disabled."));
        }

        // If user previously had > maxDevices legacy sessions, issue a fresh single-use token for the next revoke
        List<RefreshToken> remaining = refreshTokenRepository
                .findByUserIdAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(user.getId(), Instant.now());
        if (remaining.size() >= maxDevices) {
            String nextToken = UUID.randomUUID().toString() + "-" + Long.toHexString(secureRandom.nextLong());
            putSessionChallenge(nextToken, challenge);
            List<SessionDto> sessionDtos = remaining.stream()
                    .map(rt -> SessionDto.builder()
                            .id(rt.getId())
                            .deviceInfo(rt.getDeviceInfo() != null ? rt.getDeviceInfo() : "Unknown device")
                            .ipAddress(rt.getIpAddress())
                            .createdAt(rt.getCreatedAt())
                            .expiresAt(rt.getExpiresAt())
                            .current(false)
                            .build())
                    .toList();
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "code", "SESSION_LIMIT_REACHED",
                    "message", "Please sign out of " + (remaining.size() - maxDevices + 1) + " more device(s) to continue.",
                    "maxSessions", maxDevices,
                    "challengeToken", nextToken,
                    "sessions", sessionDtos));
        }

        user.setLastLoginAt(Instant.now());
        userRepository.save(user);
        return ResponseEntity.ok(issueSession(user, challenge.rememberMe(), httpRequest, response));
    }

    private String validateStrongPassword(String password, String username, String email) {
        if (password == null || password.length() < 8) {
            return "Password must be at least 8 characters long";
        }
        if (!password.matches(".*[A-Z].*") && !password.matches(".*[a-z].*")) {
            return "Password must contain letters";
        }
        if (!password.matches(".*\\d.*")) {
            return "Password must include at least one number";
        }
        if (!password.matches(".*[!@#$%^&*()_+\\-=\\[\\]{};':\"\\\\|,.<>/?~`].*")) {
            return "Password must include at least one special character";
        }
        String lower = password.toLowerCase();
        if (COMMON_PASSWORDS.contains(lower)) {
            return "That password is too common — please choose a stronger one";
        }
        if (username != null && username.length() >= 3 && lower.contains(username.toLowerCase())) {
            return "Password should not contain your username";
        }
        if (email != null && email.contains("@")) {
            String local = email.substring(0, email.indexOf('@')).toLowerCase();
            if (local.length() >= 4 && lower.contains(local)) {
                return "Password should not contain your email address";
            }
        }
        return null;
    }

    private String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String summarizeUserAgent(String ua) {
        if (ua == null || ua.isBlank()) return "Unknown browser";
        String browser = ua.contains("Edg") ? "Edge"
                : ua.contains("Chrome") ? "Chrome"
                : ua.contains("Firefox") ? "Firefox"
                : ua.contains("Safari") ? "Safari"
                : "Browser";
        String os = ua.contains("Windows") ? "Windows"
                : ua.contains("Mac OS") ? "macOS"
                : ua.contains("Android") ? "Android"
                : ua.contains("iPhone") || ua.contains("iPad") ? "iOS"
                : ua.contains("Linux") ? "Linux"
                : "Device";
        return browser + " on " + os;
    }

    private String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private void addRefreshCookie(HttpServletResponse response, String token, Duration maxAge) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(REFRESH_COOKIE_NAME, token)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path("/api/v1/auth");
        if (!maxAge.isNegative()) {
            builder.maxAge(maxAge);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, builder.build().toString());
    }

    private void clearRefreshCookie(HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(REFRESH_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite(cookieSameSite)
                .path("/api/v1/auth")
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private boolean isTrustedCookieOrigin(HttpServletRequest request, boolean usingCookie) {
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && !origin.isBlank()) {
            String normalized = normalizeOrigin(origin, false);
            return normalized != null && isAllowedOrigin(normalized);
        }
        if (!usingCookie) {
            return true;
        }
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        if (fetchSite != null && "cross-site".equalsIgnoreCase(fetchSite.trim())) {
            return false;
        }
        String referer = request.getHeader(HttpHeaders.REFERER);
        if (referer != null && !referer.isBlank()) {
            String refOrigin = normalizeOrigin(referer, true);
            return refOrigin != null && isAllowedOrigin(refOrigin);
        }
        return true;
    }

    private boolean isAllowedOrigin(String normalizedOrigin) {
        if (allowedOrigins == null || allowedOrigins.isBlank()) {
            return false;
        }
        for (String allowed : allowedOrigins.split(",")) {
            String normAllowed = normalizeOrigin(allowed, false);
            if (normAllowed != null && normAllowed.equals(normalizedOrigin)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeOrigin(String raw, boolean allowPath) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            java.net.URI uri = java.net.URI.create(raw.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || uri.getRawUserInfo() != null) {
                return null;
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
                return null;
            }
            if (!allowPath) {
                if ((uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                        || uri.getRawQuery() != null
                        || uri.getRawFragment() != null) {
                    return null;
                }
            }
            int port = uri.getPort();
            boolean defaultPort = (port == -1)
                    || ("http".equals(lowerScheme) && port == 80)
                    || ("https".equals(lowerScheme) && port == 443);
            return lowerScheme + "://" + host.toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String extractRefreshCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        return Arrays.stream(cookies)
                .filter(c -> REFRESH_COOKIE_NAME.equals(c.getName()))
                .map(Cookie::getValue)
                .findFirst()
                .orElse(null);
    }

    // ── DTOs ──

    @Data
    public static class SignupRequest {
        @NotBlank(message = "Username is required")
        @Size(min = 3, max = 40, message = "Username must be between 3 and 40 characters")
        @Pattern(regexp = "^[a-zA-Z0-9._-]+$", message = "Username can only contain letters, numbers, dots, underscores, and hyphens")
        private String username;

        @NotBlank(message = "Email is required")
        @Email(message = "Please enter a valid email address")
        private String email;

        @Size(max = 100, message = "Display name is too long")
        private String displayName;

        @NotBlank(message = "Password is required")
        private String password;
    }

    @Data
    public static class LoginRequest {
        private String identifier;
        private String username; // Backwards-compatible alias

        @NotBlank(message = "Password is required")
        private String password;

        private Boolean rememberMe = true;

        public String resolvedIdentifier() {
            return (identifier != null && !identifier.isBlank()) ? identifier : username;
        }
    }

    @Data
    public static class UpdateProfileRequest {
        @Size(max = 100)
        private String displayName;

        @Email(message = "Please enter a valid email address")
        private String email;
    }

    @Data
    public static class ChangePasswordRequest {
        @NotBlank(message = "Current password is required")
        private String currentPassword;

        @NotBlank(message = "New password is required")
        private String newPassword;
    }

    @Data
    public static class ForgotPasswordRequest {
        @NotBlank(message = "Email or username is required")
        private String identifier;
    }

    @Data
    public static class ResetPasswordRequest {
        @NotBlank(message = "Reset token is required")
        private String token;

        @NotBlank(message = "New password is required")
        private String newPassword;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SessionDto {
        private Long id;
        private String deviceInfo;
        private String ipAddress;
        private Instant createdAt;
        private Instant expiresAt;
        private boolean current;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AuthResponse {
        private String accessToken;
        private String refreshToken;
        private String tokenType;
        private long expiresIn;
        private UserDto user;
    }

    @Data
    public static class ResolveSessionLimitRequest {
        private String challengeToken;
        private Long revokeSessionId;
    }

    @Data
    public static class GoogleAuthRequest {
        private String credential;
        private Boolean rememberMe = true;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UserDto {
        private Long id;
        private String username;
        private String email;
        private String displayName;
        private boolean emailVerified;
        private boolean googleLinked;
        private String googleEmail;
        private String avatarUrl;
        private String authProvider;
        private boolean hasPassword;
        private String role;
        private boolean enabled;
        private Instant lastLoginAt;
        private Instant createdAt;

        public static UserDto from(User user) {
            return UserDto.builder()
                    .id(user.getId())
                    .username(user.getUsername())
                    .email(user.getEmail())
                    .displayName(user.getDisplayName() != null && !user.getDisplayName().isBlank()
                            ? user.getDisplayName()
                            : user.getUsername())
                    .emailVerified(user.isEmailVerified())
                    .googleLinked(user.getGoogleSub() != null && !user.getGoogleSub().isBlank())
                    .googleEmail(user.getGoogleEmail())
                    .avatarUrl(user.getAvatarUrl())
                    .authProvider(user.getAuthProvider() != null ? user.getAuthProvider() : "LOCAL")
                    .hasPassword(user.isHasPassword())
                    .role(user.getRole())
                    .enabled(user.isEnabled())
                    .lastLoginAt(user.getLastLoginAt())
                    .createdAt(user.getCreatedAt())
                    .build();
        }
    }
}
