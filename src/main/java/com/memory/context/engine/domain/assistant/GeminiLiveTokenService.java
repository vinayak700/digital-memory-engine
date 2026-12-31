package com.memory.context.engine.domain.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mints short-lived, single-use ephemeral Gemini Live API auth tokens so browsers connect
 * DIRECTLY to Gemini's BidiGenerateContentConstrained WebSocket with:
 * - Zero master API key exposure on client
 * - Zero media proxy bottleneck on Render
 * - Full Second-Brain function-calling tools bound at token creation time
 * - Graceful automatic fallback signaling when Live API is unavailable
 */
@Slf4j
@Service
public class GeminiLiveTokenService {

    private static final String AUTH_TOKENS_URL = "https://generativelanguage.googleapis.com/v1beta/auth_tokens";
    private static final String WS_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained?access_token=";

    private static final Set<String> ALLOWED_VOICES = Set.of("Aoede", "Charon", "Fenrir", "Kore", "Puck", "Zephyr");

    private final boolean liveEnabled;
    private final String apiKey;
    private final String defaultModel;
    private final String defaultVoice;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final RestClient restClient;

    public GeminiLiveTokenService(
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            @Value("${gemini.live.enabled:true}") boolean liveEnabled,
            @Value("${gemini.api.key:}") String apiKey,
            @Value("${gemini.live.model:models/gemini-3.8-live}") String defaultModel,
            @Value("${gemini.live.voice:Aoede}") String defaultVoice) {
        this.objectMapper = objectMapper;
        this.liveEnabled = liveEnabled;
        this.apiKey = apiKey;
        this.defaultModel = defaultModel;
        this.defaultVoice = defaultVoice;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .build();
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(client);
        rf.setReadTimeout(Duration.ofSeconds(10));
        this.restClient = RestClient.builder().requestFactory(rf).build();
    }

    public AssistantModels.LiveTokenResponse mintToken(String displayName, String timezone, String requestedVoice) {
        String voice = (requestedVoice != null && ALLOWED_VOICES.contains(requestedVoice.trim()))
                ? requestedVoice.trim()
                : (ALLOWED_VOICES.contains(defaultVoice) ? defaultVoice : "Aoede");
        String systemInstruction = buildLiveSystemInstruction(displayName, timezone);

        if (!liveEnabled) {
            return fallback(voice, systemInstruction, "Gemini Live mode is disabled on this server.");
        }
        if (apiKey == null || apiKey.isBlank()) {
            return fallback(voice, systemInstruction, "GEMINI_API_KEY is not configured.");
        }

        Instant now = Instant.now();
        Instant newSessionExpire = now.plus(2, ChronoUnit.MINUTES);
        Instant expireTime = now.plus(20, ChronoUnit.MINUTES);

        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("model", defaultModel);
        setup.put("generationConfig", Map.of(
                "responseModalities", List.of("AUDIO"),
                "speechConfig", Map.of(
                        "voiceConfig", Map.of(
                                "prebuiltVoiceConfig", Map.of("voiceName", voice)))));
        // Snappy end-of-speech detection kills multi-second dead air after the user stops speaking
        setup.put("realtimeInputConfig", Map.of(
                "automaticActivityDetection", Map.of(
                        "endOfSpeechSensitivity", "END_SENSITIVITY_HIGH",
                        "silenceDurationMs", 450)));
        setup.put("inputAudioTranscription", Map.of());
        setup.put("outputAudioTranscription", Map.of());
        setup.put("systemInstruction", Map.of(
                "parts", List.of(Map.of("text", systemInstruction))));
        setup.put("tools", List.of(Map.of("functionDeclarations", buildToolDeclarations())));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("uses", 1);
        payload.put("expireTime", expireTime.toString());
        payload.put("newSessionExpireTime", newSessionExpire.toString());
        payload.put("bidiGenerateContentSetup", setup);

        try {
            String respStr = restClient.post()
                    .uri(AUTH_TOKENS_URL)
                    .header("x-goog-api-key", apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(String.class);

            JsonNode resp = (respStr == null || respStr.isBlank()) ? null : objectMapper.readTree(respStr);
            String tokenName = resp != null ? resp.path("name").asText("") : "";
            if (tokenName.isBlank()) {
                log.warn("Gemini auth_tokens response missing token name");
                return fallback(voice, systemInstruction, "Could not mint live session token.");
            }

            return new AssistantModels.LiveTokenResponse(
                    "live",
                    tokenName,
                    WS_BASE + tokenName,
                    defaultModel,
                    voice,
                    expireTime,
                    systemInstruction,
                    null);
        } catch (Exception ex) {
            log.warn("Gemini Live ephemeral token mint failed: {}", ex.getMessage());
            return fallback(voice, systemInstruction, "Live voice connection unavailable — using fast turn-by-turn mode.");
        }
    }

    private AssistantModels.LiveTokenResponse fallback(String voice, String systemInstruction, String reason) {
        return new AssistantModels.LiveTokenResponse(
                "fallback", null, null, null, voice, Instant.now().plus(20, ChronoUnit.MINUTES),
                systemInstruction, reason);
    }

    private static String sanitizePromptToken(String s, int maxLen) {
        if (s == null || s.isBlank()) return "";
        String cleaned = s.replaceAll("[\\p{Cc}\\r\\n<>]", "").trim();
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen).trim() : cleaned;
    }

