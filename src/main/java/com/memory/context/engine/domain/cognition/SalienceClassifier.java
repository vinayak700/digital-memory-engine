package com.memory.context.engine.domain.cognition;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Amygdala-inspired deterministic salience classifier (<0.05ms, zero LLM cost).
 * Mirrors biological emotional/stakes consolidation: breakthroughs, painful mistakes,
 * incidents, and pivotal decisions receive stronger memory salience than routine notes.
 */
public final class SalienceClassifier {

    public enum SalienceType {
        REGRET(1.38),
        BREAKTHROUGH(1.32),
        FRICTION(1.28),
        DECISION(1.22),
        INSIGHT(1.18),
        ROUTINE(1.00);

        public final double baseWeight;

        SalienceType(double baseWeight) {
            this.baseWeight = baseWeight;
        }
    }

    public record SalienceResult(SalienceType type, double weight) {}

    private static final Pattern REGRET_PATTERN = Pattern.compile(
            "\\b(regret|mistake|should have|shouldn't have|wrong|lesson|postmortem|never again|blind spot|avoid)\\b");
    private static final Pattern BREAKTHROUGH_PATTERN = Pattern.compile(
            "\\b(breakthrough|slashed|solved|fixed|resolved|dropped|faster|optimization|discovered|realized|unlocked|win)\\b");
    private static final Pattern FRICTION_PATTERN = Pattern.compile(
            "\\b(incident|outage|crash|bug|failure|failed|broke|starvation|timeout|spike|500|deadlock|regression|leak|bottleneck|blocked)\\b");
    private static final Pattern DECISION_PATTERN = Pattern.compile(
            "\\b(decided|decision|chose|trade[- ]?off|switched|migrated|architecture|strategy|plan|prioritiz\\w*|committed)\\b");
    private static final Pattern INSIGHT_PATTERN = Pattern.compile(
            "\\b(insight|pattern|principle|hypothesis|mental model|framework|takeaway|realization)\\b");

    private SalienceClassifier() {}

    public static SalienceResult classify(String title, String content, int importanceScore) {
        return classify(title, content, importanceScore, null);
    }

    public static SalienceResult classify(String title, String content, int importanceScore, Double avgOutcome) {
        String text = ((title == null ? "" : title) + " " + (content == null ? "" : content))
                .toLowerCase(Locale.ROOT);

        SalienceType type;
        if (REGRET_PATTERN.matcher(text).find()) {
            type = SalienceType.REGRET;
        } else if (avgOutcome != null && avgOutcome <= 2.0) {
            type = SalienceType.FRICTION;
        } else if (BREAKTHROUGH_PATTERN.matcher(text).find()) {
            type = SalienceType.BREAKTHROUGH;
        } else if (FRICTION_PATTERN.matcher(text).find()) {
            type = SalienceType.FRICTION;
        } else if (DECISION_PATTERN.matcher(text).find()) {
            type = SalienceType.DECISION;
        } else if (INSIGHT_PATTERN.matcher(text).find() || importanceScore >= 8) {
            type = SalienceType.INSIGHT;
        } else {
            type = SalienceType.ROUTINE;
        }

        double weight = type.baseWeight;
        if (importanceScore >= 9) {
            weight += 0.07;
        } else if (importanceScore <= 3 && type == SalienceType.ROUTINE) {
            weight = 0.88;
        }
        if (avgOutcome != null) {
            if (avgOutcome >= 4.5) weight += 0.05;
            else if (avgOutcome <= 2.0) weight += 0.06; // painful lessons stick!
        }

        double clamped = Math.max(0.85, Math.min(1.45, Math.round(weight * 1000.0) / 1000.0));
        return new SalienceResult(type, clamped);
    }
}
