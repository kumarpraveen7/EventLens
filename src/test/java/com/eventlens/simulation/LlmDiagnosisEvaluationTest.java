package com.eventlens.simulation;

import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.diagnosis.LlmClient;
import com.eventlens.diagnosis.LlmClients;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compares a real language model with the rule-based diagnoser on the same simulated incidents,
 * under both prompt policies and three guard settings. Skipped unless EVENTLENS_LLM is set, e.g.:
 *
 * <pre>
 *   EVENTLENS_LLM=ollama:qwen2.5:7b mvn test -Dtest=LlmDiagnosisEvaluationTest
 * </pre>
 *
 * <ul>
 *   <li>EVENTLENS_LLM_INCIDENTS: how many incidents (default 100).</li>
 *   <li>EVENTLENS_LLM_POLICIES: which prompt policies (default QUOTED,STRUCTURED). The model is
 *       called once per incident per policy; the guard settings re-judge the same reply.</li>
 *   <li>EVENTLENS_LLM=replay:&lt;transcript.jsonl&gt; re-judges a recorded run instead of calling a
 *       model (policy QUOTED unless EVENTLENS_LLM_POLICIES says otherwise).</li>
 * </ul>
 *
 * Writes target/diagnosis-comparison.md and, per policy, target/diagnosis-llm-transcripts-&lt;policy&gt;.jsonl
 * (every prompt, reply and judged diagnosis, for auditing explanations and replaying later).
 */
@EnabledIfEnvironmentVariable(named = "EVENTLENS_LLM", matches = ".+")
class LlmDiagnosisEvaluationTest {

    @Test
    void compareLanguageModelWithRules() throws IOException {
        String spec = System.getenv("EVENTLENS_LLM").trim();
        boolean replaying = spec.startsWith("replay:");
        LlmClient client = replaying ? new ReplayLlmClient(Path.of(spec.substring("replay:".length()))) : LlmClients.fromSpec(spec);

        String count = System.getenv("EVENTLENS_LLM_INCIDENTS");
        int n = count != null && !count.isBlank() ? Integer.parseInt(count.trim())
                : replaying ? ((ReplayLlmClient) client).recorded() : 100;
        String policiesEnv = System.getenv("EVENTLENS_LLM_POLICIES");
        List<DiagnosisPrompt.Policy> policies = Arrays.stream(
                        (policiesEnv == null || policiesEnv.isBlank() ? (replaying ? "QUOTED" : "QUOTED,STRUCTURED") : policiesEnv).split(","))
                .map(p -> DiagnosisPrompt.Policy.valueOf(p.trim().toUpperCase())).toList();

        List<SimulatedIncident> incidents = new IncidentSimulator().generate(n, 42L);
        List<DiagnosisReport> reports = new ArrayList<>();
        reports.add(DiagnosisEvaluation.evaluate("Rules", new RuleBasedDiagnoser(), incidents));
        Files.createDirectories(Path.of("target"));

        for (DiagnosisPrompt.Policy policy : policies) {
            LlmClient progress = withProgress(client, policy, n);
            String label = policy == DiagnosisPrompt.Policy.QUOTED ? "Quoted" : "Structured";
            StringBuilder transcript = new StringBuilder();
            List<DiagnosisReport> variants = DiagnosisEvaluation.evaluateVariants(
                    DiagnosisEvaluation.guardVariants(progress, policy, label), incidents, transcript);
            reports.addAll(variants);
            Files.writeString(Path.of("target", "diagnosis-llm-transcripts-" + policy.name().toLowerCase() + ".jsonl"),
                    transcript.toString());

            assertThat(variants.get(0).fallbackRate())
                    .as("share of unusable replies under " + policy + "; 100% usually means the model isn't running or isn't pulled")
                    .isLessThan(1.0);
        }

        String table = "Model: " + client.name() + ", " + n + " incidents, seed 42.\n\n"
                + DiagnosisReport.compare(reports) + "\n" + DiagnosisEvaluation.GUARD_LEGEND + "\n";
        System.out.println(table);
        Files.writeString(Path.of("target", "diagnosis-comparison.md"), table);
    }

    /** Prints a line every 10 model calls, so a long local run shows it is alive. */
    private static LlmClient withProgress(LlmClient client, DiagnosisPrompt.Policy policy, int total) {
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
                        System.err.printf("[EventLens] %s %d/%d  %.1f s per call, about %.0f min left%n",
                                policy, calls, total, perCall, perCall * (total - calls) / 60);
                    }
                }
            }

            public String name() {
                return client.name();
            }
        };
    }
}
