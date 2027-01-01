package com.memory.context.engine.domain.ml;

/**
 * Phase M1b semantic relation between two notes or beliefs.
 * Distinguishes true contradictions from healthy temporal belief evolutions.
 */
public enum BeliefRelation {
    ENTAILMENT,
    NEUTRAL,
    CONTRADICTION,
    TEMPORAL_UPDATE
}
