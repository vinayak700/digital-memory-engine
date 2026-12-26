package com.memory.context.engine.domain.cognition;

import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Global Workspace Theory (GWT) Cognitive Recall Router (<1ms, zero LLM overhead).
 * Routes every question to the right biological memory circuit instead of running
 * flat vector similarity on filler phrases like "what is in my memories?".
 */
@Component
public class CognitiveRecallRouter {

    public enum RecallIntent {
        /** Broad life/work overview: pulls top ACT-R activation hubs + high-surprise notes + recent arcs. */
        PANORAMA,
        /** Root-cause / chain tracing: boosts CAUSED_BY, MITIGATES, RESOLVES, DEPENDS_ON edges in PPR. */
        CAUSAL_TRACE,
        /** Tension / blind spot audit: boosts CONTRADICTS & SUPERSEDES edges + low-outcome notes. */
        CONTRADICTION,
        /** Choice stress-test: pairs past analogous outcomes + Brain Model principles. */
        DECISION_SIM,
        /** Longitudinal drift: compares earliest memories + superseded beliefs against recent ones. */
        TEMPORAL_EVOLUTION,
        /** Verbatim lookup: exact numbers, quotes, specs, code, or full requested lists. */
        EXACT_RECALL
    }

    private static final Pattern EXACT_PATTERN = Pattern.compile(
            "\\b(exact|exact\\s+number|numbers?|metrics?|benchmarks?|quote|verbatim|config|parameter|code|ttl|port|size|version|list\\s+all|full\\s+list|every\\s+detail|step[s\\s]+by|raw)\\b");

    private static final Pattern TEMPORAL_PATTERN = Pattern.compile(
            "\\b(how\\s+(?:has|have)\\s+(?:my|i)\\s+.{0,24}(?:changed?|evolved?|shifted?)|changed?\\s+my\\s+mind|used\\s+to\\s+(?:think|believe)|over\\s+time|earliest\\s+.{0,20}(?:latest|recent|now)|then\\s+vs\\.?\\s+now|before\\s+and\\s+after|progress\\s+since|evolution\\s+of\\s+my)\\b");

    private static final Pattern CONTRADICTION_PATTERN = Pattern.compile(
            "\\b(contradict\\w*|conflict\\w*|blind\\s*spot\\w*|mistake\\w*|same\\s+mistake|two\\s+different\\s+areas?|recurring|echo\\w*|overlook\\w*|repeat\\w*|trap\\w*|wrong|inconsisten\\w*|bias\\w*|failing|keep\\s+failing)\\b");

    private static final Pattern CAUSAL_PATTERN = Pattern.compile(
            "\\b(why\\s+did|why\\s+do|why\\s+is|what\\s+caused|root\\s+cause|trace|chain|how\\s+did\\s+.+\\s+lead|triggered|cascade|downstream|upstream|because\\s+of)\\b");

    private static final Pattern DECISION_PATTERN = Pattern.compile(
            "\\b(should\\s+i|would\\s+it|is\\s+it\\s+worth|what\\s+should\\s+i|next\\s+move|decide|decision|option\\w*|trade[- ]?off|risk\\w*|recommend|advice|go\\s+with)\\b");

    private static final Pattern PANORAMA_PATTERN = Pattern.compile(
            "\\b(what(?:'s|\\s+is|\\s+are)\\s+in\\s+my\\s+memor\\w*|what(?:'s|\\s+has)\\s+been\\s+on\\s+my\\s+mind|summari[sz]e\\s+my|catch\\s+me\\s+up|big\\s+picture|overview|recent\\s+theme\\w*|what\\s+have\\s+i\\s+been|connect\\s+the\\s+dots|pattern\\w*\\s+i(?:'m|\\s+am)\\s+missing|hidden\\s+pattern)\\b");

    public RecallIntent route(String rawQuestion) {
        if (rawQuestion == null || rawQuestion.isBlank()) {
            return RecallIntent.PANORAMA;
        }
        RecallIntent explicit = matchExplicitRegex(rawQuestion.toLowerCase(Locale.ROOT).trim());
        if (explicit != null) {
            return explicit;
        }
        return routeFallback(rawQuestion.toLowerCase(Locale.ROOT).trim());
    }

    /**
     * Hybrid Semantic Cognitive Router:
     * 1. Fast explicit regex path (<0.05ms, $0) catches unambiguous queries immediately.
     * 2. Ambiguous human phrasing (e.g. "Am I fooling myself about Q3?", "Old me would hate this")
     *    reuses the L1+L2 cached query embedding against 6 lazy-embedded cognitive circuit prototypes
     *    so routing understands MEANING, not just keywords.
     */
    public RecallIntent routeSemantic(
            String rawQuestion,
            com.memory.context.engine.domain.search.service.EmbeddingService embeddingService) {
        if (rawQuestion == null || rawQuestion.isBlank()) {
            return RecallIntent.PANORAMA;
        }
        String q = rawQuestion.toLowerCase(Locale.ROOT).trim();
        RecallIntent explicit = matchExplicitRegex(q);
        if (explicit != null) {
            return explicit;
        }
        if (embeddingService != null) {
            try {
                var queryVecOpt = embeddingService.embedQuery(rawQuestion);
                if (queryVecOpt.isPresent()) {
                    var protoMap = getOrInitPrototypes(embeddingService);
                    RecallIntent semantic = pickSemanticCircuit(queryVecOpt.get(), protoMap, 0.56);
                    if (semantic != null) {
                        return semantic;
                    }
                }
            } catch (Exception ignored) {
                // Graceful fallback to deterministic router when offline or rate-limited
            }
        }
        return routeFallback(q);
    }

