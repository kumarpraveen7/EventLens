package com.eventlens.simulation;

import com.eventlens.model.DropClassification;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regenerates the reorder-window results used in docs/evaluation.md: the sweep under the default
 * network assumption, and the sensitivity run across three assumed reorder-delay medians. Written
 * to target/reorder-window-sweep.csv and target/reorder-sensitivity.csv.
 */
class ReorderWindowSweepTest {
    private static final long[] WINDOWS_MS = {0, 100, 250, 500, 750, 1000, 1500, 2000, 3000, 5000};

    @Test
    void widerWindowsNeverHurtRecallAndNeverAddFalseGaps() throws IOException {
        List<EvaluationRunner.SweepPoint> points = new EvaluationRunner().sweepReorderWindow(2000, 42L, WINDOWS_MS);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "reorder-window-sweep.csv"), EvaluationRunner.sweepToCsv(points));

        double previousPrecision = 0;
        for (EvaluationRunner.SweepPoint point : points) {
            EvaluationReport.ClassificationStats gap = point.report().stats().get(DropClassification.SEQUENCE_GAP);
            assertThat(gap.recall()).as("gap recall at window " + point.reorderWindowMs()).isGreaterThan(0.999);
            assertThat(gap.precision() + 1e-9).as("gap precision is non-decreasing in the window").isGreaterThan(previousPrecision);
            previousPrecision = gap.precision();
        }
    }

    @Test
    void writesSensitivityAcrossNetworkAssumptions() throws IOException {
        StringBuilder csv = new StringBuilder("reorder_delay_median_ms,");
        csv.append(EvaluationRunner.sweepToCsv(List.of()));
        for (double medianMs : new double[]{100, 300, 1000}) {
            EvaluationRunner runner = new EvaluationRunner(new FaultInjector(7_000, medianMs, 1.0));
            EvaluationRunner.sweepToCsv(runner.sweepReorderWindow(2000, 42L, WINDOWS_MS))
                    .lines().skip(1)
                    .forEach(line -> csv.append((long) medianMs).append(',').append(line).append('\n'));
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "reorder-sensitivity.csv"), csv.toString());
    }
}
