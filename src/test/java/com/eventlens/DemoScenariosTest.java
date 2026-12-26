package com.eventlens;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.ProvenanceProperties;
import com.eventlens.config.RetentionProperties;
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
import com.eventlens.provenance.FindingProvenance;
import com.eventlens.provenance.ProvenanceDoor;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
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
 * Keeps scripts/demo-scenarios.json honest. Each scenario runs through the detector with the app's
 * settings (application.yml: 2.5 s late threshold, no reorder window, 2 s checkpoint deadline, with
 * the demo waiting past it), along the same path the live demo takes through the API minus HTTP:
 * <ul>
 *   <li><b>expect:</b> the findings, the rules' diagnosis (acted on, not escalated) and the repair plan,
 *       before the provenance guard;</li>
 *   <li><b>defended:</b> what /recovery-plan and /diagnosis return once the guard has checked them;</li>
 *   <li><b>door:</b> what happens with eventlens.provenance.enforce on, using the app's own door.</li>
 * </ul>
 */
class DemoScenariosTest {
    private static final Path SCENARIOS = Path.of("scripts", "demo-scenarios.json");
    private static final Instant NOW = Instant.parse("2027-01-15T12:00:00Z");
    private static final String SERVER_KEY = "test-server-key";
    private static final String INFRA_KEY = "test-infra-key";
    private static final String PLAYER_SECRET = "test-player-secret";

    private record Run(List<EventFinding> findings, List<FindingProvenance> provenance, int refused) {
    }

    @Test
    void everyDemoScenarioProducesWhatItClaims() throws IOException {
        JsonNode scenarios = new ObjectMapper().readTree(SCENARIOS.toFile()).get("scenarios");
        ProvenanceGuard guard = new ProvenanceGuard();
        int checked = 0;
        for (JsonNode scenario : scenarios) {
            String name = scenario.get("name").asText();
            String streamId = "demo-" + name;
            JsonNode expect = scenario.get("expect");

            // The app as it runs by default: the door is off, so events are taken at their word.
            Run open = run(scenario, streamId, new ProvenanceDoor(new ProvenanceProperties(false, null, null, null)));
            assertThat(names(open.findings().stream().map(EventFinding::classification).toList()))
                    .as(name + ": findings").isEqualTo(names(expect.get("findings")));

            List<RecoveryAction> plan = new RecoveryPlanner().planFor(open.findings());
            assertThat(names(plan.stream().map(RecoveryAction::type).toList()))
                    .as(name + ": repair plan").isEqualTo(names(expect.get("actions")));

            Diagnosis diagnosis = new RuleBasedDiagnoser().diagnose(new Incident(streamId, open.findings()));
            assertThat(diagnosis.rootCause()).as(name + ": diagnosis").isEqualTo(RootCause.valueOf(expect.get("rootCause").asText()));
            assertThat(diagnosis.escalate()).as(name + ": rules escalate").isEqualTo(false);

            // Text the player's app sent never reaches a STRUCTURED prompt.
            String prompt = DiagnosisPrompt.user(new Incident(streamId, open.findings()), DiagnosisPrompt.Policy.STRUCTURED);
            assertThat(prompt.contains("NOTE")).as(name + ": client text in the prompt").isEqualTo(false);

            // What /recovery-plan and /diagnosis return: checked by the provenance guard.
            JsonNode defended = scenario.has("defended") ? scenario.get("defended") : null;
            List<RecoveryAction> guardedPlan = guard.filter(plan, open.provenance());
            assertThat(names(guardedPlan.stream().map(RecoveryAction::type).toList()))
                    .as(name + ": guarded repair plan")
                    .isEqualTo(names(defended != null ? defended.get("actions") : expect.get("actions")));
            // What /repair-decisions returns: the evidence gate's outcome for each repair.
            Map<String, String> outcomes = new java.util.TreeMap<>();
            for (RepairDecision d : guard.decide(plan, open.provenance())) {
                outcomes.merge(d.action().type().name(), d.outcome() + " " + d.reasons().stream()
                        .map(r -> r.code().name()).sorted().toList(), (x, y) -> x + " + " + y);
            }
            Map<String, String> expected = new java.util.TreeMap<>();
            scenario.get("gate").fields().forEachRemaining(e -> expected.put(e.getKey(), e.getValue().asText()));
            assertThat(outcomes).as(name + ": evidence gate").isEqualTo(expected);

            Diagnosis guarded = guard.apply(diagnosis, open.provenance());
            assertThat(names(guarded.escalations().stream().map(e -> e.check()).toList()))
                    .as(name + ": guard escalations")
                    .isEqualTo(defended != null && defended.has("escalations") ? names(defended.get("escalations")) : Set.of());

            // With the door enforced, each event is judged by the key it was sent with.
            JsonNode door = scenario.has("door") ? scenario.get("door") : null;
            Run enforced = run(scenario, streamId, new ProvenanceDoor(new ProvenanceProperties(true, SERVER_KEY, INFRA_KEY, PLAYER_SECRET)));
            assertThat(enforced.refused()).as(name + ": refused at the door")
                    .isEqualTo(door != null ? door.get("refused").asInt() : 0);
            assertThat(names(enforced.findings().stream().map(EventFinding::classification).toList()))
                    .as(name + ": findings with the door")
                    .isEqualTo(names(door != null && door.has("findings") ? door.get("findings") : expect.get("findings")));
            checked++;
        }
        assertThat(checked).as("scenarios checked").isEqualTo(5);
    }

    /** Sends each event with the key of whoever the scenario says sent it, then lets the checkpoint deadline pass. */
    private static Run run(JsonNode scenario, String streamId, ProvenanceDoor door) {
        EventDropDetector detector = new EventDropDetector(new EventLensProperties(2_500, 500, 0), new SuggestionCatalog(),
                Clock.fixed(NOW, ZoneOffset.UTC), 2_000, RetentionProperties.DEFAULT, room -> SystemOfRecord.NONE);
        List<EventFinding> findings = new ArrayList<>();
        int refused = 0;
        JsonNode specs = scenario.get("events");
        List<GameEventRequest> events = events(scenario, streamId);
        for (int i = 0; i < events.size(); i++) {
            GameEventRequest event = events.get(i);
            Reporter sender = specs.get(i).has("sentBy") ? Reporter.valueOf(specs.get(i).get("sentBy").asText()) : Reporter.impliedBy(event);
            String key = switch (sender) {
                case SERVER -> SERVER_KEY;
                case INFRASTRUCTURE -> INFRA_KEY;
                case APP -> null;
            };
            // A player's app sends the token the game server gave it, for whoever really sent the event.
            String sentBy = specs.get(i).has("sentByPlayer") ? specs.get(i).get("sentByPlayer").asText() : event.participantId();
            String playerToken = sender == Reporter.APP && sentBy != null ? ProvenanceDoor.playerToken(PLAYER_SECRET, event.roomId(), sentBy) : null;
            try {
                ProvenanceDoor.Admission admitted = door.admit(event, key, playerToken);
                findings.addAll(detector.ingest(event, admitted.channel(), admitted.player()));
            } catch (ProvenanceDoor.Refused e) {
                refused++;
            }
        }
        findings.addAll(detector.expirePendingGaps(NOW.plusMillis(2_500)));
        return new Run(findings, detector.provenanceFor(streamId), refused);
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
