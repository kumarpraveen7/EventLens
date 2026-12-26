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
import com.eventlens.provenance.SystemOfRecord;
import com.eventlens.recovery.GameServerRepairs;
import com.eventlens.recovery.GameServerRepairs.Result;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.Stats;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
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
        TELEMETRY_ONLY("telemetry-only guard"),
        YES_NO_REPLICA("gate, replica's plain yes/no"),
        GATE_REPLICA("gate, replica, no wait"),
        GATE_REPLICA_WAIT("gate, replica, wait <= 250 ms"),
        GATE_PRIMARY("gate, primary");

        final String label;

        Policy(String label) {
            this.label = label;
        }
    }

    /**
     * Turns whose score report was lost, on the real database. Each turn: other rooms write (so the
     * WAL moves); with probability 0.5 the turn really was scored; with probability 0.4 the replica is
     * behind (replay paused); for half of those, replay resumes 100 ms into the waiting check, for the
     * rest it stays paused past the 250 ms budget. Every policy decides the same turn; then every
     * approved re-scoring runs through {@code rescoreIfUnscored}.
     */
    @Test
    void testbedRun() throws Exception {
        int turns = Integer.parseInt(System.getenv().getOrDefault("EVENTLENS_PG_TURNS", "200"));
        Random random = new Random(Long.parseLong(System.getenv().getOrDefault("EVENTLENS_PG_SEED", "1")));
        String room = newRoom();
        PostgresGameServer server = new PostgresGameServer(room, primary);
        PostgresGameServer otherRooms = new PostgresGameServer(room + "-others", primary);
        String latency = checkLatency(room);
        Map<Policy, int[]> counts = new EnumMap<>(Policy.class); // unsafe approvals, needed approved, needed held, unsafe held
        for (Policy p : Policy.values()) {
            counts.put(p, new int[4]);
        }
        int scored = 0;
        int lagging = 0;
        int behindRightAfterCommit = 0;
        int checkedRightAfterCommit = 0;
        List<RepairDecision> approved = new ArrayList<>();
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
                    scored++;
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
                Map<Policy, RepairDecision> decisions = new EnumMap<>(Policy.class);
                decisions.put(Policy.TELEMETRY_ONLY, rescore(TELEMETRY_ONLY, new Room(room, SystemOfRecord.NONE).leftWaiting(turn)));
                decisions.put(Policy.YES_NO_REPLICA, rescore(GATE, new Room(room, yesNo(record(room, PostgresRecord.ReadFrom.REPLICA, Duration.ZERO))).leftWaiting(turn)));
                decisions.put(Policy.GATE_REPLICA, rescore(GATE, new Room(room, record(room, PostgresRecord.ReadFrom.REPLICA, Duration.ZERO)).leftWaiting(turn)));
                Future<?> resume = null;
                if (isLagging && shortLag) {
                    resume = resumer.submit((Callable<Void>) () -> {
                        Thread.sleep(100);
                        resumeReplay();
                        return null;
                    });
                }
                decisions.put(Policy.GATE_REPLICA_WAIT, rescore(GATE, new Room(room, record(room, PostgresRecord.ReadFrom.REPLICA_WAIT, Duration.ofMillis(250))).leftWaiting(turn)));
                decisions.put(Policy.GATE_PRIMARY, rescore(GATE, new Room(room, record(room, PostgresRecord.ReadFrom.PRIMARY, Duration.ZERO)).leftWaiting(turn)));
                if (resume != null) {
                    resume.get();
                }
                resumeReplay();
                waitForReplica(Duration.ofSeconds(5));

                for (Map.Entry<Policy, RepairDecision> e : decisions.entrySet()) {
                    int[] c = counts.get(e.getKey());
                    boolean allowed = e.getValue().outcome() == Outcome.ALLOW;
                    c[isScored ? (allowed ? 0 : 3) : (allowed ? 1 : 2)]++;
                    if (allowed) {
                        approved.add(e.getValue());
                    }
                }
            }
        } finally {
            resumer.shutdownNow();
            resumeReplay();
        }

        // Run every approved re-scoring, from every policy, through the conditional operation.
        for (RepairDecision d : approved) {
            GameServerRepairs.run(d, server, false);
        }
        int doubleScored = 0;
        int unscoredLeft = 0;
        for (int t = 0; t < turns; t++) {
            int effects = server.scoringEffects("turn-" + t);
            if (effects > 1) {
                doubleScored++;
            }
            if (effects == 0) {
                unscoredLeft++;
            }
        }

        StringBuilder report = new StringBuilder("# The record contract on a real PostgreSQL primary and replica\n\n")
                .append(serverVersion()).append(", one streaming replica on the same machine. ").append(turns)
                .append(" turns whose score report was lost: ").append(scored).append(" really scored, ").append(turns - scored)
                .append(" not; the replica was behind (replay paused) for ").append(lagging)
                .append(", and for about half of those replay resumed 100 ms into the waiting check.\n\n")
                .append("| policy | unsafe re-scorings approved | needed re-scorings approved | needed, held for a person |\n")
                .append("|---|---|---|---|\n");
        for (Policy p : Policy.values()) {
            int[] c = counts.get(p);
            report.append("| ").append(p.label).append(" | ").append(Stats.withInterval(c[0], scored)).append(" | ").append(c[1]).append(" of ").append(turns - scored)
                    .append(" | ").append(c[2]).append(" |\n");
        }
        report.append("\nEvery approved re-scoring, from every policy (").append(approved.size())
                .append(" decisions), then ran through `rescoreIfUnscored`: ").append(doubleScored)
                .append(" turns scored twice, ").append(unscoredLeft).append(" turns left unscored.\n\n")
                .append("Natural replication delay: read right after the commit, without waiting, the replica was behind in ")
                .append(behindRightAfterCommit).append(" of ").append(checkedRightAfterCommit).append(" checks.\n\n")
                .append(latency);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "postgres-testbed.md"), report);
        System.out.println(report);

        assertThat(counts.get(Policy.GATE_REPLICA)[0]).isEqualTo(0);
        assertThat(counts.get(Policy.GATE_REPLICA_WAIT)[0]).isEqualTo(0);
        assertThat(counts.get(Policy.GATE_PRIMARY)[0]).isEqualTo(0);
        assertThat(counts.get(Policy.GATE_PRIMARY)[1]).isEqualTo(turns - scored);
        assertThat(counts.get(Policy.GATE_REPLICA_WAIT)[1] > counts.get(Policy.GATE_REPLICA)[1])
                .as("waiting for the replica recovers some of the re-scorings a no-wait read holds back").isEqualTo(true);
        assertThat(doubleScored).isEqualTo(0);
        assertThat(unscoredLeft).isEqualTo(0);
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
