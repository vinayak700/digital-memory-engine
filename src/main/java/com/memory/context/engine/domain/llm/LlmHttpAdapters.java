package com.memory.context.engine.domain.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * Unified zero-bloat HTTP adapter layer supporting ~99% of cloud and local LLMs:
 * 1. GEMINI        — Native Google Gemini API (generateContent / streamGenerateContent?alt=sse)
 * 2. OPENAI_COMPAT — OpenAI, Groq, xAI Grok, OpenRouter, DeepSeek, Together, Fireworks,
 *                    Ollama, LM Studio, vLLM, and any Custom OpenAI-compatible URL
 * 3. ANTHROPIC     — Native Anthropic Claude /v1/messages API (including SSE streaming)
 */
@Slf4j
@Component
public class LlmHttpAdapters {

    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LlmHttpAdapters(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NEVER) // Prevent SSRF redirect bypass
                .build();
    }

    public record LlmTarget(
            String providerType, // GEMINI | OPENAI_COMPAT | ANTHROPIC
            String preset,
            String baseUrl,
            String modelId,
            String apiKey,
            boolean isLocal) {}

    public record PingResult(boolean ok, int latencyMs, String replyPreview, String error) {}

    public String generateText(LlmTarget target, String prompt, double temperature, int maxTokens, boolean jsonMode) {
        return switch (target.providerType()) {
            case "GEMINI" -> geminiGenerate(target, prompt, temperature, maxTokens, jsonMode);
            case "ANTHROPIC" -> anthropicGenerate(target, prompt, temperature, maxTokens);
            default -> openAiGenerate(target, prompt, temperature, maxTokens, jsonMode);
        };
    }

    public void streamText(LlmTarget target, String prompt, double temperature, int maxTokens, Consumer<String> onDelta) {
        switch (target.providerType()) {
            case "GEMINI" -> geminiStream(target, prompt, temperature, maxTokens, onDelta);
            case "ANTHROPIC" -> anthropicStream(target, prompt, temperature, maxTokens, onDelta);
            default -> openAiStream(target, prompt, temperature, maxTokens, onDelta);
        }
    }

    public PingResult testConnection(LlmTarget target) {
        long t0 = System.currentTimeMillis();
        try {
            String reply = generateText(target, "Reply with the single word: OK", 0.0, 16, false);
            int ms = (int) (System.currentTimeMillis() - t0);
            if (reply == null || reply.isBlank()) {
                return new PingResult(false, ms, "", "Provider responded with an empty message.");
            }
            String preview = reply.trim();
            if (preview.length() > 80) preview = preview.substring(0, 80) + "…";
            return new PingResult(true, ms, preview, null);
        } catch (Exception ex) {
            int ms = (int) (System.currentTimeMillis() - t0);
            return new PingResult(false, ms, "", safeErrorMessage(ex.getMessage()));
        }
    }

    public List<String> fetchModels(LlmTarget target) {
        boolean needsKey = LlmProviderPreset.find(target.preset())
                .map(LlmProviderPreset.PresetInfo::requiresApiKey)
                .orElse(false) && !target.isLocal();
        if (needsKey && (target.apiKey() == null || target.apiKey().isBlank())) {
            String name = LlmProviderPreset.find(target.preset())
                    .map(LlmProviderPreset.PresetInfo::name)
                    .orElse(target.preset());
            throw new IllegalArgumentException("Enter your " + name + " API key first to load all live models.");
        }
        return switch (target.providerType()) {
            case "GEMINI" -> fetchGeminiModels(target);
            case "ANTHROPIC" -> fetchAnthropicModels(target);
            default -> fetchOpenAiModels(target);
        };
    }

    // ==================== 1. OPENAI-COMPATIBLE (OpenAI, Groq, Grok, OpenRouter, Ollama, LM Studio, vLLM, Custom) ====================

    private String openAiGenerate(LlmTarget target, String prompt, double temperature, int maxTokens, boolean jsonMode) {
        String url = LlmProviderPreset.normalizeBaseUrl(target.baseUrl()) + "/chat/completions";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", target.modelId());
        body.put("messages", List.of(Map.of("role", "user", "content", prompt)));
        body.put("temperature", temperature);
        if (maxTokens > 0) body.put("max_tokens", maxTokens);
        if (jsonMode && !"OLLAMA".equals(target.preset()) && !"LM_STUDIO".equals(target.preset())) {
            body.put("response_format", Map.of("type", "json_object"));
        }

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(35))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8));
        applyOpenAiAuth(req, target);

        HttpResponse<String> res = send(req.build());
        if (res.statusCode() >= 400) {
            throw new IllegalStateException(extractHttpError(res.statusCode(), res.body()));
        }
        return parseOpenAiText(res.body());
    }

    private void openAiStream(LlmTarget target, String prompt, double temperature, int maxTokens, Consumer<String> onDelta) {
        String url = LlmProviderPreset.normalizeBaseUrl(target.baseUrl()) + "/chat/completions";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", target.modelId());
        body.put("messages", List.of(Map.of("role", "user", "content", prompt)));
        body.put("temperature", temperature);
        body.put("stream", true);
        if (maxTokens > 0) body.put("max_tokens", maxTokens);

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8));
        applyOpenAiAuth(req, target);

        try {
            HttpResponse<java.io.InputStream> res = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (res.statusCode() >= 400) {
                try (java.io.InputStream errStream = res.body()) {
                    String errBody = readBoundedString(errStream, 65_536);
                    throw new IllegalStateException(extractHttpError(res.statusCode(), errBody));
                }
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String payload = line.substring(5).trim();
                    if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                    JsonNode node = objectMapper.readTree(payload);
                    JsonNode delta = node.path("choices").path(0).path("delta").path("content");
                    if (delta.isTextual() && !delta.asText().isEmpty()) {
                        onDelta.accept(delta.asText());
                    }
                }
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new IllegalStateException("Streaming failed: " + safeErrorMessage(ex.getMessage()), ex);
        }
    }

    private List<String> fetchOpenAiModels(LlmTarget target) {
        String url = LlmProviderPreset.normalizeBaseUrl(target.baseUrl()) + "/models";
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .GET();
        applyOpenAiAuth(req, target);

        HttpResponse<String> res = send(req.build());
        if (res.statusCode() >= 400) {
            throw new IllegalStateException(extractHttpError(res.statusCode(), res.body()));
        }
        try {
            JsonNode data = objectMapper.readTree(res.body()).path("data");
            List<String> ids = new ArrayList<>();
            if (data.isArray()) {
                for (JsonNode item : data) {
                    String id = item.path("id").asText("").trim();
                    if (!id.isEmpty() && !id.toLowerCase().contains("embed") && !id.toLowerCase().contains("whisper")) {
                        ids.add(id);
                    }
                }
            }
            ids.sort(String::compareToIgnoreCase);
            return ids.size() > 150 ? ids.subList(0, 150) : ids;
        } catch (Exception ex) {
            throw new IllegalStateException("Could not parse model list.");
        }
    }

    private void applyOpenAiAuth(HttpRequest.Builder req, LlmTarget target) {
        if (target.apiKey() != null && !target.apiKey().isBlank()) {
            req.header("Authorization", "Bearer " + target.apiKey().trim());
        }
        if ("OPENROUTER".equalsIgnoreCase(target.preset())) {
            req.header("HTTP-Referer", "https://digital-memory-engine.local");
            req.header("X-Title", "Digital Memory Engine");
        }
    }

    private String parseOpenAiText(String raw) {
        try {
            JsonNode root = objectMapper.readTree(raw);
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            return content.isTextual() ? content.asText().trim() : "";
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid JSON response from OpenAI-compatible provider.");
        }
    }

    // ==================== 2. ANTHROPIC CLAUDE ====================

    private String anthropicGenerate(LlmTarget target, String prompt, double temperature, int maxTokens) {
        String url = LlmProviderPreset.normalizeBaseUrl(target.baseUrl()) + "/messages";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", target.modelId());
        body.put("max_tokens", maxTokens > 0 ? maxTokens : 1200);
        body.put("temperature", Math.min(1.0, Math.max(0.0, temperature)));
        body.put("messages", List.of(Map.of("role", "user", "content", prompt)));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(40))
                .header("Content-Type", "application/json")
                .header("x-api-key", target.apiKey() == null ? "" : target.apiKey().trim())
                .header("anthropic-version", ANTHROPIC_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> res = send(req);
        if (res.statusCode() >= 400) {
            throw new IllegalStateException(extractHttpError(res.statusCode(), res.body()));
        }
        try {
            JsonNode content = objectMapper.readTree(res.body()).path("content");
            StringBuilder sb = new StringBuilder();
            if (content.isArray()) {
                for (JsonNode block : content) {
                    if ("text".equals(block.path("type").asText())) {
                        sb.append(block.path("text").asText(""));
                    }
                }
            }
            return sb.toString().trim();
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid JSON response from Anthropic.");
        }
    }

    private void anthropicStream(LlmTarget target, String prompt, double temperature, int maxTokens, Consumer<String> onDelta) {
        String url = LlmProviderPreset.normalizeBaseUrl(target.baseUrl()) + "/messages";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", target.modelId());
        body.put("max_tokens", maxTokens > 0 ? maxTokens : 1500);
        body.put("temperature", Math.min(1.0, Math.max(0.0, temperature)));
        body.put("stream", true);
        body.put("messages", List.of(Map.of("role", "user", "content", prompt)));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("x-api-key", target.apiKey() == null ? "" : target.apiKey().trim())
                .header("anthropic-version", ANTHROPIC_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<java.io.InputStream> res = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (res.statusCode() >= 400) {
                try (java.io.InputStream errStream = res.body()) {
                    String errBody = readBoundedString(errStream, 65_536);
                    throw new IllegalStateException(extractHttpError(res.statusCode(), errBody));
                }
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String payload = line.substring(5).trim();
                    if (payload.isEmpty()) continue;
                    JsonNode node = objectMapper.readTree(payload);
                    if ("content_block_delta".equals(node.path("type").asText())) {
                        String text = node.path("delta").path("text").asText("");
                        if (!text.isEmpty()) onDelta.accept(text);
                    }
                }
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new IllegalStateException("Anthropic streaming failed: " + safeErrorMessage(ex.getMessage()), ex);
        }
    }

    private List<String> fetchAnthropicModels(LlmTarget target) {
        String url = LlmProviderPreset.normalizeBaseUrl(target.baseUrl()) + "/models";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("x-api-key", target.apiKey() == null ? "" : target.apiKey().trim())
                .header("anthropic-version", ANTHROPIC_VERSION)
                .GET()
                .build();
        HttpResponse<String> res = send(req);
        if (res.statusCode() >= 400) {
            return LlmProviderPreset.find("ANTHROPIC").map(LlmProviderPreset.PresetInfo::suggestedModels).orElse(List.of());
        }
        try {
            JsonNode data = objectMapper.readTree(res.body()).path("data");
            List<String> ids = new ArrayList<>();
            if (data.isArray()) {
                for (JsonNode item : data) {
                    String id = item.path("id").asText("").trim();
                    if (!id.isEmpty()) ids.add(id);
                }
            }
            return ids.isEmpty()
                    ? LlmProviderPreset.find("ANTHROPIC").map(LlmProviderPreset.PresetInfo::suggestedModels).orElse(List.of())
                    : ids;
        } catch (Exception ex) {
            return LlmProviderPreset.find("ANTHROPIC").map(LlmProviderPreset.PresetInfo::suggestedModels).orElse(List.of());
        }
    }

    // ==================== 3. GOOGLE GEMINI (NATIVE PATH) ====================

    private String geminiGenerate(LlmTarget target, String prompt, double temperature, int maxTokens, boolean jsonMode) {
        String base = LlmProviderPreset.normalizeBaseUrl(target.baseUrl());
        String model = cleanGeminiModel(target.modelId());
        String url = base.contains(":generateContent")
                ? base
                : base + "/v1beta/models/" + model + ":generateContent";

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("temperature", temperature);
        if (maxTokens > 0) cfg.put("maxOutputTokens", maxTokens);
        if (jsonMode) cfg.put("responseMimeType", "application/json");
        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of("text", prompt)))),
                "generationConfig", cfg);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(35))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", target.apiKey() == null ? "" : target.apiKey().trim())
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> res = send(req);
        if (res.statusCode() >= 400) {
            throw new IllegalStateException(extractHttpError(res.statusCode(), res.body()));
        }
        return parseGeminiText(res.body());
    }

    private void geminiStream(LlmTarget target, String prompt, double temperature, int maxTokens, Consumer<String> onDelta) {
        String base = LlmProviderPreset.normalizeBaseUrl(target.baseUrl());
        String model = cleanGeminiModel(target.modelId());
        String url = base.contains(":generateContent")
                ? base.replace(":generateContent", ":streamGenerateContent?alt=sse")
                : base + "/v1beta/models/" + model + ":streamGenerateContent?alt=sse";

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("temperature", temperature);
        if (maxTokens > 0) cfg.put("maxOutputTokens", maxTokens);
        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of("text", prompt)))),
                "generationConfig", cfg);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("x-goog-api-key", target.apiKey() == null ? "" : target.apiKey().trim())
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<java.io.InputStream> res = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (res.statusCode() >= 400) {
                try (java.io.InputStream errStream = res.body()) {
                    String errBody = readBoundedString(errStream, 65_536);
                    throw new IllegalStateException(extractHttpError(res.statusCode(), errBody));
                }
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String payload = line.substring(5).trim();
                    if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                    String text = parseGeminiText(payload, false);
                    if (!text.isEmpty()) onDelta.accept(text);
                }
            }
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new IllegalStateException("Gemini streaming failed: " + safeErrorMessage(ex.getMessage()), ex);
        }
    }

    private List<String> fetchGeminiModels(LlmTarget target) {
        String base = LlmProviderPreset.normalizeBaseUrl(target.baseUrl());
        int idx = base.indexOf("/v1beta");
        String root = idx > 0 ? base.substring(0, idx) : base;
        String url = root + "/v1beta/models?pageSize=100";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("x-goog-api-key", target.apiKey() == null ? "" : target.apiKey().trim())
                .GET()
                .build();
        HttpResponse<String> res = send(req);
        if (res.statusCode() >= 400) {
            throw new IllegalStateException(extractHttpError(res.statusCode(), res.body()));
        }
        try {
            JsonNode models = objectMapper.readTree(res.body()).path("models");
            List<String> out = new ArrayList<>();
            if (models.isArray()) {
                for (JsonNode m : models) {
                    String name = m.path("name").asText("");
                    boolean canGenerate = false;
                    for (JsonNode method : m.path("supportedGenerationMethods")) {
                        if ("generateContent".equals(method.asText())) {
                            canGenerate = true;
                            break;
                        }
                    }
                    if (canGenerate && !name.isEmpty()) {
                        out.add(name.replaceFirst("^models/", ""));
                    }
                }
            }
            return out.isEmpty()
                    ? LlmProviderPreset.find("GEMINI").map(LlmProviderPreset.PresetInfo::suggestedModels).orElse(List.of())
                    : out;
        } catch (Exception ex) {
            return LlmProviderPreset.find("GEMINI").map(LlmProviderPreset.PresetInfo::suggestedModels).orElse(List.of());
        }
    }

    private String cleanGeminiModel(String model) {
        if (model == null || model.isBlank()) return "gemini-2.5-flash";
        String cleaned = model.trim().replaceFirst("^models/", "");
        if (!cleaned.matches("[a-zA-Z0-9._:-]{1,120}")) {
            throw new IllegalArgumentException("Invalid Gemini model ID format");
        }
        return cleaned;
    }

    private String parseGeminiText(String raw) {
        return parseGeminiText(raw, true);
    }

    private String parseGeminiText(String raw, boolean trim) {
        try {
            JsonNode root = objectMapper.readTree(raw);
            JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
            if (!parts.isArray()) return "";
            StringBuilder sb = new StringBuilder();
            for (JsonNode p : parts) {
                if (p.has("text")) sb.append(p.path("text").asText(""));
            }
            return trim ? sb.toString().trim() : sb.toString();
        } catch (Exception ex) {
            return "";
        }
    }

    // ==================== Shared Utilities ====================

    private HttpResponse<String> send(HttpRequest req) {
        try {
            return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("Could not reach provider: " + safeErrorMessage(ex.getMessage()), ex);
        }
    }

    private String writeJson(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize request payload.", ex);
        }
    }

    private String extractHttpError(int status, String body) {
        try {
            JsonNode node = objectMapper.readTree(body);
            JsonNode msg = node.path("error").path("message");
            if (msg.isTextual() && !msg.asText().isBlank()) {
                return "HTTP " + status + ": " + safeErrorMessage(msg.asText());
            }
            if (node.path("message").isTextual()) {
                return "HTTP " + status + ": " + safeErrorMessage(node.path("message").asText());
            }
        } catch (Exception ignored) { /* raw fallback */ }
        if (status == 401 || status == 403) return "HTTP " + status + ": Invalid or unauthorized API key.";
        if (status == 404) return "HTTP 404: Endpoint URL or model ID not found.";
        if (status == 429) return "HTTP 429: Provider rate limit exceeded.";
        return "HTTP " + status + ": Provider returned an error.";
    }

    private String safeErrorMessage(String msg) {
        if (msg == null || msg.isBlank()) return "Connection failed.";
        String cleaned = msg.replaceAll(
                "(?i)(sk-[a-z0-9_-]{8,}|AIza[a-z0-9_-]{12,}|gsk_[a-z0-9_-]{8,}|xai-[a-z0-9_-]{8,}|r8_[a-z0-9_-]{8,}|hf_[a-z0-9_-]{8,}|pplx-[a-z0-9_-]{8,}|Bearer\\s+[a-z0-9._~+/-]{12,})",
                "[REDACTED]");
        return cleaned.length() > 260 ? cleaned.substring(0, 260) + "…" : cleaned;
    }

    private static String readBoundedString(java.io.InputStream in, int maxBytes) throws java.io.IOException {
        if (in == null) return "";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while (total < maxBytes && (n = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
            out.write(buf, 0, n);
            total += n;
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
