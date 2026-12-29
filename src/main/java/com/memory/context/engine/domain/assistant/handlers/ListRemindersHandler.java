package com.memory.context.engine.domain.assistant.handlers;

import com.memory.context.engine.domain.assistant.AssistantActionHandler;
import com.memory.context.engine.domain.assistant.AssistantIntentType;
import com.memory.context.engine.domain.assistant.AssistantModels;
import com.memory.context.engine.domain.reminder.service.ReminderService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class ListRemindersHandler implements AssistantActionHandler {

    private final ReminderService reminderService;

    @Override
    public AssistantIntentType intent() {
        return AssistantIntentType.LIST_REMINDERS;
    }

    @Override
    public AssistantModels.AssistantResponse execute(
            String requestId,
            AssistantModels.CommandContext context,
            AssistantModels.VoiceCommandPlan plan,
            long startedNanos) {

        List<ReminderService.ReminderDto> list = reminderService.listForUser(context.userId(), true);
        List<AssistantModels.BriefingItem> items = list.stream().limit(8).map(r ->
                new AssistantModels.BriefingItem(
                        r.id(),
                        r.title(),
                        r.overdue() ? "Due now" : ("Due " + r.dueAt().toString()),
                        r.overdue() ? 9 : 6,
                        r.repeatRule() != null && !"NONE".equals(r.repeatRule())
                                ? List.of(r.repeatRule().toLowerCase())
                                : List.of("reminder"),
                        r.dueAt().toString())).toList();

        String reply = list.isEmpty()
                ? "You have no pending reminders."
                : "You have " + list.size() + (list.size() == 1 ? " reminder: " : " reminders, starting with ")
                        + list.get(0).title() + ".";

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
                null,
                List.of(),
                items,
                null,
                List.of(),
                null,
                Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L));
    }
}
