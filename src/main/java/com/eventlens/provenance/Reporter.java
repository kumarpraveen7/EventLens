package com.eventlens.provenance;

import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;

import java.util.EnumSet;
import java.util.Set;

/**
 * Who told EventLens about an event: a player's app, the game server, or the infrastructure
 * (EventBridge, SQS, Lambda, the DLQ reprocessor, IVS).
 *
 * <p>In a deployment, the reporter is the channel the event arrived on: the credentials it was
 * sent with, set by whatever authenticates the sender (an API gateway, an AWS integration). It is
 * never the event's own {@code source} field, which the sender writes. {@link #impliedBy} gives
 * the reporter an event's claims add up to, so a mismatch between channel and claim can be caught.
 */
public enum Reporter {
    APP,
    SERVER,
    INFRASTRUCTURE;

    private static final Set<EventStage> INFRASTRUCTURE_STAGES = EnumSet.of(EventStage.EVENTBRIDGE_RECEIVED,
            EventStage.SQS_ENQUEUED, EventStage.LAMBDA_STARTED, EventStage.LAMBDA_COMPLETED, EventStage.DLQ_WRITTEN);
    private static final Set<EventStage> SERVER_STAGES = EnumSet.of(EventStage.SERVER_RECEIVED,
            EventStage.SERVER_PROCESSED, EventStage.ACK_SENT);
    private static final Set<EventSource> INFRASTRUCTURE_SOURCES = EnumSet.of(EventSource.IVS_EVENTBRIDGE,
            EventSource.IVS_STAGE, EventSource.IVS_CHAT, EventSource.LAMBDA_CONSUMER, EventSource.SQS_DLQ_REPROCESSOR);

    /**
     * The reporter an event claims to come from. Pipeline checkpoints can only be observed by the
     * infrastructure, server checkpoints only by the server; otherwise the claimed source decides.
     * A client action the server recorded (an answer at SERVER_PROCESSED) is the server's report.
     */
    public static Reporter impliedBy(GameEventRequest event) {
        if (INFRASTRUCTURE_STAGES.contains(event.stage())) {
            return INFRASTRUCTURE;
        }
        if (SERVER_STAGES.contains(event.stage())) {
            return SERVER;
        }
        if (event.source() == EventSource.BACKEND_MODERATOR) {
            return SERVER;
        }
        if (INFRASTRUCTURE_SOURCES.contains(event.source())) {
            return INFRASTRUCTURE;
        }
        return APP;
    }

    /**
     * Event types that move the game's own state: what phase it is in, whose turn it is, whether a
     * turn was scored, whether the game ended. Only the game server can say these happened. A
     * player's app reports what it did and what it showed (a buzz-in, an answer, a screen, a
     * moderator snapshot), never that the server did something.
     */
    public static final Set<GameEventType> SERVER_ONLY_TYPES = EnumSet.of(GameEventType.SESSION_CREATED,
            GameEventType.SESSION_ENDED, GameEventType.ROOM_CREATED, GameEventType.LOBBY_JOINED, GameEventType.GAME_STARTED,
            GameEventType.GAME_ENDED, GameEventType.ROUND_STARTED, GameEventType.ROUND_ENDED, GameEventType.ROUND_LEADERBOARD_SHOWN,
            GameEventType.ROUND_LEADERBOARD_CLOSED, GameEventType.TURN_ASSIGNED, GameEventType.TURN_STARTED,
            GameEventType.ANSWER_VALIDATED, GameEventType.SCORE_UPDATED);

    /** True when an event's claims match the channel it arrived on. A mismatch is a spoofed source. */
    public static boolean consistent(GameEventRequest event, Reporter channel) {
        return impliedBy(event) == channel;
    }
}
