package com.eventlens.simulation;

import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.RecordConditionsEvaluation.Condition;
import com.eventlens.simulation.RecordConditionsEvaluation.Mode;
import com.eventlens.simulation.RecordConditionsEvaluation.Row;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How much it matters when the repair is decided, after its finding is raised, with a replica that
 * is behind (docs/evidence-gate.md §6.1). Writes target/decision-delay.md.
 */
class DecisionDelayTest {

    @Test
    void decidingLaterGivesALaggingReplicaTimeButTheGateStaysSafe() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        List<Condition> conditions = List.of(Condition.replica(Mode.REPLICA, Duration.ofMillis(500)),
                Condition.replica(Mode.REPLICA_NAIVE, Duration.ofSeconds(2)), Condition.replica(Mode.REPLICA_NAIVE, Duration.ofSeconds(10)));
        StringBuilder sb = new StringBuilder("300 genuine incidents (seed 42), 10% of telemetry lost independently. Each repair decided "
                + "this long after its finding is raised. Re-scorings counted per turn.\n\n| Record | Decided after | Yes/no guard: unsafe approved "
                + "| Gate: unsafe approved | Gate: needed approved | Gate: needed held |\n|---|---|---|---|---|---|\n");
        for (Condition c : conditions) {
            for (Duration delay : List.of(Duration.ZERO, Duration.ofMillis(250), Duration.ofSeconds(1), Duration.ofSeconds(5))) {
                Row r = RecordConditionsEvaluation.run(c, incidents, Map.of(), 0.10, 42L, delay, d -> {
                });
                assertThat(r.gate().unsafeApproved()).as(c.name() + ", " + delay + ": unsafe, gate").isEqualTo(0);
                sb.append("| ").append(c.name()).append(" | ").append(delay.toMillis()).append(" ms | ").append(r.yesNo().unsafeApproved())
                        .append(" | ").append(r.gate().unsafeApproved()).append(" | ").append(r.gate().neededApproved())
                        .append(" | ").append(r.gate().neededHeld()).append(" |\n");
            }
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "decision-delay.md"), sb.toString());
    }
}
