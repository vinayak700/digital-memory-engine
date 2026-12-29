package com.memory.context.engine.domain.cognition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic, fast entity canonicalizer (zero LLM cost).
 * Collapses noisy variations of the same person, project, or technology:
 * - "PostgreSQL 17" / "postgres-17" / "Postgres 17" -> "postgres17"
 * - "Project Aurora" / "aurora" -> "aurora"
 * - "Dr. Priya Sharma" / "priya sharma" -> "priya sharma"
 * Guards against false merges on short tokens ("go" vs "do", "ai" vs "ui").
 */
public final class EntityCanonicalizer {

    private static final Pattern PREFIX_NOISE = Pattern.compile(
            "^(?:project|proj|app|service|svc|team|mr|mrs|ms|dr|prof|@|#)\\.?\\s+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private static final Map<String, String> TECH_SYNONYMS = Map.ofEntries(
            Map.entry("postgresql", "postgres"),
            Map.entry("pg", "postgres"),
            Map.entry("psql", "postgres"),
            Map.entry("k8s", "kubernetes"),
            Map.entry("js", "javascript"),
            Map.entry("ts", "typescript"),
            Map.entry("nextjs", "next"),
            Map.entry("reactjs", "react"),
            Map.entry("nodejs", "node"),
            Map.entry("golang", "go"),
            Map.entry("cloudflare r2", "r2"),
            Map.entry("cf r2", "r2"),
            Map.entry("spring boot", "springboot"),
            Map.entry("aws s3", "s3"));

    private static final Set<String> STOP_ENTITIES = Set.of(
            "the", "and", "for", "with", "from", "that", "this", "note", "notes", "memory", "memories", "task", "todo");

    private EntityCanonicalizer() {}

    public static String canonicalKey(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";

        // Strip leading @/# or honorific/project prefixes
        s = s.replaceFirst("^[@#]+", "").trim();
        s = PREFIX_NOISE.matcher(s).replaceFirst("").trim();

        // Replace punctuation/hyphens/underscores with single spaces
        s = NON_ALNUM.matcher(s).replaceAll(" ").trim();
        if (s.isEmpty() || STOP_ENTITIES.contains(s)) return "";

        // Check whole-phrase synonym map
        if (TECH_SYNONYMS.containsKey(s)) {
            return TECH_SYNONYMS.get(s);
        }

        // Token-level synonym normalization (e.g. "postgresql 17" -> "postgres 17")
        String[] parts = s.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String p = TECH_SYNONYMS.getOrDefault(parts[i], parts[i]);
            if (i > 0) sb.append(' ');
            sb.append(p);
        }
        String normalized = sb.toString().trim();

        // Strip version separator noise like "postgres 17" vs "postgres17" -> keep compact key for tech+version
        if (parts.length == 2 && parts[1].matches("^v?\\d+(?:\\.\\d+)?$")) {
            return TECH_SYNONYMS.getOrDefault(parts[0], parts[0]) + parts[1].replaceFirst("^v", "");
        }
        return normalized;
    }

    /**
     * Returns true if two entity strings likely refer to the exact same entity.
     * Uses canonical keys first, then bounded Levenshtein strictly for length >= 5.
     */
    public static boolean isSameEntity(String a, String b) {
        String ka = canonicalKey(a);
        String kb = canonicalKey(b);
        if (ka.isEmpty() || kb.isEmpty()) return false;
        if (ka.equals(kb)) return true;

        // Compact comparison (ignores single spaces, e.g., "redis ttl" vs "redisttl")
        String ca = ka.replace(" ", "");
        String cb = kb.replace(" ", "");
        if (ca.equals(cb)) return true;

        // First-name match against full name (e.g., "Priya" vs "Priya Sharma")
        // only when single token is >= 4 chars so short tokens never collide.
        if (!ka.contains(" ") && ka.length() >= 4 && kb.startsWith(ka + " ")) return true;
        if (!kb.contains(" ") && kb.length() >= 4 && ka.startsWith(kb + " ")) return true;

        // Conservative fuzzy typo match only for longer strings (>= 6 chars)
        int minLen = Math.min(ca.length(), cb.length());
        int maxLen = Math.max(ca.length(), cb.length());
        if (minLen < 6 || maxLen - minLen > 2) return false;
        int dist = levenshtein(ca, cb);
        int allowed = minLen >= 10 ? 2 : 1;
        return dist <= allowed;
    }

    /**
     * Deduplicates a list of raw entities into canonical clusters, preserving the richest display name.
     */
    public static List<String> deduplicate(Collection<String> rawEntities) {
        if (rawEntities == null || rawEntities.isEmpty()) return List.of();
        Map<String, String> clusters = new LinkedHashMap<>();
        for (String raw : rawEntities) {
            if (raw == null || raw.isBlank()) continue;
            String trimmed = raw.trim();
            String key = canonicalKey(trimmed);
            if (key.isEmpty()) continue;

            String matchedKey = null;
            for (String existingKey : clusters.keySet()) {
                if (isSameEntity(existingKey, key)) {
                    matchedKey = existingKey;
                    break;
                }
            }
            if (matchedKey == null) {
                clusters.put(key, trimmed);
            } else {
                // Keep longer / better-cased display form
                String current = clusters.get(matchedKey);
                if (trimmed.length() > current.length()) {
                    clusters.put(matchedKey, trimmed);
                }
            }
        }
        return new ArrayList<>(clusters.values());
    }

    static int levenshtein(String a, String b) {
        int m = a.length();
        int n = b.length();
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            for (int j = 1; j <= n; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[n];
    }
}
