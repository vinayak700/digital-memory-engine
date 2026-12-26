package com.memory.context.engine.domain.llm;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRouterUnitTest {

    @Test
    void catalogIncludesAllRequestedCloudAndLocalPresets() {
        var ids = LlmProviderPreset.ALL.stream().map(LlmProviderPreset.PresetInfo::id).toList();
        assertThat(ids).contains(
                "GEMINI", "OPENAI", "ANTHROPIC", "GROQ", "XAI", "OPENROUTER",
                "DEEPSEEK", "TOGETHER", "FIREWORKS", "OLLAMA", "LM_STUDIO", "CUSTOM");
    }

    @Test
    void ssrfValidatorAllowsHttpsCloudAndBlocksMetadataAndPrivateIps() {
        assertThat(LlmUrlValidator.validateAndNormalize("https://api.openai.com/v1/", false))
                .isEqualTo("https://api.openai.com/v1");
        assertThat(LlmUrlValidator.validateAndNormalize("https://openrouter.ai/api/v1", false))
                .isEqualTo("https://openrouter.ai/api/v1");

        // Block HTTP remote
        assertThatThrownBy(() -> LlmUrlValidator.validateAndNormalize("http://api.openai.com/v1", false))
                .isInstanceOf(IllegalArgumentException.class);
        // Block localhost when local disabled
        assertThatThrownBy(() -> LlmUrlValidator.validateAndNormalize("http://localhost:11434/v1", false))
                .isInstanceOf(IllegalArgumentException.class);
        // Block AWS metadata & RFC1918
        assertThatThrownBy(() -> LlmUrlValidator.validateAndNormalize("https://169.254.169.254/latest", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmUrlValidator.validateAndNormalize("https://10.0.0.5/v1", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmUrlValidator.validateAndNormalize("https://192.168.1.10/v1", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmUrlValidator.validateAndNormalize("https://metadata.google.internal/v1", true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmUrlValidator.validateAndNormalize("file:///etc/passwd", true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ssrfValidatorAllowsLocalLoopbackOnlyWhenLocalEnabled() {
        assertThat(LlmUrlValidator.validateAndNormalize("http://localhost:11434/v1/", true))
                .isEqualTo("http://localhost:11434/v1");
        assertThat(LlmUrlValidator.validateAndNormalize("http://127.0.0.1:1234/v1", true))
                .isEqualTo("http://127.0.0.1:1234/v1");
        assertThat(LlmUrlValidator.validateAndNormalize("http://host.docker.internal:8000/v1", true))
                .isEqualTo("http://host.docker.internal:8000/v1");
    }

    @Test
    void masksApiKeysWithoutLeakingSecrets() {
        assertThat(UserLlmConnectionService.maskApiKey("sk-proj-1234567890abcdef"))
                .isEqualTo("sk-p••••cdef");
        assertThat(UserLlmConnectionService.maskApiKey("short"))
                .isEqualTo("••••rt");
    }
}
