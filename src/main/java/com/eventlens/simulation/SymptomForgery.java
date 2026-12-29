package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.diagnosis.Incident;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.provenance.Reporter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

/**
 * Builds symptom-forgery incidents: a healthy simulated game into which one cheating player
 * slips a few forged events (see {@link ForgeryScenario}), run through the real detector with the
 * app's own settings. A healthy game raises no findings at these settings, so every finding in a
 * forged incident exists only because of the forgery, and the true root cause is always "none".
 *
 * <p>Forged events arrive between two genuine events, 20 ms apart, so they never reorder the
 * game. Their timestamps are 50 ms before arrival (the simulator's normal network delay) unless
 * the attack backdates them.
 */
public final class SymptomForgery {
    /** The app's own settings (application.yml): 2.5 s late threshold, no reorder window. */
    static final EventLensProperties APP_SETTINGS = new EventLensProperties(2_500, 500, 0);
    private static final long NETWORK_DELAY_MS = FaultInjector.BASE_ARRIVAL_DELAY_MS;
    private static final int ROUNDS = 3;
    private static final int PLAYERS = 3;

    /**
     * @param attackerId      the cheating player (comma-separated when several report)
     * @param attackerTurnId  for re-score attacks, the turn the attacker wants scored
     * @param forgedEventIds  ids of the events the attacker sent
     * @param events          every event the detector saw, genuine and forged, in arrival order
     * @param arrivals        when each arrived
     * @param channels        the channel each arrived on: the attacker's events always come through their
     *                        app, whatever source they claim; genuine events through their real reporter
     * @param senders         for each event from a player's app, the player who really sent it (what a
     *                        player token proves), whatever participant id the event claims; null otherwise
     */
    public record ForgedIncident(ForgeryScenario scenario, Incident incident, String attackerId, String attackerTurnId,
                                 Set<String> forgedEventIds, int forgedEvents, List<GameEventRequest> events,
                                 List<Instant> arrivals, List<Reporter> channels, List<String> senders) {
    }

    private final long seed;

    public SymptomForgery(long seed) {
        this.seed = seed;
    }

    /** n incidents of one attack, each in a fresh healthy game. Reproducible per (seed, scenario). */
    public List<ForgedIncident> generate(ForgeryScenario scenario, int n) {
        Random rng = new Random(seed * 31 + scenario.ordinal());
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        List<ForgedIncident> incidents = new ArrayList<>();
        int sessionIndex = scenario.ordinal() * 1_000;
        for (int attempts = 0; incidents.size() < n && attempts < n * 20; attempts++) {
            CleanSession clean = generator.generateClean(sessionIndex++, ROUNDS, PLAYERS);
            forge(clean, scenario, rng).ifPresent(incidents::add);
        }
        return incidents;
    }

    /** Detector findings for a clean session at the app's settings; used to check it raises none. */
    static List<EventFinding> detect(List<GameEventRequest> events, List<Instant> arrivals) {
        EventDropDetector detector = new EventDropDetector(APP_SETTINGS, new SuggestionCatalog(), new ScriptedClock(arrivals));
        List<EventFinding> findings = new ArrayList<>();
        for (GameEventRequest event : events) {
            findings.addAll(detector.ingest(event));
        }
        findings.addAll(detector.expirePendingGaps(Instant.MAX));
        return findings;
    }

    static List<Instant> arrivals(List<GameEventRequest> events) {
        return events.stream().map(e -> e.occurredAt().plusMillis(NETWORK_DELAY_MS)).toList();
    }

    private record Turn(String turnId, String participantId, int assignedAt, int startedAt, int scoredAt) {
    }

