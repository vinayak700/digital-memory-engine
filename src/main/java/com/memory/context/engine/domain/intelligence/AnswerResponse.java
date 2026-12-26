package com.memory.context.engine.domain.intelligence;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Response from the Answer Synthesis Engine.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AnswerResponse {

    private String question;

    private String answer;

    private double confidence;

    private List<SourceReference> sources;

    private List<Long> relatedMemories;

    private String cacheStatus;

    private TimingBreakdown timings;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TimingBreakdown {
        private long retrieveMs;
        private long graphMs;
        private long llmMs;
        private long totalMs;
    }
}
