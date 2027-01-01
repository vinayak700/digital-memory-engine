package com.memory.context.engine.domain.reminder.api;

import com.memory.context.engine.domain.cognition.AdaptiveLearningService;
import com.memory.context.engine.domain.reminder.service.ReminderService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ReminderController {

    private final ReminderService reminderService;
    private final AdaptiveLearningService adaptiveLearningService;

    @GetMapping("/reminders")
    public ResponseEntity<List<ReminderService.ReminderDto>> list(
            @RequestParam(defaultValue = "true") boolean pendingOnly) {
        return ResponseEntity.ok(reminderService.listForUser(currentUser(), pendingOnly));
    }

    @PostMapping("/reminders")
    public ResponseEntity<ReminderService.ReminderDto> create(
            @RequestBody ReminderService.CreateReminderRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(reminderService.create(currentUser(), req));
    }

    @PostMapping("/reminders/{id}/complete")
    public ResponseEntity<ReminderService.CompleteResult> complete(@PathVariable Long id) {
        return ResponseEntity.ok(reminderService.completeWithNext(currentUser(), id));
    }

    @PostMapping("/reminders/{id}/snooze")
    public ResponseEntity<ReminderService.ReminderDto> snooze(
            @PathVariable Long id,
            @RequestParam(defaultValue = "15") int minutes) {
        return ResponseEntity.ok(reminderService.snooze(currentUser(), id, minutes));
    }

    @DeleteMapping("/reminders/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        reminderService.delete(currentUser(), id);
        return ResponseEntity.noContent().build();
    }

    /** Lightweight closed-loop behavioral feedback endpoint (OPEN, SEARCH_CLICK, PIN, ASK_HIT). */
    @PostMapping("/brain/signals")
    public ResponseEntity<Map<String, Object>> recordSignal(@RequestBody SignalRequest req) {
        boolean recorded = false;
        if (req != null && req.signalType() != null) {
            String safeQuery = req.query() != null && req.query().length() > 256
                    ? req.query().substring(0, 256)
                    : req.query();
            recorded = adaptiveLearningService.recordSignal(
                    currentUser(), req.memoryId(), req.edgeId(), req.signalType(), safeQuery);
        }
        return ResponseEntity.accepted().body(Map.of("ok", true, "recorded", recorded));
    }

    public record SignalRequest(Long memoryId, Long edgeId, String signalType, String query) {}

    private String currentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