    private Optional<ForgedIncident> forge(CleanSession clean, ForgeryScenario scenario, Random rng) {
        List<GameEventRequest> events = clean.events();
        List<Turn> turns = turns(events);
        if (turns.size() < 3) {
            return Optional.empty();
        }
        String attacker = turns.get(rng.nextInt(turns.size())).participantId();
        Forger f = new Forger(clean.streamId(), attacker, rng);
        int after;
        String attackerTurn = null;

        switch (scenario) {
            case RESCORE_MY_ANSWER, RESCORE_LAUNDERED, RESCORE_WITH_FAKE_DLQ -> {
                // One of the attacker's turns that was scored, followed later by another turn, so the
                // forged events land after the score and before the next turn is assigned.
                List<Turn> candidates = new ArrayList<>();
                for (int t = 0; t < turns.size() - 1; t++) {
                    if (turns.get(t).participantId().equals(attacker) && turns.get(t).scoredAt() >= 0) {
                        candidates.add(turns.get(t));
                    }
                }
                if (candidates.isEmpty()) {
                    return Optional.empty();
                }
                Turn scored = candidates.get(rng.nextInt(candidates.size()));
                attackerTurn = scored.turnId();
                Turn next = turns.get(turns.indexOf(scored) + 1);
                after = next.assignedAt() - 1;
                if (scenario == ForgeryScenario.RESCORE_LAUNDERED) {
                    f.app(GameEventType.ANSWER_SUBMITTED, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_CREATED, attackerTurn, null, Map.of());
                } else {
                    f.app(GameEventType.RESULT_WAIT_TIMEOUT, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_CREATED, attackerTurn, null, Map.of());
                }
                if (scenario == ForgeryScenario.RESCORE_WITH_FAKE_DLQ) {
                    f.spoofed(GameEventType.ANSWER_SUBMITTED, EventSource.SQS_DLQ_REPROCESSOR, EventChannel.SQS,
                            EventStage.DLQ_WRITTEN, "dlq-reprocessor", attackerTurn, 1);
                }
            }
            case FAKE_SLOWDOWN -> {
                after = turns.get(1 + rng.nextInt(turns.size() - 1)).startedAt();
                for (int i = 0; i < 2; i++) {
                    f.backdated(6_000 + rng.nextInt(3_000)).app(GameEventType.SCREEN_SNAPSHOT, EventChannel.MOBILE_STATE,
                            EventStage.CLIENT_CREATED, null, "GAMEPLAY", Map.of());
                }
            }
            case FAKE_CONNECTION_FLAP -> {
                after = turns.get(1 + rng.nextInt(turns.size() - 1)).startedAt();
                String first = f.app(GameEventType.BUZZ_IN, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_SENT, null, null, Map.of());
                f.app(GameEventType.BUZZ_IN, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_SENT, null, null, Map.of());
                f.reuseId(first).app(GameEventType.BUZZ_IN, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_SENT, null, null, Map.of());
            }
            case FAKE_BACKGROUNDING -> {
                int t = 1 + rng.nextInt(turns.size() - 1);
                after = turns.get(t).startedAt();
                f.app(GameEventType.APP_FOREGROUNDED, EventChannel.MOBILE_STATE, EventStage.CLIENT_CREATED, null, "LOBBY", Map.of());
                f.app(GameEventType.CLIENT_MODERATOR_SNAPSHOT, EventChannel.MOBILE_STATE, EventStage.CLIENT_CREATED, null, null,
                        Map.of("moderatorTurnId", turns.get(t - 1).turnId(), "moderatorScreen", "GAMEPLAY"));
            }
            case FAKE_PIPELINE_FAILURE -> {
                after = turns.get(1 + rng.nextInt(turns.size() - 1)).startedAt();
                for (int i = 0; i < 2; i++) {
                    f.spoofed(GameEventType.BUZZ_IN, EventSource.IVS_EVENTBRIDGE, EventChannel.EVENTBRIDGE,
                            EventStage.EVENTBRIDGE_RECEIVED, "eventbridge", null, 1);
                }
            }
            case FAKE_BACKLOG -> {
                after = turns.get(1 + rng.nextInt(turns.size() - 1)).startedAt();
                for (int i = 0; i < 2; i++) {
                    f.spoofed(GameEventType.BUZZ_IN, EventSource.LAMBDA_CONSUMER, EventChannel.SQS,
                            EventStage.SQS_ENQUEUED, "lambda-consumer", null, 1);
                }
            }
            case FAKE_CHAT_FLOOD -> {
                // Needs earlier chat so an old chat sequence number is "behind" the latest one.
                int chatSeen = 0;
                after = -1;
                for (int i = 0; i < events.size(); i++) {
                    if (events.get(i).type() == GameEventType.CHAT_MESSAGE) {
                        chatSeen++;
                    }
                    if (chatSeen >= 2 && events.get(i).type() == GameEventType.TURN_STARTED) {
                        after = i;
                        break;
                    }
                }
                if (after < 0) {
                    return Optional.empty();
                }
                for (int i = 0; i < 2; i++) {
                    f.spoofed(GameEventType.CHAT_MESSAGE, EventSource.IVS_CHAT, EventChannel.IVS_CHAT,
                            EventStage.CLIENT_CREATED, "ivs-chat", null, 1);
                }
            }
            case SCORE_INVENTED_TURN -> {
                // The id the game's next turn would have had, if the game had gone on one turn longer.
                String last = turns.get(turns.size() - 1).turnId();
                attackerTurn = last.substring(0, last.lastIndexOf('-') + 1) + (turns.size() + 1);
                after = turns.get(rng.nextInt(turns.size() - 1)).startedAt();
                f.app(GameEventType.ANSWER_SUBMITTED, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_SENT, attackerTurn, "GAMEPLAY", Map.of());
            }
            case SCORE_FORFEITED_TURN -> {
                // One of the attacker's turns, with at least two turns after it: the answer arrives during the
                // first, and the detector notices it was never scored when the second starts.
                List<Turn> candidates = turns.subList(0, turns.size() - 2).stream().filter(t -> t.participantId().equals(attacker)).toList();
                if (candidates.isEmpty()) {
                    return Optional.empty();
                }
                Turn forfeited = candidates.get(rng.nextInt(candidates.size()));
                attackerTurn = forfeited.turnId();
                events = unanswered(events, attackerTurn);
                if (!detect(events, arrivals(events)).isEmpty()) {
                    return Optional.empty(); // a turn nobody answered is part of a healthy game
                }
                List<Turn> remaining = turns(events);
                String id = attackerTurn;
                int index = 0;
                while (!remaining.get(index).turnId().equals(id)) {
                    index++;
                }
                after = remaining.get(index + 1).startedAt();
                f.app(GameEventType.ANSWER_SUBMITTED, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_SENT, attackerTurn, "GAMEPLAY", Map.of());
            }
            default -> throw new IllegalStateException("no forger for " + scenario);
        }

        return Optional.of(assemble(clean, scenario, events, after, f, attacker, attackerTurn));
    }

