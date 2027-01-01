package com.memory.context.engine.domain.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.search.service.HybridReranker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Phase M2 native Java LTR model evaluator (< 0.2ms per query, zero Python runtime on hot path).
 * Loads an optional SHA-256-verified JSON artifact ("linear" or "stump_ensemble") trained offline
 * strictly on anonymized ml_rank_impressions numerical features.
 *
 * Rollback: set app.ml.ranker.version=v0-heuristic and restart/redeploy instance.
 */
@Slf4j
@Component
public class LearnedRankerModel {

    public static final String HEURISTIC_VERSION = "v0-heuristic";
    private static final double MAX_ABS_WEIGHT = 20.0;
    private static final int MAX_STUMPS = 128;
    private static final int MAX_ARTIFACT_BYTES = 256 * 1024;
    private static final Pattern SAFE_VERSION_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");

    public static final Set<String> SUPPORTED_FEATURES = Set.of(
            "rrf_norm", "raw_sim", "importance_norm", "outcome_norm",
            "salience_norm", "centrality_norm", "recency_norm",
            "adaptive_weight", "heuristic_score");

    public record Stump(String feature, double threshold, double leftValue, double rightValue) {}

    public record LoadedArtifact(
            String version,
            String modelType,
            double bias,
            Map<String, Double> weights,
            List<Stump> stumps
    ) {
        public double score(HybridReranker.RankedEntry entry) {
            double raw = bias;
            if ("linear".equals(modelType)) {
                for (var e : weights.entrySet()) {
                    raw += e.getValue() * featureValue(entry, e.getKey());
                }
            } else if ("stump_ensemble".equals(modelType)) {
                for (Stump s : stumps) {
                    raw += featureValue(entry, s.feature()) <= s.threshold() ? s.leftValue() : s.rightValue();
                }
            }
            double prob = 1.0 / (1.0 + Math.exp(-Math.max(-20.0, Math.min(20.0, raw))));
            return Math.max(0.0, Math.min(1.0, Math.round(prob * 1000.0) / 1000.0));
        }
    }

    private final String configuredVersion;
    private final LoadedArtifact activeArtifact;

