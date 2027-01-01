package com.memory.context.engine.domain.brain.api;

import com.memory.context.engine.domain.brain.repository.PersonalBrainModelRepository;
import com.memory.context.engine.domain.brain.service.BrainConsolidationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * REST API for the AES-256-GCM Encrypted Personal Brain Model ("You v1 -> vN")
 * and Personalized Memory Segments ("Cognitive Rooms").
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class BrainController {

    private final BrainConsolidationService brainService;
    private final com.memory.context.engine.domain.cognition.CognitiveDynamicsService cognitiveDynamicsService;
    private final com.memory.context.engine.domain.cognition.BrainXRayService brainXRayService;
    private final com.memory.context.engine.domain.cognition.BrainDigestService brainDigestService;
    private final com.memory.context.engine.domain.cognition.DecisionSimulatorService decisionSimulatorService;
    private final com.memory.context.engine.domain.memory.service.MemoryService memoryService;
    private final com.memory.context.engine.domain.ml.MlTelemetryMetricsService mlTelemetryMetricsService;

    @GetMapping("/brain/ml-status")
    public ResponseEntity<com.memory.context.engine.domain.ml.MlTelemetryMetricsService.MlStatusSnapshot> getMlStatus() {
        return ResponseEntity.ok(mlTelemetryMetricsService.getStatusForUser(currentUser()));
    }

    @GetMapping("/brain/digest")
    public ResponseEntity<com.memory.context.engine.domain.cognition.BrainDigestService.BrainDigest> getDigest() {
        return ResponseEntity.ok(brainDigestService.getDigest(currentUser()));
    }

    @GetMapping("/brain/dynamics")
    public ResponseEntity<com.memory.context.engine.domain.cognition.CognitiveDynamicsService.DynamicsSnapshot> getDynamics() {
        return ResponseEntity.ok(cognitiveDynamicsService.getDynamicsSnapshot(currentUser()));
    }

    @GetMapping("/brain/xray")
    public ResponseEntity<com.memory.context.engine.domain.cognition.BrainXRayService.XRaySnapshot> getXRay() {
        return ResponseEntity.ok(brainXRayService.analyzeForUser(currentUser()));
    }

    @PostMapping("/brain/open-loops/{memoryId}/resolve")
    public ResponseEntity<Map<String, Object>> resolveOpenLoop(
            @PathVariable Long memoryId,
            @RequestBody(required = false) ResolveLoopRequest request) {
        return ResponseEntity.ok(memoryService.resolveOpenLoop(
                memoryId, request != null ? request.note() : null));
    }

    @PostMapping("/brain/decide")
    public ResponseEntity<?> simulateDecision(
            @RequestBody com.memory.context.engine.domain.cognition.DecisionSimulatorService.DecisionRequest request) {
        try {
            return ResponseEntity.ok(decisionSimulatorService.simulate(currentUser(), request));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @GetMapping("/brain")
    public ResponseEntity<BrainConsolidationService.BrainViewResponse> getBrain(
            @RequestParam(required = false) Long segmentId) {
        return ResponseEntity.ok(brainService.getCurrentBrain(currentUser(), segmentId));
    }

    @GetMapping("/brain/versions")
    public ResponseEntity<List<PersonalBrainModelRepository.VersionSummaryView>> listVersions(
            @RequestParam(required = false) Long segmentId) {
        return ResponseEntity.ok(brainService.listVersions(currentUser(), segmentId));
    }

    @GetMapping("/brain/versions/{version}")
    public ResponseEntity<BrainConsolidationService.BrainViewResponse> getVersion(
            @PathVariable int version,
            @RequestParam(required = false) Long segmentId) {
        return ResponseEntity.ok(brainService.getVersion(currentUser(), segmentId, version));
    }

    @PostMapping("/brain/consolidate")
    public ResponseEntity<?> consolidate(
            @RequestParam(required = false) Long segmentId,
            @RequestParam(defaultValue = "false") boolean force) {
        try {
            return ResponseEntity.ok(brainService.consolidate(currentUser(), segmentId, force));
        } catch (IllegalStateException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("already running")) {
                return ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(Map.of("message", ex.getMessage()));
            }
            throw ex;
        }
    }

    @PostMapping("/brain/export")
    public ResponseEntity<Map<String, Object>> exportEncrypted(
            @RequestParam(required = false) Long segmentId,
            @RequestBody ExportRequest request) {
        return ResponseEntity.ok(brainService.exportEncryptedBrain(
                currentUser(), segmentId, request != null ? request.passphrase() : null));
    }

    @GetMapping("/segments")
    public ResponseEntity<List<BrainConsolidationService.SegmentResponse>> listSegments() {
        return ResponseEntity.ok(brainService.listSegments(currentUser()));
    }

    @PostMapping("/segments")
    public ResponseEntity<BrainConsolidationService.SegmentResponse> createSegment(
            @RequestBody BrainConsolidationService.SegmentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(brainService.createSegment(currentUser(), request));
    }

    @PatchMapping("/segments/{id}")
    public ResponseEntity<BrainConsolidationService.SegmentResponse> updateSegment(
            @PathVariable Long id,
            @RequestBody BrainConsolidationService.SegmentRequest request) {
        return ResponseEntity.ok(brainService.updateSegment(currentUser(), id, request));
    }

    @DeleteMapping("/segments/{id}")
    public ResponseEntity<Void> deleteSegment(@PathVariable Long id) {
        brainService.deleteSegment(currentUser(), id);
        return ResponseEntity.noContent().build();
    }

    private String currentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    public record ExportRequest(String passphrase) {}

    public record ResolveLoopRequest(String note) {}
}
