package com.eventlens.detection;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically declares suspected sequence gaps whose reorder window has expired, and lifecycle
 * stages still missing at their checkpoint deadline. Without this, a gap or drop at the tail of a
 * stream — where no later event ever arrives to trigger the check — would never be reported.
 *
 * <p>It also forgets rooms that have been idle longer than eventlens.retention.idle-stream-ttl-ms,
 * after declaring what they still had pending, so memory stays bounded.
 */
@Component
public class PendingGapSweeper {
    private final EventDropDetector detector;

    public PendingGapSweeper(EventDropDetector detector) {
        this.detector = detector;
    }

    @Scheduled(fixedDelayString = "${eventlens.gap-sweep-interval-ms:100}")
    public void sweep() {
        detector.expirePendingGaps();
        detector.evictIdleStreams(java.time.Instant.now());
    }
}
