package com.memory.context.engine.domain.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.assistant.handlers.AskBrainHandler;
import com.memory.context.engine.domain.assistant.handlers.CreateMemoryHandler;
import com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine;
import com.memory.context.engine.domain.media.service.MediaService;
import com.memory.context.engine.domain.memory.api.dto.CreateMemoryRequest;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.memory.service.MemoryService;
import com.memory.context.engine.domain.topic.service.TopicService;
import com.memory.context.engine.infrastructure.resilience.ResilientAiExecutor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AssistantDomainTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ResilientAiExecutor executor = new ResilientAiExecutor();

    @Test
    void routerParsesValidJsonAndRejectsInvalidRoutes() {
        VoiceIntentRouter router = new VoiceIntentRouter(mapper, executor, "", "http://localhost");
        String json = """
                ```json
                {
                  "intent": "CREATE_MEMORY",
                  "confidence": 0.94,
                  "transcript": "remember that our Redis TTL is 60 minutes",
                  "title": "Redis cache TTL",
                  "content": "Our Redis cache TTL is 60 minutes.",
                  "tags": ["Infra", "Redis"],
                  "importanceScore": 7,
                  "targetRoute": "https://evil.example.com",
                  "spokenReply": "Saved under infra."
                }
                ```
                """;
        var plan = router.parsePlanJson(json, "");
        assertEquals(AssistantIntentType.CREATE_MEMORY, plan.intent());
        assertEquals(0.94, plan.confidence(), 0.001);
        assertEquals(List.of("infra", "redis"), plan.tags());
        assertEquals(7, plan.importanceScore());
        assertEquals("", plan.targetRoute(), "Untrusted targetRoute must be stripped");
    }

    @Test
    void routerRuleFallbackClassifiesCoreIntents() {
        VoiceIntentRouter router = new VoiceIntentRouter(mapper, executor, "", "http://localhost");
        assertEquals(AssistantIntentType.CREATE_MEMORY, router.ruleFallback("Remember that pool size is 10").intent());
        assertEquals(AssistantIntentType.BRIEFING_RECENT, router.ruleFallback("give me my latest memories like news").intent());
        assertEquals(AssistantIntentType.ASK_BRAIN, router.ruleFallback("Why did checkout latency spike?").intent());
        assertEquals(AssistantIntentType.SEARCH_MEMORIES, router.ruleFallback("find notes about kubernetes").intent());
        assertEquals(AssistantIntentType.DECIDE, router.ruleFallback("Should I switch to remote work?").intent());
        assertEquals(AssistantIntentType.NAVIGATE, router.ruleFallback("open knowledge graph").intent());
        assertEquals("/graph", router.ruleFallback("open knowledge graph").targetRoute());
    }

    @Test
    void routerRejectsOversizedAndUnsupportedMedia() {
        VoiceIntentRouter router = new VoiceIntentRouter(mapper, executor, "", "http://localhost");
        var badMime = new AssistantModels.MediaAttachmentInput(new byte[]{1, 2, 3}, "application/x-msdownload", "evil.exe");
        assertThrows(IllegalArgumentException.class,
                () -> router.route(badMime, null, "", "UTC", List.of()));

        var tooBig = new AssistantModels.MediaAttachmentInput(new byte[VoiceIntentRouter.MAX_AUDIO_BYTES + 1], "audio/webm", "big.webm");
        assertThrows(IllegalArgumentException.class,
                () -> router.route(tooBig, null, "", "UTC", List.of()));
    }

    @Test
    void assistantServiceDeduplicatesIdempotentRequestsAndClarifiesLowConfidence() {
        VoiceIntentRouter router = mock(VoiceIntentRouter.class);
        MemoryService memoryService = mock(MemoryService.class);
        MediaService mediaService = mock(MediaService.class);
        AnswerSynthesisEngine answerEngine = mock(AnswerSynthesisEngine.class);
        TopicService topicService = mock(TopicService.class);

        when(topicService.getTopics()).thenReturn(List.of());
        when(memoryService.createMemory(any(CreateMemoryRequest.class))).thenReturn(
                MemoryResponse.builder().id(42L).title("Saved note").content("content").importanceScore(6).tags(List.of("work")).build());

        when(router.route(any(), any(), eq("save this"), any(), any())).thenReturn(
                new AssistantModels.VoiceCommandPlan(
                        AssistantIntentType.CREATE_MEMORY, 0.91, "save this", "Saved note",
                        "content", List.of("work"), 6, "latest", 6, "", "", "Saved."));

        AssistantService svc = new AssistantService(
                router,
                List.of(new CreateMemoryHandler(memoryService, mediaService), new AskBrainHandler()),
                memoryService, answerEngine, topicService);

        var ctx = new AssistantModels.CommandContext("alice", "UTC", true, false, null, null);
        var r1 = svc.handleCommand("req-123", ctx, "save this");
        var r2 = svc.handleCommand("req-123", ctx, "save this");

        assertEquals("executed", r1.status());
        assertEquals(42L, r1.createdMemoryId());
        assertEquals(42L, r2.createdMemoryId());
        assertEquals("DELETE_MEMORY", r1.undo().actionType());
        verify(memoryService, times(1)).createMemory(any());

        // Low confidence must clarify instead of writing
        when(router.route(any(), any(), eq("mumble"), any(), any())).thenReturn(
                new AssistantModels.VoiceCommandPlan(
                        AssistantIntentType.CREATE_MEMORY, 0.35, "mumble", "x", "x",
                        List.of(), 5, "latest", 6, "", "", ""));
        var r3 = svc.handleCommand("req-456", ctx, "mumble");
        assertEquals("clarify", r3.status());
        assertFalse(r3.suggestions().isEmpty());
        verify(memoryService, times(1)).createMemory(any());
    }

    @Test
    void assistantUndoSupportsDeleteAndReopenAndRejectsUnknownActions() {
        VoiceIntentRouter router = mock(VoiceIntentRouter.class);
        MemoryService memoryService = mock(MemoryService.class);
        AnswerSynthesisEngine answerEngine = mock(AnswerSynthesisEngine.class);
        TopicService topicService = mock(TopicService.class);

        AssistantService svc = new AssistantService(router, List.of(), memoryService, answerEngine, topicService);
        svc.undo(new AssistantModels.UndoRequest("DELETE_MEMORY", 99L));
        verify(memoryService).archiveMemory(99L);

        svc.undo(new AssistantModels.UndoRequest("REOPEN_OPEN_LOOP", 100L));
        verify(memoryService).reopenOpenLoop(100L);

        assertThrows(IllegalArgumentException.class,
                () -> svc.undo(new AssistantModels.UndoRequest("NUKE_ALL", 1L)));
    }

    @Test
    void liveToolExecutionSupportsPinScreenAndRejectsUnknownTools() {
        VoiceIntentRouter router = mock(VoiceIntentRouter.class);
        MemoryService memoryService = mock(MemoryService.class);
        AnswerSynthesisEngine answerEngine = mock(AnswerSynthesisEngine.class);
        TopicService topicService = mock(TopicService.class);

        AssistantService svc = new AssistantService(router, List.of(), memoryService, answerEngine, topicService);
        var pin = svc.executeLiveTool("alice", new AssistantModels.ToolExecuteRequest(
                "call-1", "pin_screen_note", Map.of("title", "Bug trace", "observation", "NPE at line 42"), "UTC"));
        assertTrue(pin.ok());
        assertEquals("client_upload_screen_frame", pin.result().get("action"));

        var bad = svc.executeLiveTool("alice", new AssistantModels.ToolExecuteRequest(
                "call-2", "delete_account", Map.of(), "UTC"));
        assertFalse(bad.ok());
    }

    @Test
    void liveTokenServiceFallsBackGracefullyWhenDisabledOrMissingKey() {
        GeminiLiveTokenService disabled = new GeminiLiveTokenService(mapper, false, "fake-key", "models/test", "Aoede");
        var r1 = disabled.mintToken("Vinayak", "Asia/Kolkata", "Aoede");
        assertEquals("fallback", r1.mode());
        assertNull(r1.token());

        GeminiLiveTokenService noKey = new GeminiLiveTokenService(mapper, true, "", "models/test", "Aoede");
        var r2 = noKey.mintToken("Vinayak", "Asia/Kolkata", "Aoede");
        assertEquals("fallback", r2.mode());
        assertNotNull(r2.systemInstruction());
    }
}
