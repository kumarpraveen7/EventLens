package com.eventlens.provenance;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The game server's own state, asked directly rather than read from its telemetry.
 *
 * <p>Telemetry can be lost on its way to EventLens, and a lost report looks exactly like a lost
 * message: a missing score report looks like a missing score, a missing event report like a missing
 * event. A repair built on that (re-scoring, replaying) repeats an effect that already happened. The
 * server's database doesn't lose its own writes, so before a repair that would repeat an effect,
 * EventLens can ask it whether the effect is already there.
 *
 * <p>Each answer is one of three: {@link ApplyStatus#APPLIED}, {@link ApplyStatus#NOT_APPLIED} or
 * {@link ApplyStatus#UNKNOWN}. Not committed and can't tell (no record, down, slow, behind) must
 * never look alike; see {@link RecordAnswer}. An implementation that can't show how much committed
 * history an absence covers should answer UNKNOWN, or leave the watermark empty, which the policy
 * treats as UNKNOWN anyway.
 *
 * <p>This assumes the server keeps what it would need anyway to make repairs safe: which turns it
 * scored, and which events (by sequence number) it applied.
 */
public interface SystemOfRecord {
    /** Whether the server has committed a score for this turn. */
    RecordAnswer scored(String turnId);

    /** Whether the server has applied the event with this sequence number. */
    RecordAnswer applied(long sequence);

    /** No record to ask: only telemetry is available. Every answer is UNKNOWN. */
    SystemOfRecord NONE = new SystemOfRecord() {
        @Override
        public RecordAnswer scored(String turnId) {
            return RecordAnswer.unknown(RecordAnswer.Unknown.NO_RECORD, null, null, "no system of record is connected");
        }

        @Override
        public RecordAnswer applied(long sequence) {
            return RecordAnswer.unknown(RecordAnswer.Unknown.NO_RECORD, null, null, "no system of record is connected");
        }
    };

    /** A complete, current record (the simulation's): it holds exactly these effects and covers its whole history. */
    static SystemOfRecord of(Set<String> scoredTurns, Set<Long> appliedSequences) {
        return of(scoredTurns, appliedSequences, Clock.systemUTC());
    }

    static SystemOfRecord of(Set<String> scoredTurns, Set<Long> appliedSequences, Clock clock) {
        Set<String> turns = Set.copyOf(scoredTurns);
        Set<Long> sequences = Set.copyOf(appliedSequences);
        return new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                return turns.contains(turnId) ? RecordAnswer.applied("simulated record", clock.instant(), 0L)
                        : RecordAnswer.notApplied("simulated record", clock.instant(), 0L, 0L);
            }

            @Override
            public RecordAnswer applied(long sequence) {
                return sequences.contains(sequence) ? RecordAnswer.applied("simulated record", clock.instant(), 0L)
                        : RecordAnswer.notApplied("simulated record", clock.instant(), 0L, 0L);
            }
        };
    }

    /** As {@link #bounded}, with at most {@value #DEFAULT_MAX_OUTSTANDING} checks outstanding. */
    int DEFAULT_MAX_OUTSTANDING = 32;

    static SystemOfRecord withTimeout(SystemOfRecord record, Duration timeout, Clock clock) {
        return bounded(record, timeout, DEFAULT_MAX_OUTSTANDING, clock);
    }

    /**
     * {@code record}, protected against being slow or down. Each question runs on its own virtual
     * thread, and:
     * <ul>
     *   <li>if no answer arrives within {@code timeout}, the caller gets UNKNOWN (TIMED_OUT) and the
     *       question's thread is interrupted, which cancels an interruptible call;</li>
     *   <li>at most {@code maxOutstanding} questions are in flight. A question's slot is freed only
     *       when its call actually returns, not when the caller gave up on it, so a call that ignores
     *       interruption still counts. Past the limit, the caller gets UNKNOWN (OVERLOADED) at once
     *       and nothing is started;</li>
     *   <li>a record that throws gives UNKNOWN (UNAVAILABLE).</li>
     * </ul>
     * This bounds what EventLens spends on a failing record. It does not replace the record's own
     * limits: a JDBC implementation still needs statement timeouts and a bounded connection pool, so
     * the database call itself ends (see docs/evidence-gate.md).
     */
    static SystemOfRecord bounded(SystemOfRecord record, Duration timeout, int maxOutstanding, Clock clock) {
        java.util.concurrent.Semaphore slots = new java.util.concurrent.Semaphore(Math.max(1, maxOutstanding));
        return new SystemOfRecord() {
            @Override
            public RecordAnswer scored(String turnId) {
                return within(() -> record.scored(turnId));
            }

            @Override
            public RecordAnswer applied(long sequence) {
                return within(() -> record.applied(sequence));
            }

            private RecordAnswer within(Supplier<RecordAnswer> question) {
                if (!slots.tryAcquire()) {
                    return RecordAnswer.unknown(RecordAnswer.Unknown.OVERLOADED, null, clock.instant(),
                            maxOutstanding + " record checks are already outstanding; not starting another");
                }
                CompletableFuture<RecordAnswer> answer = new CompletableFuture<>();
                Thread worker;
                try {
                    worker = Thread.ofVirtual().start(() -> {
                        try {
                            answer.complete(question.get());
                        } catch (RuntimeException e) {
                            answer.completeExceptionally(e);
                        } finally {
                            slots.release(); // only once the call has really ended
                        }
                    });
                } catch (RuntimeException couldNotStart) {
                    slots.release();
                    return RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, null, clock.instant(),
                            "couldn't start the record check: " + couldNotStart.getMessage());
                }
                try {
                    RecordAnswer a = answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                    return a != null ? a : RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, null, clock.instant(), "the record gave no answer");
                } catch (TimeoutException e) {
                    worker.interrupt(); // cancel the call if it can be cancelled
                    return RecordAnswer.unknown(RecordAnswer.Unknown.TIMED_OUT, null, clock.instant(),
                            "the record didn't answer within " + timeout.toMillis() + " ms; the check was cancelled");
                } catch (ExecutionException e) {
                    return RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, null, clock.instant(),
                            "the record failed: " + e.getCause().getMessage());
                } catch (InterruptedException e) {
                    worker.interrupt();
                    Thread.currentThread().interrupt();
                    return RecordAnswer.unknown(RecordAnswer.Unknown.UNAVAILABLE, null, clock.instant(), "interrupted while asking the record");
                }
            }
        };
    }
}
