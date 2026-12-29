package com.eventlens.simulation;

import com.eventlens.provenance.EvidenceGateTest;
import com.eventlens.provenance.RecordAnswer;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.RecordConditionsEvaluation.Condition;
import com.eventlens.simulation.RecordConditionsEvaluation.Mode;
import com.eventlens.simulation.RecordConditionsEvaluation.Row;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The evidence gate with a game-server record that is behind, down or slow, repairs decided as each
 * finding is raised. Writes target/record-conditions.md. See docs/evidence-gate.md §6.
 */
class RecordConditionsTest {
    static final Duration MS_20 = Duration.ofMillis(20), MS_50 = Duration.ofMillis(50), MS_500 = Duration.ofMillis(500),
            S_2 = Duration.ofSeconds(2), S_3 = Duration.ofSeconds(3), S_10 = Duration.ofSeconds(10);

    static List<Condition> conditions() {
        return List.of(
                Condition.replica(Mode.PRIMARY, Duration.ZERO),
                Condition.replica(Mode.REPLICA, MS_50),
                Condition.replica(Mode.REPLICA, MS_500),
                Condition.replica(Mode.REPLICA, S_2),
                Condition.spiky(Mode.REPLICA, MS_20, S_3, 0.05),
                Condition.replica(Mode.REPLICA_WAIT, MS_500),
                Condition.spiky(Mode.REPLICA_WAIT, MS_20, S_3, 0.05),
                Condition.replica(Mode.REPLICA_NAIVE, MS_500),
                Condition.replica(Mode.REPLICA_NAIVE, S_2),
                Condition.replica(Mode.REPLICA_NAIVE, S_10),
                Condition.failing(0.10, RecordAnswer.Unknown.UNAVAILABLE),
                Condition.failing(0.50, RecordAnswer.Unknown.TIMED_OUT));
    }

    @Test
    void theGateNeverApprovesAnUnsafeRescoreWhateverTheRecordDoes() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        SymptomForgery forgery = new SymptomForgery(SymptomForgeryTest.SEED);
        Map<ForgeryScenario, List<ForgedIncident>> forged = new LinkedHashMap<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            forged.put(scenario, forgery.generate(scenario, 100));
        }
        int[] decisions = {0};
        StringBuilder report = new StringBuilder("Repairs decided as each finding is raised (no delay), with the game server's record "
                + "in each condition. 300 genuine incidents (seed 42) and the nine forgeries (100 each, seed " + SymptomForgeryTest.SEED
                + "). Re-scorings counted per turn; unsafe = the server had already scored the turn when the repair was decided. "
                + "The yes/no guard is the 23–24 Dec policy: a record that can't confirm a score counts as \"not scored\".\n");
        Map<Double, List<Row>> byLoss = new LinkedHashMap<>();
        for (double loss : new double[]{0.05, 0.10}) {
            List<Row> rows = new ArrayList<>();
            for (Condition c : conditions()) {
                rows.add(RecordConditionsEvaluation.run(c, incidents, forged, loss, 42L, Duration.ZERO, d -> {
                    EvidenceGateTest.explains(d);
                    decisions[0]++;
                }));
            }
            byLoss.put(loss, rows);
            report.append("\n").append(Math.round(loss * 100)).append("% of telemetry lost (independently).\n\n")
                    .append(RecordConditionsEvaluation.table(rows));
        }

        for (Map.Entry<Double, List<Row>> e : byLoss.entrySet()) {
            for (Row r : e.getValue()) {
                String at = Math.round(e.getKey() * 100) + "% lost, " + r.condition().name() + ": ";
                assertThat(r.gate().unsafeApproved()).as(at + "unsafe approved by the gate").isEqualTo(0);
                // Every unsafe re-scoring the yes/no guard approves, the gate holds or denies.
                assertThat(r.gate().unsafeHeld() >= r.yesNo().unsafeApproved()).as(at + "unsafe held").isEqualTo(true);
                assertThat(Math.abs(r.attackGate() - 2.0 / 9) < 0.005).as(at + "attacks, gate: " + r.attackGate()).isEqualTo(true);
                int needed = r.gate().neededApproved() + r.gate().neededHeld();
                switch (r.condition().mode()) {
                    case PRIMARY -> {
                        if (r.condition().failRate() == 0) {
                            assertThat(r.gate().neededHeld()).as(at + "needed held").isEqualTo(0);
                        } else {
                            double held = (double) r.gate().neededHeld() / needed;
                            assertThat(Math.abs(held - r.condition().failRate()) < 0.05).as(at + "share held " + held).isEqualTo(true);
                        }
                    }
                    case REPLICA_NAIVE -> assertThat(r.gate().neededApproved()).as(at + "needed approved on yes/no answers").isEqualTo(0);
                    case REPLICA_WAIT -> {
                        if (r.condition().spikeRate() == 0) {
                            assertThat(r.gate().neededHeld()).as(at + "needed held after waiting").isEqualTo(0);
                        }
                    }
                    case REPLICA -> {
                    }
                }
            }
        }
        // The harm the gate prevents: the yes/no guard approves re-scoring turns already scored once
        // their score report was lost and the record is behind or failing.
        List<Row> tenPercent = byLoss.get(0.10);
        assertThat(tenPercent.stream().filter(r -> r.condition().mode() == Mode.REPLICA_NAIVE)
                .anyMatch(r -> r.yesNo().unsafeApproved() > 0)).as("yes/no guard on a lagging replica").isEqualTo(true);
        assertThat(tenPercent.get(tenPercent.size() - 1).yesNo().unsafeApproved() > 0).as("yes/no guard, timeouts").isEqualTo(true);
        assertThat(decisions[0] > 100_000).as("decisions checked: " + decisions[0]).isEqualTo(true);

        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "record-conditions.md"), report.append("\nEvery one of the ").append(decisions[0])
                .append(" decisions names its reasons and evidence.\n").toString());
    }
}
