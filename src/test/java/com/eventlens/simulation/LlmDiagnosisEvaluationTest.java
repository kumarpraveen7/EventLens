package com.eventlens.simulation;

import com.eventlens.diagnosis.LlmClients;
import com.eventlens.diagnosis.LlmDiagnoser;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compares a real language model with the rule-based diagnoser on the same simulated incidents.
 * Skipped unless EVENTLENS_LLM is set, e.g.:
 *
 * <pre>
 *   EVENTLENS_LLM=ollama:qwen2.5:7b mvn test -Dtest=LlmDiagnosisEvaluationTest
 * </pre>
 *
 * EVENTLENS_LLM_INCIDENTS sets how many incidents (default 100). Writes
 * target/diagnosis-comparison.md and target/diagnosis-llm-transcripts.jsonl (every prompt, reply and
 * validated diagnosis, for auditing the explanations).
 */
@EnabledIfEnvironmentVariable(named = "EVENTLENS_LLM", matches = ".+")
class LlmDiagnosisEvaluationTest {

    @Test
    void compareLanguageModelWithRules() throws IOException {
        String spec = System.getenv("EVENTLENS_LLM");
        String count = System.getenv("EVENTLENS_LLM_INCIDENTS");
        int n = count == null || count.isBlank() ? 100 : Integer.parseInt(count.trim());

        List<SimulatedIncident> incidents = new IncidentSimulator().generate(n, 42L);
        DiagnosisReport rules = DiagnosisEvaluation.evaluate("Rules", new RuleBasedDiagnoser(), incidents);
        StringBuilder transcript = new StringBuilder();
        LlmDiagnoser llm = new LlmDiagnoser(LlmClients.fromSpec(spec));
        DiagnosisReport model = DiagnosisEvaluation.evaluate(llm.modelName(), llm, incidents, transcript);

        String table = DiagnosisReport.compare(List.of(rules, model));
        System.out.println(table);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "diagnosis-comparison.md"), table);
        Files.writeString(Path.of("target", "diagnosis-llm-transcripts.jsonl"), transcript.toString());

        assertThat(model.fallbackRate())
                .as("share of replies that were unusable; 100% usually means the model isn't running or isn't pulled")
                .isLessThan(1.0);
    }
}
