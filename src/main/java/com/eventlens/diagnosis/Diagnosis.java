package com.eventlens.diagnosis;

import com.eventlens.recovery.RecoveryActionType;

import java.util.List;

/**
 * An explained root-cause judgement for one incident.
 *
 * @param rootCause            the most likely cause, or null when no cause could be named
 * @param confidence           0..1, how sure the diagnoser is
 * @param explanation          plain-language account for an on-call engineer
 * @param evidence             ids (F1, F2, ...) of the findings the diagnosis relies on; only ids
 *                             that exist in the incident are kept
 * @param recommendedActions   repairs from the approved list
 * @param escalate             true when a person should decide: ambiguous evidence or low confidence
 * @param source               who produced it, and whether the guardrails had to step in
 * @param inventedEvidence     cited ids that did not exist in the incident (removed from evidence)
 * @param rejectedActions      recommended actions outside the approved list (removed)
 */
public record Diagnosis(
        RootCause rootCause,
        double confidence,
        String explanation,
        List<String> evidence,
        List<RecoveryActionType> recommendedActions,
        boolean escalate,
        Source source,
        int inventedEvidence,
        int rejectedActions
) {
    public enum Source {
        /** The deterministic rule-based diagnoser. */
        RULES,
        /** A language model, with its answer passing validation. */
        LLM,
        /** A language model whose answer was unusable; the rule-based diagnosis was used instead and escalated. */
        LLM_FALLBACK_TO_RULES
    }
}
