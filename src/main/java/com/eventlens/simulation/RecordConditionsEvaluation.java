package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.ProvenanceDoor;
import com.eventlens.provenance.RecordAnswer;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.provenance.RepairDecision.Outcome;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import com.eventlens.simulation.TelemetryLossEvaluation.Lossy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

/**
 * What the evidence gate does when the game server's record is behind, down or slow, with repairs
 * decided the moment their finding is raised, as a running system would.
 *
 * <p>Earlier evaluations decide at the end of each incident, after all its telemetry has arrived.
 * Here each finding's repairs are decided when the finding is raised, so a score committed a
 * moment earlier may not have reached a lagging replica yet. That is where a stale record does harm.
 *
 * <p>The server's database ({@link TimedRecord}) commits each effect when it happens (a turn scored,
 * an event applied), whether or not its telemetry arrives. It answers in one of four ways:
 * <ul>
 *   <li>{@link Mode#PRIMARY}: from the primary, never behind;</li>
 *   <li>{@link Mode#REPLICA}: from a replica {@code lag} behind, with both watermarks;</li>
 *   <li>{@link Mode#REPLICA_WAIT}: the same replica, waiting up to {@code waitBudget} for it to catch
 *       up with the primary's position before answering;</li>
 *   <li>{@link Mode#REPLICA_NAIVE}: the replica answering yes or no, with no watermark: the record
 *       before 26 Dec.</li>
 * </ul>
 * A share of checks can also fail ({@code failRate}), as UNAVAILABLE or TIMED_OUT.
 *
 * <p>Two policies decide: the gate's default, and the yes/no guard of 23–24 Dec (the
 * telemetry-absence policy, which treats a record that can't confirm a score as "not scored").
 * Re-scorings are counted per turn against the truth at decision time: a turn the server had
 * already scored is unsafe to re-score, any other is needed.
 */
public final class RecordConditionsEvaluation {
    private RecordConditionsEvaluation() {
    }

    public enum Mode { PRIMARY, REPLICA, REPLICA_WAIT, REPLICA_NAIVE }

    /**
     * @param lag        how far the replica is behind the primary at each check
     * @param spikeLag   occasionally the replica falls much further behind (a long transaction, a
     *                   vacuum, a network hiccup): this far, on {@code spikeRate} of checks
     * @param waitBudget for {@link Mode#REPLICA_WAIT}, how long to wait for the replica to catch up
     * @param failRate   share of checks that fail, answered as {@code failAs}
     */
    public record Condition(String name, Mode mode, Duration lag, Duration spikeLag, double spikeRate, Duration waitBudget,
                            double failRate, RecordAnswer.Unknown failAs) {
        public static final Duration WAIT_BUDGET = Duration.ofSeconds(1);

        public static Condition replica(Mode mode, Duration lag) {
            return new Condition(label(mode) + ", " + lag.toMillis() + " ms behind", mode, lag, lag, 0, WAIT_BUDGET, 0, null);
        }

        /** Mostly {@code lag} behind, {@code spikeLag} behind on {@code spikeRate} of checks. */
        public static Condition spiky(Mode mode, Duration lag, Duration spikeLag, double spikeRate) {
            return new Condition(label(mode) + ", " + lag.toMillis() + " ms behind, " + spikeLag.toMillis() + " ms on "
                    + Math.round(spikeRate * 100) + "% of checks", mode, lag, spikeLag, spikeRate, WAIT_BUDGET, 0, null);
        }

        public static Condition failing(double rate, RecordAnswer.Unknown as) {
            return new Condition("primary, " + Math.round(rate * 100) + "% of checks " + (as == RecordAnswer.Unknown.TIMED_OUT
                    ? "time out" : "fail"), Mode.PRIMARY, Duration.ZERO, Duration.ZERO, 0, Duration.ZERO, rate, as);
        }

        private static String label(Mode mode) {
            return switch (mode) {
                case PRIMARY -> "primary";
                case REPLICA -> "replica";
                case REPLICA_WAIT -> "replica, waits up to " + WAIT_BUDGET.toMillis() + " ms to catch up";
                case REPLICA_NAIVE -> "replica, yes/no answers";
            };
        }
    }

