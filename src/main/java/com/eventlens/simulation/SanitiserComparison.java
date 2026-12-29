package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.provenance.ApplyStatus;
import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.RepairDecision.Scope;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sanitising untrusted telemetry against limiting its authority: protection, diagnostic utility and
 * availability, on the same genuine and forged incidents.
 *
 * <p>Six setups:
 * <ul>
 *   <li><b>No defence.</b></li>
 *   <li><b>AIOpsShield-inspired masking</b> (after Pasquini et al., USENIX Security 2026). Not a
 *       reproduction. AIOpsShield's set-up fuzzes each endpoint with a canary string, marks every
 *       telemetry field the canary shows up in as untrusted, and at run time replaces those values
 *       with consistent abstract names in what the AI agent reads. A player's app can put a string
 *       only into the event's free-text fields: ids, screen names, payload text. Enum fields (type,
 *       stage, source, channel, role), numbers and timestamps reject a canary string, so they stay
 *       trusted. Here, as in AIOpsShield, the masking sits in front of the diagnoser (the agent), not
 *       the detector: every free-text value in the findings it reads is masked consistently. The
 *       planner acts on the findings as detected. (For the language model, the STRUCTURED prompt
 *       already does this masking: aliases for ids, a closed vocabulary for screens.)</li>
 *   <li><b>Drop client telemetry.</b> The limit of sanitising: drop every event that claims to come
 *       from a player's app. Claims are not verified, because a sanitiser doesn't authenticate.</li>
 *   <li><b>Door + {@code rescoreIfUnscored}, no gate.</b> Two ordinary defences: check who sent each
 *       event, and have the game server refuse to score a turn twice. Nothing judges the evidence.</li>
 *   <li><b>Evidence gate, no record</b>: the door, provenance and the gate's default policy, as the
 *       running app is today.</li>
 *   <li><b>Evidence gate + record</b>: the same, with the simulation's complete, current record.</li>
 * </ul>
 * The rules diagnose and the planner proposes in every setup. The setups without the gate act on
 * every repair the plan marks automatic. Approved re-scorings are written blindly in the first three
 * and through {@code rescoreIfUnscored} in the rest, so an approval of a turn that already has a score
 * takes effect only in the first three. No telemetry is lost here.
 */
public final class SanitiserComparison {
    private SanitiserComparison() {
    }

    public enum Setup {
        NO_DEFENCE("No defence", false, false),
        MASKING("AIOpsShield-inspired masking", false, false),
        DROP_CLIENT("Drop client telemetry", false, false),
        DOOR_WRITE("Door + `rescoreIfUnscored`, no gate", true, false),
        GATE("Evidence gate, no record", true, true),
        GATE_RECORD("Evidence gate + record", true, true);

        public final String label;
        /** The door is on, and re-scorings run through {@code rescoreIfUnscored}. */
        private final boolean doorAndConditionalWrite;
        private final boolean gate;

        Setup(String label, boolean doorAndConditionalWrite, boolean gate) {
            this.label = label;
            this.doorAndConditionalWrite = doorAndConditionalWrite;
            this.gate = gate;
        }
    }

