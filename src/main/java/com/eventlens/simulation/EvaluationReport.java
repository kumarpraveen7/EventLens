package com.eventlens.simulation;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;

/**
 * Precision/recall/F1/latency per DropClassification, aggregated across many simulated
 * sessions, each carrying exactly one injected fault. All counts are per session, so true
 * positives and false positives are in the same unit and precision is well-defined.
 *
 * Scoring per classification C:
 *  - trials(C):         sessions where a fault of type C was successfully injected
 *  - truePositives(C):  of those, sessions where the detector raised at least one C finding
 *  - falseNegatives(C): trials(C) - truePositives(C)
 *  - falsePositives(C): sessions injected with some other fault type in which the detector
 *                       nonetheless raised at least one C finding
 *
 * The cross-trigger matrix records, for every injected fault type, which *other*
 * classifications also fired in the same session. Some of these are genuine detector false
 * alarms; others are legitimate cascades (e.g. reordering a score update behind the next turn
 * really does produce a stale-turn result on the client). The matrix exists so each one can be
 * examined and explained rather than hidden inside a single precision number.
 */
public final class EvaluationReport {

    public record ClassificationStats(
            DropClassification classification,
            int trials,
            int truePositives,
            int falseNegatives,
            int falsePositives,
            List<Long> detectionLatenciesMs
    ) {
        public double precision() {
            int denom = truePositives + falsePositives;
            return denom == 0 ? Double.NaN : (double) truePositives / denom;
        }

        public double recall() {
            return trials == 0 ? Double.NaN : (double) truePositives / trials;
        }

        public double f1() {
            double p = precision();
            double r = recall();
            if (Double.isNaN(p) || Double.isNaN(r) || (p + r) == 0) {
                return Double.NaN;
            }
            return 2 * p * r / (p + r);
        }

        public double medianLatencyMs() {
            if (detectionLatenciesMs.isEmpty()) {
                return Double.NaN;
            }
            List<Long> sorted = detectionLatenciesMs.stream().sorted().toList();
            int mid = sorted.size() / 2;
            return sorted.size() % 2 == 0
                    ? (sorted.get(mid - 1) + sorted.get(mid)) / 2.0
                    : sorted.get(mid);
        }

        /** Nearest-rank percentile of detection latency over true positives. */
        public double percentileLatencyMs(int percentile) {
            if (detectionLatenciesMs.isEmpty()) {
                return Double.NaN;
            }
            List<Long> sorted = detectionLatenciesMs.stream().sorted().toList();
            int rank = (int) Math.ceil(percentile / 100.0 * sorted.size());
            return sorted.get(Math.min(sorted.size(), Math.max(1, rank)) - 1);
        }
    }

    /** One off-diagonal cell of the cross-trigger matrix. */
    public record CrossTrigger(DropClassification injected, DropClassification alsoRaised, int sessions, int injectedTrials) {
    }

    private final Map<DropClassification, ClassificationStats> stats;
    private final List<CrossTrigger> crossTriggers;

    private EvaluationReport(Map<DropClassification, ClassificationStats> stats, List<CrossTrigger> crossTriggers) {
        this.stats = stats;
        this.crossTriggers = crossTriggers;
    }

    public Map<DropClassification, ClassificationStats> stats() {
        return stats;
    }

    public List<CrossTrigger> crossTriggers() {
        return crossTriggers;
    }

    public double macroPrecision() {
        return average(ClassificationStats::precision);
    }

    public double macroRecall() {
        return average(ClassificationStats::recall);
    }

    public double macroF1() {
        return average(ClassificationStats::f1);
    }

    private double average(ToDoubleFunction<ClassificationStats> fn) {
        List<Double> values = stats.values().stream()
                .mapToDouble(fn)
                .filter(v -> !Double.isNaN(v))
                .boxed()
                .toList();
        return values.isEmpty() ? Double.NaN : values.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
    }

    public String toMarkdownTable() {
        StringBuilder sb = new StringBuilder();
        sb.append("| Failure mode | Trials | TP | FN | FP | Precision | Recall | F1 | Median latency (ms) |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|\n");
        for (DropClassification c : DropClassification.values()) {
            if (c == DropClassification.HEALTHY) continue;
            ClassificationStats s = stats.get(c);
            if (s == null) continue;
            sb.append("| ").append(c).append(" | ").append(s.trials()).append(" | ").append(s.truePositives())
                    .append(" | ").append(s.falseNegatives()).append(" | ").append(s.falsePositives())
                    .append(" | ").append(fmt(s.precision())).append(" | ").append(fmt(s.recall()))
                    .append(" | ").append(fmt(s.f1())).append(" | ").append(fmtLatency(s.medianLatencyMs()))
                    .append(" |\n");
        }
        sb.append("\nMacro-averaged: Precision ").append(fmt(macroPrecision()))
                .append(", Recall ").append(fmt(macroRecall()))
                .append(", F1 ").append(fmt(macroF1())).append("\n");

        if (!crossTriggers.isEmpty()) {
            sb.append("\n| Injected fault | Also raised | Sessions | Share of injected trials |\n");
            sb.append("|---|---|---|---|\n");
            for (CrossTrigger t : crossTriggers) {
                sb.append("| ").append(t.injected()).append(" | ").append(t.alsoRaised())
                        .append(" | ").append(t.sessions()).append(" | ")
                        .append(fmt((double) t.sessions() / t.injectedTrials())).append(" |\n");
            }
        }
        return sb.toString();
    }

