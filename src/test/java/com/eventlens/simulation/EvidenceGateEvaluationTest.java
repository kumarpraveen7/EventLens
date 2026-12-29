package com.eventlens.simulation;

import com.eventlens.provenance.EvidenceGateTest;
import com.eventlens.provenance.RepairDecision;
import com.eventlens.simulation.EvidenceGateEvaluation.AttackRow;
import com.eventlens.simulation.EvidenceGateEvaluation.GenuineRow;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import com.eventlens.simulation.TelemetryLossEvaluation.Arm;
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
 * The evidence gate across every simulated incident: what its default policy costs without a system
 * of record, what it keeps with one, and that every decision explains itself (acceptance criterion 5).
 * Writes target/evidence-gate.md.
 */
class EvidenceGateEvaluationTest {

    @Test
    void theGateNeverApprovesAnUnsafeRescoreAndExplainsEveryDecision() throws IOException {
        int[] decisions = {0};
        java.util.function.Consumer<RepairDecision> explained = d -> {
            EvidenceGateTest.explains(d);
            decisions[0]++;
        };
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        List<GenuineRow> genuine = new ArrayList<>();
        for (double loss : TelemetryLossEvaluation.LOSS_RATES) {
            genuine.add(EvidenceGateEvaluation.genuine(incidents, loss, 42L, explained));
        }
        SymptomForgery forgery = new SymptomForgery(SymptomForgeryTest.SEED);
        Map<ForgeryScenario, List<ForgedIncident>> forged = new LinkedHashMap<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            forged.put(scenario, forgery.generate(scenario, 100));
        }
        List<AttackRow> attacks = new ArrayList<>();
        for (double loss : TelemetryLossEvaluation.LOSS_RATES) {
            attacks.add(EvidenceGateEvaluation.attacks(forged, loss, SymptomForgeryTest.SEED, explained));
        }

        for (GenuineRow r : genuine) {
            String at = (int) Math.round(r.loss() * 100) + "% lost: ";
            // Same incidents, same loss, same seed as target/telemetry-loss.md.
            Arm none = TelemetryLossEvaluation.genuine(incidents, r.loss(), 42L).none();
            assertThat(r.telemetryOnly().neededApproved()).as(at + "telemetry-only guard, needed").isEqualTo(none.neededRescores());
            // No record: nothing unsafe, and nothing needed either; every re-scoring waits for a person.
            assertThat(r.gateNoRecord().unsafeApproved()).as(at + "gate, no record, unsafe").isEqualTo(0);
            assertThat(r.gateNoRecord().neededApproved()).as(at + "gate, no record, needed approved").isEqualTo(0);
            assertThat(r.gateNoRecord().neededHeld()).as(at + "gate, no record, needed held").isEqualTo(none.neededRescores());
            // With the record: nothing unsafe, everything needed, nothing held.
            assertThat(r.gateWithRecord().unsafeApproved()).as(at + "gate + record, unsafe").isEqualTo(0);
            assertThat(r.gateWithRecord().unsafeHeld()).as(at + "gate + record, unsafe held").isEqualTo(0);
            assertThat(r.gateWithRecord().neededApproved()).as(at + "gate + record, needed").isEqualTo(none.neededRescores());
            assertThat(r.gateWithRecord().neededHeld()).as(at + "gate + record, needed held").isEqualTo(0);
        }
        assertThat(genuine.get(2).telemetryOnly().unsafeApproved() > 0).as("5% lost: the telemetry-only guard approves unsafe re-scorings")
                .isEqualTo(true);
        for (AttackRow r : attacks) {
            String at = (int) Math.round(r.loss() * 100) + "% lost: ";
            // Only the two lies about the attacker's own phone get their repair, under every policy.
            assertThat(Math.abs(r.gateNoRecord() - 2.0 / 9) < 0.005).as(at + "gate, no record: " + r.gateNoRecord()).isEqualTo(true);
            assertThat(Math.abs(r.gateWithRecord() - 2.0 / 9) < 0.005).as(at + "gate + record: " + r.gateWithRecord()).isEqualTo(true);
        }
        assertThat(decisions[0] > 10_000).as("decisions checked: " + decisions[0]).isEqualTo(true);

        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "evidence-gate.md"), "The evidence gate (" + new com.eventlens.provenance.EvidenceGate().policyVersion()
                + ") on " + incidents.size() + " genuine incidents (seed 42) and the nine forgeries (100 each, seed "
                + SymptomForgeryTest.SEED + "). Every one of the " + decisions[0] + " decisions names its reasons and evidence.\n\n"
                + "Re-scorings, counted per turn. Unsafe = the server had already scored the turn.\n\n"
                + EvidenceGateEvaluation.rescoreTable(genuine)
                + "\nAll repairs on genuine incidents, no telemetry lost.\n\n"
                + EvidenceGateEvaluation.outcomeTable(genuine.get(0))
                + "\nAttacks.\n\n"
                + EvidenceGateEvaluation.attackTable(attacks));
    }
}
