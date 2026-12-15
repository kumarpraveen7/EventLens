package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Generates many simulated game sessions, injects exactly one failure mode into each, feeds the
 * result through a fresh EventDropDetector, and scores the detector's findings against the
 * ground-truth label. This turns "the detector classifies drops" into numbers an evaluation
 * section can cite: precision/recall per failure mode and detection latency.
 *
 * Every event reaches the detector at occurredAt + {@link FaultInjector#BASE_ARRIVAL_DELAY_MS}
 * unless a fault gives it a different arrival time (late or reordered delivery). The detector's
 * clock never runs backwards: an event cannot be processed before the one ahead of it.
 */
public final class EvaluationRunner {
    public static final long LATE_EVENT_THRESHOLD_MS = 5_000;

    private final FaultInjector injector;

    public EvaluationRunner() {
        this(new FaultInjector());
    }

    public EvaluationRunner(FaultInjector injector) {
        this.injector = injector;
    }

    /** Baseline: gaps are declared the moment a later sequence arrives (no reorder window). */
    public EvaluationReport run(int sessionCount, long seed) {
        return run(sessionCount, seed, 0);
    }

    public EvaluationReport run(int sessionCount, long seed, long reorderWindowMs) {
        EventLensProperties properties = new EventLensProperties(LATE_EVENT_THRESHOLD_MS, 1_000, reorderWindowMs);
        EvaluationReport.Builder report = EvaluationReport.builder();
        forEachSession(sessionCount, seed, (faultType, clean, faulted) -> {
            List<EventFinding> findings = runThroughDetector(faulted, properties, arrivalTimes(faulted));
            report.record(faultType, faulted.faults(), findings);
        });
        return report.build();
    }

    /**
     * Replays the same sessions as {@link #run} into a player's app under each recovery policy and
     * measures whether the app ends up showing the right state, and for how long it doesn't.
     */
    public RecoveryReport runRecovery(int sessionCount, long seed, long reorderWindowMs) {
        EventLensProperties properties = new EventLensProperties(LATE_EVENT_THRESHOLD_MS, 1_000, reorderWindowMs);
        RecoverySimulation simulation = new RecoverySimulation();
        RecoveryReport report = new RecoveryReport();
        forEachSession(sessionCount, seed, (faultType, clean, faulted) -> {
            List<Instant> arrivals = arrivalTimes(faulted);
            List<EventFinding> findings = runThroughDetector(faulted, properties, arrivals);
            for (RecoverySimulation.Policy policy : RecoverySimulation.Policy.values()) {
                report.add(faultType, policy, simulation.run(clean, faulted, faultType, arrivals, findings, policy));
            }
        });
        return report;
    }

    @FunctionalInterface
    private interface SessionConsumer {
        void accept(DropClassification faultType, CleanSession clean, SimulatedSession faulted);
    }

    /** Generates the sessions and injects one fault into each; identical for a given seed. */
    private void forEachSession(int sessionCount, long seed, SessionConsumer consumer) {
        Random rng = new Random(seed);
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        DropClassification[] targets = targetClassifications();
        for (int i = 0; i < sessionCount; i++) {
            DropClassification faultType = targets[rng.nextInt(targets.length)];
            int rounds = 3 + rng.nextInt(3);
            int participants = 3 + rng.nextInt(2);
            CleanSession clean = generator.generateClean(i, rounds, participants);
            injector.inject(clean, faultType, rng).ifPresent(faulted -> consumer.accept(faultType, clean, faulted));
        }
    }

    /** One evaluation per reorder-window size, all on the same seed so the sessions are identical. */
    public List<SweepPoint> sweepReorderWindow(int sessionCount, long seed, long... windowsMs) {
        List<SweepPoint> points = new ArrayList<>();
        for (long window : windowsMs) {
            points.add(new SweepPoint(window, run(sessionCount, seed, window)));
        }
        return points;
    }

    public record SweepPoint(long reorderWindowMs, EvaluationReport report) {
    }

    public static String sweepToCsv(List<SweepPoint> points) {
        StringBuilder sb = new StringBuilder(
                "reorder_window_ms,gap_precision,gap_recall,gap_f1,gap_median_latency_ms,gap_p95_latency_ms,"
                        + "reorders_raising_false_gap,reorder_trials,macro_precision,macro_recall,macro_f1\n");
        for (SweepPoint p : points) {
            EvaluationReport.ClassificationStats gap = p.report().stats().get(DropClassification.SEQUENCE_GAP);
            int falseGaps = p.report().crossTriggers().stream()
                    .filter(t -> t.injected() == DropClassification.OUT_OF_ORDER_EVENT
                            && t.alsoRaised() == DropClassification.SEQUENCE_GAP)
                    .mapToInt(EvaluationReport.CrossTrigger::sessions)
                    .sum();
            int reorderTrials = p.report().stats().get(DropClassification.OUT_OF_ORDER_EVENT).trials();
            sb.append(p.reorderWindowMs()).append(',')
                    .append(fmt(gap.precision())).append(',').append(fmt(gap.recall())).append(',').append(fmt(gap.f1())).append(',')
                    .append(Math.round(gap.medianLatencyMs())).append(',').append(Math.round(gap.percentileLatencyMs(95))).append(',')
                    .append(falseGaps).append(',').append(reorderTrials).append(',')
                    .append(fmt(p.report().macroPrecision())).append(',').append(fmt(p.report().macroRecall())).append(',')
                    .append(fmt(p.report().macroF1())).append('\n');
        }
        return sb.toString();
    }

    private static String fmt(double v) {
        return Double.isNaN(v) ? "" : "%.3f".formatted(v);
    }

    /**
     * When each event of the session reaches the receiver: its normal arrival unless a fault
     * changed it, and never before the event ahead of it (a receiver's clock doesn't run backwards).
     */
    static List<Instant> arrivalTimes(SimulatedSession session) {
        Map<String, Instant> arrivalOverrides = new HashMap<>();
        for (InjectedFault fault : session.faults()) {
            if (fault.arrivalOverride() != null) {
                arrivalOverrides.put(fault.triggeringEventId(), fault.arrivalOverride());
            }
        }
        List<Instant> arrivalTimes = new ArrayList<>(session.events().size());
        Instant previous = Instant.MIN;
        for (GameEventRequest event : session.events()) {
            Instant arrival = arrivalOverrides.getOrDefault(event.eventId(), FaultInjector.arrivalOf(event));
            if (arrival.isBefore(previous)) {
                arrival = previous;
            }
            arrivalTimes.add(arrival);
            previous = arrival;
        }
        return arrivalTimes;
    }

    private List<EventFinding> runThroughDetector(SimulatedSession session, EventLensProperties properties,
                                                  List<Instant> arrivalTimes) {
        Clock scripted = new ScriptedClock(arrivalTimes);
        EventDropDetector detector = new EventDropDetector(properties, new SuggestionCatalog(), scripted);

        List<EventFinding> all = new ArrayList<>();
        for (GameEventRequest event : session.events()) {
            all.addAll(detector.ingest(event));
        }
        // End of the stream: a gap still waiting out its reorder window is declared when the window
        // closes, exactly as the production PendingGapSweeper would declare it.
        all.addAll(detector.expirePendingGaps(Instant.MAX));
        return all;
    }

    private DropClassification[] targetClassifications() {
        return Arrays.stream(DropClassification.values())
                .filter(c -> c != DropClassification.HEALTHY)
                .toArray(DropClassification[]::new);
    }
}
