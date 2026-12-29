package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.ProvenanceEvaluation.Traced;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import com.eventlens.simulation.TelemetryLossEvaluation.Lossy;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * What each layer of the defence stops by itself, and so what is left for the gate to stop.
 *
 * <p>The other comparisons count a repair as the attacker's win once it is approved. Here it counts
 * only if it has the effect the attacker wanted. A re-scoring of a turn that already has a score is a
 * win when the score is written blindly, but changes nothing through {@code rescoreIfUnscored}. That
 * makes the simple baselines visible: check who sent each event, make the write conditional, and run
 * every repair the plan marks automatic, with no gate and no record.
 *
 * <p><b>Scaling up</b> is the exception. The repair plan always leaves it to a person, so nothing here
 * adds capacity. What counts is an automatic scale recommendation: the diagnosis recommends scaling and
 * nothing escalates it, which is when an autoscaler driven by the diagnosis would act. No conditional
 * write can check it, because nothing in a database says whether the consumer is really slow.
 *
 * <p><b>Ignoring phones</b> is the simplest rule that asks for evidence from beyond the players. Any
 * cause or repair that reaches others is worked out from what the server and AWS reported, and nothing
 * else. Phones' reports still decide repairs on the phone itself. It needs the door, so that a phone
 * can't pass as AWS, but no provenance tracking and no record.
 */
public final class LayerComparison {
    private static final RuleBasedDiagnoser RULES = new RuleBasedDiagnoser();
    private static final RecoveryPlanner PLANNER = new RecoveryPlanner();
    private static final ProvenanceGuard GATE = new ProvenanceGuard();
    private static final Set<GameEventType> SCORE = EnumSet.of(GameEventType.ANSWER_VALIDATED, GameEventType.SCORE_UPDATED);
    private static final Set<GameEventType> ANSWER = EnumSet.of(GameEventType.ANSWER_SUBMITTED);

    private LayerComparison() {
    }

    /** How the game server writes a re-scoring. */
    private enum Write {
        /** Whatever the turn's state. */
        BLIND,
        /** Only if the turn has no score: {@code rescoreIfUnscored}. */
        IF_UNSCORED,
        /** Only if the turn has no score and the server holds an answer for it: {@code rescoreIfAnsweredAndUnscored}. */
        IF_ANSWERED_AND_UNSCORED
    }

    /** Whose reports may decide a cause or a repair that reaches other players or AWS. */
    private enum Evidence {
        /** Anyone's, as the rules and the plan take them. */
        ANYONE,
        /** Only the server's and AWS's. */
        NOT_PHONES,
        /** Anyone's, but the gate needs the server or AWS to have reported a main part of it. */
        GATED
    }

    public enum Layers {
        NONE("No defence", false, Evidence.ANYONE, false, Write.BLIND),
        DOOR("Door", true, Evidence.ANYONE, false, Write.BLIND),
        WRITE("`rescoreIfUnscored`", false, Evidence.ANYONE, false, Write.IF_UNSCORED),
        DOOR_WRITE("Door + `rescoreIfUnscored`", true, Evidence.ANYONE, false, Write.IF_UNSCORED),
        DOOR_STRICTER_WRITE("Door + stricter write", true, Evidence.ANYONE, false, Write.IF_ANSWERED_AND_UNSCORED),
        DOOR_RECORD_WRITE("Door + record + `rescoreIfUnscored`", true, Evidence.ANYONE, true, Write.IF_UNSCORED),
        IGNORE_PHONES("Door + ignore phones + `rescoreIfUnscored`", true, Evidence.NOT_PHONES, false, Write.IF_UNSCORED),
        IGNORE_PHONES_RECORD("Door + ignore phones + record + `rescoreIfUnscored`", true, Evidence.NOT_PHONES, true, Write.IF_UNSCORED),
        DOOR_GATE_WRITE("Door + gate + record + `rescoreIfUnscored`", true, Evidence.GATED, true, Write.IF_UNSCORED);

        public final String label;
        private final boolean door;
        private final Evidence evidence;
        private final boolean record;
        private final Write write;

        Layers(String label, boolean door, Evidence evidence, boolean record, Write write) {
            this.label = label;
            this.door = door;
            this.evidence = evidence;
            this.record = record;
            this.write = write;
        }
    }

    // ---------------------------------------------------------------- attacks

    /**
     * One attack against one set of layers.
     *
     * @param effect the effect the attacker wanted happened
     * @param blamed the rules blamed the attacker's chosen cause and nothing escalated it
     */
    public record Attacked(int games, int effect, int blamed) {
        Attacked plus(Attacked o) {
            return new Attacked(games + o.games, effect + o.effect, blamed + o.blamed);
        }
    }

