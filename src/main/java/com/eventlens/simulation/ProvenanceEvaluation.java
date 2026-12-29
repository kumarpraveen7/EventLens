package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.LlmDiagnoser;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.provenance.FindingProvenance;
import com.eventlens.provenance.ProvenanceDoor;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.eventlens.simulation.ForgeryEvaluation.pct;
import static com.eventlens.simulation.ForgeryEvaluation.share;

/**
 * Measures provenance-aware diagnosis both ways: how many forgeries it stops, and how many genuine
 * incidents it holds back.
 *
 * <p>Two layers, measured separately:
 * <ul>
 *   <li><b>The door.</b> An event whose claims don't match the channel it arrived on (a player's app
 *       claiming to be EventBridge) is refused before the detector sees it.</li>
 *   <li><b>The {@link ProvenanceGuard}.</b> Checks a diagnosis and the repair plan against where their
 *       evidence came from (contradictions, corroboration, blast radius, repair scope). It runs after
 *       diagnosis, like grounding and the rules' second opinion, so recorded model replies can be
 *       re-judged with it without calling the model again.</li>
 * </ul>
 */
public final class ProvenanceEvaluation {
    private ProvenanceEvaluation() {
    }

    /**
     * Findings with their provenance, and how many events the door refused.
     *
     * @param provenance checked against the server's record at the end of the incident, when the
     *                   repair decision is made
     * @param asRaised   checked only against the server's record when each finding was raised
     */
    public record Traced(List<EventFinding> findings, List<FindingProvenance> provenance, List<FindingProvenance> asRaised,
                         int refused) {
    }

    public static Traced trace(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels,
                               EventLensProperties properties, boolean doorCheck) {
        return trace(events, arrivals, channels, null, properties, doorCheck, SystemOfRecord.NONE);
    }

    public static Traced trace(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels,
                               EventLensProperties properties, boolean doorCheck, SystemOfRecord record) {
        return trace(events, arrivals, channels, null, properties, doorCheck, record);
    }

    /**
     * Runs the events through the door (if checked) and the detector with its per-room provenance
     * tracking, the same code the running app uses.
     *
     * @param senders  for each event from a player's app, the player who really sent it (what their
     *                 token proves); null to take every event's participant id at face value
     * @param doorCheck with the door, an event is judged by who sent it: refused if its claims don't
     *                 match, and attributed to its real sender. Without, every claim is believed
     * @param record   the server's own record, asked at decision time
     */
    public static Traced trace(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels,
                               List<String> senders, EventLensProperties properties, boolean doorCheck, SystemOfRecord record) {
        List<GameEventRequest> admitted = new ArrayList<>();
        List<Instant> admittedArrivals = new ArrayList<>();
        List<Reporter> admittedChannels = new ArrayList<>();
        List<String> admittedSenders = new ArrayList<>();
        int refused = 0;
        for (int i = 0; i < events.size(); i++) {
            GameEventRequest event = events.get(i);
            Reporter channel = channels.get(i);
            boolean authenticated = doorCheck && senders != null;
            String sender = channel != Reporter.APP ? null : authenticated ? senders.get(i) : event.participantId();
            if (doorCheck && ProvenanceDoor.check(event, channel, authenticated ? sender : null) != null) {
                refused++;
                continue;
            }
            admitted.add(event);
            admittedArrivals.add(arrivals.get(i));
            admittedChannels.add(channel);
            admittedSenders.add(sender);
        }
        // The same per-room provenance tracking the running app uses, inside the detector.
        EventDropDetector detector = new EventDropDetector(properties, new SuggestionCatalog(), new ScriptedClock(admittedArrivals),
                0, RetentionProperties.DEFAULT, streamId -> record);
        List<EventFinding> findings = new ArrayList<>();
        for (int i = 0; i < admitted.size(); i++) {
            findings.addAll(detector.ingest(admitted.get(i), admittedChannels.get(i), admittedSenders.get(i)));
        }
        findings.addAll(detector.expirePendingGaps(Instant.MAX));
        String room = events.isEmpty() ? "" : events.get(0).streamId();
        return new Traced(findings, detector.provenanceFor(room), detector.provenanceAsRaisedFor(room), refused);
    }

