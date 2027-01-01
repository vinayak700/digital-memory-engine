package com.memory.context.engine.domain.ml;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-latency, offline deterministic Phase M1b belief-evolution classifier.
 * Distinguishes:
 * - TEMPORAL_UPDATE: explicit migration/replacement/retirement/version progression
 * - CONTRADICTION: direct polarity reversal or opposing directives on shared subject tokens
 * - ENTAILMENT: high subject overlap with consistent polarity
 * - NEUTRAL: unrelated or insufficient evidence
 */
@Component
public class DeterministicBeliefClassifier implements BeliefEvolutionClassifier {

    public static final String VERSION = "m1b-deterministic-v1";

    private static final Pattern TEMPORAL_SHIFT_PATTERN = Pattern.compile(
            "\\b(switched\\s+(?:from|to)|migrat(?:ed|ing)\\s+(?:from|to)|moved\\s+(?:from|to)|"
                    + "replaced\\s+.{1,40}\\s+with|upgraded\\s+(?:from|to)|downgraded\\s+(?:from|to)|"
                    + "no\\s+longer\\s+(?:use|using|need|want|run|support|recommend)|"
                    + "stopped\\s+(?:using|doing|running|taking)|deprecated|superseded|"
                    + "used\\s+to\\s+(?:use|think|believe|run)|previously\\s+(?:used|chose|set)|"
                    + "instead\\s+of|dropped\\s+.{1,30}\\s+for|transitioned\\s+to|now\\s+using|v\\d+\\s*(?:->|to)\\s*v\\d+)\\b");

    private static final Pattern NEGATION_PATTERN = Pattern.compile(
            "\\b(not|never|no|none|don't|dont|doesn't|doesnt|didn't|didnt|won't|wont|can't|cant|cannot|"
                    + "shouldn't|shouldnt|mustn't|avoid|disable[sd]?|off|false|removed?|dropped?|banned?|"
                    + "reject(?:ed)?|skip(?:ped)?|block(?:ed)?|stop(?:ped)?|disable)\\b");

