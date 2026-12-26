package com.memory.context.engine.domain.llm;

import java.util.List;
import java.util.Optional;

/**
 * Curated catalog of supported BYOK LLM providers (cloud + local).
 * Vectors remain anchored on the platform's 768d Gemini embedding index so
 * switching reasoning models NEVER corrupts or wipes pgvector search.
 */
public final class LlmProviderPreset {

    private LlmProviderPreset() {}

    public record PresetInfo(
            String id,
            String name,
            String providerType, // GEMINI | OPENAI_COMPAT | ANTHROPIC
            String defaultBaseUrl,
            String defaultModel,
            boolean requiresApiKey,
            boolean isLocal,
            String description,
            String keyPlaceholder,
            List<String> suggestedModels) {}

    public static final List<PresetInfo> ALL = List.of(
            new PresetInfo(
                    "GEMINI",
                    "Google Gemini",
                    "GEMINI",
                    "https://generativelanguage.googleapis.com",
                    "gemini-2.5-flash",
                    true,
                    false,
                    "Native Gemini API with fast streaming & JSON mode.",
                    "AIzaSy...",
                    List.of("gemini-2.5-flash", "gemini-2.5-pro", "gemini-3.5-flash-lite", "gemini-2.0-flash")),
            new PresetInfo(
                    "OPENAI",
                    "OpenAI",
                    "OPENAI_COMPAT",
                    "https://api.openai.com/v1",
                    "gpt-4o-mini",
                    true,
                    false,
                    "GPT-4o, o3, o4-mini, and GPT-4.1 models.",
                    "sk-proj-...",
                    List.of("gpt-4o-mini", "gpt-4o", "gpt-4.1", "gpt-4.1-mini", "o4-mini")),
            new PresetInfo(
                    "ANTHROPIC",
                    "Anthropic Claude",
                    "ANTHROPIC",
                    "https://api.anthropic.com/v1",
                    "claude-sonnet-4-20250514",
                    true,
                    false,
                    "Native Claude API for deep reasoning & reflection.",
                    "sk-ant-...",
                    List.of("claude-sonnet-4-20250514", "claude-3-7-sonnet-latest", "claude-3-5-haiku-latest", "claude-opus-4-20250514")),
            new PresetInfo(
                    "GROQ",
                    "Groq",
                    "OPENAI_COMPAT",
                    "https://api.groq.com/openai/v1",
                    "llama-3.3-70b-versatile",
                    true,
                    false,
                    "Blazing-fast LPU inference — ideal for Fast Helper & Ask AI.",
                    "gsk_...",
                    List.of("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "deepseek-r1-distill-llama-70b", "qwen-qwq-32b")),
            new PresetInfo(
                    "XAI",
                    "xAI Grok",
                    "OPENAI_COMPAT",
                    "https://api.x.ai/v1",
                    "grok-3-mini",
                    true,
                    false,
                    "Direct Grok models via xAI OpenAI-compatible API.",
                    "xai-...",
                    List.of("grok-3-mini", "grok-3", "grok-2-latest")),
            new PresetInfo(
                    "OPENROUTER",
                    "OpenRouter",
                    "OPENAI_COMPAT",
                    "https://openrouter.ai/api/v1",
                    "anthropic/claude-sonnet-4",
                    true,
                    false,
                    "300+ models with one key (DeepSeek, Llama, Qwen, Claude, GPT).",
                    "sk-or-v1-...",
                    List.of("anthropic/claude-sonnet-4", "openai/gpt-4o-mini", "google/gemini-2.5-flash", "deepseek/deepseek-r1", "meta-llama/llama-3.3-70b-instruct")),
            new PresetInfo(
                    "DEEPSEEK",
                    "DeepSeek",
                    "OPENAI_COMPAT",
                    "https://api.deepseek.com/v1",
                    "deepseek-chat",
                    true,
                    false,
                    "Low-cost reasoning with DeepSeek V3 and R1.",
                    "sk-...",
                    List.of("deepseek-chat", "deepseek-reasoner")),
            new PresetInfo(
                    "TOGETHER",
                    "Together AI",
                    "OPENAI_COMPAT",
                    "https://api.together.xyz/v1",
                    "meta-llama/Llama-3.3-70B-Instruct-Turbo",
                    true,
                    false,
                    "Open-weights Llama, Qwen, Mixtral & DeepSeek hosting.",
                    "tgp_v1_...",
                    List.of("meta-llama/Llama-3.3-70B-Instruct-Turbo", "deepseek-ai/DeepSeek-V3", "Qwen/Qwen2.5-72B-Instruct-Turbo")),
            new PresetInfo(
                    "FIREWORKS",
                    "Fireworks AI",
                    "OPENAI_COMPAT",
                    "https://api.fireworks.ai/inference/v1",
                    "accounts/fireworks/models/llama-v3p3-70b-instruct",
                    true,
                    false,
                    "Fast serverless open-weights inference.",
                    "fw_...",
                    List.of("accounts/fireworks/models/llama-v3p3-70b-instruct", "accounts/fireworks/models/deepseek-v3")),
            new PresetInfo(
                    "OLLAMA",
                    "Ollama (Local)",
                    "OPENAI_COMPAT",
                    "http://localhost:11434/v1",
                    "llama3.2",
                    false,
                    true,
                    "100% private local reasoning on your machine (no key needed).",
                    "Optional (usually blank)",
                    List.of("llama3.2", "llama3.1:8b", "qwen2.5:14b", "mistral", "deepseek-r1:8b")),
            new PresetInfo(
                    "LM_STUDIO",
                    "LM Studio (Local)",
                    "OPENAI_COMPAT",
                    "http://localhost:1234/v1",
                    "local-model",
                    false,
                    true,
                    "Run GGUF models locally via LM Studio Local Server.",
                    "Optional (usually blank)",
                    List.of("local-model")),
            new PresetInfo(
                    "CUSTOM",
                    "vLLM / Custom URL",
                    "OPENAI_COMPAT",
                    "http://localhost:8000/v1",
                    "",
                    false,
                    true,
                    "Any OpenAI-compatible server (vLLM, Perplexity, Azure proxy, self-hosted).",
                    "Optional API key",
                    List.of()));

    public static Optional<PresetInfo> find(String id) {
        if (id == null || id.isBlank()) return Optional.empty();
        String norm = id.trim().toUpperCase();
        return ALL.stream().filter(p -> p.id().equals(norm)).findFirst();
    }

    public static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) return "";
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
