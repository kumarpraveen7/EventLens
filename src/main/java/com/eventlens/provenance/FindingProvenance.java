package com.eventlens.provenance;

import com.eventlens.model.EventFinding;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
 * @param incomplete    some of the evidence behind the finding was forgotten (a memory limit), so
 *                      who reported it can't be shown. Such a finding is treated as unverified: it
 *                      counts as a player's claim, corroborates nothing, and can't approve a repair
 *                      that reaches anyone else
 * @param settledBy     for each settled turn ("turn T") or event ("event #n"), what shows it already
 *                      happened: the server's report of it, or the record's answer
 * @param turnAnswers   for turns the finding calls unresolved and nothing shows settled, what the
 *                      system of record answered when asked (empty if it wasn't asked)
 * @param sequenceAnswers the same for the missing events it names
 */
public record FindingProvenance(EventFinding finding, Evidence trigger, List<Evidence> claim, String contradiction,
                                Set<String> settledTurns, Set<Long> settledSequences, boolean incomplete,
                                Map<String, String> settledBy, Map<String, RecordAnswer> turnAnswers,
                                Map<Long, RecordAnswer> sequenceAnswers) {

    public FindingProvenance {
        settledTurns = settledTurns == null ? Set.of() : Set.copyOf(settledTurns);
        settledSequences = settledSequences == null ? Set.of() : Set.copyOf(settledSequences);
        settledBy = settledBy == null ? Map.of() : java.util.Collections.unmodifiableMap(new TreeMap<>(settledBy));
        turnAnswers = turnAnswers == null ? Map.of() : java.util.Collections.unmodifiableMap(new TreeMap<>(turnAnswers));
        sequenceAnswers = sequenceAnswers == null ? Map.of() : java.util.Collections.unmodifiableMap(new TreeMap<>(sequenceAnswers));
    }

    public FindingProvenance(EventFinding finding, Evidence trigger, List<Evidence> claim, String contradiction,
                             Set<String> settledTurns, Set<Long> settledSequences, boolean incomplete) {
        this(finding, trigger, claim, contradiction, settledTurns, settledSequences, incomplete, Map.of(), Map.of(), Map.of());
    }

    /** No part of the claim settled. */
    public FindingProvenance(EventFinding finding, Evidence trigger, List<Evidence> claim) {
        this(finding, trigger, claim, null, Set.of(), Set.of(), false);
    }

    /** Evidence that was forgotten: who reported it can't be shown. */
    public static FindingProvenance unverified(EventFinding finding, Evidence trigger) {
        return new FindingProvenance(finding, trigger, List.of(), null, Set.of(), Set.of(), true);
    }

    /** One event behind a finding, and who reported it. */
    /**
     * @param participantId for a player's app, the player who sent it: from their token when the door
     *                      is on, the event's own participant id when it is off. Null when the app
     *                      wasn't identified; all such reports count as one reporter.
     * @param turnId        the turn the event names, if any. A re-scoring of a turn is corroborated only
     *                      by evidence that names that turn
     */
    public record Evidence(String eventId, Reporter reporter, String participantId, String turnId) {
        /** Evidence that names no turn. */
        public Evidence(String eventId, Reporter reporter, String participantId) {
            this(eventId, reporter, participantId, null);
        }
    }

    /** The event ids the finding's claim rests on (the trigger's, if the claim was forgotten). */
    public List<String> supportingEventIds() {
        List<String> ids = claim.stream().map(Evidence::eventId).distinct().toList();
        return ids.isEmpty() && trigger != null ? List.of(trigger.eventId()) : ids;
    }

    public boolean contradicted() {
        return contradiction != null;
    }

    /** Every claimed event came from a player's app, or the evidence was forgotten and can't show otherwise. */
    public boolean appOnly() {
        return incomplete || !claim.isEmpty() && claim.stream().allMatch(e -> e.reporter() == Reporter.APP);
    }

    /** Distinct players whose apps made the claim. None for forgotten evidence: it corroborates nothing. */
    public Set<String> appReporters() {
        if (incomplete) {
            return Set.of();
        }
        return claim.stream().filter(e -> e.reporter() == Reporter.APP)
                .map(e -> e.participantId() == null ? "an unidentified app" : e.participantId())
                .collect(Collectors.toCollection(java.util.TreeSet::new));
    }
}
