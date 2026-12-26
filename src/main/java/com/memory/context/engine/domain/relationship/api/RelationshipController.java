package com.memory.context.engine.domain.relationship.api;

import com.memory.context.engine.domain.relationship.api.dto.CreateRelationshipRequest;
import com.memory.context.engine.domain.relationship.api.dto.GraphSnapshotDto;
import com.memory.context.engine.domain.relationship.api.dto.RelatedMemoryDto;
import com.memory.context.engine.domain.relationship.service.GraphService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * REST controller for typed knowledge graph operations.
 */
@RestController
@RequestMapping("/api/v1/relationships")
@RequiredArgsConstructor
public class RelationshipController {

    private final GraphService graphService;

    @PostMapping
    public ResponseEntity<Void> createRelationship(@Valid @RequestBody CreateRelationshipRequest request) {
        graphService.createRelationship(request);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @GetMapping("/graph")
    public ResponseEntity<GraphSnapshotDto> getGraphSnapshot() {
        return ResponseEntity.ok(graphService.getGraphSnapshot());
    }

    @GetMapping("/path")
    public ResponseEntity<Map<String, Object>> findPath(
            @RequestParam("from") Long fromId,
            @RequestParam("to") Long toId) {
        List<Long> path = graphService.findShortestPath(fromId, toId);
        return ResponseEntity.ok(Map.of("from", fromId, "to", toId, "path", path));
    }

    @GetMapping("/memory/{memoryId}")
    public ResponseEntity<List<RelatedMemoryDto>> getRelatedMemories(@PathVariable Long memoryId) {
        return ResponseEntity.ok(graphService.getRelatedMemories(memoryId));
    }

    @PostMapping("/memory/{memoryId}/relink")
    public ResponseEntity<Map<String, Object>> relinkMemory(@PathVariable Long memoryId) {
        int created = graphService.relinkMemory(memoryId);
        return ResponseEntity.ok(Map.of("memoryId", memoryId, "linksCreated", created));
    }

    @PostMapping("/relink-all")
    public ResponseEntity<Map<String, Object>> relinkAll() {
        int queued = graphService.relinkAllForCurrentUser();
        return ResponseEntity.ok(Map.of("linksQueued", queued, "linksCreated", queued));
    }

    @GetMapping("/linking-status")
    public ResponseEntity<com.memory.context.engine.domain.relationship.service.IntelligentLinkingService.LinkingStatus> linkingStatus() {
        return ResponseEntity.ok(graphService.getLinkingStatus());
    }

    @PostMapping("/retry-failed-links")
    public ResponseEntity<Map<String, Object>> retryFailedLinks() {
        int requeued = graphService.retryFailedLinksForCurrentUser();
        return ResponseEntity.ok(Map.of("requeued", requeued));
    }

    @GetMapping("/memory/{memoryId}/traverse")
    public ResponseEntity<Set<Long>> traverseGraph(
            @PathVariable Long memoryId,
            @RequestParam(defaultValue = "2") int depth) {
        return ResponseEntity.ok(graphService.traverseGraph(memoryId, Math.min(depth, 5)));
    }

    @DeleteMapping("/{relationshipId}")
    public ResponseEntity<Void> deleteRelationship(@PathVariable Long relationshipId) {
        graphService.deleteRelationship(relationshipId);
        return ResponseEntity.noContent().build();
    }
}
