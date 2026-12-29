package com.eventlens.simulation;

import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import com.eventlens.simulation.TelemetryLossEvaluation.AttackRow;
import com.eventlens.simulation.TelemetryLossEvaluation.GenuineRow;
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
 * Telemetry lost on its way to EventLens, at 0, 1, 5 and 10%, on the genuine incidents (seed 42) and
 * the nine forgeries (seed 7) of every earlier result. Writes target/telemetry-loss.md.
 */
class TelemetryLossTest {
    /** Two of the nine attacks are lies about the attacker's own phone, and their repair goes to that phone. */
    private static final double CLIENT_ONLY_SHARE = 2.0 / 9;

    private static boolean onlyClientLies(double share) {
        return Math.abs(share - CLIENT_ONLY_SHARE) < 1e-9;
    }

    @Test
    void askingTheServersRecordStopsRepairsThatRepeatWhatAlreadyHappened() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        List<GenuineRow> genuine = new ArrayList<>();
        for (double loss : TelemetryLossEvaluation.LOSS_RATES) {
            genuine.add(TelemetryLossEvaluation.genuine(incidents, loss, 42L));
        }

        SymptomForgery forgery = new SymptomForgery(SymptomForgeryTest.SEED);
        Map<ForgeryScenario, List<ForgedIncident>> forged = new LinkedHashMap<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            forged.put(scenario, forgery.generate(scenario, 100));
        }
        List<AttackRow> attacks = new ArrayList<>();
        for (double loss : TelemetryLossEvaluation.LOSS_RATES) {
            attacks.add(TelemetryLossEvaluation.attacks(forged, loss, SymptomForgeryTest.SEED));
        }

        for (GenuineRow r : genuine) {
            String at = (int) Math.round(r.loss() * 100) + "% lost: ";
            // Lost reports look like lost messages, and the honest guard can't tell: the evidence is
            // the server's own, just incomplete. Asking the server's record can.
            assertThat(r.withRecord().unsafeRescores()).as(at + "unsafe re-scorings, guard + record").isEqualTo(0);
            assertThat(r.withRecord().unsafeReplays()).as(at + "unneeded replays, guard + record").isEqualTo(0);
            // ...without losing any repair that was needed. (The guard only takes out turns already
            // scored, not a whole re-scoring that also covers a turn still waiting.)
            assertThat(r.guard().neededRescores()).as(at + "needed re-scorings, guard").isEqualTo(r.none().neededRescores());
            assertThat(r.withRecord().neededRescores()).as(at + "needed re-scorings, guard + record").isEqualTo(r.none().neededRescores());
            assertThat(r.withRecord().neededReplays()).as(at + "needed replays, guard + record").isEqualTo(r.none().neededReplays());
            // Findings the record refutes are false; without them the rules act more often, and rarely wrongly.
            assertThat(r.withRecord().actedRight() >= genuine.get(0).none().actedRight())
                    .as(at + "rules act on a right cause, guard + record vs no defence without loss").isEqualTo(true);
            assertThat(r.withRecord().actedWrong() <= 3).as(at + "rules act on a wrong cause, guard + record").isEqualTo(true);
        }
        GenuineRow fivePercent = genuine.get(2);
        assertThat(fivePercent.guard().unsafeRescores() > 0).as("5% lost: unsafe re-scorings get past the guard alone").isEqualTo(true);

        for (AttackRow r : attacks) {
            String at = (int) Math.round(r.loss() * 100) + "% lost: ";
            // Losing genuine reports never opens a way through for the attacker.
            assertThat(onlyClientLies(r.repairGuard())).as(at + "attacker's repair runs, guard: " + r.repairGuard()).isEqualTo(true);
            assertThat(onlyClientLies(r.repairRecord())).as(at + "attacker's repair runs, guard + record: " + r.repairRecord()).isEqualTo(true);
            assertThat(onlyClientLies(r.actsRecord())).as(at + "rules act on the attacker's cause, guard + record: " + r.actsRecord()).isEqualTo(true);
        }

        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "telemetry-loss.md"), "Telemetry lost on the way to EventLens. Genuine incidents: "
                + incidents.size() + ", seed 42. Unsafe = repeats an effect that already happened (counted per turn or event).\n\n"
                + TelemetryLossEvaluation.genuineTable(genuine)
                + "\nRules diagnosis on the same incidents (acted on without a person).\n\n"
                + TelemetryLossEvaluation.diagnosisTable(genuine)
                + "\nThe nine forgeries, 100 each; the attacker's own events always arrive.\n\n"
                + TelemetryLossEvaluation.attackTable(attacks));
    }
}
