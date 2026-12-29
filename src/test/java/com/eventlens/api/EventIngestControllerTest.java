package com.eventlens.api;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.ProvenanceProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisProperties;
import com.eventlens.diagnosis.DiagnosisService;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.provenance.FindingProvenance;
import com.eventlens.provenance.ProvenanceDoor;
import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.EvidenceGateTest;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.RecoveryPlanner;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Player identity end to end, through the controller the running app uses: the player a token
 * proves is the one recorded with the evidence, whatever participant id the event body carries, and
 * no number of players corroborates a cause that affects everyone.
 */
class EventIngestControllerTest {
    private static final Instant NOW = Instant.parse("2027-01-15T12:00:00Z");
    private static final String ROOM = "room-1";
    private static final String SERVER_KEY = "server-key";
    private static final String SECRET = "player-token-secret";

    @Test
    void anEventClaimingAnotherPlayerIsRefused() {
        Api api = api(new ProvenanceProperties(true, SERVER_KEY, "aws-key", SECRET));
        GameEventRequest claimsB = snapshot("e-1", "player-b");
        try {
            api.ingest(null, token("player-a"), claimsB);
            throw new AssertionError("player-a's app was allowed to speak for player-b");
        } catch (ProvenanceDoor.Refused refused) {
            var response = api.refused(refused);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(response.getBody().get("reason")).contains("claims to be from player player-b but was sent by player player-a");
        }
    }

    @Test
    void theTokenNotTheEventSaysWhoSentIt() {
        // No participant id in the body at all: the evidence still names the token's player.
        Api api = api(new ProvenanceProperties(true, SERVER_KEY, "aws-key", SECRET));
        api.ingest(null, token("player-a"), snapshot("e-1", null));
        assertThat(onlyReporter(api)).isEqualTo(Set.of("player-a"));

        // Without player tokens configured, a body claiming player-b proves nothing.
        Api keysOnly = api(new ProvenanceProperties(true, SERVER_KEY, "aws-key", null));
        keysOnly.ingest(null, null, snapshot("e-1", "player-b"));
        assertThat(onlyReporter(keysOnly)).isEqualTo(Set.of("an unidentified app"));
    }

    @Test
    void oneCheaterCannotPassForTwoPlayers() {
        Api api = api(new ProvenanceProperties(true, SERVER_KEY, "aws-key", SECRET));
        startGame(api);
        String cheater = token("player-a");
        api.ingest(null, cheater, snapshot("s-1", "player-a"));
        api.ingest(null, cheater, snapshot("s-2", "player-a"));
        int refused = 0;
        for (String id : List.of("s-3", "s-4")) {
            try {
                api.ingest(null, cheater, snapshot(id, "player-b"));
            } catch (ProvenanceDoor.Refused e) {
                refused++;
            }
        }
        assertThat(refused).isEqualTo(2);

        Diagnosis diagnosis = api.diagnosis(ROOM);
        assertThat(diagnosis.rootCause()).isEqualTo(RootCause.CONSUMER_THROTTLING);
        assertThat(diagnosis.escalations().stream().anyMatch(e -> e.check() == Diagnosis.Check.UNCORROBORATED))
                .as("one player's slowdown is held for a person").isEqualTo(true);
    }

    /** Two real accounts, each with its own token, agree. From their reports alone that could be collusion, so a person decides. */
    @Test
    void twoRealAccountsDontCorroborateACauseThatAffectsEveryone() {
        Api api = api(new ProvenanceProperties(true, SERVER_KEY, "aws-key", SECRET));
        startGame(api);
        for (String player : List.of("player-a", "player-b")) {
            api.ingest(null, token(player), snapshot("s-" + player + "-1", player));
            api.ingest(null, token(player), snapshot("s-" + player + "-2", player));
        }
        Diagnosis diagnosis = api.diagnosis(ROOM);
        assertThat(diagnosis.rootCause()).isEqualTo(RootCause.CONSUMER_THROTTLING);
        assertThat(diagnosis.escalations().stream().anyMatch(e -> e.check() == Diagnosis.Check.UNCORROBORATED))
                .as("two players' slowdown is held for a person").isEqualTo(true);
    }

    /** /repair-decisions explains /recovery-plan: same repairs, and every decision names its reasons and evidence. */
    @Test
    void repairDecisionsExplainTheRepairPlan() {
        Api api = api(new ProvenanceProperties(true, SERVER_KEY, "aws-key", SECRET));
        startGame(api);
        api.ingest(null, token("player-a"), snapshot("s-1", "player-a"));
        api.ingest(null, token("player-a"), snapshot("s-2", "player-a"));

        List<RepairDecision> decisions = api.controller().repairDecisions(ROOM);
        assertThat(decisions.isEmpty()).isEqualTo(false);
        decisions.forEach(EvidenceGateTest::explains);
        assertThat(api.controller().recoveryPlan(ROOM)).isEqualTo(EvidenceGate.plan(decisions));
        assertThat(decisions.get(0).policyVersion()).isEqualTo("evidence-gate/2 (fresh-record)");
    }

    /** The app's controller, and the detector behind it so tests can read the provenance it recorded. */
    private record Api(EventIngestController controller, EventDropDetector detector) {
        void ingest(String key, String playerToken, GameEventRequest event) {
            controller.ingest(key, playerToken, event);
        }

        Diagnosis diagnosis(String room) {
            return controller.diagnosis(room);
        }

        org.springframework.http.ResponseEntity<Map<String, String>> refused(ProvenanceDoor.Refused refused) {
            return controller.refused(refused);
        }
    }

    private static Api api(ProvenanceProperties provenance) {
        EventDropDetector detector = new EventDropDetector(new EventLensProperties(2_500, 500, 0), new SuggestionCatalog(),
                Clock.fixed(NOW, ZoneOffset.UTC), 0, RetentionProperties.DEFAULT, room -> SystemOfRecord.NONE);
        return new Api(new EventIngestController(detector, new RecoveryPlanner(),
                new DiagnosisService(new DiagnosisProperties("", 0.6)), new ProvenanceDoor(provenance)), detector);
    }

    /** The server opens a turn on the gameplay screen, so the players' screens match it. */
    private static void startGame(Api api) {
        api.ingest(SERVER_KEY, null, new GameEventRequest(ROOM, ROOM, "backend", GameEventType.TURN_STARTED,
                EventSource.BACKEND_MODERATOR, EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED,
                "t-1", 1, "game-1", "player-a", "turn-1", 1, "GAMEPLAY", NOW, Map.of()));
    }

    /** A screen report backdated 7 s: the slowdown symptom. */
    private static GameEventRequest snapshot(String id, String claimedPlayer) {
        return new GameEventRequest(ROOM, ROOM, claimedPlayer == null ? "app" : claimedPlayer, GameEventType.SCREEN_SNAPSHOT,
                EventSource.ANDROID_CLIENT, EventChannel.MOBILE_STATE, ParticipantRole.PARTICIPANT, EventStage.CLIENT_CREATED,
                id, 1, "game-1", claimedPlayer, null, 1, "GAMEPLAY", NOW.minusSeconds(7), Map.of());
    }

    private static String token(String player) {
        return ProvenanceDoor.playerToken(SECRET, ROOM, player);
    }

    private static Set<String> onlyReporter(Api api) {
        List<FindingProvenance> provenance = api.detector().provenanceFor(ROOM);
        assertThat(provenance.size() > 0).as("a finding to trace").isEqualTo(true);
        return provenance.get(0).appReporters();
    }
}
