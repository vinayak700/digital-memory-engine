package com.memory.context.engine.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GoogleAuthServiceTest {

    private final GoogleAuthService service = new GoogleAuthService(new ObjectMapper(), "12345.apps.googleusercontent.com");

    @Test
    void validatesAuthenticClaimsStrictly() throws Exception {
        long futureExp = Instant.now().plusSeconds(3600).getEpochSecond();
        String json = """
                {
                  "iss": "https://accounts.google.com",
                  "aud": "12345.apps.googleusercontent.com",
                  "sub": "google-sub-999",
                  "email": "Vinayak@Gmail.com",
                  "email_verified": "true",
                  "name": "Vinayak",
                  "picture": "https://lh3.googleusercontent.com/avatar.png",
                  "exp": %d
                }
                """.formatted(futureExp);

        var profile = service.parseAndValidateClaims(json);
        assertThat(profile.sub()).isEqualTo("google-sub-999");
        assertThat(profile.email()).isEqualTo("vinayak@gmail.com");
        assertThat(profile.emailVerified()).isTrue();
        assertThat(profile.pictureUrl()).startsWith("https://");
    }

    @Test
    void rejectsWrongAudienceExpiredOrUnverifiedEmail() {
        long futureExp = Instant.now().plusSeconds(3600).getEpochSecond();
        long pastExp = Instant.now().minusSeconds(60).getEpochSecond();

        assertThatThrownBy(() -> service.parseAndValidateClaims(
                "{\"iss\":\"https://accounts.google.com\",\"aud\":\"evil-app\",\"sub\":\"1\",\"email\":\"a@b.com\",\"email_verified\":\"true\",\"exp\":" + futureExp + "}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("audience");

        assertThatThrownBy(() -> service.parseAndValidateClaims(
                "{\"iss\":\"https://accounts.google.com\",\"aud\":\"12345.apps.googleusercontent.com\",\"sub\":\"1\",\"email\":\"a@b.com\",\"email_verified\":\"true\",\"exp\":" + pastExp + "}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("expired");

        assertThatThrownBy(() -> service.parseAndValidateClaims(
                "{\"iss\":\"https://accounts.google.com\",\"aud\":\"12345.apps.googleusercontent.com\",\"sub\":\"1\",\"email\":\"a@b.com\",\"email_verified\":\"false\",\"exp\":" + futureExp + "}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("verified");
    }
}
