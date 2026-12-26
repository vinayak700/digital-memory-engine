package com.memory.context.engine.domain.llm;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * REST API for the BYOK Universal AI Router (encrypted API key vault, presets,
 * live test-ping, live model discovery, and instant MAIN/FAST hot-swap).
 */
@RestController
@RequestMapping("/api/v1/llm")
@RequiredArgsConstructor
public class LlmController {

    private final UserLlmConnectionService connectionService;

    @GetMapping("/presets")
    public ResponseEntity<List<LlmProviderPreset.PresetInfo>> listPresets() {
        return ResponseEntity.ok(LlmProviderPreset.ALL);
    }

    @GetMapping("/connections")
    public ResponseEntity<List<UserLlmConnectionService.ConnectionView>> listConnections() {
        return ResponseEntity.ok(connectionService.listConnections(currentUser()));
    }

    @PostMapping("/connections")
    public ResponseEntity<?> createConnection(@RequestBody UserLlmConnectionService.SaveConnectionRequest request) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(connectionService.createConnection(currentUser(), request));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @PatchMapping("/connections/{id}")
    public ResponseEntity<?> updateConnection(
            @PathVariable long id,
            @RequestBody UserLlmConnectionService.SaveConnectionRequest request) {
        try {
            return ResponseEntity.ok(connectionService.updateConnection(currentUser(), id, request));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/connections/{id}/activate")
    public ResponseEntity<?> activate(
            @PathVariable long id,
            @RequestParam(defaultValue = "MAIN") String slot) {
        try {
            return ResponseEntity.ok(connectionService.activateSlot(currentUser(), id, slot));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/connections/use-platform")
    public ResponseEntity<Map<String, String>> usePlatform(@RequestParam(defaultValue = "MAIN") String slot) {
        connectionService.usePlatformDefault(currentUser(), slot);
        return ResponseEntity.ok(Map.of("status", "ok", "slot", slot.toUpperCase()));
    }

    @DeleteMapping("/connections/{id}")
    public ResponseEntity<?> deleteConnection(@PathVariable long id) {
        try {
            connectionService.deleteConnection(currentUser(), id);
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/connections/test")
    public ResponseEntity<?> testConnection(@RequestBody UserLlmConnectionService.TestConnectionRequest request) {
        try {
            return ResponseEntity.ok(connectionService.testConnection(currentUser(), request));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/connections/models")
    public ResponseEntity<?> fetchModels(@RequestBody UserLlmConnectionService.TestConnectionRequest request) {
        try {
            return ResponseEntity.ok(Map.of("models", connectionService.fetchModels(currentUser(), request)));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    private String currentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
