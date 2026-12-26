package com.eventlens.provenance;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventSeverity;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ProvenanceTrackerTest {

    @Test
    void turnsWaitingForAScoreAreBounded() {
        ProvenanceTracker tracker = new ProvenanceTracker(SystemOfRecord.NONE, 50);
        // Scores stop arriving: 1,000 turns are answered and never scored.
        for (int t = 1; t <= 1_000; t++) {
            tracker.observe(answer("a-" + t, "turn-" + t), Reporter.SERVER, List.of());
        }
        assertThat(tracker.turnsWaiting()).isEqualTo(50);

        // One turn flooded with transcript chunks keeps only so many.
        for (int i = 1; i <= 1_000; i++) {
            tracker.observe(answer("chunk-" + i, "turn-1000"), Reporter.SERVER, List.of());
        }
        assertThat(tracker.answersKept("turn-1000")).isEqualTo(ProvenanceTracker.MAX_EVIDENCE_PER_TURN);
    }

    /** Acceptance criterion 3: a record that fails to answer gives UNKNOWN, never "not applied". */
    @Test
    void aRecordThatCannotAnswerGivesUnknown() {
        int[] asked = {0};
        SystemOfRecord unreachable = new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                asked[0]++;
                throw new IllegalStateException("connection refused");
            }

            @Override
            public RecordAnswer applied(long sequence) {
                asked[0]++;
                throw new IllegalStateException("connection refused");
            }
        };
        EventDropDetector detector = new EventDropDetector(new EventLensProperties(5_000, 50, 0), new SuggestionCatalog(),
                Clock.fixed(Instant.parse("2027-01-15T12:00:00Z"), ZoneOffset.UTC), 0, RetentionProperties.DEFAULT, room -> unreachable);
        detector.ingest(turn("t-1", "turn-1", 1));
        detector.ingest(answer("a-1", "turn-1"));
        detector.ingest(turn("t-2", "turn-2", 3)); // turn-1 was never scored: a missing result

        List<FindingProvenance> provenance = detector.provenanceFor("room-1");
        assertThat(asked[0] > 0).as("the record was asked").isEqualTo(true);
        FindingProvenance missingResult = provenance.stream()
                .filter(p -> p.finding().classification() == DropClassification.MISSING_BACKEND_RESPONSE).findFirst().orElseThrow();
        // No answer from the record: nothing is settled, and the answer kept is UNKNOWN.
        assertThat(missingResult.contradicted()).isEqualTo(false);
        assertThat(missingResult.settledTurns().isEmpty()).isEqualTo(true);
        RecordAnswer kept = missingResult.turnAnswers().get("turn-1");
        assertThat(kept.status()).isEqualTo(ApplyStatus.UNKNOWN);
        assertThat(kept.unknown()).isEqualTo(RecordAnswer.Unknown.UNAVAILABLE);
    }

    /** Forgotten evidence must not be trusted: the claim behind a turn whose answers were forgotten can't be shown. */
    @Test
    void forgottenAnswersLeaveAClaimUnverifiedNotTrusted() {
        ProvenanceTracker tracker = new ProvenanceTracker(SystemOfRecord.NONE, 1);
        tracker.observe(answer("a-1", "turn-1"), Reporter.APP, "player-a", List.of());
        tracker.observe(answer("a-2", "turn-2"), Reporter.SERVER, List.of()); // turn-1's answers are now past the limit
        EventFinding missingResult = missingResultFor("turn-1");
        tracker.observe(turn("t-3", "turn-3", 3), Reporter.SERVER, List.of(missingResult));

        FindingProvenance p = tracker.all().get(0);
        assertThat(p.incomplete()).isEqualTo(true);
        // Before: the claim fell back to the server's turn event, which looked like server evidence.
        assertThat(p.appOnly()).as("treated as a player's claim").isEqualTo(true);
        assertThat(p.appReporters().isEmpty()).as("corroborates nothing").isEqualTo(true);

        ProvenanceGuard guard = new ProvenanceGuard();
        List<RecoveryAction> plan = guard.filter(new RecoveryPlanner().planFor(List.of(missingResult)), List.of(p));
        assertThat(plan.stream().anyMatch(RecoveryAction::automatic)).as("a re-scoring approved on forgotten evidence").isEqualTo(false);
        assertThat(guard.check(RootCause.EVALUATOR_FAILURE, List.of(p)).get(0).check()).isEqualTo(Diagnosis.Check.UNCORROBORATED);
    }

    @Test
    void aLateFindingWhoseReportWasForgottenIsUnverified() {
        ProvenanceTracker tracker = new ProvenanceTracker();
        FindingProvenance p = tracker.attribute(missingResultFor("turn-9"));
        // Before: attributed to the server by default.
        assertThat(p.incomplete()).isEqualTo(true);
        assertThat(p.appOnly()).isEqualTo(true);
    }

    /** A slow system of record must not hold up the room: it is asked after the room's lock is released. */
    @Test
    void aSlowRecordDoesNotHoldUpTheRoom() throws Exception {
        CountDownLatch beingAsked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        SystemOfRecord slow = new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                beingAsked.countDown();
                try {
                    answer.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return RecordAnswer.notApplied("slow record", Instant.now(), 1L, 1L);
            }

            @Override
            public RecordAnswer applied(long sequence) {
                return RecordAnswer.notApplied("slow record", Instant.now(), 1L, 1L);
            }
        };
        EventDropDetector detector = new EventDropDetector(new EventLensProperties(5_000, 50, 0), new SuggestionCatalog(),
                Clock.fixed(Instant.parse("2027-01-15T12:00:00Z"), ZoneOffset.UTC), 0, RetentionProperties.DEFAULT, room -> slow);
        detector.ingest(turn("t-1", "turn-1", 1));
        detector.ingest(answer("a-1", "turn-1"));
        detector.ingest(turn("t-2", "turn-2", 3)); // a missing result, so reading provenance asks the record

        ExecutorService reader = Executors.newSingleThreadExecutor();
        try {
            Future<List<FindingProvenance>> reading = reader.submit(() -> detector.provenanceFor("room-1"));
            assertThat(beingAsked.await(2, TimeUnit.SECONDS)).as("the record is being asked").isEqualTo(true);

            long started = System.nanoTime();
            detector.ingest(turn("t-3", "turn-3", 4)); // the same room, while the record is still thinking
            long tookMs = (System.nanoTime() - started) / 1_000_000;
            assertThat(tookMs < 1_000).as("ingest waited " + tookMs + " ms for the record").isEqualTo(true);

            answer.countDown();
            assertThat(reading.get(5, TimeUnit.SECONDS).size() > 0).isEqualTo(true);
        } finally {
            answer.countDown();
            reader.shutdownNow();
        }
    }

    private static EventFinding missingResultFor(String turn) {
        return new EventFinding(DropClassification.MISSING_BACKEND_RESPONSE, EventSeverity.CRITICAL, "room-1", "t-3", 3, List.of(),
                "A new turn started while a previous answer evaluation was unresolved.", "Re-evaluate.",
                Instant.parse("2027-01-15T12:00:00Z"), Map.of("unresolvedTurnIds", List.of(turn)));
    }

    private static GameEventRequest turn(String id, String turn, long sequence) {
        return new GameEventRequest("room-1", "room-1", "backend", GameEventType.TURN_STARTED, EventSource.BACKEND_MODERATOR,
                EventChannel.GAME_BACKEND, ParticipantRole.MODERATOR, EventStage.SERVER_PROCESSED, id, sequence, "game-1", "player-a",
                turn, 1, null, Instant.parse("2027-01-15T12:00:00Z"), Map.of());
    }

    private static GameEventRequest answer(String id, String turn) {
        return new GameEventRequest("room-1", "room-1", "backend", GameEventType.ANSWER_SUBMITTED, EventSource.BACKEND_MODERATOR,
                EventChannel.GAME_BACKEND, ParticipantRole.PARTICIPANT, EventStage.SERVER_PROCESSED, id, 2, "game-1", "player-a",
                turn, 1, null, Instant.parse("2027-01-15T12:00:00Z"), Map.of());
    }
}