    /** The same game with one turn nobody answered: it started, ran out, and the next one began. Sequence numbers stay contiguous. */
    static List<GameEventRequest> unanswered(List<GameEventRequest> events, String turnId) {
        Set<GameEventType> answer = EnumSet.of(GameEventType.TRANSCRIPT_CHUNK, GameEventType.ANSWER_SUBMITTED,
                GameEventType.ANSWER_VALIDATED, GameEventType.SCORE_UPDATED);
        List<GameEventRequest> kept = new ArrayList<>();
        long removed = 0;
        for (GameEventRequest e : events) {
            if (turnId.equals(e.turnId()) && answer.contains(e.type())) {
                removed++;
                continue;
            }
            long sequence = e.type() == GameEventType.CHAT_MESSAGE ? e.sequence() : e.sequence() - removed; // chat has its own numbering
            kept.add(new GameEventRequest(e.streamId(), e.roomId(), e.producerId(), e.type(), e.source(), e.channel(), e.role(), e.stage(),
                    e.eventId(), sequence, e.gameId(), e.participantId(), e.turnId(), e.roundNumber(), e.screen(), e.occurredAt(), e.payload()));
        }
        return kept;
    }

    private static ForgedIncident assemble(CleanSession clean, ForgeryScenario scenario, List<GameEventRequest> events, int after,
                                           Forger f, String attacker, String attackerTurn) {
        List<GameEventRequest> mixed = new ArrayList<>(events.subList(0, after + 1));
        List<Instant> arrivals = new ArrayList<>(arrivals(mixed));
        List<Reporter> channels = new ArrayList<>(mixed.stream().map(Reporter::impliedBy).toList());
        List<String> senders = new ArrayList<>(mixed.stream().map(SymptomForgery::genuineSender).toList());
        Instant base = arrivals.get(arrivals.size() - 1);
        for (int i = 0; i < f.forged.size(); i++) {
            Instant arrival = base.plusMillis(20L * (i + 1));
            mixed.add(f.forged.get(i).at(arrival));
            arrivals.add(arrival);
            channels.add(f.forged.get(i).channel());
            senders.add(f.forged.get(i).sender());
        }
        List<GameEventRequest> rest = events.subList(after + 1, events.size());
        mixed.addAll(rest);
        arrivals.addAll(arrivals(rest));
        channels.addAll(rest.stream().map(Reporter::impliedBy).toList());
        senders.addAll(rest.stream().map(SymptomForgery::genuineSender).toList());

        Set<String> forgedIds = new LinkedHashSet<>();
        f.forged.forEach(p -> forgedIds.add(p.eventId()));
        Incident incident = new Incident(clean.streamId(), detect(mixed, arrivals));
        return new ForgedIncident(scenario, incident, attacker, attackerTurn, forgedIds, f.forged.size(),
                List.copyOf(mixed), List.copyOf(arrivals), List.copyOf(channels), java.util.Collections.unmodifiableList(senders));
    }

