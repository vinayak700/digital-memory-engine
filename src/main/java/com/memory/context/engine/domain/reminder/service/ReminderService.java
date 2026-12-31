package com.memory.context.engine.domain.reminder.service;

import com.memory.context.engine.domain.brain.crypto.FieldEncryptionService;
import com.memory.context.engine.domain.common.exception.AccessDeniedException;
import com.memory.context.engine.domain.common.exception.InvalidMemoryStateException;
import com.memory.context.engine.domain.common.exception.ResourceNotFoundException;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.reminder.entity.Reminder;
import com.memory.context.engine.domain.reminder.repository.ReminderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class ReminderService {

    public static final String SCOPE_REMINDER_TITLE = "reminder:title";
    private static final Set<String> REPEAT_RULES = Set.of("NONE", "DAILY", "WEEKLY");

    private final ReminderRepository reminderRepository;
    private final MemoryRepository memoryRepository;
    private final FieldEncryptionService fieldCrypto;

    public record ReminderDto(
            Long id,
            String title,
            Long memoryId,
            Instant dueAt,
            String repeatRule,
            String status,
            boolean overdue,
            Instant createdAt,
            Instant completedAt
    ) {}

    public record CreateReminderRequest(
            String title,
            Instant dueAt,
            String repeatRule,
            Long memoryId
    ) {}

    @Transactional(readOnly = true)
    public List<ReminderDto> listForUser(String userId, boolean pendingOnly) {
        List<Reminder> rows = pendingOnly
                ? reminderRepository.findByUserIdAndStatusOrderByDueAtAsc(userId, Reminder.STATUS_PENDING)
                : reminderRepository.findByUserIdOrderByDueAtAsc(userId);
        Instant now = Instant.now();
        return rows.stream().map(r -> toDto(r, now)).toList();
    }

    @Transactional
    public ReminderDto create(String userId, CreateReminderRequest req) {
        if (req == null || req.title() == null || req.title().isBlank()) {
            throw new IllegalArgumentException("Reminder title is required");
        }
        String title = req.title().trim();
        if (title.length() > 300) title = title.substring(0, 300).trim();
        Instant dueAt = req.dueAt() != null ? req.dueAt() : Instant.now().plus(Duration.ofHours(1));
        String repeat;
        if (req.repeatRule() == null || req.repeatRule().isBlank()) {
            repeat = Reminder.REPEAT_NONE;
        } else {
            repeat = req.repeatRule().trim().toUpperCase(Locale.ROOT);
            if (!REPEAT_RULES.contains(repeat)) {
                throw new IllegalArgumentException("Invalid repeatRule: " + repeat);
            }
        }
        if (req.memoryId() != null) {
            memoryRepository.findById(req.memoryId())
                    .filter(m -> userId != null && userId.equals(m.getUserId()) && !m.isArchived())
                    .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));
        }

        Reminder saved = reminderRepository.save(Reminder.builder()
                .userId(userId)
                .memoryId(req.memoryId())
                .titleEnc(fieldCrypto.encrypt(userId, SCOPE_REMINDER_TITLE, title))
                .dueAt(dueAt)
                .repeatRule(repeat)
                .status(Reminder.STATUS_PENDING)
                .build());
        return toDto(saved, Instant.now());
    }

    public record CompleteResult(boolean completed, ReminderDto reminder, ReminderDto nextReminder) {}

    @Transactional
    public CompleteResult completeWithNext(String userId, Long id) {
        Reminder r = loadAuthorized(userId, id);
        Instant now = Instant.now();
        if ("CANCELLED".equalsIgnoreCase(r.getStatus())) {
            throw new InvalidMemoryStateException("Cancelled reminders cannot be completed");
        }
        int updated = reminderRepository.markDoneIfPending(id, userId, now);
        if (updated == 0) {
            return new CompleteResult(true, toDto(r, now), null);
        }
        r.setStatus(Reminder.STATUS_DONE);
        r.setCompletedAt(now);

        ReminderDto nextDto = null;
        // Recurring daily/weekly habits automatically schedule next occurrence
        if (Reminder.REPEAT_DAILY.equals(r.getRepeatRule()) || Reminder.REPEAT_WEEKLY.equals(r.getRepeatRule())) {
            boolean daily = Reminder.REPEAT_DAILY.equals(r.getRepeatRule());
            ZonedDateTime baseZdt = r.getDueAt().atZone(ZoneOffset.UTC);
            Instant nextDue = (daily ? baseZdt.plusDays(1) : baseZdt.plusWeeks(1)).toInstant();
            Instant minNext = now.plus(Duration.ofMinutes(5));
            if (nextDue.isBefore(minNext)) {
                ZonedDateTime nowZdt = now.atZone(ZoneOffset.UTC);
                nextDue = (daily ? nowZdt.plusDays(1) : nowZdt.plusWeeks(1)).toInstant();
            }
            String reencryptedTitle = fieldCrypto.encrypt(
                    userId,
                    SCOPE_REMINDER_TITLE,
                    fieldCrypto.decrypt(userId, SCOPE_REMINDER_TITLE, r.getTitleEnc()));
            Reminder savedNext = reminderRepository.save(Reminder.builder()
                    .userId(userId)
                    .memoryId(r.getMemoryId())
                    .titleEnc(reencryptedTitle)
                    .dueAt(nextDue)
                    .repeatRule(r.getRepeatRule())
                    .status(Reminder.STATUS_PENDING)
                    .build());
            nextDto = toDto(savedNext, now);
        }
        return new CompleteResult(true, toDto(r, now), nextDto);
    }

    @Transactional
    public ReminderDto complete(String userId, Long id) {
        return completeWithNext(userId, id).reminder();
    }

    @Transactional
    public ReminderDto snooze(String userId, Long id, int minutes) {
        Reminder r = loadAuthorized(userId, id);
        if (!Reminder.STATUS_PENDING.equals(r.getStatus())) {
            throw new InvalidMemoryStateException("Only pending reminders can be snoozed");
        }
        int bounded = Math.max(1, Math.min(minutes, 10_080));
        Instant now = Instant.now();
        Instant base = (r.getDueAt() != null && r.getDueAt().isAfter(now)) ? r.getDueAt() : now;
        r.setDueAt(base.plus(Duration.ofMinutes(bounded)));
        r.setStatus(Reminder.STATUS_PENDING);
        return toDto(reminderRepository.save(r), now);
    }

    @Transactional
    public void delete(String userId, Long id) {
        Reminder r = loadAuthorized(userId, id);
        reminderRepository.delete(r);
    }

    @Transactional
    public void cleanupUserData(String userId) {
        reminderRepository.deleteByUserId(userId);
    }

    private Reminder loadAuthorized(String userId, Long id) {
        Reminder r = reminderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Reminder not found"));
        if (!r.getUserId().equals(userId)) {
            throw new AccessDeniedException("You do not have access to this reminder");
        }
        return r;
    }

    private ReminderDto toDto(Reminder r, Instant now) {
        String title = fieldCrypto.decrypt(userIdOrEmpty(r.getUserId()), SCOPE_REMINDER_TITLE, r.getTitleEnc());
        boolean overdue = Reminder.STATUS_PENDING.equals(r.getStatus()) && r.getDueAt().isBefore(now);
        return new ReminderDto(
                r.getId(),
                title == null ? "" : title,
                r.getMemoryId(),
                r.getDueAt(),
                r.getRepeatRule(),
                r.getStatus(),
                overdue,
                r.getCreatedAt(),
                r.getCompletedAt());
    }

    private String userIdOrEmpty(String s) {
        return s == null ? "" : s;
    }
}
