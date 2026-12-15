package com.eventlens.simulation;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Iterator;
import java.util.List;

/**
 * A {@link Clock} that plays back a fixed, pre-determined sequence of arrival times, one per
 * call to {@link #instant()}. This lets the evaluation harness decide exactly what "now"
 * EventDropDetector sees on each {@code ingest()} call, independent of wall-clock time — which
 * is what makes LATE_EVENT reproducible and detection-latency measurable.
 */
final class ScriptedClock extends Clock {
    private final Iterator<Instant> script;
    private Instant last;

    ScriptedClock(List<Instant> arrivalTimes) {
        this.script = arrivalTimes.iterator();
        this.last = arrivalTimes.isEmpty() ? Instant.EPOCH : arrivalTimes.get(0);
    }

    @Override
    public ZoneId getZone() {
        return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException("ScriptedClock plays back a fixed script; zone changes aren't supported");
    }

    @Override
    public Instant instant() {
        if (script.hasNext()) {
            last = script.next();
        }
        return last;
    }
}
