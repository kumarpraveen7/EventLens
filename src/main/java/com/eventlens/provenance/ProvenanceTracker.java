package com.eventlens.provenance;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.provenance.FindingProvenance.Evidence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows each finding back to the events it rests on, and who reported them, for one game room.
 * It watches the same events as the detector, in the same order, with the channel each arrived on.
 *
 * <p>Two things it tracks beyond the triggering event:
 * <ul>
 *   <li><b>What left a turn waiting for a score.</b> "A new turn started while an answer was
 *       unresolved" is raised on a genuine server turn event, but its claim is the answer that left
 *       the earlier turn unresolved. A forged answer can launder itself through the server this way,
 *       so the evidence is the answer, not the turn event.</li>
 *   <li><b>Which turns the server itself has scored.</b> A claim that a turn is still waiting for
 *       its result contradicts the server's own record if the server has published that score. This is
 *       checked again whenever provenance is read, so a claim made just before the score was published
 *       is contradicted by the time anyone acts on it.</li>
 * </ul>
 */
public final class ProvenanceTracker {
    private final Map<String, List<Evidence>> waitingForScore = new HashMap<>();
    private final Set<String> scoredByServer = new HashSet<>();
    private final Map<String, Evidence> lastReportOfEvent = new HashMap<>();
    private final List<FindingProvenance> provenance = new ArrayList<>();

    /**
     * Records one event and explains the findings the detector raised on it. Call once per ingested
     * event, in ingest order, after the detector has seen it.
     */
    public List<FindingProvenance> observe(GameEventRequest event, Reporter channel, List<EventFinding> raised) {
        Evidence trigger = new Evidence(event.eventId(), channel, event.participantId());
        List<FindingProvenance> explained = new ArrayList<>();
        for (EventFinding finding : raised) {
            // A gap or checkpoint whose deadline passed is declared when the next event arrives, but
            // it rests on the earlier event it names, not on the event that happened to come next.
            explained.add(finding.eventId().equals(event.eventId()) ? explain(finding, event, trigger) : delayed(finding));
        }
        update(event, channel, trigger);
        provenance.addAll(explained);
        return explained;
    }

    /** For findings declared by a sweep after their deadline: attributed to the event they name. */
    public FindingProvenance attribute(EventFinding finding) {
        FindingProvenance p = delayed(finding);
        provenance.add(p);
        return p;
    }

    private FindingProvenance delayed(EventFinding finding) {
        Evidence trigger = lastReportOfEvent.getOrDefault(finding.eventId(),
                new Evidence(finding.eventId(), Reporter.SERVER, null));
        return new FindingProvenance(finding, trigger, List.of(trigger), null);
    }

    /** Provenance as it stood when each finding was raised, without checking the server's record again. */
    public List<FindingProvenance> asRaised() {
        return List.copyOf(provenance);
    }

    /** Every finding's provenance, with contradictions checked against the server's record as it is now. */
    public List<FindingProvenance> all() {
        return provenance.stream().map(this::recheck).toList();
    }

    private FindingProvenance recheck(FindingProvenance p) {
        if (p.contradicted() || p.finding().classification() != DropClassification.MISSING_BACKEND_RESPONSE) {
            return p;
        }
        String contradiction = contradiction(unresolvedTurnIds(p.finding()));
        return contradiction == null ? p : new FindingProvenance(p.finding(), p.trigger(), p.claim(), contradiction);
    }

    private String contradiction(List<String> turns) {
        return turns.stream().filter(scoredByServer::contains).findFirst()
                .map(t -> "the server has scored turn " + t).orElse(null);
    }

    private FindingProvenance explain(EventFinding finding, GameEventRequest event, Evidence trigger) {
        if (finding.classification() != DropClassification.MISSING_BACKEND_RESPONSE) {
            return new FindingProvenance(finding, trigger, List.of(trigger), null);
        }
        List<String> turns = unresolvedTurnIds(finding);
        boolean noticedByTurnEvent = event.type() == GameEventType.TURN_STARTED || event.type() == GameEventType.TURN_ASSIGNED;
        List<Evidence> claim = new ArrayList<>();
        if (noticedByTurnEvent) {
            turns.forEach(t -> claim.addAll(waitingForScore.getOrDefault(t, List.of())));
        }
        if (claim.isEmpty()) {
            claim.add(trigger);
        }
        return new FindingProvenance(finding, trigger, List.copyOf(claim), contradiction(turns));
    }

    /** Mirrors the detector's own bookkeeping of answers awaiting a score. */
    private void update(GameEventRequest event, Reporter channel, Evidence evidence) {
        lastReportOfEvent.put(event.eventId(), evidence);
        String turn = event.turnId();
        switch (event.type()) {
            case ANSWER_SUBMITTED, TRANSCRIPT_CHUNK -> {
                if (turn != null) {
                    waitingForScore.computeIfAbsent(turn, t -> new ArrayList<>()).add(evidence);
                }
            }
            case ANSWER_VALIDATED, SCORE_UPDATED -> {
                if (turn != null) {
                    waitingForScore.remove(turn);
                    if (channel == Reporter.SERVER) {
                        scoredByServer.add(turn);
                    }
                }
            }
            case GAME_ENDED, SESSION_ENDED -> waitingForScore.clear();
            default -> {
            }
        }
    }

    private static List<String> unresolvedTurnIds(EventFinding finding) {
        Object value = finding.details() == null ? null : finding.details().get("unresolvedTurnIds");
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }
}
