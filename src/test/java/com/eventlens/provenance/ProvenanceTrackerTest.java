package com.eventlens.provenance;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.model.DropClassification;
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

    @Test
    void aRecordThatCannotAnswerCountsAsNoAnswer() {
        int[] asked = {0};
        SystemOfRecord unreachable = new SystemOfRecord() {
            @Override
            public boolean scored(String turnId) {
                asked[0]++;
                throw new IllegalStateException("timed out");
            }

            @Override
            public boolean applied(long sequence) {
                asked[0]++;
                throw new IllegalStateException("timed out");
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
        // No answer from the record: the claim is judged on telemetry alone, and stands.
        assertThat(missingResult.contradicted()).isEqualTo(false);
        assertThat(missingResult.settledTurns().isEmpty()).isEqualTo(true);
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