    private String buildLiveSystemInstruction(String displayName, String timezone) {
        String name = sanitizePromptToken(displayName, 60);
        if (name.isEmpty()) name = "there";
        String tz = sanitizePromptToken(timezone, 50);
        if (tz.isEmpty()) tz = "UTC";
        return """
                You are Memory Engine Live — a quiet, accurate voice assistant for %s's private notes (timezone: %s).
                CRITICAL RULES:
                1. Stay SILENT when the session opens. Wait for %s to speak first. Never greet unprompted or ramble.
                2. STRICT GROUNDING: You have NO personal knowledge of %s outside what tools return. NEVER answer personal facts, preferences, past events, or projects from your training data.
                3. Before answering ANY question about what %s wrote, did, decided, or knows, you MUST call `search_memories`, `get_recent_briefing`, or `ask_brain_deep` first.
                4. If tools return no matching notes, say plainly: "I don't see anything about that in your notes yet." Never invent details or guess.
                5. Keep replies brief (1-2 natural sentences), warm, and free of markdown or jargon.
                6. Use `create_memory` when asked to remember/save a note, `pin_screen_note` to save the current shared screen, `resolve_open_loop` to mark a task done, and `simulate_decision` to weigh a choice.
                7. Only describe what is genuinely visible when the user shares their screen.
                8. Never claim you deleted the account or changed security settings.
                """.formatted(name, tz, name, name, name);
    }

    private List<Map<String, Object>> buildToolDeclarations() {
        return List.of(
                Map.of(
                        "name", "create_memory",
                        "description", "Save a new encrypted memory note in the user's Second Brain.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "title", Map.of("type", "STRING", "description", "Short 3-8 word title"),
                                        "content", Map.of("type", "STRING", "description", "Clean factual memory text"),
                                        "tags", Map.of("type", "ARRAY", "items", Map.of("type", "STRING"), "description", "1-4 lowercase tags"),
                                        "importanceScore", Map.of("type", "INTEGER", "description", "1 to 10 importance score")),
                                "required", List.of("title", "content"))),
                Map.of(
                        "name", "get_recent_briefing",
                        "description", "Fetch the user's latest saved memories for a news-style recap.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "window", Map.of("type", "STRING", "description", "today, yesterday, week, or latest"),
                                        "limit", Map.of("type", "INTEGER", "description", "Number of memories, 1-10")),
                                "required", List.of("window"))),
                Map.of(
                        "name", "search_memories",
                        "description", "Hybrid encrypted blind-index + semantic vector search across user memories.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "query", Map.of("type", "STRING", "description", "Search query"),
                                        "limit", Map.of("type", "INTEGER", "description", "Max results 1-8")),
                                "required", List.of("query"))),
                Map.of(
                        "name", "ask_brain_deep",
                        "description", "Run deep GraphRAG + spreading activation synthesis over the user's brain to answer a complex question.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "question", Map.of("type", "STRING", "description", "Full question to answer from memories")),
                                "required", List.of("question"))),
                Map.of(
                        "name", "resolve_open_loop",
                        "description", "Mark a pending open loop or unfinished commitment as resolved.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "query", Map.of("type", "STRING", "description", "Keywords identifying the open loop"),
                                        "note", Map.of("type", "STRING", "description", "Optional short resolution note")),
                                "required", List.of("query"))),
                Map.of(
                        "name", "simulate_decision",
                        "description", "Analyze a choice using the user's Personal Brain Model, past outcomes, and contradictions.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "decision", Map.of("type", "STRING", "description", "Decision statement or question")),
                                "required", List.of("decision"))),
                Map.of(
                        "name", "set_reminder",
                        "description", "Schedule a reminder or daily/weekly habit for the user.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "title", Map.of("type", "STRING", "description", "Short reminder text"),
                                        "inMinutes", Map.of("type", "INTEGER", "description", "Minutes from now if relative (e.g. 20)"),
                                        "dueIso", Map.of("type", "STRING", "description", "ISO-8601 UTC timestamp if absolute"),
                                        "repeatRule", Map.of("type", "STRING", "description", "NONE, DAILY, or WEEKLY")),
                                "required", List.of("title"))),
                Map.of(
                        "name", "list_reminders",
                        "description", "List the user's pending reminders and habits.",
                        "parameters", Map.of("type", "OBJECT", "properties", Map.of())),
                Map.of(
                        "name", "pin_screen_note",
                        "description", "Save a memory summarizing what is currently visible on the user's shared screen. The client attaches the encrypted screenshot automatically.",
                        "parameters", Map.of(
                                "type", "OBJECT",
                                "properties", Map.of(
                                        "title", Map.of("type", "STRING", "description", "Short title for the captured screen"),
                                        "observation", Map.of("type", "STRING", "description", "Detailed factual observation from the screen"),
                                        "tags", Map.of("type", "ARRAY", "items", Map.of("type", "STRING"))),
                                "required", List.of("title", "observation"))));
    }
}
