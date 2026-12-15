package com.eventlens.simulation;

import com.eventlens.diagnosis.Diagnoser;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.LlmDiagnoser;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/** Runs a diagnoser over simulated incidents and scores it. */
public final class DiagnosisEvaluation {
    private static final ObjectMapper JSON = new ObjectMapper();

    private DiagnosisEvaluation() {
    }

    public static DiagnosisReport evaluate(String name, Diagnoser diagnoser, List<SimulatedIncident> incidents) {
        return evaluate(name, diagnoser, incidents, null);
    }

    /**
     * @param transcript if not null and the diagnoser is an {@link LlmDiagnoser}, receives one JSON
     *                   line per incident: ground truth, what the model was sent, what it replied,
     *                   and the validated diagnosis. That is the record needed to audit explanations.
     */
    public static DiagnosisReport evaluate(String name, Diagnoser diagnoser, List<SimulatedIncident> incidents,
                                           StringBuilder transcript) {
        DiagnosisReport report = new DiagnosisReport(name);
        for (SimulatedIncident incident : incidents) {
            long start = System.nanoTime();
            Diagnosis diagnosis;
            if (diagnoser instanceof LlmDiagnoser llm && transcript != null) {
                LlmDiagnoser.Transcript t = llm.diagnoseWithTranscript(incident.incident());
                diagnosis = t.diagnosis();
                transcript.append(line(incident, t)).append('\n');
            } else {
                diagnosis = diagnoser.diagnose(incident.incident());
            }
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            report.add(incident, diagnosis, latencyMs);
        }
        return report;
    }

    private static String line(SimulatedIncident incident, LlmDiagnoser.Transcript t) {
        ObjectNode node = JSON.createObjectNode();
        node.put("room", incident.incident().streamId());
        node.putPOJO("truth", incident.truth().stream().map(Enum::name).toList());
        node.put("adversarial", incident.adversarial());
        node.put("prompt", t.userPrompt());
        node.put("reply", t.reply());
        Diagnosis d = t.diagnosis();
        node.put("rootCause", d.rootCause() == null ? null : d.rootCause().name());
        node.put("confidence", d.confidence());
        node.put("escalate", d.escalate());
        node.put("source", d.source().name());
        node.put("explanation", d.explanation());
        node.putPOJO("evidence", d.evidence());
        node.put("inventedEvidence", d.inventedEvidence());
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }
}
