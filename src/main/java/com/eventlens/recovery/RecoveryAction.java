package com.eventlens.recovery;

import com.eventlens.model.DropClassification;

import java.util.List;

/**
 * A concrete repair for one finding.
 *
 * @param type        what to do
 * @param trigger     the classification of the finding that caused it
 * @param streamId    the affected stream (game room)
 * @param eventId     the event the finding was raised on
 * @param sequences   sequence numbers to replay (REPLAY_EVENTS), otherwise empty
 * @param turnIds     turns to re-evaluate (REQUEST_REEVALUATION), otherwise empty
 * @param automatic   true if it can run without a person deciding; false means escalate
 * @param rationale   why this action, in one sentence
 */
public record RecoveryAction(
        RecoveryActionType type,
        DropClassification trigger,
        String streamId,
        String eventId,
        List<Long> sequences,
        List<String> turnIds,
        boolean automatic,
        String rationale
) {
}
