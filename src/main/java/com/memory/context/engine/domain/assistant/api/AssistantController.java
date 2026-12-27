package com.memory.context.engine.domain.assistant.api;

import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.assistant.AssistantService;
import com.memory.context.engine.domain.assistant.GeminiLiveTokenService;
import com.memory.context.engine.domain.assistant.VoiceIntentRouter;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/assistant")
@RequiredArgsConstructor
public class AssistantController {

    private final AssistantService assistantService;
    private final GeminiLiveTokenService liveTokenService;
    private final UserRepository userRepository;

    @PostMapping(value = "/command", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<AssistantModels.AssistantResponse> command(
            @RequestParam(value = "audio", required = false) MultipartFile audio,
            @RequestParam(value = "screenshot", required = false) MultipartFile screenshot,
            @RequestParam(value = "text", required = false) String text,
            @RequestParam(value = "timezone", required = false, defaultValue = "UTC") String timezone,
            @RequestParam(value = "autoExecute", required = false, defaultValue = "true") boolean autoExecute,
            @RequestParam(value = "keepAudio", required = false, defaultValue = "false") boolean keepAudio,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId) throws IOException {

        String userId = currentUser();
        AssistantModels.MediaAttachmentInput audioIn = toAttachment(audio, VoiceIntentRouter.MAX_AUDIO_BYTES, "voice-command.webm");
        AssistantModels.MediaAttachmentInput screenIn = toAttachment(screenshot, VoiceIntentRouter.MAX_IMAGE_BYTES, "screen-capture.jpg");

        AssistantModels.CommandContext ctx = new AssistantModels.CommandContext(
                userId, timezone, autoExecute, keepAudio, audioIn, screenIn);
        return ResponseEntity.ok(assistantService.handleCommand(requestId, ctx, text));
    }

    @PostMapping(value = "/command/text", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AssistantModels.AssistantResponse> textCommand(
            @RequestBody AssistantModels.TextCommandRequest req,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId) {

        String userId = currentUser();
        AssistantModels.CommandContext ctx = new AssistantModels.CommandContext(
                userId,
                req.timezone() == null ? "UTC" : req.timezone(),
                req.autoExecute() == null || req.autoExecute(),
                false,
                null,
                null);
        return ResponseEntity.ok(assistantService.handleCommand(requestId, ctx, req.text()));
    }

    @PostMapping(value = "/undo", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> undo(@RequestBody AssistantModels.UndoRequest req) {
        return ResponseEntity.ok(assistantService.undo(req));
    }

    @PostMapping(value = "/live/token")
    public ResponseEntity<AssistantModels.LiveTokenResponse> mintLiveToken(
            @RequestBody(required = false) AssistantModels.LiveTokenRequest req) {

        String userId = currentUser();
        String displayName = userRepository.findByUsername(userId)
                .map(u -> (u.getDisplayName() != null && !u.getDisplayName().isBlank()) ? u.getDisplayName() : u.getUsername())
                .orElse(userId);
        String voice = req != null ? req.voice() : null;
        String timezone = req != null ? req.timezone() : "UTC";
        return ResponseEntity.ok(liveTokenService.mintToken(displayName, timezone, voice));
    }

    @PostMapping(value = "/tools/execute", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AssistantModels.ToolExecuteResponse> executeTool(
            @RequestBody AssistantModels.ToolExecuteRequest req) {
        String userId = currentUser();
        return ResponseEntity.ok(assistantService.executeLiveTool(userId, req));
    }

    @PostMapping(value = "/live/save-summary", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<MemoryResponse> saveLiveSummary(
            @RequestBody AssistantModels.LiveSaveSummaryRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(assistantService.saveLiveSummary(req));
    }

    private AssistantModels.MediaAttachmentInput toAttachment(MultipartFile file, int maxBytes, String fallbackName) throws IOException {
        if (file == null || file.isEmpty()) return null;
        if (file.getSize() > maxBytes) {
            throw new IllegalArgumentException("Uploaded attachment exceeds " + (maxBytes / (1024 * 1024)) + " MB limit");
        }
        String name = (file.getOriginalFilename() != null && !file.getOriginalFilename().isBlank())
                ? file.getOriginalFilename()
                : fallbackName;
        return new AssistantModels.MediaAttachmentInput(file.getBytes(), file.getContentType(), name);
    }

    private String currentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
