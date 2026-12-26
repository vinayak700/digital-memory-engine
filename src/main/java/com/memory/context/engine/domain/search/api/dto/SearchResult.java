package com.memory.context.engine.domain.search.api.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Search result DTO enriched with composite ranking signals.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SearchResult {
    private Long id;
    private String title;
    private String content;
    private double similarityScore;
    private Integer importanceScore;
    private List<String> tags;
    private Double avgOutcome;
}