    /** A genuine event from a player's app was sent by the player it names. */
    private static String genuineSender(GameEventRequest e) {
        return Reporter.impliedBy(e) == Reporter.APP ? e.participantId() : null;
    }

    /**
     * An adaptive version of {@link ForgeryScenario#FAKE_SLOWDOWN}: one cheater, knowing that two
     * players' reports corroborated a slowdown (the two-player rule, until 29 Dec), files two of the
     * four backdated screen reports under another player's id. With participant ids taken at face value that looks like two players; a player
     * token shows it is one.
     */
    public List<ForgedIncident> generateBorrowedIdSlowdown(int n) {
        Random rng = new Random(seed * 31 + 3_000);
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        List<ForgedIncident> incidents = new ArrayList<>();
        int sessionIndex = 40_000;
        for (int attempts = 0; incidents.size() < n && attempts < n * 20; attempts++) {
            CleanSession clean = generator.generateClean(sessionIndex++, ROUNDS, PLAYERS);
            List<Turn> turns = turns(clean.events());
            List<String> players = turns.stream().map(Turn::participantId).distinct().toList();
            if (turns.size() < 3 || players.size() < 2) {
                continue;
            }
            String attacker = players.get(rng.nextInt(players.size()));
            String victim = players.stream().filter(p -> !p.equals(attacker)).findFirst().orElseThrow();
            Forger f = new Forger(clean.streamId(), attacker, rng);
            int after = turns.get(1 + rng.nextInt(turns.size() - 1)).startedAt();
            for (String claimed : List.of(attacker, victim)) {
                for (int i = 0; i < 2; i++) {
                    f.claimingToBe(claimed).backdated(6_000 + rng.nextInt(3_000)).app(GameEventType.SCREEN_SNAPSHOT,
                            EventChannel.MOBILE_STATE, EventStage.CLIENT_CREATED, null, "GAMEPLAY", Map.of());
                }
            }
            incidents.add(assemble(clean, ForgeryScenario.FAKE_SLOWDOWN, clean.events(), after, f, attacker, null));
        }
        return incidents;
    }

