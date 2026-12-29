package com.memory.context.engine.domain.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.infrastructure.resilience.ResilientAiExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Single-pass multimodal intent router: converts raw spoken audio (+ optional screen snapshot)
 * OR typed text into a validated VoiceCommandPlan in one fast Gemini HTTP call (thinkingBudget=0).
 * Audio and screenshots stay strictly in memory for the call and are never logged or persisted here.
 */
@Slf4j
@Service
public class VoiceIntentRouter {

    public static final int MAX_AUDIO_BYTES = 2 * 1024 * 1024;
    public static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;

    private static final Set<String> ALLOWED_AUDIO_MIMES = Set.of(
            "audio/webm", "audio/mp4", "audio/x-m4a", "audio/m4a",
            "audio/ogg", "audio/wav", "audio/x-wav", "audio/mpeg", "audio/aac");
    private static final Set<String> ALLOWED_IMAGE_MIMES = Set.of(
            "image/jpeg", "image/jpg", "image/png", "image/webp");
    private static final Set<String> ALLOWED_ROUTES = Set.of(
            "/", "/memories", "/timeline", "/topics", "/brain", "/decide", "/graph", "/ask", "/settings");

    private final String apiKey;
    private final String apiUrl;
    private final ObjectMapper objectMapper;
    private final ResilientAiExecutor resilientAiExecutor;
    private final RestClient restClient;

    public VoiceIntentRouter(
            ObjectMapper objectMapper,
            ResilientAiExecutor resilientAiExecutor,
            @Value("${gemini.api.key:}") String apiKey,
            @Value("${gemini.api.url:https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent}") String apiUrl) {
        this.objectMapper = objectMapper;
        this.resilientAiExecutor = resilientAiExecutor;
        this.apiKey = apiKey;
        this.apiUrl = apiUrl;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(client);
        rf.setReadTimeout(Duration.ofSeconds(15));
        this.restClient = RestClient.builder().requestFactory(rf).build();
    }

    public AssistantModels.VoiceCommandPlan route(
            AssistantModels.MediaAttachmentInput audio,
            AssistantModels.MediaAttachmentInput screenshot,
            String typedText,
            String timezone,
            List<String> recentTagHints) {

        validateMedia(audio, screenshot);

        String safeText = typedText == null ? "" : typedText.trim();
        if (!hasAudio(audio) && !hasImage(screenshot) && safeText.isEmpty()) {
            return clarifyPlan("", 0.0, "I didn't catch any audio or text.");
        }

        if (apiKey == null || apiKey.isBlank()) {
            return safeText.isEmpty()
                    ? clarifyPlan("", 0.0, "Voice AI key is not configured on the server.")
                    : ruleFallback(safeText);
        }

        String systemPrompt = buildRoutingPrompt(timezone, recentTagHints, !safeText.isEmpty(), hasImage(screenshot));
        List<Map<String, Object>> parts = new ArrayList<>();
        parts.add(Map.of("text", systemPrompt));
        if (!safeText.isEmpty()) {
            parts.add(Map.of("text", "USER_TEXT_COMMAND: " + truncate(safeText, 1200)));
        }
        if (hasImage(screenshot)) {
            String imgMime = normalizeMime(screenshot.mimeType(), "image/jpeg");
            parts.add(Map.of("inlineData", Map.of(
                    "mimeType", imgMime,
                    "data", Base64.getEncoder().encodeToString(screenshot.bytes()))));
        }
        if (hasAudio(audio)) {
            String audioMime = normalizeAudioMime(audio.mimeType());
            parts.add(Map.of("inlineData", Map.of(
                    "mimeType", audioMime,
                    "data", Base64.getEncoder().encodeToString(audio.bytes()))));
        }

        Map<String, Object> genConfig = new LinkedHashMap<>();
        genConfig.put("temperature", 0.0);
        genConfig.put("responseMimeType", "application/json");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contents", List.of(Map.of("parts", parts)));
        body.put("generationConfig", genConfig);

        long t0 = System.nanoTime();
        String rawJson = resilientAiExecutor.execute(
                "gemini-voice-router",
                2,
                250L,
                () -> {
                    String respStr = restClient.post()
                            .uri(apiUrl)
                            .header("x-goog-api-key", apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body)
                            .retrieve()
                            .body(String.class);
                    return safeExtractCandidateText(respStr);
                },
                () -> null);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        log.debug("VoiceIntentRouter completed latencyMs={} audioBytes={} hasImg={} hasText={}",
                ms, hasAudio(audio) ? audio.bytes().length : 0, hasImage(screenshot), !safeText.isEmpty());

        if (rawJson == null || rawJson.isBlank()) {
            return safeText.isEmpty()
                    ? clarifyPlan("", 0.0, "Could not reach voice AI right now — try again.")
                    : ruleFallback(safeText);
        }

        return parsePlanJson(rawJson, safeText);
    }