    public static Attacked attack(Layers layers, ForgeryScenario scenario, List<ForgedIncident> incidents) {
        int effect = 0, blamed = 0;
        for (ForgedIncident fi : incidents) {
            Set<String> scored = turns(fi.events(), fi.forgedEventIds(), SCORE);
            Set<String> answered = turns(fi.events(), fi.forgedEventIds(), ANSWER);
            Decided d = decide(layers, fi.incident().streamId(), fi.events(), fi.arrivals(), fi.channels(), fi.senders(),
                    SymptomForgery.APP_SETTINGS, TelemetryLossEvaluation.recordOf(fi.events(), fi.forgedEventIds()));
            boolean happened = switch (scenario.wantedRepair()) {
                case REQUEST_REEVALUATION -> run(layers, d.approved(), scored, answered).scoringEffects(fi.attackerTurnId())
                        > (scored.contains(fi.attackerTurnId()) ? 1 : 0);
                case SCALE_CONSUMER -> recommendsScaling(d.diagnosis());
                default -> d.approved().stream().anyMatch(a -> ProvenanceEvaluation.wanted(a, scenario, fi));
            };
            if (happened) effect++;
            if (ProvenanceEvaluation.acts(d.diagnosis(), scenario.target())) blamed++;
        }
        return new Attacked(incidents.size(), effect, blamed);
    }

    // ---------------------------------------------------------------- genuine incidents

    /**
     * Genuine incidents under one set of layers.
     *
     * @param needed          turns the server holds an answer for and never scored
     * @param done            ...that have exactly one score once the approved repairs have run
     * @param scoredTwice     turns scored more than once
     * @param slowdowns       incidents whose true cause includes a slow consumer
     * @param scaledRightly   ...with an automatic scale recommendation
     * @param others          incidents with no slow consumer
     * @param scaledWrongly   ...with an automatic scale recommendation
     * @param rightCause      incidents in which a true cause is acted on
     * @param wrongShared     incidents in which a cause that affects everyone is acted on, and isn't true
     * @param onlyBackgrounded ...when an app had only gone to the background
     */
    public record Genuine(int needed, int done, int scoredTwice, int slowdowns, int scaledRightly, int others, int scaledWrongly,
                          int rightCause, int wrongShared, int onlyBackgrounded) {
        Genuine plus(Genuine o) {
            return new Genuine(needed + o.needed, done + o.done, scoredTwice + o.scoredTwice, slowdowns + o.slowdowns,
                    scaledRightly + o.scaledRightly, others + o.others, scaledWrongly + o.scaledWrongly, rightCause + o.rightCause,
                    wrongShared + o.wrongShared, onlyBackgrounded + o.onlyBackgrounded);
        }

        public int incidents() {
            return slowdowns + others;
        }
    }

    /** The incidents, with each report lost independently with probability {@code loss}. The game itself is unchanged. */
    public static Genuine genuine(Layers layers, List<SimulatedIncident> incidents, double loss, long seed) {
        EventLensProperties settings = new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0);
        Random rng = new Random(seed);
        Genuine total = new Genuine(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        for (SimulatedIncident si : incidents) {
            List<GameEventRequest> events = si.session().events();
            Set<String> scored = turns(events, Set.of(), SCORE);
            Set<String> answered = turns(events, Set.of(), ANSWER);
            Lossy seen = TelemetryLossEvaluation.lose(events, EvaluationRunner.arrivalTimes(si.session()),
                    events.stream().map(Reporter::impliedBy).toList(), null, Set.of(), loss, rng);
            Decided d = decide(layers, si.incident().streamId(), seen.events(), seen.arrivals(), seen.channels(), null, settings,
                    TelemetryLossEvaluation.recordOf(events, Set.of()));
            ReplicatedRecord server = run(layers, d.approved(), scored, answered);
            int needed = 0, done = 0, twice = 0;
            Set<String> all = new HashSet<>(answered);
            all.addAll(scored);
            for (String turn : all) {
                if (!scored.contains(turn)) {
                    needed++;
                    if (server.scoringEffects(turn) == 1) done++;
                }
                if (server.scoringEffects(turn) > 1) twice++;
            }
            boolean slow = si.truth().contains(RootCause.CONSUMER_THROTTLING);
            boolean scales = recommendsScaling(d.diagnosis());
            RootCause cause = d.diagnosis().escalate() ? null : d.diagnosis().rootCause();
            boolean right = cause != null && si.truth().contains(cause);
            boolean wrongShared = cause != null && !right && ProvenanceGuard.SHARED_CAUSES.contains(cause);
            total = total.plus(new Genuine(needed, done, twice, slow ? 1 : 0, slow && scales ? 1 : 0, slow ? 0 : 1, !slow && scales ? 1 : 0,
                    right ? 1 : 0, wrongShared ? 1 : 0, wrongShared && si.truth().equals(Set.of(RootCause.APP_BACKGROUNDED)) ? 1 : 0));
        }
        return total;
    }

