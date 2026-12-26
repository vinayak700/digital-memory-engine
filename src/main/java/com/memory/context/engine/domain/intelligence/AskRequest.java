package com.memory.context.engine.domain.intelligence;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request to ask a question to the Answer Synthesis Engine.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AskRequest {

    @NotBlank(message = "Question is required")
    @Size(min = 1, max = 6000, message = "Question must be 1-6000 characters")
    private String question;

    /**
     * Whether to include related memories via graph expansion.
     */
    @Builder.Default
    @JsonSetter(nulls = Nulls.SKIP)
    private Boolean includeRelated = true;

    /**
     * Maximum number of source memories to use.
     */
    @Builder.Default
    @JsonSetter(nulls = Nulls.SKIP)
    private Integer maxSources = 5;

    /**
     * Optional Mirror Mode persona: STANDARD | MIRROR_CURRENT | MIRROR_OPTIMAL | MIRROR_CRITIC
     */
    @Builder.Default
    @JsonSetter(nulls = Nulls.SKIP)
    private String personaMode = "STANDARD";

    /**
     * Optional Cognitive Room segment scope for brain model prompt injection.
     */
    private Long segmentId;

    /**
     * Optional persistent encrypted thread ID for cross-device working memory continuity.
     */
    private Long threadId;

    /**
     * Optional recent conversation turns (working memory) for multi-turn follow-up recall.
     */
    @jakarta.validation.Valid
    @Size(max = 8, message = "History cannot exceed 8 turns")
    private java.util.List<HistoryTurn> recentHistory;

    public record HistoryTurn(
            @NotBlank @Size(max = 16) String role,
            @NotBlank @Size(max = 1500) String content) {}
}
