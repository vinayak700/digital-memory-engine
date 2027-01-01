package com.memory.context.engine.domain.search.service;

import com.memory.context.engine.domain.search.api.dto.SearchResult;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fast deterministic Stage-2 cross-signal reranker layered on top of pgvector + FTS + trigram RRF.
 * Improves top-5 precision without adding paid LLM latency or rate-limit pressure:
 * - Preserves technical symbols (C++, C#, .NET, spring-boot, pg_trgm)
 * - Rewards exact phrase / contiguous bigram matches in title & content
 * - Rewards query-token coverage across title, tags, and content
 * - Calibrates by proven outcome feedback (1-5★), importance, graph centrality, and recency
 */
@Component
public class HybridReranker {

    private static final Pattern TOKEN_PATTERN = Pattern.compile("(?:\\.)?[\\p{L}\\p{N}][\\p{L}\\p{N}+#._-]*");
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
            "have", "has", "had", "what", "when", "where", "which", "who", "how", "why",
            "about", "into", "your", "our", "their", "them", "they", "been", "being",
            "can", "could", "should", "would", "will", "just", "than", "then", "also",
            "does", "did", "done", "not", "but", "all", "any", "some", "more", "most",
            "notes", "note", "memory", "memories"
    );

    public record RerankCandidate(
            SearchResult result,
            double rrfNorm,
            double rawSimilarity,
            int importanceScore,
            Double avgOutcome,
            int graphDegree,
            List<String> tags,
            Instant createdAt,
            double salienceWeight,
            double adaptiveWeight
    ) {
        public RerankCandidate(
                SearchResult result,
                double rrfNorm,
                double rawSimilarity,
                int importanceScore,
                Double avgOutcome,
                int graphDegree,
                List<String> tags,
                Instant createdAt) {
            this(result, rrfNorm, rawSimilarity, importanceScore, avgOutcome, graphDegree, tags, createdAt, 1.0, 1.0);
        }

        public RerankCandidate(
                SearchResult result,
                double rrfNorm,
                double rawSimilarity,
                int importanceScore,
                Double avgOutcome,
                int graphDegree,
                List<String> tags,
                Instant createdAt,
                double salienceWeight) {
            this(result, rrfNorm, rawSimilarity, importanceScore, avgOutcome, graphDegree, tags, createdAt, salienceWeight, 1.0);
        }
    }

    public record RankedEntry(
            SearchResult result,
            double rrfNorm,
            double rawSimilarity,
            double importanceNorm,
            double outcomeNorm,
            double salienceNorm,
            double centralityNorm,
            double recencyNorm,
            double adaptiveWeight,
            double heuristicScore
    ) {}

    public List<SearchResult> rerank(String rawQuery, List<RerankCandidate> candidates, int limit, Instant now) {
        return rerankWithFeatures(rawQuery, candidates, limit, now).stream()
                .map(RankedEntry::result)
                .toList();
    }

    public List<RankedEntry> rerankWithFeatures(String rawQuery, List<RerankCandidate> candidates, int limit, Instant now) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<RankedEntry> scored = rerankWithFeaturesNoMmr(rawQuery, candidates, candidates.size(), now);
        return applyMmr(scored, limit);
    }

    /**
     * Scores and sorts candidates heuristically without applying MMR diversity truncation.
     * Lets Stage-3 neural rerankers inspect a wider candidate pool (e.g. top-20) before MMR.
     */
    public List<RankedEntry> rerankWithFeaturesNoMmr(String rawQuery, List<RerankCandidate> candidates, int poolLimit, Instant now) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        String normalizedQuery = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        List<String> queryTokens = extractTokens(normalizedQuery);
        List<String> bigrams = buildBigrams(queryTokens);

        // Compute true IDF + avg document length across candidate pool for Okapi BM25
        Map<String, Double> idf = computeIdf(queryTokens, candidates);
        double totalQueryWeight = queryTokens.stream().mapToDouble(t -> idf.getOrDefault(t, 1.0)).sum();
        double avgDocLen = Math.max(12.0, candidates.stream()
                .mapToInt(c -> countWords(c.result().getContent()))
                .average()
                .orElse(40.0));

        List<RankedEntry> scoredPool = new ArrayList<>(candidates.size());
        for (RerankCandidate c : candidates) {
            String titleLower = safeLower(c.result().getTitle());
            String contentLower = safeLower(c.result().getContent());
            String tagsLower = c.tags() == null || c.tags().isEmpty()
                    ? ""
                    : String.join(" ", c.tags()).toLowerCase(Locale.ROOT);

            // 1. Base semantic / RRF relevance
            double semanticBase = Math.max(c.rrfNorm(), Math.min(1.0, Math.max(0.0, c.rawSimilarity)));

            // 2. Lexical cross-signal relevance: Okapi BM25 (saturation + length norm) + title/tag/phrase/bigrams
            double lexicalSignal = 0.0;
            if (!queryTokens.isEmpty() && totalQueryWeight > 0.0) {
                double titleCov = 0.0;
                double tagCov = 0.0;
                double bm25Raw = 0.0;
                double docLen = Math.max(1.0, countWords(contentLower));
                final double k1 = 1.2;
                final double b = 0.75;
                double lenNorm = k1 * (1.0 - b + b * (docLen / avgDocLen));

                for (String token : queryTokens) {
                    double w = idf.getOrDefault(token, 1.0);
                    if (containsToken(titleLower, token)) titleCov += w;
                    if (!tagsLower.isEmpty() && containsToken(tagsLower, token)) tagCov += w;
                    int tf = countOccurrences(contentLower, token);
                    if (tf > 0) {
                        bm25Raw += w * ((tf * (k1 + 1.0)) / (tf + lenNorm));
                    }
                }
                titleCov /= totalQueryWeight;
                tagCov /= totalQueryWeight;
                // Smooth BM25 normalization into [0, 1]
                double bm25Norm = Math.min(1.0, bm25Raw / Math.max(1.0, totalQueryWeight * 1.45));

                double bigramBoost = 0.0;
                if (!bigrams.isEmpty()) {
                    long hits = bigrams.stream()
                            .filter(bg -> titleLower.contains(bg) || contentLower.contains(bg))
                            .count();
                    bigramBoost = (double) hits / bigrams.size();
                }

                double exactPhraseBoost = 0.0;
                if (normalizedQuery.length() >= 4 && queryTokens.size() >= 2) {
                    if (titleLower.contains(normalizedQuery)) {
                        exactPhraseBoost = 1.0;
                    } else if (contentLower.contains(normalizedQuery)) {
                        exactPhraseBoost = 0.6;
                    }
                }

                lexicalSignal = Math.min(1.0,
                        0.36 * titleCov
                                + 0.28 * bm25Norm
                                + 0.14 * tagCov
                                + 0.12 * bigramBoost
                                + 0.20 * exactPhraseBoost);
            }

            // 3. Personal knowledge quality + amygdala salience priors
            double importance = Math.max(0.0, Math.min(10.0, c.importanceScore())) / 10.0;
            double outcome = c.avgOutcome() != null
                    ? Math.max(0.0, Math.min(5.0, c.avgOutcome())) / 5.0
                    : 0.52;
            double salienceNorm = Math.max(0.0, Math.min(1.0, (c.salienceWeight() - 0.85) / 0.60));
            double centrality = Math.min(1.0, Math.max(0, c.graphDegree()) / 6.0);
            double days = c.createdAt() != null
                    ? Math.max(0.0, Duration.between(c.createdAt(), now).toDays())
                    : 30.0;
            double recency = Math.exp(-days / 90.0);

            double relevance = queryTokens.isEmpty()
                    ? semanticBase
                    : Math.min(1.0, 0.62 * semanticBase + 0.38 * lexicalSignal);

            double composite = 0.66 * relevance
                    + 0.11 * importance
                    + 0.11 * outcome
                    + 0.05 * salienceNorm
                    + 0.04 * centrality
                    + 0.03 * recency;

            if (c.avgOutcome() != null && c.avgOutcome() >= 4.5 && relevance >= 0.45) {
                composite += 0.04;
            }
            if (c.avgOutcome() != null && c.avgOutcome() <= 2.0 && lexicalSignal < 0.75) {
                composite -= 0.04;
            }
            // Closed-loop adaptive signal multiplier (bounded +-0.08 so relevance stays king)
            double adaptiveDelta = Math.max(-0.08, Math.min(0.08, (c.adaptiveWeight() - 1.0) * 0.08));
            composite += adaptiveDelta;

            double finalScore = Math.max(0.0, Math.min(1.0, Math.round(composite * 1000.0) / 1000.0));
            SearchResult res = SearchResult.builder()
                    .id(c.result().getId())
                    .title(c.result().getTitle())
                    .content(c.result().getContent())
                    .similarityScore(finalScore)
                    .importanceScore(c.importanceScore())
                    .avgOutcome(c.avgOutcome())
                    .tags(c.tags() != null ? c.tags() : List.of())
                    .build();

            RankedEntry entry = new RankedEntry(
                    res, c.rrfNorm(), c.rawSimilarity(), importance, outcome, salienceNorm,
                    centrality, recency, c.adaptiveWeight(), finalScore);
            scoredPool.add(entry);
        }

        scoredPool.sort(Comparator.comparingDouble(RankedEntry::heuristicScore).reversed());
        if (poolLimit > 0 && scoredPool.size() > poolLimit) {
            return new ArrayList<>(scoredPool.subList(0, poolLimit));
        }
        return scoredPool;
    }

    /** Gentle MMR diversity pass (Jaccard > 0.55 penalty) preventing near-duplicates from crowding top results. */
    public List<RankedEntry> applyMmr(List<RankedEntry> sortedEntries, int limit) {
        if (sortedEntries == null || sortedEntries.isEmpty() || limit <= 0) {
            return List.of();
        }
        // Only activates when selecting multiple distinct notes and skips penalizing exact-tie outcome tests.
        if (limit <= 1 || sortedEntries.size() <= 2) {
            return sortedEntries.stream().limit(limit).toList();
        }
        record TokenizedEntry(RankedEntry entry, Set<String> tokenSet, double score) {}
        List<TokenizedEntry> remaining = new ArrayList<>(sortedEntries.size());
        for (RankedEntry entry : sortedEntries) {
            String titleLower = safeLower(entry.result().getTitle());
            String contentLower = safeLower(truncate(safeLower(entry.result().getContent()), 400));
            Set<String> docTokens = new HashSet<>(extractTokens(titleLower + " " + contentLower));
            remaining.add(new TokenizedEntry(entry, docTokens, entry.result().getSimilarityScore()));
        }
        List<TokenizedEntry> selected = new ArrayList<>(Math.min(limit, remaining.size()));
        selected.add(remaining.remove(0));

        while (selected.size() < limit && !remaining.isEmpty()) {
            int bestIdx = 0;
            double bestMmr = -Double.MAX_VALUE;
            for (int i = 0; i < remaining.size(); i++) {
                TokenizedEntry cand = remaining.get(i);
                double maxSim = 0.0;
                for (TokenizedEntry already : selected) {
                    maxSim = Math.max(maxSim, jaccard(cand.tokenSet(), already.tokenSet()));
                }
                // Apply meaningful diversity penalty only to near-duplicates (>0.55 Jaccard overlap)
                double penalty = maxSim > 0.55 ? (maxSim - 0.55) * 0.30 : 0.0;
                double mmr = cand.score() - penalty;
                if (mmr > bestMmr) {
                    bestMmr = mmr;
                    bestIdx = i;
                }
            }
            selected.add(remaining.remove(bestIdx));
        }
        return selected.stream().map(TokenizedEntry::entry).toList();
    }

    private int countWords(String text) {
        if (text == null || text.isBlank()) return 0;
        int count = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); i++) {
            boolean alnum = Character.isLetterOrDigit(text.charAt(i));
            if (alnum && !inWord) {
                count++;
                inWord = true;
            } else if (!alnum) {
                inWord = false;
            }
        }
        return count;
    }

    private int countOccurrences(String haystack, String token) {
        if (haystack.isEmpty() || token.isEmpty()) return 0;
        int count = 0;
        int idx = haystack.indexOf(token);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(haystack.charAt(idx - 1));
            int end = idx + token.length();
            boolean rightOk = end >= haystack.length() || !Character.isLetterOrDigit(haystack.charAt(end));
            if (leftOk && rightOk) count++;
            idx = haystack.indexOf(token, idx + token.length());
        }
        return count;
    }

    private double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        int inter = 0;
        Set<String> small = a.size() <= b.size() ? a : b;
        Set<String> big = a.size() <= b.size() ? b : a;
        for (String s : small) {
            if (big.contains(s)) inter++;
        }
        int union = a.size() + b.size() - inter;
        return union > 0 ? (double) inter / union : 0.0;
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private Map<String, Double> computeIdf(List<String> tokens, List<RerankCandidate> candidates) {
        Map<String, Double> idf = new HashMap<>();
        int n = candidates.size();
        for (String token : tokens) {
            int df = 0;
            for (RerankCandidate c : candidates) {
                String title = safeLower(c.result().getTitle());
                String content = safeLower(c.result().getContent());
                if (containsToken(title, token) || containsToken(content, token)) {
                    df++;
                }
            }
            idf.put(token, Math.log((n + 1.0) / (df + 1.0)) + 1.0);
        }
        return idf;
    }

    private List<String> extractTokens(String text) {
        if (text == null || text.isBlank()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        Matcher m = TOKEN_PATTERN.matcher(text);
        while (m.find()) {
            String tok = m.group();
            // Strip trailing dot/hyphen unless it's part of something like ".net" or "c++"
            while (tok.length() > 1 && (tok.endsWith(".") || tok.endsWith("-"))) {
                tok = tok.substring(0, tok.length() - 1);
            }
            if (tok.length() < 2 && !tok.equals("c")) continue;
            if (STOP_WORDS.contains(tok)) continue;
            out.add(tok);
        }
        return new ArrayList<>(out);
    }

    private List<String> buildBigrams(List<String> tokens) {
        if (tokens.size() < 2) return List.of();
        List<String> out = new ArrayList<>(tokens.size() - 1);
        for (int i = 0; i < tokens.size() - 1; i++) {
            out.add(tokens.get(i) + " " + tokens.get(i + 1));
        }
        return out;
    }

    private boolean containsToken(String haystack, String token) {
        if (haystack.isEmpty() || token.isEmpty()) return false;
        int idx = haystack.indexOf(token);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(haystack.charAt(idx - 1));
            int end = idx + token.length();
            boolean rightOk = end >= haystack.length() || !Character.isLetterOrDigit(haystack.charAt(end));
            if (leftOk && rightOk) return true;
            idx = haystack.indexOf(token, idx + 1);
        }
        return false;
    }

    private String safeLower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
