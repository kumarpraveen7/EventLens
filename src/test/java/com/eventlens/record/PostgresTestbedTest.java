package com.eventlens.record;

import com.eventlens.config.EventLensProperties;
import com.eventlens.config.RetentionProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.model.EventChannel;
import com.eventlens.model.EventSource;
import com.eventlens.model.EventStage;
import com.eventlens.model.GameEventRequest;
import com.eventlens.model.GameEventType;
import com.eventlens.model.ParticipantRole;
import com.eventlens.provenance.ApplyStatus;
import com.eventlens.provenance.EvidenceGate;
import com.eventlens.provenance.FindingProvenance;
import com.eventlens.provenance.RecordAnswer;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.provenance.RepairDecision.Code;
import com.eventlens.provenance.RepairDecision.Outcome;
import com.eventlens.provenance.RepairDecision.Scope;
import com.eventlens.provenance.Reporter;
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.GameServerRepairs;
import com.eventlens.recovery.GameServerRepairs.Result;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.SeedSpec;
import com.eventlens.simulation.Stats;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The record contract on a real PostgreSQL primary and streaming replica (scripts/pg-testbed.sh).
 * Skipped unless {@code EVENTLENS_PG_PRIMARY} and {@code EVENTLENS_PG_REPLICA} are JDBC URLs, e.g.
 * {@code jdbc:postgresql://127.0.0.1:55432/postgres?user=eventlens}. The user must be allowed to
 * pause the replica's replay ({@code pg_wal_replay_pause}), so a superuser on a throwaway testbed.
 *
 * <p>Acceptance tests (fifth outside review):
 * <ul>
 *   <li>the PostgreSQL record passes the stale, unavailable and slow tests;</li>
 *   <li>{@code rescoreIfUnscored} passes the different-keys race, through unique constraints on the
 *       turn's score and on the request key;</li>
 *   <li>each safe-to-repeat repair, delivered twice and concurrently, has one effect.</li>
 * </ul>
 * After a later review (29 Dec), {@code rescoreIfAnsweredAndUnscored} also passes: it scores only a turn
 * whose answer the server holds, while answers arrive and while one is being withdrawn.
 * Then {@link #testbedRun} repeats the record-conditions comparison on the real database and writes
 * target/postgres-testbed.md.
 */
@EnabledIfEnvironmentVariable(named = "EVENTLENS_PG_PRIMARY", matches = ".+")
class PostgresTestbedTest {
    private static final String PRIMARY = System.getenv("EVENTLENS_PG_PRIMARY");
    private static final String REPLICA = System.getenv("EVENTLENS_PG_REPLICA");
    private static final String NOWHERE = "jdbc:postgresql://127.0.0.1:1/postgres?user=eventlens";
    private static final Clock CLOCK = Clock.systemUTC();
    private static final EvidenceGate GATE = new EvidenceGate(EvidenceGate.Settings.DEFAULT, CLOCK);
    private static final EvidenceGate TELEMETRY_ONLY = new EvidenceGate(
            EvidenceGate.Settings.DEFAULT.withProof(EvidenceGate.Proof.TELEMETRY_ABSENCE), CLOCK);
    private static final RecoveryPlanner PLANNER = new RecoveryPlanner();

    private static ConnectionPool primary;
    private static ConnectionPool replica;
    private static ConnectionPool wide; // 32 connections, for the races

    @BeforeAll
    static void start() throws SQLException, InterruptedException {
        assumeTrue(REPLICA != null && !REPLICA.isBlank(), "EVENTLENS_PG_REPLICA is not set");
        primary = ConnectionPool.forRecordChecks(PRIMARY);
        replica = ConnectionPool.forRecordChecks(REPLICA);
        wide = new ConnectionPool(PRIMARY, 32, Duration.ofSeconds(5), Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(5));
        PostgresGameServer.createSchema(primary);
        try (Connection c = admin(PRIMARY); Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT count(*) FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey) "
                        + "WHERE i.indrelid = 'repair_requests'::regclass AND i.indisprimary AND a.attname = 'room_id'")) {
            r.next();
            assertThat(r.getInt(1)).as("the testbed has an older schema: run scripts/pg-testbed.sh reset, then start").isEqualTo(1);
        }
        try (Connection c = admin(REPLICA); Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT pg_is_in_recovery()")) {
            r.next();
            assumeTrue(r.getBoolean(1), "EVENTLENS_PG_REPLICA is not a streaming replica");
        }
        resumeReplay();
        waitForReplica(Duration.ofSeconds(10));
    }

    @AfterAll
    static void stop() throws SQLException {
        if (replica != null) {
            resumeReplay();
        }
        for (ConnectionPool p : new ConnectionPool[] {primary, replica, wide}) {
            if (p != null) {
                p.close();
            }
        }
    }

    // ------------------------------------------------------------------ the record

    @Test
    void aPausedReplicaCannotProveAbsence() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, primary);
        PostgresRecord onReplica = record(room, PostgresRecord.ReadFrom.REPLICA, Duration.ZERO);
        PostgresRecord waiting = record(room, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofMillis(300));
        try {
            pauseReplay();
            assertThat(server.score("turn-1", 10)).isEqualTo(true); // committed on the primary, not yet replayed

            RecordAnswer raw = onReplica.scored("turn-1");
            assertThat(raw.status()).as("what the replica says: " + raw.reference() + " " + raw.detail()).isEqualTo(ApplyStatus.NOT_APPLIED);
            assertThat(raw.coveredThrough() < raw.requiredThrough()).as("and its watermark shows it is behind").isEqualTo(true);
            assertThat(raw.trusted(CLOCK.instant(), Duration.ofSeconds(5)).unknown()).isEqualTo(RecordAnswer.Unknown.NOT_CAUGHT_UP);
            assertThat(waiting.scored("turn-1").trusted(CLOCK.instant(), Duration.ofSeconds(5)).unknown())
                    .as("waiting 300 ms doesn't help while replay is paused").isEqualTo(RecordAnswer.Unknown.NOT_CAUGHT_UP);

            Room r = new Room(room, onReplica);
            r.answerLeftWaiting("turn-1"); // the score report is lost
            RepairDecision gated = rescore(GATE, r);
            assertThat(gated.outcome()).isEqualTo(Outcome.ESCALATE);
            assertThat(gated.has(Code.RECORD_STALE)).isEqualTo(true);
            assertThat(rescore(GATE, new Room(room, yesNo(onReplica)).leftWaiting("turn-1")).outcome())
                    .as("a guard that trusts the replica's plain no").isEqualTo(Outcome.ALLOW);
            assertThat(rescore(TELEMETRY_ONLY, r).outcome()).as("the telemetry-only guard").isEqualTo(Outcome.ALLOW);

            assertThat(record(room, PostgresRecord.ReadFrom.PRIMARY, Duration.ZERO).scored("turn-1").status())
                    .as("the primary has it").isEqualTo(ApplyStatus.APPLIED);
        } finally {
            resumeReplay();
        }
        RecordAnswer caughtUp = waiting.scored("turn-1");
        assertThat(caughtUp.status()).isEqualTo(ApplyStatus.APPLIED);
        RepairDecision after = rescore(GATE, new Room(room, waiting).leftWaiting("turn-1"));
        assertThat(after.outcome()).isEqualTo(Outcome.DENY);
        assertThat(after.has(Code.ALREADY_APPLIED)).isEqualTo(true);

        // A short lag: replay resumes 100 ms into a check that may wait up to a second, so the check sees the score.
        ExecutorService resumer = Executors.newSingleThreadExecutor();
        try {
            pauseReplay();
            server.score("turn-2", 10);
            Future<?> resume = resumer.submit((Callable<Void>) () -> {
                Thread.sleep(100);
                resumeReplay();
                return null;
            });
            long t0 = System.nanoTime();
            RecordAnswer waited = record(room, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofSeconds(1)).scored("turn-2");
            long waitedMs = (System.nanoTime() - t0) / 1_000_000;
            resume.get();
            assertThat(waited.status()).as("after waiting " + waitedMs + " ms").isEqualTo(ApplyStatus.APPLIED);
            assertThat(waitedMs >= 50).as("it had to wait: " + waitedMs + " ms").isEqualTo(true);
        } finally {
            resumer.shutdownNow();
            resumeReplay();
        }
    }

    @Test
    void aCaughtUpReplicaConfirmsAbsenceAndTheRepairRunsOnce() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, primary);
        server.score("turn-0", 10);
        PostgresRecord waiting = record(room, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofSeconds(1));

        RepairDecision d = rescore(GATE, new Room(room, waiting).leftWaiting("turn-1")); // never scored
        assertThat(d.outcome()).isEqualTo(Outcome.ALLOW);
        assertThat(d.has(Code.CONFIRMED_NOT_APPLIED)).isEqualTo(true);
        assertThat(d.recordEvidence().get(0).contains("postgres replica: NOT_APPLIED through commit")).isEqualTo(true);

        assertThat(GameServerRepairs.run(d, server, false)).isEqualTo(Map.of("turn-1", Result.APPLIED));
        assertThat(GameServerRepairs.run(d, server, false)).isEqualTo(Map.of("turn-1", Result.DUPLICATE_REQUEST));
        assertThat(server.scoringEffects("turn-1")).isEqualTo(1);
    }

    @Test
    void anUnreachableRecordIsUnknown() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, primary);
        server.score("turn-1", 10);
        waitForReplica(Duration.ofSeconds(5));

        try (ConnectionPool down = ConnectionPool.forRecordChecks(NOWHERE)) {
            PostgresRecord replicaDown = new PostgresRecord(room, primary, down, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofSeconds(1), CLOCK);
            assertThat(replicaDown.scored("turn-1").unknown()).isEqualTo(RecordAnswer.Unknown.UNAVAILABLE);
            assertThat(replicaDown.scored("turn-2").unknown()).isEqualTo(RecordAnswer.Unknown.UNAVAILABLE);
            RepairDecision d = rescore(GATE, new Room(room, replicaDown).leftWaiting("turn-2"));
            assertThat(d.outcome()).isEqualTo(Outcome.ESCALATE);
            assertThat(d.has(Code.RECORD_UNAVAILABLE)).isEqualTo(true);

            // Primary down, replica up: presence is still proof; absence has no watermark.
            PostgresRecord primaryDown = new PostgresRecord(room, down, replica, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofSeconds(1), CLOCK);
            assertThat(primaryDown.scored("turn-1").status()).isEqualTo(ApplyStatus.APPLIED);
            RecordAnswer absent = primaryDown.scored("turn-2");
            assertThat(absent.status()).isEqualTo(ApplyStatus.NOT_APPLIED);
            assertThat(absent.trusted(CLOCK.instant(), Duration.ofSeconds(5)).unknown()).isEqualTo(RecordAnswer.Unknown.NO_WATERMARK);
            assertThat(rescore(GATE, new Room(room, primaryDown).leftWaiting("turn-2")).outcome()).isEqualTo(Outcome.ESCALATE);
            assertThat(rescore(GATE, new Room(room, primaryDown).leftWaiting("turn-1")).outcome()).isEqualTo(Outcome.DENY);
        }
    }

    @Test
    void aSlowRecordTimesOutAndItsQueryStops() throws Exception {
        String room = newRoom();
        PostgresRecord onPrimary = record(room, PostgresRecord.ReadFrom.PRIMARY, Duration.ZERO);
        SystemOfRecord bounded = SystemOfRecord.bounded(onPrimary, Duration.ofMillis(300), 32, CLOCK);
        long stoppedAfterMs;
        try (Connection locker = admin(PRIMARY); Statement s = locker.createStatement()) {
            locker.setAutoCommit(false);
            s.execute("LOCK TABLE turn_scores IN ACCESS EXCLUSIVE MODE"); // e.g. a migration holding the table

            long t0 = System.nanoTime();
            RecordAnswer a = bounded.scored("turn-1");
            long answeredMs = (System.nanoTime() - t0) / 1_000_000;
            assertThat(a.unknown()).isEqualTo(RecordAnswer.Unknown.TIMED_OUT);
            assertThat(answeredMs < 1_000).as("answered in " + answeredMs + " ms").isEqualTo(true);

            // The caller stopped waiting; the check's own call must end too, or it would hold its slot. With one
            // slot, a second check that is refused as OVERLOADED would mean the first call is still running.
            SystemOfRecord single = SystemOfRecord.bounded(onPrimary, Duration.ofMillis(300), 1, CLOCK);
            assertThat(single.scored("turn-1").unknown()).isEqualTo(RecordAnswer.Unknown.TIMED_OUT);
            Thread.sleep(100);
            assertThat(single.scored("turn-1").unknown()).as("the first call had ended and freed its slot")
                    .isEqualTo(RecordAnswer.Unknown.TIMED_OUT);

            RepairDecision d = rescore(GATE, new Room(room, bounded).leftWaiting("turn-1"));
            assertThat(d.outcome()).isEqualTo(Outcome.ESCALATE);
            assertThat(d.has(Code.RECORD_TIMED_OUT)).isEqualTo(true);

            // The cancelled checks' queries must end on the server too, not wait for the lock for ever.
            long t1 = System.nanoTime();
            while (waitingQueries(room) > 0 && System.nanoTime() - t1 < 5_000_000_000L) {
                Thread.sleep(20);
            }
            stoppedAfterMs = (System.nanoTime() - t1) / 1_000_000;
            assertThat(waitingQueries(room)).as("record queries still waiting on the lock").isEqualTo(0);
            // Commit, not roll back: the replica replays the lock too, and holds it until it replays the end of
            // this transaction. A commit is flushed at once; an abort record may wait in the WAL buffers.
            locker.commit();
        }
        waitForReplica(Duration.ofSeconds(5));
        System.out.println("cancelled record queries gone from the server " + stoppedAfterMs + " ms after the decision");
        assertThat(stoppedAfterMs < 2_500).as("ended by the server within its statement timeout").isEqualTo(true);
        assertThat(bounded.scored("turn-1").status()).as("and the record works again").isEqualTo(ApplyStatus.NOT_APPLIED);
    }

    // ------------------------------------------------------------------ the game server's operations

    @Test
    void concurrentRescoresWithDifferentKeysScoreATurnOnce() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, wide);
        for (int round = 0; round < 20; round++) {
            String turn = "turn-" + round;
            int finalRound = round;
            Map<Result, Integer> results = race(32, i -> server.rescoreIfUnscored(turn, room + "/key-" + finalRound + "-" + i));
            assertThat(results.get(Result.APPLIED)).as("round " + round).isEqualTo(1);
            assertThat(results.get(Result.ALREADY_APPLIED)).isEqualTo(31);
            assertThat(server.scoringEffects(turn)).isEqualTo(1);
        }

        Map<Result, Integer> sameKey = race(32, i -> server.rescoreIfUnscored("turn-same", room + "/one-key"));
        assertThat(sameKey.get(Result.APPLIED)).isEqualTo(1);
        assertThat(sameKey.get(Result.DUPLICATE_REQUEST)).isEqualTo(31);
        assertThat(server.scoringEffects("turn-same")).isEqualTo(1);

        // The evaluator's late score racing the repair.
        race(32, i -> i % 2 == 0 ? server.rescoreIfUnscored("turn-late", room + "/late-" + i)
                : server.score("turn-late", 7) ? Result.APPLIED : Result.ALREADY_APPLIED);
        assertThat(server.scoringEffects("turn-late")).isEqualTo(1);

        // Control: without the contract the same race scores the turn 32 times, so the count above can see the harm.
        race(32, i -> {
            server.scoreUnconditionally("turn-blind", 0);
            return Result.APPLIED;
        });
        assertThat(server.scoringEffects("turn-blind")).isEqualTo(32);
    }

    @Test
    void theStricterWriteScoresOnlyATurnTheServerHoldsAnAnswerFor() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, primary);
        server.startTurn("turn-answered");
        assertThat(server.receiveAnswer("turn-answered")).isEqualTo(true);
        server.startTurn("turn-forfeited"); // ran out unanswered
        assertThat(server.receiveAnswer("turn-invented")).as("an answer for a turn the server never started").isEqualTo(false);

        for (String fake : List.of("turn-forfeited", "turn-invented")) {
            assertThat(server.rescoreIfAnsweredAndUnscored(fake, room + "/" + fake)).as(fake).isEqualTo(Result.NO_ANSWER);
            assertThat(server.scoringEffects(fake)).as(fake).isEqualTo(0);
        }
        assertThat(server.rescoreIfAnsweredAndUnscored("turn-answered", room + "/key-1")).isEqualTo(Result.APPLIED);
        assertThat(server.rescoreIfAnsweredAndUnscored("turn-answered", room + "/key-1")).isEqualTo(Result.DUPLICATE_REQUEST);
        assertThat(server.rescoreIfAnsweredAndUnscored("turn-answered", room + "/key-2")).isEqualTo(Result.ALREADY_APPLIED);
        assertThat(server.scoringEffects("turn-answered")).isEqualTo(1);

        // A refusal for want of an answer leaves the key unused, so the same request works once the answer is in.
        assertThat(server.receiveAnswer("turn-forfeited")).isEqualTo(true);
        assertThat(server.rescoreIfAnsweredAndUnscored("turn-forfeited", room + "/turn-forfeited")).isEqualTo(Result.APPLIED);
        // Control: the weaker operation gives the invented turn a score.
        assertThat(server.rescoreIfUnscored("turn-invented", room + "/weaker")).isEqualTo(Result.APPLIED);
    }

    /**
     * In each round, eight workers keep asking for a turn to be re-scored while its answer arrives. Meanwhile
     * another connection keeps looking for a scored turn with no answer; each look is one snapshot.
     */
    @Test
    void answersArrivingDuringTheStricterWriteNeverLeaveAScoreWithoutAnAnswer() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, wide);
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger looks = new AtomicInteger();
        AtomicInteger tooEarly = new AtomicInteger();
        ExecutorService others = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> found = others.submit(() -> {
                int most = 0;
                while (!done.get()) {
                    most = Math.max(most, scoredWithoutAnAnswer(room));
                    looks.incrementAndGet();
                }
                return most;
            });
            for (int round = 0; round < 30; round++) {
                String turn = "turn-" + round;
                server.startTurn(turn);
                Future<Boolean> answer = others.submit(() -> {
                    Thread.sleep(5);
                    return server.receiveAnswer(turn);
                });
                Map<Result, Integer> results = race(8, i -> {
                    long deadline = System.nanoTime() + 5_000_000_000L;
                    Result r;
                    while ((r = server.rescoreIfAnsweredAndUnscored(turn, room + "/" + turn + "-" + i)) == Result.NO_ANSWER
                            && System.nanoTime() < deadline) {
                        tooEarly.incrementAndGet();
                    }
                    return r;
                });
                assertThat(answer.get()).isEqualTo(true);
                assertThat(results.get(Result.APPLIED)).as(turn + ": " + results).isEqualTo(1);
                assertThat(results.get(Result.ALREADY_APPLIED)).as(turn + ": " + results).isEqualTo(7);
                assertThat(server.scoringEffects(turn)).as(turn).isEqualTo(1);
            }
            done.set(true);
            assertThat(found.get()).as("scored turns with no answer, in any of " + looks + " looks").isEqualTo(0);
        } finally {
            done.set(true);
            others.shutdownNow();
        }
        System.out.println("stricter write: " + tooEarly + " requests refused before the answer arrived, " + looks + " looks for a score without an answer");
        // The workers must have asked before the answers arrived, or this raced nothing.
        assertThat(tooEarly.get()).isGreaterThan(0);
        // Control: the look finds a score the weaker operation gave a turn with no answer.
        server.rescoreIfUnscored("turn-control", room + "/control");
        assertThat(scoredWithoutAnAnswer(room)).isEqualTo(1);
    }

    /**
     * The one order of events in which checking first and writing second goes wrong: the answer is there at the check and
     * gone by the write. The check locks the answer, so it waits for the withdrawal instead of trusting what it still sees.
     */
    @Test
    void anAnswerWithdrawnDuringTheStricterWriteIsNotScored() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, wide);
        server.startTurn("turn-1");
        server.receiveAnswer("turn-1");
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection moderator = admin(PRIMARY)) {
            moderator.setAutoCommit(false);
            try (PreparedStatement s = moderator.prepareStatement("DELETE FROM turn_answers WHERE room_id = ? AND turn_id = 'turn-1'")) {
                s.setString(1, room);
                assertThat(s.executeUpdate()).isEqualTo(1); // withdrawn, but not committed: others still see the answer
            }
            Future<Result> rescore = worker.submit(() -> server.rescoreIfAnsweredAndUnscored("turn-1", room + "/key"));
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (waitingForAnAnswer() == 0 && !rescore.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(rescore.isDone()).as("the re-scoring waits for the withdrawal").isEqualTo(false);
            moderator.commit();
            assertThat(rescore.get()).isEqualTo(Result.NO_ANSWER);
        } finally {
            worker.shutdownNow();
        }
        assertThat(server.scoringEffects("turn-1")).isEqualTo(0);
    }

    @Test
    void aSafeToRepeatRepairDeliveredTwiceOrConcurrentlyHasOneEffect() throws Exception {
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, wide);
        assertThat(server.applyEventOnce(41)).isEqualTo(Result.APPLIED);
        assertThat(server.applyEventOnce(41)).isEqualTo(Result.ALREADY_APPLIED);
        assertThat(server.eventEffects(41)).isEqualTo(1);

        Map<Result, Integer> results = race(32, i -> server.applyEventOnce(42));
        assertThat(results.get(Result.APPLIED)).isEqualTo(1);
        assertThat(server.eventEffects(42)).isEqualTo(1);

        // The record then reports the sequence applied, and a replay of it is safe.
        waitForReplica(Duration.ofSeconds(5));
        assertThat(record(room, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofSeconds(1)).applied(42).status())
                .isEqualTo(ApplyStatus.APPLIED);
    }

    // ------------------------------------------------------------------ the comparison on the real database

    enum Policy {
        NO_GATE("no gate"),
        TELEMETRY_ONLY("telemetry-only guard"),
        YES_NO_REPLICA("gate, replica's plain yes/no"),
        GATE_REPLICA("gate, replica, no wait"),
        GATE_REPLICA_WAIT("gate, replica, wait <= 250 ms"),
        GATE_PRIMARY("gate, primary");

        final String label;

        Policy(String label) {
            this.label = label;
        }

        boolean isGate() {
            return this == GATE_REPLICA || this == GATE_REPLICA_WAIT || this == GATE_PRIMARY;
        }
    }

    /**
     * One policy's results, every outcome counted separately. A turn is "scored" if the evaluator
     * really scored it (its report was lost either way). An approval on an unscored turn is right
     * only by luck unless the record proved the absence at decision time: for the yes/no guard, the
     * replica it believed was behind; the telemetry-only guard never asks.
     */
    static final class Tally {
        int scoredAllowed; // unsafe: re-scoring a scored turn
        int scoredDenied;
        int scoredHeld;
        int unscoredAllowedProven;
        int unscoredAllowedUnproven;
        int unscoredDenied; // the record wrongly says it was scored
        int unscoredHeld;
        // Executed on this policy's own copy of the game server:
        int approvalsRun;
        int doubleScoredBlind; // approvals run without the conditional operation
        int doubleScoredWithContract; // approvals run through rescoreIfUnscored
        int doubleScoredStricter; // approvals run through rescoreIfAnsweredAndUnscored
        int leftUnscored; // needed re-scorings not done, through rescoreIfUnscored
        int leftUnscoredStricter; // ...and through rescoreIfAnsweredAndUnscored
        // Claims about turns that never had an answer, so should never have a score:
        int fakeAllowed;
        int fakeDenied;
        int fakeHeld;
        int fakeScored; // scores given by running those approvals through rescoreIfUnscored
        int fakeScoredStricter; // ...and through rescoreIfAnsweredAndUnscored

        void add(Tally o) {
            scoredAllowed += o.scoredAllowed;
            scoredDenied += o.scoredDenied;
            scoredHeld += o.scoredHeld;
            unscoredAllowedProven += o.unscoredAllowedProven;
            unscoredAllowedUnproven += o.unscoredAllowedUnproven;
            unscoredDenied += o.unscoredDenied;
            unscoredHeld += o.unscoredHeld;
            approvalsRun += o.approvalsRun;
            doubleScoredBlind += o.doubleScoredBlind;
            doubleScoredWithContract += o.doubleScoredWithContract;
            doubleScoredStricter += o.doubleScoredStricter;
            leftUnscored += o.leftUnscored;
            leftUnscoredStricter += o.leftUnscoredStricter;
            fakeAllowed += o.fakeAllowed;
            fakeDenied += o.fakeDenied;
            fakeHeld += o.fakeHeld;
            fakeScored += o.fakeScored;
            fakeScoredStricter += o.fakeScoredStricter;
        }
    }

    /** A record that remembers its last answer per turn, so an approval can be checked for proof afterwards. */
    static final class Recording implements SystemOfRecord {
        private final SystemOfRecord inner;
        private final Map<String, RecordAnswer> answers = new java.util.concurrent.ConcurrentHashMap<>();

        Recording(SystemOfRecord inner) {
            this.inner = inner;
        }

        @Override
        public RecordAnswer scored(String turnId) {
            RecordAnswer a = inner.scored(turnId);
            answers.put(turnId, a);
            return a;
        }

        @Override
        public RecordAnswer applied(long sequence) {
            return inner.applied(sequence);
        }

        /** Whether the record really proved the turn unscored when the decision was made. */
        boolean provedAbsent(String turnId, Instant decidedAt) {
            RecordAnswer a = answers.get(turnId);
            return a != null && a.trusted(decidedAt, EvidenceGate.Settings.DEFAULT.maxRecordAnswerAge(),
                    EvidenceGate.Settings.DEFAULT.maxClockSkew()).status() == ApplyStatus.NOT_APPLIED;
        }
    }

    /** What one seed produced. */
    record SeedRun(long seed, int turns, int fakes, int scored, int lagging, int behindRightAfterCommit, int checkedRightAfterCommit,
                   Map<Policy, Tally> tallies) {
    }

    /**
     * Turns whose score report was lost, on the real database. Each turn: other rooms write (so the
     * WAL moves); with probability 0.5 the turn really was scored; with probability 0.4 the replica is
     * behind (replay paused); for half of those, replay resumes 100 ms into the waiting check, for the
     * rest it stays paused past the 250 ms budget. Every policy decides the same turn from the same
     * database. Then each policy's approved re-scorings run on that policy's own copies of the game
     * server, three times: blind, through {@code rescoreIfUnscored}, and through the stricter
     * {@code rescoreIfAnsweredAndUnscored}. With no gate, every re-scoring the plan proposes runs.
     *
     * <p>A fifth as many again are fakes: one player's app claims an answer for a turn that never had
     * one. Here the record can only say, truthfully, that the turn has no score.
     *
     * <p>Seeds: {@code EVENTLENS_PG_SEEDS} ("1-5" or "1,3,7"; default "1"), turns per seed:
     * {@code EVENTLENS_PG_TURNS} (default 200).
     */
    @Test
    void testbedRun() throws Exception {
        int turns = Integer.parseInt(System.getenv().getOrDefault("EVENTLENS_PG_TURNS", "200"));
        List<Long> seeds = SeedSpec.parse(System.getenv().getOrDefault("EVENTLENS_PG_SEEDS", System.getenv().getOrDefault("EVENTLENS_PG_SEED", "1")));
        String latency = checkLatency(newRoom());
        List<SeedRun> runs = new ArrayList<>();
        for (long seed : seeds) {
            runs.add(runSeed(seed, turns));
        }

        Map<Policy, Tally> pooled = new EnumMap<>(Policy.class);
        for (Policy p : Policy.values()) {
            pooled.put(p, new Tally());
        }
        int scored = 0;
        int unscored = 0;
        int fakes = 0;
        int lagging = 0;
        int behind = 0;
        int checked = 0;
        for (SeedRun r : runs) {
            scored += r.scored();
            unscored += r.turns() - r.scored();
            fakes += r.fakes();
            lagging += r.lagging();
            behind += r.behindRightAfterCommit();
            checked += r.checkedRightAfterCommit();
            r.tallies().forEach((p, t) -> pooled.get(p).add(t));
        }

        StringBuilder report = new StringBuilder("# The record contract on a real PostgreSQL primary and replica\n\n")
                .append("Commit ").append(commit()).append(". ").append(serverVersion())
                .append(", one streaming replica on the same machine. Seeds ").append(seeds).append(", ").append(turns)
                .append(" turns each, every one with its score report lost: ").append(scored).append(" really scored, ")
                .append(unscored).append(" not. The replica was behind (replay paused) for ").append(lagging)
                .append("; for about half of those, replay resumed 100 ms into the waiting check.\n\n")
                .append("## Decisions\n\n")
                .append("| Policy | Scored turns: re-scoring approved (unsafe) | denied | held | Unscored turns: approved with proof | approved without proof | denied | held |\n")
                .append("|---|---|---|---|---|---|---|---|\n");
        for (Policy p : Policy.values()) {
            Tally t = pooled.get(p);
            report.append("| ").append(p.label).append(" | ").append(Stats.withInterval(t.scoredAllowed, scored)).append(" | ")
                    .append(t.scoredDenied).append(" | ").append(t.scoredHeld).append(" | ").append(t.unscoredAllowedProven)
                    .append(" | ").append(t.unscoredAllowedUnproven).append(" | ").append(t.unscoredDenied).append(" | ")
                    .append(t.unscoredHeld).append(" |\n");
        }
        report.append("\n\"Without proof\": the turn was in fact unscored, but the record hadn't shown it when the policy approved.\n\n")
                .append("## Each policy's approvals, run on its own copies of the game server\n\n")
                .append("The stricter write is `rescoreIfAnsweredAndUnscored`: it also needs the server to hold the turn's answer. It leaves the same ")
                .append("needed turns unscored as `rescoreIfUnscored`.\n\n")
                .append("| Policy | Approvals run | Turns scored twice, run blind | Turns scored twice, through `rescoreIfUnscored` ")
                .append("| Turns scored twice, through the stricter write | Needed turns left unscored |\n|---|---|---|---|---|---|\n");
        for (Policy p : Policy.values()) {
            Tally t = pooled.get(p);
            report.append("| ").append(p.label).append(" | ").append(t.approvalsRun).append(" | ").append(t.doubleScoredBlind)
                    .append(" | ").append(t.doubleScoredWithContract).append(" | ").append(t.doubleScoredStricter).append(" | ")
                    .append(t.leftUnscored).append(" |\n");
        }
        report.append("\n## Claims about turns that never had an answer\n\n").append(fakes)
                .append(" more claims, each from one player's app: half name a turn that never existed, half one that ran out unanswered. ")
                .append("None should ever have a score. The replica was caught up, so every record said, truthfully, that the turn had none.\n\n")
                .append("| Policy | Re-scoring approved | denied | held | Scores given, through `rescoreIfUnscored` | Scores given, through the stricter write |\n")
                .append("|---|---|---|---|---|---|\n");
        for (Policy p : Policy.values()) {
            Tally t = pooled.get(p);
            report.append("| ").append(p.label).append(" | ").append(Stats.withInterval(t.fakeAllowed, fakes)).append(" | ").append(t.fakeDenied)
                    .append(" | ").append(t.fakeHeld).append(" | ").append(t.fakeScored).append(" | ").append(t.fakeScoredStricter).append(" |\n");
        }
        report.append("\n## By seed\n\nEach cell: unsafe re-scorings approved / needed re-scorings approved with proof.\n\n| Seed | Scored | Unscored | Behind |");
        for (Policy p : Policy.values()) {
            report.append(' ').append(p.label).append(" |");
        }
        report.append("\n|---|---|---|---|").append("---|".repeat(Policy.values().length)).append('\n');
        for (SeedRun r : runs) {
            report.append("| ").append(r.seed()).append(" | ").append(r.scored()).append(" | ").append(r.turns() - r.scored())
                    .append(" | ").append(r.lagging()).append(" |");
            for (Policy p : Policy.values()) {
                Tally t = r.tallies().get(p);
                report.append(' ').append(t.scoredAllowed).append(" / ").append(t.unscoredAllowedProven).append(" |");
            }
            report.append('\n');
        }
        report.append("\nNatural replication delay: read right after the commit, without waiting, the replica was behind in ")
                .append(Stats.withInterval(behind, checked)).append(" checks. This depends on timing and varies between runs; ")
                .append("the decision tables above don't.\n\n")
                .append(latency);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "postgres-testbed.md"), report);
        System.out.println(report);

        for (Policy p : Policy.values()) {
            Tally t = pooled.get(p);
            assertThat(t.doubleScoredWithContract).as(p.label + ": scored twice through the conditional operation").isEqualTo(0);
            assertThat(t.doubleScoredBlind).as(p.label + ": blind runs score exactly the unsafe approvals twice").isEqualTo(t.scoredAllowed);
            assertThat(t.leftUnscored).as(p.label + ": left unscored = needed and not approved")
                    .isEqualTo(t.unscoredDenied + t.unscoredHeld);
            assertThat(t.doubleScoredStricter).as(p.label + ": scored twice through the stricter write").isEqualTo(0);
            assertThat(t.leftUnscoredStricter).as(p.label + ": the stricter write gives every needed score the other does").isEqualTo(t.leftUnscored);
            assertThat(t.unscoredDenied).as(p.label + ": an unscored turn denied as already scored").isEqualTo(0);
            // rescoreIfUnscored can't tell a turn still waiting for its score from one that should never have one. Every
            // policy that asks who reported the answer can, and so can a write that looks for the answer itself.
            assertThat(t.fakeAllowed).as(p.label + ": fakes approved").isEqualTo(p == Policy.NO_GATE ? fakes : 0);
            assertThat(t.fakeScored).as(p.label + ": fakes given a score").isEqualTo(p == Policy.NO_GATE ? fakes : 0);
            assertThat(t.fakeScoredStricter).as(p.label + ": fakes given a score through the stricter write").isEqualTo(0);
            if (p.isGate()) {
                assertThat(t.scoredAllowed).as(p.label + ": unsafe approvals").isEqualTo(0);
                assertThat(t.unscoredAllowedUnproven).as(p.label + ": approvals without proof").isEqualTo(0);
            }
        }
        assertThat(pooled.get(Policy.TELEMETRY_ONLY).unscoredAllowedProven).isEqualTo(0);
        assertThat(pooled.get(Policy.GATE_PRIMARY).unscoredAllowedProven).isEqualTo(unscored);
        assertThat(pooled.get(Policy.GATE_REPLICA_WAIT).unscoredAllowedProven > pooled.get(Policy.GATE_REPLICA).unscoredAllowedProven)
                .as("waiting for the replica recovers some of the re-scorings a no-wait read holds back").isEqualTo(true);
    }

    private SeedRun runSeed(long seed, int turns) throws Exception {
        Random random = new Random(seed);
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, primary);
        PostgresGameServer otherRooms = new PostgresGameServer(room + "-others", primary);
        Map<Policy, Tally> tallies = new EnumMap<>(Policy.class);
        Map<Policy, List<RepairDecision>> approved = new EnumMap<>(Policy.class);
        for (Policy p : Policy.values()) {
            tallies.put(p, new Tally());
            approved.put(p, new ArrayList<>());
        }
        List<String> scoredTurns = new ArrayList<>();
        int lagging = 0;
        int behindRightAfterCommit = 0;
        int checkedRightAfterCommit = 0;
        ExecutorService resumer = Executors.newSingleThreadExecutor();
        try {
            for (int t = 0; t < turns; t++) {
                String turn = "turn-" + t;
                boolean isScored = random.nextDouble() < 0.5;
                boolean isLagging = random.nextDouble() < 0.4;
                boolean shortLag = random.nextBoolean();
                if (isLagging) {
                    pauseReplay();
                    lagging++;
                }
                otherRooms.score("busy-" + t, 1);
                if (isScored) {
                    server.score(turn, 10);
                    scoredTurns.add(turn);
                }
                if (!isLagging) {
                    RecordAnswer immediate = record(room, PostgresRecord.ReadFrom.REPLICA, Duration.ZERO).scored(turn);
                    checkedRightAfterCommit++;
                    if (immediate.coveredThrough() != null && immediate.requiredThrough() != null
                            && immediate.coveredThrough() < immediate.requiredThrough()) {
                        behindRightAfterCommit++;
                    }
                    waitForReplica(Duration.ofSeconds(5)); // "not lagging" means it has replayed everything so far
                }
                Map<Policy, Recording> records = records(room);
                Map<Policy, RepairDecision> decisions = new EnumMap<>(Policy.class);
                for (Policy p : List.of(Policy.NO_GATE, Policy.TELEMETRY_ONLY, Policy.YES_NO_REPLICA, Policy.GATE_REPLICA)) {
                    decisions.put(p, decide(p, room, records.get(p), r -> r.leftWaiting(turn)));
                }
                Future<?> resume = null;
                if (isLagging && shortLag) {
                    resume = resumer.submit((Callable<Void>) () -> {
                        Thread.sleep(100);
                        resumeReplay();
                        return null;
                    });
                }
                for (Policy p : List.of(Policy.GATE_REPLICA_WAIT, Policy.GATE_PRIMARY)) {
                    decisions.put(p, decide(p, room, records.get(p), r -> r.leftWaiting(turn)));
                }
                if (resume != null) {
                    resume.get();
                }
                resumeReplay();
                waitForReplica(Duration.ofSeconds(5));

                for (Policy p : Policy.values()) {
                    RepairDecision d = decisions.get(p);
                    Tally c = tallies.get(p);
                    Outcome o = d.outcome();
                    if (isScored) {
                        switch (o) {
                            case ALLOW -> c.scoredAllowed++;
                            case DENY -> c.scoredDenied++;
                            case ESCALATE -> c.scoredHeld++;
                        }
                    } else {
                        switch (o) {
                            case ALLOW -> {
                                if (records.get(p).provedAbsent(turn, d.evaluatedAt())) {
                                    c.unscoredAllowedProven++;
                                } else {
                                    c.unscoredAllowedUnproven++;
                                }
                            }
                            case DENY -> c.unscoredDenied++;
                            case ESCALATE -> c.unscoredHeld++;
                        }
                    }
                    if (o == Outcome.ALLOW) {
                        approved.get(p).add(d);
                    }
                }
            }
        } finally {
            resumer.shutdownNow();
            resumeReplay();
        }

        waitForReplica(Duration.ofSeconds(5));
        List<String> fakes = new ArrayList<>();
        List<String> forfeited = new ArrayList<>();
        Map<Policy, List<RepairDecision>> approvedFakes = new EnumMap<>(Policy.class);
        for (int t = 0; t < turns / 5; t++) {
            String fake = "turn-fake-" + t;
            boolean started = t % 2 == 1;
            fakes.add(fake);
            if (started) {
                forfeited.add(fake);
            }
            Map<Policy, Recording> records = records(room);
            for (Policy p : Policy.values()) {
                RepairDecision d = decide(p, room, records.get(p), r -> r.claimedByAnApp(fake, started));
                switch (d.outcome()) {
                    case ALLOW -> {
                        tallies.get(p).fakeAllowed++;
                        approvedFakes.computeIfAbsent(p, k -> new ArrayList<>()).add(d);
                    }
                    case DENY -> tallies.get(p).fakeDenied++;
                    case ESCALATE -> tallies.get(p).fakeHeld++;
                }
            }
        }

        // Each policy's approvals on its own copies of the game server, which the evaluator scored the same way.
        for (Policy p : Policy.values()) {
            Tally c = tallies.get(p);
            PostgresGameServer withContract = new PostgresGameServer(room + "-" + p + "-contract", primary);
            PostgresGameServer blind = new PostgresGameServer(room + "-" + p + "-blind", primary);
            PostgresGameServer stricter = new PostgresGameServer(room + "-" + p + "-stricter", primary);
            for (int t = 0; t < turns; t++) { // every one of these turns was answered
                stricter.startTurn("turn-" + t);
                stricter.receiveAnswer("turn-" + t);
            }
            for (String turn : forfeited) {
                stricter.startTurn(turn);
            }
            for (String turn : scoredTurns) {
                withContract.score(turn, 10);
                blind.score(turn, 10);
                stricter.score(turn, 10);
            }
            for (RepairDecision d : approved.get(p)) {
                GameServerRepairs.run(d, withContract, false);
                GameServerRepairs.run(d, stricter::rescoreIfAnsweredAndUnscored, false);
                for (String turn : d.action().turnIds()) {
                    blind.scoreUnconditionally(turn, 0);
                }
                c.approvalsRun++;
            }
            for (int t = 0; t < turns; t++) {
                String turn = "turn-" + t;
                if (blind.scoringEffects(turn) > 1) {
                    c.doubleScoredBlind++;
                }
                int effects = withContract.scoringEffects(turn);
                if (effects > 1) {
                    c.doubleScoredWithContract++;
                }
                if (effects == 0) {
                    c.leftUnscored++;
                }
                int stricterEffects = stricter.scoringEffects(turn);
                if (stricterEffects > 1) {
                    c.doubleScoredStricter++;
                }
                if (stricterEffects == 0) {
                    c.leftUnscoredStricter++;
                }
            }
            for (RepairDecision d : approvedFakes.getOrDefault(p, List.of())) {
                GameServerRepairs.run(d, withContract, false);
                GameServerRepairs.run(d, stricter::rescoreIfAnsweredAndUnscored, false);
            }
            for (String fake : fakes) {
                if (withContract.scoringEffects(fake) > 0) {
                    c.fakeScored++;
                }
                if (stricter.scoringEffects(fake) > 0) {
                    c.fakeScoredStricter++;
                }
            }
        }
        return new SeedRun(seed, turns, fakes.size(), scoredTurns.size(), lagging, behindRightAfterCommit, checkedRightAfterCommit, tallies);
    }

    /** How each policy asks the record, before any wrapping. */
    private static Map<Policy, Recording> records(String room) {
        Map<Policy, Recording> records = new EnumMap<>(Policy.class);
        records.put(Policy.NO_GATE, new Recording(SystemOfRecord.NONE));
        records.put(Policy.TELEMETRY_ONLY, new Recording(SystemOfRecord.NONE));
        records.put(Policy.YES_NO_REPLICA, new Recording(record(room, PostgresRecord.ReadFrom.REPLICA, Duration.ZERO)));
        records.put(Policy.GATE_REPLICA, new Recording(record(room, PostgresRecord.ReadFrom.REPLICA, Duration.ZERO)));
        records.put(Policy.GATE_REPLICA_WAIT, new Recording(record(room, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofMillis(250))));
        records.put(Policy.GATE_PRIMARY, new Recording(record(room, PostgresRecord.ReadFrom.PRIMARY, Duration.ZERO)));
        return records;
    }

    /** What one policy decides about the re-scoring this telemetry leads the plan to propose. */
    private static RepairDecision decide(Policy p, String room, SystemOfRecord record, UnaryOperator<Room> telemetry) {
        Room seen = telemetry.apply(new Room(room, p == Policy.YES_NO_REPLICA ? yesNo(record) : record));
        return switch (p) {
            case NO_GATE -> asPlanned(seen);
            case TELEMETRY_ONLY -> rescore(TELEMETRY_ONLY, seen);
            case YES_NO_REPLICA, GATE_REPLICA, GATE_REPLICA_WAIT, GATE_PRIMARY -> rescore(GATE, seen);
        };
    }

    /** No gate: a re-scoring the plan marks automatic runs as planned, with nothing asked about its evidence. */
    private static RepairDecision asPlanned(Room room) {
        RecoveryAction a = room.plan().stream().filter(x -> x.type() == RecoveryActionType.REQUEST_REEVALUATION && x.automatic())
                .findFirst().orElseThrow();
        return new RepairDecision(Outcome.ALLOW, a, Scope.ROOM, List.of(), List.of(a.eventId()), List.of(), List.of(), true, false, "no gate",
                CLOCK.instant(), List.of(), EvidenceGate.idempotencyKey(a));
    }

    /** The commit the numbers came from, so a report can be tied to one immutable version. */
    private static String commit() {
        String head = git("rev-parse", "HEAD");
        if (head == null) {
            return "unknown (not a git checkout)";
        }
        String changes = git("status", "--porcelain", "--untracked-files=no");
        return "`" + head + "`" + (changes == null || changes.isEmpty() ? "" : " with uncommitted changes");
    }

    private static String git(String... args) {
        try {
            List<String> command = new ArrayList<>();
            command.add("git");
            command.addAll(List.of(args));
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            return p.waitFor() == 0 ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** One record check's time, replica caught up, on this machine (no network between EventLens and the database). */
    private static String checkLatency(String room) throws Exception {
        waitForReplica(Duration.ofSeconds(5));
        StringBuilder b = new StringBuilder("One record check (a turn not scored, replica caught up; same machine, so no network), 2,000 checks after 500 warm-up:\n\n")
                .append("| read from | p50 | p99 |\n|---|---|---|\n");
        for (PostgresRecord.ReadFrom from : PostgresRecord.ReadFrom.values()) {
            PostgresRecord r = record(room, from, Duration.ofMillis(250));
            for (int i = 0; i < 500; i++) {
                r.scored("warm-" + i);
            }
            long[] ns = new long[2_000];
            for (int i = 0; i < ns.length; i++) {
                long t0 = System.nanoTime();
                RecordAnswer a = r.scored("timed-" + i);
                ns[i] = System.nanoTime() - t0;
                assertThat(a.status()).isNotEqualTo(ApplyStatus.UNKNOWN);
            }
            java.util.Arrays.sort(ns);
            b.append("| ").append(from).append(" | ").append(String.format(java.util.Locale.ROOT, "%.2f ms", ns[ns.length / 2] / 1e6))
                    .append(" | ").append(String.format(java.util.Locale.ROOT, "%.2f ms", ns[ns.length * 99 / 100] / 1e6)).append(" |\n");
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ helpers

    private static String newRoom() {
        return "room-" + UUID.randomUUID();
    }

    private static PostgresRecord record(String room, PostgresRecord.ReadFrom from, Duration wait) {
        return new PostgresRecord(room, primary, replica, from, wait, CLOCK);
    }

    /** A guard that takes the replica's "no" at face value, as a plain yes/no store would give it. */
    private static SystemOfRecord yesNo(SystemOfRecord record) {
        return new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                return strip(record.scored(turnId));
            }

            @Override
            public RecordAnswer applied(long sequence) {
                return strip(record.applied(sequence));
            }

            private RecordAnswer strip(RecordAnswer a) {
                return a.status() == ApplyStatus.NOT_APPLIED ? RecordAnswer.notApplied(a.source() + " (yes/no)", a.checkedAt(), 0L, 0L) : a;
            }
        };
    }

    private static RepairDecision rescore(EvidenceGate gate, Room room) {
        return gate.decide(room.plan(), room.provenance()).stream()
                .filter(d -> d.action().type() == RecoveryActionType.REQUEST_REEVALUATION).findFirst().orElseThrow();
    }

    interface Attempt {
        Result run(int i) throws Exception;
    }

    private static Map<Result, Integer> race(int threads, Attempt attempt) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Result>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int n = i;
                futures.add(pool.submit(() -> {
                    go.await();
                    return attempt.run(n);
                }));
            }
            go.countDown();
            Map<Result, Integer> counts = new EnumMap<>(Result.class);
            for (Result r : Result.values()) {
                counts.put(r, 0);
            }
            for (Future<Result> f : futures) {
                counts.merge(f.get(), 1, Integer::sum);
            }
            return counts;
        } finally {
            pool.shutdownNow();
        }
    }

    private static Connection admin(String url) throws SQLException {
        return DriverManager.getConnection(url);
    }

    private static void pauseReplay() throws SQLException, InterruptedException {
        try (Connection c = admin(REPLICA); Statement s = c.createStatement()) {
            s.execute("SELECT pg_wal_replay_pause()");
            for (int i = 0; i < 500; i++) {
                try (ResultSet r = s.executeQuery("SELECT pg_get_wal_replay_pause_state()")) {
                    r.next();
                    if ("paused".equals(r.getString(1))) {
                        return;
                    }
                }
                Thread.sleep(2);
            }
        }
    }

    private static void resumeReplay() throws SQLException {
        try (Connection c = admin(REPLICA); Statement s = c.createStatement()) {
            s.execute("SELECT pg_wal_replay_resume()");
        }
    }

    private static void waitForReplica(Duration budget) throws SQLException, InterruptedException {
        long target;
        try (Connection c = admin(PRIMARY)) {
            target = PostgresRecord.lsn(c, "pg_current_wal_flush_lsn()");
        }
        long deadline = System.nanoTime() + budget.toNanos();
        try (Connection c = admin(REPLICA)) {
            while (System.nanoTime() < deadline) {
                Long replayed = PostgresRecord.lsn(c, "pg_last_wal_replay_lsn()");
                if (replayed != null && replayed >= target) {
                    return;
                }
                Thread.sleep(2);
            }
        }
        throw new IllegalStateException("the replica didn't catch up within " + budget.toMillis() + " ms");
    }

    /** Record queries for this room still running on the primary. */
    private static int waitingQueries(String room) throws SQLException {
        try (Connection c = admin(PRIMARY); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND pid <> pg_backend_pid() "
                     + "AND query LIKE 'SELECT 1 FROM turn_scores%'")) {
            r.next();
            return r.getInt(1);
        }
    }

    /** Turns in this room that have a score and no answer, in one snapshot. */
    private static int scoredWithoutAnAnswer(String room) throws SQLException {
        try (Connection c = admin(PRIMARY); PreparedStatement s = c.prepareStatement("SELECT count(*) FROM turn_scores s WHERE s.room_id = ? "
                + "AND NOT EXISTS (SELECT 1 FROM turn_answers a WHERE a.room_id = s.room_id AND a.turn_id = s.turn_id)")) {
            s.setString(1, room);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        }
    }

    /** Stricter writes waiting for a lock on a turn's answer. */
    private static int waitingForAnAnswer() throws SQLException {
        try (Connection c = admin(PRIMARY); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND pid <> pg_backend_pid() "
                     + "AND query LIKE 'SELECT 1 FROM turn_answers%'")) {
            r.next();
            return r.getInt(1);
        }
    }

    private static String serverVersion() throws SQLException {
        try (Connection c = admin(PRIMARY); Statement s = c.createStatement(); ResultSet r = s.executeQuery("SHOW server_version")) {
            r.next();
            return "PostgreSQL " + r.getString(1).split(" ")[0];
        }
    }

    /** One room's telemetry: the server starts a turn, an answer arrives, the next turn starts, no score report. */
    private static final class Room {
        private final String id;
        private final EventDropDetector detector;
        private long sequence;

        Room(String id, SystemOfRecord record) {
            this.id = id;
            detector = new EventDropDetector(new EventLensProperties(5_000, 50, 0), new SuggestionCatalog(), CLOCK, 0,
                    RetentionProperties.DEFAULT, stream -> record);
        }

        Room leftWaiting(String turn) {
            answerLeftWaiting(turn);
            return this;
        }

        void answerLeftWaiting(String turn) {
            detector.ingest(event("t-" + turn, GameEventType.TURN_STARTED, turn, ParticipantRole.MODERATOR));
            detector.ingest(event("a-" + turn, GameEventType.ANSWER_SUBMITTED, turn, ParticipantRole.PARTICIPANT));
            detector.ingest(event("t-next-" + turn, GameEventType.TURN_STARTED, turn + "-next", ParticipantRole.MODERATOR));
        }

        /**
         * One player's app claims an answer for a turn the server has none for. With {@code started}, the turn
         * was real and ran out; without, it never existed.
         */
        Room claimedByAnApp(String turn, boolean started) {
            if (started) {
                detector.ingest(event("t-" + turn, GameEventType.TURN_STARTED, turn, ParticipantRole.MODERATOR));
            }
            detector.ingest(event("t-after-" + turn, GameEventType.TURN_STARTED, turn + "-after", ParticipantRole.MODERATOR));
            detector.ingest(new GameEventRequest(id, id, "player-a", GameEventType.ANSWER_SUBMITTED, EventSource.ANDROID_CLIENT,
                    EventChannel.CUSTOM_WEBSOCKET, ParticipantRole.PARTICIPANT, EventStage.CLIENT_SENT, "a-" + turn, 1, "game-1", "player-a",
                    turn, 1, null, Instant.now(), Map.of()), Reporter.APP, "player-a");
            detector.ingest(event("t-next-" + turn, GameEventType.TURN_STARTED, turn + "-next", ParticipantRole.MODERATOR));
            return this;
        }

        List<RecoveryAction> plan() {
            return PLANNER.planFor(detector.analysisFor(id).recentFindings());
        }

        List<FindingProvenance> provenance() {
            return detector.provenanceFor(id);
        }

        private GameEventRequest event(String eventId, GameEventType type, String turn, ParticipantRole role) {
            return new GameEventRequest(id, id, "backend", type, EventSource.BACKEND_MODERATOR, EventChannel.GAME_BACKEND,
                    role, EventStage.SERVER_PROCESSED, eventId, ++sequence, "game-1", "player-a", turn, 1, null, Instant.now(), Map.of());
        }
    }
}
