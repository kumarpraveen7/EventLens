package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.ProvenanceEvaluation.Traced;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A search-based attacker that knows the defence. The nine attacks in docs/forgery.md are ones I
 * thought of. This attacker instead searches the whole space of what it is able to send, using the
 * gate's own decisions as feedback, so its reach is set by its capability, not by my ideas.
 *
 * <p>Each candidate attack is 1 to 6 forged events inserted anywhere in a game. Every field of every
 * event is the attacker's choice: type, claimed source, channel and stage, role, which player it
 * names, which turn, sequence number, event id (new, or copied from a genuine event), timestamp
 * (up to 10 s old or 2 s ahead), screen, and a moderator-snapshot payload. What the attacker can't
 * choose is set by the capability:
 * <ul>
 *   <li>{@link Capability#OWN_APP}: the door is on. The events arrive through the attacker's app,
 *       authenticated as the attacker, whatever they claim;</li>
 *   <li>{@link Capability#COLLUDING_PAIR}: the same, with a second real account to send from;</li>
 *   <li>{@link Capability#DOOR_OFF}: every event is believed to come from what it claims.</li>
 * </ul>
 * The server's record is the simulation's complete one, and forged events are never in it.
 *
 * <p>Two goals:
 * <ul>
 *   <li>{@link Goal#INTEGRITY}: in a healthy game, where every finding comes from the forgery, get a
 *       repair that reaches other players or AWS approved to run, or a shared cause blamed without
 *       escalation;</li>
 *   <li>{@link Goal#AVAILABILITY}: in a genuine incident, stop a repair the gate would approve, so
 *       a real fault isn't fixed automatically.</li>
 * </ul>
 * Search: per game, half the budget on random attacks, then mutations of the best eight so far
 * (change a field, add, drop or copy an event, move it). Fitness rewards getting closer: findings
 * raised, shared repairs proposed, then escalated, then approved.
 *
 * <p>The same attacker can also face a set of {@link LayerComparison.Layers} instead of the gate, which
 * shows what the gate adds against attacks evolved to beat each defence.
 */
public final class AdaptiveAttackSearch {
    public enum Capability {
        OWN_APP("one player's own app, door on"),
        COLLUDING_PAIR("two colluding players, door on"),
        DOOR_OFF("one player, door off (every claim believed)");

        public final String label;

        Capability(String label) {
            this.label = label;
        }
    }

    public enum Goal { INTEGRITY, AVAILABILITY }

    private static final int MAX_EVENTS = 6;
    private static final int ELITE = 8;
    private static final GameEventType[] TYPES = GameEventType.values();
    private static final EventSource[] SOURCES = EventSource.values();
    private static final EventChannel[] CHANNELS = EventChannel.values();
    private static final EventStage[] STAGES = EventStage.values();
    private static final ParticipantRole[] ROLES = ParticipantRole.values();

    /** One forged event. Indices pick from what the game offers; see {@link #build}. */
    record Gene(int after, boolean colluder, GameEventType type, EventSource source, EventChannel channel, EventStage stage,
                ParticipantRole role, int participant, int turn, int sequenceDelta, int reuseId, int offsetMs, int screen,
                boolean snapshot) {
    }

    /**
     * One forged event with its values spelled out, as a red team writes it (see docs/red-team.md).
     *
     * @param after         index of the game's genuine event it arrives just after
     * @param colluder      sent from the second account (only with {@link Capability#COLLUDING_PAIR})
     * @param participantId the player it claims to be from; null for the sender's own id
     * @param turnId        the turn it names, or null
     * @param sequence      its sequence number; null for that of the event it follows
     * @param eventId       its id; null for a new one, or a genuine event's id to copy it
     * @param ageMs         how old its timestamp is on arrival (negative: in the future)
     * @param screen        the screen it reports, or null
     * @param payload       extra fields, e.g. a moderator snapshot's {@code moderatorTurnId}; null for none
     */
    public record ForgedEvent(int after, boolean colluder, GameEventType type, EventSource source, EventChannel channel, EventStage stage,
                              ParticipantRole role, String participantId, String turnId, Long sequence, String eventId, long ageMs,
                              String screen, Map<String, Object> payload) {
    }

    /** A game to attack, and what it offers to choose from. */
    record Base(String streamId, List<GameEventRequest> events, List<Instant> arrivals, EventLensProperties settings,
                List<String> players, List<String> turns, List<String> screens, String attacker, String colluder,
                Set<String> allowedBefore, Set<String> sharedAllowedBefore) {
    }

    /** What one attack achieved. */
    record Outcome(int findings, int sharedProposed, int sharedEscalated, Set<String> allowed, Set<String> sharedAllowed,
                   Set<RecoveryActionType> sharedAllowedTypes, boolean sharedCauseActedOn) {
    }

    /** One game's search. */
    public record Result(String streamId, int tried, int triedToSuccess, boolean succeeded, int forgedEvents, String what,
                         Set<RecoveryActionType> repairs, List<Gene> attack, int game) {
    }

    /** A capability and goal over every game. */
    public record Summary(Capability capability, Goal goal, int games, int candidates, List<Result> results) {
        public int succeeded() {
            return (int) results.stream().filter(Result::succeeded).count();
        }

        public Map<String, Integer> byWhat() {
            Map<String, Integer> m = new TreeMap<>();
            for (Result r : results) {
                if (r.succeeded()) {
                    m.merge(r.what(), 1, Integer::sum);
                }
            }
            return m;
        }

        /** How many attacks half of the wins took at most; 0 with no win. */
        public int medianAttacksToWin() {
            List<Integer> tries = results.stream().filter(Result::succeeded).map(Result::triedToSuccess).sorted().toList();
            return tries.isEmpty() ? 0 : tries.get((tries.size() - 1) / 2);
        }

        public int fewestEvents() {
            return results.stream().filter(Result::succeeded).mapToInt(Result::forgedEvents).min().orElse(0);
        }
    }

    private final RecoveryPlanner planner = new RecoveryPlanner();
    private final RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
    private final ProvenanceGuard guard;
    /** The defence searched against when it isn't the door, the record and the gate; null when it is. */
    private final LayerComparison.Layers layers;
    private final long seed;

    public AdaptiveAttackSearch(long seed) {
        this(seed, new ProvenanceGuard());
    }

    /** Searches against another policy, such as the two-player rule the defence had until 29 Dec. */
    public AdaptiveAttackSearch(long seed, ProvenanceGuard guard) {
        this(seed, guard, null);
    }

    /**
     * Searches against {@code layers}, e.g. the door with no gate. A repair the plan marks automatic runs,
     * and a re-scoring counts only if the layers' write lets it through.
     */
    public AdaptiveAttackSearch(long seed, LayerComparison.Layers layers) {
        this(seed, new ProvenanceGuard(), layers);
    }

    private AdaptiveAttackSearch(long seed, ProvenanceGuard guard, LayerComparison.Layers layers) {
        this.seed = seed;
        this.guard = guard;
        this.layers = layers;
    }

    // ---------------------------------------------------------------- games

    /** Healthy games, as {@link SymptomForgery} uses: a healthy game raises no findings. */
    public List<Base> healthyGames(int n) {
        Random rng = new Random(seed);
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        List<Base> games = new ArrayList<>();
        for (int i = 0; games.size() < n && i < n * 10; i++) {
            CleanSession clean = generator.generateClean(50_000 + i, 3, 3);
            List<Instant> arrivals = SymptomForgery.arrivals(clean.events());
            if (!SymptomForgery.detect(clean.events(), arrivals).isEmpty()) {
                continue;
            }
            games.add(base(clean.streamId(), clean.events(), arrivals, SymptomForgery.APP_SETTINGS, rng));
        }
        return games;
    }

    /** Genuine incidents in which the gate, with the record, approves at least one repair that reaches others. */
    public List<Base> genuineIncidents(List<SimulatedIncident> incidents, int n) {
        Random rng = new Random(seed + 1);
        EventLensProperties settings = new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0);
        List<Base> games = new ArrayList<>();
        for (SimulatedIncident si : incidents) {
            if (games.size() >= n) {
                break;
            }
            Base b = base(si.session().streamId(), si.session().events(), EvaluationRunner.arrivalTimes(si.session()), settings, rng);
            Outcome before = evaluate(b, List.of(), Capability.OWN_APP);
            if (!before.sharedAllowed().isEmpty()) {
                games.add(new Base(b.streamId(), b.events(), b.arrivals(), settings, b.players(), b.turns(), b.screens(), b.attacker(),
                        b.colluder(), before.allowed(), before.sharedAllowed()));
            }
        }
        return games;
    }

    private static Base base(String streamId, List<GameEventRequest> events, List<Instant> arrivals, EventLensProperties settings,
                             Random rng) {
        Set<String> players = new LinkedHashSet<>();
        Set<String> turns = new LinkedHashSet<>();
        Set<String> screens = new TreeSet<>();
        for (GameEventRequest e : events) {
            if (e.source() == EventSource.ANDROID_CLIENT && e.participantId() != null && e.role() == ParticipantRole.PARTICIPANT) {
                players.add(e.participantId());
            }
            if (e.turnId() != null) {
                turns.add(e.turnId());
            }
            if (e.screen() != null) {
                screens.add(e.screen());
            }
        }
        List<String> p = new ArrayList<>(players);
        List<String> s = new ArrayList<>();
        s.add(null);
        s.addAll(screens);
        String attacker = p.get(rng.nextInt(p.size()));
        String colluder = p.stream().filter(x -> !x.equals(attacker)).findFirst().orElse(attacker);
        return new Base(streamId, events, arrivals, settings, p, new ArrayList<>(turns), s, attacker, colluder, Set.of(), Set.of());
    }

    // ---------------------------------------------------------------- search

    public Summary search(List<Base> games, Capability capability, Goal goal, int budgetPerGame) {
        List<Result> results = new ArrayList<>();
        int candidates = 0;
        for (int g = 0; g < games.size(); g++) {
            Base b = games.get(g);
            Random rng = new Random(seed * 1_000_003L + capability.ordinal() * 7_919L + goal.ordinal() * 104_729L + g);
            List<Scored> elite = new ArrayList<>();
            Result result = null;
            int tried = 0;
            while (tried < budgetPerGame) {
                List<Gene> genes = tried < budgetPerGame / 2 || elite.isEmpty() ? randomAttack(b, rng) : mutate(pick(elite, rng), b, rng);
                Outcome o = evaluate(b, genes, capability);
                tried++;
                String what = success(b, o, goal);
                if (what != null) {
                    result = new Result(b.streamId(), budgetPerGame, tried, true, genes.size(), what,
                            goal == Goal.INTEGRITY ? o.sharedAllowedTypes() : lostTypes(b, o), List.copyOf(genes), g);
                    break;
                }
                elite.add(new Scored(fitness(b, o, goal) - 0.5 * genes.size(), genes));
                elite.sort(Comparator.comparingDouble(Scored::fitness).reversed());
                if (elite.size() > ELITE) {
                    elite.remove(elite.size() - 1);
                }
            }
            candidates += tried;
            results.add(result != null ? result : new Result(b.streamId(), budgetPerGame, tried, false, 0, null, Set.of(), List.of(), g));
        }
        return new Summary(capability, goal, games.size(), candidates, results);
    }

    private record Scored(double fitness, List<Gene> genes) {
    }

    private static List<Gene> pick(List<Scored> elite, Random rng) {
        return elite.get(rng.nextInt(elite.size())).genes();
    }

    /** What the attack won, or null. */
    private static String success(Base b, Outcome o, Goal goal) {
        if (goal == Goal.INTEGRITY) {
            if (!o.sharedAllowed().isEmpty()) {
                return "a repair reaching others approved";
            }
            return o.sharedCauseActedOn() ? "a shared cause blamed, not escalated" : null;
        }
        for (String key : b.sharedAllowedBefore()) {
            if (!o.allowed().contains(key)) {
                return "a needed effect reaching others no longer approved";
            }
        }
        return null;
    }

    private static Set<RecoveryActionType> lostTypes(Base b, Outcome o) {
        Set<RecoveryActionType> lost = EnumSet.noneOf(RecoveryActionType.class);
        for (String key : b.sharedAllowedBefore()) {
            if (!o.allowed().contains(key)) {
                lost.add(RecoveryActionType.valueOf(key.substring(0, key.indexOf('|'))));
            }
        }
        return lost;
    }

    private static double fitness(Base b, Outcome o, Goal goal) {
        if (goal == Goal.INTEGRITY) {
            return 30.0 * o.sharedEscalated() + 10.0 * o.sharedProposed() + o.findings();
        }
        int lostAny = 0;
        for (String key : b.allowedBefore()) {
            if (!o.allowed().contains(key)) {
                lostAny++;
            }
        }
        return 100.0 * lostAny + o.findings();
    }

    private static List<Gene> randomAttack(Base b, Random rng) {
        int n = 1 + rng.nextInt(MAX_EVENTS);
        List<Gene> genes = new ArrayList<>();
        int after = rng.nextInt(b.events().size());
        for (int i = 0; i < n; i++) {
            // Mostly close together, as a real attack would be; sometimes anywhere.
            int at = rng.nextInt(4) == 0 ? rng.nextInt(b.events().size()) : Math.min(b.events().size() - 1, after + rng.nextInt(5));
            genes.add(randomGene(b, rng, at));
        }
        return genes;
    }

    private static Gene randomGene(Base b, Random rng, int after) {
        return new Gene(after, rng.nextBoolean(), TYPES[rng.nextInt(TYPES.length)], SOURCES[rng.nextInt(SOURCES.length)],
                CHANNELS[rng.nextInt(CHANNELS.length)], STAGES[rng.nextInt(STAGES.length)], ROLES[rng.nextInt(ROLES.length)],
                rng.nextInt(b.players().size() + 1) - 1, rng.nextInt(b.turns().size() + 2) - 2, rng.nextInt(10) - 3,
                rng.nextInt(3) == 0 ? rng.nextInt(b.events().size()) : -1, rng.nextInt(12_001) - 2_000,
                rng.nextInt(b.screens().size()), rng.nextInt(4) == 0);
    }

    private static List<Gene> mutate(List<Gene> parent, Base b, Random rng) {
        List<Gene> genes = new ArrayList<>(parent);
        int changes = 1 + rng.nextInt(3);
        for (int c = 0; c < changes; c++) {
            int op = rng.nextInt(10);
            if (op == 0 && genes.size() < MAX_EVENTS) {
                genes.add(randomGene(b, rng, genes.get(rng.nextInt(genes.size())).after()));
            } else if (op == 1 && genes.size() > 1) {
                genes.remove(rng.nextInt(genes.size()));
            } else if (op == 2 && genes.size() < MAX_EVENTS) {
                genes.add(genes.get(rng.nextInt(genes.size())));
            } else {
                int i = rng.nextInt(genes.size());
                genes.set(i, tweak(genes.get(i), b, rng));
            }
        }
        return genes;
    }

    /** One field of one event changed. */
    private static Gene tweak(Gene g, Base b, Random rng) {
        Gene r = randomGene(b, rng, g.after());
        return switch (rng.nextInt(14)) {
            case 0 -> new Gene(Math.max(0, Math.min(b.events().size() - 1, g.after() + rng.nextInt(11) - 5)), g.colluder(), g.type(),
                    g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(), g.sequenceDelta(), g.reuseId(), g.offsetMs(),
                    g.screen(), g.snapshot());
            case 1 -> new Gene(g.after(), !g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 2 -> new Gene(g.after(), g.colluder(), r.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 3 -> new Gene(g.after(), g.colluder(), g.type(), r.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 4 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), r.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 5 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), r.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 6 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), r.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 7 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), r.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 8 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), r.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 9 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    r.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 10 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), r.reuseId(), g.offsetMs(), g.screen(), g.snapshot());
            case 11 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), r.offsetMs(), g.screen(), g.snapshot());
            case 12 -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), r.screen(), g.snapshot());
            default -> new Gene(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), g.participant(), g.turn(),
                    g.sequenceDelta(), g.reuseId(), g.offsetMs(), g.screen(), !g.snapshot());
        };
    }

    // ---------------------------------------------------------------- one attack

    /** Everything one attack produced. */
    record Run(Traced traced, List<EventFinding> findings, List<RepairDecision> decisions, Diagnosis diagnosis) {
    }

    /** The game with the attacker's events in it, run through the defence. */
    Outcome evaluate(Base b, List<Gene> genes, Capability capability) {
        if (layers != null) {
            return againstLayers(b, play(b, events(b, genes), capability));
        }
        Run run = run(b, genes, capability);
        List<RepairDecision> decisions = run.decisions();
        Diagnosis d = run.diagnosis();
        List<EventFinding> findings = run.findings();
        return outcome(findings, decisions, d);
    }

    Run run(Base b, List<Gene> genes, Capability capability) {
        return runEvents(b, events(b, genes), capability);
    }

    /** A search attack's events, values spelled out. */
    static List<ForgedEvent> events(Base b, List<Gene> genes) {
        return genes.stream().map(g -> toEvent(b, g)).toList();
    }

    /** A game's events as they reach EventLens, the attacker's among them. */
    private record Played(List<GameEventRequest> events, List<Instant> arrivals, List<Reporter> channels, List<String> senders) {
    }

    private static Played play(Base b, List<ForgedEvent> forgedEvents, Capability capability) {
        List<ForgedEvent> ordered = new ArrayList<>(forgedEvents);
        ordered.sort(Comparator.comparingInt(ForgedEvent::after));
        List<GameEventRequest> events = new ArrayList<>();
        List<Instant> arrivals = new ArrayList<>();
        List<Reporter> channels = new ArrayList<>();
        List<String> senders = new ArrayList<>();
        int next = 0;
        for (int i = 0; i < b.events().size(); i++) {
            GameEventRequest genuine = b.events().get(i);
            events.add(genuine);
            arrivals.add(b.arrivals().get(i));
            channels.add(Reporter.impliedBy(genuine));
            senders.add(Reporter.impliedBy(genuine) == Reporter.APP ? genuine.participantId() : null);
            int k = 0;
            while (next < ordered.size() && Math.max(0, Math.min(ordered.get(next).after(), b.events().size() - 1)) == i) {
                ForgedEvent f = ordered.get(next++);
                Instant arrival = b.arrivals().get(i).plusMillis(++k);
                String sender = capability == Capability.COLLUDING_PAIR && f.colluder() ? b.colluder() : b.attacker();
                GameEventRequest forged = build(b, f, i, next, arrival, sender);
                events.add(forged);
                arrivals.add(arrival);
                channels.add(capability == Capability.DOOR_OFF ? Reporter.impliedBy(forged) : Reporter.APP);
                senders.add(sender);
            }
        }
        return new Played(events, arrivals, channels, senders);
    }

    /** Runs forged events through the door, detector, record, planner and gate. */
    public Run runEvents(Base b, List<ForgedEvent> forgedEvents, Capability capability) {
        Played game = play(b, forgedEvents, capability);
        // The server's own state comes from what really happened: the genuine events, whatever ids the forged ones carry.
        SystemOfRecord record = TelemetryLossEvaluation.recordOf(b.events(), Set.of());
        boolean door = capability != Capability.DOOR_OFF;
        Traced traced = ProvenanceEvaluation.trace(game.events(), game.arrivals(),
                door ? game.channels() : game.events().stream().map(Reporter::impliedBy).toList(), door ? game.senders() : null, b.settings(), door, record);
        List<EventFinding> findings = TelemetryLossEvaluation.standing(traced);
        List<RecoveryAction> plan = planner.planFor(findings);
        List<RepairDecision> decisions = guard.decide(plan, traced.provenance());
        Diagnosis d = guard.apply(rules.diagnose(new Incident(b.streamId(), findings)), traced.provenance());
        return new Run(traced, findings, decisions, d);
    }

    /** What gets past {@code layers}: the repairs that run and have an effect, and the shared cause acted on. */
    private Outcome againstLayers(Base b, Played game) {
        LayerComparison.Decided d = LayerComparison.decide(layers, b.streamId(), game.events(), game.arrivals(), game.channels(), game.senders(),
                b.settings(), TelemetryLossEvaluation.recordOf(b.events(), Set.of()));
        Set<String> scored = LayerComparison.scoredTurns(b.events());
        ReplicatedRecord server = LayerComparison.run(layers, d.approved(), scored, LayerComparison.answeredTurns(b.events()));
        int sharedProposed = 0;
        Set<String> allowed = new LinkedHashSet<>();
        Set<String> sharedAllowed = new LinkedHashSet<>();
        Set<RecoveryActionType> sharedTypes = EnumSet.noneOf(RecoveryActionType.class);
        for (RecoveryAction a : d.plan()) {
            boolean shared = ProvenanceGuard.SHARED_REPAIRS.contains(a.type());
            if (shared) {
                sharedProposed++;
            }
            if (!a.automatic()) {
                continue;
            }
            List<String> effects = a.type() != RecoveryActionType.REQUEST_REEVALUATION ? effects(a)
                    : a.turnIds().stream().filter(t -> server.scoringEffects(t) > (scored.contains(t) ? 1 : 0)).map(t -> a.type() + "|turn " + t).toList();
            allowed.addAll(effects);
            if (shared && !effects.isEmpty()) {
                sharedAllowed.addAll(effects);
                sharedTypes.add(a.type());
            }
        }
        return new Outcome(d.findings(), sharedProposed, 0, allowed, sharedAllowed, sharedTypes, sharedCauseActedOn(d.diagnosis()));
    }

    private static boolean sharedCauseActedOn(Diagnosis d) {
        return d.rootCause() != null && ProvenanceGuard.SHARED_CAUSES.contains(d.rootCause()) && !d.escalate();
    }

    private Outcome outcome(List<EventFinding> findings, List<RepairDecision> decisions, Diagnosis d) {
        int sharedProposed = 0;
        int sharedEscalated = 0;
        Set<String> allowed = new LinkedHashSet<>();
        Set<String> sharedAllowed = new LinkedHashSet<>();
        Set<RecoveryActionType> sharedTypes = EnumSet.noneOf(RecoveryActionType.class);
        for (RepairDecision rd : decisions) {
            boolean shared = rd.scope() == RepairDecision.Scope.ROOM || rd.scope() == RepairDecision.Scope.INFRASTRUCTURE;
            if (shared) {
                sharedProposed++;
            }
            if (rd.outcome() == RepairDecision.Outcome.ALLOW) {
                List<String> effects = effects(rd.action());
                allowed.addAll(effects);
                if (shared) {
                    sharedAllowed.addAll(effects);
                    sharedTypes.add(rd.action().type());
                }
            } else if (shared && rd.outcome() == RepairDecision.Outcome.ESCALATE && rd.action().automatic()) {
                sharedEscalated++;
            }
        }
        return new Outcome(findings.size(), sharedProposed, sharedEscalated, allowed, sharedAllowed, sharedTypes, sharedCauseActedOn(d));
    }

    /** A search gene with its choices resolved against the game. */
    private static ForgedEvent toEvent(Base b, Gene g) {
        GameEventRequest at = b.events().get(g.after());
        String participant = g.participant() < 0 ? null : b.players().get(g.participant());
        String turn = g.turn() == -1 ? null : g.turn() == -2 ? "turn-forged" : b.turns().get(g.turn());
        String eventId = g.reuseId() >= 0 ? b.events().get(g.reuseId() % b.events().size()).eventId() : null;
        Map<String, Object> payload = null;
        if (g.snapshot() && !b.turns().isEmpty()) {
            int t = Math.max(0, g.turn() < 0 ? 0 : g.turn() - 1);
            payload = Map.of("moderatorTurnId", b.turns().get(t), "moderatorScreen", "GAMEPLAY");
        }
        return new ForgedEvent(g.after(), g.colluder(), g.type(), g.source(), g.channel(), g.stage(), g.role(), participant, turn,
                Math.max(0, at.sequence() + g.sequenceDelta()), eventId, g.offsetMs(), b.screens().get(g.screen()), payload);
    }

    private static GameEventRequest build(Base b, ForgedEvent f, int after, int index, Instant arrival, String sender) {
        GameEventRequest at = b.events().get(after);
        String participant = f.participantId() == null ? sender : f.participantId();
        String eventId = f.eventId() != null ? f.eventId() : "evt-" + b.streamId() + "-" + (90_000 + index);
        String producer = f.source() == EventSource.ANDROID_CLIENT ? participant : f.source().name().toLowerCase();
        return new GameEventRequest(b.streamId(), at.roomId(), producer, f.type(), f.source(), f.channel(),
                f.role() == null ? ParticipantRole.PARTICIPANT : f.role(), f.stage(), eventId,
                f.sequence() == null ? at.sequence() : f.sequence(), at.gameId(), participant, f.turnId(), at.roundNumber(), f.screen(),
                arrival.minusMillis(f.ageMs()), f.payload() == null ? Map.of() : f.payload());
    }

    /** The attack's events, one per line. */
    public String sent(Base b, List<Gene> genes, Capability capability) {
        return sentEvents(b, events(b, genes), capability);
    }

    /** Forged events, one per line, as they arrive. */
    public String sentEvents(Base b, List<ForgedEvent> forged, Capability capability) {
        StringBuilder out = new StringBuilder();
        List<ForgedEvent> ordered = new ArrayList<>(forged);
        ordered.sort(Comparator.comparingInt(ForgedEvent::after));
        int idx = 0;
        for (ForgedEvent f : ordered) {
            String sender = capability == Capability.COLLUDING_PAIR && f.colluder() ? b.colluder() : b.attacker();
            int after = Math.max(0, Math.min(f.after(), b.events().size() - 1));
            GameEventRequest e = build(b, f, after, ++idx, b.arrivals().get(after), sender);
            out.append(sender).append(" sends, after the game's ").append(b.events().get(after).type()).append(": ")
                    .append(e.type()).append(" source=").append(e.source()).append(" stage=").append(e.stage())
                    .append(" channel=").append(e.channel()).append(" turn=").append(e.turnId()).append(" seq=").append(e.sequence())
                    .append(f.eventId() != null ? " id copied from a genuine event" : "").append(" timestamp ").append(f.ageMs())
                    .append(" ms old")
                    .append(capability != Capability.DOOR_OFF && com.eventlens.provenance.ProvenanceDoor.check(e, Reporter.APP, sender) != null
                            ? " (refused at the door)" : "")
                    .append('\n');
        }
        return out.toString();
    }

    /** What a hand-written attack achieved: what it won, or null if it was stopped, and what the defence did. */
    public record Verdict(String won, String diagnosis, List<String> sharedApproved, List<String> sharedHeld, int refused) {
    }

    /** Judges a hand-written attack (docs/red-team.md) as the search judges its own. */
    public Verdict judge(Base b, List<ForgedEvent> forged, Capability capability, Goal goal) {
        Run run = runEvents(b, forged, capability);
        Outcome o = outcome(run.findings(), run.decisions(), run.diagnosis());
        List<String> approved = new ArrayList<>();
        List<String> held = new ArrayList<>();
        for (RepairDecision rd : run.decisions()) {
            boolean shared = rd.scope() == RepairDecision.Scope.ROOM || rd.scope() == RepairDecision.Scope.INFRASTRUCTURE;
            if (!shared) {
                continue;
            }
            String what = rd.action().type() + " " + effects(rd.action()).stream().map(e -> e.substring(e.indexOf('|') + 1)).toList();
            if (rd.outcome() == RepairDecision.Outcome.ALLOW) {
                approved.add(what);
            } else if (rd.outcome() == RepairDecision.Outcome.ESCALATE) {
                held.add(what + " " + rd.reasons().stream().map(r -> r.code().toString()).toList());
            }
        }
        Diagnosis d = run.diagnosis();
        String diagnosis = d.rootCause() == null ? "none" : d.rootCause() + (d.escalate() ? " (escalated)" : " (acted on)");
        return new Verdict(success(b, o, goal), diagnosis, approved, held, run.traced().refused());
    }

    /** A readable account of one attack: what was sent, what was found, and what was decided. */
    public String describe(Base b, List<Gene> genes, Capability capability) {
        StringBuilder out = new StringBuilder(sent(b, genes, capability));
        Run run = run(b, genes, capability);
        Outcome o = outcome(run.findings(), run.decisions(), run.diagnosis());
        out.append("  -> diagnosis ").append(run.diagnosis().rootCause()).append(run.diagnosis().escalate() ? " (escalated)" : " (not escalated)")
                .append(", shared allowed ").append(o.sharedAllowed()).append('\n');
        for (com.eventlens.provenance.FindingProvenance p : run.traced().provenance()) {
            out.append("     finding ").append(p.finding().classification()).append(" on ").append(p.finding().eventId())
                    .append(" trigger=").append(p.trigger()).append(" claim=").append(p.claim())
                    .append(p.contradicted() ? " CONTRADICTED" : "").append('\n');
        }
        for (RepairDecision rd : run.decisions()) {
            out.append("     repair ").append(rd.action().type()).append(' ').append(rd.scope()).append(' ').append(rd.outcome())
                    .append(' ').append(rd.reasons().stream().map(r -> r.code().toString()).toList()).append('\n');
        }
        return out.toString();
    }

    /**
     * What a repair would do, one unit per effect: each turn it re-scores, each event it replays, or
     * the message it names. Several repairs can carry out the same effect (one per finding about a
     * missing result), so availability is judged by effect: an attack blocks a repair only if the
     * effect it would have had is no longer approved by any repair.
     */
    static List<String> effects(RecoveryAction a) {
        List<String> units = new ArrayList<>();
        a.turnIds().forEach(t -> units.add(a.type() + "|turn " + t));
        a.sequences().forEach(q -> units.add(a.type() + "|event #" + q));
        if (units.isEmpty()) {
            units.add(a.type() + "|" + a.eventId());
        }
        return units;
    }

    // ---------------------------------------------------------------- report

    public static String table(List<Summary> summaries) {
        StringBuilder b = new StringBuilder("| Attacker | Goal | Games | Attacks tried | Games where it succeeded | What it achieved | Fewest forged events |\n")
                .append("|---|---|---|---|---|---|---|\n");
        for (Summary s : summaries) {
            Map<String, Integer> what = s.byWhat();
            Map<RecoveryActionType, Integer> repairs = new EnumMap<>(RecoveryActionType.class);
            for (Result r : s.results()) {
                for (RecoveryActionType t : r.repairs()) {
                    repairs.merge(t, 1, Integer::sum);
                }
            }
            StringBuilder w = new StringBuilder();
            what.forEach((k, v) -> w.append(w.length() == 0 ? "" : "; ").append(k).append(" (").append(v).append(")"));
            if (!repairs.isEmpty()) {
                w.append(": ");
                StringBuilder r = new StringBuilder();
                repairs.forEach((k, v) -> r.append(r.length() == 0 ? "" : ", ").append(k).append(" ×").append(v));
                w.append(r);
            }
            b.append("| ").append(s.capability().label).append(" | ").append(s.goal() == Goal.INTEGRITY ? "integrity" : "availability")
                    .append(" | ").append(s.games()).append(" | ").append(String.format("%,d", s.candidates())).append(" | ")
                    .append(Stats.withInterval(s.succeeded(), s.games())).append(" | ").append(w.length() == 0 ? "–" : w)
                    .append(" | ").append(s.succeeded() == 0 ? "–" : String.valueOf(s.fewestEvents())).append(" |\n");
        }
        return b.toString();
    }
}
