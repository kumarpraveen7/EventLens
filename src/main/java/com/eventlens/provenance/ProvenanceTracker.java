package com.eventlens.provenance;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.provenance.FindingProvenance.Evidence;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Follows each finding back to the events it rests on, and who reported them, for one game room.
 * It watches the same events as the detector, in the same order, with who sent each.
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
 * the claim even when the report of it never arrived. The record is asked from a {@link Snapshot},
 * so a caller holding a lock can take the snapshot, release the lock, and only then ask. Every
 * answer is kept with the finding ({@link FindingProvenance#turnAnswers()}), so the policy can tell
 * a confirmed absence from one it can't rely on. A record that fails to answer gives
 * {@link ApplyStatus#UNKNOWN}, never "not applied".
 *
 * <p>Memory is bounded: the latest {@code capacity} event reports, scored turns, findings and
 * turns waiting for a score, and at most {@value #MAX_EVIDENCE_PER_TURN} answers per waiting turn.
 */
public final class ProvenanceTracker {
    public static final int DEFAULT_CAPACITY = 10_000;
    public static final int MAX_EVIDENCE_PER_TURN = 100;

    private final SystemOfRecord record;
    private final int capacity;
    private final Map<String, List<Evidence>> waitingForScore;
    /** Turns the server reported scoring, and the event id of that report. */
    private final Map<String, String> scoredByServer;
    private final Map<String, Evidence> lastReportOfEvent;
    /** The chat message with the highest sequence so far: what a chat message is judged "behind" against. */
    private Evidence latestChat;
    private long latestChatSequence;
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
        this.lastReportOfEvent = bounded(this.capacity);
        this.waitingForScore = bounded(this.capacity);
        this.scoredByServer = bounded(this.capacity);
    }

    private static <K, V> Map<K, V> bounded(int limit) {
        return new LinkedHashMap<>(16, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > limit;
            }
        };
    }

    /** As {@link #observe(GameEventRequest, Reporter, String, List)}, taking the event's participant id at face value. */
    public List<FindingProvenance> observe(GameEventRequest event, Reporter channel, List<EventFinding> raised) {
        return observe(event, channel, channel == Reporter.APP ? event.participantId() : null, raised);
    }

    /**
     * Records one event and explains the findings the detector raised on it. Call once per ingested
     * event, in ingest order, after the detector has seen it.
     *
     * @param player for a player's app, the player who sent it (authenticated when the door is on);
     *               null if the app wasn't identified
     */
    public List<FindingProvenance> observe(GameEventRequest event, Reporter channel, String player, List<EventFinding> raised) {
        Evidence trigger = new Evidence(event.eventId(), channel, channel == Reporter.APP ? player : event.participantId(), event.turnId());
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
        Evidence trigger = lastReportOfEvent.get(finding.eventId());
        if (trigger == null) {
            // The report it rests on is past the memory limit: don't guess who sent it.
            return FindingProvenance.unverified(finding, new Evidence(finding.eventId(), Reporter.APP, null));
        }
        return new FindingProvenance(finding, trigger, List.of(trigger));
    }

    /** Provenance as it stood when each finding was raised, without checking the server's record again. */
    public List<FindingProvenance> asRaised() {
        return List.copyOf(provenance);
    }

    /** Every finding's provenance, with contradictions checked against the server's record as it is now. */
    public List<FindingProvenance> all() {
        return snapshot().resolve();
    }

    /** A copy of what's needed to check provenance, safe to resolve after releasing any lock held while taking it. */
    public Snapshot snapshot() {
        return new Snapshot(List.copyOf(provenance), Map.copyOf(scoredByServer), record);
    }

    /** Provenance as copied, and the server's record to check it against. */
    public static final class Snapshot {
        private final List<FindingProvenance> raised;
        private final Map<String, String> scoredByServer;
        private final SystemOfRecord record;

        private Snapshot(List<FindingProvenance> raised, Map<String, String> scoredByServer, SystemOfRecord record) {
            this.raised = raised;
            this.scoredByServer = scoredByServer;
            this.record = record;
        }

        /** Checks every finding against the server's telemetry and, where available, its record. May call the record. */
        public List<FindingProvenance> resolve() {
            return raised.stream().map(p -> recheck(p, scoredByServer, record)).toList();
        }
    }

    private static FindingProvenance recheck(FindingProvenance p, Map<String, String> scoredByServer, SystemOfRecord record) {
        if (p.contradicted()) {
            return p;
        }
        return switch (p.finding().classification()) {
            case MISSING_BACKEND_RESPONSE -> settleTurns(p, scoredByServer, record);
            case SEQUENCE_GAP -> settleSequences(p, record);
            default -> p;
        };
    }

    /** Marks the missing events the record shows applied, and keeps its answer for the rest. */
    private static FindingProvenance settleSequences(FindingProvenance p, SystemOfRecord record) {
        List<Long> missing = p.finding().missingSequences() == null ? List.of() : p.finding().missingSequences();
        if (record == null || missing.isEmpty()) {
            return p;
        }
        Set<Long> applied = new TreeSet<>(p.settledSequences());
        Map<String, String> settledBy = new LinkedHashMap<>(p.settledBy());
        Map<Long, RecordAnswer> answers = new LinkedHashMap<>(p.sequenceAnswers());
        for (long q : missing) {
            if (applied.contains(q)) {
                continue;
            }
            RecordAnswer a = ask(() -> record.applied(q));
            if (a.status() == ApplyStatus.APPLIED) {
                applied.add(q);
                settledBy.put("event #" + q, a.reference());
            } else {
                answers.put(q, a);
            }
        }
        String contradiction = applied.size() == missing.size()
                ? "the server's record shows events " + missing + " applied; only the reports of them were lost"
                : null;
        return new FindingProvenance(p.finding(), p.trigger(), p.claim(), contradiction, p.settledTurns(), applied,
                p.incomplete(), settledBy, p.turnAnswers(), answers);
    }

    /**
     * Marks the turns the finding calls unresolved that the server has scored: from its telemetry,
     * and, when a record is given, from its record. Contradicted only when every one of them is scored.
     */
    private static FindingProvenance settleTurns(FindingProvenance p, Map<String, String> scoredByServer, SystemOfRecord record) {
        List<String> turns = unresolvedTurnIds(p.finding());
        Set<String> settled = new TreeSet<>();
        Map<String, String> settledBy = new LinkedHashMap<>(p.settledBy());
        Map<String, RecordAnswer> answers = new LinkedHashMap<>(p.turnAnswers());
        boolean fromRecord = false;
        for (String t : turns) {
            if (scoredByServer.containsKey(t)) {
                settled.add(t);
                settledBy.put("turn " + t, "server report " + scoredByServer.get(t));
                answers.remove(t);
            } else if (record != null) {
                RecordAnswer a = ask(() -> record.scored(t));
                if (a.status() == ApplyStatus.APPLIED) {
                    settled.add(t);
                    settledBy.put("turn " + t, a.reference());
                    fromRecord = true;
                } else {
                    answers.put(t, a);
                }
            }
        }
        if (settled.isEmpty() && answers.equals(p.turnAnswers())) {
            return p;
        }
        String contradiction = settled.isEmpty() || settled.size() < turns.size() ? null
                : fromRecord ? "the server's record has a score for turn " + String.join(", ", settled) + "; only the report of it was lost"
                : "the server has scored turn " + String.join(", ", settled);
        return new FindingProvenance(p.finding(), p.trigger(), p.claim(), contradiction, settled, p.settledSequences(),
                p.incomplete(), settledBy, answers, p.sequenceAnswers());
    }

    /**
     * Asks the record. One that fails to answer (unreachable, error) gives UNKNOWN: a failure must
     * never read as "not applied".
     */
    private static RecordAnswer ask(java.util.function.Supplier<RecordAnswer> question) {
        try {
            RecordAnswer a = question.get();
            return a != null ? a : RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, null, null, "the record gave no answer");
        } catch (RuntimeException unavailable) {
            return RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, null, null, "the record failed: " + unavailable.getMessage());
        }
    }

    private FindingProvenance explain(EventFinding finding, GameEventRequest event, Evidence trigger) {
        if (finding.classification() == DropClassification.CHAT_ORDER_DRIFT && latestChat != null
                && latestChat.reporter() == Reporter.APP && trigger.reporter() != Reporter.APP) {
            // "Behind the latest chat sequence" compares this message with the one that set the latest
            // sequence. If a player's app set it, the finding rests on that app's claim, not on the
            // genuine message that happened to arrive after it.
            return new FindingProvenance(finding, trigger, List.of(latestChat));
        }
        if (finding.classification() != DropClassification.MISSING_BACKEND_RESPONSE) {
            return new FindingProvenance(finding, trigger, List.of(trigger));
        }
        List<String> turns = unresolvedTurnIds(finding);
        boolean noticedByTurnEvent = event.type() == GameEventType.TURN_STARTED || event.type() == GameEventType.TURN_ASSIGNED;
        FindingProvenance raised;
        if (noticedByTurnEvent) {
            // The claim is the answers that left the turns waiting. If any turn's answers are past the
            // memory limit, the claim can't be shown, and must not fall back to the server's turn event.
            List<Evidence> claim = new ArrayList<>();
            boolean forgotten = false;
            for (String t : turns) {
                List<Evidence> answers = waitingForScore.get(t);
                if (answers == null || answers.isEmpty()) {
                    forgotten = true;
                } else {
                    claim.addAll(answers);
                }
            }
            raised = forgotten || claim.isEmpty()
                    ? new FindingProvenance(finding, trigger, List.copyOf(claim), null, Set.of(), Set.of(), true)
                    : new FindingProvenance(finding, trigger, List.copyOf(claim));
        } else {
            raised = new FindingProvenance(finding, trigger, List.of(trigger));
        }
        // When raised, only the server's telemetry so far; the record is asked at decision time.
        return settleTurns(raised, scoredByServer, null);
    }

    /** Mirrors the detector's own bookkeeping of answers awaiting a score. */
    private void update(GameEventRequest event, Reporter channel, Evidence evidence) {
        lastReportOfEvent.put(event.eventId(), evidence);
        String turn = event.turnId();
        switch (event.type()) {
            case ANSWER_SUBMITTED, TRANSCRIPT_CHUNK -> {
                if (turn != null) {
                    List<Evidence> answers = waitingForScore.computeIfAbsent(turn, t -> new ArrayList<>());
                    // Past the cap, later answers aren't kept. That can't make a claim look more trusted
                    // than it is: a claim is app-only only if every kept answer came from an app, so
                    // dropping answers either leaves server evidence (which is real) or leaves it held.
                    if (answers.size() < MAX_EVIDENCE_PER_TURN) {
                        answers.add(evidence);
                    }
                }
            }
            case ANSWER_VALIDATED, SCORE_UPDATED -> {
                if (turn != null) {
                    waitingForScore.remove(turn);
                    if (channel == Reporter.SERVER) {
                        scoredByServer.put(turn, event.eventId());
                    }
                }
            }
            case GAME_ENDED, SESSION_ENDED -> waitingForScore.clear();
            case CHAT_MESSAGE -> {
                // Mirrors the detector, which keeps the highest chat sequence seen.
                if (latestChat == null || event.sequence() >= latestChatSequence) {
                    latestChat = evidence;
                    latestChatSequence = event.sequence();
                }
            }
            default -> {
            }
        }
    }

    /** How many turns are waiting for a score, for tests of the memory bound. */
    int turnsWaiting() {
        return waitingForScore.size();
    }

    /** How many answers are kept for one waiting turn, for tests of the memory bound. */
    int answersKept(String turn) {
        return waitingForScore.getOrDefault(turn, List.of()).size();
    }

    private static List<String> unresolvedTurnIds(EventFinding finding) {
        Object value = finding.details() == null ? null : finding.details().get("unresolvedTurnIds");
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }
}
