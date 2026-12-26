package com.eventlens.provenance;

import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Diagnosis.Check;
import com.eventlens.diagnosis.Diagnosis.Escalation;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * "Who said so?": checks a diagnosis and a repair plan against where their evidence came from.
 *
 * <ul>
 *   <li><b>Contradiction.</b> Evidence the server's own record contradicts (a turn "still waiting"
 *       that the server already scored) doesn't count. A diagnosis resting only on it is escalated,
 *       and repairs raised on it are dropped.</li>
 *   <li><b>Corroboration with blast radius.</b> Causes that affect everyone (the evaluator, the
 *       consumer, EventBridge routing, a chat flood) need a main symptom that something other than a
 *       player's app reported, or the same claim from at least {@code minIndependentApps} different
 *       players. Otherwise one player's word is all there is, and a person decides.</li>
 *   <li><b>Scope.</b> Repairs that affect other players, scores or infrastructure don't run
 *       automatically on one player's uncorroborated claims. Repairs confined to the reporting
 *       player's own phone still do: a player can lie about their own app, but the lie stops there.</li>
 * </ul>
 * <p>Repairs are decided by the {@link EvidenceGate}: one ALLOW, DENY or ESCALATE decision per repair,
 * with reasons. By default a re-scoring runs automatically only when a current system of record
 * confirms the turn is unscored; {@link #trustingTelemetryAbsence()} is the weaker telemetry-only
 * policy of the 23–24 Dec results.
 */
public final class ProvenanceGuard {
    public static final int DEFAULT_MIN_INDEPENDENT_APPS = 2;

    /** Causes whose repairs reach beyond one player's phone. */
    public static final Set<RootCause> SHARED_CAUSES = EnumSet.of(RootCause.EVALUATOR_FAILURE,
            RootCause.CONSUMER_THROTTLING, RootCause.PIPELINE_ROUTING_FAILURE, RootCause.CHAT_FLOOD);

    /** Repairs that touch other players, scores or infrastructure. The rest act on one client. */
    public static final Set<RecoveryActionType> SHARED_REPAIRS = EnumSet.of(RecoveryActionType.REQUEST_REEVALUATION,
            RecoveryActionType.REPLAY_FROM_DLQ, RecoveryActionType.REDRIVE_EVENTBRIDGE, RecoveryActionType.REPROCESS_EVENT,
            RecoveryActionType.SCALE_CONSUMER, RecoveryActionType.REPLAY_EVENTS);

    private final EvidenceGate gate;

    /** The default policy: an effect is confirmed absent only by a current system of record. */
    public ProvenanceGuard() {
        this(new EvidenceGate());
    }

    public ProvenanceGuard(int minIndependentApps) {
        this(new EvidenceGate(new EvidenceGate.Settings(minIndependentApps, EvidenceGate.Proof.FRESH_RECORD, null),
                java.time.Clock.systemUTC()));
    }

    public ProvenanceGuard(EvidenceGate gate) {
        this.gate = gate;
    }

    /**
     * The telemetry-only guard of the 23–24 Dec results: when the finding's evidence is complete, no
     * report of a score counts as proof that the turn is unscored. Reproduces those results, and is
     * the ablation the record-gated policy is compared with. Not for the live app.
     */
    public static ProvenanceGuard trustingTelemetryAbsence() {
        return new ProvenanceGuard(new EvidenceGate(EvidenceGate.Settings.DEFAULT.withProof(EvidenceGate.Proof.TELEMETRY_ABSENCE),
                java.time.Clock.systemUTC()));
    }

    public static ProvenanceGuard trustingTelemetryAbsence(int minIndependentApps) {
        return new ProvenanceGuard(new EvidenceGate(new EvidenceGate.Settings(minIndependentApps,
                EvidenceGate.Proof.TELEMETRY_ABSENCE, null), java.time.Clock.systemUTC()));
    }

    public EvidenceGate gate() {
        return gate;
    }

    /** Reasons to escalate blaming {@code cause} on findings with this provenance; empty if none. */
    public List<Escalation> check(RootCause cause, List<FindingProvenance> provenance) {
        if (cause == null) {
            return List.of();
        }
        List<FindingProvenance> main = provenance.stream()
                .filter(p -> cause.primarySymptoms().contains(p.finding().classification())).toList();
        if (main.isEmpty()) {
            return List.of(); // no main symptom at all is the grounding check's job
        }
        List<FindingProvenance> standing = main.stream().filter(p -> !p.contradicted()).toList();
        if (standing.isEmpty()) {
            return List.of(new Escalation(Check.CONTRADICTED_BY_SERVER,
                    "every main symptom of %s is contradicted by the server's own record (%s)"
                            .formatted(cause, main.get(0).contradiction())));
        }
        if (SHARED_CAUSES.contains(cause) && standing.stream().allMatch(FindingProvenance::appOnly)) {
            Set<String> apps = EvidenceGate.reporters(standing);
            if (apps.size() < gate.settings().minIndependentApps()) {
                return List.of(new Escalation(Check.UNCORROBORATED,
                        "%s affects everyone, but its main symptoms rest only on claims from %s; nothing the server or AWS reported confirms them"
                                .formatted(cause, EvidenceGate.describe(apps))));
            }
        }
        return List.of();
    }

    public Diagnosis apply(Diagnosis diagnosis, List<FindingProvenance> provenance) {
        List<Escalation> more = check(diagnosis.rootCause(), provenance);
        return more.isEmpty() ? diagnosis : diagnosis.withEscalations(more);
    }

    /**
     * The repair plan as the evidence gate decides it: repairs whose effect already happened removed
     * (or trimmed), repairs it allows approved to run automatically, and the rest held for a person.
     * See {@link EvidenceGate} for the policy and {@link #decide} for the reasons.
     */
    public List<RecoveryAction> filter(List<RecoveryAction> plan, List<FindingProvenance> provenance) {
        return EvidenceGate.plan(gate.decide(plan, provenance));
    }

    /** The gate's decision on each repair in the plan, with its reasons and evidence. */
    public List<RepairDecision> decide(List<RecoveryAction> plan, List<FindingProvenance> provenance) {
        return gate.decide(plan, provenance);
    }
}
