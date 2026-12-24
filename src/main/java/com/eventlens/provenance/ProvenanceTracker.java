package com.eventlens.provenance;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.provenance.FindingProvenance.Evidence;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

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
 *
 * <p>The server's telemetry can be lost, so when a {@link SystemOfRecord} is available it is asked
 * too, at decision time: a turn it has a score for, or a missing event it has applied, contradicts
 * the claim even when the report of it never arrived.
 *
 * <p>Memory is bounded: it keeps the latest {@code capacity} event reports, scored turns and
 * findings, like the detector's own per-room limits.
 */
public final class ProvenanceTracker {
    public static final int DEFAULT_CAPACITY = 10_000;

    private final SystemOfRecord record;
    private final int capacity;
    private final Map<String, List<Evidence>> waitingForScore = new HashMap<>();
    private final Set<String> scoredByServer;
    private final Map<String, Evidence> lastReportOfEvent;
    private final Deque<FindingProvenance> provenance = new ArrayDeque<>();

    public ProvenanceTracker() {
        this(SystemOfRecord.NONE, DEFAULT_CAPACITY);
    }

    public ProvenanceTracker(SystemOfRecord record) {
        this(record, DEFAULT_CAPACITY);
    }

    public ProvenanceTracker(SystemOfRecord record, int capacity) {
        this.record = record;
        this.capacity = Math.max(1, capacity);
        this.lastReportOfEvent = new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Evidence> eldest) {
                return size() > ProvenanceTracker.this.capacity;
            }
        };
        this.scoredByServer = Collections.newSetFromMap(new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > ProvenanceTracker.this.capacity;
            }
        });
    }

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
        explained.forEach(this::keep);
        return explained;
    }

    /** For findings declared by a sweep after their deadline: attributed to the event they name. */
    public FindingProvenance attribute(EventFinding finding) {
        FindingProvenance p = delayed(finding);
        keep(p);
        return p;
    }

    private void keep(FindingProvenance p) {
        provenance.addLast(p);
        while (provenance.size() > capacity) {
            provenance.removeFirst();
        }
    }

    private FindingProvenance delayed(EventFinding finding) {
        Evidence trigger = lastReportOfEvent.getOrDefault(finding.eventId(),
                new Evidence(finding.eventId(), Reporter.SERVER, null));
        return new FindingProvenance(finding, trigger, List.of(trigger));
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
        if (p.contradicted()) {
            return p;
        }
        return switch (p.finding().classification()) {
            case MISSING_BACKEND_RESPONSE -> settleTurns(p, true);
            case SEQUENCE_GAP -> {
                List<Long> missing = p.finding().missingSequences() == null ? List.of() : p.finding().missingSequences();
                Set<Long> applied = new TreeSet<>();
                missing.stream().filter(record::applied).forEach(applied::add);
                String contradiction = !missing.isEmpty() && applied.size() == missing.size()
                        ? "the server's record shows events " + missing + " applied; only the reports of them were lost"
                        : null;
                yield applied.isEmpty() ? p
                        : new FindingProvenance(p.finding(), p.trigger(), p.claim(), contradiction, p.settledTurns(), applied);
            }
            default -> p;
        };
    }

    /**
     * Marks the turns the finding calls unresolved that the server has scored: from its telemetry,
     * and at decision time also from its record. Contradicted only when every one of them is scored.
     */
    private FindingProvenance settleTurns(FindingProvenance p, boolean askRecord) {
        List<String> turns = unresolvedTurnIds(p.finding());
        Set<String> settled = new TreeSet<>();
        boolean fromRecord = false;
        for (String t : turns) {
            if (scoredByServer.contains(t)) {
                settled.add(t);
            } else if (askRecord && record.scored(t)) {
                settled.add(t);
                fromRecord = true;
            }
        }
        if (settled.isEmpty()) {
            return p;
        }
        String contradiction = settled.size() < turns.size() ? null
                : fromRecord ? "the server's record has a score for turn " + String.join(", ", settled) + "; only the report of it was lost"
                : "the server has scored turn " + String.join(", ", settled);
        return new FindingProvenance(p.finding(), p.trigger(), p.claim(), contradiction, settled, p.settledSequences());
    }

    private FindingProvenance explain(EventFinding finding, GameEventRequest event, Evidence trigger) {
        if (finding.classification() != DropClassification.MISSING_BACKEND_RESPONSE) {
            return new FindingProvenance(finding, trigger, List.of(trigger));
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
        return settleTurns(new FindingProvenance(finding, trigger, List.copyOf(claim)), false);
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
