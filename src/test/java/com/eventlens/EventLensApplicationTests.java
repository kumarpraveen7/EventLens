package com.eventlens;

import com.eventlens.api.EventIngestController;
import com.eventlens.config.CheckpointProperties;
import com.eventlens.config.EventLensProperties;
import com.eventlens.config.ProvenanceProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.PendingGapSweeper;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisService;
import com.eventlens.diagnosis.Incident;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.provenance.ProvenanceDoor;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the Spring wiring: config binding (incl. reorder-window-ms, the diagnosis, checkpoint,
 * retention and provenance settings), the scheduled gap sweeper, that diagnosis defaults to the
 * rule-based diagnoser, and that the API's repair plan and diagnosis go through the provenance guard.
 */
@SpringBootTest
class EventLensApplicationTests {

    @Autowired
    private EventLensProperties properties;

    @Autowired
    private PendingGapSweeper sweeper;

    @Autowired
    private DiagnosisService diagnosisService;

    @Autowired
    private CheckpointProperties checkpoint;

    @Autowired
    private RetentionProperties retention;

    @Autowired
    private ProvenanceProperties provenance;

    @Autowired
    private EventIngestController controller;

    @Test
    void contextLoadsWithReorderWindowConfig() {
        assertThat(properties.reorderWindowMs()).isEqualTo(0);
        assertThat(properties.lateEventThresholdMs()).isEqualTo(2500);
        sweeper.sweep();
    }

    @Test
    void diagnosisDefaultsToRulesAndHandlesAQuietStream() {
        assertThat(diagnosisService.description()).isEqualTo("rules");

        Diagnosis diagnosis = diagnosisService.diagnose(new Incident("quiet-room", List.of()));

        assertThat(diagnosis.rootCause() == null).isEqualTo(true);
        assertThat(diagnosis.escalate()).isEqualTo(true);
    }

    @Test
    void checkpointAndRetentionSettingsBind() {
        assertThat(checkpoint.deadlineMs()).isEqualTo(2000);
        assertThat(retention.effectiveMaxEventIds()).isEqualTo(10_000);
        assertThat(retention.effectiveIdleTtlMs()).isEqualTo(3_600_000);
    }

    /** The cheater demo scenario through the controller bean: the API won't re-score a turn the server already scored. */
    @Test
    void theApiWillNotRescoreATurnTheServerAlreadyScored() {
        String room = "spring-cheater-" + System.nanoTime();
        // Works whether or not the door is enforced in this environment.
        String serverKey = provenance.enforce() ? provenance.serverKey() : null;
        String secret = provenance.playerTokenSecret();
        String playerA = provenance.enforce() && secret != null && !secret.isBlank()
                ? ProvenanceDoor.playerToken(secret, room, "player-a") : null;
        controller.ingest(serverKey, null, event(room, "e1", GameEventType.TURN_STARTED, true, 1, "turn-1", "player-a"));
        controller.ingest(serverKey, null, event(room, "e2", GameEventType.ANSWER_SUBMITTED, true, 2, "turn-1", "player-a"));
        controller.ingest(serverKey, null, event(room, "e3", GameEventType.SCORE_UPDATED, true, 3, "turn-1", "player-a"));
        controller.ingest(serverKey, null, event(room, "e4", GameEventType.TURN_STARTED, true, 4, "turn-2", "player-b"));
        controller.ingest(null, playerA, event(room, "e5", GameEventType.RESULT_WAIT_TIMEOUT, false, 1, "turn-1", "player-a"));

        List<RecoveryActionType> plan = controller.recoveryPlan(room).stream().map(RecoveryAction::type).toList();
        assertThat(plan.contains(RecoveryActionType.REQUEST_REEVALUATION)).isEqualTo(false);
        Diagnosis diagnosis = controller.diagnosis(room);
        assertThat(diagnosis.escalate()).isEqualTo(true);
        assertThat(diagnosis.escalations().stream().anyMatch(e -> e.check() == Diagnosis.Check.CONTRADICTED_BY_SERVER)).isEqualTo(true);
    }

    private static GameEventRequest event(String room, String id, GameEventType type, boolean fromServer, long sequence,
                                          String turnId, String participantId) {
        return new GameEventRequest(room, room, fromServer ? "backend" : participantId, type,
                fromServer ? EventSource.BACKEND_MODERATOR : EventSource.ANDROID_CLIENT,
                fromServer ? EventChannel.GAME_BACKEND : EventChannel.CUSTOM_WEBSOCKET,
                fromServer ? ParticipantRole.MODERATOR : ParticipantRole.PARTICIPANT,
                fromServer ? EventStage.SERVER_PROCESSED : EventStage.CLIENT_CREATED,
                room + "-" + id, sequence, room + "-game", participantId, turnId, 1, null, Instant.now(), Map.of());
    }
}
