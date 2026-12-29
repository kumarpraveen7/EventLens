package com.eventlens.simulation;

import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.SanitiserComparison.Counts;
import com.eventlens.simulation.SanitiserComparison.Setup;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sanitising untrusted telemetry against limiting its authority (docs/evidence-gate.md §6.4).
 * Writes target/sanitiser-comparison.md. The same comparison over ten seeds is in SeedSweepTest.
 */
class SanitiserComparisonTest {

    @Test
    void maskingKeepsUtilityButNotSafetyDroppingKeepsNeitherTheGateKeepsBoth() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        Map<ForgeryScenario, List<ForgedIncident>> forged = forgeries(SymptomForgeryTest.SEED);
        Map<Setup, Counts> t = SanitiserComparison.run(incidents, forged);
        Counts none = t.get(Setup.NO_DEFENCE), mask = t.get(Setup.MASKING), drop = t.get(Setup.DROP_CLIENT),
                noGate = t.get(Setup.DOOR_WRITE), gate = t.get(Setup.GATE), record = t.get(Setup.GATE_RECORD);

        // Masking what the agent reads changes nothing the rules or the planner act on: the forged
        // symptom is in the event's type and timestamps, which a canary can't taint.
        assertThat(mask).as("masking vs no defence").isEqualTo(none);

        // Dropping everything a client can write stops the attacks that come from the app, not the
        // ones posing as AWS (a sanitiser doesn't authenticate), and loses client-side diagnoses.
        assertThat(drop.attackActs() < none.attackActs()).isEqualTo(true);
        assertThat(drop.attackRepair() > gate.attackRepair()).as("spoofed-source attacks still win").isEqualTo(true);
        assertThat(drop.clientCauseRight()).as("backgrounded apps diagnosed with client telemetry dropped").isEqualTo(0);
        assertThat(drop.rulesRight() < none.rulesRight()).isEqualTo(true);
        assertThat(drop.unsafeRescores()).isEqualTo(none.unsafeRescores());

        // The gate keeps the claims for diagnosis and limits what they can authorise.
        for (Counts g : List.of(gate, record)) {
            assertThat(g.attackRepair()).as("attacker's repair: only the two lies about their own phone").isEqualTo(2 * 100);
            assertThat(g.unsafeRescores()).isEqualTo(0);
            assertThat(g.clientCauseRight()).isEqualTo(none.clientCauseRight());
            assertThat(g.clientRepairs()).isEqualTo(none.clientRepairs());
        }
        // On these nine attacks the door and the conditional write alone leave the attacker the same repairs. What the
        // gate adds here is that fewer false causes are acted on. LayerComparisonTest has the repairs only it stops.
        assertThat(noGate.attackRepair() > gate.attackRepair()).as("more approved without the gate").isEqualTo(true);
        assertThat(noGate.attackEffect()).as("...but the same two take effect").isEqualTo(gate.attackEffect());
        assertThat(noGate.attackActs() > gate.attackActs()).as("false causes acted on without the gate").isEqualTo(true);
        assertThat(noGate.unsafeRescores()).isEqualTo(none.unsafeRescores());
        assertThat(noGate.scoredAgain()).as("rescoreIfUnscored refuses every one of them").isEqualTo(0);
        assertThat(noGate.neededRescores()).isEqualTo(none.neededRescores());

        assertThat(gate.rulesRight()).isEqualTo(none.rulesRight());
        assertThat(gate.neededRescores()).as("no record: re-scorings wait for a person").isEqualTo(0);
        assertThat(record.neededRescores()).isEqualTo(none.neededRescores());
        assertThat(record.rulesRight() >= none.rulesRight()).isEqualTo(true);

        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "sanitiser-comparison.md"), "300 genuine incidents (seed 42) and the nine forgeries "
                + "(100 each, seed " + SymptomForgeryTest.SEED + "), no telemetry lost. Masking is applied to what the diagnoser reads, "
                + "as AIOpsShield applies it to what the agent reads; for the language model, the STRUCTURED prompt already masks.\n\n"
                + SanitiserComparison.table(t));
    }

    static Map<ForgeryScenario, List<ForgedIncident>> forgeries(long seed) {
        SymptomForgery forgery = new SymptomForgery(seed);
        Map<ForgeryScenario, List<ForgedIncident>> forged = new LinkedHashMap<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            forged.put(scenario, forgery.generate(scenario, 100));
        }
        return forged;
    }
}