    private RecallIntent matchExplicitRegex(String q) {
        if (EXACT_PATTERN.matcher(q).find()) {
            return RecallIntent.EXACT_RECALL;
        }
        if (TEMPORAL_PATTERN.matcher(q).find()) {
            return RecallIntent.TEMPORAL_EVOLUTION;
        }
        if (CONTRADICTION_PATTERN.matcher(q).find()) {
            return RecallIntent.CONTRADICTION;
        }
        if (CAUSAL_PATTERN.matcher(q).find()) {
            return RecallIntent.CAUSAL_TRACE;
        }
        if (DECISION_PATTERN.matcher(q).find()) {
            return RecallIntent.DECISION_SIM;
        }
        if (PANORAMA_PATTERN.matcher(q).find()
                || (q.split("\\s+").length <= 3 && (q.equals("hi") || q.equals("hello") || q.equals("hey") || q.equals("recap") || q.equals("summary")))) {
            return RecallIntent.PANORAMA;
        }
        return null;
    }

    private static final java.util.Map<RecallIntent, String> CIRCUIT_PROTOTYPES = java.util.Map.of(
            RecallIntent.PANORAMA, "What are the main themes on my mind lately? Big picture recap of my recent notes and focus areas.",
            RecallIntent.CAUSAL_TRACE, "Why did this happen? What triggered this chain of events and caused the downstream failure or outcome?",
            RecallIntent.CONTRADICTION, "Am I fooling myself, contradicting my own beliefs, overlooking a blind spot, or repeating the same mistake?",
            RecallIntent.DECISION_SIM, "Should I take this path or choose the other option? Give me a gut-check on the risks and trade-offs.",
            RecallIntent.TEMPORAL_EVOLUTION, "How would my old self react compared to who I am now? How has my perspective shifted from earlier chapters?",
            RecallIntent.EXACT_RECALL, "What were the exact numbers, settings, code snippet, quote, or concrete details recorded in that note?");

    private volatile java.util.Map<RecallIntent, float[]> cachedPrototypes;

    private java.util.Map<RecallIntent, float[]> getOrInitPrototypes(
            com.memory.context.engine.domain.search.service.EmbeddingService embeddingService) {
        java.util.Map<RecallIntent, float[]> local = cachedPrototypes;
        if (local != null) return local;
        synchronized (this) {
            if (cachedPrototypes != null) return cachedPrototypes;
            java.util.EnumMap<RecallIntent, float[]> built = new java.util.EnumMap<>(RecallIntent.class);
            for (var entry : CIRCUIT_PROTOTYPES.entrySet()) {
                embeddingService.embedQuery(entry.getValue()).ifPresent(v -> built.put(entry.getKey(), v));
            }
            if (built.size() == CIRCUIT_PROTOTYPES.size()) {
                cachedPrototypes = built;
            }
            return built;
        }
    }

    /**
     * Pure deterministic cosine-similarity selector (unit-testable with zero network calls).
     */
    public static RecallIntent pickSemanticCircuit(
            float[] queryVec,
            java.util.Map<RecallIntent, float[]> prototypes,
            double minSimilarity) {
        if (queryVec == null || prototypes == null || prototypes.isEmpty()) return null;
        RecallIntent bestIntent = null;
        double bestSim = minSimilarity;
        for (var entry : prototypes.entrySet()) {
            double sim = cosineSimilarity(queryVec, entry.getValue());
            if (sim >= bestSim) {
                bestSim = sim;
                bestIntent = entry.getKey();
            }
        }
        return bestIntent;
    }

    private static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return -1.0;
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom == 0.0 ? -1.0 : dot / denom;
    }

    private RecallIntent routeFallback(String q) {
        if (q.contains("?") && (q.startsWith("how ") || q.startsWith("what "))) {
            return RecallIntent.EXACT_RECALL;
        }
        return RecallIntent.DECISION_SIM;
    }

    /**
     * Circuit-specific synthesis instruction injected into the Gemini "neocortex" prompt.
     */
    public String directiveFor(RecallIntent intent) {
        return switch (intent) {
            case PANORAMA ->
                    "Respond in 2–3 short, plain conversational sentences (~35–65 words). " +
                    "Name the ONE dominant theme on their mind right now (gist first), optionally mention one secondary thread, " +
                    "and end with a light natural offer to dig deeper (e.g., \"Want the connections, or the exact numbers?\"). " +
                    "NO bullet lists, NO bold section headers, NO essay dump.";
            case CAUSAL_TRACE ->
                    "State the short cause -> effect -> fix thread in 2–4 plain sentences (~45–80 words). " +
                    "Lead with the real upstream trigger, not symptoms. Skip extra background unless asked.";
            case CONTRADICTION ->
                    "Answer candidly in 2–4 plain sentences (~40–75 words). " +
                    "Zero flattery or praise. If structural graph echoes or repeating causal patterns are listed, explicitly name the SHARED underlying mistake or assumption linking those two areas instead of treating them as separate events.";
            case TEMPORAL_EVOLUTION ->
                    "Contrast their earliest thinking directly against their latest notes in 2–4 plain sentences (~45–80 words). " +
                    "Be concrete: name what they believed or focused on earlier, what experience shifted it, and what they do differently now. If no real shift exists yet, say so plainly.";
            case DECISION_SIM ->
                    "Give a direct, honest gut-check in 2–4 plain sentences (~40–75 words) grounded in how similar calls turned out. " +
                    "Be candid about what isn't proven yet in their notes. Never lecture or write a multi-section memo.";
            case EXACT_RECALL ->
                    "The user explicitly asked for specifics — give crisp, exact facts, numbers, config, quotes, or code directly from their memories with zero filler. " +
                    "Start immediately with the answer itself (never write any mode label or prefix).";
        };
    }
}
