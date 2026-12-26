package com.memory.context.engine.domain.memory.api;

import com.memory.context.engine.domain.memory.api.dto.CreateMemoryRequest;
import com.memory.context.engine.domain.memory.api.dto.MemoryResponse;
import com.memory.context.engine.domain.memory.api.dto.UpdateMemoryRequest;
import com.memory.context.engine.domain.memory.service.MemoryService;
import com.memory.context.engine.infrastructure.resilience.IdempotencyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Optional;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/memories")
@RequiredArgsConstructor
public class MemoryController {

    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "id", "title", "importanceScore", "createdAt", "updatedAt");
    private static final int MAX_PAGE_SIZE = 100;

    private final MemoryService memoryService;
    private final IdempotencyService idempotencyService;

    @PostMapping
    public ResponseEntity<MemoryResponse> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateMemoryRequest request) {
        String userId = memoryService.currentUser();
        boolean hasKey = idempotencyKey != null && !idempotencyKey.isBlank();
        String lockToken = "";

        if (hasKey) {
            Optional<MemoryResponse> cached = idempotencyService.findCachedResponse(
                    userId, idempotencyKey, MemoryResponse.class);
            if (cached.isPresent()) {
                return ResponseEntity.status(HttpStatus.OK).body(cached.get());
            }

            lockToken = idempotencyService.tryAcquireLock(userId, idempotencyKey);
            if (lockToken == null) {
                Optional<MemoryResponse> awaited = idempotencyService.awaitCachedResponse(
                        userId, idempotencyKey, MemoryResponse.class, 4000L);
                if (awaited.isPresent()) {
                    return ResponseEntity.status(HttpStatus.OK).body(awaited.get());
                }
                return ResponseEntity.status(HttpStatus.CONFLICT).build();
            }
        }

        try {
            if (hasKey) {
                // Re-check cache after acquiring lock in case winner just finished
                Optional<MemoryResponse> cachedAfterLock = idempotencyService.findCachedResponse(
                        userId, idempotencyKey, MemoryResponse.class);
                if (cachedAfterLock.isPresent()) {
                    return ResponseEntity.status(HttpStatus.OK).body(cachedAfterLock.get());
                }
            }
            MemoryResponse created = memoryService.createMemory(request);
            if (hasKey) {
                idempotencyService.saveResponse(userId, idempotencyKey, created);
            }
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        } finally {
            if (hasKey) {
                idempotencyService.releaseLock(userId, idempotencyKey, lockToken);
            }
        }
    }

    @GetMapping
    public ResponseEntity<List<MemoryResponse>> getMemories(
            @RequestParam(required = false) Long segmentId,
            @PageableDefault(size = 10, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        for (Sort.Order order : pageable.getSort()) {
            if (!ALLOWED_SORT_FIELDS.contains(order.getProperty())) {
                throw new IllegalArgumentException(
                        "Invalid sort field '" + order.getProperty() + "'. Allowed: " + ALLOWED_SORT_FIELDS);
            }
        }
        if (pageable.getPageNumber() > 1000) {
            throw new IllegalArgumentException(
                    "Offset page cannot exceed 1000. Use GET /api/v1/memories/cursor for deep pagination.");
        }
        Pageable bounded = PageRequest.of(
                Math.max(0, pageable.getPageNumber()),
                Math.min(MAX_PAGE_SIZE, Math.max(1, pageable.getPageSize())),
                pageable.getSort());
        return ResponseEntity.ok(memoryService.getActiveMemories(bounded, segmentId));
    }

    @GetMapping("/cursor")
    public ResponseEntity<MemoryService.CursorPage> getMemoriesCursor(
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) Long segmentId,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) Integer minImportance) {
        return ResponseEntity.ok(memoryService.getActiveMemoriesCursor(cursor, size, segmentId, tag, minImportance));
    }

    @GetMapping("/{id}")
    public MemoryResponse get(@PathVariable Long id) {
        return memoryService.getMemory(id);
    }

    @PatchMapping("/{id}")
    public MemoryResponse update(
            @PathVariable Long id,
            @Valid @RequestBody UpdateMemoryRequest request) {
        return memoryService.updateMemory(id, request);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> archive(@PathVariable Long id) {
        memoryService.archiveMemory(id);
        return ResponseEntity.noContent().build();
    }
}
