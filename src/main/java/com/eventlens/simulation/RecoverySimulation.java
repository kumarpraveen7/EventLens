package com.eventlens.simulation;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Replays one faulted session into a player's app and measures whether, and how quickly, the app
 * ends up showing what it should. Three policies are compared:
 *
 * <ul>
 *   <li><b>NO_RECOVERY</b>: the app applies events in arrival order; findings are only reported.</li>
 *   <li><b>SNAPSHOT_RESYNC</b>: same app, and every finding makes the backend push its full
 *       authoritative room state, versioned by sequence number so the app drops older events.</li>
 *   <li><b>TARGETED</b>: the app applies gameplay events in sequence order (holding early ones,
 *       dropping duplicates), and each finding triggers the action {@link RecoveryPlanner} picks
 *       for its classification: replay the missing events, re-run a missing evaluation, push a
 *       snapshot, stop media.</li>
 * </ul>
 *
 * <p>The backend's authoritative state is the fault-free session, except when the injected fault
 * is MISSING_BACKEND_RESPONSE: then the backend genuinely never scored that answer, and only a
 * re-evaluation can supply it. Every other fault corrupts only what the app receives or does
 * locally.
 *
 * <p>The intended view is what a perfect app would show: every fault-free gameplay event applied
 * as soon as it would normally arrive, and chat in sequence order. "Inconsistent time" is the
 * total time the app's view differs from it.
 *
 * <p>Only the 12 failure modes that change what a player sees are modelled here. The 8 AWS
 * pipeline modes are telemetry about events in flight; their repairs (outbox retry, re-drive,
 * DLQ replay) need a model of the pipeline itself and are not simulated.
 */
public final class RecoverySimulation {
    /** Backend-to-app delivery time for replays, snapshots and media commands. */
    public static final long SERVER_TO_CLIENT_MS = 100;
    /** Time for the backend to re-run an answer evaluation before broadcasting the result. */
    public static final long REEVALUATION_MS = 500;

    public enum Policy { NO_RECOVERY, SNAPSHOT_RESYNC, TARGETED }

    public record Outcome(boolean consistentAtEnd, long inconsistentMs, int replayedEvents, int snapshots,
                          int reevaluations, int mediaStops) {
        public int recoveryMessages() {
            return replayedEvents + snapshots + reevaluations + mediaStops;
        }
    }

    private final RecoveryPlanner planner = new RecoveryPlanner();

    public Outcome run(CleanSession clean, SimulatedSession faulted, DropClassification injected,
                       List<Instant> arrivals, List<EventFinding> findings, Policy policy) {
        return new Run(clean, faulted, injected, arrivals, findings, policy).execute();
    }

    private record TimedView(Instant time, GameView view) {
    }

    private record Delivery(Instant time, int kind, int order, GameEventRequest event, RecoveryAction action) {
    }

    private final class Run {
        private final SimulatedSession faulted;
        private final List<Instant> arrivals;
        private final List<EventFinding> findings;
        private final Policy policy;
        private final boolean backendNeverScored;
        private final NavigableMap<Long, GameEventRequest> backendLog = new TreeMap<>();
        private final List<GameEventRequest> intendedEvents = new ArrayList<>();
        private final List<GameEventRequest> unscoredResults;
        private final Map<String, Long> chatSequence = new HashMap<>();

        private final PlayerView app = new PlayerView();
        private final List<String> chatReceived = new ArrayList<>();
        private final List<GameEventRequest> reevaluatedResults = new ArrayList<>();
        private final Set<String> reevaluatedTurns = new HashSet<>();
        private final TreeMap<Long, GameEventRequest> heldBack = new TreeMap<>();
        private long lastApplied;
        private long snapshotVersion;
        private int replayed;
        private int snapshots;
        private int reevaluations;
        private int mediaStops;

        Run(CleanSession clean, SimulatedSession faulted, DropClassification injected,
            List<Instant> arrivals, List<EventFinding> findings, Policy policy) {
            this.faulted = faulted;
            this.arrivals = arrivals;
            this.findings = findings;
            this.policy = policy;
            this.backendNeverScored = injected == DropClassification.MISSING_BACKEND_RESPONSE;

            for (GameEventRequest e : backendNeverScored ? faulted.events() : clean.events()) {
                if (e.stage() == EventStage.SERVER_PROCESSED) {
                    backendLog.putIfAbsent(e.sequence(), e);
                }
            }
            for (GameEventRequest e : clean.events()) {
                if (e.stage() == EventStage.SERVER_PROCESSED) {
                    intendedEvents.add(e);
                }
            }
            Set<String> delivered = faulted.events().stream().map(GameEventRequest::eventId).collect(Collectors.toSet());
            this.unscoredResults = backendNeverScored
                    ? clean.events().stream()
                    .filter(e -> e.type() == GameEventType.SCORE_UPDATED && !delivered.contains(e.eventId()))
                    .toList()
                    : List.of();
            for (GameEventRequest e : faulted.events()) {
                if (e.type() == GameEventType.CHAT_MESSAGE) {
                    chatSequence.putIfAbsent(e.eventId(), e.sequence());
                }
            }
        }

