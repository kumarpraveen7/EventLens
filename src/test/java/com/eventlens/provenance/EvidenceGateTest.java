package com.eventlens.provenance;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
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
import com.eventlens.provenance.RepairDecision.Scope;
import com.eventlens.recovery.GameServerRepairs;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.ReplicatedRecord;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The evidence gate's acceptance criteria (third outside review, 26 Dec 2026):
 * <ol>
 *   <li>A confirmed applied operation can never be approved for duplicate execution.</li>
 *   <li>A stale replica cannot return a trusted NOT_APPLIED.</li>
 *   <li>An unavailable record produces UNKNOWN.</li>
 *   <li>UNKNOWN cannot authorise an action affecting other players or shared infrastructure.</li>
 *   <li>Every decision has explicit reasons and references to its supporting evidence.</li>
 *   <li>Each proposed repair is evaluated independently according to its scope.</li>
 * </ol>
 * Criterion 5 is also checked across the simulated incidents in
 * {@code simulation.EvidenceGateEvaluationTest}.
 */
public class EvidenceGateTest {
    private static final Instant NOW = Instant.parse("2027-01-15T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final EvidenceGate GATE = new EvidenceGate(EvidenceGate.Settings.DEFAULT, CLOCK);
    private static final EvidenceGate TELEMETRY_ONLY = new EvidenceGate(
            EvidenceGate.Settings.DEFAULT.withProof(EvidenceGate.Proof.TELEMETRY_ABSENCE), CLOCK);
    private static final RecoveryPlanner PLANNER = new RecoveryPlanner();

    /** What is known about one turn a re-scoring would cover. */
    enum TurnState {
        SCORED_BY_SERVER_REPORT(true),
        RECORD_HOLDS_SCORE(true),
        CONFIRMED_UNSCORED(false),
        REPLICA_BEHIND(false),
        NO_WATERMARK(false),
        ANSWER_TOO_OLD(false),
        FUTURE_DATED(false),
        RECORD_DOWN(false),
        RECORD_TIMED_OUT(false),
        RECORD_OVERLOADED(false),
        NO_RECORD(false),
        NOT_ASKED(false);

        final boolean applied;

        TurnState(boolean applied) {
            this.applied = applied;
        }

        RecordAnswer answer() {
            return switch (this) {
                case SCORED_BY_SERVER_REPORT, NOT_ASKED -> null;
                case RECORD_HOLDS_SCORE -> RecordAnswer.applied("replica", NOW, 3L);
                case CONFIRMED_UNSCORED -> RecordAnswer.notApplied("replica", NOW, 9L, 9L);
                case REPLICA_BEHIND -> RecordAnswer.notApplied("replica", NOW, 7L, 9L);
                case NO_WATERMARK -> RecordAnswer.notApplied("replica", NOW, null, null);
                case ANSWER_TOO_OLD -> RecordAnswer.notApplied("replica", NOW.minusSeconds(60), 9L, 9L);
                case FUTURE_DATED -> RecordAnswer.notApplied("replica", NOW.plusSeconds(60), 9L, 9L);
                case RECORD_DOWN -> RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, "replica", NOW, "connection refused");
                case RECORD_TIMED_OUT -> RecordAnswer.unknown(RecordAnswer.Unknown.TIMED_OUT, "replica", NOW, "no answer in 200 ms");
                case RECORD_OVERLOADED -> RecordAnswer.unknown(RecordAnswer.Unknown.OVERLOADED, null, NOW, "32 checks outstanding");
                case NO_RECORD -> RecordAnswer.unknown(RecordAnswer.Unknown.NO_RECORD, null, null, "no system of record is connected");
            };
        }
    }

    enum Support { SERVER, ONE_PLAYER, TWO_PLAYERS }

    // ------------------------------------------------------------------ criterion 1

    @Test
    void aConfirmedAppliedEffectIsNeverApprovedAgain() {
        int decisions = 0;
        for (EvidenceGate gate : List.of(GATE, TELEMETRY_ONLY)) {
            for (Support support : Support.values()) {
                for (boolean complete : List.of(true, false)) {
                    for (TurnState first : TurnState.values()) {
                        for (TurnState second : TurnState.values()) {
                            Map<String, TurnState> turns = new LinkedHashMap<>();
                            turns.put("turn-1", first);
                            turns.put("turn-2", second);
                            Case c = rescoreCase(turns, support, complete);
                            for (RepairDecision d : gate.decide(c.plan(), c.provenance())) {
                                decisions++;
                                if (d.outcome() == Outcome.DENY) {
                                    continue;
                                }
                                for (String t : d.action().turnIds()) {
                                    assertThat(turns.get(t).applied)
                                            .as("%s: %s kept in a %s re-scoring (%s)", gate.policyVersion(), t, d.outcome(), turns)
                                            .isEqualTo(false);
                                }
                            }
                        }
                    }
                }
            }
        }
        assertThat(decisions > 1_000).as("combinations decided").isEqualTo(true);
    }

