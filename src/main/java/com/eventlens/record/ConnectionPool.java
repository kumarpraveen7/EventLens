package com.eventlens.record;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * A small, bounded JDBC connection pool, so a slow or unreachable database can't take more than
 * {@code max} connections, and no call can hang on it for ever:
 * <ul>
 *   <li>at most {@code max} connections are in use; borrowing waits at most {@code acquireTimeout},
 *       then fails;</li>
 *   <li>connecting gives up after {@code connectTimeout}, and a read that gets no reply after
 *       {@code socketTimeout};</li>
 *   <li>each statement is cancelled by the server after {@code statementTimeout};</li>
 *   <li>on PostgreSQL 14 or later, the server checks every 250 ms that the caller is still connected
 *       ({@code client_connection_check_interval}), so a query whose caller gave up stops early.</li>
 * </ul>
 * A connection that failed is closed, not reused. Uses only {@code java.sql}: the driver is found
 * from the URL (e.g. {@code jdbc:postgresql://...}).
 */
public final class ConnectionPool implements AutoCloseable {
    private final String url;
    private final Properties properties = new Properties();
    private final Semaphore slots;
    private final Duration acquireTimeout;
    private final Duration statementTimeout;
    private final ConcurrentLinkedQueue<Connection> idle = new ConcurrentLinkedQueue<>();

    public ConnectionPool(String url, int max, Duration acquireTimeout, Duration connectTimeout, Duration socketTimeout,
                          Duration statementTimeout) {
        this.url = url;
        this.slots = new Semaphore(Math.max(1, max));
        this.acquireTimeout = acquireTimeout;
        this.statementTimeout = statementTimeout;
        // PostgreSQL's driver reads these (in seconds); others ignore what they don't know.
        properties.setProperty("connectTimeout", String.valueOf(Math.max(1, connectTimeout.toSeconds())));
        properties.setProperty("loginTimeout", String.valueOf(Math.max(1, connectTimeout.toSeconds())));
        properties.setProperty("socketTimeout", String.valueOf(Math.max(1, socketTimeout.toSeconds())));
    }

    /** Sensible defaults for a record check: 4 connections, everything bounded by a few seconds. */
    public static ConnectionPool forRecordChecks(String url) {
        return new ConnectionPool(url, 4, Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3), Duration.ofSeconds(2));
    }

    /** A borrowed connection. Close it to give it back; call {@link #broken()} first if it failed. */
    public final class Lease implements AutoCloseable {
        private final Connection connection;
        private boolean broken;

        private Lease(Connection connection) {
            this.connection = connection;
        }

        public Connection connection() {
            return connection;
        }

        public void broken() {
            broken = true;
        }

        @Override
        public void close() {
            try {
                if (broken || connection.isClosed()) {
                    connection.close();
                } else {
                    if (!connection.getAutoCommit()) {
                        connection.rollback();
                        connection.setAutoCommit(true);
                    }
                    idle.add(connection);
                }
            } catch (SQLException e) {
                try {
                    connection.close();
                } catch (SQLException ignored) {
                    // already gone
                }
            } finally {
                slots.release();
            }
        }
    }

    public Lease borrow() throws SQLException {
        try {
            if (!slots.tryAcquire(acquireTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new SQLTimeoutException("no connection free within " + acquireTimeout.toMillis() + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("interrupted while waiting for a connection", e);
        }
        try {
            Connection c = idle.poll();
            if (c == null || c.isClosed()) {
                c = DriverManager.getConnection(url, properties);
                try (Statement s = c.createStatement()) {
                    s.execute("SET statement_timeout = " + statementTimeout.toMillis());
                }
                try (Statement s = c.createStatement()) {
                    // PostgreSQL 14+: notice a caller that hung up (e.g. a cancelled check) and stop its query.
                    s.execute("SET client_connection_check_interval = 250");
                } catch (SQLException olderServer) {
                    // Not available: statement_timeout still ends the query.
                }
            }
            return new Lease(c);
        } catch (SQLException | RuntimeException e) {
            slots.release();
            throw e;
        }
    }

    @Override
    public void close() {
        Connection c;
        while ((c = idle.poll()) != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // closing anyway
            }
        }
    }
}
