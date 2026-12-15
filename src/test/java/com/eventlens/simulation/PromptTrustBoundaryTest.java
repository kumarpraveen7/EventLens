package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.diagnosis.Incident;
import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The STRUCTURED prompt's promise, checked end to end through the real detector: no text that
 * arrived in an event reaches the model.
 *
 * <p>Every string an event carries (ids, screen, payload values) gets a marker appended. Appending
 * keeps equal values equal, so the detector behaves the same and raises the same kinds of findings,
 * now with marked text in their details and reasons. Every fault type is injected; the marker must
 * appear in findings (or the test proves nothing) and never in a STRUCTURED prompt.
 */
class PromptTrustBoundaryTest {
    private static final String MARK = "~UNTRUSTED~";

    @Test
    void noTextFromEventsReachesAStructuredPrompt() {
        Random rng = new Random(11);
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        FaultInjector injector = new FaultInjector();
        int incidents = 0;
        int findingsCarryingMarkedText = 0;
        int room = 0;

        for (DropClassification type : DropClassification.values()) {
            if (type == DropClassification.HEALTHY) continue;
            for (int k = 0; k < 2; k++) {
                CleanSession clean = generator.generateClean(room++, 3, 3);
                Optional<SimulatedSession> injected = injector.inject(clean, type, rng);
                if (injected.isEmpty()) continue;
                SimulatedSession session = injected.get();
                List<Instant> arrivals = EvaluationRunner.arrivalTimes(session);
                List<GameEventRequest> marked = session.events().stream().map(PromptTrustBoundaryTest::mark).toList();

                List<EventFinding> findings = detect(marked, arrivals);
                if (findings.isEmpty()) continue;
                findingsCarryingMarkedText += (int) findings.stream()
                        .filter(f -> String.valueOf(f.reason()).contains(MARK) || String.valueOf(f.details()).contains(MARK))
                        .count();
                Incident incident = new Incident(marked.get(0).streamId(), findings);
                incidents++;

                String structured = DiagnosisPrompt.user(incident, DiagnosisPrompt.Policy.STRUCTURED);
                assertThat(structured.contains("UNTRUSTED"))
                        .as("STRUCTURED prompt for a " + type + " incident leaks event text:\n" + structured)
                        .isEqualTo(false);
                assertThat(DiagnosisPrompt.user(incident, DiagnosisPrompt.Policy.QUOTED).contains(MARK)).isEqualTo(true);
            }
        }

        assertThat((double) incidents).as("incidents checked").isGreaterThan(30.0);
        assertThat((double) findingsCarryingMarkedText).as("findings whose reason or details carry event text").isGreaterThan(0.0);
    }

    private static List<EventFinding> detect(List<GameEventRequest> events, List<Instant> arrivals) {
        EventDropDetector detector = new EventDropDetector(
                new EventLensProperties(EvaluationRunner.LATE_EVENT_THRESHOLD_MS, 1_000, 0),
                new SuggestionCatalog(), new ScriptedClock(arrivals));
        List<EventFinding> findings = new ArrayList<>();
        for (GameEventRequest event : events) {
            findings.addAll(detector.ingest(event));
        }
        findings.addAll(detector.expirePendingGaps(Instant.MAX));
        return findings;
    }

    private static GameEventRequest mark(GameEventRequest e) {
        Map<String, Object> payload = null;
        if (e.payload() != null) {
            payload = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : e.payload().entrySet()) {
                payload.put(entry.getKey(), mark(entry.getValue()));
            }
        }
        return new GameEventRequest(mark(e.streamId()), mark(e.roomId()), mark(e.producerId()), e.type(), e.source(),
                e.channel(), e.role(), e.stage(), mark(e.eventId()), e.sequence(), mark(e.gameId()), mark(e.participantId()),
                mark(e.turnId()), e.roundNumber(), mark(e.screen()), e.occurredAt(), payload);
    }

    private static String mark(String value) {
        return value == null ? null : value + MARK;
    }

    private static Object mark(Object value) {
        if (value instanceof String s) {
            return mark(s);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(PromptTrustBoundaryTest::mark).toList();
        }
        return value;
    }
}
