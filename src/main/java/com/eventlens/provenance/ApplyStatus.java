package com.eventlens.provenance;

/** What the game server's system of record says about one effect (a turn's score, an event's application). */
public enum ApplyStatus {
    /** The effect is committed: the record holds it. */
    APPLIED,
    /** The effect is confirmed absent: the record covers enough of its committed history to show it isn't there. */
    NOT_APPLIED,
    /** It can't be established: no record, the record is down or slow, behind, or the answer is too old. */
    UNKNOWN
}
