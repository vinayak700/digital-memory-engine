package com.memory.context.engine.domain.ml;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Phase M2 contextual RRF fusion weight router.
 * Adapts (wVector, wFts, wTrgm) to query shape (exact tech symbol vs temporal vs reflective)
 * with strictly bounded weights so no retrieval channel can starve.
 * Defaults to static baseline (1.2, 1.0, 0.6) when app.ml.bandit.enabled=false.
 */
@Component
public class ContextualBanditRrfRouter {

    public enum QueryClass {
        EXACT_TECH,
        TEMPORAL,
        REFLECTIVE,
        GENERAL
    }

    public record FusionWeights(QueryClass queryClass, double vectorWeight, double ftsWeight, double trgmWeight) {}

    public static final FusionWeights DEFAULT_WEIGHTS = new FusionWeights(QueryClass.GENERAL, 1.2, 1.0, 0.6);

    private static final Pattern EXACT_TECH_PATTERN = Pattern.compile(
            "(?:[a-z]+[_\\-./][a-z0-9]+|c\\+\\+|c#|\\.net|(?:\\b(?:v\\d+(?:\\.\\d+)?|\\d+(?:ms|s|kb|mb|gb|mi|gi)|[A-Z0-9_]{4,})\\b|\\b\\d+%)(?!\\w))");
    private static final Pattern TEMPORAL_PATTERN = Pattern.compile(
            "\\b(yesterday|today|last\\s+week|last\\s+month|recent(?:ly)?|latest|earlier|before|after|changed?|evolved?|since|when)\\b");
    private static final Pattern REFLECTIVE_PATTERN = Pattern.compile(
            "\\b(why|should\\s+i|how\\s+did\\s+i|lesson|mistake|trade[- ]?off|decide|decision|pattern|believe|principle|compare)\\b");

    private final boolean enabled;

    @Autowired
    public ContextualBanditRrfRouter(@Value("${app.ml.bandit.enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public FusionWeights routeWeights(String rawQuery) {
        if (!enabled || rawQuery == null || rawQuery.isBlank()) {
            return DEFAULT_WEIGHTS;
        }
        QueryClass qc = classify(rawQuery);
        return switch (qc) {
            case EXACT_TECH -> new FusionWeights(qc, 0.95, 1.45, 0.75);
            case TEMPORAL -> new FusionWeights(qc, 1.15, 1.05, 0.55);
            case REFLECTIVE -> new FusionWeights(qc, 1.45, 0.85, 0.45);
            case GENERAL -> DEFAULT_WEIGHTS;
        };
    }

    public static QueryClass classify(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return QueryClass.GENERAL;
        String trimmed = rawQuery.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (TEMPORAL_PATTERN.matcher(lower).find()) return QueryClass.TEMPORAL;
        if (REFLECTIVE_PATTERN.matcher(lower).find()) return QueryClass.REFLECTIVE;
        if (EXACT_TECH_PATTERN.matcher(trimmed).find() || EXACT_TECH_PATTERN.matcher(lower).find()) {
            return QueryClass.EXACT_TECH;
        }
        return QueryClass.GENERAL;
    }
}
