package com.memory.context.engine.domain.brain.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;

import java.util.ArrayList;
import java.util.List;

/**
 * Decrypted Personal Brain Model payload (encrypted at rest via AES-256-GCM + HKDF-SHA256).
 * Combines:
 * - Letta Core Memory Blocks (compact, bounded, always-ready prompt injection)
 * - Mem0 Atomic Consolidation Ops (ADD / UPDATE / SUPERSEDE / NOOP)
 * - Zep/Graphiti Bi-Temporal Validity (validAt / invalidAt — beliefs evolve, never silently vanish)
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class BrainModelPayload {

    @Builder.Default
    private List<CognitiveItem> principles = new ArrayList<>();

    @Builder.Default
    private List<CognitiveItem> habits = new ArrayList<>();

    @Builder.Default
    private List<CognitiveItem> biases = new ArrayList<>();

    @Builder.Default
    private List<CognitiveItem> blindSpots = new ArrayList<>();

    @Builder.Default
    private StyleSignature styleSignature = new StyleSignature();

    @Builder.Default
    private CalibrationMetrics calibration = new CalibrationMetrics();

    @Builder.Default
    private List<EvolutionOp> changelog = new ArrayList<>();

    public static BrainModelPayload empty() {
        return BrainModelPayload.builder()
                .principles(new ArrayList<>())
                .habits(new ArrayList<>())
                .biases(new ArrayList<>())
                .blindSpots(new ArrayList<>())
                .styleSignature(StyleSignature.builder()
                        .tone("Analytical & practical")
                        .decisionStyle("Evidence-driven")
                        .reasoningDepth("Iterative")
                        .summary("Save a few memories and evolve your brain model to learn your unique reasoning signature.")
                        .vocabularyMarkers(new ArrayList<>())
                        .build())
                .calibration(new CalibrationMetrics())
                .changelog(new ArrayList<>())
                .build();
    }

    /**
     * Compact, token-bounded representation (<~280 tokens) injected into Ask AI / Mirror Mode
     * with sub-millisecond overhead from L1 Caffeine cache.
     */
    public String toCompactPromptBlock(String personaMode) {
        StringBuilder sb = new StringBuilder();
        if ("MIRROR_OPTIMAL".equalsIgnoreCase(personaMode)) {
            sb.append("PERSONA: Optimal Future Version of the user — speak strictly from their highest-confidence proven principles and positive habits; actively warn against their known blind spots and biases.\n");
        } else if ("MIRROR_CRITIC".equalsIgnoreCase(personaMode)) {
            sb.append("PERSONA: Ruthless Devil's Advocate Version of the user — be anti-sycophantic! Actively challenge assumptions using the user's own biases, blind spots, and low-outcome receipts.\n");
        } else if ("MIRROR_CURRENT".equalsIgnoreCase(personaMode)) {
            sb.append("PERSONA: Mirror of the user's Current Brain Model — adopt their reasoning tone, principles, and habits honestly, citing receipts.\n");
        } else {
            sb.append("PERSONALIZED BRAIN PROFILE (use subtly to tailor depth, trade-offs, and tone):\n");
        }

        if (styleSignature != null && styleSignature.getSummary() != null && !styleSignature.getSummary().isBlank()) {
            sb.append("- Style: ").append(styleSignature.getTone()).append(" / ").append(styleSignature.getDecisionStyle())
                    .append(" — ").append(styleSignature.getSummary()).append("\n");
        }
        appendActiveItems(sb, "Proven Principles", principles, 6);
        appendActiveItems(sb, "Habits", habits, 5);
        appendActiveItems(sb, "Known Biases", biases, 4);
        appendActiveItems(sb, "Blind Spots", blindSpots, 4);
        return sb.toString();
    }

    private void appendActiveItems(StringBuilder sb, String label, List<CognitiveItem> list, int max) {
        if (list == null || list.isEmpty()) return;
        List<CognitiveItem> active = list.stream()
                .filter(i -> !"SUPERSEDED".equalsIgnoreCase(i.getStatus()))
                .limit(max)
                .toList();
        if (active.isEmpty()) return;
        sb.append("- ").append(label).append(":\n");
        for (CognitiveItem item : active) {
            sb.append("  * ").append(item.getStatement())
                    .append(" (conf ").append(Math.round(item.getConfidence() * 100)).append("%");
            if (item.getReceiptIds() != null && !item.getReceiptIds().isEmpty()) {
                sb.append(", receipts ").append(item.getReceiptIds());
            }
            sb.append(")\n");
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CognitiveItem {
        private String id;
        private String statement;
        private String polarity; // POSITIVE | NEUTRAL | FRICTION
        private double confidence; // 0.0 - 1.0
        @Builder.Default
        private int evidenceCount = 1;
        @Builder.Default
        private List<Long> receiptIds = new ArrayList<>();
        private String validAt;
        private String invalidAt;
        @Builder.Default
        private String status = "ACTIVE"; // ACTIVE | SUPERSEDED
        private String supersededById;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StyleSignature {
        private String tone;
        private String decisionStyle;
        private String reasoningDepth;
        private String summary;
        @Builder.Default
        private List<String> vocabularyMarkers = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CalibrationMetrics {
        private int totalMemories;
        private double avgImportance;
        private double avgOutcome;
        private double highOutcomeRatio;
        private double graphDensity;
        private String topDomain;
        private int lastDeltaOps;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EvolutionOp {
        private String op; // ADD | UPDATE | SUPERSEDE | NOOP
        private String category; // PRINCIPLE | HABIT | BIAS | BLIND_SPOT | STYLE
        private String summary;
        @Builder.Default
        private List<Long> receiptIds = new ArrayList<>();
        private String timestamp;
    }
}