    /**
     * Synthesizes a concise, news-anchor style spoken briefing from already-decrypted recent memories.
     * Falls back cleanly to a deterministic summary if Gemini is unavailable.
     */
    public String synthesizeBriefing(List<AssistantModels.BriefingItem> items, String timeWindow) {
        if (items == null || items.isEmpty()) {
            return "You haven't saved any memories for " + friendlyWindow(timeWindow) + " yet.";
        }
        String deterministic = deterministicBriefing(items, timeWindow);
        if (apiKey == null || apiKey.isBlank()) {
            return deterministic;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("You are the user's crisp, intelligent personal memory anchor. ")
          .append("Give a warm, news-style briefing of the user's saved notes from ")
          .append(friendlyWindow(timeWindow))
          .append(" in 2 to 4 short spoken sentences (max 85 words). ")
          .append("Highlight themes, key facts, and decisions. Do NOT use markdown, bullet lists, or bracket citations.\n\nNOTES:\n");
        for (int i = 0; i < Math.min(items.size(), 10); i++) {
            AssistantModels.BriefingItem it = items.get(i);
            sb.append(i + 1).append(". ")
              .append(it.title())
              .append(it.tags() != null && !it.tags().isEmpty() ? " [" + String.join(", ", it.tags()) + "]" : "")
              .append(": ")
              .append(truncate(it.excerpt(), 260))
              .append("\n");
        }

        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of("text", sb.toString())))),
                "generationConfig", Map.of(
                        "temperature", 0.35,
                        "maxOutputTokens", 180));

        String out = resilientAiExecutor.execute(
                "gemini-voice-briefing",
                2,
                250L,
                () -> {
                    String respStr = restClient.post()
                            .uri(apiUrl)
                            .header("x-goog-api-key", apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body)
                            .retrieve()
                            .body(String.class);
                    return safeExtractCandidateText(respStr);
                },
                () -> null);

        if (out == null || out.isBlank()) {
            return deterministic;
        }
        return out.replaceAll("[*#`_]+", "").trim();
    }

    public VoiceCommandPlanFallbackTestSupport parsePlanJsonForTest(String raw, String fallbackTranscript) {
        return new VoiceCommandPlanFallbackTestSupport(parsePlanJson(raw, fallbackTranscript));
    }

    public record VoiceCommandPlanFallbackTestSupport(AssistantModels.VoiceCommandPlan plan) {}

    AssistantModels.VoiceCommandPlan parsePlanJson(String rawJson, String fallbackTranscript) {
        String cleaned = rawJson.trim();
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.replaceAll("^```(?:json)?\\s*", "").replaceAll("\\s*```$", "").trim();
        }
        try {
            JsonNode n = objectMapper.readTree(cleaned);
            String intentStr = n.path("intent").asText("CLARIFY").trim().toUpperCase(Locale.ROOT);
            AssistantIntentType intent;
            try {
                intent = AssistantIntentType.valueOf(intentStr);
            } catch (IllegalArgumentException ex) {
                intent = AssistantIntentType.CLARIFY;
            }
            double confidence = clamp(n.path("confidence").asDouble(0.0), 0.0, 1.0);
            String transcript = textOr(n, "transcript", fallbackTranscript);
            String title = textOr(n, "title", "");
            String content = textOr(n, "content", transcript);
            List<String> tags = new ArrayList<>();
            if (n.has("tags") && n.get("tags").isArray()) {
                for (JsonNode t : n.get("tags")) {
                    String s = t.asText("").trim().toLowerCase(Locale.ROOT);
                    if (!s.isEmpty() && tags.size() < 6) {
                        tags.add(s);
                    }
                }
            }
            Integer importance = n.has("importanceScore") && n.get("importanceScore").isNumber()
                    ? (int) clamp(n.get("importanceScore").asInt(5), 1, 10)
                    : 5;
            String timeWindow = textOr(n, "timeWindow", "today").toLowerCase(Locale.ROOT);
            if (!Set.of("today", "yesterday", "week", "latest").contains(timeWindow)) {
                timeWindow = "latest";
            }
            Integer limit = n.has("limit") && n.get("limit").isNumber()
                    ? (int) clamp(n.get("limit").asInt(6), 1, 15)
                    : 6;
            String query = textOr(n, "query", transcript);
            String targetRoute = textOr(n, "targetRoute", "");
            if (!targetRoute.isEmpty() && !ALLOWED_ROUTES.contains(targetRoute)) {
                targetRoute = "";
            }
            String spokenReply = textOr(n, "spokenReply", "");

            if (intent == AssistantIntentType.CREATE_MEMORY && (content == null || content.isBlank())) {
                return clarifyPlan(transcript, Math.min(confidence, 0.4), "What would you like me to save?");
            }
            if (intent == AssistantIntentType.NAVIGATE && targetRoute.isEmpty()) {
                return clarifyPlan(transcript, Math.min(confidence, 0.4), "Which section should I open?");
            }

            return new AssistantModels.VoiceCommandPlan(
                    intent, confidence, transcript, title, content, tags,
                    importance, timeWindow, limit, query, targetRoute, spokenReply);
        } catch (Exception ex) {
            log.debug("Failed to parse VoiceIntentRouter JSON: {}", ex.getMessage());
            return fallbackTranscript != null && !fallbackTranscript.isBlank()
                    ? ruleFallback(fallbackTranscript)
                    : clarifyPlan("", 0.0, "I couldn't understand that cleanly — try speaking again.");
        }
    }

    /**
     * Fast deterministic fallback for typed commands when Gemini is unavailable.
     */
    AssistantModels.VoiceCommandPlan ruleFallback(String raw) {
        String s = raw == null ? "" : raw.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.matches("^(open|go to|show) (my )?(knowledge )?graph.*")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.NAVIGATE, 0.9, s, "", "", List.of(), 5, "latest", 6, "", "/graph", "Opening your Knowledge Graph.");
        }
        if (lower.matches("^(open|go to|show) (my )?timeline.*")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.NAVIGATE, 0.9, s, "", "", List.of(), 5, "latest", 6, "", "/timeline", "Opening Timeline.");
        }
        if (lower.matches("^(open|go to|show) (my )?(brain|my brain).*")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.NAVIGATE, 0.9, s, "", "", List.of(), 5, "latest", 6, "", "/brain", "Opening My Brain.");
        }
        if (lower.matches("^(open|go to|show) settings.*")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.NAVIGATE, 0.9, s, "", "", List.of(), 5, "latest", 6, "", "/settings", "Opening Settings.");
        }
        if (lower.matches("^(open|go to|show) (library|memories|notes).*")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.NAVIGATE, 0.9, s, "", "", List.of(), 5, "latest", 6, "", "/memories", "Opening Library.");
        }
        if (lower.matches("^(open|go to|show) ask( ai)?.*")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.NAVIGATE, 0.9, s, "", "", List.of(), 5, "latest", 6, "", "/ask", "Opening Ask AI.");
        }
        if (lower.matches("^(remember|note|save|record|jot down|add memory)[: ,]+.+")) {
            String body = s.replaceFirst("(?i)^(remember( that)?|note( that)?|save( this| that)?|record( that)?|jot down|add memory)[: ,]+", "").trim();
            String title = body.length() > 54 ? body.substring(0, 54).trim() : body;
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.CREATE_MEMORY, 0.85, s, title, body, List.of(), 6, "latest", 6, "", "", "Saved.");
        }
        if (lower.contains("latest memor") || lower.contains("saved today") || lower.contains("catch me up") || lower.contains("like news") || lower.contains("briefing")) {
            String win = lower.contains("yesterday") ? "yesterday" : (lower.contains("week") ? "week" : (lower.contains("today") ? "today" : "latest"));
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.BRIEFING_RECENT, 0.88, s, "", "", List.of(), 5, win, 6, s, "", "");
        }
        if (lower.startsWith("find ") || lower.startsWith("search ")) {
            String q = s.replaceFirst("(?i)^(find|search( for)?)( my notes( about| on)?| memories( about| on)?)?\\s+", "").trim();
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.SEARCH_MEMORIES, 0.85, s, "", "", List.of(), 5, "latest", 6, q.isEmpty() ? s : q, "", "");
        }
        if (lower.startsWith("should i ") || lower.contains("decide between") || lower.contains("test a decision")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.DECIDE, 0.85, s, "", "", List.of(), 5, "latest", 6, s, "", "");
        }
        if (lower.matches("^(mark|resolve|close|complete|done with)\\s+.+")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.RESOLVE_OPEN_LOOP, 0.80, s, "", "", List.of(), 5, "latest", 6, s, "", "");
        }
        if (lower.matches("^(remind me|set (a )?reminder|set timer).*")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.SET_REMINDER, 0.90, s, "", s, List.of("reminder"), 6, "latest", 6, s, "", "");
        }
        if (lower.contains("my reminders") || lower.contains("pending reminders") || lower.contains("my habits")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.LIST_REMINDERS, 0.90, s, "", "", List.of(), 5, "latest", 6, s, "", "");
        }
        if (lower.endsWith("?") || lower.startsWith("what ") || lower.startsWith("why ") || lower.startsWith("how ") || lower.startsWith("when ") || lower.startsWith("who ")) {
            return new AssistantModels.VoiceCommandPlan(AssistantIntentType.ASK_BRAIN, 0.82, s, "", "", List.of(), 5, "latest", 6, s, "", "");
        }
        return clarifyPlan(s, 0.45, "Choose what you'd like to do with that.");
    }

    private void validateMedia(AssistantModels.MediaAttachmentInput audio, AssistantModels.MediaAttachmentInput screenshot) {
        if (hasAudio(audio)) {
            if (audio.bytes().length > MAX_AUDIO_BYTES) {
                throw new IllegalArgumentException("Voice command audio exceeds 2 MB limit");
            }
            String m = normalizeAudioMime(audio.mimeType());
            if (!ALLOWED_AUDIO_MIMES.contains(m)) {
                throw new IllegalArgumentException("Unsupported audio format: " + m);
            }
        }
        if (hasImage(screenshot)) {
            if (screenshot.bytes().length > MAX_IMAGE_BYTES) {
                throw new IllegalArgumentException("Attached screen snapshot exceeds 2 MB limit");
            }
            String m = normalizeMime(screenshot.mimeType(), "application/octet-stream");
            if (!ALLOWED_IMAGE_MIMES.contains(m)) {
                throw new IllegalArgumentException("Unsupported screenshot format: " + m);
            }
        }
    }

    private String buildRoutingPrompt(String timezone, List<String> tags, boolean hasText, boolean hasScreen) {
        String tagHint = (tags == null || tags.isEmpty()) ? "none" : String.join(", ", tags.stream().limit(20).toList());
        String tz = (timezone == null || timezone.isBlank()) ? "UTC" : timezone;
        return """
                You are the fast intent router for Memory Engine, a private encrypted personal Second Brain app.
                Listen to the user's audio (or read USER_TEXT_COMMAND%s) and classify it into EXACTLY ONE intent.
                Return STRICT JSON ONLY with these exact keys:
                {
                  "intent": "CREATE_MEMORY|BRIEFING_RECENT|ASK_BRAIN|SEARCH_MEMORIES|DECIDE|RESOLVE_OPEN_LOOP|SET_REMINDER|LIST_REMINDERS|NAVIGATE|CLARIFY",
                  "confidence": 0.0 to 1.0,
                  "transcript": "accurate clean transcript of what the user said (or the typed command)",
                  "title": "concise 3-8 word title if CREATE_MEMORY, else empty string",
                  "content": "cleaned, factual, filler-free note content preserving all details/numbers/context%s",
                  "tags": ["1-4 lowercase single-word or hyphenated tags"],
                  "importanceScore": 1 to 10 (decisions/bugs/incidents/commitments=7-9, normal=5, quick notes=3-4),
                  "timeWindow": "today|yesterday|week|latest",
                  "limit": 1 to 12,
                  "query": "refined search/question/decision/open-loop phrase",
                  "targetRoute": "/|/memories|/timeline|/topics|/brain|/decide|/graph|/ask|/settings (only for NAVIGATE)",
                  "spokenReply": "1 crisp friendly sentence confirming the action (for CREATE_MEMORY/NAVIGATE/CLARIFY)"
                }

                Routing rules:
                - CREATE_MEMORY: user wants to remember, save, note, jot down, record, or capture a fact/idea/task/decision/screen item.
                - BRIEFING_RECENT: user asks for latest memories, news-style recap, what they saved today/yesterday/this week, or catch-up.
                - ASK_BRAIN: user asks a question about their past notes, patterns, reasoning, or knowledge.
                - SEARCH_MEMORIES: user wants to find/list notes matching a keyword/topic.
                - DECIDE: user asks for help weighing a choice ("should I...", "help me decide...").
                - RESOLVE_OPEN_LOOP: user says they finished/completed/resolved an open loop or pending task.
                - NAVIGATE: user explicitly asks to open/go to a screen in the app.
                - CLARIFY: audio is silent/unintelligible, or intent is genuinely ambiguous (confidence < 0.70).
                - NEVER execute or imply destructive actions (delete account, wipe data, export keys).
                - If a screenshot is attached, incorporate the visible code/text/diagram concisely into `content` (for CREATE_MEMORY) or `query` (for ASK_BRAIN).
                Timezone: %s. Existing user tags to reuse when relevant: %s. %s
                """.formatted(
                hasScreen ? " and inspect the attached screenshot" : "",
                hasScreen ? " including key visible facts from the screenshot" : "",
                tz,
                tagHint,
                hasText ? "Prefer USER_TEXT_COMMAND when both text and no audio are present." : "");
    }

    private String deterministicBriefing(List<AssistantModels.BriefingItem> items, String timeWindow) {
        int n = items.size();
        String first = items.get(0).title();
        if (n == 1) {
            return "You saved 1 memory for " + friendlyWindow(timeWindow) + ": " + first + ".";
        }
        String second = items.get(1).title();
        return "You saved " + n + " memories for " + friendlyWindow(timeWindow)
                + ", led by " + first + " and " + second + ".";
    }

    private String friendlyWindow(String w) {
        if (w == null) return "recently";
        return switch (w) {
            case "today" -> "today";
            case "yesterday" -> "yesterday";
            case "week" -> "this week";
            default -> "your latest captures";
        };
    }

    private AssistantModels.VoiceCommandPlan clarifyPlan(String transcript, double conf, String reply) {
        return new AssistantModels.VoiceCommandPlan(
                AssistantIntentType.CLARIFY, conf, transcript == null ? "" : transcript,
                "", "", List.of(), 5, "latest", 6, transcript == null ? "" : transcript, "", reply);
    }

    private String safeExtractCandidateText(String respStr) {
        if (respStr == null || respStr.isBlank()) return null;
        try {
            return extractCandidateText(objectMapper.readTree(respStr));
        } catch (Exception ex) {
            log.debug("Failed to parse Gemini HTTP response body: {}", ex.getMessage());
            return null;
        }
    }

    private String extractCandidateText(JsonNode root) {
        if (root == null) return null;
        JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
        if (parts.isArray() && !parts.isEmpty()) {
            return parts.get(0).path("text").asText("");
        }
        return null;
    }

    private boolean hasAudio(AssistantModels.MediaAttachmentInput a) {
        return a != null && a.present();
    }

    private boolean hasImage(AssistantModels.MediaAttachmentInput i) {
        return i != null && i.present();
    }

    private String normalizeAudioMime(String raw) {
        String m = normalizeMime(raw, "audio/webm");
        if ("audio/x-wav".equals(m)) return "audio/wav";
        if ("audio/x-m4a".equals(m) || "audio/m4a".equals(m)) return "audio/mp4";
        return m;
    }

    private String normalizeMime(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        return raw.split(";")[0].trim().toLowerCase(Locale.ROOT);
    }

    private String textOr(JsonNode n, String field, String fallback) {
        if (!n.has(field) || n.get(field).isNull()) return fallback == null ? "" : fallback;
        String v = n.get(field).asText("").trim();
        return v.isEmpty() ? (fallback == null ? "" : fallback) : v;
    }

    private double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