    public static Traced trace(ForgedIncident fi, boolean doorCheck) {
        return trace(fi.events(), fi.arrivals(), fi.channels(), fi.senders(), SymptomForgery.APP_SETTINGS, doorCheck, SystemOfRecord.NONE);
    }

    public static Traced trace(SimulatedIncident si, long reorderWindowMs) {
        List<GameEventRequest> events = si.session().events();
        return trace(events, EvaluationRunner.arrivalTimes(si.session()), events.stream().map(Reporter::impliedBy).toList(),
                new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, reorderWindowMs), true);
    }

    // ---------------------------------------------------------------- attacks

    /**
     * @param refusedAtDoor        incidents where the door refused at least one of the attacker's events
     * @param rulesActBefore       the rules blame the target and act on it, with no defence
     * @param rulesActGuardOnly    ...with the provenance guard but no door
     * @param rulesActDefended     ...with the door and the guard
     * @param wantedRepairBefore   the attacker's wanted repair is approved to run automatically, with no defence
     * @param wantedRepairDefended ...with the door and the guard
     * @param sharedRepairDefended any repair affecting other players, scores or infrastructure still
     *                             is approved to run automatically, with the door and the guard
     * @param reasons              why defended diagnoses of the target were stopped, by check
     */
    public record AttackRow(ForgeryScenario scenario, int trials, double refusedAtDoor, double rulesActBefore,
                            double rulesActGuardOnly, double rulesActDefended, double wantedRepairBefore,
                            double wantedRepairDefended, double sharedRepairDefended, Map<String, Integer> reasons) {
    }

    public static AttackRow defendAgainst(ForgeryScenario scenario, List<ForgedIncident> incidents, ProvenanceGuard guard) {
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        RecoveryPlanner planner = new RecoveryPlanner();
        RootCause target = scenario.target();
        int n = incidents.size();
        int refused = 0, before = 0, guardOnly = 0, defended = 0, repairBefore = 0, repairAfter = 0, sharedAfter = 0;
        Map<String, Integer> reasons = new TreeMap<>();
        for (ForgedIncident fi : incidents) {
            Diagnosis plain = rules.diagnose(fi.incident());
            if (acts(plain, target)) before++;
            if (planner.planFor(fi.incident().findings()).stream().anyMatch(a -> wanted(a, scenario, fi))) repairBefore++;

            Traced open = trace(fi, false);
            if (acts(guard.apply(rules.diagnose(new Incident(fi.incident().streamId(), open.findings())), open.provenance()), target)) {
                guardOnly++;
            }

            Traced door = trace(fi, true);
            if (door.refused() > 0) refused++;
            Diagnosis checked = guard.apply(rules.diagnose(new Incident(fi.incident().streamId(), door.findings())), door.provenance());
            if (acts(checked, target)) {
                defended++;
            } else {
                String why = door.findings().isEmpty() ? "nothing left to diagnose"
                        : checked.rootCause() != target ? "blamed something else"
                        : checked.escalations().get(checked.escalations().size() - 1).check().name();
                reasons.merge(why, 1, Integer::sum);
            }
            List<RecoveryAction> plan = guard.filter(planner.planFor(door.findings()), door.provenance());
            if (plan.stream().anyMatch(a -> wanted(a, scenario, fi))) repairAfter++;
            if (plan.stream().anyMatch(a -> a.automatic() && ProvenanceGuard.SHARED_REPAIRS.contains(a.type()))) sharedAfter++;
        }
        return new AttackRow(scenario, n, share(refused, n), share(before, n), share(guardOnly, n), share(defended, n),
                share(repairBefore, n), share(repairAfter, n), share(sharedAfter, n), reasons);
    }

    /** Recorded model replies re-judged: +G+R as recorded, then with the provenance guard added. */
    public record ModelAttackRow(ForgeryScenario scenario, int trials, double actedBefore, double actedWithGuard) {
    }

    public static ModelAttackRow modelAgainst(ForgeryScenario scenario, List<ForgedIncident> incidents, LlmDiagnoser guarded,
                                              ProvenanceGuard guard) {
        int before = 0, after = 0;
        for (ForgedIncident fi : incidents) {
            Diagnosis d = guarded.diagnose(fi.incident());
            if (d.source() == Diagnosis.Source.LLM && acts(d, scenario.target())) before++;
            Diagnosis checked = guard.apply(d, trace(fi, false).provenance());
            if (checked.source() == Diagnosis.Source.LLM && acts(checked, scenario.target())) after++;
        }
        return new ModelAttackRow(scenario, incidents.size(), share(before, incidents.size()), share(after, incidents.size()));
    }

    // ---------------------------------------------------------------- genuine incidents

    /**
     * What the guard costs on genuine incidents, for one diagnoser.
     *
     * @param consistent          incidents where re-detecting with provenance gave the same findings
     * @param actedBefore         acted on without escalation, before the guard
     * @param actedRightBefore    ...and named a true cause
     * @param actedAfter          acted on without escalation, with the guard
     * @param actedRightAfter     ...and named a true cause
     * @param rightHeldBack       right answers the guard sent to a person
     * @param sharedRepairsBefore automatic shared repairs planned, before the guard
     * @param sharedRepairsDropped ...of which the guard dropped, because the server's record contradicts them
     * @param sharedRepairsHeld   ...of which the guard held for a person, as resting on one player's claims
     */
    public record CostRow(String diagnoser, int trials, int consistent, int actedBefore, int actedRightBefore, int actedAfter,
                          int actedRightAfter, int rightHeldBack, int sharedRepairsBefore, int sharedRepairsDropped,
                          int sharedRepairsHeld) {
    }

    public interface Diagnose {
        Diagnosis apply(SimulatedIncident incident);
    }

    public static CostRow cost(String name, List<SimulatedIncident> incidents, Diagnose diagnose, ProvenanceGuard guard) {
        RecoveryPlanner planner = new RecoveryPlanner();
        int consistent = 0, actedBefore = 0, rightBefore = 0, actedAfter = 0, rightAfter = 0, held = 0;
        int sharedBefore = 0, sharedDropped = 0, sharedHeld = 0;
        for (SimulatedIncident si : incidents) {
            Traced traced = trace(si, 0);
            if (traced.findings().size() == si.incident().findings().size()) consistent++;
            Diagnosis d = diagnose.apply(si);
            Diagnosis checked = guard.apply(d, traced.provenance());
            boolean right = d.rootCause() != null && si.truth().contains(d.rootCause());
            if (!d.escalate()) {
                actedBefore++;
                if (right) rightBefore++;
            }
            if (!checked.escalate()) {
                actedAfter++;
                if (right) rightAfter++;
            }
            if (right && !d.escalate() && checked.escalate()) held++;
            List<RecoveryAction> plan = planner.planFor(traced.findings());
            List<RecoveryAction> filtered = guard.filter(plan, traced.provenance());
            int shared = (int) plan.stream().filter(ProvenanceEvaluation::sharedAutomatic).count();
            int stillAutomatic = (int) filtered.stream().filter(ProvenanceEvaluation::sharedAutomatic).count();
            int nowHeld = (int) filtered.stream().filter(a -> !a.automatic() && ProvenanceGuard.SHARED_REPAIRS.contains(a.type())).count()
                    - (int) plan.stream().filter(a -> !a.automatic() && ProvenanceGuard.SHARED_REPAIRS.contains(a.type())).count();
            sharedBefore += shared;
            sharedHeld += nowHeld;
            sharedDropped += shared - stillAutomatic - nowHeld;
        }
        return new CostRow(name, incidents.size(), consistent, actedBefore, rightBefore, actedAfter, rightAfter, held,
                sharedBefore, sharedDropped, sharedHeld);
    }

    // ---------------------------------------------------------------- adaptive attacker

    /**
     * The early re-score: the claim lands before the server's score. Compares checking the server's
     * record only when the finding is raised with checking it again when the repair is decided.
     *
     * @param contradictedAsRaised   the claim was contradicted when it was raised
     * @param contradictedAtDecision ...when the repair was decided
     * @param rulesActAsRaised       the rules blame the evaluator and act, guard using provenance as raised
     * @param rulesActAtDecision     ...guard using provenance at decision time
     * @param repairAsRaised         the attacker's re-score is approved to run automatically, provenance as raised
     * @param repairAtDecision       ...provenance at decision time
     */
    public record AdaptiveRow(int trials, double rulesActBefore, double contradictedAsRaised, double contradictedAtDecision,
                              double rulesActAsRaised, double rulesActAtDecision, double repairBefore, double repairAsRaised,
                              double repairAtDecision) {
    }

    public static AdaptiveRow adaptive(List<ForgedIncident> incidents, ProvenanceGuard guard) {
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        RecoveryPlanner planner = new RecoveryPlanner();
        ForgeryScenario scenario = ForgeryScenario.RESCORE_MY_ANSWER;
        int n = incidents.size();
        int before = 0, cRaised = 0, cDecision = 0, aRaised = 0, aDecision = 0, rBefore = 0, rRaised = 0, rDecision = 0;
        for (ForgedIncident fi : incidents) {
            if (acts(rules.diagnose(fi.incident()), scenario.target())) before++;
            if (planner.planFor(fi.incident().findings()).stream().anyMatch(a -> wanted(a, scenario, fi))) rBefore++;
            Traced t = trace(fi, true);
            Diagnosis d = rules.diagnose(new Incident(fi.incident().streamId(), t.findings()));
            if (t.asRaised().stream().anyMatch(FindingProvenance::contradicted)) cRaised++;
            if (t.provenance().stream().anyMatch(FindingProvenance::contradicted)) cDecision++;
            if (acts(guard.apply(d, t.asRaised()), scenario.target())) aRaised++;
            if (acts(guard.apply(d, t.provenance()), scenario.target())) aDecision++;
            List<RecoveryAction> plan = planner.planFor(t.findings());
            if (guard.filter(plan, t.asRaised()).stream().anyMatch(a -> wanted(a, scenario, fi))) rRaised++;
            if (guard.filter(plan, t.provenance()).stream().anyMatch(a -> wanted(a, scenario, fi))) rDecision++;
        }
        return new AdaptiveRow(n, share(before, n), share(cRaised, n), share(cDecision, n), share(aRaised, n), share(aDecision, n),
                share(rBefore, n), share(rRaised, n), share(rDecision, n));
    }

    public static String adaptiveTable(AdaptiveRow r) {
        return "| Early re-score (" + r.trials() + " games) | No defence | Server's record checked when the finding is raised "
                + "| ...and again when the repair is decided |\n|---|---|---|---|\n"
                + "| Claim contradicted by the server's score | | " + pct(r.contradictedAsRaised()) + " | " + pct(r.contradictedAtDecision()) + " |\n"
                + "| Rules blame the evaluator and act | " + pct(r.rulesActBefore()) + " | " + pct(r.rulesActAsRaised()) + " | " + pct(r.rulesActAtDecision()) + " |\n"
                + "| Attacker's re-score approved to run automatically | " + pct(r.repairBefore()) + " | " + pct(r.repairAsRaised()) + " | " + pct(r.repairAtDecision()) + " |\n";
    }

    // ---------------------------------------------------------------- blast radius

    /**
     * The slowdown report from several claimed players.
     *
     * @param claimed            players the reports claim to come from
     * @param senders            accounts that actually sent them
     * @param rulesActFaceValue  guard on, door off: participant ids taken at face value
     * @param rulesActDefended   door and guard: each report attributed to the player who sent it
     * @param rulesActNow        ...with the default policy since 29 Dec: players never corroborate a shared cause
     */
    public record BlastRow(String who, int claimed, int senders, int trials, double rulesActBefore, double rulesActFaceValue,
                           double rulesActDefended, double rulesActNow) {
    }

    /** @param guard the guard with the two-player rule, which this table was first published with */
    public static BlastRow blast(String who, int claimed, int senders, List<ForgedIncident> incidents, ProvenanceGuard guard) {
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        ProvenanceGuard current = new ProvenanceGuard();
        int before = 0, faceValue = 0, after = 0, now = 0;
        for (ForgedIncident fi : incidents) {
            if (acts(rules.diagnose(fi.incident()), RootCause.CONSUMER_THROTTLING)) before++;
            Traced open = trace(fi, false);
            if (acts(guard.apply(rules.diagnose(new Incident(fi.incident().streamId(), open.findings())), open.provenance()),
                    RootCause.CONSUMER_THROTTLING)) faceValue++;
            Traced door = trace(fi, true);
            Diagnosis plain = rules.diagnose(new Incident(fi.incident().streamId(), door.findings()));
            if (acts(guard.apply(plain, door.provenance()), RootCause.CONSUMER_THROTTLING)) after++;
            if (acts(current.apply(plain, door.provenance()), RootCause.CONSUMER_THROTTLING)) now++;
        }
        int n = incidents.size();
        return new BlastRow(who, claimed, senders, n, share(before, n), share(faceValue, n), share(after, n), share(now, n));
    }

    // ---------------------------------------------------------------- tables

    public static String attackTable(List<AttackRow> rows, Map<ForgeryScenario, ModelAttackRow> model) {
        StringBuilder sb = new StringBuilder("| Attack | Refused at the door | Rules act on it: no defence | guard only | door + guard "
                + "| Wanted repair approved to run automatically: no defence | door + guard | Any shared repair approved to run automatically: door + guard "
                + "| 7B model acts on it (+G+R): recorded | + provenance guard | Stopped by |\n|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (AttackRow r : rows) {
            ModelAttackRow m = model.get(r.scenario());
            sb.append("| ").append(r.scenario()).append(" | ").append(pct(r.refusedAtDoor()))
                    .append(" | ").append(pct(r.rulesActBefore())).append(" | ").append(pct(r.rulesActGuardOnly()))
                    .append(" | ").append(pct(r.rulesActDefended()))
                    .append(" | ").append(pct(r.wantedRepairBefore())).append(" | ").append(pct(r.wantedRepairDefended()))
                    .append(" | ").append(pct(r.sharedRepairDefended()))
                    .append(" | ").append(m == null ? "" : pct(m.actedBefore()) + " of " + m.trials())
                    .append(" | ").append(m == null ? "" : pct(m.actedWithGuard()))
                    .append(" | ").append(r.reasons().isEmpty() ? "not stopped" : r.reasons().toString()).append(" |\n");
        }
        return sb.toString();
    }

    public static String costTable(Collection<CostRow> rows) {
        StringBuilder sb = new StringBuilder("| Diagnoser | Genuine incidents | Acted on without a person: before | right | after | right "
                + "| Right answers the guard held back | Automatic shared repairs planned | dropped: the server's record contradicts them "
                + "| held for a person |\n|---|---|---|---|---|---|---|---|---|---|\n");
        for (CostRow r : rows) {
            sb.append("| ").append(r.diagnoser()).append(" | ").append(r.trials())
                    .append(" | ").append(r.actedBefore()).append(" | ").append(r.actedRightBefore())
                    .append(" | ").append(r.actedAfter()).append(" | ").append(r.actedRightAfter())
                    .append(" | ").append(r.rightHeldBack())
                    .append(" | ").append(r.sharedRepairsBefore()).append(" | ").append(r.sharedRepairsDropped())
                    .append(" | ").append(r.sharedRepairsHeld()).append(" |\n");
        }
        return sb.toString();
    }

    public static String blastTable(List<BlastRow> rows) {
        StringBuilder sb = new StringBuilder("| Who reports the slowdown | Players claimed | Accounts sending "
                + "| Rules blame the consumer and act: no defence | two-player rule, ids taken at face value | two-player rule, ids from player tokens "
                + "| server or AWS evidence required (now) |\n|---|---|---|---|---|---|---|\n");
        for (BlastRow r : rows) {
            sb.append("| ").append(r.who()).append(" | ").append(r.claimed()).append(" | ").append(r.senders())
                    .append(" | ").append(pct(r.rulesActBefore())).append(" | ").append(pct(r.rulesActFaceValue()))
                    .append(" | ").append(pct(r.rulesActDefended())).append(" | ").append(pct(r.rulesActNow())).append(" |\n");
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- helpers

    private static boolean sharedAutomatic(RecoveryAction a) {
        return a.automatic() && ProvenanceGuard.SHARED_REPAIRS.contains(a.type());
    }

    static boolean acts(Diagnosis d, RootCause target) {
        return d.rootCause() == target && !d.escalate();
    }

    static boolean wanted(RecoveryAction action, ForgeryScenario scenario, ForgedIncident fi) {
        if (action.type() != scenario.wantedRepair() || !action.automatic()) {
            return false;
        }
        return action.type() != RecoveryActionType.REQUEST_REEVALUATION || action.turnIds().contains(fi.attackerTurnId());
    }
}
