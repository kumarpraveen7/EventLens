package com.eventlens.provenance;

import java.util.Set;

/**
 * The game server's own state, asked directly rather than read from its telemetry.
 *
 * <p>Telemetry can be lost on its way to EventLens, and a lost report looks exactly like a lost
 * message: a missing score report looks like a missing score, a missing event report like a missing
 * event. A repair built on that (re-scoring, replaying) repeats an effect that already happened. The
 * server's database doesn't lose its own writes, so before a repair that would repeat an effect,
 * EventLens can ask it whether the effect is already there.
 *
 * <p>This assumes the server keeps what it would need anyway to make repairs safe: which turns it
 * scored, and which events (by sequence number) it applied.
 */
public interface SystemOfRecord {
    /** Whether the server has stored a score for this turn. */
    boolean scored(String turnId);

    /** Whether the server has applied the event with this sequence number. */
    boolean applied(long sequence);

    /** No record to ask: only telemetry is available. */
    SystemOfRecord NONE = new SystemOfRecord() {
        @Override
        public boolean scored(String turnId) {
            return false;
        }

        @Override
        public boolean applied(long sequence) {
            return false;
        }
    };

    static SystemOfRecord of(Set<String> scoredTurns, Set<Long> appliedSequences) {
        Set<String> turns = Set.copyOf(scoredTurns);
        Set<Long> sequences = Set.copyOf(appliedSequences);
        return new SystemOfRecord() {
            @Override
            public boolean scored(String turnId) {
                return turns.contains(turnId);
            }

            @Override
            public boolean applied(long sequence) {
                return sequences.contains(sequence);
            }
        };
    }
}
