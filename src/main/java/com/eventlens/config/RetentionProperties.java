package com.eventlens.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How much the detector remembers, so memory stays bounded however long the app runs.
 *
 * @param maxEventIdsPerStream how many recent event ids, sequence numbers and lifecycle stages to
 *                             remember per game room, for duplicate and checkpoint detection. A
 *                             duplicate of an event older than this is no longer recognised. 0 or
 *                             unset means {@value #DEFAULT_MAX_EVENT_IDS}.
 * @param idleStreamTtlMs      a room with no events for this long is forgotten (its findings and
 *                             provenance with it). 0 or unset means {@value #DEFAULT_IDLE_TTL_MS}
 *                             (one hour).
 */
@ConfigurationProperties(prefix = "eventlens.retention")
public record RetentionProperties(int maxEventIdsPerStream, long idleStreamTtlMs) {
    public static final int DEFAULT_MAX_EVENT_IDS = 10_000;
    public static final long DEFAULT_IDLE_TTL_MS = 3_600_000;
    public static final RetentionProperties DEFAULT = new RetentionProperties(0, 0);

    public int effectiveMaxEventIds() {
        return maxEventIdsPerStream > 0 ? maxEventIdsPerStream : DEFAULT_MAX_EVENT_IDS;
    }

    public long effectiveIdleTtlMs() {
        return idleStreamTtlMs > 0 ? idleStreamTtlMs : DEFAULT_IDLE_TTL_MS;
    }
}