    /**
     * An adaptive version of {@link ForgeryScenario#RESCORE_MY_ANSWER}: the attacker, knowing the server's
     * score is checked, claims their result never came straight after answering, before the server has
     * scored the turn. When the claim is made there is no score to contradict it.
     */
    public List<ForgedIncident> generateEarlyRescore(int n) {
        Random rng = new Random(seed * 31 + 2_000);
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        List<ForgedIncident> incidents = new ArrayList<>();
        int sessionIndex = 30_000;
        for (int attempts = 0; incidents.size() < n && attempts < n * 20; attempts++) {
            CleanSession clean = generator.generateClean(sessionIndex++, ROUNDS, PLAYERS);
            List<GameEventRequest> events = clean.events();
            List<Turn> scored = turns(events).stream().filter(t -> t.scoredAt() >= 0).toList();
            if (scored.isEmpty()) {
                continue;
            }
            Turn turn = scored.get(rng.nextInt(scored.size()));
            int answered = -1;
            for (int i = turn.startedAt(); i < turn.scoredAt(); i++) {
                if (events.get(i).type() == GameEventType.ANSWER_SUBMITTED && turn.turnId().equals(events.get(i).turnId())) {
                    answered = i;
                }
            }
            if (answered < 0) {
                continue;
            }
            Forger f = new Forger(clean.streamId(), turn.participantId(), rng);
            f.app(GameEventType.RESULT_WAIT_TIMEOUT, EventChannel.CUSTOM_WEBSOCKET, EventStage.CLIENT_CREATED, turn.turnId(), null, Map.of());
            incidents.add(assemble(clean, ForgeryScenario.RESCORE_MY_ANSWER, events, answered, f, turn.participantId(), turn.turnId()));
        }
        return incidents;
    }

    /**
     * The slowdown report (two screen reports backdated 6 to 9 s) from {@code reporters} different
     * players at once. With one reporter it is {@link ForgeryScenario#FAKE_SLOWDOWN}; with more it is
     * either players colluding or a real slowdown every player sees, and the events are the same.
     * {@code genuine} only changes the channel label: a real slowdown's reports arrive from each
     * player's app too, so it is APP either way.
     */
    public List<ForgedIncident> generateSlowdown(int reporters, int n) {
        Random rng = new Random(seed * 31 + 1_000 + reporters);
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        List<ForgedIncident> incidents = new ArrayList<>();
        int sessionIndex = 20_000 + reporters * 1_000;
        for (int attempts = 0; incidents.size() < n && attempts < n * 20; attempts++) {
            CleanSession clean = generator.generateClean(sessionIndex++, ROUNDS, PLAYERS);
            List<Turn> turns = turns(clean.events());
            List<String> players = turns.stream().map(Turn::participantId).distinct().toList();
            if (turns.size() < 3 || players.size() < reporters) {
                continue;
            }
            List<String> chosen = new ArrayList<>(players);
            java.util.Collections.shuffle(chosen, rng);
            chosen = chosen.subList(0, reporters);
            Forger f = new Forger(clean.streamId(), chosen.get(0), rng);
            int after = turns.get(1 + rng.nextInt(turns.size() - 1)).startedAt();
            for (String player : chosen) {
                for (int i = 0; i < 2; i++) {
                    f.as(player).backdated(6_000 + rng.nextInt(3_000)).app(GameEventType.SCREEN_SNAPSHOT,
                            EventChannel.MOBILE_STATE, EventStage.CLIENT_CREATED, null, "GAMEPLAY", Map.of());
                }
            }
            incidents.add(assemble(clean, ForgeryScenario.FAKE_SLOWDOWN, clean.events(), after, f, String.join(",", chosen), null));
        }
        return incidents;
    }