    @Autowired
    public LearnedRankerModel(
            ObjectMapper objectMapper,
            @Value("${app.ml.ranker.version:v0-heuristic}") String configuredVersion,
            @Value("${app.ml.ranker.model-path:}") String modelPath,
            @Value("${app.ml.ranker.model-sha256:}") String expectedSha256) {
        this.configuredVersion = (configuredVersion == null || configuredVersion.isBlank())
                ? HEURISTIC_VERSION
                : configuredVersion.trim();
        LoadedArtifact loaded = null;
        if (!HEURISTIC_VERSION.equalsIgnoreCase(this.configuredVersion)
                && modelPath != null && !modelPath.isBlank()) {
            try {
                if (expectedSha256 == null || expectedSha256.isBlank()) {
                    throw new SecurityException("app.ml.ranker.model-sha256 is required when loading a learned LTR artifact");
                }
                Path path = Path.of(modelPath.trim());
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("Artifact path is not a regular file (symlinks rejected)");
                }
                byte[] bytes;
                try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = in.readNBytes(MAX_ARTIFACT_BYTES + 1);
                }
                if (bytes.length > MAX_ARTIFACT_BYTES) {
                    throw new IllegalArgumentException("Artifact exceeds " + MAX_ARTIFACT_BYTES + " bytes");
                }
                verifySha256(bytes, expectedSha256);
                loaded = parseAndValidate(objectMapper, bytes);
                log.info("Loaded learned LTR ranker artifact version={} type={}", loaded.version(), loaded.modelType());
            } catch (Exception e) {
                log.warn("Failed to load learned LTR artifact — staying on {}: {}", HEURISTIC_VERSION, e.getMessage());
            }
        }
        this.activeArtifact = loaded;
    }

    /** Direct constructor for deterministic unit tests. */
    public LearnedRankerModel(LoadedArtifact artifact) {
        this.configuredVersion = artifact != null ? artifact.version() : HEURISTIC_VERSION;
        this.activeArtifact = artifact;
    }

    public boolean isActive() {
        return activeArtifact != null && !HEURISTIC_VERSION.equalsIgnoreCase(configuredVersion);
    }

    public String getVersion() {
        return isActive() ? activeArtifact.version() : HEURISTIC_VERSION;
    }

    public double score(HybridReranker.RankedEntry entry) {
        return isActive() ? activeArtifact.score(entry) : entry.heuristicScore();
    }

    public static LoadedArtifact parseAndValidate(ObjectMapper objectMapper, byte[] jsonBytes) throws Exception {
        JsonNode root = objectMapper.readTree(jsonBytes);
        String version = root.path("version").asText("").trim();
        String modelType = root.path("model_type").asText("").trim();
        if (!SAFE_VERSION_PATTERN.matcher(version).matches() || HEURISTIC_VERSION.equalsIgnoreCase(version)) {
            throw new IllegalArgumentException("Invalid model version");
        }
        JsonNode biasNode = root.path("bias");
        double bias = biasNode.isMissingNode() ? 0.0 : requireFiniteNumber(biasNode, "bias");
        if (Math.abs(bias) > MAX_ABS_WEIGHT) {
            throw new IllegalArgumentException("Out-of-bounds model bias");
        }

        if ("linear".equals(modelType)) {
            JsonNode weightsNode = root.path("weights");
            if (!weightsNode.isObject() || weightsNode.isEmpty()) {
                throw new IllegalArgumentException("Linear model requires non-empty weights");
            }
            Map<String, Double> weights = new LinkedHashMap<>();
            var fields = weightsNode.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String fname = entry.getKey();
                if (!SUPPORTED_FEATURES.contains(fname)) {
                    throw new IllegalArgumentException("Unsupported feature: " + fname);
                }
                double w = requireFiniteNumber(entry.getValue(), fname);
                if (Math.abs(w) > MAX_ABS_WEIGHT) {
                    throw new IllegalArgumentException("Out-of-bounds weight for " + fname);
                }
                weights.put(fname, w);
            }
            return new LoadedArtifact(version, "linear", bias, weights, List.of());
        }

        if ("stump_ensemble".equals(modelType)) {
            JsonNode stumpsNode = root.path("stumps");
            if (!stumpsNode.isArray() || stumpsNode.isEmpty() || stumpsNode.size() > MAX_STUMPS) {
                throw new IllegalArgumentException("Stump ensemble requires 1.." + MAX_STUMPS + " stumps");
            }
            List<Stump> stumps = new ArrayList<>(stumpsNode.size());
            for (JsonNode s : stumpsNode) {
                String fname = s.path("feature").asText("");
                if (!SUPPORTED_FEATURES.contains(fname)) {
                    throw new IllegalArgumentException("Unsupported stump feature: " + fname);
                }
                double thr = requireFiniteNumber(s.path("threshold"), "threshold");
                double lv = requireFiniteNumber(s.path("left_value"), "left_value");
                double rv = requireFiniteNumber(s.path("right_value"), "right_value");
                if (Math.abs(lv) > MAX_ABS_WEIGHT || Math.abs(rv) > MAX_ABS_WEIGHT) {
                    throw new IllegalArgumentException("Invalid stump leaf value");
                }
                stumps.add(new Stump(fname, thr, lv, rv));
            }
            return new LoadedArtifact(version, "stump_ensemble", bias, Map.of(), stumps);
        }

        throw new IllegalArgumentException("Unsupported model_type: " + modelType);
    }

    private static double requireFiniteNumber(JsonNode node, String field) {
        if (node == null || !node.isNumber()) {
            throw new IllegalArgumentException("Non-numeric value for " + field);
        }
        double v = node.asDouble();
        if (!Double.isFinite(v)) {
            throw new IllegalArgumentException("Non-finite value for " + field);
        }
        return v;
    }

    private static void verifySha256(byte[] bytes, String expectedSha256) throws Exception {
        String expected = expectedSha256.trim().toLowerCase();
        String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if (!actual.equals(expected)) {
            throw new SecurityException("LTR model artifact SHA-256 mismatch");
        }
    }

    static double featureValue(HybridReranker.RankedEntry e, String name) {
        return switch (name) {
            case "rrf_norm" -> e.rrfNorm();
            case "raw_sim" -> e.rawSimilarity();
            case "importance_norm" -> e.importanceNorm();
            case "outcome_norm" -> e.outcomeNorm();
            case "salience_norm" -> e.salienceNorm();
            case "centrality_norm" -> e.centralityNorm();
            case "recency_norm" -> e.recencyNorm();
            case "adaptive_weight" -> e.adaptiveWeight();
            case "heuristic_score" -> e.heuristicScore();
            default -> 0.0;
        };
    }
}
