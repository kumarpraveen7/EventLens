package com.eventlens.simulation;

import com.eventlens.model.EventChannel;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Generates a clean (fault-free) synthetic Antakshari-style game session: lobby join, N rounds
 * of per-participant turns (sing -> evaluate -> score), chat interleaved, round leaderboard,
 * game end. Every event carries a monotonically increasing per-stream sequence number and a
 * steadily advancing occurredAt, matching what a real backend moderator log would look like.
 *
 * Chat messages are stamped with stage=CLIENT_CREATED rather than SERVER_PROCESSED. That stage
 * carries no special meaning in this simulation — it's chosen deliberately because it is the
 * one EventStage that EventDropDetector's lifecycle and sequence-tracking logic never keys off,
 * so chat traffic cannot accidentally trip SEQUENCE_GAP/DUPLICATE/OUT_OF_ORDER on the main
 * gameplay counter. That keeps CHAT_ORDER_DRIFT measurable in isolation.
 */
public final class GameSessionGenerator {
    private final Random rng;

    public GameSessionGenerator(Random rng) {
        this.rng = rng;
    }

    public CleanSession generateClean(int sessionIndex, int rounds, int participantCount) {
        String gameId = "game-" + sessionIndex;
        String roomId = "room-" + sessionIndex;
        String streamId = gameId;
        List<String> participants = new ArrayList<>();
        for (int p = 0; p < participantCount; p++) {
            participants.add("player-" + sessionIndex + "-" + p);
        }

        List<GameEventRequest> events = new ArrayList<>();
        // Two independent counters, mirroring how EventDropDetector actually treats sequence
        // numbers: it only tracks gaps/duplicates/order on SERVER_PROCESSED-stage events, and
        // separately tracks chat ordering via lastChatSequence off CHAT_MESSAGE events. Sharing
        // one counter across both spaces would make every interleaved chat message look like a
        // dropped gameplay event to the gap detector — that's a bug in the simulator, not
        // something the detector should be asked to tolerate.
        long[] gameplaySeq = {0};
        long[] chatSeq = {0};
        long[] eventCounter = {0};
        Instant[] clock = {Instant.parse("2027-01-10T18:00:00Z").plusSeconds(sessionIndex * 3600L)};

        events.add(event(streamId, roomId, "backend", GameEventType.SESSION_CREATED, EventSource.BACKEND_MODERATOR,
                EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, null, "LOBBY"));
        events.add(event(streamId, roomId, "backend", GameEventType.ROOM_CREATED, EventSource.BACKEND_MODERATOR,
                EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, null, "LOBBY"));
        for (String participant : participants) {
            events.add(event(streamId, roomId, participant, GameEventType.LOBBY_JOINED, EventSource.BACKEND_MODERATOR,
                    EventChannel.GAME_BACKEND, ParticipantRole.PARTICIPANT, EventStage.SERVER_PROCESSED,
                    gameplaySeq, chatSeq, eventCounter, clock, gameId, participant, null, null, "LOBBY"));
        }

        events.add(event(streamId, roomId, "backend", GameEventType.GAME_STARTED, EventSource.BACKEND_MODERATOR,
                EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, 1, "GAMEPLAY"));

        int turnCounter = 0;
        for (int round = 1; round <= rounds; round++) {
            events.add(event(streamId, roomId, "backend", GameEventType.ROUND_STARTED, EventSource.BACKEND_MODERATOR,
                    EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                    gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, round, "GAMEPLAY"));

            for (String participant : participants) {
                turnCounter++;
                String turnId = "turn-" + sessionIndex + "-" + turnCounter;

                events.add(event(streamId, roomId, "backend", GameEventType.TURN_ASSIGNED, EventSource.BACKEND_MODERATOR,
                        EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                        gameplaySeq, chatSeq, eventCounter, clock, gameId, participant, turnId, round, "GAMEPLAY"));
                events.add(event(streamId, roomId, participant, GameEventType.TURN_STARTED, EventSource.BACKEND_MODERATOR,
                        EventChannel.GAME_BACKEND, ParticipantRole.PARTICIPANT, EventStage.SERVER_PROCESSED,
                        gameplaySeq, chatSeq, eventCounter, clock, gameId, participant, turnId, round, "GAMEPLAY"));

                if (rng.nextBoolean()) {
                    events.add(event(streamId, roomId, "viewer-" + sessionIndex, GameEventType.CHAT_MESSAGE,
                            EventSource.IVS_CHAT, EventChannel.IVS_CHAT, ParticipantRole.VIEWER,
                            EventStage.CLIENT_CREATED, gameplaySeq, chatSeq, eventCounter, clock, gameId, "viewer-" + sessionIndex,
                            turnId, round, "GAMEPLAY"));
                }

                events.add(event(streamId, roomId, participant, GameEventType.TRANSCRIPT_CHUNK, EventSource.ANDROID_CLIENT,
                        EventChannel.CUSTOM_WEBSOCKET, ParticipantRole.PARTICIPANT, EventStage.SERVER_PROCESSED,
                        gameplaySeq, chatSeq, eventCounter, clock, gameId, participant, turnId, round, "GAMEPLAY"));
                events.add(event(streamId, roomId, participant, GameEventType.ANSWER_SUBMITTED, EventSource.ANDROID_CLIENT,
                        EventChannel.CUSTOM_WEBSOCKET, ParticipantRole.PARTICIPANT, EventStage.SERVER_PROCESSED,
                        gameplaySeq, chatSeq, eventCounter, clock, gameId, participant, turnId, round, "GAMEPLAY"));
                events.add(event(streamId, roomId, "backend", GameEventType.ANSWER_VALIDATED, EventSource.BACKEND_MODERATOR,
                        EventChannel.GAME_BACKEND, ParticipantRole.PARTICIPANT, EventStage.SERVER_PROCESSED,
                        gameplaySeq, chatSeq, eventCounter, clock, gameId, participant, turnId, round, "GAMEPLAY"));
                events.add(event(streamId, roomId, "backend", GameEventType.SCORE_UPDATED, EventSource.BACKEND_MODERATOR,
                        EventChannel.GAME_BACKEND, ParticipantRole.PARTICIPANT, EventStage.SERVER_PROCESSED,
                        gameplaySeq, chatSeq, eventCounter, clock, gameId, participant, turnId, round, "GAMEPLAY"));
            }

            events.add(event(streamId, roomId, "backend", GameEventType.ROUND_ENDED, EventSource.BACKEND_MODERATOR,
                    EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                    gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, round, "ROUND_LEADERBOARD"));
            events.add(event(streamId, roomId, "backend", GameEventType.ROUND_LEADERBOARD_SHOWN, EventSource.BACKEND_MODERATOR,
                    EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                    gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, round, "ROUND_LEADERBOARD"));
            events.add(event(streamId, roomId, "backend", GameEventType.ROUND_LEADERBOARD_CLOSED, EventSource.BACKEND_MODERATOR,
                    EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                    gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, round, "GAMEPLAY"));
        }

        events.add(event(streamId, roomId, "backend", GameEventType.GAME_ENDED, EventSource.BACKEND_MODERATOR,
                EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, rounds, "ENDED"));
        events.add(event(streamId, roomId, "backend", GameEventType.SESSION_ENDED, EventSource.BACKEND_MODERATOR,
                EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                gameplaySeq, chatSeq, eventCounter, clock, gameId, null, null, rounds, "ENDED"));

        return new CleanSession(streamId, events);
    }

    private GameEventRequest event(
            String streamId, String roomId, String producerId, GameEventType type, EventSource source,
            EventChannel channel, ParticipantRole role, EventStage stage,
            long[] gameplaySeq, long[] chatSeq, long[] eventCounter, Instant[] clock, String gameId,
            String participantId, String turnId, Integer roundNumber, String screen
    ) {
        eventCounter[0]++;
        long seq = type == GameEventType.CHAT_MESSAGE ? ++chatSeq[0] : ++gameplaySeq[0];
        clock[0] = clock[0].plusMillis(200 + rng.nextInt(3000));
        // Score updates carry points so a duplicated or missing update visibly changes the score.
        // Derived from the event counter rather than drawn from rng, so adding it changed no session.
        Map<String, Object> payload = type == GameEventType.SCORE_UPDATED
                ? Map.of("points", 1 + (int) (eventCounter[0] * 7 % 10))
                : Map.of();
        return new GameEventRequest(
                streamId, roomId, producerId, type, source, channel, role, stage,
                "evt-" + streamId + "-" + eventCounter[0], seq, gameId, participantId, turnId,
                roundNumber, screen, clock[0], payload
        );
    }
}
