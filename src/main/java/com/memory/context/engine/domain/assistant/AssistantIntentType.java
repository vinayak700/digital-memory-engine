package com.memory.context.engine.domain.assistant;

/**
 * Supported intents for the universal Voice / Live / Screen-Share Assistant.
 * Destructive account or bulk actions are intentionally excluded for prompt-injection safety.
 */
public enum AssistantIntentType {
    CREATE_MEMORY(RiskTier.REVERSIBLE_WRITE),
    BRIEFING_RECENT(RiskTier.SAFE_READ),
    ASK_BRAIN(RiskTier.SAFE_READ),
    SEARCH_MEMORIES(RiskTier.SAFE_READ),
    DECIDE(RiskTier.SAFE_READ),
    RESOLVE_OPEN_LOOP(RiskTier.REVERSIBLE_WRITE),
    SET_REMINDER(RiskTier.REVERSIBLE_WRITE),
    LIST_REMINDERS(RiskTier.SAFE_READ),
    NAVIGATE(RiskTier.SAFE_READ),
    CLARIFY(RiskTier.CLARIFY);

    private final RiskTier riskTier;

    AssistantIntentType(RiskTier riskTier) {
        this.riskTier = riskTier;
    }

    public RiskTier getRiskTier() {
        return riskTier;
    }

    public enum RiskTier {
        SAFE_READ,
        REVERSIBLE_WRITE,
        CLARIFY
    }
}
