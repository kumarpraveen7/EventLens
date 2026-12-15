package com.eventlens.recovery;

/**
 * What to do about a finding. Grouped by who carries it out: the backend sends something to the
 * affected clients, the client fixes itself locally, the delivery pipeline re-drives an event, or
 * nothing can be done after the fact.
 */
public enum RecoveryActionType {
    /** Backend re-sends the listed sequence numbers from its event log. */
    REPLAY_EVENTS,
    /** Backend pushes its authoritative room state; the client replaces its local view with it. */
    PUSH_STATE_SNAPSHOT,
    /** Backend re-runs evaluation for turns whose answer was never scored, and broadcasts the result. */
    REQUEST_REEVALUATION,
    /** Backend tells the client to tear down audio/video publication. */
    STOP_MEDIA,

    /** Client drops the second copy (it applies events by sequence number, so this needs no message). */
    DISCARD_DUPLICATE,
    /** Client holds early events and applies them in sequence order (no message needed). */
    RESEQUENCE,
    /** Client re-sorts its chat list by chat sequence. */
    RESEQUENCE_CHAT,
    /** Client re-sends the event from its persisted outbox. */
    RETRY_FROM_CLIENT_OUTBOX,

    /** Re-drive the event from EventBridge (retry policy / archive replay). */
    REDRIVE_EVENTBRIDGE,
    /** Replay the event from the dead-letter queue, idempotently. */
    REPLAY_FROM_DLQ,
    /** Re-run the server handler from the persisted raw event. */
    REPROCESS_EVENT,
    /** Re-send the ACK so the client can mark the event delivered. */
    RESEND_ACK,
    /** Add consumer capacity; needs an operator or autoscaling policy, not a per-event fix. */
    SCALE_CONSUMER,

    /** The event did arrive, just late; nothing to repair. */
    NO_ACTION
}
