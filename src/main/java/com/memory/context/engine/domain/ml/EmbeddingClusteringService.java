package com.memory.context.engine.domain.ml;

import com.memory.context.engine.domain.cognition.EntityCanonicalizer;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase M1c (embedding clustering for emergent themes/open loops) and
 * Phase M1d (vector-assisted soft entity/topic alias suggestions — confirm before merge).
 * Pure Java, zero LLM cost, bounded input (max 200 vectors) for sub-5ms execution.
 */
@Service
public class EmbeddingClusteringService {

    public static final int MAX_CLUSTER_INPUT = 200;
    public static final double DEFAULT_THEME_THRESHOLD = 0.74;
    public static final double DEFAULT_ALIAS_THRESHOLD = 0.82;
    private static final int MAX_THEMES = 5;
    private static final int MAX_ALIAS_SUGGESTIONS = 5;

    private static final Pattern WORD_PATTERN = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}+#._-]{2,}");
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "are", "was", "were", "have", "has", "had",
            "into", "your", "our", "their", "note", "notes", "memory", "memories", "about", "after", "before",
            "over", "under", "when", "what", "which", "where", "how", "why", "who", "also", "just", "more"
    );

    public record EmbeddedNote(
            long id,
            String title,
            List<String> tags,
            float[] embedding
    ) {}

    public record ThemeCluster(
            String label,
            List<Long> memoryIds,
            List<String> titles,
            double cohesion,
            int unlinkedPairs,
            boolean hasOpenConnection
    ) {}

    public record AliasSuggestion(
            String entityA,
            String entityB,
            double similarity,
            String reason,
            boolean requiresConfirmation
    ) {}

    /**
     * Parses a pgvector/halfvec text literal like "[0.12,-0.04,...]" safely.
     * Returns null on blank/malformed input or non-finite entries.
     */
    public static float[] parseVectorLiteral(String literal) {
        if (literal == null || literal.isBlank()) return null;
        String trimmed = literal.trim();
        if (trimmed.startsWith("[")) trimmed = trimmed.substring(1);
        if (trimmed.endsWith("]")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.isBlank()) return null;
        String[] parts = trimmed.split(",");
        if (parts.length < 4 || parts.length > 4096) return null;
        float[] vec = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                float v = Float.parseFloat(parts[i].trim());
                if (!Float.isFinite(v)) return null;
                vec[i] = v;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return vec;
    }

    /**
     * Greedy normalized-centroid clustering discovering coherent multi-note themes
     * and flagging clusters whose notes are not yet connected by graph edges.
     */
    public List<ThemeCluster> discoverThemes(
            List<EmbeddedNote> notes,
            Set<String> existingEdgeKeys,
            double minSimilarity) {
        if (notes == null || notes.size() < 2) return List.of();
        double threshold = Math.max(0.50, Math.min(0.98, minSimilarity));
        List<EmbeddedNote> capped = notes.size() > MAX_CLUSTER_INPUT ? notes.subList(0, MAX_CLUSTER_INPUT) : notes;

        List<double[]> centroids = new ArrayList<>();
        List<List<EmbeddedNote>> groups = new ArrayList<>();

        for (EmbeddedNote note : capped) {
            if (note.embedding() == null || note.embedding().length == 0) continue;
            float[] norm = normalize(note.embedding());
            if (norm == null) continue;

            int bestCluster = -1;
            double bestSim = threshold;
            for (int c = 0; c < centroids.size(); c++) {
                double[] cent = centroids.get(c);
                if (cent.length != norm.length) continue;
                double sim = dot(norm, cent);
                if (sim >= bestSim) {
                    bestSim = sim;
                    bestCluster = c;
                }
            }
            if (bestCluster >= 0) {
                List<EmbeddedNote> members = groups.get(bestCluster);
                members.add(note);
                updateCentroid(centroids.get(bestCluster), norm, members.size());
            } else {
                double[] seed = new double[norm.length];
                for (int i = 0; i < norm.length; i++) seed[i] = norm[i];
                centroids.add(seed);
                List<EmbeddedNote> list = new ArrayList<>();
                list.add(note);
                groups.add(list);
            }
        }

        Set<String> edgeSet = existingEdgeKeys == null ? Set.of() : existingEdgeKeys;
        List<ThemeCluster> clusters = new ArrayList<>();
        for (int c = 0; c < groups.size(); c++) {
            List<EmbeddedNote> members = groups.get(c);
            if (members.size() < 2) continue;
            double cohesion = computeCohesion(members, centroids.get(c));
            int unlinked = 0;
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    long a = Math.min(members.get(i).id(), members.get(j).id());
                    long b = Math.max(members.get(i).id(), members.get(j).id());
                    if (!edgeSet.contains(a + ":" + b)) {
                        unlinked++;
                    }
                }
            }
            String label = deriveClusterLabel(members);
            clusters.add(new ThemeCluster(
                    label,
                    members.stream().map(EmbeddedNote::id).toList(),
                    members.stream().map(EmbeddedNote::title).limit(5).toList(),
                    round2(cohesion),
                    unlinked,
                    unlinked > 0));
        }

        clusters.sort(Comparator.comparingInt((ThemeCluster t) -> t.memoryIds().size()).reversed()
                .thenComparing(Comparator.comparingDouble(ThemeCluster::cohesion).reversed()));
        return clusters.size() > MAX_THEMES ? clusters.subList(0, MAX_THEMES) : clusters;
    }

    /**
     * Phase M1d: finds distinct tag/entity labels whose note-context embedding centroids
     * are strongly aligned (>= minSimilarity) without auto-merging them.
     */
    public List<AliasSuggestion> suggestAliases(List<EmbeddedNote> notes, double minSimilarity) {
        if (notes == null || notes.size() < 2) return List.of();
        double threshold = Math.max(0.65, Math.min(0.99, minSimilarity));
        List<EmbeddedNote> capped = notes.size() > MAX_CLUSTER_INPUT ? notes.subList(0, MAX_CLUSTER_INPUT) : notes;

        Map<String, List<float[]>> tagVectors = new LinkedHashMap<>();
        Map<String, String> displayByLower = new HashMap<>();
        for (EmbeddedNote n : capped) {
            if (n.tags() == null || n.tags().isEmpty() || n.embedding() == null) continue;
            float[] norm = normalize(n.embedding());
            if (norm == null) continue;
            for (String rawTag : n.tags()) {
                if (rawTag == null) continue;
                for (String piece : rawTag.split(",")) {
                    String clean = piece.trim();
                    if (clean.length() < 2 || clean.length() > 40) continue;
                    String key = clean.toLowerCase(Locale.ROOT);
                    displayByLower.putIfAbsent(key, clean);
                    tagVectors.computeIfAbsent(key, k -> new ArrayList<>()).add(norm);
                }
            }
        }

        Map<String, double[]> centroids = new LinkedHashMap<>();
        for (var e : tagVectors.entrySet()) {
            List<float[]> vecs = e.getValue();
            int dim = vecs.get(0).length;
            double[] sum = new double[dim];
            int count = 0;
            for (float[] v : vecs) {
                if (v.length != dim) continue;
                for (int i = 0; i < dim; i++) sum[i] += v[i];
                count++;
            }
            if (count == 0) continue;
            double[] unit = normalizeDouble(sum);
            if (unit != null) centroids.put(e.getKey(), unit);
        }

        final int maxAliasTags = 150;
        List<String> keys = tagVectors.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, List<float[]>>>comparingInt(e -> e.getValue().size()).reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(maxAliasTags)
                .map(Map.Entry::getKey)
                .filter(centroids::containsKey)
                .toList();
        List<AliasSuggestion> out = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();
        for (int i = 0; i < keys.size(); i++) {
            for (int j = i + 1; j < keys.size(); j++) {
                String k1 = keys.get(i);
                String k2 = keys.get(j);
                double[] v1 = centroids.get(k1);
                double[] v2 = centroids.get(k2);
                if (v1.length != v2.length) continue;
                // Check cheap vector dot product BEFORE regex-heavy EntityCanonicalizer.
                double sim = dot(v1, v2);
                if (sim < threshold) continue;
                String labelA = displayByLower.get(k1);
                String labelB = displayByLower.get(k2);
                if (EntityCanonicalizer.isSameEntity(labelA, labelB)) continue;
                String pairKey = k1.compareTo(k2) <= 0 ? k1 + "|" + k2 : k2 + "|" + k1;
                if (!seenPairs.add(pairKey)) continue;
                out.add(new AliasSuggestion(
                        labelA,
                        labelB,
                        round2(sim),
                        "These topics appear in similar notes — you can organize them together in Topics.",
                        true));
            }
        }

        out.sort(Comparator.comparingDouble(AliasSuggestion::similarity).reversed());
        return out.size() > MAX_ALIAS_SUGGESTIONS ? out.subList(0, MAX_ALIAS_SUGGESTIONS) : out;
    }

    public static String edgeKey(long a, long b) {
        return Math.min(a, b) + ":" + Math.max(a, b);
    }

    private static String deriveClusterLabel(List<EmbeddedNote> members) {
        Map<String, Integer> counts = new HashMap<>();
        for (EmbeddedNote m : members) {
            if (m.tags() != null) {
                for (String t : m.tags()) {
                    if (t == null) continue;
                    for (String p : t.split(",")) {
                        String clean = p.trim().toLowerCase(Locale.ROOT);
                        if (clean.length() >= 3 && !STOP_WORDS.contains(clean)) {
                            counts.merge(clean, 3, Integer::sum);
                        }
                    }
                }
            }
            if (m.title() != null) {
                Matcher matcher = WORD_PATTERN.matcher(m.title().toLowerCase(Locale.ROOT));
                while (matcher.find()) {
                    String w = matcher.group();
                    if (!STOP_WORDS.contains(w)) {
                        counts.merge(w, 1, Integer::sum);
                    }
                }
            }
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(2)
                .map(e -> Character.toUpperCase(e.getKey().charAt(0)) + e.getKey().substring(1))
                .reduce((a, b) -> a + " · " + b)
                .orElse("Connected theme");
    }

    private static double computeCohesion(List<EmbeddedNote> members, double[] centroid) {
        double sum = 0.0;
        int count = 0;
        for (EmbeddedNote m : members) {
            float[] norm = normalize(m.embedding());
            if (norm == null || norm.length != centroid.length) continue;
            sum += dot(norm, centroid);
            count++;
        }
        return count > 0 ? Math.max(0.0, Math.min(1.0, sum / count)) : 0.0;
    }

    private static void updateCentroid(double[] centroid, float[] newNorm, int newCount) {
        double[] avg = new double[centroid.length];
        double prevWeight = (newCount - 1.0) / newCount;
        double curWeight = 1.0 / newCount;
        for (int i = 0; i < centroid.length; i++) {
            avg[i] = centroid[i] * prevWeight + newNorm[i] * curWeight;
        }
        double[] unit = normalizeDouble(avg);
        if (unit != null) {
            System.arraycopy(unit, 0, centroid, 0, centroid.length);
        }
    }

    private static float[] normalize(float[] v) {
        double sq = 0.0;
        for (float x : v) {
            if (!Float.isFinite(x)) return null;
            sq += x * (double) x;
        }
        if (sq == 0.0) return null;
        double inv = 1.0 / Math.sqrt(sq);
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) out[i] = (float) (v[i] * inv);
        return out;
    }

    private static double[] normalizeDouble(double[] v) {
        double sq = 0.0;
        for (double x : v) {
            if (!Double.isFinite(x)) return null;
            sq += x * x;
        }
        if (sq == 0.0) return null;
        double inv = 1.0 / Math.sqrt(sq);
        double[] out = new double[v.length];
        for (int i = 0; i < v.length; i++) out[i] = v[i] * inv;
        return out;
    }

    private static double dot(float[] a, double[] b) {
        double s = 0.0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    private static double dot(double[] a, double[] b) {
        double s = 0.0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