        Outcome execute() {
            List<TimedView> appTimeline = simulateApp();
            List<TimedView> intendedTimeline = intendedTimeline();
            long inconsistentMs = inconsistentMillis(appTimeline, intendedTimeline);
            boolean consistentAtEnd = appTimeline.get(appTimeline.size() - 1).view()
                    .equals(intendedTimeline.get(intendedTimeline.size() - 1).view());
            return new Outcome(consistentAtEnd, inconsistentMs, replayed, snapshots, reevaluations, mediaStops);
        }

        // ---- the player's app ----

        private List<TimedView> simulateApp() {
            List<Delivery> deliveries = new ArrayList<>();
            for (int i = 0; i < faulted.events().size(); i++) {
                deliveries.add(new Delivery(arrivals.get(i), 0, i, faulted.events().get(i), null));
            }
            int order = 0;
            for (EventFinding finding : findings) {
                RecoveryAction action = actionFor(finding);
                if (action != null) {
                    deliveries.add(new Delivery(finding.detectedAt().plusMillis(delayOf(action.type())), 1, order++, null, action));
                }
            }
            deliveries.sort(Comparator.comparing(Delivery::time).thenComparingInt(Delivery::kind).thenComparingInt(Delivery::order));

            List<TimedView> timeline = new ArrayList<>();
            timeline.add(new TimedView(deliveries.get(0).time(), app.snapshot()));
            for (Delivery d : deliveries) {
                if (d.event() != null) {
                    receive(d.event());
                } else {
                    perform(d.action(), d.time());
                }
                timeline.add(new TimedView(d.time(), app.snapshot()));
            }
            return timeline;
        }

        private RecoveryAction actionFor(EventFinding finding) {
            return switch (policy) {
                case NO_RECOVERY -> null;
                case SNAPSHOT_RESYNC -> new RecoveryAction(RecoveryActionType.PUSH_STATE_SNAPSHOT, finding.classification(),
                        finding.streamId(), finding.eventId(), List.of(), List.of(), true, "blanket resync");
                case TARGETED -> planner.planFor(finding);
            };
        }

        private long delayOf(RecoveryActionType type) {
            return switch (type) {
                case REQUEST_REEVALUATION -> SERVER_TO_CLIENT_MS + REEVALUATION_MS;
                case REPLAY_EVENTS, PUSH_STATE_SNAPSHOT, STOP_MEDIA -> SERVER_TO_CLIENT_MS;
                default -> 0;
            };
        }

        private void receive(GameEventRequest e) {
            if (e.type() == GameEventType.CHAT_MESSAGE) {
                chatReceived.add(e.eventId());
                if (policy == Policy.TARGETED) {
                    app.chat.clear();
                    app.chat.addAll(inChatOrder(chatReceived));
                } else {
                    app.chat.add(e.eventId());
                }
                return;
            }
            if (e.stage() != EventStage.SERVER_PROCESSED) {
                app.apply(e); // the app's own local action or report; telemetry types change nothing
                return;
            }
            switch (policy) {
                case NO_RECOVERY -> app.apply(e);
                case SNAPSHOT_RESYNC -> {
                    if (e.sequence() > snapshotVersion) {
                        app.apply(e);
                    }
                }
                case TARGETED -> {
                    if (e.sequence() > lastApplied && !heldBack.containsKey(e.sequence())) {
                        heldBack.put(e.sequence(), e);
                        applyInSequence();
                    }
                }
            }
        }

        private void applyInSequence() {
            while (heldBack.containsKey(lastApplied + 1)) {
                app.apply(heldBack.remove(lastApplied + 1));
                lastApplied++;
            }
        }

