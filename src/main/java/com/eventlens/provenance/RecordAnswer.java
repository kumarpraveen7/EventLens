package com.eventlens.provenance;

import java.time.Duration;
import java.time.Instant;

/**
 * One answer from the game server's system of record: is this effect committed?
 *
 * <p>Presence and absence are not equally strong. If the copy that was asked holds a score, the
 * score was committed, however far behind that copy is. Absence proves nothing by itself: a read
 * replica that is behind says "not scored" about a turn the primary scored a moment ago. So an
 * answer of {@link ApplyStatus#NOT_APPLIED} is trusted only when it shows how much of the committed
 * history it covers, and that this reaches the point it has to:
 *
 * <ul>
 *   <li>{@code coveredThrough}: the last commit position the answering copy had applied when it
 *       answered (for a PostgreSQL replica, its replay LSN);</li>
 *   <li>{@code requiredThrough}: the position it must cover, i.e. the primary's position when the
 *       question was asked (for PostgreSQL, the primary's current WAL LSN).</li>
 * </ul>
 *
 * Absence is trusted only if {@code coveredThrough >= requiredThrough}, both are known, and the
 * answer is recent but not dated in the future beyond the allowed clock skew. Anything else is
 * {@link ApplyStatus#UNKNOWN}. See {@link #trusted}.
 *
 * @param status          what the record said
 * @param source          which record answered, e.g. "postgres replica"
 * @param checkedAt       when it answered; null if unknown
 * @param coveredThrough  see above; null if the record can't say
 * @param requiredThrough see above; null if the record can't say
 * @param unknown         for {@link ApplyStatus#UNKNOWN}, why; null otherwise
 * @param detail          one line for an operator
 */
public record RecordAnswer(ApplyStatus status, String source, Instant checkedAt, Long coveredThrough, Long requiredThrough,
                           Unknown unknown, String detail) {

    /** Why an answer can't establish whether the effect happened. */
    public enum Unknown {
        /** No system of record is connected: only telemetry is available. */
        NO_RECORD,
        /** The record failed to answer (unreachable, error). */
        UNAVAILABLE,
        /** The record didn't answer in time. */
        TIMED_OUT,
        /** The copy that answered had not caught up with the primary: its absence proves nothing. */
        NOT_CAUGHT_UP,
        /** The answer doesn't say how much committed history it covers. */
        NO_WATERMARK,
        /** The answer is older than the policy accepts. */
        TOO_OLD,
        /** The answer is dated later than now plus the allowed clock skew, so its age can't be trusted. */
        FUTURE_DATED,
        /** Too many record checks are already outstanding; this one wasn't started. */
        OVERLOADED,
        /** The record wasn't asked (e.g. provenance as it stood when the finding was raised). */
        NOT_ASKED
    }

    public RecordAnswer {
        if (status == null) {
            throw new IllegalArgumentException("status is required");
        }
        if (status == ApplyStatus.UNKNOWN && unknown == null) {
            unknown = Unknown.NOT_ASKED;
        }
        if (status != ApplyStatus.UNKNOWN) {
            unknown = null;
        }
    }

    public static RecordAnswer applied(String source, Instant checkedAt, Long coveredThrough) {
        return new RecordAnswer(ApplyStatus.APPLIED, source, checkedAt, coveredThrough, null, null, "committed");
    }

    public static RecordAnswer notApplied(String source, Instant checkedAt, Long coveredThrough, Long requiredThrough) {
        return new RecordAnswer(ApplyStatus.NOT_APPLIED, source, checkedAt, coveredThrough, requiredThrough, null, "not committed");
    }

    public static RecordAnswer unknown(Unknown why, String source, Instant checkedAt, String detail) {
        return new RecordAnswer(ApplyStatus.UNKNOWN, source, checkedAt, null, null, why, detail);
    }

    /** As {@link #trusted(Instant, Duration, Duration)}, allowing no clock skew. */
    public RecordAnswer trusted(Instant now, Duration maxAge) {
        return trusted(now, maxAge, Duration.ZERO);
    }

    /**
     * What the answer establishes at {@code now}. Presence stands as given. Absence stands only if it
     * covers the required history, is no older than {@code maxAge}, and is dated no later than
     * {@code now + maxClockSkew}; otherwise it is UNKNOWN, with the reason. An UNKNOWN answer stays
     * UNKNOWN.
     */
    public RecordAnswer trusted(Instant now, Duration maxAge, Duration maxClockSkew) {
        if (status != ApplyStatus.NOT_APPLIED) {
            return this;
        }
        if (coveredThrough == null || requiredThrough == null) {
            return new RecordAnswer(ApplyStatus.UNKNOWN, source, checkedAt, coveredThrough, requiredThrough, Unknown.NO_WATERMARK,
                    "the record said not committed, but not how much of its history that covers");
        }
        if (coveredThrough < requiredThrough) {
            return new RecordAnswer(ApplyStatus.UNKNOWN, source, checkedAt, coveredThrough, requiredThrough, Unknown.NOT_CAUGHT_UP,
                    "the copy that answered had applied commits only through " + coveredThrough + " of " + requiredThrough
                            + ", so its absence proves nothing");
        }
        if (checkedAt == null || now != null && maxAge != null && Duration.between(checkedAt, now).compareTo(maxAge) > 0) {
            return new RecordAnswer(ApplyStatus.UNKNOWN, source, checkedAt, coveredThrough, requiredThrough, Unknown.TOO_OLD,
                    checkedAt == null ? "the answer has no time" : "the answer is older than " + maxAge.toMillis() + " ms");
        }
        Duration skew = maxClockSkew == null ? Duration.ZERO : maxClockSkew;
        if (now != null && checkedAt.isAfter(now.plus(skew))) {
            // A negative age would otherwise pass the age check.
            return new RecordAnswer(ApplyStatus.UNKNOWN, source, checkedAt, coveredThrough, requiredThrough, Unknown.FUTURE_DATED,
                    "the answer is dated " + Duration.between(now, checkedAt).toMillis() + " ms in the future, beyond the "
                            + skew.toMillis() + " ms clock skew allowed");
        }
        return this;
    }

    /** A short reference to this answer, for a decision's evidence list. */
    public String reference() {
        StringBuilder b = new StringBuilder("record ").append(source == null ? "(unnamed)" : source).append(": ").append(status);
        if (coveredThrough != null) {
            b.append(" through commit ").append(coveredThrough);
            if (requiredThrough != null) {
                b.append(" of ").append(requiredThrough);
            }
        }
        if (unknown != null) {
            b.append(" (").append(unknown).append(")");
        }
        if (checkedAt != null) {
            b.append(" at ").append(checkedAt);
        }
        return b.toString();
    }
}
