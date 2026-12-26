package com.eventlens.simulation;

import com.eventlens.provenance.RecordAnswer;
import com.eventlens.provenance.SystemOfRecord;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

/**
 * A game server's database with a primary and one read replica, for testing what EventLens does
 * when the record it asks is behind, down or slow.
 *
 * <p>Every effect (a turn scored, an event applied) is committed on the primary at the next commit
 * position, as PostgreSQL assigns WAL positions. The replica has replayed commits up to its own
 * position, which may lag. EventLens asks the replica, as a deployment would to keep load off the
 * primary, and the answer carries both positions: the replica's replay position
 * ({@code coveredThrough}) and the primary's position when asked ({@code requiredThrough}). With
 * PostgreSQL these are {@code pg_last_wal_replay_lsn()} on the replica and
 * {@code pg_current_wal_lsn()} on the primary.
 *
 * <p>{@link #naive()} is the same replica answering as a plain yes/no store would: "not committed"
 * with no watermark. The evidence gate must not trust that absence either.
 */
public final class ReplicatedRecord implements SystemOfRecord {
    private final Clock clock;
    private final Map<String, Long> scoredAt = new HashMap<>();
    private final Map<Long, Long> appliedAt = new HashMap<>();
    private long primaryPosition;
    private long replicaPosition;
    private boolean primaryReachable = true;
    private boolean replicaReachable = true;

    public ReplicatedRecord(Clock clock) {
        this.clock = clock;
    }

    /** The primary commits a score for {@code turn}; returns its commit position. */
    public synchronized long commitScore(String turn) {
        scoredAt.putIfAbsent(turn, ++primaryPosition);
        return scoredAt.get(turn);
    }

    /** The primary commits event {@code sequence} as applied; returns its commit position. */
    public synchronized long commitApplied(long sequence) {
        appliedAt.putIfAbsent(sequence, ++primaryPosition);
        return appliedAt.get(sequence);
    }

    /** The replica replays everything committed so far. */
    public synchronized ReplicatedRecord catchUp() {
        replicaPosition = primaryPosition;
        return this;
    }

    /** The replica stops replaying {@code commits} short of the primary (replication lag). */
    public synchronized ReplicatedRecord lagBy(long commits) {
        replicaPosition = Math.max(0, primaryPosition - commits);
        return this;
    }

    public synchronized ReplicatedRecord primaryReachable(boolean reachable) {
        primaryReachable = reachable;
        return this;
    }

    public synchronized ReplicatedRecord replicaReachable(boolean reachable) {
        replicaReachable = reachable;
        return this;
    }

    @Override
    public synchronized RecordAnswer scored(String turnId) {
        return answer(scoredAt.get(turnId), true);
    }

    @Override
    public synchronized RecordAnswer applied(long sequence) {
        return answer(appliedAt.get(sequence), true);
    }

    private RecordAnswer answer(Long committedAt, boolean watermarked) {
        if (!replicaReachable) {
            throw new IllegalStateException("replica unreachable");
        }
        if (committedAt != null && committedAt <= replicaPosition) {
            return RecordAnswer.applied("replica", clock.instant(), replicaPosition);
        }
        if (!watermarked) {
            return RecordAnswer.notApplied("replica (no watermark)", clock.instant(), null, null);
        }
        // Absence needs the primary's position to mean anything; without it, say so.
        Long required = primaryReachable ? primaryPosition : null;
        return RecordAnswer.notApplied("replica", clock.instant(), replicaPosition, required);
    }

    /** This replica, answering absence with no watermark, like a plain yes/no store. */
    public SystemOfRecord naive() {
        ReplicatedRecord self = this;
        return new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                synchronized (self) {
                    return self.answer(self.scoredAt.get(turnId), false);
                }
            }

            @Override
            public RecordAnswer applied(long sequence) {
                synchronized (self) {
                    return self.answer(self.appliedAt.get(sequence), false);
                }
            }
        };
    }
}