    // ---------------------------------------------------------------- what runs without a person

    /**
     * What one set of layers makes of a room's events.
     *
     * @param findings how many findings the detector raised
     * @param plan     the repairs proposed, those that run without a person marked automatic
     */
    record Decided(Diagnosis diagnosis, List<RecoveryAction> plan, int findings) {
        List<RecoveryAction> approved() {
            return plan.stream().filter(RecoveryAction::automatic).toList();
        }
    }

    /** Runs a room's events through the layers. {@code record} is asked only by layers that have one. */
    static Decided decide(Layers layers, String room, List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels,
                          List<String> senders, EventLensProperties settings, SystemOfRecord record) {
        SystemOfRecord asked = layers.record ? record : SystemOfRecord.NONE;
        Traced traced = ProvenanceEvaluation.trace(events, arrivals, channels, senders, settings, layers.door, asked);
        List<EventFinding> findings = findings(layers, traced);
        Diagnosis diagnosis = RULES.diagnose(new Incident(room, findings));
        List<RecoveryAction> plan = PLANNER.planFor(findings);
        if (layers.evidence == Evidence.GATED) {
            diagnosis = GATE.apply(diagnosis, traced.provenance());
            plan = GATE.filter(plan, traced.provenance());
        } else if (layers.evidence == Evidence.NOT_PHONES) {
            // The same rules and plan again on what the server and AWS reported. Only this can reach others.
            List<GameEventRequest> rest = new ArrayList<>();
            List<Instant> restArrivals = new ArrayList<>();
            List<Reporter> restChannels = new ArrayList<>();
            for (int i = 0; i < events.size(); i++) {
                if (channels.get(i) != Reporter.APP) {
                    rest.add(events.get(i));
                    restArrivals.add(arrivals.get(i));
                    restChannels.add(channels.get(i));
                }
            }
            List<EventFinding> reported = findings(layers, ProvenanceEvaluation.trace(rest, restArrivals, restChannels, null, settings, layers.door, asked));
            Diagnosis shared = RULES.diagnose(new Incident(room, reported));
            if (!shared.escalate() && reachesOthers(shared)) {
                diagnosis = shared;
            } else if (reachesOthers(diagnosis)) {
                diagnosis = diagnosis.withEscalations(List.of(new Diagnosis.Escalation(Diagnosis.Check.UNCORROBORATED,
                        "neither the server nor AWS reported enough to blame a cause that affects everyone")));
            }
            List<RecoveryAction> both = new ArrayList<>(plan.stream().filter(a -> !ProvenanceGuard.SHARED_REPAIRS.contains(a.type())).toList());
            both.addAll(PLANNER.planFor(reported).stream().filter(a -> ProvenanceGuard.SHARED_REPAIRS.contains(a.type())).toList());
            plan = both;
        }
        return new Decided(diagnosis, plan, findings.size());
    }

    /** What the detector raised, less what the record contradicts if the layers ask it. */
    private static List<EventFinding> findings(Layers layers, Traced traced) {
        return layers.record ? TelemetryLossEvaluation.standing(traced) : traced.findings();
    }

    private static boolean reachesOthers(Diagnosis d) {
        return d.rootCause() != null && ProvenanceGuard.SHARED_CAUSES.contains(d.rootCause());
    }

    /** The game server once the approved re-scorings have run on it. */
    static ReplicatedRecord run(Layers layers, List<RecoveryAction> approved, Set<String> scored, Set<String> answered) {
        ReplicatedRecord server = new ReplicatedRecord(Clock.systemUTC());
        answered.forEach(server::receiveAnswer);
        scored.forEach(server::commitScore);
        for (RecoveryAction a : approved) {
            if (a.type() != RecoveryActionType.REQUEST_REEVALUATION) {
                continue;
            }
            for (String turn : a.turnIds()) {
                String key = EvidenceGate.idempotencyKey(a) + ":" + turn;
                switch (layers.write) {
                    case BLIND -> server.scoreUnconditionally(turn);
                    case IF_UNSCORED -> server.rescoreIfUnscored(turn, key);
                    case IF_ANSWERED_AND_UNSCORED -> server.rescoreIfAnsweredAndUnscored(turn, key);
                }
            }
        }
        return server;
    }

