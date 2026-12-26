package com.memory.context.engine.infrastructure.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;

/**
 * Industry-standard Google OAuth 2.0 / OpenID Connect ID-token verifier.
 * Verifies every credential server-side against Google's tokeninfo endpoint:
 * - Signature & validity verified by Google
 * - Strict audience (aud == configured GOOGLE_CLIENT_ID)
 * - Strict issuer (accounts.google.com)
 * - Strict expiration (exp > now)
 * - Strict email_verified == true
 */
@Slf4j
@Service
public class GoogleAuthService {

    private static final Set<String> VALID_ISSUERS = Set.of(
            "https://accounts.google.com", "accounts.google.com");

    private final ObjectMapper objectMapper;
    private final String clientId;
    private final HttpClient httpClient;

    public GoogleAuthService(
            ObjectMapper objectMapper,
            @Value("${app.auth.google.client-id:}") String clientId) {
        this.objectMapper = objectMapper;
        this.clientId = clientId == null ? "" : clientId.trim();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .build();
    }

    public boolean isEnabled() {
        return !clientId.isBlank();
    }

    public String getClientId() {
        return clientId;
    }

    public record GoogleProfile(
            String sub,
            String email,
            String name,
            String pictureUrl,
            boolean emailVerified) {}

    public GoogleProfile verifyIdToken(String idToken) {
        if (!isEnabled()) {
            throw new IllegalStateException("Google Sign-In is not configured on this server (missing GOOGLE_CLIENT_ID).");
        }
        if (idToken == null || idToken.isBlank()) {
            throw new IllegalArgumentException("Missing Google credential token.");
        }
        try {
            String encoded = URLEncoder.encode(idToken.trim(), StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://oauth2.googleapis.com/tokeninfo?id_token=" + encoded))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();

            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() != 200) {
                log.warn("Google tokeninfo rejected credential with HTTP {}", res.statusCode());
                throw new IllegalArgumentException("Invalid or expired Google sign-in token.");
            }
            return parseAndValidateClaims(res.body());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Failed to verify Google ID token: {}", ex.getMessage());
            throw new IllegalStateException("Could not reach Google to verify sign-in right now.");
        }
    }

    GoogleProfile parseAndValidateClaims(String rawJson) throws Exception {
        JsonNode claims = objectMapper.readTree(rawJson);
        String aud = claims.path("aud").asText("");
        String iss = claims.path("iss").asText("");
        String sub = claims.path("sub").asText("");
        String email = claims.path("email").asText("").trim().toLowerCase();
        boolean verified = "true".equalsIgnoreCase(claims.path("email_verified").asText("false"))
                || claims.path("email_verified").asBoolean(false);
        long exp = claims.path("exp").asLong(0L);

        if (!clientId.equals(aud)) {
            throw new IllegalArgumentException("Google token audience mismatch.");
        }
        if (!VALID_ISSUERS.contains(iss)) {
            throw new IllegalArgumentException("Invalid Google token issuer.");
        }
        if (exp <= Instant.now().getEpochSecond()) {
            throw new IllegalArgumentException("Google sign-in token has expired.");
        }
        if (sub.isBlank() || email.isBlank() || !verified) {
            throw new IllegalArgumentException("Google account email must be verified.");
        }

        String name = claims.path("name").asText("").trim();
        String picture = claims.path("picture").asText("").trim();
        if (!picture.startsWith("https://")) picture = null;
        return new GoogleProfile(sub, email, name.isBlank() ? email.split("@")[0] : name, picture, true);
    }
}
