package com.memory.context.engine.domain.memory.api;

import com.memory.context.engine.domain.memory.service.MemoryOutcomeService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/memories")
@RequiredArgsConstructor
public class FeedbackController {

    private final MemoryOutcomeService outcomeService;

    @GetMapping("/check-ins")
    public ResponseEntity<List<MemoryOutcomeService.CheckInItem>> listPendingCheckIns(
            @RequestParam(defaultValue = "6") int limit,
            @RequestParam(defaultValue = "0") int minAgeDays) {
        return ResponseEntity.ok(outcomeService.listPendingCheckIns(limit, minAgeDays));
    }

    @GetMapping("/{id}/feedback")
    public ResponseEntity<List<MemoryOutcomeService.FeedbackEntry>> getFeedbackHistory(@PathVariable Long id) {
        return ResponseEntity.ok(outcomeService.getFeedbackHistory(id));
    }

    @PostMapping("/{id}/feedback")
    public ResponseEntity<Void> submitFeedback(
            @PathVariable Long id,
            @Valid @RequestBody FeedbackRequest request) {

        outcomeService.recordFeedback(id, request.getScore(), request.getSummary());
        return ResponseEntity.ok().build();
    }

    @Data
    public static class FeedbackRequest {
        @Min(value = 1, message = "Satisfaction score must be between 1 and 5")
        @Max(value = 5, message = "Satisfaction score must be between 1 and 5")
        private int score;

        @Size(max = 1000, message = "Outcome summary must be 1000 characters or fewer")
        private String summary;
    }
}
