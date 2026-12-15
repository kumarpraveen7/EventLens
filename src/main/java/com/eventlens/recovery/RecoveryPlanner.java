package com.eventlens.recovery;

import com.eventlens.model.EventFinding;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Maps each finding to the repair its classification calls for. Deterministic by design: these are
 * the fixes that must happen within a few hundred milliseconds, the same way every time, while the
 * game is running. Judgement calls (correlating many findings into one root cause, choosing an
 * infrastructure change) belong to a slower diagnosis layer on top of this, not here.
 */
@Component
public class RecoveryPlanner {

    public RecoveryAction planFor(EventFinding finding) {
        return switch (finding.classification()) {
            case SEQUENCE_GAP -> action(RecoveryActionType.REPLAY_EVENTS, finding, finding.missingSequences(), List.of(), true,
                    "The missing sequence numbers were emitted but never delivered; re-send them from the event log.");
            case DUPLICATE_EVENT -> action(RecoveryActionType.DISCARD_DUPLICATE, finding, true,
                    "The event was already applied; applying it again would double its effect.");
            case OUT_OF_ORDER_EVENT -> action(RecoveryActionType.RESEQUENCE, finding, true,
                    "Hold later events until this one is applied, so state changes happen in sequence order.");
            case LATE_EVENT -> action(RecoveryActionType.NO_ACTION, finding, true,
                    "The event arrived; lateness cannot be repaired after the fact. Track it as a latency signal.");
            case CLIENT_DISPATCH_DROP, NETWORK_OR_GATEWAY_DROP -> action(RecoveryActionType.RETRY_FROM_CLIENT_OUTBOX, finding, true,
                    "The event left the app's queue but never reached the server; re-send it from the persisted outbox.");
            case EVENTBRIDGE_TO_SQS_DROP -> action(RecoveryActionType.REDRIVE_EVENTBRIDGE, finding, true,
                    "EventBridge matched the event but it never reached SQS; re-drive it from EventBridge.");
            case LAMBDA_THROTTLE_OR_SQS_BACKLOG -> action(RecoveryActionType.SCALE_CONSUMER, finding, false,
                    "The event is queued but not being consumed; this is a capacity problem, not a lost event.");
            case LAMBDA_CONSUMER_FAILURE, DLQ_RECOVERY_REQUIRED -> action(RecoveryActionType.REPLAY_FROM_DLQ, finding, true,
                    "The consumer failed on this event; replay it from the dead-letter queue with an idempotency key.");
            case SERVER_PROCESSING_DROP -> action(RecoveryActionType.REPROCESS_EVENT, finding, true,
                    "The server received the event but did not finish processing it; re-run the handler from the stored raw event.");
            case ACK_DELIVERY_DROP -> action(RecoveryActionType.RESEND_ACK, finding, true,
                    "The event was processed but the client never saw the ACK; re-send it so the client stops retrying.");
            case MISSING_BACKEND_RESPONSE -> action(RecoveryActionType.REQUEST_REEVALUATION, finding, List.of(),
                    unresolvedTurnIds(finding), true,
                    "The answer was submitted but never scored; re-run evaluation and broadcast the result.");
            case STALE_TURN_RESULT, MODERATOR_STATE_DRIFT, STALE_CLIENT_SCREEN, ROUND_DIALOG_OVERLAP,
                 GUEST_PARTICIPATION_BYPASS -> action(RecoveryActionType.PUSH_STATE_SNAPSHOT, finding, true,
                    "The client's view no longer matches the backend's; replace it with the authoritative room state.");
            case AUDIO_LEAK_AFTER_GAME_END -> action(RecoveryActionType.STOP_MEDIA, finding, true,
                    "The game ended but media is still being published; tear it down.");
            case CHAT_ORDER_DRIFT -> action(RecoveryActionType.RESEQUENCE_CHAT, finding, true,
                    "Chat arrived out of order; sort it by chat sequence.");
            case HEALTHY -> action(RecoveryActionType.NO_ACTION, finding, true, "Nothing to repair.");
        };
    }

    public List<RecoveryAction> planFor(List<EventFinding> findings) {
        return findings.stream().map(this::planFor).toList();
    }

    @SuppressWarnings("unchecked")
    private static List<String> unresolvedTurnIds(EventFinding finding) {
        Object value = finding.details() == null ? null : finding.details().get("unresolvedTurnIds");
        return value instanceof List<?> list ? (List<String>) list : List.of();
    }

    private static RecoveryAction action(RecoveryActionType type, EventFinding finding, boolean automatic, String rationale) {
        return action(type, finding, List.of(), List.of(), automatic, rationale);
    }

    private static RecoveryAction action(RecoveryActionType type, EventFinding finding, List<Long> sequences,
                                         List<String> turnIds, boolean automatic, String rationale) {
        return new RecoveryAction(type, finding.classification(), finding.streamId(), finding.eventId(),
                sequences == null ? List.of() : List.copyOf(sequences), List.copyOf(turnIds), automatic, rationale);
    }
}
