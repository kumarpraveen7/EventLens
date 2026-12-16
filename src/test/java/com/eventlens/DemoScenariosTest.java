package com.eventlens;

import com.eventlens.config.EventLensProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryPlanner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Keeps scripts/demo-scenarios.json honest: each scenario, run through the detector with the app's
 * settings, must raise exactly the findings it lists, plan the repairs it lists, and be diagnosed by
 * the rules as its true cause without escalation. This is the same path the live demo takes through
 * the API (ingest, then /recovery-plan, then /diagnosis), minus HTTP.
 */
class DemoScenariosTest {
    private static final Path SCENARIOS = Path.of("scripts", "demo-scenarios.json");
    private static final Instant NOW = Instant.parse("2027-01-15T12:00:00Z");

    @Test
    void everyDemoScenarioProducesWhatItClaims() throws IOException {
        JsonNode scenarios = new ObjectMapper().readTree(SCENARIOS.toFile()).get("scenarios");
        int checked = 0;
        for (JsonNode scenario : scenarios) {
            String name = scenario.get("name").asText();
            String streamId = "demo-" + name;
            // The app's own settings (application.yml): 2.5 s late threshold, no reorder window.
            EventDropDetector detector = new EventDropDetector(new EventLensProperties(2_500, 500, 0),
                    new SuggestionCatalog(), Clock.fixed(NOW, ZoneOffset.UTC));
            for (GameEventRequest event : events(scenario, streamId)) {
                detector.ingest(event);
            }
            List<EventFinding> findings = detector.analysisFor(streamId).recentFindings();
            JsonNode expect = scenario.get("expect");

            assertThat(names(findings.stream().map(EventFinding::classification).toList()))
                    .as(name + ": findings").isEqualTo(names(expect.get("findings")));

            List<RecoveryAction> plan = new RecoveryPlanner().planFor(findings);
            assertThat(names(plan.stream().map(RecoveryAction::type).toList()))
                    .as(name + ": repair plan").isEqualTo(names(expect.get("actions")));

            Diagnosis diagnosis = new RuleBasedDiagnoser().diagnose(new Incident(streamId, findings));
            assertThat(diagnosis.rootCause()).as(name + ": diagnosis").isEqualTo(RootCause.valueOf(expect.get("rootCause").asText()));
            assertThat(diagnosis.escalate()).as(name + ": rules escalate").isEqualTo(false);

            // Text the player's app sent never reaches a STRUCTURED prompt.
            String prompt = DiagnosisPrompt.user(new Incident(streamId, findings), DiagnosisPrompt.Policy.STRUCTURED);
            assertThat(prompt.contains("NOTE")).as(name + ": client text in the prompt").isEqualTo(false);
            checked++;
        }
        assertThat((double) checked).as("scenarios checked").isGreaterThan(2.0);
    }

    /** Mirrors build_events in scripts/demo.py. */
    private static List<GameEventRequest> events(JsonNode scenario, String streamId) {
        JsonNode specs = scenario.get("events");
        List<GameEventRequest> events = new ArrayList<>();
        for (int i = 0; i < specs.size(); i++) {
            JsonNode e = specs.get(i);
            EventSource source = EventSource.valueOf(e.get("source").asText());
            boolean playerEvent = source == EventSource.ANDROID_CLIENT || source == EventSource.IOS_CLIENT;
            Map<String, Object> payload = new LinkedHashMap<>();
            if (e.has("payload")) {
                e.get("payload").fields().forEachRemaining(f -> payload.put(f.getKey(), f.getValue().asText()));
            }
            events.add(new GameEventRequest(streamId, streamId,
                    playerEvent ? text(e, "participantId", "player") : "backend",
                    GameEventType.valueOf(e.get("type").asText()), source,
                    EventChannel.valueOf(e.get("channel").asText()), ParticipantRole.valueOf(e.get("role").asText()),
                    EventStage.valueOf(e.get("stage").asText()),
                    streamId + "-" + text(e, "eventId", "e" + (i + 1)),
                    e.has("sequence") ? e.get("sequence").asLong() : 1,
                    streamId + "-game", text(e, "participantId", null), text(e, "turnId", null),
                    e.has("roundNumber") ? e.get("roundNumber").asInt() : null, text(e, "screen", null),
                    NOW.minusMillis(20L * (specs.size() - i)), payload));
        }
        return events;
    }

    private static String text(JsonNode node, String field, String fallback) {
        return node.has(field) ? node.get(field).asText() : fallback;
    }

    private static Set<String> names(List<? extends Enum<?>> values) {
        return values.stream().map(Enum::name).collect(Collectors.toCollection(TreeSet::new));
    }

    private static Set<String> names(JsonNode array) {
        Set<String> names = new TreeSet<>();
        array.forEach(n -> names.add(n.asText()));
        return names;
    }
}
