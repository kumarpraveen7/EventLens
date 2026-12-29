package com.eventlens.record;

import com.eventlens.recovery.GameServerRepairs;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * The game server's side of the testbed, on PostgreSQL: where scores and applied events are
 * committed, and the atomic operations EventLens's repair decisions must run through.
 *
 * <p>Schema ({@link #createSchema}):
 * <ul>
 *   <li>{@code turn_scores (room_id, turn_id)} primary key: a turn has one score;</li>
 *   <li>{@code score_effects}: every time a score is published to the room (what players see). One
 *       row per turn is correct; two means the turn was scored twice;</li>
 *   <li>{@code repair_requests (room_id, idempotency_key)} primary key: a repair request applied once
 *       per room's game server;</li>
 *   <li>{@code applied_events (room_id, sequence)} primary key, and {@code event_effects}: the same
 *       for applying an event;</li>
 *   <li>{@code turns (room_id, turn_id)} and {@code turn_answers (room_id, turn_id)}: the turns the
 *       server started, and the answers it received. A foreign key means an answer's turn exists.</li>
 * </ul>
 *
 * <p>{@link #rescoreIfUnscored} records the request's key and the score in one transaction. Both
 * inserts use {@code ON CONFLICT DO NOTHING} on a unique key. A conflicting insert from another
 * transaction waits for that transaction to finish, so two concurrent requests can't both score the
 * turn, whatever their keys.
 *
 * <p>{@link #rescoreIfAnsweredAndUnscored} is the same transaction with one more step: it reads the
 * turn's answer and locks that row until it commits. A claim about a turn with no answer changes
 * nothing, and an answer being withdrawn at the same moment is either gone or still there, never both.
 *
 * <p>This stands in for the real game backend. It shows that the contract can be met on PostgreSQL;
 * a real backend must pass the same tests (PostgresTestbedTest).
 */
public final class PostgresGameServer implements GameServerRepairs {
    private final String roomId;
    private final ConnectionPool primary;

    public PostgresGameServer(String roomId, ConnectionPool primary) {
        this.roomId = roomId;
        this.primary = primary;
    }

    public static void createSchema(ConnectionPool primary) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow(); Statement s = lease.connection().createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS turn_scores (room_id text NOT NULL, turn_id text NOT NULL, score int NOT NULL, "
                    + "source text NOT NULL, scored_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (room_id, turn_id))");
            s.execute("CREATE TABLE IF NOT EXISTS score_effects (id bigserial PRIMARY KEY, room_id text NOT NULL, turn_id text NOT NULL, "
                    + "source text NOT NULL, at timestamptz NOT NULL DEFAULT now())");
            s.execute("CREATE TABLE IF NOT EXISTS repair_requests (room_id text NOT NULL, idempotency_key text NOT NULL, "
                    + "target text NOT NULL, at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (room_id, idempotency_key))");
            s.execute("CREATE TABLE IF NOT EXISTS applied_events (room_id text NOT NULL, sequence bigint NOT NULL, "
                    + "applied_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (room_id, sequence))");
            s.execute("CREATE TABLE IF NOT EXISTS event_effects (id bigserial PRIMARY KEY, room_id text NOT NULL, sequence bigint NOT NULL, "
                    + "at timestamptz NOT NULL DEFAULT now())");
            s.execute("CREATE TABLE IF NOT EXISTS turns (room_id text NOT NULL, turn_id text NOT NULL, "
                    + "started_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (room_id, turn_id))");
            s.execute("CREATE TABLE IF NOT EXISTS turn_answers (room_id text NOT NULL, turn_id text NOT NULL, "
                    + "received_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (room_id, turn_id), "
                    + "FOREIGN KEY (room_id, turn_id) REFERENCES turns (room_id, turn_id))");
        }
    }

    /** The game server starts a turn. */
    public void startTurn(String turnId) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow()) {
            update(lease.connection(), "INSERT INTO turns (room_id, turn_id) VALUES (?, ?) ON CONFLICT (room_id, turn_id) DO NOTHING",
                    roomId, turnId);
        }
    }

    /** The game server receives a turn's answer. False if it kept nothing: it never started the turn, or already has its answer. */
    public boolean receiveAnswer(String turnId) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow()) {
            return update(lease.connection(), "INSERT INTO turn_answers (room_id, turn_id) SELECT room_id, turn_id FROM turns "
                    + "WHERE room_id = ? AND turn_id = ? ON CONFLICT (room_id, turn_id) DO NOTHING", roomId, turnId) == 1;
        }
    }

    /** The normal path: the evaluator scores a turn and the score is published. Returns false if it already had one. */
    public boolean score(String turnId, int score) throws SQLException {
        return insertScore(turnId, score, "evaluator", null, false) == Result.APPLIED;
    }

    /** What an executor without the conditional contract does: publish a score whether or not the turn has one. */
    public void scoreUnconditionally(String turnId, int score) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow()) {
            Connection c = lease.connection();
            update(c, "INSERT INTO turn_scores (room_id, turn_id, score, source) VALUES (?, ?, ?, 'blind rescore') "
                    + "ON CONFLICT (room_id, turn_id) DO UPDATE SET score = EXCLUDED.score", roomId, turnId, score);
            update(c, "INSERT INTO score_effects (room_id, turn_id, source) VALUES (?, ?, 'blind rescore')", roomId, turnId);
        }
    }

    @Override
    public Result rescoreIfUnscored(String turnId, String idempotencyKey) {
        return rescore(turnId, idempotencyKey, false);
    }

    @Override
    public Result rescoreIfAnsweredAndUnscored(String turnId, String idempotencyKey) {
        return rescore(turnId, idempotencyKey, true);
    }

    private Result rescore(String turnId, String idempotencyKey, boolean onlyIfAnswered) {
        try {
            return insertScore(turnId, 0, "rescore", idempotencyKey, onlyIfAnswered);
        } catch (SQLException e) {
            throw new IllegalStateException("rescore of " + turnId + " failed: " + e.getMessage(), e);
        }
    }

    private Result insertScore(String turnId, int score, String source, String key, boolean onlyIfAnswered) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow()) {
            Connection c = lease.connection();
            try {
                c.setAutoCommit(false);
                if (key != null && update(c, "INSERT INTO repair_requests (room_id, idempotency_key, target) VALUES (?, ?, ?) "
                        + "ON CONFLICT (room_id, idempotency_key) DO NOTHING", roomId, key, "turn " + turnId) == 0) {
                    c.rollback();
                    return Result.DUPLICATE_REQUEST;
                }
                if (onlyIfAnswered && !holdsAnswer(c, turnId)) {
                    c.rollback();
                    return Result.NO_ANSWER;
                }
                if (update(c, "INSERT INTO turn_scores (room_id, turn_id, score, source) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (room_id, turn_id) DO NOTHING", roomId, turnId, score, source) == 0) {
                    c.rollback();
                    return Result.ALREADY_APPLIED;
                }
                update(c, "INSERT INTO score_effects (room_id, turn_id, source) VALUES (?, ?, ?)", roomId, turnId, source);
                c.commit();
                return Result.APPLIED;
            } catch (SQLException e) {
                lease.broken();
                throw e;
            }
        }
    }

    /**
     * Whether the server holds the turn's answer. The answer's row stays locked until the transaction
     * ends, so nothing can withdraw the answer between this check and the score.
     */
    private boolean holdsAnswer(Connection c, String turnId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM turn_answers WHERE room_id = ? AND turn_id = ? FOR SHARE")) {
            s.setString(1, roomId);
            s.setString(2, turnId);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    /**
     * An idempotent consumer applying an event (a replay, a DLQ replay, a redrive): the event's effect
     * happens once, however often it is delivered.
     */
    public Result applyEventOnce(long sequence) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow()) {
            Connection c = lease.connection();
            try {
                c.setAutoCommit(false);
                if (update(c, "INSERT INTO applied_events (room_id, sequence) VALUES (?, ?) ON CONFLICT (room_id, sequence) DO NOTHING",
                        roomId, sequence) == 0) {
                    c.rollback();
                    return Result.ALREADY_APPLIED;
                }
                update(c, "INSERT INTO event_effects (room_id, sequence) VALUES (?, ?)", roomId, sequence);
                c.commit();
                return Result.APPLIED;
            } catch (SQLException e) {
                lease.broken();
                throw e;
            }
        }
    }

    /** How many times this turn's score was published. More than one is the harm the gate exists to prevent. */
    public int scoringEffects(String turnId) throws SQLException {
        return count("SELECT count(*) FROM score_effects WHERE room_id = ? AND turn_id = ?", turnId);
    }

    public int eventEffects(long sequence) throws SQLException {
        return count("SELECT count(*) FROM event_effects WHERE room_id = ? AND sequence = ?", sequence);
    }

    private int count(String sql, Object key) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow(); PreparedStatement s = lease.connection().prepareStatement(sql)) {
            s.setString(1, roomId);
            s.setObject(2, key);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        }
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                s.setObject(i + 1, args[i]);
            }
            return s.executeUpdate();
        }
    }
}
