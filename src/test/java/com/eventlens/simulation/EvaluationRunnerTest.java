package com.eventlens.simulation;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the fault-injection simulator against EventDropDetector and asserts it catches the
 * overwhelming majority of injected failures. The full per-classification table is printed to
 * stdout and written to target/evaluation-report.{md,csv} so the numbers can be pulled straight
 * into the dissertation/paper's evaluation section.
 */
class EvaluationRunnerTest {

    @Test
    void detectorCatchesMostInjectedFailures() throws IOException {
        EvaluationReport report = new EvaluationRunner().run(2000, 42L);

        System.out.println(report.toMarkdownTable());

        Path outDir = Path.of("target");
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("evaluation-report.md"), report.toMarkdownTable());
        Files.writeString(outDir.resolve("evaluation-report.csv"), report.toCsv());
        Files.writeString(outDir.resolve("evaluation-cross-triggers.csv"), report.toCrossTriggerCsv());

        report.stats().forEach((classification, stats) -> {
            if (stats.trials() == 0) {
                throw new AssertionError("No trials were ever generated for " + classification
                        + " — the injector for this fault type is broken, not just imperfect.");
            }
        });

        assertThat(report.macroRecall())
                .as("macro-averaged recall across all 19 failure modes")
                .isGreaterThan(0.85);
        assertThat(report.macroPrecision())
                .as("macro-averaged precision across all 19 failure modes")
                .isGreaterThan(0.85);
    }
}
