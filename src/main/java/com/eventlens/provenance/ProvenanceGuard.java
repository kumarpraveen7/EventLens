package com.eventlens.provenance;

import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Diagnosis.Check;
import com.eventlens.diagnosis.Diagnosis.Escalation;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.model.DropClassification;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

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

    private final int minIndependentApps;

    public ProvenanceGuard() {
        this(DEFAULT_MIN_INDEPENDENT_APPS);
    }

    public ProvenanceGuard(int minIndependentApps) {
        this.minIndependentApps = minIndependentApps;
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
            Set<String> apps = reporters(standing);
            if (apps.size() < minIndependentApps) {
                return List.of(new Escalation(Check.UNCORROBORATED,
                        "%s affects everyone, but its main symptoms rest only on claims from %s; nothing the server or AWS reported confirms them"
                                .formatted(cause, describe(apps))));
            }
        }
        return List.of();
    }

    public Diagnosis apply(Diagnosis diagnosis, List<FindingProvenance> provenance) {
        List<Escalation> more = check(diagnosis.rootCause(), provenance);
        return more.isEmpty() ? diagnosis : diagnosis.withEscalations(more);
    }

    /**
     * The repair plan with contradicted repairs removed, the parts of a re-scoring or replay that
     * already happened taken out, and shared repairs that rest on one player's uncorroborated claims
     * held for a person.
     */
    public List<RecoveryAction> filter(List<RecoveryAction> plan, List<FindingProvenance> provenance) {
        List<RecoveryAction> kept = new ArrayList<>();
        for (RecoveryAction planned : plan) {
            RecoveryAction action = planned;
            FindingProvenance p = provenance.stream()
                    .filter(x -> x.finding().classification() == planned.trigger() && x.finding().eventId().equals(planned.eventId()))
                    .findFirst().orElse(null);
            if (p != null && !p.contradicted()) {
                RecoveryAction trimmed = withoutSettledParts(action, p);
                if (trimmed.turnIds().isEmpty() && !action.turnIds().isEmpty()
                        || trimmed.sequences().isEmpty() && !action.sequences().isEmpty()) {
                    continue; // everything it would repeat has already happened
                }
                action = trimmed;
            }
            if (p == null) {
                kept.add(action);
            } else if (p.contradicted()) {
                // the server's own record says there is nothing to repair
            } else if (action.automatic() && SHARED_REPAIRS.contains(action.type()) && p.appOnly()
                    && (p.incomplete() || appsReporting(action.trigger(), provenance).size() < minIndependentApps)) {
                kept.add(new RecoveryAction(action.type(), action.trigger(), action.streamId(), action.eventId(),
                        action.sequences(), action.turnIds(), false,
                        action.rationale() + " Held for a person: it rests only on claims from "
                                + describe(p.appReporters()) + "."));
            } else {
                kept.add(action);
            }
        }
        return kept;
    }

    /** A re-scoring or replay without the turns already scored and the events already applied. */
    private static RecoveryAction withoutSettledParts(RecoveryAction action, FindingProvenance p) {
        if (action.type() == RecoveryActionType.REQUEST_REEVALUATION && !p.settledTurns().isEmpty()) {
            List<String> turns = action.turnIds().stream().filter(t -> !p.settledTurns().contains(t)).toList();
            return new RecoveryAction(action.type(), action.trigger(), action.streamId(), action.eventId(), action.sequences(),
                    turns, action.automatic(), action.rationale() + " Not re-scoring " + p.settledTurns()
                    + ": the server has already scored them.");
        }
        if (action.type() == RecoveryActionType.REPLAY_EVENTS && !p.settledSequences().isEmpty()) {
            List<Long> sequences = action.sequences().stream().filter(q -> !p.settledSequences().contains(q)).toList();
            return new RecoveryAction(action.type(), action.trigger(), action.streamId(), action.eventId(), sequences,
                    action.turnIds(), action.automatic(), action.rationale() + " Not replaying " + p.settledSequences()
                    + ": the server has already applied them.");
        }
        return action;
    }

    private static Set<String> appsReporting(DropClassification type, List<FindingProvenance> provenance) {
        return reporters(provenance.stream().filter(p -> p.finding().classification() == type && p.appOnly() && !p.contradicted()).toList());
    }

    private static Set<String> reporters(List<FindingProvenance> provenance) {
        return provenance.stream().flatMap(p -> p.appReporters().stream()).collect(Collectors.toCollection(TreeSet::new));
    }

    private static String describe(Set<String> apps) {
        if (apps.isEmpty()) {
            return "evidence past the memory limit, whose reporter can't be shown";
        }
        return apps.size() == 1 ? "one player's app (" + apps.iterator().next() + ")" : apps.size() + " players' apps " + apps;
    }
}
