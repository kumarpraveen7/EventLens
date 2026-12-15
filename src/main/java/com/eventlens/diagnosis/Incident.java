package com.eventlens.diagnosis;

import com.eventlens.model.EventFinding;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * The findings raised for one game room, to be explained together. Findings are ordered by detection
 * time and addressed as evidence ids F1, F2, ... so a diagnosis can cite exactly what it relied on,
 * and a citation can be checked against what was actually there.
 */
public record Incident(String streamId, List<EventFinding> findings) {

    public Incident {
        findings = findings.stream().sorted(Comparator.comparing(EventFinding::detectedAt)).toList();
    }

    public static String evidenceId(int index) {
        return "F" + (index + 1);
    }

    public Optional<EventFinding> finding(String evidenceId) {
        if (evidenceId == null || !evidenceId.matches("F\\d+")) {
            return Optional.empty();
        }
        int index = Integer.parseInt(evidenceId.substring(1)) - 1;
        return index >= 0 && index < findings.size() ? Optional.of(findings.get(index)) : Optional.empty();
    }
}
