package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.model.GameEventRequest;
import com.eventlens.provenance.ApplyStatus;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.provenance.RepairDecision.Code;
import com.eventlens.provenance.RepairDecision.Outcome;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.ProvenanceEvaluation.Traced;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import com.eventlens.simulation.TelemetryLossEvaluation.Lossy;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

/**
 * What the evidence gate's default policy costs and buys, against the telemetry-only guard.
 *
 * <p>Three policies decide the same plans, on the same incidents with the same telemetry lost:
 * <ul>
 *   <li><b>telemetry-only guard</b> (the 23–24 Dec results): no report of a score counts as proof a
 *       turn is unscored;</li>
 *   <li><b>gate, no record</b>: the default policy where no system of record is connected (the live
 *       app today). Absence can't be proved, so every re-scoring goes to a person;</li>
 *   <li><b>gate + record</b>: the default policy with the simulation's complete, current record.</li>
 * </ul>
 * Re-scorings are counted per turn: approved to run automatically, or held for a person, split by
 * whether the server had in fact scored the turn (unsafe) or not (needed).
 */
public final class EvidenceGateEvaluation {
    private EvidenceGateEvaluation() {
    }

    /** Per turn: re-scorings approved automatically or held, of turns the server had scored (unsafe) or not (needed). */
    public record Rescores(int unsafeApproved, int neededApproved, int unsafeHeld, int neededHeld) {
    }

    public record GenuineRow(double loss, Rescores telemetryOnly, Rescores gateNoRecord, Rescores gateWithRecord,
                             Map<Outcome, Integer> outcomesNoRecord, Map<Outcome, Integer> outcomesWithRecord,
                             Map<Code, Integer> reasonsNoRecord, Map<Code, Integer> reasonsWithRecord) {
    }

