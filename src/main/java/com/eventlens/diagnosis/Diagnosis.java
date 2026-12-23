package com.eventlens.diagnosis;

import com.eventlens.recovery.RecoveryActionType;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * An explained root-cause judgement for one incident.
 *
 * @param rootCause          the most likely cause, or null when no cause could be named
 * @param confidence         0..1, how sure the diagnoser says it is
 * @param explanation        plain-language account for an on-call engineer
 * @param evidence           ids (F1, F2, ...) of the findings the diagnosis relies on; only ids that
 *                           exist in the incident are kept
 * @param recommendedActions repairs from the approved list
 * @param escalations        every reason a person should decide instead of acting automatically;
 *                           empty means the diagnosis may be acted on. Shown with the explanation
 *                           so it carries its own caveats.
 * @param source             who produced it, and whether the guardrails had to step in
 * @param inventedEvidence   cited ids that did not exist in the incident (removed from evidence)
 * @param rejectedActions    recommended actions outside the approved list (removed)
 */
public record Diagnosis(
        RootCause rootCause,
        double confidence,
        String explanation,
        List<String> evidence,
        List<RecoveryActionType> recommendedActions,
        List<Escalation> escalations,
        Source source,
        int inventedEvidence,
        int rejectedActions
) {
    public Diagnosis {
        escalations = List.copyOf(escalations);
    }

    /** True when a person should decide; false when the diagnosis passed every check. */
    @JsonProperty("escalate")
    public boolean escalate() {
        return !escalations.isEmpty();
    }

    public boolean escalatedBy(Check check) {
        return escalations.stream().anyMatch(e -> e.check() == check);
    }

    public Diagnosis withEscalations(List<Escalation> more) {
        List<Escalation> all = new java.util.ArrayList<>(escalations);
        all.addAll(more);
        return new Diagnosis(rootCause, confidence, explanation, evidence, recommendedActions, all, source,
                inventedEvidence, rejectedActions);
    }

    /** One reason for escalating, with the specifics in plain words. */
    public record Escalation(Check check, String detail) {
    }

    /** The checks that can send a diagnosis to a person. */
    public enum Check {
        /** No catalog cause fits the findings. */
        NO_MATCHING_CAUSE,
        /** Stated confidence is below the escalation threshold. */
        LOW_CONFIDENCE,
        /** The model itself said the findings fit more than one cause. */
        MODEL_FLAGGED_AMBIGUITY,
        /** None of the incident's findings is a main symptom of the cause the model named. */
        NOT_GROUNDED,
        /** The rule-based diagnoser, run independently, names a different cause. */
        RULES_DISAGREE,
        /** The model's reply was unusable or the model was unreachable; the rules answered instead. */
        UNUSABLE_MODEL_REPLY,
        /** Every main symptom of the named cause is contradicted by the server's own record. */
        CONTRADICTED_BY_SERVER,
        /** A cause that affects everyone rests only on one player's app, with nothing else confirming it. */
        UNCORROBORATED
    }

    public enum Source {
        /** The deterministic rule-based diagnoser. */
        RULES,
        /** A language model, with its answer passing validation. */
        LLM,
        /** A language model whose answer was unusable; the rule-based diagnosis was used instead and escalated. */
        LLM_FALLBACK_TO_RULES
    }
}
