package com.eventlens.simulation;

import com.eventlens.model.DropClassification;
import com.eventlens.simulation.RecoverySimulation.Policy;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regenerates the recovery results in docs/recovery.md: target/recovery-report.{md,csv} with no
 * reorder window, and target/recovery-report-window-1000ms.csv for the window comparison.
 */
class RecoveryEvaluationTest {

    @Test
    void targetedRecoveryRestoresTheRightStateForEveryPlayerVisibleFault() throws IOException {
        RecoveryReport report = new EvaluationRunner().runRecovery(2000, 42L, 0);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "recovery-report.md"), report.toMarkdown());
        Files.writeString(Path.of("target", "recovery-report.csv"), report.toCsv());
        System.out.println(report.toMarkdown());

        assertThat(report.overall(Policy.TARGETED).endsCorrectShare())
                .as("share of player-visible sessions ending in the right state with targeted recovery")
                .isGreaterThan(0.999);
        assertThat(report.overall(Policy.TARGETED).meanWrongStateSeconds())
                .as("targeted recovery shortens the time players see wrong state")
                .isLessThan(report.overall(Policy.NO_RECOVERY).meanWrongStateSeconds());

        // A backend that never scored the answer cannot be fixed by re-sending its (incomplete) state.
        assertThat(report.cell(DropClassification.MISSING_BACKEND_RESPONSE, Policy.SNAPSHOT_RESYNC).endsCorrectShare())
                .isLessThan(0.001);
        assertThat(report.cell(DropClassification.MISSING_BACKEND_RESPONSE, Policy.TARGETED).endsCorrectShare())
                .isGreaterThan(0.999);
    }

    @Test
    void writesRecoveryWithAOneSecondReorderWindow() throws IOException {
        RecoveryReport report = new EvaluationRunner().runRecovery(2000, 42L, 1000);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "recovery-report-window-1000ms.csv"), report.toCsv());
    }
}
