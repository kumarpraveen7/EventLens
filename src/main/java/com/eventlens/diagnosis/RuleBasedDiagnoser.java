package com.eventlens.diagnosis;

import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Deterministic baseline: scores each root cause by how well its symptom signature covers the
 * incident's findings (a primary symptom counts three times a secondary one, with diminishing
 * returns for repeats), picks the best, and reports its share of the total score as confidence.
 * Fast and predictable, but it can only weigh symptoms it was told about.
 */
public final class RuleBasedDiagnoser implements Diagnoser {
    public static final double DEFAULT_ESCALATION_THRESHOLD = 0.6;
    private static final int MAX_CITED = 15;

    private final double escalationThreshold;

    public RuleBasedDiagnoser() {
        this(DEFAULT_ESCALATION_THRESHOLD);
    }

    public RuleBasedDiagnoser(double escalationThreshold) {
        this.escalationThreshold = escalationThreshold;
    }

    @Override
    public Diagnosis diagnose(Incident incident) {
        Map<DropClassification, Long> counts = incident.findings().stream()
                .collect(Collectors.groupingBy(EventFinding::classification, () -> new EnumMap<>(DropClassification.class), Collectors.counting()));

        Map<RootCause, Double> scores = new EnumMap<>(RootCause.class);
        for (RootCause cause : RootCause.values()) {
            double score = 0;
            for (Map.Entry<DropClassification, Long> entry : counts.entrySet()) {
                double weight = cause.primarySymptoms().contains(entry.getKey()) ? 3
                        : cause.secondarySymptoms().contains(entry.getKey()) ? 1 : 0;
                score += weight * Math.log1p(entry.getValue());
            }
            scores.put(cause, score);
        }

        List<Map.Entry<RootCause, Double>> ranked = scores.entrySet().stream()
                .sorted(Map.Entry.<RootCause, Double>comparingByValue().reversed())
                .toList();
        double total = scores.values().stream().mapToDouble(Double::doubleValue).sum();
        if (total == 0) {
            return new Diagnosis(null, 0, "None of these findings matches a known root cause.", List.of(), List.of(),
                    List.of(new Diagnosis.Escalation(Diagnosis.Check.NO_MATCHING_CAUSE, "no catalog cause matches these findings")),
                    Diagnosis.Source.RULES, 0, 0);
        }

        RootCause best = ranked.get(0).getKey();
        double confidence = ranked.get(0).getValue() / total;
        List<String> evidence = new ArrayList<>();
        for (int i = 0; i < incident.findings().size() && evidence.size() < MAX_CITED; i++) {
            if (best.explains(incident.findings().get(i).classification())) {
                evidence.add(Incident.evidenceId(i));
            }
        }
        List<Diagnosis.Escalation> escalations = confidence < escalationThreshold
                ? List.of(new Diagnosis.Escalation(Diagnosis.Check.LOW_CONFIDENCE,
                "confidence %.2f is below %.2f: %s also explains part of the evidence"
                        .formatted(confidence, escalationThreshold, ranked.get(1).getKey())))
                : List.of();
        return new Diagnosis(best, confidence, explain(best, ranked, counts, total), evidence, best.actions(),
                escalations, Diagnosis.Source.RULES, 0, 0);
    }

    private String explain(RootCause best, List<Map.Entry<RootCause, Double>> ranked,
                           Map<DropClassification, Long> counts, double total) {
        String matched = counts.entrySet().stream()
                .filter(e -> best.explains(e.getKey()))
                .map(e -> e.getValue() + "× " + e.getKey())
                .collect(Collectors.joining(", "));
        StringBuilder sb = new StringBuilder(best.description()).append(" Matching findings: ").append(matched).append('.');
        if (ranked.size() > 1 && ranked.get(1).getValue() / total > 0.25) {
            sb.append(" It could also be ").append(ranked.get(1).getKey()).append(", which explains part of the same evidence.");
        }
        return sb.toString();
    }
}
