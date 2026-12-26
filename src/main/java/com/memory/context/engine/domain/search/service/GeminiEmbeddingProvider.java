package com.memory.context.engine.domain.search.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Cloud-first embedding provider backed by Gemini Embeddings API (768-dim).
 * Uses explicit connect/read timeouts and fails gracefully when unconfigured.
 */
@Slf4j
@Component
public class GeminiEmbeddingProvider implements EmbeddingProvider {

    public static final int DIMENSION = 768;

    private final RestClient restClient;
    private final String apiKey;
    private final String embeddingUrl;
    private final String modelName;
    private final com.memory.context.engine.infrastructure.resilience.ResilientAiExecutor resilientAiExecutor;
    private final com.github.benmanes.caffeine.cache.Cache<String, float[]> queryCache;

    public GeminiEmbeddingProvider(
            com.memory.context.engine.infrastructure.resilience.ResilientAiExecutor resilientAiExecutor,
            @Value("${gemini.api.key:}") String apiKey,
            @Value("${gemini.embedding.url:https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:embedContent}") String embeddingUrl,
            @Value("${gemini.embedding.model:models/gemini-embedding-001}") String modelName) {
        this.resilientAiExecutor = resilientAiExecutor;
        this.apiKey = apiKey;
        this.embeddingUrl = embeddingUrl;
        this.modelName = modelName;
        this.queryCache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                .maximumSize(500)
                .expireAfterWrite(java.time.Duration.ofMinutes(30))
                .build();

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(10));

        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public Optional<float[]> embedDocument(String text) {
        return embed(text, "RETRIEVAL_DOCUMENT");
    }

    @Override
    public Optional<float[]> embedQuery(String query) {
        if (query == null || query.isBlank()) {
            return Optional.empty();
        }
        String key = query.trim().toLowerCase();
        float[] cached = queryCache.getIfPresent(key);
        if (cached != null) {
            return Optional.of(cached.clone());
        }
        Optional<float[]> computed = embed(query, "RETRIEVAL_QUERY");
        computed.ifPresent(vec -> queryCache.put(key, vec.clone()));
        return computed;
    }

    private Optional<float[]> embed(String text, String taskType) {
        if (apiKey == null || apiKey.isBlank() || text == null || text.isBlank()) {
            return Optional.empty();
        }

        // Truncate very long inputs cleanly to avoid API rejections
        String trimmed = text.length() > 8000 ? text.substring(0, 8000) : text;

        Map<String, Object> body = Map.of(
                "model", modelName,
                "taskType", taskType,
                "outputDimensionality", DIMENSION,
                "content", Map.of("parts", List.of(Map.of("text", trimmed))));

        return resilientAiExecutor.execute(
                "gemini-embeddings",
                3,
                400L,
                () -> {
                    EmbedResponse response = restClient.post()
                            .uri(embeddingUrl)
                            .header("x-goog-api-key", apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body)
                            .retrieve()
                            .body(EmbedResponse.class);

                    if (response != null && response.getEmbedding() != null && response.getEmbedding().getValues() != null) {
                        List<Double> values = response.getEmbedding().getValues();
                        if (values.size() != DIMENSION) {
                            log.warn("Unexpected embedding dimension from Gemini: expected {}, got {}", DIMENSION, values.size());
                            return Optional.empty();
                        }
                        float[] vector = new float[DIMENSION];
                        double normSq = 0.0;
                        for (int i = 0; i < DIMENSION; i++) {
                            float v = values.get(i).floatValue();
                            vector[i] = v;
                            normSq += v * v;
                        }
                        double norm = Math.sqrt(normSq);
                        if (norm > 0.0) {
                            for (int i = 0; i < DIMENSION; i++) {
                                vector[i] /= (float) norm;
                            }
                        }
                        return Optional.of(vector);
                    }
                    return Optional.empty();
                },
                Optional::empty);
    }

    @Override
    public int getDimension() {
        return DIMENSION;
    }

    @Override
    public String getProviderName() {
        return "gemini:" + modelName;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class EmbedResponse {
        private EmbeddingValues embedding;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class EmbeddingValues {
        private List<Double> values;
    }
}
