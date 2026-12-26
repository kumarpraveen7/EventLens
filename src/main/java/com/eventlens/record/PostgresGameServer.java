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
 *       for applying an event.</li>
 * </ul>
 *
 * <p>{@link #rescoreIfUnscored} records the request's key and the score in one transaction. Both
 * inserts use {@code ON CONFLICT DO NOTHING} on a unique key. A conflicting insert from another
 * transaction waits for that transaction to finish, so two concurrent requests can't both score the
 * turn, whatever their keys.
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
        }
    }

    /** The normal path: the evaluator scores a turn and the score is published. Returns false if it already had one. */
    public boolean score(String turnId, int score) throws SQLException {
        return insertScore(turnId, score, "evaluator", null) == Result.APPLIED;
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
        try {
            return insertScore(turnId, 0, "rescore", idempotencyKey);
        } catch (SQLException e) {
            throw new IllegalStateException("rescore of " + turnId + " failed: " + e.getMessage(), e);
        }
    }

    private Result insertScore(String turnId, int score, String source, String key) throws SQLException {
        try (ConnectionPool.Lease lease = primary.borrow()) {
            Connection c = lease.connection();
            try {
                c.setAutoCommit(false);
                if (key != null && update(c, "INSERT INTO repair_requests (room_id, idempotency_key, target) VALUES (?, ?, ?) "
                        + "ON CONFLICT (room_id, idempotency_key) DO NOTHING", roomId, key, "turn " + turnId) == 0) {
                    c.rollback();
                    return Result.DUPLICATE_REQUEST;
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
