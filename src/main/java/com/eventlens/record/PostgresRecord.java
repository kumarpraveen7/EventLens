package com.eventlens.record;

import com.eventlens.provenance.RecordAnswer;
import com.eventlens.provenance.SystemOfRecord;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * The game server's PostgreSQL database as EventLens's system of record, for one room.
 *
 * <p>The tables are the game server's ({@link PostgresGameServer#createSchema}): {@code turn_scores}
 * (one row per scored turn) and {@code applied_events} (one row per applied event sequence).
 *
 * <p>An answer of "not committed" is only as good as the history it covers, so every answer carries
 * WAL positions (as bytes since 0/0):
 * <ul>
 *   <li>{@code requiredThrough}: {@code pg_current_wal_flush_lsn()} on the primary, read first. Every
 *       transaction committed before the question is in the WAL up to here.</li>
 *   <li>{@code coveredThrough}: {@code pg_last_wal_replay_lsn()} on the replica, read next. The query
 *       that follows takes its snapshot after this, so it sees everything replayed up to here.</li>
 * </ul>
 * Then the query runs. Presence is proof whatever the positions. Absence is proof only when
 * {@code coveredThrough >= requiredThrough}; the gate checks that ({@link RecordAnswer#trusted}).
 *
 * <p>Three ways to read:
 * <ul>
 *   <li>{@link ReadFrom#PRIMARY}: ask the primary. Never behind; it adds load to the primary.</li>
 *   <li>{@link ReadFrom#REPLICA}: ask the replica once. Behind at all, and absence can't be shown.</li>
 *   <li>{@link ReadFrom#REPLICA_WAIT}: poll the replica's replay position until it reaches the
 *       primary's, for at most {@code waitBudget}, then ask.</li>
 * </ul>
 * If the primary can't be reached, a replica answer still proves presence; absence comes back
 * without {@code requiredThrough}, which the gate treats as UNKNOWN. A failure is UNKNOWN
 * (UNAVAILABLE), never "not committed".
 */
public final class PostgresRecord implements SystemOfRecord {
    public enum ReadFrom { PRIMARY, REPLICA, REPLICA_WAIT }

    private static final String SCORED = "SELECT 1 FROM turn_scores WHERE room_id = ? AND turn_id = ?";
    private static final String APPLIED = "SELECT 1 FROM applied_events WHERE room_id = ? AND sequence = ?";

    private final String roomId;
    private final ConnectionPool primary;
    private final ConnectionPool replica;
    private final ReadFrom readFrom;
    private final Duration waitBudget;
    private final Clock clock;

    public PostgresRecord(String roomId, ConnectionPool primary, ConnectionPool replica, ReadFrom readFrom, Duration waitBudget,
                          Clock clock) {
        this.roomId = roomId;
        this.primary = primary;
        this.replica = replica;
        this.readFrom = readFrom;
        this.waitBudget = waitBudget == null ? Duration.ZERO : waitBudget;
        this.clock = clock;
    }

    @Override
    public RecordAnswer scored(String turnId) {
        return check(SCORED, turnId);
    }

    @Override
    public RecordAnswer applied(long sequence) {
        return check(APPLIED, sequence);
    }

    private RecordAnswer check(String sql, Object key) {
        if (readFrom == ReadFrom.PRIMARY) {
            try (ConnectionPool.Lease lease = primary.borrow()) {
                try {
                    // Position first: everything committed before the question is at or below it, and the
                    // query's snapshot, taken after, sees all of it.
                    Long position = lsn(lease.connection(), "pg_current_wal_flush_lsn()");
                    boolean found = exists(lease.connection(), sql, key);
                    return found ? RecordAnswer.applied("postgres primary", clock.instant(), position)
                            : RecordAnswer.notApplied("postgres primary", clock.instant(), position, position);
                } catch (SQLException e) {
                    lease.broken();
                    throw e;
                }
            } catch (SQLException e) {
                return failed("postgres primary", e);
            }
        }
        Long required = null;
        try (ConnectionPool.Lease lease = primary.borrow()) {
            try {
                required = lsn(lease.connection(), "pg_current_wal_flush_lsn()");
            } catch (SQLException e) {
                lease.broken();
            }
        } catch (SQLException unreachable) {
            // Presence on the replica is still proof; absence will lack its watermark.
        }
        try (ConnectionPool.Lease lease = replica.borrow()) {
            try {
                Connection c = lease.connection();
                // NULL if this server isn't a replica: then absence has no watermark and isn't trusted.
                Long covered = lsn(c, "pg_last_wal_replay_lsn()");
                if (readFrom == ReadFrom.REPLICA_WAIT && required != null && covered != null && covered < required) {
                    long deadline = System.nanoTime() + waitBudget.toNanos();
                    while (covered != null && covered < required && System.nanoTime() < deadline) {
                        Thread.sleep(5);
                        covered = lsn(c, "pg_last_wal_replay_lsn()");
                    }
                }
                boolean found = exists(c, sql, key);
                Instant at = clock.instant();
                return found ? RecordAnswer.applied("postgres replica", at, covered)
                        : RecordAnswer.notApplied("postgres replica", at, covered, required);
            } catch (SQLException e) {
                lease.broken();
                throw e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, "postgres replica", clock.instant(), "interrupted");
            }
        } catch (SQLException e) {
            return failed("postgres replica", e);
        }
    }

    /**
     * A failed check is UNKNOWN, never "not committed". {@link SystemOfRecord#bounded} interrupts a
     * check it stopped waiting for; on a virtual thread that closes the connection's socket, so the
     * call ends here with a connection error and the connection is discarded.
     */
    private RecordAnswer failed(String source, SQLException e) {
        String why = Thread.currentThread().isInterrupted() ? "cancelled: " + e.getMessage() : e.getMessage();
        return RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, source, clock.instant(), why);
    }

    private boolean exists(Connection c, String sql, Object key) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, roomId);
            s.setObject(2, key);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    /** A WAL position as bytes since 0/0, or null if the server has none (e.g. a replay position on a primary). */
    static Long lsn(Connection c, String function) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT (" + function + " - '0/0'::pg_lsn)::bigint")) {
            r.next();
            long v = r.getLong(1);
            return r.wasNull() ? null : v;
        }
    }
}