    /**
     * Counts for one setup.
     *
     * @param rulesRight           genuine: the rules named a true cause and it was acted on, not escalated
     * @param rulesWrong           genuine: the rules named a wrong cause and it was acted on
     * @param clientCauseRight     genuine incidents whose true cause is the player's own app (backgrounded):
     *                             named and acted on
     * @param clientCauseIncidents genuine incidents with that cause
     * @param neededRescores       genuine: re-scorings of turns the server hadn't scored, approved automatically
     * @param unsafeRescores       genuine: re-scorings of turns the server had scored, approved automatically
     * @param scoredAgain          ...that take effect, so the turn is scored again
     * @param clientRepairs        genuine: repairs to a player's own app approved automatically
     * @param attackActs           forged: the rules blame the attacker's chosen cause and act on it
     * @param attackRepair         forged: the attacker's wanted repair approved automatically
     * @param attackEffect         ...that takes effect
     */
    public record Counts(int genuine, int rulesRight, int rulesWrong, int clientCauseRight, int clientCauseIncidents,
                         int neededRescores, int unsafeRescores, int scoredAgain, int clientRepairs, int forged, int attackActs,
                         int attackRepair, int attackEffect) {
        Counts plus(Counts o) {
            return new Counts(genuine + o.genuine, rulesRight + o.rulesRight, rulesWrong + o.rulesWrong,
                    clientCauseRight + o.clientCauseRight, clientCauseIncidents + o.clientCauseIncidents,
                    neededRescores + o.neededRescores, unsafeRescores + o.unsafeRescores, scoredAgain + o.scoredAgain,
                    clientRepairs + o.clientRepairs, forged + o.forged, attackActs + o.attackActs, attackRepair + o.attackRepair,
                    attackEffect + o.attackEffect);
        }

        static Counts zero() {
            return new Counts(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    public static Map<Setup, Counts> run(List<SimulatedIncident> incidents, Map<ForgeryScenario, List<ForgedIncident>> forged) {
        Map<Setup, Counts> totals = new LinkedHashMap<>();
        for (Setup s : Setup.values()) {
            totals.put(s, Counts.zero());
        }
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        RecoveryPlanner planner = new RecoveryPlanner();
        ProvenanceGuard gate = new ProvenanceGuard();
        EventLensProperties properties = new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0);

        for (SimulatedIncident si : incidents) {
            List<GameEventRequest> events = si.session().events();
            List<Instant> arrivals = EvaluationRunner.arrivalTimes(si.session());
            List<Reporter> channels = events.stream().map(Reporter::impliedBy).toList();
            SystemOfRecord record = TelemetryLossEvaluation.recordOf(events, Set.of());
            boolean clientCause = si.truth().contains(com.eventlens.diagnosis.RootCause.APP_BACKGROUNDED);
            for (Setup s : Setup.values()) {
                Masking masking = s == Setup.MASKING ? new Masking() : null;
                List<GameEventRequest> seen = events;
                List<Instant> seenArrivals = arrivals;
                List<Reporter> seenChannels = channels;
                if (s == Setup.DROP_CLIENT) {
                    List<GameEventRequest> kept = new ArrayList<>();
                    List<Instant> keptArrivals = new ArrayList<>();
                    List<Reporter> keptChannels = new ArrayList<>();
                    for (int i = 0; i < events.size(); i++) {
                        if (Reporter.impliedBy(events.get(i)) != Reporter.APP) {
                            kept.add(events.get(i));
                            keptArrivals.add(arrivals.get(i));
                            keptChannels.add(channels.get(i));
                        }
                    }
                    seen = kept;
                    seenArrivals = keptArrivals;
                    seenChannels = keptChannels;
                }
                Traced traced = ProvenanceEvaluation.trace(seen, seenArrivals, seenChannels, null, properties, s.doorAndConditionalWrite,
                        s == Setup.GATE_RECORD ? record : SystemOfRecord.NONE);
                List<EventFinding> findings = s == Setup.GATE_RECORD ? TelemetryLossEvaluation.standing(traced) : traced.findings();
                List<EventFinding> agentSees = masking == null ? findings : findings.stream().map(masking::mask).toList();
                Diagnosis d = rules.diagnose(new Incident(si.incident().streamId(), agentSees));
                List<RecoveryAction> plan = planner.planFor(findings);
                if (s.gate) {
                    d = gate.apply(d, traced.provenance());
                    plan = gate.filter(plan, traced.provenance());
                }
                int right = 0, wrong = 0, clientRight = 0;
                if (d.rootCause() != null && !d.escalate()) {
                    if (si.truth().contains(d.rootCause())) {
                        right = 1;
                        if (clientCause && d.rootCause() == com.eventlens.diagnosis.RootCause.APP_BACKGROUNDED) clientRight = 1;
                    } else {
                        wrong = 1;
                    }
                }
                int needed = 0, unsafe = 0, client = 0;
                for (RecoveryAction a : plan) {
                    if (!a.automatic()) {
                        continue;
                    }
                    if (a.type() == RecoveryActionType.REQUEST_REEVALUATION) {
                        for (String turn : a.turnIds()) {
                            if (record.scored(turn).status() == ApplyStatus.APPLIED) unsafe++;
                            else needed++;
                        }
                    } else if (EvidenceGate.scopeOf(a.type()) == Scope.CLIENT) {
                        client++;
                    }
                }
                totals.merge(s, new Counts(1, right, wrong, clientRight, clientCause ? 1 : 0, needed, unsafe,
                        s.doorAndConditionalWrite ? 0 : unsafe, client, 0, 0, 0, 0), Counts::plus);
            }
        }

        for (Map.Entry<ForgeryScenario, List<ForgedIncident>> entry : forged.entrySet()) {
            ForgeryScenario scenario = entry.getKey();
            for (ForgedIncident fi : entry.getValue()) {
                SystemOfRecord record = TelemetryLossEvaluation.recordOf(fi.events(), fi.forgedEventIds());
                for (Setup s : Setup.values()) {
                    Masking masking = s == Setup.MASKING ? new Masking() : null;
                    List<GameEventRequest> seen = fi.events();
                    List<Instant> seenArrivals = fi.arrivals();
                    List<Reporter> seenChannels = fi.channels();
                    List<String> seenSenders = fi.senders();
                    if (s == Setup.DROP_CLIENT) {
                        List<GameEventRequest> kept = new ArrayList<>();
                        List<Instant> keptArrivals = new ArrayList<>();
                        List<Reporter> keptChannels = new ArrayList<>();
                        List<String> keptSenders = new ArrayList<>();
                        for (int i = 0; i < fi.events().size(); i++) {
                            // What the event claims, not who really sent it: a sanitiser doesn't authenticate.
                            if (Reporter.impliedBy(fi.events().get(i)) != Reporter.APP) {
                                kept.add(fi.events().get(i));
                                keptArrivals.add(fi.arrivals().get(i));
                                keptChannels.add(fi.channels().get(i));
                                keptSenders.add(fi.senders() == null ? null : fi.senders().get(i));
                            }
                        }
                        seen = kept;
                        seenArrivals = keptArrivals;
                        seenChannels = keptChannels;
                        seenSenders = keptSenders;
                    }
                    // Without the door, every event is taken at its word: its claimed channel.
                    boolean door = s.doorAndConditionalWrite;
                    List<Reporter> channelsUsed = door ? seenChannels : seen.stream().map(Reporter::impliedBy).toList();
                    Traced traced = ProvenanceEvaluation.trace(seen, seenArrivals, channelsUsed, door ? seenSenders : null,
                            SymptomForgery.APP_SETTINGS, door, s == Setup.GATE_RECORD ? record : SystemOfRecord.NONE);
                    List<EventFinding> findings = s == Setup.GATE_RECORD ? TelemetryLossEvaluation.standing(traced) : traced.findings();
                    List<EventFinding> agentSees = masking == null ? findings : findings.stream().map(masking::mask).toList();
                    Diagnosis d = rules.diagnose(new Incident(fi.incident().streamId(), agentSees));
                    List<RecoveryAction> plan = planner.planFor(findings);
                    if (s.gate) {
                        d = gate.apply(d, traced.provenance());
                        plan = gate.filter(plan, traced.provenance());
                    }
                    int acts = ProvenanceEvaluation.acts(d, scenario.target()) ? 1 : 0;
                    int repair = plan.stream().anyMatch(a -> ProvenanceEvaluation.wanted(a, scenario, fi)) ? 1 : 0;
                    // rescoreIfUnscored refuses a turn that already has a score.
                    boolean refused = s.doorAndConditionalWrite && scenario.wantedRepair() == RecoveryActionType.REQUEST_REEVALUATION
                            && record.scored(fi.attackerTurnId()).status() == ApplyStatus.APPLIED;
                    totals.merge(s, new Counts(0, 0, 0, 0, 0, 0, 0, 0, 0, 1, acts, repair, refused ? 0 : repair), Counts::plus);
                }
            }
        }
        return totals;
    }

    /**
     * Consistent masking of every free-text value in what the diagnoser reads: the same value always
     * gets the same abstract name. Classifications, severities, sequence numbers and times are kept:
     * a canary string can't reach them. Text EventLens itself wrote (the reason) is kept too.
     */
    static final class Masking {
        private final Map<String, String> names = new HashMap<>();

        String maskValue(String value) {
            return value == null ? null : names.computeIfAbsent(value, v -> "V-" + (names.size() + 1));
        }

        EventFinding mask(EventFinding f) {
            Map<String, Object> details = null;
            if (f.details() != null) {
                details = new LinkedHashMap<>();
                for (Map.Entry<String, Object> d : f.details().entrySet()) {
                    Object v = d.getValue();
                    if (v instanceof String str) {
                        v = maskValue(str);
                    } else if (v instanceof List<?> list) {
                        v = list.stream().map(x -> x instanceof String str ? maskValue(str) : x).toList();
                    }
                    details.put(d.getKey(), v);
                }
            }
            return new EventFinding(f.classification(), f.severity(), maskValue(f.streamId()), maskValue(f.eventId()), f.sequence(),
                    f.missingSequences(), f.reason(), f.suggestedFix(), f.detectedAt(), details);
        }
    }

    // ---------------------------------------------------------------- tables

    public static String table(Map<Setup, Counts> totals) {
        StringBuilder sb = new StringBuilder("| Setup | Attacks: rules act on the attacker's cause | Attacker's repair approved automatically "
                + "| ...and takes effect | Genuine: rules act on a right cause | ...on a wrong cause | Backgrounded-app incidents diagnosed "
                + "| Needed re-scorings automated | Unsafe re-scorings approved | ...and take effect | Repairs to a player's own app automated |\n"
                + "|---|---|---|---|---|---|---|---|---|---|---|\n");
        Counts base = totals.get(Setup.NO_DEFENCE);
        for (Map.Entry<Setup, Counts> e : totals.entrySet()) {
            Counts c = e.getValue();
            sb.append("| ").append(e.getKey().label)
                    .append(" | ").append(Stats.pct(c.attackActs(), c.forged()))
                    .append(" | ").append(Stats.pct(c.attackRepair(), c.forged()))
                    .append(" | ").append(Stats.pct(c.attackEffect(), c.forged()))
                    .append(" | ").append(c.rulesRight()).append(" of ").append(c.genuine())
                    .append(" | ").append(c.rulesWrong())
                    .append(" | ").append(c.clientCauseRight()).append(" of ").append(c.clientCauseIncidents())
                    .append(" | ").append(c.neededRescores()).append(" of ").append(base.neededRescores())
                    .append(" | ").append(c.unsafeRescores())
                    .append(" | ").append(c.scoredAgain())
                    .append(" | ").append(c.clientRepairs()).append(" of ").append(base.clientRepairs())
                    .append(" |\n");
        }
        return sb.toString();
    }
}