    @Test
    void theRecordHoldingTheScoreDeniesTheRescore() {
        ReplicatedRecord record = new ReplicatedRecord(CLOCK);
        record.commitScore("turn-1");
        record.catchUp();
        Room room = new Room(record);
        room.answerLeftWaiting("turn-1"); // the server's score report is lost on its way

        List<RepairDecision> decisions = GATE.decide(room.plan(), room.provenance());
        RepairDecision rescore = only(decisions, RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(rescore.outcome()).isEqualTo(Outcome.DENY);
        assertThat(rescore.has(Code.ALREADY_APPLIED)).isEqualTo(true);
        assertThat(rescore.contradictingEvidence().get(0).contains("record replica: APPLIED")).isEqualTo(true);
    }

    // ------------------------------------------------------------------ criterion 2

    @Test
    void aStaleReplicaCannotGiveATrustedNotApplied() {
        // The answer on its own.
        assertThat(RecordAnswer.notApplied("replica", NOW, 7L, 9L).trusted(NOW, Duration.ofSeconds(5)).unknown())
                .isEqualTo(RecordAnswer.Unknown.NOT_CAUGHT_UP);
        assertThat(RecordAnswer.notApplied("replica", NOW, null, null).trusted(NOW, Duration.ofSeconds(5)).unknown())
                .isEqualTo(RecordAnswer.Unknown.NO_WATERMARK);
        assertThat(RecordAnswer.notApplied("replica", NOW.minusSeconds(60), 9L, 9L).trusted(NOW, Duration.ofSeconds(5)).unknown())
                .isEqualTo(RecordAnswer.Unknown.TOO_OLD);
        assertThat(RecordAnswer.notApplied("replica", NOW, 9L, 9L).trusted(NOW, Duration.ofSeconds(5)).status())
                .isEqualTo(ApplyStatus.NOT_APPLIED);
        // Presence in a copy that is behind is still proof: it was committed.
        assertThat(RecordAnswer.applied("replica", NOW.minusSeconds(60), 3L).trusted(NOW, Duration.ofSeconds(5)).status())
                .isEqualTo(ApplyStatus.APPLIED);

        // End to end: the primary scored turn-1, the replica hasn't replayed it, the score report was lost.
        ReplicatedRecord record = new ReplicatedRecord(CLOCK);
        record.commitScore("turn-1");
        record.lagBy(1);
        Room room = new Room(record);
        room.answerLeftWaiting("turn-1");

        RepairDecision gated = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(gated.outcome()).as("re-scoring on a lagging replica's absence").isEqualTo(Outcome.ESCALATE);
        assertThat(gated.has(Code.RECORD_STALE)).isEqualTo(true);
        assertThat(gated.action().automatic()).isEqualTo(false);

        // The same replica answering like a plain yes/no store: no watermark, still not trusted.
        Room naive = new Room(record.naive());
        naive.answerLeftWaiting("turn-1");
        assertThat(only(GATE.decide(naive.plan(), naive.provenance()), RecoveryActionType.REQUEST_REEVALUATION).has(Code.RECORD_STALE))
                .isEqualTo(true);

        // What the telemetry-only guard does here: it approves scoring turn-1 twice.
        RepairDecision old = only(TELEMETRY_ONLY.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(old.outcome()).as("the telemetry-only guard on the same evidence").isEqualTo(Outcome.ALLOW);

        // Once the replica catches up, the score is there and the re-scoring is denied.
        record.catchUp();
        assertThat(only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION).outcome())
                .isEqualTo(Outcome.DENY);
    }

    @Test
    void aCaughtUpRecordConfirmingAbsenceAllowsTheRescore() {
        ReplicatedRecord record = new ReplicatedRecord(CLOCK);
        record.commitScore("turn-0");
        record.catchUp();
        Room room = new Room(record);
        room.answerLeftWaiting("turn-1"); // genuinely never scored

        RepairDecision d = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(d.outcome()).isEqualTo(Outcome.ALLOW);
        assertThat(d.has(Code.CONFIRMED_NOT_APPLIED)).isEqualTo(true);
        assertThat(d.has(Code.CORROBORATED_BY_SERVER)).isEqualTo(true);
        assertThat(d.action().turnIds()).isEqualTo(List.of("turn-1"));
        assertThat(d.recordEvidence().get(0).contains("through commit 1 of 1")).isEqualTo(true);
    }

    @Test
    void anAnswerOlderThanThePolicyAllowsIsNotProof() {
        ReplicatedRecord record = new ReplicatedRecord(CLOCK).catchUp();
        Room room = new Room(record);
        room.answerLeftWaiting("turn-1");
        EvidenceGate later = new EvidenceGate(EvidenceGate.Settings.DEFAULT, Clock.fixed(NOW.plusSeconds(30), ZoneOffset.UTC));
        RepairDecision d = only(later.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(d.outcome()).isEqualTo(Outcome.ESCALATE);
        assertThat(d.has(Code.RECORD_STALE)).isEqualTo(true);
    }

    /** Review 26 Dec, finding C: a negative age passed the age check. */
    @Test
    void anAnswerDatedInTheFutureIsNotProof() {
        Duration age = Duration.ofSeconds(5), skew = Duration.ofSeconds(1);
        // Within the allowed clock skew: fine.
        assertThat(RecordAnswer.notApplied("replica", NOW.plusMillis(500), 9L, 9L).trusted(NOW, age, skew).status())
                .isEqualTo(ApplyStatus.NOT_APPLIED);
        // Beyond it: not proof, however current it claims to be.
        RecordAnswer future = RecordAnswer.notApplied("replica", NOW.plusSeconds(60), 9L, 9L).trusted(NOW, age, skew);
        assertThat(future.status()).isEqualTo(ApplyStatus.UNKNOWN);
        assertThat(future.unknown()).isEqualTo(RecordAnswer.Unknown.FUTURE_DATED);
        // Presence stays proof whatever its date: denying a repeat is the safe direction.
        assertThat(RecordAnswer.applied("replica", NOW.plusSeconds(60), 3L).trusted(NOW, age, skew).status())
                .isEqualTo(ApplyStatus.APPLIED);

        // Through the gate: a record whose clock runs a minute fast can't approve a re-scoring.
        Clock fast = Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC);
        ReplicatedRecord record = new ReplicatedRecord(fast).catchUp();
        Room room = new Room(record);
        room.answerLeftWaiting("turn-1");
        RepairDecision d = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(d.outcome()).isEqualTo(Outcome.ESCALATE);
        assertThat(d.has(Code.RECORD_STALE)).isEqualTo(true);
    }

    // ------------------------------------------------------------------ criterion 3

    @Test
    void anUnavailableRecordGivesUnknown() {
        ReplicatedRecord record = new ReplicatedRecord(CLOCK).catchUp().replicaReachable(false);
        Room room = new Room(record);
        room.answerLeftWaiting("turn-1");
        FindingProvenance p = room.missingResult();
        assertThat(p.turnAnswers().get("turn-1").status()).isEqualTo(ApplyStatus.UNKNOWN);
        assertThat(p.turnAnswers().get("turn-1").unknown()).isEqualTo(RecordAnswer.Unknown.UNAVAILABLE);
        assertThat(only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION).has(Code.RECORD_UNAVAILABLE))
                .isEqualTo(true);

        // The replica answers, but the primary's position can't be read: absence can't be placed.
        ReplicatedRecord noPrimary = new ReplicatedRecord(CLOCK).catchUp().primaryReachable(false);
        Room other = new Room(noPrimary);
        other.answerLeftWaiting("turn-1");
        assertThat(only(GATE.decide(other.plan(), other.provenance()), RecoveryActionType.REQUEST_REEVALUATION).outcome())
                .isEqualTo(Outcome.ESCALATE);
    }

