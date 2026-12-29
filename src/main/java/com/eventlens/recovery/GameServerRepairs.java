package com.eventlens.recovery;

import com.eventlens.provenance.RepairDecision;
import com.eventlens.provenance.RepairDecision.Outcome;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * The operations the game server must offer for EventLens's repair decisions to be safe to run.
 *
 * <p>The evidence gate decides on what it observed at one moment. Between that check and the run,
 * another worker may score the turn, so "the record said unscored" must be checked again where the
 * effect happens, in the same transaction as the effect. Each operation here does exactly that, and
 * also refuses a request key it has already applied, so the same decision run twice (a retry, two
 * executors) has one effect.
 *
 * <p>For PostgreSQL, {@link #rescoreIfUnscored} is one transaction: insert the score with a unique
 * constraint on the turn, and record the key with a unique constraint on it; a conflict on either
 * means nothing changes. EventLens only plans and authorises; this runs on the game server.
 *
 * <p>{@link #rescoreIfAnsweredAndUnscored} is stricter. "Unscored" is also true of a turn that never
 * existed, or that ran out unanswered, so {@link #rescoreIfUnscored} gives those a score if asked. The
 * stricter operation asks the game server's own tables for the answer first, in the same transaction.
 */
public interface GameServerRepairs {

    enum Result {
        /** The effect happened now. */
        APPLIED,
        /** The turn already had a score when the operation ran: nothing changed. */
        ALREADY_APPLIED,
        /** This request key was already applied: nothing changed. */
        DUPLICATE_REQUEST,
        /** The server holds no answer for the turn, or never started it: nothing changed, and the key is still unused. */
        NO_ANSWER
    }

    /**
     * Re-scores {@code turnId} only if it has no score, recording {@code idempotencyKey} in the same
     * transaction. Atomic: no other scoring of the turn can happen between the check and the effect.
     */
    Result rescoreIfUnscored(String turnId, String idempotencyKey);

    /**
     * Re-scores {@code turnId} only if the turn exists, the game server holds an answer for it, it has
     * no score and {@code idempotencyKey} is unused, then records the score and the key together.
     * Atomic: the answer can't be withdrawn, nor the turn scored, between the check and the effect.
     */
    Result rescoreIfAnsweredAndUnscored(String turnId, String idempotencyKey);

    /**
     * Runs a re-scoring decision through {@link #rescoreIfUnscored}, one turn at a time, each with its
     * own key derived from the decision's. Refuses a DENY decision, and an ESCALATE one unless a person
     * has approved it.
     *
     * @return what happened to each turn
     */
    static Map<String, Result> run(RepairDecision decision, GameServerRepairs server, boolean approvedByPerson) {
        return run(decision, server::rescoreIfUnscored, approvedByPerson);
    }

    /** The same, through {@code rescore}: either of a game server's two operations. */
    static Map<String, Result> run(RepairDecision decision, BiFunction<String, String, Result> rescore, boolean approvedByPerson) {
        if (decision.outcome() == Outcome.DENY) {
            throw new IllegalStateException("a denied repair must not run: " + decision.reasons());
        }
        if (decision.outcome() == Outcome.ESCALATE && !approvedByPerson) {
            throw new IllegalStateException("an escalated repair needs a person's approval first: " + decision.reasons());
        }
        if (decision.action().type() != RecoveryActionType.REQUEST_REEVALUATION) {
            throw new IllegalArgumentException("only re-scorings run this way, not " + decision.action().type());
        }
        Map<String, Result> results = new LinkedHashMap<>();
        for (String turn : decision.action().turnIds()) {
            results.put(turn, rescore.apply(turn, decision.idempotencyKey() + ":" + turn));
        }
        return results;
    }
}
