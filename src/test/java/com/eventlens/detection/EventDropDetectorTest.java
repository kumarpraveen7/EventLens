package com.eventlens.detection;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.model.DropClassification;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.model.StreamAnalysis;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EventDropDetectorTest {
    private final Instant now = Instant.parse("2026-06-13T05:00:00Z");
    private final EventDropDetector detector = new EventDropDetector(
            new EventLensProperties(1000, 50, 0),
            new SuggestionCatalog(),
            Clock.fixed(now, ZoneOffset.UTC)
    );

    @Test
    void detectsMissingSequenceGap() {
        detector.ingest(event("evt-1", 1, now));

        List<EventFinding> findings = detector.ingest(event("evt-3", 3, now));

        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).classification()).isEqualTo(DropClassification.SEQUENCE_GAP);
        assertThat(findings.get(0).missingSequences()).containsExactly(2L);
    }

    @Test
    void detectsDuplicateEventIdAndSequence() {
        detector.ingest(event("evt-1", 1, now));

        List<EventFinding> findings = detector.ingest(event("evt-1", 1, now));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .containsExactly(DropClassification.DUPLICATE_EVENT, DropClassification.DUPLICATE_EVENT);
    }

    @Test
    void detectsLateEvent() {
        List<EventFinding> findings = detector.ingest(event("evt-1", 1, now.minusSeconds(5)));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .contains(DropClassification.LATE_EVENT);
    }

    @Test
    void buildsStreamAnalysis() {
        detector.ingest(event("evt-1", 1, now));
        detector.ingest(event("evt-4", 4, now));

        StreamAnalysis analysis = detector.analysisFor("room-42:player-a");

        assertThat(analysis.lastSequence()).isEqualTo(4);
        assertThat(analysis.missingEventCount()).isEqualTo(2);
        assertThat(analysis.recentFindings()).hasSize(1);
    }

    @Test
    void classifiesLikelyNetworkDropFromLifecycleTelemetry() {
        List<EventFinding> findings = detector.ingest(event("evt-1", GameEventType.ANSWER_SUBMITTED, 1, now, EventStage.CLIENT_SENT));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .contains(DropClassification.NETWORK_OR_GATEWAY_DROP);
    }

    @Test
    void classifiesEventBridgeToSqsDrop() {
        List<EventFinding> findings = detector.ingest(event("evt-1", GameEventType.BUZZ_IN, 1, now, EventStage.EVENTBRIDGE_RECEIVED));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .contains(DropClassification.EVENTBRIDGE_TO_SQS_DROP);
    }

    @Test
    void detectsGuestParticipationBypass() {
        List<EventFinding> findings = detector.ingest(event(
                "evt-1",
                GameEventType.BUZZ_IN,
                1,
                now,
                EventStage.SERVER_RECEIVED,
                ParticipantRole.GUEST,
                "guest-1",
                "turn-1",
                "GAMEPLAY"
        ));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .contains(DropClassification.GUEST_PARTICIPATION_BYPASS);
    }

    @Test
    void detectsStalePreviousPlayerResult() {
        detector.ingest(event("turn-started", GameEventType.TURN_STARTED, 1, now, EventStage.SERVER_PROCESSED));

        List<EventFinding> findings = detector.ingest(event(
                "result-old",
                GameEventType.ANSWER_VALIDATED,
                2,
                now,
                EventStage.SERVER_PROCESSED,
                ParticipantRole.PARTICIPANT,
                "player-b",
                "turn-old",
                "GAMEPLAY"
        ));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .contains(DropClassification.STALE_TURN_RESULT);
    }

    @Test
    void detectsStaleScreenAfterResume() {
        detector.ingest(event("game-ended", GameEventType.GAME_ENDED, 1, now, EventStage.SERVER_PROCESSED));

        List<EventFinding> findings = detector.ingest(event(
                "resume",
                GameEventType.APP_FOREGROUNDED,
                2,
                now,
                EventStage.SERVER_PROCESSED,
                ParticipantRole.PARTICIPANT,
                "player-a",
                "turn-1",
                "GAMEPLAY"
        ));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .contains(DropClassification.STALE_CLIENT_SCREEN);
    }

    @Test
    void newTurnWhilePreviousAnswerIsUnresolvedIsAMissingBackendResponse() {
        detector.ingest(event("t1-answer", GameEventType.ANSWER_SUBMITTED, 1, now, EventStage.SERVER_PROCESSED,
                ParticipantRole.PARTICIPANT, "player-a", "turn-1", "GAMEPLAY"));

        List<EventFinding> findings = detector.ingest(event("t2-start", GameEventType.TURN_STARTED, 2, now,
                EventStage.SERVER_PROCESSED, ParticipantRole.PARTICIPANT, "player-b", "turn-2", "GAMEPLAY"));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .contains(DropClassification.MISSING_BACKEND_RESPONSE);
        EventFinding missing = findings.stream()
                .filter(f -> f.classification() == DropClassification.MISSING_BACKEND_RESPONSE)
                .findFirst()
                .orElseThrow();
        assertThat(missing.details().get("unresolvedTurnIds")).isEqualTo(List.of("turn-1"));
    }

    @Test
    void ownTurnTranscriptArrivingBeforeTurnStartIsNotAMissingBackendResponse() {
        // Found by the fault-injection evaluation: a reordered transcript chunk for the turn that is
        // about to start used to be mistaken for an unresolved answer from a previous turn.
        detector.ingest(event("t2-chunk", GameEventType.TRANSCRIPT_CHUNK, 1, now, EventStage.SERVER_PROCESSED,
                ParticipantRole.PARTICIPANT, "player-a", "turn-2", "GAMEPLAY"));

        List<EventFinding> findings = detector.ingest(event("t2-start", GameEventType.TURN_STARTED, 2, now,
                EventStage.SERVER_PROCESSED, ParticipantRole.PARTICIPANT, "player-a", "turn-2", "GAMEPLAY"));

        assertThat(findings)
                .extracting(EventFinding::classification)
                .doesNotContain(DropClassification.MISSING_BACKEND_RESPONSE);
    }

    @Test
    void reorderWindowAbsorbsAGapThatFillsInTime() {
        EventDropDetector windowed = windowedDetector(500);
        windowed.ingest(event("evt-1", 1, now));

        assertThat(windowed.ingest(event("evt-3", 3, now))).hasSize(0);
        assertThat(windowed.ingest(event("evt-2", 2, now)))
                .extracting(EventFinding::classification)
                .containsExactly(DropClassification.OUT_OF_ORDER_EVENT);
        assertThat(windowed.expirePendingGaps(now.plusSeconds(10))).hasSize(0);
    }

    @Test
    void reorderWindowDeclaresTheGapAtTheDeadline() {
        EventDropDetector windowed = windowedDetector(500);
        windowed.ingest(event("evt-1", 1, now));
        windowed.ingest(event("evt-3", 3, now));

        assertThat(windowed.expirePendingGaps(now.plusMillis(499))).hasSize(0);
        List<EventFinding> declared = windowed.expirePendingGaps(now.plusMillis(500));

        assertThat(declared).extracting(EventFinding::classification).containsExactly(DropClassification.SEQUENCE_GAP);
        assertThat(declared.get(0).missingSequences()).containsExactly(2L);
        assertThat(declared.get(0).detectedAt()).isEqualTo(now.plusMillis(500));
        assertThat(windowed.analysisFor("room-42:player-a").missingEventCount()).isEqualTo(1);
    }

    @Test
    void eventArrivingAfterTheWindowClosedIsReportedAsGapThenOutOfOrder() {
        EventDropDetector windowed = windowedDetector(500);
        windowed.ingest(event("evt-1", 1, now));
        windowed.ingest(event("evt-3", 3, now));
        windowed.expirePendingGaps(now.plusMillis(600));

        assertThat(windowed.ingest(event("evt-2", 2, now)))
                .extracting(EventFinding::classification)
                .containsExactly(DropClassification.OUT_OF_ORDER_EVENT);
        assertThat(windowed.analysisFor("room-42:player-a").missingEventCount()).isEqualTo(1);
    }

    /** One message reported at every hop as it moves through AWS, in order, as a real deployment would. */
    private static final List<EventStage> JOURNEY = List.of(EventStage.CLIENT_QUEUED, EventStage.CLIENT_SENT,
            EventStage.EVENTBRIDGE_RECEIVED, EventStage.SQS_ENQUEUED, EventStage.LAMBDA_STARTED, EventStage.LAMBDA_COMPLETED,
            EventStage.SERVER_RECEIVED, EventStage.SERVER_PROCESSED, EventStage.ACK_SENT, EventStage.CLIENT_ACKED);

    @Test
    void withoutACheckpointDeadlineEveryHopOfAHealthyMessageIsReportedAsADrop() {
        List<EventFinding> findings = new java.util.ArrayList<>();
        for (EventStage stage : JOURNEY) {
            findings.addAll(detector.ingest(event("msg-1", GameEventType.BUZZ_IN, 1, now, stage)));
        }

        // The weakness this deadline fixes: each stage arrives before the next one exists yet.
        assertThat(findings.size()).isEqualTo(7);
    }

    @Test
    void aCheckpointDeadlineLetsAHealthyMessageThroughHopByHop() {
        EventDropDetector withDeadline = checkpointDetector(2_000);
        List<EventFinding> findings = new java.util.ArrayList<>();
        for (EventStage stage : JOURNEY) {
            findings.addAll(withDeadline.ingest(event("msg-1", GameEventType.BUZZ_IN, 1, now, stage)));
        }
        findings.addAll(withDeadline.expirePendingGaps(now.plusSeconds(10)));

        assertThat(findings.size()).isEqualTo(0);
        assertThat(withDeadline.analysisFor("room-42:player-a").lifecycleDropSuspicions()).isEqualTo(0);
    }

    @Test
    void aMessageStuckInTheQueueIsReportedOnceItsDeadlinePasses() {
        EventDropDetector withDeadline = checkpointDetector(2_000);
        List<EventFinding> findings = new java.util.ArrayList<>();
        for (EventStage stage : JOURNEY.subList(0, 4)) { // reaches SQS, never picked up by Lambda
            findings.addAll(withDeadline.ingest(event("msg-1", GameEventType.BUZZ_IN, 1, now, stage)));
        }
        assertThat(findings.size()).isEqualTo(0);
        assertThat(withDeadline.expirePendingGaps(now.plusMillis(1_999)).size()).isEqualTo(0);

        // Two checkpoints are still open: Lambda never picked it up, so the server never received it either.
        List<EventFinding> declared = withDeadline.expirePendingGaps(now.plusMillis(2_000));
        assertThat(declared)
                .extracting(EventFinding::classification)
                .containsExactly(DropClassification.NETWORK_OR_GATEWAY_DROP, DropClassification.LAMBDA_THROTTLE_OR_SQS_BACKLOG);
        assertThat(declared)
                .extracting(EventFinding::detectedAt)
                .containsExactly(now.plusMillis(2_000), now.plusMillis(2_000));
        assertThat(withDeadline.expirePendingGaps(now.plusSeconds(10)).size()).isEqualTo(0);
    }

    @Test
    void aDeadLetterIsStillReportedAtOnce() {
        EventDropDetector withDeadline = checkpointDetector(2_000);

        assertThat(withDeadline.ingest(event("msg-1", GameEventType.BUZZ_IN, 1, now, EventStage.DLQ_WRITTEN)))
                .extracting(EventFinding::classification)
                .containsExactly(DropClassification.DLQ_RECOVERY_REQUIRED);
    }

    @Test
    void aRoomRemembersOnlyItsRecentEvents() {
        EventDropDetector bounded = boundedDetector(0);
        for (int i = 1; i <= 1_000; i++) {
            assertThat(bounded.ingest(event("evt-" + i, GameEventType.BUZZ_IN, i, now, EventStage.SERVER_PROCESSED)).size()).isEqualTo(0);
        }

        // A recent event sent again is still recognised, by its id and by its sequence number...
        assertThat(bounded.ingest(event("evt-990", GameEventType.BUZZ_IN, 990, now, EventStage.SERVER_PROCESSED)))
                .extracting(EventFinding::classification)
                .containsExactly(DropClassification.DUPLICATE_EVENT, DropClassification.DUPLICATE_EVENT);
        // ...one from 1,000 events ago is beyond the 100 remembered: only its lateness is noticed.
        assertThat(bounded.ingest(event("evt-1", GameEventType.BUZZ_IN, 1, now, EventStage.SERVER_PROCESSED)))
                .extracting(EventFinding::classification)
                .containsExactly(DropClassification.OUT_OF_ORDER_EVENT);
    }

    @Test
    void anIdleRoomIsForgottenOnceNothingIsPending() {
        EventDropDetector bounded = boundedDetector(1_000);
        bounded.ingest(event("evt-1", GameEventType.BUZZ_IN, 1, now, EventStage.SERVER_PROCESSED));
        bounded.ingest(event("evt-3", GameEventType.BUZZ_IN, 3, now, EventStage.SERVER_PROCESSED)); // gap 2, still in its window

        assertThat(bounded.evictIdleStreams(now.plusSeconds(120))).as("a gap is still pending").isEqualTo(0);
        assertThat(bounded.expirePendingGaps(now.plusSeconds(120))).extracting(EventFinding::classification)
                .containsExactly(DropClassification.SEQUENCE_GAP);
        assertThat(bounded.evictIdleStreams(now.plusMillis(59_999))).as("idle for less than a minute").isEqualTo(0);
        assertThat(bounded.evictIdleStreams(now.plusSeconds(60))).as("idle for a minute").isEqualTo(1);
        assertThat(bounded.analysisFor("room-42:player-a").totalEventsSeen()).isEqualTo(0);
        assertThat(bounded.provenanceFor("room-42:player-a").size()).isEqualTo(0);
    }

    /** Remembers 100 events per room and forgets a room after a minute idle. */
    private EventDropDetector boundedDetector(long reorderWindowMs) {
        return new EventDropDetector(new EventLensProperties(1000, 50, reorderWindowMs), new SuggestionCatalog(),
                Clock.fixed(now, ZoneOffset.UTC), 0, new RetentionProperties(100, 60_000), streamId -> SystemOfRecord.NONE);
    }

    private EventDropDetector checkpointDetector(long deadlineMs) {
        return new EventDropDetector(new EventLensProperties(1000, 50, 0), new SuggestionCatalog(),
                Clock.fixed(now, ZoneOffset.UTC), deadlineMs);
    }

    private EventDropDetector windowedDetector(long reorderWindowMs) {
        return new EventDropDetector(
                new EventLensProperties(1000, 50, reorderWindowMs),
                new SuggestionCatalog(),
                Clock.fixed(now, ZoneOffset.UTC)
        );
    }

    private GameEventRequest event(String eventId, long sequence, Instant occurredAt) {
        return event(eventId, GameEventType.ANSWER_SUBMITTED, sequence, occurredAt, EventStage.SERVER_PROCESSED);
    }

    private GameEventRequest event(String eventId, GameEventType type, long sequence, Instant occurredAt, EventStage stage) {
        return event(eventId, type, sequence, occurredAt, stage, ParticipantRole.PARTICIPANT, "player-a", "turn-1", "GAMEPLAY");
    }

    private GameEventRequest event(
            String eventId,
            GameEventType type,
            long sequence,
            Instant occurredAt,
            EventStage stage,
            ParticipantRole role,
            String participantId,
            String turnId,
            String screen
    ) {
        return new GameEventRequest(
                "room-42:player-a",
                "room-42",
                participantId,
                type,
                stage == EventStage.EVENTBRIDGE_RECEIVED ? EventSource.IVS_EVENTBRIDGE : EventSource.BACKEND_MODERATOR,
                stage == EventStage.EVENTBRIDGE_RECEIVED ? EventChannel.EVENTBRIDGE : EventChannel.GAME_BACKEND,
                role,
                stage,
                eventId,
                sequence,
                "game-42",
                participantId,
                turnId,
                1,
                screen,
                occurredAt,
                Map.of("answer", "sample")
        );
    }
}
