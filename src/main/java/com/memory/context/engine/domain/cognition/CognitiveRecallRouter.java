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
        /** Verbatim lookup: exact numbers, quotes, specs, code, or full requested lists. */
        EXACT_RECALL
    }

    private static final Pattern EXACT_PATTERN = Pattern.compile(
            "\\b(exact|exact\\s+number|numbers?|metrics?|benchmarks?|quote|verbatim|config|parameter|code|ttl|port|size|version|list\\s+all|full\\s+list|every\\s+detail|step[s\\s]+by|raw)\\b");

    private static final Pattern CONTRADICTION_PATTERN = Pattern.compile(
            "\\b(contradict\\w*|conflict\\w*|blind\\s*spot\\w*|mistake\\w*|overlook\\w*|repeat\\w*|trap\\w*|wrong|inconsisten\\w*|bias\\w*|failing|keep\\s+failing)\\b");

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
        String q = rawQuestion.toLowerCase(Locale.ROOT).trim();

        // Explicit verbatim/exact requests always win so detail-drilling works reliably
        if (EXACT_PATTERN.matcher(q).find()) {
            return RecallIntent.EXACT_RECALL;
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
        if (PANORAMA_PATTERN.matcher(q).find() || q.split("\\s+").length <= 3 && (q.equals("hi") || q.equals("hello") || q.equals("hey") || q.equals("recap") || q.equals("summary"))) {
            return RecallIntent.PANORAMA;
        }
        return routeFallback(q);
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
                    "Answer candidly in 2–3 plain sentences (~35–65 words). " +
                    "Zero flattery or praise. Point straight at the real gap, untested assumption, or tension between intent and what their notes actually prove.";
            case DECISION_SIM ->
                    "Give a direct, honest gut-check in 2–4 plain sentences (~40–75 words) grounded in how similar calls turned out. " +
                    "Be candid about what isn't proven yet in their notes. Never lecture or write a multi-section memo.";
            case EXACT_RECALL ->
                    "The user explicitly asked for specifics — give crisp, exact facts, numbers, config, quotes, or code from their memories. " +
                    "Be tight, structured, and accurate with zero filler.";
        };
    }
}