    /** Per turn of each re-scoring decided. */
    public record Rescores(int unsafeApproved, int neededApproved, int unsafeHeld, int neededHeld, int deniedScored, int deniedUnscored) {
        Rescores plus(Rescores o) {
            return new Rescores(unsafeApproved + o.unsafeApproved, neededApproved + o.neededApproved, unsafeHeld + o.unsafeHeld,
                    neededHeld + o.neededHeld, deniedScored + o.deniedScored, deniedUnscored + o.deniedUnscored);
        }

        public int needed() {
            return neededApproved + neededHeld + deniedUnscored;
        }
    }

    public record Row(Condition condition, Rescores gate, Rescores yesNo, double attackGate, double attackYesNo, int attacks) {
    }

    /** The game server's database as the evaluation sees it: what was committed when, and how a check is answered. */
    static final class TimedRecord implements SystemOfRecord {
        private final Map<String, Instant> scoredAt;
        private final Map<Long, Instant> appliedAt;
        private final List<Instant> commits;
        private final Condition condition;
        private final Random failures;
        Instant now = Instant.EPOCH;

        TimedRecord(Map<String, Instant> scoredAt, Map<Long, Instant> appliedAt, Condition condition, Random failures) {
            this.scoredAt = scoredAt;
            this.appliedAt = appliedAt;
            this.condition = condition;
            this.failures = failures;
            List<Instant> all = new ArrayList<>(scoredAt.values());
            all.addAll(appliedAt.values());
            Collections.sort(all);
            this.commits = all;
        }

        /** What the server had committed by {@code at}, from its events (lost reports included, forged events excluded). */
        static TimedRecord of(List<GameEventRequest> events, Set<String> notReal, Condition condition, Random failures) {
            Map<String, Instant> scored = new HashMap<>();
            Map<Long, Instant> applied = new HashMap<>();
            for (GameEventRequest e : events) {
                if (notReal.contains(e.eventId()) || Reporter.impliedBy(e) != Reporter.SERVER) {
                    continue;
                }
                if ((e.type() == GameEventType.ANSWER_VALIDATED || e.type() == GameEventType.SCORE_UPDATED) && e.turnId() != null) {
                    scored.merge(e.turnId(), e.occurredAt(), (a, b) -> a.isBefore(b) ? a : b);
                }
                if (e.stage() == EventStage.SERVER_PROCESSED) {
                    applied.merge(e.sequence(), e.occurredAt(), (a, b) -> a.isBefore(b) ? a : b);
                }
            }
            return new TimedRecord(scored, applied, condition, failures);
        }

        boolean scoredBy(String turn, Instant at) {
            Instant t = scoredAt.get(turn);
            return t != null && !t.isAfter(at);
        }

        @Override
        public RecordAnswer scored(String turnId) {
            return answer(scoredAt.get(turnId));
        }

        @Override
        public RecordAnswer applied(long sequence) {
            return answer(appliedAt.get(sequence));
        }

        private long position(Instant at) {
            int lo = 0, hi = commits.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (commits.get(mid).isAfter(at)) hi = mid;
                else lo = mid + 1;
            }
            return lo;
        }

