package com.eventlens.diagnosis;

import com.eventlens.model.DropClassification;
import com.eventlens.recovery.RecoveryActionType;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The underlying problems behind a burst of findings. Each one shows up as several symptoms at once,
 * and symptoms overlap between causes (reordering appears in both a connection flap and a chat
 * flood; late events in both consumer throttling and a chat flood). Diagnosis is weighing which
 * cause explains the whole set best.
 */
public enum RootCause {
    CLIENT_CONNECTION_FLAP(
            "A player's phone lost its connection for a few seconds. Sends made during the outage never reached the server, the app retried them after reconnecting (duplicates), and events arrived out of order.",
            EnumSet.of(DropClassification.NETWORK_OR_GATEWAY_DROP, DropClassification.DUPLICATE_EVENT),
            EnumSet.of(DropClassification.OUT_OF_ORDER_EVENT, DropClassification.CLIENT_DISPATCH_DROP),
            List.of(RecoveryActionType.RETRY_FROM_CLIENT_OUTBOX, RecoveryActionType.RESEQUENCE)),
    CONSUMER_THROTTLING(
            "The Lambda consumers are throttled, so the SQS queue is backing up and gameplay events reach the backend late.",
            EnumSet.of(DropClassification.LAMBDA_THROTTLE_OR_SQS_BACKLOG, DropClassification.LATE_EVENT),
            EnumSet.of(DropClassification.SEQUENCE_GAP),
            List.of(RecoveryActionType.SCALE_CONSUMER)),
    EVALUATOR_FAILURE(
            "The answer-scoring service is failing: submitted answers are not being evaluated, and failed invocations land in the dead-letter queue.",
            EnumSet.of(DropClassification.MISSING_BACKEND_RESPONSE, DropClassification.DLQ_RECOVERY_REQUIRED),
            EnumSet.of(DropClassification.LAMBDA_CONSUMER_FAILURE),
            List.of(RecoveryActionType.REQUEST_REEVALUATION, RecoveryActionType.REPLAY_FROM_DLQ)),
    APP_BACKGROUNDED(
            "A player's app went to the background and came back showing stale state: the wrong screen and an out-of-date local moderator.",
            EnumSet.of(DropClassification.STALE_CLIENT_SCREEN, DropClassification.MODERATOR_STATE_DRIFT),
            EnumSet.of(DropClassification.SEQUENCE_GAP),
            List.of(RecoveryActionType.PUSH_STATE_SNAPSHOT)),
    CHAT_FLOOD(
            "A surge of viewer chat on the shared IVS channel is reordering chat and delaying and reordering the gameplay events that share it.",
            EnumSet.of(DropClassification.CHAT_ORDER_DRIFT, DropClassification.OUT_OF_ORDER_EVENT),
            EnumSet.of(DropClassification.LATE_EVENT),
            List.of(RecoveryActionType.RESEQUENCE_CHAT, RecoveryActionType.RESEQUENCE)),
    PIPELINE_ROUTING_FAILURE(
            "EventBridge is matching events but not delivering them to SQS, so they never reach the backend and players see gaps.",
            EnumSet.of(DropClassification.EVENTBRIDGE_TO_SQS_DROP),
            EnumSet.of(DropClassification.SEQUENCE_GAP),
            List.of(RecoveryActionType.REDRIVE_EVENTBRIDGE, RecoveryActionType.REPLAY_EVENTS));

    private final String description;
    private final Set<DropClassification> primarySymptoms;
    private final Set<DropClassification> secondarySymptoms;
    private final List<RecoveryActionType> actions;

    RootCause(String description, Set<DropClassification> primarySymptoms, Set<DropClassification> secondarySymptoms,
              List<RecoveryActionType> actions) {
        this.description = description;
        this.primarySymptoms = primarySymptoms;
        this.secondarySymptoms = secondarySymptoms;
        this.actions = actions;
    }

    public String description() {
        return description;
    }

    public Set<DropClassification> primarySymptoms() {
        return primarySymptoms;
    }

    public Set<DropClassification> secondarySymptoms() {
        return secondarySymptoms;
    }

    /** Findings of these classifications count as evidence for this cause. */
    public boolean explains(DropClassification classification) {
        return primarySymptoms.contains(classification) || secondarySymptoms.contains(classification);
    }

    public List<RecoveryActionType> actions() {
        return actions;
    }
}
