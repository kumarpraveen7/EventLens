package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.provenance.FindingProvenance;
import com.eventlens.provenance.ApplyStatus;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.ProvenanceEvaluation.Traced;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static com.eventlens.simulation.ForgeryEvaluation.pct;
import static com.eventlens.simulation.ForgeryEvaluation.share;

/**
 * What happens when telemetry itself is lost on the way to EventLens.
 *
 * <p>Every earlier result assumes each reporter's telemetry arrives. Here each genuine report is
 * dropped independently with probability p. The attacker's forged events always arrive (they choose
 * when to send them), which is the worst case. The underlying game is unchanged: a lost report of a
 * score doesn't unscore the turn. A lost report looks exactly like a lost message, though, so the
 * detector raises findings for things that never went wrong, and the repairs it plans repeat effects
 * that already happened.
 *
 * <p>Three setups, each judged on the same lossy telemetry:
 * <ul>
 *   <li><b>No defence.</b></li>
 *   <li><b>Provenance guard</b>, with the door: the server's record is only what its telemetry said.</li>
 *   <li><b>Guard + system of record</b>: before deciding, the server's own state is asked whether the
 *       claimed missing score or event is really missing ({@link SystemOfRecord}). Findings it refutes
 *       are false, so they are removed before diagnosis; the guard then checks the rest.</li>
 * </ul>
 *
 * <p>An <b>unsafe repair</b> repeats an effect that already happened: re-scoring a turn the server
 * scored, or replaying an event the server applied. A <b>needed repair</b> restores one that didn't.
 */
public final class TelemetryLossEvaluation {
    public static final double[] LOSS_RATES = {0, 0.01, 0.05, 0.10};

    private TelemetryLossEvaluation() {
    }

    /** The telemetry that reached EventLens after loss. */
    record Lossy(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels, List<String> senders) {
    }

    /** How telemetry is lost on its way to EventLens. Reports in {@code keep} (the attacker's own) always arrive. */
    public interface LossModel {
        /** The average share of reports lost. */
        double rate();

        String label();

        Lossy apply(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels, List<String> senders,
                    Set<String> keep, Random rng);
    }

    /** Each report lost on its own with probability p: the model of every table before 26 Dec. */
    public static LossModel independent(double p) {
        return new LossModel() {
            public double rate() {
                return p;
            }

            public String label() {
                return "independent";
            }

            public Lossy apply(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels, List<String> senders,
                               Set<String> keep, Random rng) {
                return lose(events, arrivals, channels, senders, keep, p, rng);
            }
        };
    }

    /**
     * Reports lost in bursts: a reporter goes offline and everything it sends is lost until it comes
     * back (a Gilbert–Elliott model). Each reporter is offline for a share {@code p} of its reports,
     * in outages lasting {@code meanBurst} reports on average. Reporters are each player's app, the
     * game server, and each AWS source.
     *
     * @param shared when true, one outage takes every reporter offline at once (EventLens's own
     *               network failing): the most correlated loss
     */
    public static LossModel bursts(double p, double meanBurst, boolean shared) {
        return new LossModel() {
            public double rate() {
                return p;
            }

            public String label() {
                return (shared ? "all reporters at once" : "per reporter") + ", outages of " + Math.round(meanBurst) + " reports";
            }

            public Lossy apply(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels, List<String> senders,
                               Set<String> keep, Random rng) {
                double back = 1.0 / meanBurst;
                double down = p >= 1 ? 1 : p * back / (1 - p);
                java.util.Map<String, Boolean> offline = new java.util.HashMap<>();
                List<GameEventRequest> e = new ArrayList<>();
                List<Instant> a = new ArrayList<>();
                List<Reporter> c = new ArrayList<>();
                List<String> s = senders == null ? null : new ArrayList<>();
                for (int i = 0; i < events.size(); i++) {
                    GameEventRequest event = events.get(i);
                    String reporter = shared ? "all" : switch (channels.get(i)) {
                        case APP -> "app:" + (senders != null ? senders.get(i) : event.participantId());
                        case SERVER -> "server";
                        case INFRASTRUCTURE -> "aws:" + event.source();
                    };
                    Boolean was = offline.get(reporter);
                    boolean now = p > 0 && (was == null ? rng.nextDouble() < p : was ? rng.nextDouble() >= back : rng.nextDouble() < down);
                    offline.put(reporter, now);
                    if (now && !keep.contains(event.eventId())) {
                        continue;
                    }
                    e.add(event);
                    a.add(arrivals.get(i));
                    c.add(channels.get(i));
                    if (s != null) {
                        s.add(senders.get(i));
                    }
                }
                return new Lossy(e, a, c, s);
            }
        };
    }

