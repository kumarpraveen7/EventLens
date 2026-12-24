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
    private static final String PLAYER_SECRET = "player-token-secret";
    private final ProvenanceDoor enforced = new ProvenanceDoor(new ProvenanceProperties(true, "server-secret", "aws-secret", PLAYER_SECRET));

    @Test
    void eachEventIsJudgedByTheKeyItArrivesWith() {
        assertThat(enforced.admit(server(), "server-secret", null).channel()).isEqualTo(Reporter.SERVER);
        assertThat(enforced.admit(eventBridge(), "aws-secret", null).channel()).isEqualTo(Reporter.INFRASTRUCTURE);
        ProvenanceDoor.Admission app = enforced.admit(app("player-a"), null, token("room-1", "player-a"));
        assertThat(app.channel()).isEqualTo(Reporter.APP);
        assertThat(app.player()).isEqualTo("player-a");
    }

    @Test
    void aPlayersTokenSaysWhoSentTheirEvents() {
        // One cheater's app, holding player-a's token, claims an event is from player-b.
        assertThat(refusal(app("player-b"), null, token("room-1", "player-a")))
                .contains("claims to be from player player-b but was sent by player player-a");
        // A token for another room, or a made-up one, proves nothing.
        assertThat(refusal(app("player-a"), null, token("room-2", "player-a"))).contains("without a valid player token");
        assertThat(refusal(app("player-a"), null, "player-a.0000")).contains("without a valid player token");
        assertThat(refusal(app("player-a"), null, null)).contains("without a valid player token");
    }

    @Test
    void withoutPlayerTokensConfiguredAppsAreNotToldApart() {
        ProvenanceDoor keysOnly = new ProvenanceDoor(new ProvenanceProperties(true, "server-secret", "aws-secret", null));
        ProvenanceDoor.Admission admitted = keysOnly.admit(app("player-b"), null, null);
        assertThat(admitted.channel()).isEqualTo(Reporter.APP);
        assertThat(admitted.player() == null).as("no player identity: all such reports count as one reporter").isEqualTo(true);
    }

    @Test
    void aPlayersAppCannotPoseAsAwsOrTheServer() {
        String token = token("room-1", "player-b");
        assertThat(refusal(eventBridge(), null, token)).contains("claims to come from AWS").contains("a player's app credentials");
        assertThat(refusal(server(), "a guessed key", token)).contains("claims to come from the game server");
        // The keys aren't interchangeable either.
        assertThat(refusal(server(), "aws-secret", null)).contains("was sent with AWS credentials");
    }

    @Test
    void anUnconfiguredKeyMatchesNothing() {
        ProvenanceDoor noKeys = new ProvenanceDoor(new ProvenanceProperties(true, "", null, null));
        assertThat(refusal(noKeys, server(), "", null)).contains("a player's app credentials");
    }

    @Test
    void withTheDoorOffClaimsAreTakenAtFaceValue() {
        ProvenanceDoor open = new ProvenanceDoor(new ProvenanceProperties(false, null, null, null));
        assertThat(open.admit(eventBridge(), null, null).channel()).isEqualTo(Reporter.INFRASTRUCTURE);
        // ...including who a player's event claims to be from.
        assertThat(open.admit(app("player-b"), null, null).player()).isEqualTo("player-b");
        assertThat(open.enforcing()).isEqualTo(false);
    }

    private String refusal(GameEventRequest event, String key, String playerToken) {
        return refusal(enforced, event, key, playerToken);
    }

    private static String token(String room, String player) {
        return ProvenanceDoor.playerToken(PLAYER_SECRET, room, player);
    }

    private static String refusal(ProvenanceDoor door, GameEventRequest event, String key, String playerToken) {
        try {
            door.admit(event, key, playerToken);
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

    private static GameEventRequest app(String claimedPlayer) {
        return event("e-app", GameEventType.BUZZ_IN, EventSource.ANDROID_CLIENT, EventChannel.MOBILE_STATE, EventStage.CLIENT_SENT,
                claimedPlayer);
    }

    private static GameEventRequest event(String id, GameEventType type, EventSource source, EventChannel channel, EventStage stage) {
        return event(id, type, source, channel, stage, "player-a");
    }

    private static GameEventRequest event(String id, GameEventType type, EventSource source, EventChannel channel, EventStage stage,
                                          String participant) {
        return new GameEventRequest("room-1", "room-1", "producer", type, source, channel, ParticipantRole.PARTICIPANT, stage, id, 1,
                "game-1", participant, "turn-1", 1, null, Instant.parse("2027-01-15T12:00:00Z"), Map.of());
    }
}
