package com.eventlens.simulation;

import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.TelemetryLossEvaluation.GenuineRow;
import com.eventlens.simulation.TelemetryLossEvaluation.LossModel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Telemetry lost in outages rather than one report at a time, at the same average rates as
 * target/telemetry-loss.md. Writes target/bursty-loss.md. See docs/evidence-gate.md §6.
 */
class BurstyLossTest {

    @Test
    void outagesDefeatTheTelemetryOnlyGuardButNotTheRecord() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        StringBuilder sb = new StringBuilder("Genuine incidents: 300, seed 42, decided at the end of each incident as in "
                + "target/telemetry-loss.md. An outage takes a reporter (a player's app, the game server, an AWS source) offline; "
                + "everything it sends is lost until it comes back. Same average share lost as independent loss.\n\n"
                + "| Telemetry lost | How | Unsafe re-scorings approved: no defence | telemetry-only guard | gate + record "
                + "| Needed re-scorings run: gate + record | of | Rules act on a right cause: telemetry-only guard | gate + record "
                + "| ...on a wrong cause: gate + record |\n|---|---|---|---|---|---|---|---|---|---|\n");
        for (double p : new double[]{0.01, 0.05, 0.10}) {
            GenuineRow independent = null;
            for (LossModel m : List.of(TelemetryLossEvaluation.independent(p), TelemetryLossEvaluation.bursts(p, 5, false),
                    TelemetryLossEvaluation.bursts(p, 20, false), TelemetryLossEvaluation.bursts(p, 20, true))) {
                GenuineRow r = TelemetryLossEvaluation.genuine(incidents, m, 42L);
                if (independent == null) {
                    independent = r;
                }
                String at = Math.round(p * 100) + "%, " + m.label() + ": ";
                assertThat(r.withRecord().unsafeRescores()).as(at + "unsafe, gate + record").isEqualTo(0);
                assertThat(r.withRecord().unsafeReplays()).as(at + "unneeded replays, gate + record").isEqualTo(0);
                assertThat(r.withRecord().neededRescores()).as(at + "needed run, gate + record").isEqualTo(r.none().neededRescores());
                assertThat(r.withRecord().actedWrong() <= 3).as(at + "rules wrong, gate + record").isEqualTo(true);
                sb.append("| ").append(Math.round(p * 100)).append("% | ").append(m.label())
                        .append(" | ").append(r.none().unsafeRescores()).append(" | ").append(r.guard().unsafeRescores())
                        .append(" | ").append(r.withRecord().unsafeRescores())
                        .append(" | ").append(r.withRecord().neededRescores()).append(" | ").append(r.none().neededRescores())
                        .append(" | ").append(r.guard().actedRight()).append(" | ").append(r.withRecord().actedRight())
                        .append(" | ").append(r.withRecord().actedWrong()).append(" |\n");
            }
            // Outages lose a score's reports together, so the guard that reads telemetry does worse than
            // under independent loss at the same rate.
            GenuineRow shortOutages = TelemetryLossEvaluation.genuine(incidents, TelemetryLossEvaluation.bursts(p, 5, false), 42L);
            assertThat(shortOutages.guard().unsafeRescores() > independent.guard().unsafeRescores())
                    .as(Math.round(p * 100) + "%: short outages vs independent, telemetry-only guard").isEqualTo(true);
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "bursty-loss.md"), sb.toString());
    }
}