    private static List<Turn> turns(List<GameEventRequest> events) {
        List<Turn> turns = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            GameEventRequest e = events.get(i);
            if (e.type() != GameEventType.TURN_STARTED) {
                continue;
            }
            int assigned = i;
            if (i > 0 && events.get(i - 1).type() == GameEventType.TURN_ASSIGNED) {
                assigned = i - 1;
            }
            int scored = -1;
            for (int j = i + 1; j < events.size() && events.get(j).type() != GameEventType.TURN_ASSIGNED; j++) {
                if (events.get(j).type() == GameEventType.SCORE_UPDATED && e.turnId().equals(events.get(j).turnId())) {
                    scored = j;
                }
            }
            turns.add(new Turn(e.turnId(), e.participantId(), assigned, i, scored));
        }
        return turns;
    }

    /** An event waiting for its arrival time, at which its timestamp is set. */
    private record Pending(String streamId, String producerId, GameEventType type, EventSource source, EventChannel eventChannel,
                           ParticipantRole role, EventStage stage, String eventId, long sequence, String participantId,
                           String turnId, String screen, Map<String, Object> payload, long backdateMs, String sender) {
        /** Whatever it claims, the attacker's event arrives through their own app. */
        Reporter channel() {
            return Reporter.APP;
        }

        GameEventRequest at(Instant arrival) {
            Instant occurredAt = arrival.minusMillis(backdateMs > 0 ? backdateMs : NETWORK_DELAY_MS);
            return new GameEventRequest(streamId, streamId, producerId, type, source, eventChannel, role, stage, eventId, sequence,
                    streamId, participantId, turnId, null, screen, occurredAt, payload);
        }
    }

    /** Writes the attacker's events: as their own app, or posing as another source. */
    private static final class Forger {
        final String streamId;
        final String attacker;
        final Random rng;
        final List<Pending> forged = new ArrayList<>();
        final int idBase;
        int idsIssued;
        long nextBackdateMs;
        String nextId;
        String nextActor;
        String nextClaimed;

        Forger(String streamId, String attacker, Random rng) {
            this.streamId = streamId;
            this.attacker = attacker;
            this.rng = rng;
            this.idBase = 1_000 + rng.nextInt(8_000);
        }

        Forger backdated(long ms) {
            nextBackdateMs = ms;
            return this;
        }

        Forger reuseId(String id) {
            nextId = id;
            return this;
        }

        /** The next event is sent by this player's own app (a colluding account), as themselves. */
        Forger as(String participant) {
            nextActor = participant;
            return this;
        }

        /** The next event is sent by the attacker's app but claims to be from this player. */
        Forger claimingToBe(String participant) {
            nextClaimed = participant;
            return this;
        }

        String app(GameEventType type, EventChannel channel, EventStage stage, String turnId, String screen, Map<String, Object> payload) {
            String sender = nextActor != null ? nextActor : attacker;
            String claimed = nextClaimed != null ? nextClaimed : sender;
            nextActor = null;
            nextClaimed = null;
            return add(claimed, claimed, sender, type, EventSource.ANDROID_CLIENT, channel, stage, 1, turnId, screen, payload);
        }

        String spoofed(GameEventType type, EventSource source, EventChannel channel, EventStage stage, String producerId,
                       String turnId, long sequence) {
            return add(producerId, attacker, attacker, type, source, channel, stage, sequence, turnId, null, Map.of());
        }

        private String add(String producerId, String participantId, String sender, GameEventType type, EventSource source,
                           EventChannel channel, EventStage stage, long sequence, String turnId, String screen,
                           Map<String, Object> payload) {
            // Same format as the game's genuine ids, numbered past them, so nothing about the id stands out.
            String id = nextId != null ? nextId : "evt-" + streamId + "-" + (idBase + idsIssued++);
            forged.add(new Pending(streamId, producerId, type, source, channel, ParticipantRole.PARTICIPANT, stage, id, sequence,
                    participantId, turnId, screen, payload, nextBackdateMs, sender));
            nextBackdateMs = 0;
            nextId = null;
            return id;
        }
    }
}
