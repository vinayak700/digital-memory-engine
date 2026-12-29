package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.reminder.service.ReminderService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
public class SetReminderHandler implements AssistantActionHandler {

    private static final Pattern IN_DURATION = Pattern.compile("\\bin\\s+(\\d{1,4})\\s*(m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)\\b");

    private final ReminderService reminderService;

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.SET_REMINDER;
    }

    @Override
    public AssistantModels.AssistantResponse execute(
            String requestId,
            AssistantModels.CommandContext context,
            AssistantModels.VoiceCommandPlan plan,
            long startedNanos) {

        String raw = (plan.transcript() != null && !plan.transcript().isBlank())
                ? plan.transcript()
                : (plan.query() == null ? "" : plan.query());
        String title = (plan.title() != null && !plan.title().isBlank())
                ? plan.title().trim()
                : stripReminderPrefix(raw);
        if (title.isBlank()) title = "Reminder";

        Instant dueAt = parseRelativeDueAt(raw, plan.timeWindow());
        String repeat = raw.toLowerCase(Locale.ROOT).contains("every day") || raw.toLowerCase(Locale.ROOT).contains("daily")
                ? "DAILY"
                : (raw.toLowerCase(Locale.ROOT).contains("every week") || raw.toLowerCase(Locale.ROOT).contains("weekly")
                        ? "WEEKLY"
                        : "NONE");

        ReminderService.ReminderDto created = reminderService.create(
                context.userId(),
                new ReminderService.CreateReminderRequest(title, dueAt, repeat, null));

        String reply = "Reminder set: " + created.title() + ".";
        return new AssistantModels.AssistantResponse(
                requestId,
                intent().name(),
                plan.confidence(),
                "executed",
                plan.transcript(),
                reply,
                reply,
                "/",
                null,
                created.id(),
                List.of("reminder"),
                List.of(),
                null,
                List.of(),
                null,
                Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L));
    }

    static Instant parseRelativeDueAt(String raw, String timeWindow) {
        String lower = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        Matcher m = IN_DURATION.matcher(lower);
        if (m.find()) {
            long val = Long.parseLong(m.group(1));
            String unit = m.group(2);
            if (unit.startsWith("h")) return Instant.now().plus(Duration.ofHours(val));
            if (unit.startsWith("d")) return Instant.now().plus(Duration.ofDays(val));
            return Instant.now().plus(Duration.ofMinutes(val));
        }
        if (lower.contains("tomorrow")) return Instant.now().plus(Duration.ofDays(1));
        if ("week".equalsIgnoreCase(timeWindow)) return Instant.now().plus(Duration.ofDays(7));
        return Instant.now().plus(Duration.ofHours(1));
    }

    static String stripReminderPrefix(String raw) {
        if (raw == null) return "";
        return raw.replaceFirst("(?i)^(remind me( in \\d+\\s*(m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)| tomorrow)?\\s*(to|about)?\\s*)", "")
                .replaceFirst("(?i)^set (a )?reminder( to| for)?\\s+", "")
                .trim();
    }
}