    private static final Pattern TOKEN_PATTERN = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}._-]*");
    private static final Pattern VERSIONED_TECH_PATTERN = Pattern.compile(
            "\\b(postgres(?:ql)?|java|node(?:\\.js)?|python|react|redis|spring\\s*boot|gpt|claude|gemini|next(?:\\.js)?|k8s|kubernetes|v)\\s*[- ]?(\\d+(?:\\.\\d+)?)\\b");

    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "are", "was", "were", "have", "has", "had",
            "into", "your", "our", "their", "them", "they", "been", "being", "can", "could", "should", "would",
            "will", "just", "than", "then", "also", "does", "did", "done", "but", "all", "any", "some", "more",
            "most", "note", "notes", "memory", "about", "use", "using", "used", "very", "really", "keep",
            "always", "never", "not", "now", "still", "when", "where", "what", "which", "who", "how", "why"
    );

    private record CompiledAntonym(String wordA, String wordB, Pattern patA, Pattern patB) {}

    private static CompiledAntonym antonym(String a, String b) {
        return new CompiledAntonym(
                a, b,
                Pattern.compile("\\b" + Pattern.quote(a) + "\\b"),
                Pattern.compile("\\b" + Pattern.quote(b) + "\\b"));
    }

    private static final List<CompiledAntonym> ANTONYM_PAIRS = List.of(
            antonym("enable", "disable"),
            antonym("enabled", "disabled"),
            antonym("allow", "block"),
            antonym("allowed", "blocked"),
            antonym("keep", "drop"),
            antonym("keep", "remove"),
            antonym("adopt", "avoid"),
            antonym("increase", "decrease"),
            antonym("raise", "lower"),
            antonym("sync", "async"),
            antonym("synchronous", "asynchronous"),
            antonym("monolith", "microservices"),
            antonym("public", "private"),
            antonym("true", "false"),
            antonym("on", "off"),
            antonym("approve", "reject"),
            antonym("recommended", "deprecated"),
            antonym("faster", "slower"),
            antonym("cache", "uncached"),
            antonym("local", "remote")
    );

    @Override
    public BeliefClassification classify(String sourceText, String targetText, String edgeHint) {
        String src = normalize(sourceText);
        String tgt = normalize(targetText);
        String hint = edgeHint == null ? "" : edgeHint.trim().toUpperCase(Locale.ROOT);

        if (src.isBlank() || tgt.isBlank()) {
            if ("SUPERSEDES".equals(hint)) {
                return new BeliefClassification(BeliefRelation.TEMPORAL_UPDATE, 0.70,
                        "Marked as replacing an earlier belief or decision.", VERSION);
            }
            if ("CONTRADICTS".equals(hint)) {
                return new BeliefClassification(BeliefRelation.CONTRADICTION, 0.65,
                        "Linked as pulling in an opposite direction.", VERSION);
            }
            return new BeliefClassification(BeliefRelation.NEUTRAL, 0.50,
                    "Not enough detail to compare these notes.", VERSION);
        }

        Set<String> srcTokens = contentTokens(src);
        Set<String> tgtTokens = contentTokens(tgt);
        double overlap = jaccard(srcTokens, tgtTokens);
        int shared = intersectionCount(srcTokens, tgtTokens);

        boolean srcTemporal = TEMPORAL_SHIFT_PATTERN.matcher(src).find();
        boolean tgtTemporal = TEMPORAL_SHIFT_PATTERN.matcher(tgt).find();
        boolean versionEvolution = hasVersionEvolution(src, tgt);

        // 1. Temporal belief evolution takes priority over contradiction when explicit shift/version progression appears.
        if (versionEvolution && (shared >= 1 || srcTemporal || tgtTemporal || "SUPERSEDES".equals(hint))) {
            return new BeliefClassification(
                    BeliefRelation.TEMPORAL_UPDATE,
                    0.90,
                    "Version or tooling evolved over time rather than conflicting directly.",
                    VERSION);
        }
        if ((srcTemporal || "SUPERSEDES".equals(hint)) && (shared >= 1 || overlap >= 0.12 || "SUPERSEDES".equals(hint))) {
            double conf = (srcTemporal && shared >= 1) ? 0.88 : ("SUPERSEDES".equals(hint) ? 0.82 : 0.76);
            return new BeliefClassification(
                    BeliefRelation.TEMPORAL_UPDATE,
                    conf,
                    "Looks like an updated decision or preference replacing an older approach.",
                    VERSION);
        }

        // 2. Check direct antonym flips on shared subject context (require >=1 shared non-antonym topic token).
        for (CompiledAntonym pair : ANTONYM_PAIRS) {
            boolean forward = pair.patA().matcher(src).find() && pair.patB().matcher(tgt).find();
            boolean reverse = pair.patB().matcher(src).find() && pair.patA().matcher(tgt).find();
            if (forward || reverse) {
                int topicShared = sharedExcluding(srcTokens, tgtTokens, pair.wordA(), pair.wordB());
                if (topicShared >= 1 || "CONTRADICTS".equals(hint)) {
                    return new BeliefClassification(
                            BeliefRelation.CONTRADICTION,
                            topicShared >= 2 ? 0.88 : 0.79,
                            "These notes state opposite stances on the same topic (" + pair.wordA() + " vs " + pair.wordB() + ").",
                            VERSION);
                }
            }
        }

        // 3. Check negation polarity flip on overlapping topic terms.
        boolean srcNeg = NEGATION_PATTERN.matcher(src).find();
        boolean tgtNeg = NEGATION_PATTERN.matcher(tgt).find();
        if (srcNeg != tgtNeg && (shared >= 2 || overlap >= 0.25)) {
            double conf = Math.min(0.89, 0.68 + overlap * 0.35);
            return new BeliefClassification(
                    BeliefRelation.CONTRADICTION,
                    round2(conf),
                    "One note affirms an approach while the other negates or avoids it.",
                    VERSION);
        }

        // 4. Respect explicit CONTRADICTS edge when deterministic signals are inconclusive.
        if ("CONTRADICTS".equals(hint)) {
            return new BeliefClassification(
                    BeliefRelation.CONTRADICTION,
                    0.70,
                    "Flagged as conflicting beliefs pulling in opposite directions.",
                    VERSION);
        }

        // 5. Consistent polarity + strong overlap => ENTAILMENT.
        if (srcNeg == tgtNeg && (overlap >= 0.45 || shared >= 4)) {
            double conf = Math.min(0.90, 0.65 + overlap * 0.35);
            return new BeliefClassification(
                    BeliefRelation.ENTAILMENT,
                    round2(conf),
                    "Both notes point in the same direction.",
                    VERSION);
        }

        return new BeliefClassification(
                BeliefRelation.NEUTRAL,
                0.60,
                "No direct conflict or belief shift detected.",
                VERSION);
    }

    private static boolean hasVersionEvolution(String src, String tgt) {
        List<String[]> srcVers = extractTechVersions(src);
        List<String[]> tgtVers = extractTechVersions(tgt);
        for (String[] sv : srcVers) {
            for (String[] tv : tgtVers) {
                if (canonicalTech(sv[0]).equals(canonicalTech(tv[0])) && !sv[1].equals(tv[1])) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String[]> extractTechVersions(String text) {
        List<String[]> out = new ArrayList<>();
        Matcher m = VERSIONED_TECH_PATTERN.matcher(text);
        while (m.find()) {
            out.add(new String[]{m.group(1), m.group(2)});
        }
        return out;
    }

    private static String canonicalTech(String raw) {
        String s = raw.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        return switch (s) {
            case "postgresql" -> "postgres";
            case "node.js" -> "node";
            case "next.js" -> "next";
            case "k8s" -> "kubernetes";
            default -> s;
        };
    }

    private static Set<String> contentTokens(String text) {
        Set<String> out = new HashSet<>();
        Matcher m = TOKEN_PATTERN.matcher(text);
        while (m.find()) {
            String tok = m.group();
            if (tok.length() < 2 || STOP_WORDS.contains(tok)) continue;
            out.add(tok);
        }
        return out;
    }

    private static int intersectionCount(Set<String> a, Set<String> b) {
        int c = 0;
        for (String s : a) {
            if (b.contains(s)) c++;
        }
        return c;
    }

    private static int sharedExcluding(Set<String> a, Set<String> b, String x, String y) {
        int c = 0;
        for (String s : a) {
            if (!s.equals(x) && !s.equals(y) && b.contains(s)) c++;
        }
        return c;
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        int inter = intersectionCount(a, b);
        return inter / (double) (a.size() + b.size() - inter);
    }

    private static String normalize(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
