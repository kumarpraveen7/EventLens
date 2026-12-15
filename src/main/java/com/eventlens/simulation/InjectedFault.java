package com.eventlens.simulation;

import com.eventlens.model.DropClassification;

import java.time.Instant;

/**
 * Ground truth for one failure deliberately introduced into a simulated event stream.
 *
 * @param streamId                the stream the fault lives in
 * @param triggeringEventId       the eventId whose ingestion should cause EventDropDetector to
 *                                raise a finding (the event right after a drop, the inserted
 *                                orphan telemetry probe, the duplicate copy, etc.)
 * @param expectedClassification  the DropClassification the detector is expected to emit
 * @param referenceTime           the "true" time the fault effectively occurred — used to
 *                                measure detection latency as (finding.detectedAt - referenceTime)
 * @param description             human-readable note on what was injected, for report readability
 * @param arrivalOverride         when the fault is a delivery delay (LATE_EVENT, OUT_OF_ORDER_EVENT),
 *                                the time the triggering event reaches the detector; null otherwise
 */
public record InjectedFault(
        String streamId,
        String triggeringEventId,
        DropClassification expectedClassification,
        Instant referenceTime,
        String description,
        Instant arrivalOverride
) {
    public InjectedFault(String streamId, String triggeringEventId, DropClassification expectedClassification,
                         Instant referenceTime, String description) {
        this(streamId, triggeringEventId, expectedClassification, referenceTime, description, null);
    }
}