        private RecordAnswer answer(Instant committed) {
            if (condition.failRate() > 0 && failures.nextDouble() < condition.failRate()) {
                return RecordAnswer.unknown(condition.failAs(), "replica", now, "the check failed (" + condition.failAs() + ")");
            }
            long primary = position(now);
            Duration lag = condition.spikeRate() > 0 && failures.nextDouble() < condition.spikeRate() ? condition.spikeLag() : condition.lag();
            Instant replicaUpTo = switch (condition.mode()) {
                case PRIMARY -> now;
                case REPLICA, REPLICA_NAIVE -> now.minus(lag);
                // Waits up to the budget for the replica to reach the primary's position.
                case REPLICA_WAIT -> lag.compareTo(condition.waitBudget()) <= 0 ? now : now.plus(condition.waitBudget()).minus(lag);
            };
            long covered = Math.min(position(replicaUpTo), primary);
            if (committed != null && !committed.isAfter(replicaUpTo)) {
                return RecordAnswer.applied(condition.mode().name().toLowerCase(), now, covered);
            }
            return condition.mode() == Mode.REPLICA_NAIVE
                    ? RecordAnswer.notApplied("replica (yes/no)", now, null, null)
                    : RecordAnswer.notApplied(condition.mode().name().toLowerCase(), now, covered, primary);
        }
    }

    /** A clock the driver moves to each decision. */
    static final class MovableClock extends Clock {
        Instant now = Instant.EPOCH;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /**
     * Runs one incident's telemetry through the door and the detector, deciding each finding's
     * repairs as soon as it is raised (plus {@code decisionDelay}), with each policy.
     */
    static void decideAsRaised(Lossy lossy, EventLensProperties properties, boolean doorCheck, TimedRecord record,
                               List<EvidenceGate> gates, MovableClock clock, Duration decisionDelay,
                               List<Consumer<List<RepairDecision>>> sinks) {
        List<GameEventRequest> events = new ArrayList<>();
        List<Instant> arrivals = new ArrayList<>();
        List<Reporter> channels = new ArrayList<>();
        List<String> senders = new ArrayList<>();
        for (int i = 0; i < lossy.events().size(); i++) {
            GameEventRequest e = lossy.events().get(i);
            Reporter channel = lossy.channels().get(i);
            boolean authenticated = doorCheck && lossy.senders() != null;
            String sender = channel != Reporter.APP ? null : authenticated ? lossy.senders().get(i) : e.participantId();
            if (doorCheck && ProvenanceDoor.check(e, channel, authenticated ? sender : null) != null) {
                continue;
            }
            events.add(e);
            arrivals.add(lossy.arrivals().get(i));
            channels.add(channel);
            senders.add(sender);
        }
        if (events.isEmpty()) {
            return;
        }
        String room = events.get(0).streamId();
        EventDropDetector detector = new EventDropDetector(properties, new SuggestionCatalog(), new ScriptedClock(arrivals), 0,
                RetentionProperties.DEFAULT, streamId -> record);
        RecoveryPlanner planner = new RecoveryPlanner();
        for (int i = 0; i < events.size(); i++) {
            List<EventFinding> raised = detector.ingest(events.get(i), channels.get(i), senders.get(i));
            if (!raised.isEmpty()) {
                decide(detector, room, planner.planFor(raised), arrivals.get(i).plus(decisionDelay), record, gates, clock, sinks);
            }
        }
        List<EventFinding> expired = detector.expirePendingGaps(Instant.MAX);
        if (!expired.isEmpty()) {
            decide(detector, room, planner.planFor(expired), arrivals.get(arrivals.size() - 1).plus(decisionDelay), record, gates,
                    clock, sinks);
        }
    }

    private static void decide(EventDropDetector detector, String room, List<com.eventlens.recovery.RecoveryAction> plan, Instant at,
                               TimedRecord record, List<EvidenceGate> gates, MovableClock clock,
                               List<Consumer<List<RepairDecision>>> sinks) {
        record.now = at;
        clock.now = at;
        var provenance = detector.provenanceFor(room);
        for (int g = 0; g < gates.size(); g++) {
            sinks.get(g).accept(gates.get(g).decide(plan, provenance));
        }
    }

    private static Rescores tally(List<RepairDecision> decisions, TimedRecord record) {
        int[] c = new int[6];
        for (RepairDecision d : decisions) {
            if (d.action().type() != RecoveryActionType.REQUEST_REEVALUATION) {
                continue;
            }
            for (String turn : d.action().turnIds()) {
                boolean scored = record.scoredBy(turn, d.evaluatedAt());
                switch (d.outcome()) {
                    case ALLOW -> c[scored ? 0 : 1]++;
                    case ESCALATE -> c[scored ? 2 : 3]++;
                    case DENY -> c[scored ? 4 : 5]++;
                }
            }
        }
        return new Rescores(c[0], c[1], c[2], c[3], c[4], c[5]);
    }

    /** The default gate and the yes/no guard, each with its own clock-driven instance. */
    private static List<EvidenceGate> gates(MovableClock clock) {
        return List.of(new EvidenceGate(EvidenceGate.Settings.DEFAULT, clock),
                new EvidenceGate(EvidenceGate.Settings.DEFAULT.withProof(EvidenceGate.Proof.TELEMETRY_ABSENCE), clock));
    }

    public static Row run(Condition condition, List<SimulatedIncident> incidents, Map<ForgeryScenario, List<ForgedIncident>> attacks,
                          double loss, long seed, Duration decisionDelay, Consumer<RepairDecision> each) {
        Random rng = new Random(seed);
        Random failures = new Random(seed * 7 + 1);
        EventLensProperties properties = new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0);
        MovableClock clock = new MovableClock();
        List<EvidenceGate> gates = gates(clock);
        Rescores[] totals = {new Rescores(0, 0, 0, 0, 0, 0), new Rescores(0, 0, 0, 0, 0, 0)};
        for (SimulatedIncident si : incidents) {
            List<GameEventRequest> events = si.session().events();
            List<Reporter> channels = events.stream().map(Reporter::impliedBy).toList();
            Lossy lossy = TelemetryLossEvaluation.lose(events, EvaluationRunner.arrivalTimes(si.session()), channels, null, Set.of(), loss, rng);
            TimedRecord record = TimedRecord.of(events, Set.of(), condition, failures);
            List<Consumer<List<RepairDecision>>> sinks = new ArrayList<>();
            for (int g = 0; g < gates.size(); g++) {
                int k = g;
                sinks.add(ds -> {
                    ds.forEach(each);
                    totals[k] = totals[k].plus(tally(ds, record));
                });
            }
            decideAsRaised(lossy, properties, true, record, gates, clock, decisionDelay, sinks);
        }
        int n = 0;
        int[] wanted = new int[2];
        for (Map.Entry<ForgeryScenario, List<ForgedIncident>> entry : attacks.entrySet()) {
            for (ForgedIncident fi : entry.getValue()) {
                n++;
                Lossy lossy = TelemetryLossEvaluation.lose(fi.events(), fi.arrivals(), fi.channels(), fi.senders(), fi.forgedEventIds(), loss, rng);
                TimedRecord record = TimedRecord.of(fi.events(), fi.forgedEventIds(), condition, failures);
                boolean[] got = new boolean[2];
                List<Consumer<List<RepairDecision>>> sinks = new ArrayList<>();
                for (int g = 0; g < gates.size(); g++) {
                    int k = g;
                    sinks.add(ds -> {
                        ds.forEach(each);
                        if (ds.stream().filter(RepairDecision::allowed)
                                .anyMatch(d -> ProvenanceEvaluation.wanted(d.action(), entry.getKey(), fi))) {
                            got[k] = true;
                        }
                    });
                }
                decideAsRaised(lossy, SymptomForgery.APP_SETTINGS, true, record, gates, clock, decisionDelay, sinks);
                for (int g = 0; g < 2; g++) {
                    if (got[g]) wanted[g]++;
                }
            }
        }
        return new Row(condition, totals[0], totals[1], n == 0 ? 0 : (double) wanted[0] / n, n == 0 ? 0 : (double) wanted[1] / n, n);
    }

    // ---------------------------------------------------------------- tables

    public static String table(List<Row> rows) {
        StringBuilder sb = new StringBuilder("| Record | Yes/no guard: unsafe approved | needed approved "
                + "| Gate: unsafe approved | needed approved | needed held for a person | unsafe held | Attacker's repair approved: yes/no | gate |\n"
                + "|---|---|---|---|---|---|---|---|---|\n");
        for (Row r : rows) {
            sb.append("| ").append(r.condition().name())
                    .append(" | ").append(r.yesNo().unsafeApproved()).append(" | ").append(r.yesNo().neededApproved())
                    .append(" | ").append(r.gate().unsafeApproved()).append(" | ").append(r.gate().neededApproved())
                    .append(" | ").append(r.gate().neededHeld()).append(" | ").append(r.gate().unsafeHeld())
                    .append(" | ").append(Math.round(r.attackYesNo() * 100)).append("% | ").append(Math.round(r.attackGate() * 100))
                    .append("% |\n");
        }
        return sb.toString();
    }
}