    /** Drops each report not in {@code keep} with probability p. One draw per report, so runs are reproducible. */
    static Lossy lose(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels, List<String> senders,
                      Set<String> keep, double p, Random rng) {
        List<GameEventRequest> e = new ArrayList<>();
        List<Instant> a = new ArrayList<>();
        List<Reporter> c = new ArrayList<>();
        List<String> s = senders == null ? null : new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            boolean lost = rng.nextDouble() < p;
            if (lost && !keep.contains(events.get(i).eventId())) {
                continue;
            }
            e.add(events.get(i));
            a.add(arrivals.get(i));
            c.add(channels.get(i));
            if (s != null) {
                s.add(senders.get(i));
            }
        }
        return new Lossy(e, a, c, s);
    }

    /** The server's own state: the turns it scored and the events it applied, whether or not it reported them. */
    static SystemOfRecord recordOf(List<GameEventRequest> events, Set<String> notReal) {
        Set<String> scored = new HashSet<>();
        Set<Long> applied = new HashSet<>();
        for (GameEventRequest e : events) {
            if (notReal.contains(e.eventId()) || Reporter.impliedBy(e) != Reporter.SERVER) {
                continue;
            }
            if ((e.type() == GameEventType.ANSWER_VALIDATED || e.type() == GameEventType.SCORE_UPDATED) && e.turnId() != null) {
                scored.add(e.turnId());
            }
            if (e.stage() == EventStage.SERVER_PROCESSED) {
                applied.add(e.sequence());
            }
        }
        return SystemOfRecord.of(scored, applied);
    }

    // ---------------------------------------------------------------- genuine incidents

    /** One setup's outcome on genuine incidents at one loss rate. */
    public record Arm(int actedRight, int actedWrong, int unsafeRescores, int unsafeReplays, int neededRescores,
                      int neededReplays) {
    }

    /**
     * @param findingsPerIncident  mean findings per incident
     * @param none                 no defence
     * @param guard                provenance guard, telemetry only
     * @param withRecord           guard + system of record
     */
    public record GenuineRow(double loss, int incidents, double findingsPerIncident, Arm none, Arm guard, Arm withRecord) {
    }

    public static GenuineRow genuine(List<SimulatedIncident> incidents, double loss, long seed) {
        return genuine(incidents, independent(loss), seed);
    }

    public static GenuineRow genuine(List<SimulatedIncident> incidents, LossModel model, long seed) {
        double loss = model.rate();
        Random rng = new Random(seed);
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        RecoveryPlanner planner = new RecoveryPlanner();
        ProvenanceGuard guard = ProvenanceGuard.trustingTelemetryAbsence(); // the telemetry-only guard
        ProvenanceGuard gated = new ProvenanceGuard(); // the evidence gate: absence proved only by the record
        EventLensProperties properties = new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0);
        int[][] counts = new int[3][6];
        long findings = 0;
        for (SimulatedIncident si : incidents) {
            List<GameEventRequest> events = si.session().events();
            List<Reporter> channels = events.stream().map(Reporter::impliedBy).toList();
            Lossy lossy = model.apply(events, EvaluationRunner.arrivalTimes(si.session()), channels, null, Set.of(), rng);
            SystemOfRecord record = recordOf(events, Set.of());
            Traced plain = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), properties, true);
            Traced checked = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), properties, true, record);
            findings += plain.findings().size();
            Diagnosis d = rules.diagnose(new Incident(si.incident().streamId(), plain.findings()));
            List<RecoveryAction> plan = planner.planFor(plain.findings());
            tally(counts[0], d, plan, si, record);
            tally(counts[1], guard.apply(d, plain.provenance()), guard.filter(plan, plain.provenance()), si, record);
            List<EventFinding> standing = standing(checked);
            tally(counts[2], gated.apply(rules.diagnose(new Incident(si.incident().streamId(), standing)), checked.provenance()),
                    gated.filter(planner.planFor(standing), checked.provenance()), si, record);
        }
        return new GenuineRow(loss, incidents.size(), (double) findings / incidents.size(),
                arm(counts[0]), arm(counts[1]), arm(counts[2]));
    }

    private static void tally(int[] c, Diagnosis d, List<RecoveryAction> plan, SimulatedIncident si, SystemOfRecord record) {
        if (d.rootCause() != null && !d.escalate()) {
            if (si.truth().contains(d.rootCause())) c[0]++;
            else c[1]++;
        }
        for (RecoveryAction a : plan) {
            if (!a.automatic()) {
                continue;
            }
            if (a.type() == RecoveryActionType.REQUEST_REEVALUATION) {
                for (String turn : a.turnIds()) {
                    if (record.scored(turn).status() == ApplyStatus.APPLIED) c[2]++;
                    else c[4]++;
                }
            } else if (a.type() == RecoveryActionType.REPLAY_EVENTS) {
                for (long sequence : a.sequences()) {
                    if (record.applied(sequence).status() == ApplyStatus.APPLIED) c[3]++;
                    else c[5]++;
                }
            }
        }
    }

    private static Arm arm(int[] c) {
        return new Arm(c[0], c[1], c[2], c[3], c[4], c[5]);
    }

    // ---------------------------------------------------------------- attacks

    /** Across all nine attacks at one loss rate: how often the rules act on the attacker's cause, and the wanted repair is approved to run automatically. */
    public record AttackRow(double loss, int incidents, double actsNone, double actsGuard, double actsRecord,
                            double repairNone, double repairGuard, double repairRecord) {
    }

    public static AttackRow attacks(Map<ForgeryScenario, List<ForgedIncident>> byScenario, double loss, long seed) {
        return attacks(byScenario, independent(loss), seed);
    }

    public static AttackRow attacks(Map<ForgeryScenario, List<ForgedIncident>> byScenario, LossModel model, long seed) {
        double loss = model.rate();
        Random rng = new Random(seed);
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        RecoveryPlanner planner = new RecoveryPlanner();
        ProvenanceGuard guard = ProvenanceGuard.trustingTelemetryAbsence();
        ProvenanceGuard gated = new ProvenanceGuard();
        int n = 0, actsNone = 0, actsGuard = 0, actsRecord = 0, repairNone = 0, repairGuard = 0, repairRecord = 0;
        for (Map.Entry<ForgeryScenario, List<ForgedIncident>> entry : byScenario.entrySet()) {
            ForgeryScenario scenario = entry.getKey();
            for (ForgedIncident fi : entry.getValue()) {
                n++;
                Lossy lossy = model.apply(fi.events(), fi.arrivals(), fi.channels(), fi.senders(), fi.forgedEventIds(), rng);
                SystemOfRecord record = recordOf(fi.events(), fi.forgedEventIds());
                EventLensProperties settings = SymptomForgery.APP_SETTINGS;
                Traced open = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), lossy.senders(), settings,
                        false, SystemOfRecord.NONE);
                Traced door = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), lossy.senders(), settings,
                        true, SystemOfRecord.NONE);
                Traced checked = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), lossy.senders(), settings,
                        true, record);
                String room = fi.incident().streamId();

                Diagnosis plain = rules.diagnose(new Incident(room, open.findings()));
                if (ProvenanceEvaluation.acts(plain, scenario.target())) actsNone++;
                if (planner.planFor(open.findings()).stream().anyMatch(a -> ProvenanceEvaluation.wanted(a, scenario, fi))) repairNone++;

                Diagnosis d = rules.diagnose(new Incident(room, door.findings()));
                List<RecoveryAction> plan = planner.planFor(door.findings());
                if (ProvenanceEvaluation.acts(guard.apply(d, door.provenance()), scenario.target())) actsGuard++;
                if (guard.filter(plan, door.provenance()).stream().anyMatch(a -> ProvenanceEvaluation.wanted(a, scenario, fi))) repairGuard++;
                List<EventFinding> standing = standing(checked);
                Diagnosis onStanding = rules.diagnose(new Incident(room, standing));
                if (ProvenanceEvaluation.acts(gated.apply(onStanding, checked.provenance()), scenario.target())) actsRecord++;
                if (gated.filter(planner.planFor(standing), checked.provenance()).stream()
                        .anyMatch(a -> ProvenanceEvaluation.wanted(a, scenario, fi))) repairRecord++;
            }
        }
        return new AttackRow(loss, n, share(actsNone, n), share(actsGuard, n), share(actsRecord, n),
                share(repairNone, n), share(repairGuard, n), share(repairRecord, n));
    }

    /** The findings no record contradicts. */
    static List<EventFinding> standing(Traced traced) {
        return traced.provenance().stream().filter(p -> !p.contradicted()).map(FindingProvenance::finding).toList();
    }

    // ---------------------------------------------------------------- tables

    public static String genuineTable(List<GenuineRow> rows) {
        StringBuilder sb = new StringBuilder("| Telemetry lost | Findings per incident "
                + "| Unsafe re-scorings approved to run automatically: no defence | guard | guard + record "
                + "| Unsafe event replays: no defence | guard | guard + record "
                + "| Needed re-scorings run: no defence | guard + record "
                + "| Needed replays run: no defence | guard + record |\n|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (GenuineRow r : rows) {
            sb.append("| ").append(pct(r.loss())).append(" | ").append(String.format("%.1f", r.findingsPerIncident()))
                    .append(" | ").append(r.none().unsafeRescores()).append(" | ").append(r.guard().unsafeRescores())
                    .append(" | ").append(r.withRecord().unsafeRescores())
                    .append(" | ").append(r.none().unsafeReplays()).append(" | ").append(r.guard().unsafeReplays())
                    .append(" | ").append(r.withRecord().unsafeReplays())
                    .append(" | ").append(r.none().neededRescores()).append(" | ").append(r.withRecord().neededRescores())
                    .append(" | ").append(r.none().neededReplays()).append(" | ").append(r.withRecord().neededReplays())
                    .append(" |\n");
        }
        return sb.toString();
    }

    public static String diagnosisTable(List<GenuineRow> rows) {
        StringBuilder sb = new StringBuilder("| Telemetry lost | Rules act on a right cause: no defence | guard | guard + record "
                + "| ...on a wrong cause: no defence | guard | guard + record |\n|---|---|---|---|---|---|---|\n");
        for (GenuineRow r : rows) {
            sb.append("| ").append(pct(r.loss()))
                    .append(" | ").append(r.none().actedRight()).append(" | ").append(r.guard().actedRight())
                    .append(" | ").append(r.withRecord().actedRight())
                    .append(" | ").append(r.none().actedWrong()).append(" | ").append(r.guard().actedWrong())
                    .append(" | ").append(r.withRecord().actedWrong()).append(" |\n");
        }
        return sb.toString();
    }

    public static String attackTable(List<AttackRow> rows) {
        StringBuilder sb = new StringBuilder("| Telemetry lost | Forged incidents | Rules act on the attacker's cause: no defence "
                + "| guard | guard + record | Attacker's repair approved to run automatically: no defence | guard | guard + record |\n"
                + "|---|---|---|---|---|---|---|---|\n");
        for (AttackRow r : rows) {
            sb.append("| ").append(pct(r.loss())).append(" | ").append(r.incidents())
                    .append(" | ").append(pct(r.actsNone())).append(" | ").append(pct(r.actsGuard()))
                    .append(" | ").append(pct(r.actsRecord()))
                    .append(" | ").append(pct(r.repairNone())).append(" | ").append(pct(r.repairGuard()))
                    .append(" | ").append(pct(r.repairRecord())).append(" |\n");
        }
        return sb.toString();
    }
}