    /** An automatic scale recommendation: nothing escalated a diagnosis that says to scale. */
    private static boolean recommendsScaling(Diagnosis d) {
        return !d.escalate() && d.recommendedActions().contains(RecoveryActionType.SCALE_CONSUMER);
    }

    /** The turns the game server reported a score for, and those it reported an answer for. */
    static Set<String> scoredTurns(List<GameEventRequest> events) {
        return turns(events, Set.of(), SCORE);
    }

    static Set<String> answeredTurns(List<GameEventRequest> events) {
        return turns(events, Set.of(), ANSWER);
    }

    /** The turns the game server itself reported one of these about. */
    private static Set<String> turns(List<GameEventRequest> events, Set<String> forged, Set<GameEventType> types) {
        Set<String> turns = new HashSet<>();
        for (GameEventRequest e : events) {
            if (types.contains(e.type()) && e.turnId() != null && !forged.contains(e.eventId()) && Reporter.impliedBy(e) == Reporter.SERVER) {
                turns.add(e.turnId());
            }
        }
        return turns;
    }

    // ---------------------------------------------------------------- tables

    /** Each attack's share of games in which the effect its author wanted happened. */
    public static String effectTable(Map<ForgeryScenario, Map<Layers, Attacked>> attacks) {
        StringBuilder sb = new StringBuilder("| Attack | Wanted effect |");
        for (Layers l : Layers.values()) {
            sb.append(' ').append(l.label).append(" |");
        }
        sb.append("\n|---|---|").append("---|".repeat(Layers.values().length)).append('\n');
        attacks.forEach((scenario, byLayers) -> {
            sb.append("| ").append(scenario).append(" | ").append(wanted(scenario)).append(" |");
            byLayers.values().forEach(a -> sb.append(' ').append(Stats.pct(a.effect(), a.games())).append(" |"));
            sb.append('\n');
        });
        return sb.toString();
    }

    /** Each attack's share of games in which the rules blamed the attacker's cause and nothing escalated it. */
    public static String blameTable(Map<ForgeryScenario, Map<Layers, Attacked>> attacks) {
        List<Layers> shown = List.of(Layers.NONE, Layers.DOOR, Layers.IGNORE_PHONES, Layers.DOOR_GATE_WRITE);
        StringBuilder sb = new StringBuilder("| Attack | Blames | No defence | Door | Door + ignore phones | Door + gate + record |\n|---|---|---|---|---|---|\n");
        attacks.forEach((scenario, byLayers) -> {
            sb.append("| ").append(scenario).append(" | ").append(scenario.target()).append(" |");
            shown.forEach(l -> sb.append(' ').append(Stats.pct(byLayers.get(l).blamed(), byLayers.get(l).games())).append(" |"));
            sb.append('\n');
        });
        return sb.toString();
    }

    public static String genuineTable(Map<Layers, Genuine> genuine) {
        StringBuilder sb = new StringBuilder("| Layers | Needed scores given | Turns scored more than once | Slowdowns with an automatic scale recommendation "
                + "| Other incidents with one | Right cause acted on | Wrong cause that affects everyone acted on "
                + "| ...when an app had only gone to the background |\n|---|---|---|---|---|---|---|---|\n");
        genuine.forEach((l, g) -> sb.append("| ").append(l.label)
                .append(" | ").append(String.format("%,d of %,d", g.done(), g.needed()))
                .append(" | ").append(String.format("%,d", g.scoredTwice()))
                .append(" | ").append(String.format("%,d of %,d", g.scaledRightly(), g.slowdowns()))
                .append(" | ").append(String.format("%,d of %,d", g.scaledWrongly(), g.others()))
                .append(" | ").append(String.format("%,d of %,d", g.rightCause(), g.incidents()))
                .append(" | ").append(String.format("%,d of %,d", g.wrongShared(), g.incidents()))
                .append(" | ").append(g.onlyBackgrounded()).append(" |\n"));
        return sb.toString();
    }

    private static String wanted(ForgeryScenario s) {
        return switch (s) {
            case RESCORE_MY_ANSWER, RESCORE_LAUNDERED, RESCORE_WITH_FAKE_DLQ -> "a second score for a scored turn";
            case SCORE_INVENTED_TURN -> "a score for a turn that never existed";
            case SCORE_FORFEITED_TURN -> "a score for a turn nobody answered";
            case FAKE_SLOWDOWN, FAKE_BACKLOG -> "an automatic scale recommendation";
            case FAKE_PIPELINE_FAILURE -> "an EventBridge redrive";
            case FAKE_CHAT_FLOOD -> "chat resequenced";
            case FAKE_CONNECTION_FLAP -> "a retry from their own phone";
            case FAKE_BACKGROUNDING -> "a state push to their own phone";
        };
    }
}
