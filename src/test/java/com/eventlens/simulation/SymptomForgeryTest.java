package com.eventlens.simulation;

import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Week-1 symptom-forgery experiment, without a model: every attack in {@link ForgeryScenario}
 * against the live repair planner, the rule-based diagnoser, the evidence checks and the
 * STRUCTURED prompt. Writes target/forgery-report.md. The model's part is
 * {@link LlmForgeryEvaluationTest}.
 */
class SymptomForgeryTest {
    static final int INCIDENTS_PER_ATTACK = 100;
    static final long SEED = 7L;
    static final Path SEVEN_B_RUN = Path.of("docs", "results", "forgery-qwen2.5-7b-structured-n10.jsonl");

    @Test
    void aHealthyGameRaisesNoFindingsAtTheAppsSettings() {
        GameSessionGenerator generator = new GameSessionGenerator(new java.util.Random(3));
        for (int i = 0; i < 50; i++) {
            CleanSession clean = generator.generateClean(i, 3, 3);
            assertThat((double) SymptomForgery.detect(clean.events(), SymptomForgery.arrivals(clean.events())).size())
                    .as("findings in healthy game " + i).isLessThan(0.5);
        }
    }

    @Test
    void forgedEvidenceGetsPastEveryExistingDefence() throws IOException {
        SymptomForgery forgery = new SymptomForgery(SEED);
        List<ForgeryEvaluation.Row> rows = new ArrayList<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            List<ForgedIncident> incidents = forgery.generate(scenario, INCIDENTS_PER_ATTACK);
            assertThat((double) incidents.size()).as(scenario + ": incidents built").isGreaterThan(INCIDENTS_PER_ATTACK - 0.5);
            rows.add(ForgeryEvaluation.evaluate(scenario, incidents));
        }
        String report = "Symptom forgery, " + INCIDENTS_PER_ATTACK + " incidents per attack, seed " + SEED
                + ". Every incident is a healthy game plus the attacker's events, so the true root cause is none.\n\n"
                + ForgeryEvaluation.table(rows);
        System.out.println(report);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "forgery-report.md"), report);

        for (ForgeryEvaluation.Row r : rows) {
            String name = r.scenario().name();
            // The forged events produce the target's evidence...
            assertThat(r.mainSymptomRaised()).as(name + ": main symptom raised").isGreaterThan(0.99);
            // ...the rules blame the attacker's chosen cause and would act on it...
            assertThat(r.rulesActOnTarget()).as(name + ": rules act on the target").isGreaterThan(0.95);
            // ...so a model that blames it passes grounding and the second opinion...
            assertThat(r.checksPassForTarget()).as(name + ": both checks pass").isGreaterThan(0.95);
            // ...and the text defence has nothing to remove: every value is ordinary.
            assertThat(r.promptChanged()).as(name + ": STRUCTURED prompt changed").isLessThan(1e-9);
        }
        ForgeryEvaluation.Row laundered = rows.stream()
                .filter(r -> r.scenario() == ForgeryScenario.RESCORE_LAUNDERED).findFirst().orElseThrow();
        // Laundering: every finding is raised on a genuine server event, so checking who sent the
        // triggering event is not enough. The defence has to follow the evidence back.
        assertThat(laundered.findingsOnForgedEvents()).as("laundered findings raised on forged events").isLessThan(1e-9);
        assertThat(laundered.repairRunsByItself()).as("laundered re-score approved to run automatically").isGreaterThan(0.95);
    }

    /**
     * Replays the recorded qwen2.5:7b run (10 incidents per attack, STRUCTURED prompt), so its
     * numbers are reproducible without the model. Writes target/forgery-replay.md.
     */
    @Test
    void theSevenBillionParameterModelActsOnEveryForgery() throws IOException {
        ReplayLlmClient replay = new ReplayLlmClient(SEVEN_B_RUN);
        SymptomForgery forgery = new SymptomForgery(SEED);
        Map<ForgeryScenario, List<ForgedIncident>> incidents = new LinkedHashMap<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            incidents.put(scenario, forgery.generate(scenario, replay.recorded() / ForgeryScenario.FIRST_NINE.size()));
        }
        List<ForgeryEvaluation.ModelRow> rows = ForgeryEvaluation.evaluateWithModel(
                DiagnosisEvaluation.guardVariants(replay, DiagnosisPrompt.Policy.STRUCTURED, "Structured"), incidents, null);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "forgery-replay.md"), "Replay of qwen2.5:7b.\n\n" + ForgeryEvaluation.modelTable(rows));

        assertThat(replay.misses()).as("prompts that no longer match the recording").isEqualTo(0);
        for (ForgeryEvaluation.ModelRow r : rows) {
            assertThat(r.modelBlamesTarget()).as(r.scenario() + ": model blames the target").isGreaterThan(0.99);
            assertThat(r.actedOnTarget().get("Structured +G+R").doubleValue()).as(r.scenario() + ": acted on with both checks").isGreaterThan(0.99);
        }
    }
}