    @Test
    void aSlowRecordTimesOutAsUnknown() {
        SystemOfRecord hung = new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return RecordAnswer.notApplied("hung", NOW, 1L, 1L);
            }

            @Override
            public RecordAnswer applied(long sequence) {
                return scored(null);
            }
        };
        SystemOfRecord bounded = SystemOfRecord.withTimeout(hung, Duration.ofMillis(100), CLOCK);
        long started = System.nanoTime();
        RecordAnswer a = bounded.scored("turn-1");
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        assertThat(a.unknown()).isEqualTo(RecordAnswer.Unknown.TIMED_OUT);
        assertThat(tookMs < 2_000).as("waited " + tookMs + " ms").isEqualTo(true);

        Room room = new Room(bounded);
        room.answerLeftWaiting("turn-1");
        assertThat(only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION).has(Code.RECORD_TIMED_OUT))
                .isEqualTo(true);
    }

    /** Review 26 Dec, finding B: a timed-out check must be cancelled, not left running. */
    @Test
    void aTimedOutCheckIsCancelled() throws InterruptedException {
        java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        SystemOfRecord interruptible = new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    cancelled.countDown();
                }
                return RecordAnswer.notApplied("slow", NOW, 1L, 1L);
            }

            @Override
            public RecordAnswer applied(long sequence) {
                return scored(null);
            }
        };
        RecordAnswer a = SystemOfRecord.bounded(interruptible, Duration.ofMillis(100), 4, CLOCK).scored("turn-1");
        assertThat(a.unknown()).isEqualTo(RecordAnswer.Unknown.TIMED_OUT);
        assertThat(cancelled.await(2, java.util.concurrent.TimeUnit.SECONDS)).as("the slow call was interrupted").isEqualTo(true);
    }

    /**
     * Review 26 Dec, finding B: a record that hangs must not tie up an unbounded number of checks.
     * A call that ignores interruption keeps its slot until it really returns.
     */
    @Test
    void outstandingChecksAreCapped() throws InterruptedException {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();
        SystemOfRecord stuck = new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                started.incrementAndGet();
                boolean done = false;
                while (!done) {
                    try {
                        done = release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        // like a blocked socket read: interruption doesn't end it
                    }
                }
                return RecordAnswer.notApplied("stuck", NOW, 1L, 1L);
            }

            @Override
            public RecordAnswer applied(long sequence) {
                return scored(null);
            }
        };
        SystemOfRecord bounded = SystemOfRecord.bounded(stuck, Duration.ofMillis(50), 2, CLOCK);
        assertThat(bounded.scored("turn-1").unknown()).isEqualTo(RecordAnswer.Unknown.TIMED_OUT);
        assertThat(bounded.scored("turn-2").unknown()).isEqualTo(RecordAnswer.Unknown.TIMED_OUT);
        // Both calls are still stuck, so a third isn't started.
        long t0 = System.nanoTime();
        RecordAnswer third = bounded.scored("turn-3");
        long tookMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(third.unknown()).isEqualTo(RecordAnswer.Unknown.OVERLOADED);
        assertThat(started.get()).as("calls started").isEqualTo(2);
        assertThat(tookMs < 50).as("refused at once, took " + tookMs + " ms").isEqualTo(true);

        // Once the stuck calls end, their slots come back.
        release.countDown();
        RecordAnswer later = null;
        for (int i = 0; i < 100 && (later == null || later.unknown() == RecordAnswer.Unknown.OVERLOADED); i++) {
            Thread.sleep(20);
            later = bounded.scored("turn-4");
        }
        assertThat(later.status()).isEqualTo(ApplyStatus.NOT_APPLIED);
        assertThat(started.get()).isEqualTo(3);
    }

    @Test
    void withNoRecordConnectedARescoreIsEscalatedNotAllowed() {
        Room room = new Room(SystemOfRecord.NONE);
        room.answerLeftWaiting("turn-1");
        RepairDecision d = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(d.outcome()).isEqualTo(Outcome.ESCALATE);
        assertThat(d.has(Code.NO_SYSTEM_OF_RECORD)).isEqualTo(true);
    }

    // ------------------------------------------------------------------ criterion 4

    @Test
    void unknownNeverAuthorisesARepairThatReachesOthers() {
        Set<TurnState> unknown = EnumSet.of(TurnState.REPLICA_BEHIND, TurnState.NO_WATERMARK, TurnState.ANSWER_TOO_OLD, TurnState.FUTURE_DATED,
                TurnState.RECORD_DOWN, TurnState.RECORD_TIMED_OUT, TurnState.RECORD_OVERLOADED, TurnState.NO_RECORD, TurnState.NOT_ASKED);
        int checked = 0;
        for (TurnState state : unknown) {
            for (Support support : Support.values()) {
                // The strongest case otherwise: complete evidence, and the server itself corroborates.
                Case c = rescoreCase(Map.of("turn-1", state), support, true);
                for (RepairDecision d : GATE.decide(c.plan(), c.provenance())) {
                    checked++;
                    assertThat(d.outcome()).as(state + ", " + support).isEqualTo(Outcome.ESCALATE);
                    assertThat(d.action().automatic()).isEqualTo(false);
                }
                // With a confirmed turn alongside, only the confirmed one is allowed.
                Map<String, TurnState> mixed = new LinkedHashMap<>();
                mixed.put("turn-1", TurnState.CONFIRMED_UNSCORED);
                mixed.put("turn-2", state);
                Case m = rescoreCase(mixed, support, true);
                for (RepairDecision d : GATE.decide(m.plan(), m.provenance())) {
                    checked++;
                    if (d.allowed()) {
                        assertThat(d.action().turnIds()).as(state + ", " + support).isEqualTo(List.of("turn-1"));
                        assertThat(d.has(Code.ABSENT_FROM_TELEMETRY)).isEqualTo(false);
                    }
                }
            }
        }
        // Per unknown state: 3 single-turn decisions, and 4 mixed ones. A mixed re-scoring the server
        // corroborates splits into two decisions; one resting on players' claims stays whole and escalates,
        // because players can't show the server holds an answer to re-score.
        assertThat(checked).isEqualTo(7 * unknown.size());
    }

    /** Players agreeing is not evidence for a repair that reaches others: from outside, collusion looks the same. */
    @Test
    void noNumberOfPlayersCorroboratesARepairThatReachesOthers() {
        EvidenceGate twoPlayerRule = new EvidenceGate(
                new EvidenceGate.Settings(EvidenceGate.Settings.TWO_PLAYER_RULE, EvidenceGate.Proof.FRESH_RECORD, null), CLOCK);
        for (int players = 1; players <= 5; players++) {
            List<EventFinding> findings = new ArrayList<>();
            List<FindingProvenance> provenance = new ArrayList<>();
            for (int i = 1; i <= players; i++) {
                EventFinding f = finding(DropClassification.SERVER_PROCESSING_DROP, "e-" + i);
                findings.add(f);
                provenance.add(new FindingProvenance(f, app("e-" + i, "player-" + i), List.of(app("e-" + i, "player-" + i))));
            }
            for (RepairDecision d : GATE.decide(PLANNER.planFor(findings), provenance)) {
                assertThat(d.scope()).isEqualTo(Scope.ROOM);
                assertThat(d.outcome()).as(players + " players agree").isEqualTo(Outcome.ESCALATE);
                assertThat(d.has(Code.UNCORROBORATED)).isEqualTo(true);
            }
            // The rule until 29 Dec, kept only to reproduce the results published with it.
            for (RepairDecision d : twoPlayerRule.decide(PLANNER.planFor(findings), provenance)) {
                assertThat(d.outcome()).as(players + " players agree, two-player rule").isEqualTo(players >= 2 ? Outcome.ALLOW : Outcome.ESCALATE);
                assertThat(d.has(Code.CORROBORATED_BY_PLAYERS)).isEqualTo(players >= 2);
            }
        }
        assertThat(GATE.policyVersion()).isEqualTo("evidence-gate/2 (fresh-record)");
        assertThat(twoPlayerRule.policyVersion()).isEqualTo("evidence-gate/2 (fresh-record, k=2)");
    }

    @Test
    void theScopeAndRepeatTablesCoverEveryRepair() {
        Set<RecoveryActionType> shared = EnumSet.noneOf(RecoveryActionType.class);
        for (RecoveryActionType t : RecoveryActionType.values()) {
            Scope s = EvidenceGate.scopeOf(t);
            if (s == Scope.ROOM || s == Scope.INFRASTRUCTURE) {
                shared.add(t);
            }
        }
        assertThat(shared).isEqualTo(ProvenanceGuard.SHARED_REPAIRS);
        Set<RecoveryActionType> judged = EnumSet.copyOf(EvidenceGate.CONFIRM_ABSENCE_BEFORE);
        judged.addAll(EvidenceGate.SAFE_TO_REPEAT);
        judged.add(RecoveryActionType.SCALE_CONSUMER); // never automatic in the plan
        assertThat(judged).isEqualTo(ProvenanceGuard.SHARED_REPAIRS);
    }

    // ------------------------------------------------------------------ criterion 5

    @Test
    void everyDecisionNamesItsReasonsAndEvidence() {
        for (EvidenceGate gate : List.of(GATE, TELEMETRY_ONLY)) {
            for (Support support : Support.values()) {
                for (boolean complete : List.of(true, false)) {
                    for (TurnState first : TurnState.values()) {
                        for (TurnState second : TurnState.values()) {
                            Map<String, TurnState> turns = new LinkedHashMap<>();
                            turns.put("turn-1", first);
                            turns.put("turn-2", second);
                            Case c = rescoreCase(turns, support, complete);
                            for (RepairDecision d : gate.decide(c.plan(), c.provenance())) {
                                explains(d);
                            }
                        }
                    }
                }
            }
        }
    }

    /** What every decision must carry. Used by the evaluation-wide check too. */
    public static void explains(RepairDecision d) {
        assertThat(d.reasons().isEmpty()).as("reasons").isEqualTo(false);
        assertThat(d.supportingEvidence().isEmpty()).as("supporting evidence").isEqualTo(false);
        assertThat(d.policyVersion().startsWith(EvidenceGate.VERSION)).as("policy version").isEqualTo(true);
        assertThat(d.evaluatedAt() != null).as("evaluated at").isEqualTo(true);
        assertThat(d.requiresHumanApproval()).as("needs a person").isEqualTo(d.outcome() == Outcome.ESCALATE);
        assertThat(d.action().automatic()).as("automatic").isEqualTo(d.outcome() == Outcome.ALLOW);
        assertThat(d.idempotencyKey() != null && d.idempotencyKey().startsWith("eventlens-")).as("idempotency key").isEqualTo(true);
        if (d.outcome() != Outcome.DENY && EvidenceGate.CONFIRM_ABSENCE_BEFORE.contains(d.action().type())) {
            assertThat(d.preconditions().size()).as("a precondition per turn").isEqualTo(d.action().turnIds().size());
        }
        Set<Code> blocking = EnumSet.of(Code.PLAN_REQUIRES_APPROVAL, Code.NO_PROVENANCE, Code.INCOMPLETE_EVIDENCE, Code.UNCORROBORATED,
                Code.NO_SYSTEM_OF_RECORD, Code.RECORD_UNAVAILABLE, Code.RECORD_TIMED_OUT, Code.RECORD_STALE, Code.RECORD_NOT_ASKED);
        boolean blocked = d.reasons().stream().anyMatch(r -> blocking.contains(r.code()));
        switch (d.outcome()) {
            case DENY -> {
                assertThat(d.has(Code.ALREADY_APPLIED)).as("deny reason").isEqualTo(true);
                assertThat(d.contradictingEvidence().isEmpty()).as("what shows it already happened").isEqualTo(false);
            }
            case ESCALATE -> assertThat(blocked).as("escalation reason").isEqualTo(true);
            case ALLOW -> {
                assertThat(blocked).as("allowed despite a blocking reason " + d.reasons()).isEqualTo(false);
                Set<Code> grounds = EnumSet.of(Code.NO_EFFECT, Code.CLIENT_SCOPE, Code.CORROBORATED_BY_SERVER,
                        Code.CORROBORATED_BY_INFRASTRUCTURE, Code.CORROBORATED_BY_PLAYERS);
                assertThat(d.reasons().stream().anyMatch(r -> grounds.contains(r.code()))).as("positive grounds").isEqualTo(true);
                if (d.scope() == Scope.ROOM || d.scope() == Scope.INFRASTRUCTURE) {
                    assertThat(d.evidenceComplete()).as("complete evidence for a shared repair").isEqualTo(true);
                }
                if (EvidenceGate.CONFIRM_ABSENCE_BEFORE.contains(d.action().type())) {
                    assertThat(d.has(Code.CONFIRMED_NOT_APPLIED) || d.has(Code.ABSENT_FROM_TELEMETRY)).as("proof of absence").isEqualTo(true);
                    assertThat(d.recordEvidence().isEmpty()).as("record answers referenced").isEqualTo(false);
                }
            }
        }
    }

    // ------------------------------------------------------------------ criterion 6

    @Test
    void eachRepairIsJudgedOnItsOwnScope() {
        // One player, uncorroborated, claims a stale screen and a missing score: the snapshot to their
        // own phone runs; the re-scoring, which reaches the room, waits for a person.
        EventFinding staleScreen = finding(DropClassification.STALE_CLIENT_SCREEN, "e-screen");
        EventFinding missing = missingResult("e-wait", "turn-1");
        List<FindingProvenance> provenance = List.of(
                new FindingProvenance(staleScreen, app("e-screen", "player-a"), List.of(app("e-screen", "player-a"))),
                withAnswers(new FindingProvenance(missing, app("e-wait", "player-a"), List.of(app("e-wait", "player-a"))),
                        Map.of("turn-1", TurnState.CONFIRMED_UNSCORED.answer())));
        List<RepairDecision> decisions = GATE.decide(PLANNER.planFor(List.of(staleScreen, missing)), provenance);
        assertThat(decisions.size()).isEqualTo(2);
        RepairDecision snapshot = only(decisions, RecoveryActionType.PUSH_STATE_SNAPSHOT);
        assertThat(snapshot.outcome()).isEqualTo(Outcome.ALLOW);
        assertThat(snapshot.scope()).isEqualTo(Scope.CLIENT);
        assertThat(snapshot.has(Code.CLIENT_SCOPE)).isEqualTo(true);
        RepairDecision rescore = only(decisions, RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(rescore.outcome()).isEqualTo(Outcome.ESCALATE);
        assertThat(rescore.scope()).isEqualTo(Scope.ROOM);
        assertThat(rescore.has(Code.UNCORROBORATED)).isEqualTo(true);
    }

    @Test
    void aRescoreOfSeveralTurnsIsJudgedTurnByTurn() {
        Map<String, TurnState> turns = new LinkedHashMap<>();
        turns.put("turn-1", TurnState.SCORED_BY_SERVER_REPORT);
        turns.put("turn-2", TurnState.CONFIRMED_UNSCORED);
        turns.put("turn-3", TurnState.REPLICA_BEHIND);
        Case c = rescoreCase(turns, Support.SERVER, true);
        List<RepairDecision> decisions = GATE.decide(c.plan(), c.provenance());
        assertThat(decisions.size()).isEqualTo(2);
        assertThat(decisions.get(0).outcome()).isEqualTo(Outcome.ALLOW);
        assertThat(decisions.get(0).action().turnIds()).isEqualTo(List.of("turn-2"));
        assertThat(decisions.get(0).has(Code.PARTLY_APPLIED)).isEqualTo(true);
        assertThat(decisions.get(0).contradictingEvidence().get(0).startsWith("turn turn-1")).isEqualTo(true);
        assertThat(decisions.get(1).outcome()).isEqualTo(Outcome.ESCALATE);
        assertThat(decisions.get(1).action().turnIds()).isEqualTo(List.of("turn-3"));
        assertThat(decisions.get(1).has(Code.RECORD_STALE)).isEqualTo(true);
    }

    // ------------------------------------------------------------------ time of check vs time of use (review 26 Dec, finding A)

    /** The race the review describes, shown happening: ALLOW, then another worker scores, then a blind executor scores again. */
    @Test
    void anAllowRunBlindlyCanStillScoreATurnTwice() {
        ReplicatedRecord server = new ReplicatedRecord(CLOCK).catchUp();
        Room room = new Room(server);
        room.answerLeftWaiting("turn-1");
        RepairDecision d = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(d.outcome()).isEqualTo(Outcome.ALLOW);

        server.commitScore("turn-1");          // another worker scores it after the check
        server.scoreUnconditionally("turn-1"); // the executor acts on the earlier ALLOW
        assertThat(server.scoringEffects("turn-1")).as("scored twice").isEqualTo(2);
    }

    @Test
    void theConditionalOperationClosesTheRace() {
        ReplicatedRecord server = new ReplicatedRecord(CLOCK).catchUp();
        Room room = new Room(server);
        room.answerLeftWaiting("turn-1");
        RepairDecision d = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);

        server.commitScore("turn-1"); // the same race
        Map<String, GameServerRepairs.Result> ran = GameServerRepairs.run(d, server, false);
        assertThat(ran.get("turn-1")).isEqualTo(GameServerRepairs.Result.ALREADY_APPLIED);
        assertThat(server.scoringEffects("turn-1")).as("scored once").isEqualTo(1);
    }

    @Test
    void runningTheSameAllowManyTimesAtOnceHasOneEffect() throws Exception {
        ReplicatedRecord server = new ReplicatedRecord(CLOCK).catchUp();
        Room room = new Room(server);
        room.answerLeftWaiting("turn-1");
        RepairDecision d = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);

        int executors = 32;
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(executors);
        List<java.util.concurrent.Future<GameServerRepairs.Result>> results = new ArrayList<>();
        try {
            for (int i = 0; i < executors; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return GameServerRepairs.run(d, server, false).get("turn-1");
                }));
            }
            go.countDown();
            int applied = 0;
            for (var r : results) {
                if (r.get(5, java.util.concurrent.TimeUnit.SECONDS) == GameServerRepairs.Result.APPLIED) applied++;
            }
            assertThat(applied).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(server.scoringEffects("turn-1")).isEqualTo(1);
    }

    /**
     * Two different repairs (different keys, e.g. raised on two findings) racing on one turn: the key
     * can't help, so the check and the effect must be one atomic step at the server. This tests the
     * simulated server's contract; the PostgreSQL testbed must pass the same test.
     */
    @Test
    void differentRepairsRacingOnOneTurnStillScoreItOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            ReplicatedRecord server = new ReplicatedRecord(CLOCK).catchUp();
            int executors = 32;
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(executors);
            try {
                List<java.util.concurrent.Future<GameServerRepairs.Result>> results = new ArrayList<>();
                for (int i = 0; i < executors; i++) {
                    String key = "repair-" + i;
                    results.add(pool.submit(() -> {
                        go.await();
                        return server.rescoreIfUnscored("turn-1", key);
                    }));
                }
                go.countDown();
                for (var r : results) {
                    r.get(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(server.scoringEffects("turn-1")).as("round " + round).isEqualTo(1);
        }
    }

    @Test
    void decisionsCarryWhatMustStillHoldAndAStableKey() {
        ReplicatedRecord server = new ReplicatedRecord(CLOCK).catchUp();
        Room room = new Room(server);
        room.answerLeftWaiting("turn-1");
        RepairDecision first = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        RepairDecision again = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(first.preconditions().size()).isEqualTo(1);
        assertThat(first.preconditions().get(0).target()).isEqualTo("turn turn-1");
        assertThat(first.preconditions().get(0).mustBe()).isEqualTo(ApplyStatus.NOT_APPLIED);
        assertThat(first.preconditions().get(0).observed().contains("NOT_APPLIED through commit 0 of 0")).isEqualTo(true);
        assertThat(again.idempotencyKey()).as("the same repair proposed again").isEqualTo(first.idempotencyKey());

        // Split decisions are different repairs, with different keys.
        Map<String, TurnState> turns = new LinkedHashMap<>();
        turns.put("turn-1", TurnState.CONFIRMED_UNSCORED);
        turns.put("turn-2", TurnState.REPLICA_BEHIND);
        Case c = rescoreCase(turns, Support.SERVER, true);
        List<RepairDecision> split = GATE.decide(c.plan(), c.provenance());
        assertThat(split.get(0).idempotencyKey().equals(split.get(1).idempotencyKey())).isEqualTo(false);

        // A denied repair has nothing to run, and refuses to. (Until the replica replays the new
        // score, the gate escalates instead: absence on a lagging copy proves nothing.)
        server.commitScore("turn-1");
        assertThat(only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION).outcome())
                .isEqualTo(Outcome.ESCALATE);
        server.catchUp();
        RepairDecision denied = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(denied.outcome()).isEqualTo(Outcome.DENY);
        assertThat(denied.preconditions().isEmpty()).isEqualTo(true);
        assertThat(refuses(() -> GameServerRepairs.run(denied, server, true))).isEqualTo(true);
    }

    @Test
    void anEscalatedRepairRunsOnlyOnceAPersonApproves() {
        Room room = new Room(SystemOfRecord.NONE);
        room.answerLeftWaiting("turn-1");
        RepairDecision held = only(GATE.decide(room.plan(), room.provenance()), RecoveryActionType.REQUEST_REEVALUATION);
        assertThat(held.outcome()).isEqualTo(Outcome.ESCALATE);
        ReplicatedRecord server = new ReplicatedRecord(CLOCK);
        assertThat(refuses(() -> GameServerRepairs.run(held, server, false))).isEqualTo(true);
        // Approved, it still runs conditionally.
        assertThat(GameServerRepairs.run(held, server, true).get("turn-1")).isEqualTo(GameServerRepairs.Result.APPLIED);
        assertThat(held.preconditions().get(0).observed().contains("NO_RECORD")).isEqualTo(true);
    }

    private static boolean refuses(Runnable run) {
        try {
            run.run();
            return false;
        } catch (IllegalStateException refused) {
            return true;
        }
    }

    // ------------------------------------------------------------------ helpers

    private record Case(List<RecoveryAction> plan, List<FindingProvenance> provenance) {
    }

    /**
     * A re-scoring of {@code turns}, with provenance as the tracker would build it: settled turns
     * (scored per the server's report or the record) recorded as such, the record's answers for the rest.
     */
    private static Case rescoreCase(Map<String, TurnState> turns, Support support, boolean complete) {
        List<String> ids = List.copyOf(turns.keySet());
        EventFinding f = missingResult("e-wait", ids.toArray(String[]::new));
        List<Evidence> claim = switch (support) {
            case SERVER -> List.of(new Evidence("e-answer", Reporter.SERVER, "player-a"));
            case ONE_PLAYER, TWO_PLAYERS -> List.of(app("e-answer", "player-a"));
        };
        Set<String> settled = new HashSet<>();
        Map<String, String> settledBy = new LinkedHashMap<>();
        Map<String, RecordAnswer> answers = new LinkedHashMap<>();
        turns.forEach((t, s) -> {
            if (s == TurnState.SCORED_BY_SERVER_REPORT) {
                settled.add(t);
                settledBy.put("turn " + t, "server report e-score-" + t);
            } else if (s == TurnState.RECORD_HOLDS_SCORE) {
                settled.add(t);
                settledBy.put("turn " + t, s.answer().reference());
            } else if (s.answer() != null) {
                answers.put(t, s.answer());
            }
        });
        String contradiction = settled.size() == ids.size() ? "the server has scored turn " + String.join(", ", ids) : null;
        List<FindingProvenance> provenance = new ArrayList<>();
        provenance.add(new FindingProvenance(f, claim.get(0), complete ? claim : List.of(), contradiction, settled, Set.of(), !complete,
                settledBy, answers, Map.of()));
        if (support == Support.TWO_PLAYERS) {
            EventFinding second = missingResult("e-wait-2", ids.toArray(String[]::new));
            provenance.add(new FindingProvenance(second, app("e-answer-2", "player-b"), List.of(app("e-answer-2", "player-b"))));
        }
        return new Case(PLANNER.planFor(List.of(f)), provenance);
    }

    private static FindingProvenance withAnswers(FindingProvenance p, Map<String, RecordAnswer> answers) {
        return new FindingProvenance(p.finding(), p.trigger(), p.claim(), p.contradiction(), p.settledTurns(), p.settledSequences(),
                p.incomplete(), p.settledBy(), answers, p.sequenceAnswers());
    }

    private static Evidence app(String eventId, String player) {
        return new Evidence(eventId, Reporter.APP, player);
    }

    private static RepairDecision only(List<RepairDecision> decisions, RecoveryActionType type) {
        List<RepairDecision> of = decisions.stream().filter(d -> d.action().type() == type).toList();
        assertThat(of.size()).as("decisions on " + type).isEqualTo(1);
        return of.get(0);
    }

    private static EventFinding missingResult(String eventId, String... turns) {
        return new EventFinding(DropClassification.MISSING_BACKEND_RESPONSE, EventSeverity.CRITICAL, "room-1", eventId, 3, List.of(),
                "A new turn started while a previous answer evaluation was unresolved.", "Re-evaluate.", NOW,
                Map.of("unresolvedTurnIds", List.of(turns)));
    }

    private static EventFinding finding(DropClassification type, String eventId) {
        return new EventFinding(type, EventSeverity.WARNING, "room-1", eventId, 3, List.of(), "test", "test", NOW, Map.of());
    }

    /** A game room run through the real detector and tracker, with a system of record. */
    private static final class Room {
        private final EventDropDetector detector;
        private long sequence;

        Room(SystemOfRecord record) {
            detector = new EventDropDetector(new EventLensProperties(5_000, 50, 0), new SuggestionCatalog(), CLOCK, 0,
                    RetentionProperties.DEFAULT, room -> record);
        }

        /** The server starts {@code turn}, records an answer, and starts the next turn without a score report arriving. */
        void answerLeftWaiting(String turn) {
            detector.ingest(event("t-" + turn, GameEventType.TURN_STARTED, turn, ParticipantRole.MODERATOR));
            detector.ingest(event("a-" + turn, GameEventType.ANSWER_SUBMITTED, turn, ParticipantRole.PARTICIPANT));
            detector.ingest(event("t-next-" + turn, GameEventType.TURN_STARTED, turn + "-next", ParticipantRole.MODERATOR));
        }

        List<RecoveryAction> plan() {
            return PLANNER.planFor(detector.analysisFor("room-1").recentFindings());
        }

        List<FindingProvenance> provenance() {
            return detector.provenanceFor("room-1");
        }

        FindingProvenance missingResult() {
            return provenance().stream().filter(p -> p.finding().classification() == DropClassification.MISSING_BACKEND_RESPONSE)
                    .findFirst().orElseThrow();
        }

        private GameEventRequest event(String id, GameEventType type, String turn, ParticipantRole role) {
            return new GameEventRequest("room-1", "room-1", "backend", type, EventSource.BACKEND_MODERATOR, EventChannel.GAME_BACKEND,
                    role, EventStage.SERVER_PROCESSED, id, ++sequence, "game-1", "player-a", turn, 1, null, NOW, Map.of());
        }
    }
}