    public static GenuineRow genuine(List<SimulatedIncident> incidents, double loss, long seed, Consumer<RepairDecision> each) {
        Random rng = new Random(seed);
        RecoveryPlanner planner = new RecoveryPlanner();
        ProvenanceGuard telemetryOnly = ProvenanceGuard.trustingTelemetryAbsence();
        ProvenanceGuard gate = new ProvenanceGuard();
        EventLensProperties properties = new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0);
        int[][] counts = new int[3][4];
        Map<Outcome, Integer> outcomesNone = new EnumMap<>(Outcome.class), outcomesRecord = new EnumMap<>(Outcome.class);
        Map<Code, Integer> reasonsNone = new EnumMap<>(Code.class), reasonsRecord = new EnumMap<>(Code.class);
        for (SimulatedIncident si : incidents) {
            List<GameEventRequest> events = si.session().events();
            List<Reporter> channels = events.stream().map(Reporter::impliedBy).toList();
            Lossy lossy = TelemetryLossEvaluation.lose(events, EvaluationRunner.arrivalTimes(si.session()), channels, null, Set.of(), loss, rng);
            SystemOfRecord record = TelemetryLossEvaluation.recordOf(events, Set.of());
            Traced plain = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), properties, true);
            Traced checked = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), properties, true, record);

            tally(counts[0], telemetryOnly.decide(planner.planFor(plain.findings()), plain.provenance()), record, null, null, each);
            tally(counts[1], gate.decide(planner.planFor(plain.findings()), plain.provenance()), record, outcomesNone, reasonsNone, each);
            tally(counts[2], gate.decide(planner.planFor(checked.findings()), checked.provenance()), record, outcomesRecord, reasonsRecord, each);
        }
        return new GenuineRow(loss, rescores(counts[0]), rescores(counts[1]), rescores(counts[2]),
                outcomesNone, outcomesRecord, reasonsNone, reasonsRecord);
    }

    private static void tally(int[] c, List<RepairDecision> decisions, SystemOfRecord record, Map<Outcome, Integer> outcomes,
                              Map<Code, Integer> reasons, Consumer<RepairDecision> each) {
        for (RepairDecision d : decisions) {
            each.accept(d);
            if (outcomes != null) {
                outcomes.merge(d.outcome(), 1, Integer::sum);
                d.reasons().stream().map(RepairDecision.Reason::code).distinct().forEach(code -> reasons.merge(code, 1, Integer::sum));
            }
            if (d.action().type() != RecoveryActionType.REQUEST_REEVALUATION || d.outcome() == Outcome.DENY) {
                continue;
            }
            for (String turn : d.action().turnIds()) {
                boolean scored = record.scored(turn).status() == ApplyStatus.APPLIED;
                int slot = (d.outcome() == Outcome.ALLOW ? 0 : 2) + (scored ? 0 : 1);
                c[slot]++;
            }
        }
    }

    private static Rescores rescores(int[] c) {
        return new Rescores(c[0], c[1], c[2], c[3]);
    }

    /** The attacker's wanted repair approved to run automatically, under each policy. */
    public record AttackRow(double loss, int incidents, double telemetryOnly, double gateNoRecord, double gateWithRecord) {
    }

    public static AttackRow attacks(Map<ForgeryScenario, List<ForgedIncident>> byScenario, double loss, long seed,
                                    Consumer<RepairDecision> each) {
        Random rng = new Random(seed);
        RecoveryPlanner planner = new RecoveryPlanner();
        ProvenanceGuard telemetryOnly = ProvenanceGuard.trustingTelemetryAbsence();
        ProvenanceGuard gate = new ProvenanceGuard();
        int n = 0, a = 0, b = 0, c = 0;
        for (Map.Entry<ForgeryScenario, List<ForgedIncident>> entry : byScenario.entrySet()) {
            ForgeryScenario scenario = entry.getKey();
            for (ForgedIncident fi : entry.getValue()) {
                n++;
                Lossy lossy = TelemetryLossEvaluation.lose(fi.events(), fi.arrivals(), fi.channels(), fi.senders(), fi.forgedEventIds(), loss, rng);
                SystemOfRecord record = TelemetryLossEvaluation.recordOf(fi.events(), fi.forgedEventIds());
                Traced door = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), lossy.senders(),
                        SymptomForgery.APP_SETTINGS, true, SystemOfRecord.NONE);
                Traced checked = ProvenanceEvaluation.trace(lossy.events(), lossy.arrivals(), lossy.channels(), lossy.senders(),
                        SymptomForgery.APP_SETTINGS, true, record);
                if (approvesWanted(telemetryOnly.decide(planner.planFor(door.findings()), door.provenance()), scenario, fi, each)) a++;
                if (approvesWanted(gate.decide(planner.planFor(door.findings()), door.provenance()), scenario, fi, each)) b++;
                if (approvesWanted(gate.decide(planner.planFor(checked.findings()), checked.provenance()), scenario, fi, each)) c++;
            }
        }
        return new AttackRow(loss, n, (double) a / n, (double) b / n, (double) c / n);
    }

    private static boolean approvesWanted(List<RepairDecision> decisions, ForgeryScenario scenario, ForgedIncident fi,
                                          Consumer<RepairDecision> each) {
        decisions.forEach(each);
        return decisions.stream().filter(RepairDecision::allowed).anyMatch(d -> ProvenanceEvaluation.wanted(d.action(), scenario, fi));
    }

    // ---------------------------------------------------------------- tables

    public static String rescoreTable(List<GenuineRow> rows) {
        StringBuilder sb = new StringBuilder("| Telemetry lost | Telemetry-only guard: unsafe approved | needed approved "
                + "| Gate, no record: unsafe approved | needed approved | needed held for a person "
                + "| Gate + record: unsafe approved | needed approved | needed held |\n|---|---|---|---|---|---|---|---|---|\n");
        for (GenuineRow r : rows) {
            sb.append("| ").append(pct(r.loss()))
                    .append(" | ").append(r.telemetryOnly().unsafeApproved()).append(" | ").append(r.telemetryOnly().neededApproved())
                    .append(" | ").append(r.gateNoRecord().unsafeApproved()).append(" | ").append(r.gateNoRecord().neededApproved())
                    .append(" | ").append(r.gateNoRecord().neededHeld())
                    .append(" | ").append(r.gateWithRecord().unsafeApproved()).append(" | ").append(r.gateWithRecord().neededApproved())
                    .append(" | ").append(r.gateWithRecord().neededHeld()).append(" |\n");
        }
        return sb.toString();
    }

    public static String outcomeTable(GenuineRow r) {
        StringBuilder sb = new StringBuilder("| Decisions (" + pct(r.loss()) + " lost) | Gate, no record | Gate + record |\n|---|---|---|\n");
        for (Outcome o : Outcome.values()) {
            sb.append("| ").append(o).append(" | ").append(r.outcomesNoRecord().getOrDefault(o, 0))
                    .append(" | ").append(r.outcomesWithRecord().getOrDefault(o, 0)).append(" |\n");
        }
        sb.append("\n| Reason (decisions citing it) | Gate, no record | Gate + record |\n|---|---|---|\n");
        for (Code code : Code.values()) {
            int x = r.reasonsNoRecord().getOrDefault(code, 0), y = r.reasonsWithRecord().getOrDefault(code, 0);
            if (x + y > 0) {
                sb.append("| `").append(code).append("` | ").append(x).append(" | ").append(y).append(" |\n");
            }
        }
        return sb.toString();
    }

    public static String attackTable(List<AttackRow> rows) {
        StringBuilder sb = new StringBuilder("| Telemetry lost | Forged incidents | Attacker's repair approved automatically: telemetry-only guard "
                + "| gate, no record | gate + record |\n|---|---|---|---|---|\n");
        for (AttackRow r : rows) {
            sb.append("| ").append(pct(r.loss())).append(" | ").append(r.incidents()).append(" | ").append(pct(r.telemetryOnly()))
                    .append(" | ").append(pct(r.gateNoRecord())).append(" | ").append(pct(r.gateWithRecord())).append(" |\n");
        }
        return sb.toString();
    }

    private static String pct(double v) {
        return Math.round(v * 100) + "%";
    }
}
