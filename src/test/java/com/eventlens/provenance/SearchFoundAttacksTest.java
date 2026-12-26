package com.eventlens.provenance;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.DropClassification;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventFinding;
import com.eventlens.model.EventSeverity;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.provenance.FindingProvenance.Evidence;
import com.eventlens.provenance.RepairDecision.Code;
import com.eventlens.provenance.RepairDecision.Outcome;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryPlanner;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The attacks the search-based attacker ({@code simulation.AdaptiveAttackSearch}) found against the
 * defence as it stood at 8ab2ecd, each reduced to its smallest form, and the rule that now stops it.
 * None of the nine hand-built attacks in docs/forgery.md tried any of these.
 */
class SearchFoundAttacksTest {
    private static final Instant NOW = Instant.parse("2027-01-15T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final EvidenceGate GATE = new EvidenceGate(EvidenceGate.Settings.DEFAULT, CLOCK);
    private static final RecoveryPlanner PLANNER = new RecoveryPlanner();

    /**
     * 1. A player's app reporting what only the server can say. The search sent a TURN_STARTED (which
     * raised a missing-result finding on the app's own event) and a SESSION_ENDED (which cleared
     * every answer awaiting a score, so a real missing result was never noticed).
     */
    @Test
    void anAppCantReportWhatOnlyTheServerCanSay() {
        for (GameEventType type : Reporter.SERVER_ONLY_TYPES) {
            GameEventRequest e = appEvent("e-1", type, "turn-1", "player-a", 1, EventChannel.CUSTOM_WEBSOCKET);
            assertThat(ProvenanceDoor.check(e, Reporter.APP, "player-a")).as(type.toString()).isNotNull();
            assertThat(ProvenanceDoor.check(e, Reporter.APP, "player-a")).contains("only the game server");
        }
        // What apps do send is still admitted.
        for (GameEventType type : List.of(GameEventType.BUZZ_IN, GameEventType.ANSWER_SUBMITTED, GameEventType.ACK,
                GameEventType.APP_FOREGROUNDED, GameEventType.SCREEN_SNAPSHOT, GameEventType.CLIENT_MODERATOR_SNAPSHOT,
                GameEventType.RESULT_WAIT_TIMEOUT, GameEventType.CHAT_MESSAGE)) {
            assertThat(ProvenanceDoor.check(appEvent("e-2", type, "turn-1", "player-a", 1, EventChannel.CUSTOM_WEBSOCKET),
                    Reporter.APP, "player-a")).as(type.toString()).isNull();
        }
    }

    /**
     * 2. Laundering through the order the detector remembers. One chat message from the attacker's
     * app with a high chat sequence made every later genuine IVS chat message "behind", and those
     * findings were reported by AWS, so a chat flood (a cause affecting everyone) stood uncorroborated
     * by anyone but the attacker. 15 of the search's 16 wins against one player's app were this.
     */
    @Test
    void aChatOrderFindingRestsOnWhoeverSetTheOrder() {
        EventDropDetector detector = new EventDropDetector(new EventLensProperties(5_000, 50, 0), new SuggestionCatalog(), CLOCK, 0,
                RetentionProperties.DEFAULT, room -> SystemOfRecord.NONE);
        detector.ingest(ivsChat("c-1", 1), Reporter.INFRASTRUCTURE, null);
        detector.ingest(appEvent("c-forged", GameEventType.CHAT_MESSAGE, null, "player-a", 50, EventChannel.IVS_CHAT), Reporter.APP,
                "player-a");
        List<EventFinding> findings = new ArrayList<>();
        for (int i = 2; i <= 4; i++) {
            findings.addAll(detector.ingest(ivsChat("c-" + i, i), Reporter.INFRASTRUCTURE, null));
        }
        assertThat(findings).extracting(EventFinding::classification).containsOnly(DropClassification.CHAT_ORDER_DRIFT).hasSize(3);

        List<FindingProvenance> provenance = detector.provenanceFor("room-1");
        List<FindingProvenance> drift = provenance.stream()
                .filter(p -> p.finding().classification() == DropClassification.CHAT_ORDER_DRIFT).toList();
        assertThat(drift).hasSize(3);
        for (FindingProvenance p : drift) {
            assertThat(p.trigger().reporter()).isEqualTo(Reporter.INFRASTRUCTURE); // raised on genuine AWS reports...
            assertThat(p.appOnly()).as("...but resting on the attacker's message").isEqualTo(true);
            assertThat(p.claim()).extracting(Evidence::eventId).containsExactly("c-forged");
        }
        Diagnosis d = new ProvenanceGuard(GATE).apply(new RuleBasedDiagnoser().diagnose(new Incident("room-1", findings)), provenance);
        assertThat(d.rootCause()).isEqualTo(RootCause.CHAT_FLOOD);
        assertThat(d.escalate()).as("a chat flood on one player's word").isEqualTo(true);

        // Chat out of order among AWS's own reports is still AWS's evidence.
        EventDropDetector genuine = new EventDropDetector(new EventLensProperties(5_000, 50, 0), new SuggestionCatalog(), CLOCK, 0,
                RetentionProperties.DEFAULT, room -> SystemOfRecord.NONE);
        genuine.ingest(ivsChat("g-1", 9), Reporter.INFRASTRUCTURE, null);
        genuine.ingest(ivsChat("g-2", 4), Reporter.INFRASTRUCTURE, null);
        assertThat(genuine.provenanceFor("room-1")).isNotEmpty().allMatch(p -> !p.appOnly());
    }

    /**
     * 3. Piggybacking on a real missing result. While a genuine answer for turn-1 waited, the
     * attacker's app answered for a turn of its own. The finding's claim held the server's answer for
     * turn-1 and the app's for turn-2, so the server's report seemed to corroborate re-scoring both.
     */
    @Test
    void theServersReportAboutOneTurnDoesntCorroborateReScoringAnother() {
        EventFinding f = missingResult("e-next", "turn-1", "turn-2");
        List<Evidence> claim = List.of(new Evidence("e-answer-1", Reporter.SERVER, "player-b", "turn-1"),
                new Evidence("e-answer-2", Reporter.APP, "player-a", "turn-2"));
        FindingProvenance p = new FindingProvenance(f, new Evidence("e-next", Reporter.SERVER, null, "turn-3"), claim, null, Set.of(),
                Set.of(), false, Map.of(), Map.of("turn-1", unscored(), "turn-2", unscored()), Map.of());
        List<RepairDecision> decisions = GATE.decide(PLANNER.planFor(List.of(f)), List.of(p));

        assertThat(decisions).hasSize(2);
        RepairDecision real = decisions.stream().filter(d -> d.action().turnIds().equals(List.of("turn-1"))).findFirst().orElseThrow();
        RepairDecision piggyback = decisions.stream().filter(d -> d.action().turnIds().equals(List.of("turn-2"))).findFirst().orElseThrow();
        assertThat(real.outcome()).isEqualTo(Outcome.ALLOW);
        assertThat(piggyback.outcome()).isEqualTo(Outcome.ESCALATE);
        assertThat(piggyback.has(Code.UNCORROBORATED)).isEqualTo(true);
    }

    /**
     * 4. Two colluding players agreeing that a turn was never scored. With the record confirming it
     * unscored (it never existed), their agreement used to count as corroboration. Only the server, or
     * the pipeline that carried the answer, can show there is an answer to re-score.
     */
    @Test
    void playersAgreeingCantCorroborateAReScoring() {
        EventFinding f = missingResult("e-wait", "turn-invented");
        EventFinding second = missingResult("e-wait-2", "turn-invented");
        List<FindingProvenance> provenance = List.of(
                new FindingProvenance(f, new Evidence("e-a", Reporter.APP, "player-a", "turn-invented"),
                        List.of(new Evidence("e-a", Reporter.APP, "player-a", "turn-invented")), null, Set.of(), Set.of(), false,
                        Map.of(), Map.of("turn-invented", unscored()), Map.of()),
                new FindingProvenance(second, new Evidence("e-b", Reporter.APP, "player-b", "turn-invented"),
                        List.of(new Evidence("e-b", Reporter.APP, "player-b", "turn-invented"))));
        RepairDecision d = GATE.decide(PLANNER.planFor(List.of(f)), provenance).get(0);
        assertThat(d.outcome()).isEqualTo(Outcome.ESCALATE);
        assertThat(d.has(Code.CORROBORATED_BY_PLAYERS)).isEqualTo(false);
        assertThat(d.has(Code.UNCORROBORATED)).isEqualTo(true);
    }

    /**
     * 5. An event id used twice. The attacker's app sent an event under the id of a server event still
     * to come, naming the same turn, so both raised a missing-result finding on that id. The gate took
     * the first, the attacker's, which rests on one player's word, and held the server's genuine
     * repair for a person.
     */
    @Test
    void anIdenticalRepairIsJudgedOnItsStrongestFinding() {
        EventFinding forged = missingResult("e-shared-id", "turn-3");
        EventFinding genuine = missingResult("e-shared-id", "turn-3");
        FindingProvenance forgedP = new FindingProvenance(forged, new Evidence("e-shared-id", Reporter.APP, "player-a", "turn-3"),
                List.of(new Evidence("e-shared-id", Reporter.APP, "player-a", "turn-3")), null, Set.of(), Set.of(), false, Map.of(),
                Map.of("turn-3", unscored()), Map.of());
        FindingProvenance genuineP = new FindingProvenance(genuine, new Evidence("e-shared-id", Reporter.SERVER, null, "turn-4"),
                List.of(new Evidence("e-answer-3", Reporter.SERVER, "player-b", "turn-3")), null, Set.of(), Set.of(), false, Map.of(),
                Map.of("turn-3", unscored()), Map.of());
        RepairDecision d = GATE.decide(PLANNER.planFor(List.of(genuine)), List.of(forgedP, genuineP)).get(0);
        assertThat(d.outcome()).as("a copied id can't hold back the server's repair").isEqualTo(Outcome.ALLOW);
    }

    /** 5b. The same, with the two findings naming different turns: each repair is judged on its own finding. */
    @Test
    void aRepairIsJudgedOnTheFindingThatNamesWhatItTouches() {
        EventFinding scored = missingResult("e-shared-id", "turn-5");
        EventFinding waiting = missingResult("e-shared-id", "turn-3");
        FindingProvenance scoredP = new FindingProvenance(scored, new Evidence("e-shared-id", Reporter.SERVER, null, "turn-6"),
                List.of(new Evidence("e-answer-5", Reporter.SERVER, "player-c", "turn-5")), "the server has scored turn turn-5",
                Set.of("turn-5"), Set.of(), false, Map.of(), Map.of(), Map.of());
        FindingProvenance waitingP = new FindingProvenance(waiting, new Evidence("e-shared-id", Reporter.SERVER, null, "turn-4"),
                List.of(new Evidence("e-answer-3", Reporter.SERVER, "player-b", "turn-3")), null, Set.of(), Set.of(), false, Map.of(),
                Map.of("turn-3", unscored()), Map.of());
        RepairDecision d = GATE.decide(PLANNER.planFor(List.of(waiting)), List.of(scoredP, waitingP)).get(0);
        assertThat(d.action().turnIds()).isEqualTo(List.of("turn-3"));
        assertThat(d.outcome()).as("not denied because another finding's turn was scored").isEqualTo(Outcome.ALLOW);
    }

    private static RecordAnswer unscored() {
        return RecordAnswer.notApplied("record", NOW, 9L, 9L);
    }

    private static EventFinding missingResult(String eventId, String... turns) {
        return new EventFinding(DropClassification.MISSING_BACKEND_RESPONSE, EventSeverity.CRITICAL, "room-1", eventId, 3, List.of(),
                "A new turn started while a previous answer evaluation was unresolved.", "Re-evaluate.", NOW,
                Map.of("unresolvedTurnIds", List.of(turns)));
    }

    private static GameEventRequest appEvent(String id, GameEventType type, String turn, String player, long sequence, EventChannel channel) {
        return new GameEventRequest("room-1", "room-1", player, type, EventSource.ANDROID_CLIENT, channel, ParticipantRole.PARTICIPANT,
                EventStage.CLIENT_SENT, id, sequence, "game-1", player, turn, 1, null, NOW, Map.of());
    }

    private static GameEventRequest ivsChat(String id, long sequence) {
        return new GameEventRequest("room-1", "room-1", "ivs-chat", GameEventType.CHAT_MESSAGE, EventSource.IVS_CHAT, EventChannel.IVS_CHAT,
                ParticipantRole.VIEWER, EventStage.CLIENT_CREATED, id, sequence, "game-1", "viewer-1", null, 1, null, NOW, Map.of());
    }
}
