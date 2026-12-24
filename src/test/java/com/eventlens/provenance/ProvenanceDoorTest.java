package com.eventlens.provenance;

import com.eventlens.config.ProvenanceProperties;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProvenanceDoorTest {
    private final ProvenanceDoor enforced = new ProvenanceDoor(new ProvenanceProperties(true, "server-secret", "aws-secret"));

    @Test
    void eachEventIsJudgedByTheKeyItArrivesWith() {
        assertThat(enforced.admit(server(), "server-secret")).isEqualTo(Reporter.SERVER);
        assertThat(enforced.admit(eventBridge(), "aws-secret")).isEqualTo(Reporter.INFRASTRUCTURE);
        assertThat(enforced.admit(app(), null)).isEqualTo(Reporter.APP);
    }

    @Test
    void aPlayersAppCannotPoseAsAwsOrTheServer() {
        assertThat(refusal(eventBridge(), null)).contains("claims to come from AWS").contains("a player's app credentials");
        assertThat(refusal(server(), "a guessed key")).contains("claims to come from the game server");
        // The keys aren't interchangeable either.
        assertThat(refusal(server(), "aws-secret")).contains("was sent with AWS credentials");
    }

    @Test
    void anUnconfiguredKeyMatchesNothing() {
        ProvenanceDoor noKeys = new ProvenanceDoor(new ProvenanceProperties(true, "", null));
        assertThat(refusal(noKeys, server(), "")).contains("a player's app credentials");
    }

    @Test
    void withTheDoorOffClaimsAreTakenAtFaceValue() {
        ProvenanceDoor open = new ProvenanceDoor(new ProvenanceProperties(false, null, null));
        assertThat(open.admit(eventBridge(), null)).isEqualTo(Reporter.INFRASTRUCTURE);
        assertThat(open.enforcing()).isEqualTo(false);
    }

    private String refusal(GameEventRequest event, String key) {
        return refusal(enforced, event, key);
    }

    private static String refusal(ProvenanceDoor door, GameEventRequest event, String key) {
        try {
            door.admit(event, key);
        } catch (ProvenanceDoor.Refused refused) {
            assertThat(refused.eventId()).isEqualTo(event.eventId());
            return refused.getMessage();
        }
        throw new AssertionError("expected " + event.eventId() + " to be refused");
    }

    private static GameEventRequest server() {
        return event("e-server", GameEventType.TURN_STARTED, EventSource.BACKEND_MODERATOR, EventChannel.GAME_BACKEND,
                EventStage.SERVER_PROCESSED);
    }

    private static GameEventRequest eventBridge() {
        return event("e-eventbridge", GameEventType.BUZZ_IN, EventSource.IVS_EVENTBRIDGE, EventChannel.EVENTBRIDGE,
                EventStage.EVENTBRIDGE_RECEIVED);
    }

    private static GameEventRequest app() {
        return event("e-app", GameEventType.BUZZ_IN, EventSource.ANDROID_CLIENT, EventChannel.MOBILE_STATE, EventStage.CLIENT_SENT);
    }

    private static GameEventRequest event(String id, GameEventType type, EventSource source, EventChannel channel, EventStage stage) {
        return new GameEventRequest("room-1", "room-1", "producer", type, source, channel, ParticipantRole.PARTICIPANT, stage, id, 1,
                "game-1", "player-a", "turn-1", 1, null, Instant.parse("2027-01-15T12:00:00Z"), Map.of());
    }
}