        private void perform(RecoveryAction action, Instant at) {
            switch (action.type()) {
                case REPLAY_EVENTS -> {
                    for (long seq : action.sequences()) {
                        GameEventRequest e = backendLog.get(seq);
                        if (e == null) {
                            continue;
                        }
                        replayed++;
                        if (seq > lastApplied && !heldBack.containsKey(seq)) {
                            heldBack.put(seq, e);
                        }
                    }
                    applyInSequence();
                }
                case PUSH_STATE_SNAPSHOT -> {
                    snapshots++;
                    long version = backendLog.values().stream()
                            .filter(e -> !FaultInjector.arrivalOf(e).isAfter(at))
                            .mapToLong(GameEventRequest::sequence)
                            .max().orElse(0);
                    version = Math.max(version, Math.max(lastApplied, snapshotVersion));
                    app.replaceWith(backendView(version));
                    snapshotVersion = version;
                    if (policy == Policy.TARGETED) {
                        lastApplied = version;
                        heldBack.headMap(version, true).clear();
                        applyInSequence();
                    }
                }
                case REQUEST_REEVALUATION -> {
                    if (reevaluatedTurns.containsAll(action.turnIds()) && !action.turnIds().isEmpty()) {
                        return; // the backend already re-ran these; a repeat request costs nothing
                    }
                    reevaluatedTurns.addAll(action.turnIds());
                    reevaluations++;
                    for (GameEventRequest result : unscoredResults) {
                        boolean requested = action.turnIds().isEmpty() || action.turnIds().contains(result.turnId());
                        if (requested && !reevaluatedResults.contains(result)) {
                            reevaluatedResults.add(result);
                            app.scores.merge(result.participantId(), PlayerView.points(result), Integer::sum);
                        }
                    }
                }
                case STOP_MEDIA -> {
                    mediaStops++;
                    app.audioPublishing = false;
                }
                case RESEQUENCE_CHAT -> {
                    List<String> ordered = inChatOrder(app.chat);
                    app.chat.clear();
                    app.chat.addAll(ordered);
                }
                default -> {
                    // DISCARD_DUPLICATE and RESEQUENCE are already how the targeted app applies
                    // events; NO_ACTION needs nothing; pipeline actions are not modelled here.
                }
            }
        }

        /** The backend's authoritative state up to a sequence number, as it would send it in a snapshot. */
        private GameView backendView(long version) {
            PlayerView backend = new PlayerView();
            for (GameEventRequest e : backendLog.headMap(version, true).values()) {
                backend.apply(e);
            }
            for (GameEventRequest result : reevaluatedResults) {
                backend.scores.merge(result.participantId(), PlayerView.points(result), Integer::sum);
            }
            backend.chat.addAll(inChatOrder(chatReceived));
            return backend.snapshot();
        }

        // ---- the intended view ----

        private List<TimedView> intendedTimeline() {
            List<Delivery> changes = new ArrayList<>();
            for (int i = 0; i < intendedEvents.size(); i++) {
                GameEventRequest e = intendedEvents.get(i);
                changes.add(new Delivery(FaultInjector.arrivalOf(e), 0, i, e, null));
            }
            for (int i = 0; i < faulted.events().size(); i++) {
                GameEventRequest e = faulted.events().get(i);
                if (e.type() == GameEventType.CHAT_MESSAGE) {
                    changes.add(new Delivery(arrivals.get(i), 0, intendedEvents.size() + i, e, null));
                }
            }
            changes.sort(Comparator.comparing(Delivery::time).thenComparingInt(Delivery::order));

            PlayerView intended = new PlayerView();
            List<String> chat = new ArrayList<>();
            Set<String> seenChat = new HashSet<>();
            List<TimedView> timeline = new ArrayList<>();
            timeline.add(new TimedView(changes.get(0).time(), intended.snapshot()));
            for (Delivery d : changes) {
                if (d.event().type() == GameEventType.CHAT_MESSAGE) {
                    if (seenChat.add(d.event().eventId())) {
                        chat.add(d.event().eventId());
                        intended.chat.clear();
                        intended.chat.addAll(inChatOrder(chat));
                    }
                } else {
                    intended.apply(d.event());
                }
                timeline.add(new TimedView(d.time(), intended.snapshot()));
            }
            return timeline;
        }

        private List<String> inChatOrder(List<String> chatIds) {
            return chatIds.stream()
                    .distinct()
                    .sorted(Comparator.comparingLong((String id) -> chatSequence.getOrDefault(id, Long.MAX_VALUE))
                            .thenComparing(id -> id))
                    .toList();
        }

        // ---- comparison ----

        private long inconsistentMillis(List<TimedView> app, List<TimedView> intended) {
            List<Instant> times = new ArrayList<>();
            app.forEach(v -> times.add(v.time()));
            intended.forEach(v -> times.add(v.time()));
            List<Instant> ordered = times.stream().distinct().sorted().toList();

            long total = 0;
            int ai = 0;
            int ii = 0;
            GameView appView = app.get(0).view();
            GameView intendedView = intended.get(0).view();
            for (int k = 0; k < ordered.size(); k++) {
                Instant t = ordered.get(k);
                while (ai < app.size() && !app.get(ai).time().isAfter(t)) {
                    appView = app.get(ai++).view();
                }
                while (ii < intended.size() && !intended.get(ii).time().isAfter(t)) {
                    intendedView = intended.get(ii++).view();
                }
                if (k + 1 < ordered.size() && !appView.equals(intendedView)) {
                    total += Duration.between(t, ordered.get(k + 1)).toMillis();
                }
            }
            return total;
        }
    }
}
