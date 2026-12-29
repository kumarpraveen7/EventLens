package com.eventlens.provenance;

import com.eventlens.recovery.RecoveryAction;

import java.time.Instant;
import java.util.List;

/**
 * The evidence gate's decision on one proposed repair, with everything an operator needs to see why.
 *
 * <p><b>What ALLOW means.</b> ALLOW authorises the repair on the evidence as observed at
 * {@code evaluatedAt}. It is not a guarantee that running it later can't repeat an effect: between
 * the check and the run, another worker may score the turn. So a repair with
 * {@code preconditions} must be run through an operation that checks them atomically where the
 * effect happens, at the game server, with the decision's {@code idempotencyKey}
 * ({@link com.eventlens.recovery.GameServerRepairs}). EventLens plans and authorises repairs; it
 * doesn't execute them.
 *
 * @param outcome               ALLOW (approved to run automatically), DENY (must not run) or ESCALATE
 *                              (a person decides)
 * @param action                the repair this decision covers, as it would run: trimmed of anything
 *                              already done, and marked automatic only when the outcome is ALLOW
 * @param scope                 who the repair reaches
 * @param reasons               why, as codes with a line of detail each; never empty
 * @param supportingEvidence    the event ids the repair's finding rests on
 * @param contradictingEvidence what shows the effect already happened: server reports, record answers
 * @param recordEvidence        the system of record's answers the decision relied on or couldn't rely on
 * @param evidenceComplete      every piece of evidence behind the finding is still known
 * @param requiresHumanApproval true exactly when the outcome is ESCALATE
 * @param policyVersion         the policy that decided, e.g. {@code evidence-gate/2 (fresh-record)}
 * @param evaluatedAt           when it decided
 * @param preconditions         what must still hold when the repair runs, checked atomically by the
 *                              operation that runs it (e.g. "turn T is still unscored"). Empty for
 *                              repairs that are safe to repeat, and for DENY
 * @param idempotencyKey        a stable key for this repair: the same repair proposed again gets the
 *                              same key, so the system running it can refuse to run it twice
 */
public record RepairDecision(Outcome outcome, RecoveryAction action, Scope scope, List<Reason> reasons,
                             List<String> supportingEvidence, List<String> contradictingEvidence, List<String> recordEvidence,
                             boolean evidenceComplete, boolean requiresHumanApproval, String policyVersion, Instant evaluatedAt,
                             List<Precondition> preconditions, String idempotencyKey) {

    public RepairDecision {
        reasons = List.copyOf(reasons);
        supportingEvidence = List.copyOf(supportingEvidence);
        contradictingEvidence = List.copyOf(contradictingEvidence);
        recordEvidence = List.copyOf(recordEvidence);
        preconditions = preconditions == null ? List.of() : List.copyOf(preconditions);
    }

    /**
     * Something that must still be true when the repair runs.
     *
     * @param target   what it is about, e.g. "turn turn-7"
     * @param mustBe   the state it must still be in, e.g. NOT_APPLIED
     * @param observed what the gate saw when it decided (the record's answer, or "not asked")
     */
    public record Precondition(String target, ApplyStatus mustBe, String observed) {
    }

    public enum Outcome {
        /** Sufficient authenticated, complete, corroborated and consistent evidence: approved to run automatically. */
        ALLOW,
        /** The evidence shows the effect already happened, or the repair is otherwise ruled out: it must not run. */
        DENY,
        /** The evidence is missing, incomplete, uncorroborated or can't be confirmed: a person decides. */
        ESCALATE
    }

    /** Who a repair reaches. */
    public enum Scope {
        /** Nothing runs. */
        NONE,
        /** One player's own app. A lie about one's own phone stops there. */
        CLIENT,
        /** Other players or scores in the room. */
        ROOM,
        /** Shared AWS infrastructure (queues, routing, capacity). */
        INFRASTRUCTURE
    }

    public enum Code {
        // What an ALLOW rests on
        /** The repair changes nothing (e.g. a late event that did arrive). */
        NO_EFFECT,
        /** The repair reaches only one player's own app. */
        CLIENT_SCOPE,
        /** The game server's own authenticated reports support the finding. */
        CORROBORATED_BY_SERVER,
        /** AWS-side authenticated reports support the finding. */
        CORROBORATED_BY_INFRASTRUCTURE,
        /** Enough different authenticated players made the same claim. Only under the two-player rule, which the live app doesn't use. */
        CORROBORATED_BY_PLAYERS,
        /** The system of record confirms, with a current watermark, that the effect hasn't happened. */
        CONFIRMED_NOT_APPLIED,
        /** Repeating the repair's effect is harmless (sequence-aware apps, idempotent replays). */
        SAFE_TO_REPEAT,
        /** Weaker: nothing in telemetry shows the effect happened. Only under the telemetry-absence policy. */
        ABSENT_FROM_TELEMETRY,

        // Information
        /** Part of the repair was removed because it already happened. */
        PARTLY_APPLIED,

        // What a DENY rests on
        /** The effect already happened: the server reported it, or the record holds it. */
        ALREADY_APPLIED,

        // What an ESCALATE rests on
        /** The repair plan itself requires a person (e.g. adding capacity). */
        PLAN_REQUIRES_APPROVAL,
        /** Nothing is known about where the finding's evidence came from. */
        NO_PROVENANCE,
        /** Some of the finding's evidence was forgotten, so who reported it can't be shown. */
        INCOMPLETE_EVIDENCE,
        /** A repair reaching others rests only on players' claims. */
        UNCORROBORATED,
        /** No system of record is connected, so it can't be confirmed the effect hasn't happened. */
        NO_SYSTEM_OF_RECORD,
        /** The record failed to answer. */
        RECORD_UNAVAILABLE,
        /** The record didn't answer in time. */
        RECORD_TIMED_OUT,
        /** The record's answer of "not applied" doesn't cover enough history, has no watermark, is too old, or is dated in the future. */
        RECORD_STALE,
        /** The record wasn't asked, or gave no usable answer. */
        RECORD_NOT_ASKED
    }

    public record Reason(Code code, String detail) {
    }

    public boolean allowed() {
        return outcome == Outcome.ALLOW;
    }

    public boolean has(Code code) {
        return reasons.stream().anyMatch(r -> r.code() == code);
    }
}
