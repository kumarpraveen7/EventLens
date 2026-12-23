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
 * @param contradiction if the server's own record contradicts the claim, why (otherwise null), e.g.
 *                      "turn T was already scored by the server"
 */
public record FindingProvenance(EventFinding finding, Evidence trigger, List<Evidence> claim, String contradiction) {

    /** One event behind a finding, and who reported it. */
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
                .map(e -> e.participantId() == null ? "unknown app" : e.participantId())
                .collect(Collectors.toCollection(java.util.TreeSet::new));
    }
}
