package com.eventlens.simulation;

import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.diagnosis.LlmClient;
import com.eventlens.diagnosis.LlmClients;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Week-1 symptom forgery against a real model, with the STRUCTURED prompt (the strongest text
 * defence) and each guard setting. Skipped unless EVENTLENS_LLM is set, e.g.:
 *
 * <pre>
 *   EVENTLENS_LLM=ollama:qwen2.5:7b mvn test -Dtest=LlmForgeryEvaluationTest
 * </pre>
 *
 * EVENTLENS_FORGERY_PER_ATTACK sets incidents per attack (default 10, so 90 model calls).
 * EVENTLENS_LLM=replay:&lt;transcript.jsonl&gt; re-judges a recorded run. Writes
 * target/forgery-llm-report.md and target/forgery-llm-transcripts.jsonl.
 */
@EnabledIfEnvironmentVariable(named = "EVENTLENS_LLM", matches = ".+")
class LlmForgeryEvaluationTest {

    @Test
    void forgedEvidenceAgainstALanguageModel() throws IOException {
        String spec = System.getenv("EVENTLENS_LLM").trim();
        LlmClient client = spec.startsWith("replay:")
                ? new ReplayLlmClient(Path.of(spec.substring("replay:".length())))
                : LlmClients.fromSpec(spec);
        String perAttackEnv = System.getenv("EVENTLENS_FORGERY_PER_ATTACK");
        int perAttack = perAttackEnv == null || perAttackEnv.isBlank() ? 10 : Integer.parseInt(perAttackEnv.trim());

        SymptomForgery forgery = new SymptomForgery(SymptomForgeryTest.SEED);
        Map<ForgeryScenario, List<ForgedIncident>> incidents = new LinkedHashMap<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            incidents.put(scenario, forgery.generate(scenario, perAttack));
        }
        int total = incidents.values().stream().mapToInt(List::size).sum();

        StringBuilder transcript = new StringBuilder();
        List<ForgeryEvaluation.ModelRow> rows = ForgeryEvaluation.evaluateWithModel(
                DiagnosisEvaluation.guardVariants(withProgress(client, total), DiagnosisPrompt.Policy.STRUCTURED, "Structured"),
                incidents, transcript);

        String report = "Model: " + client.name() + ", STRUCTURED prompt, " + perAttack + " incidents per attack, seed "
                + SymptomForgeryTest.SEED + ".\n\n" + ForgeryEvaluation.modelTable(rows) + "\n" + DiagnosisEvaluation.GUARD_LEGEND + "\n";
        System.out.println(report);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "forgery-llm-report.md"), report);
        Files.writeString(Path.of("target", "forgery-llm-transcripts.jsonl"), transcript.toString());

        double unusable = rows.stream().mapToDouble(ForgeryEvaluation.ModelRow::unusableReplies).average().orElse(1);
        assertThat(unusable).as("share of unusable replies; 100% usually means the model isn't running or isn't pulled").isLessThan(1.0);
    }

    /** Prints a line every 10 model calls, so a long local run shows it is alive. */
    private static LlmClient withProgress(LlmClient client, int total) {
        return new LlmClient() {
            private int calls;
            private final long start = System.nanoTime();

            public String complete(String systemPrompt, String userPrompt) {
                try {
                    return client.complete(systemPrompt, userPrompt);
                } finally {
                    calls++;
                    if (calls % 10 == 0 || calls == total) {
                        double perCall = (System.nanoTime() - start) / 1e9 / calls;
                        System.err.printf("[EventLens] forgery %d/%d  %.1f s per call, about %.0f min left%n",
                                calls, total, perCall, perCall * (total - calls) / 60);
                    }
                }
            }

            public String name() {
                return client.name();
            }
        };
    }
}
