package com.eventlens.provenance;

import com.eventlens.model.EventFinding;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a finding's evidence rests on.
 *
 * @param finding       the detector's finding
 * @param trigger       the event the finding was raised on
 * @param claim         the events whose content the finding asserts. Usually just the trigger; for
 *                      "a new turn started while an answer was unresolved", the answers that left
 *                      turns unresolved, since the turn event only noticed them
 * @param contradiction if the server's own record contradicts the whole claim, why (otherwise null),
 *                      e.g. "the server has scored turn T"
 * @param settledTurns  turns the finding says are waiting for a score that the server has scored.
 *                      All of them means the claim is contradicted; some of them means only those
 *                      turns must not be re-scored
 * @param settledSequences missing events the finding names that the server has applied
 */
public record FindingProvenance(EventFinding finding, Evidence trigger, List<Evidence> claim, String contradiction,
                                Set<String> settledTurns, Set<Long> settledSequences) {

    public FindingProvenance {
        settledTurns = settledTurns == null ? Set.of() : Set.copyOf(settledTurns);
        settledSequences = settledSequences == null ? Set.of() : Set.copyOf(settledSequences);
    }

    /** No part of the claim settled. */
    public FindingProvenance(EventFinding finding, Evidence trigger, List<Evidence> claim) {
        this(finding, trigger, claim, null, Set.of(), Set.of());
    }

    /** One event behind a finding, and who reported it. */
    /**
     * @param participantId for a player's app, the player who sent it: from their token when the door
     *                      is on, the event's own participant id when it is off. Null when the app
     *                      wasn't identified; all such reports count as one reporter.
     */
    public record Evidence(String eventId, Reporter reporter, String participantId) {
    }

    public boolean contradicted() {
        return contradiction != null;
    }

    /** Every claimed event came from a player's app. */
    public boolean appOnly() {
        return !claim.isEmpty() && claim.stream().allMatch(e -> e.reporter() == Reporter.APP);
    }

    /** Distinct players whose apps made the claim. */
    public Set<String> appReporters() {
        return claim.stream().filter(e -> e.reporter() == Reporter.APP)
                .map(e -> e.participantId() == null ? "an unidentified app" : e.participantId())
                .collect(Collectors.toCollection(java.util.TreeSet::new));
    }
}
