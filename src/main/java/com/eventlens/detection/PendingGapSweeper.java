package com.eventlens.detection;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically declares suspected sequence gaps whose reorder window has expired. Without this, a
 * gap at the tail of a stream — where no later event ever arrives to trigger the check — would
 * never be reported. With eventlens.reorder-window-ms=0 there are never pending gaps and this is a
 * no-op.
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
    }
}