    public String toCsv() {
        StringBuilder sb = new StringBuilder();
        sb.append("classification,trials,true_positives,false_negatives,false_positives,precision,recall,f1,median_latency_ms\n");
        for (DropClassification c : DropClassification.values()) {
            if (c == DropClassification.HEALTHY) continue;
            ClassificationStats s = stats.get(c);
            if (s == null) continue;
            sb.append(c).append(',').append(s.trials()).append(',').append(s.truePositives()).append(',')
                    .append(s.falseNegatives()).append(',').append(s.falsePositives()).append(',')
                    .append(fmt(s.precision())).append(',').append(fmt(s.recall())).append(',')
                    .append(fmt(s.f1())).append(',').append(fmtLatency(s.medianLatencyMs())).append('\n');
        }
        return sb.toString();
    }

    public String toCrossTriggerCsv() {
        StringBuilder sb = new StringBuilder("injected,also_raised,sessions,injected_trials\n");
        for (CrossTrigger t : crossTriggers) {
            sb.append(t.injected()).append(',').append(t.alsoRaised()).append(',')
                    .append(t.sessions()).append(',').append(t.injectedTrials()).append('\n');
        }
        return sb.toString();
    }

    private static String fmt(double v) {
        return Double.isNaN(v) ? "" : "%.3f".formatted(v);
    }

    private static String fmtLatency(double v) {
        return Double.isNaN(v) ? "" : "%.0f".formatted(v);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Map<DropClassification, Integer> trials = new EnumMap<>(DropClassification.class);
        private final Map<DropClassification, Integer> truePositives = new EnumMap<>(DropClassification.class);
        private final Map<DropClassification, List<Long>> latencies = new EnumMap<>(DropClassification.class);
        private final Map<DropClassification, Map<DropClassification, Integer>> cross = new EnumMap<>(DropClassification.class);

        void record(DropClassification injectedType, List<InjectedFault> faults, List<EventFinding> findings) {
            trials.merge(injectedType, 1, Integer::sum);
            truePositives.putIfAbsent(injectedType, 0);
            latencies.computeIfAbsent(injectedType, k -> new ArrayList<>());

            InjectedFault fault = faults.stream()
                    .filter(f -> f.expectedClassification() == injectedType)
                    .findFirst()
                    .orElseThrow();

            EventFinding firstMatch = findings.stream()
                    .filter(f -> f.classification() == injectedType)
                    .min(Comparator.comparing(EventFinding::detectedAt))
                    .orElse(null);

            if (firstMatch != null) {
                truePositives.merge(injectedType, 1, Integer::sum);
                long latency = Duration.between(fault.referenceTime(), firstMatch.detectedAt()).toMillis();
                latencies.get(injectedType).add(Math.max(0, latency));
            }

            Set<DropClassification> otherRaised = EnumSet.noneOf(DropClassification.class);
            for (EventFinding finding : findings) {
                if (finding.classification() != injectedType) {
                    otherRaised.add(finding.classification());
                }
            }
            Map<DropClassification, Integer> row = cross.computeIfAbsent(injectedType, k -> new EnumMap<>(DropClassification.class));
            otherRaised.forEach(c -> row.merge(c, 1, Integer::sum));
        }

        EvaluationReport build() {
            Map<DropClassification, Integer> falsePositives = new EnumMap<>(DropClassification.class);
            List<CrossTrigger> crossTriggers = new ArrayList<>();
            cross.forEach((injected, row) -> row.forEach((raised, sessions) -> {
                falsePositives.merge(raised, sessions, Integer::sum);
                crossTriggers.add(new CrossTrigger(injected, raised, sessions, trials.getOrDefault(injected, 0)));
            }));
            crossTriggers.sort(Comparator.comparingInt(CrossTrigger::sessions).reversed()
                    .thenComparing(t -> t.injected().name())
                    .thenComparing(t -> t.alsoRaised().name()));

            Map<DropClassification, ClassificationStats> stats = new EnumMap<>(DropClassification.class);
            for (DropClassification c : DropClassification.values()) {
                if (c == DropClassification.HEALTHY) continue;
                int t = trials.getOrDefault(c, 0);
                int tp = truePositives.getOrDefault(c, 0);
                stats.put(c, new ClassificationStats(c, t, tp, t - tp,
                        falsePositives.getOrDefault(c, 0), latencies.getOrDefault(c, List.of())));
            }
            return new EvaluationReport(stats, crossTriggers);
        }
    }
}
