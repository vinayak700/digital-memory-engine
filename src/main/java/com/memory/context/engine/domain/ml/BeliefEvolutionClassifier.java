package com.memory.context.engine.domain.ml;

/**
 * Cloud-agnostic contract for Phase M1b NLI / temporal belief-evolution classification.
 * Implementations must be strictly fail-open and never leak note content in logs.
 */
public interface BeliefEvolutionClassifier {

    record BeliefClassification(
            BeliefRelation relation,
            double confidence,
            String reason,
            String classifierVersion
    ) {}

    /**
     * Classifies how a newer/source memory relates to an older/target memory.
     * When edgeHint is "SUPERSEDES" or "CONTRADICTS", implementations may use it as a soft prior.
     */
    BeliefClassification classify(String sourceText, String targetText, String edgeHint);
}
