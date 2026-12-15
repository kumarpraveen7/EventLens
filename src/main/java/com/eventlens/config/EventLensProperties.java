package com.eventlens.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param lateEventThresholdMs how old an event may be on arrival before it is reported as LATE_EVENT
 * @param maxEventsPerStream   how many recent findings to keep per stream for the analysis endpoint
 * @param reorderWindowMs      how long to wait for a missing sequence number before declaring a
 *                             SEQUENCE_GAP. 0 (the default) declares the gap the moment a later
 *                             sequence arrives — fastest detection, but every reordered event is
 *                             first reported as a gap. A positive window absorbs reorders that
 *                             resolve within it, at the cost of delaying real gap detection by the
 *                             same amount.
 */
@ConfigurationProperties(prefix = "eventlens")
public record EventLensProperties(
        long lateEventThresholdMs,
        int maxEventsPerStream,
        long reorderWindowMs
) {
}
