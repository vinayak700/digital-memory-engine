package com.memory.context.engine.infrastructure.api.error;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void sanitizesCryptoIllegalStateMessages() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/llm/connections");
        var resp = handler.handleIllegalState(
                new IllegalStateException("AES-256-GCM decryption/authentication failed"), req);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode()).isEqualTo("ENCRYPTION_ERROR");
        assertThat(resp.getBody().getMessage())
                .doesNotContain("AES")
                .doesNotContain("GCM")
                .contains("couldn't unlock your encrypted data");
    }

    @Test
    void preservesNonCryptoIllegalStateAsConflict() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/example");
        var resp = handler.handleIllegalState(
                new IllegalStateException("Session limit reached"), req);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode()).isEqualTo("INVALID_STATE");
        assertThat(resp.getBody().getMessage()).isEqualTo("Session limit reached");
    }
}
