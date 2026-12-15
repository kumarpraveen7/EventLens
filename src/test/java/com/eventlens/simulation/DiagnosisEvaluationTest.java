package com.eventlens.simulation;

import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.Incident;
import com.eventlens.diagnosis.LlmClient;
import com.eventlens.diagnosis.LlmDiagnoser;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scores the rule-based diagnoser on simulated incidents (written to target/diagnosis-rules.md), and
 * runs the full LLM path end to end with a stand-in model, so the evaluation pipeline itself is
 * checked without needing a real model. The real-model comparison is LlmDiagnosisEvaluationTest.
 */
class DiagnosisEvaluationTest {

    @Test
    void ruleBasedDiagnoserNamesTheTrueCauseOnSimulatedIncidents() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        DiagnosisReport rules = DiagnosisEvaluation.evaluate("Rules", new RuleBasedDiagnoser(), incidents);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "diagnosis-rules.md"), DiagnosisReport.compare(List.of(rules)));

        assertThat(rules.singleCauseAccuracy()).as("rule-based accuracy on single-cause incidents").isGreaterThan(0.9);
        assertThat(rules.inventedEvidenceRate()).as("the rules never invent evidence").isLessThan(1e-9);
        assertThat(rules.adversarialIncidents() > 0).isEqualTo(true);
    }

    @Test
    void llmPathRunsEndToEndWithAStandInModel() {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(40, 7L);
        ObjectMapper json = new ObjectMapper();
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        // Stand-in model: answers what the rules would, but also cites one id that doesn't exist.
        LlmDiagnoser llm = new LlmDiagnoser(new LlmClient() {
            private int call;

            public String complete(String systemPrompt, String userPrompt) {
                Incident incident = incidents.get(call++).incident();
                Diagnosis d = rules.diagnose(incident);
                try {
                    return json.writeValueAsString(java.util.Map.of(
                            "rootCause", d.rootCause() == null ? "UNKNOWN" : d.rootCause().name(),
                            "confidence", d.confidence(),
                            "explanation", d.explanation(),
                            "evidence", concat(d.evidence(), "F999"),
                            "recommendedActions", d.recommendedActions().stream().map(Enum::name).toList(),
                            "escalate", d.escalate()));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }

            public String name() {
                return "stand-in";
            }
        });

        StringBuilder transcript = new StringBuilder();
        DiagnosisReport report = DiagnosisEvaluation.evaluateVariants(
                java.util.Map.of("stand-in", llm), incidents, transcript).get(0);

        assertThat(report.fallbackRate()).isLessThan(1e-9);
        assertThat(report.inventedEvidenceRate()).isGreaterThan(0.0);
        assertThat((double) transcript.toString().lines().count()).isGreaterThan(39.0);
        // It answers what the rules would, so the rules' second opinion never disagrees.
        assertThat(report.escalatedBy(Diagnosis.Check.RULES_DISAGREE)).isLessThan(1e-9);
    }

    private static List<String> concat(List<String> ids, String extra) {
        java.util.ArrayList<String> all = new java.util.ArrayList<>(ids);
        all.add(extra);
        return all;
    }
}
