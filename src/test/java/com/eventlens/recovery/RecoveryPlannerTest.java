package com.eventlens.recovery;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventSeverity;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryPlannerTest {
    private final RecoveryPlanner planner = new RecoveryPlanner();

    @Test
    void everyClassificationHasAPlan() {
        for (DropClassification classification : DropClassification.values()) {
            RecoveryAction action = planner.planFor(finding(classification, List.of(), Map.of()));
            assertThat(action.trigger()).isEqualTo(classification);
            assertThat(action.rationale().isBlank()).isEqualTo(false);
        }
    }

    @Test
    void sequenceGapReplaysExactlyTheMissingSequences() {
        RecoveryAction action = planner.planFor(finding(DropClassification.SEQUENCE_GAP, List.of(4L, 5L), Map.of()));

        assertThat(action.type()).isEqualTo(RecoveryActionType.REPLAY_EVENTS);
        assertThat(action.sequences()).containsExactly(4L, 5L);
    }

    @Test
    void missingBackendResponseReevaluatesTheUnresolvedTurn() {
        RecoveryAction action = planner.planFor(finding(DropClassification.MISSING_BACKEND_RESPONSE, List.of(),
                Map.of("unresolvedTurnIds", List.of("turn-3"))));

        assertThat(action.type()).isEqualTo(RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(action.turnIds()).containsExactly("turn-3");
    }

    @Test
    void clientStateDriftIsRepairedWithAnAuthoritativeSnapshot() {
        for (DropClassification drift : List.of(DropClassification.STALE_TURN_RESULT, DropClassification.MODERATOR_STATE_DRIFT,
                DropClassification.STALE_CLIENT_SCREEN, DropClassification.ROUND_DIALOG_OVERLAP,
                DropClassification.GUEST_PARTICIPATION_BYPASS)) {
            assertThat(planner.planFor(finding(drift, List.of(), Map.of())).type()).isEqualTo(RecoveryActionType.PUSH_STATE_SNAPSHOT);
        }
    }

    @Test
    void consumerBacklogEscalatesInsteadOfActingAutomatically() {
        RecoveryAction action = planner.planFor(finding(DropClassification.LAMBDA_THROTTLE_OR_SQS_BACKLOG, List.of(), Map.of()));

        assertThat(action.type()).isEqualTo(RecoveryActionType.SCALE_CONSUMER);
        assertThat(action.automatic()).isEqualTo(false);
    }

    private EventFinding finding(DropClassification classification, List<Long> missing, Map<String, Object> details) {
        return new EventFinding(classification, EventSeverity.WARNING, "room-1", "evt-1", 7, missing, "reason",
                "fix", Instant.parse("2027-01-10T18:00:00Z"), details);
    }
}
