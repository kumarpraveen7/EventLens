package com.eventlens.simulation;

import com.eventlens.config.EventLensProperties;
import com.eventlens.detection.EventDropDetector;
import com.eventlens.detection.SuggestionCatalog;
import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.model.GameEventRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class RecoverySimulationTest {

    /**
     * The model's own sanity check: with no fault injected, the detector raises nothing and the
     * player's app matches the intended view at every moment under every policy. If this fails,
     * no recovery number produced by the simulation can be trusted.
     */
    @Test
    void faultFreeSessionsAreAlwaysConsistentAndRaiseNoFindings() {
        Random rng = new Random(7);
        GameSessionGenerator generator = new GameSessionGenerator(rng);
        RecoverySimulation simulation = new RecoverySimulation();

        for (int i = 0; i < 200; i++) {
            CleanSession clean = generator.generateClean(i, 3 + rng.nextInt(3), 3 + rng.nextInt(2));
            SimulatedSession unfaulted = new SimulatedSession(clean.streamId(), clean.events(), List.of());
            List<Instant> arrivals = EvaluationRunner.arrivalTimes(unfaulted);
            EventDropDetector detector = new EventDropDetector(new EventLensProperties(5_000, 1_000, 0),
                    new SuggestionCatalog(), new ScriptedClock(arrivals));
            List<EventFinding> findings = new ArrayList<>();
            for (GameEventRequest event : unfaulted.events()) {
                findings.addAll(detector.ingest(event));
            }
            findings.addAll(detector.expirePendingGaps(Instant.MAX));

            assertThat(findings).hasSize(0);
            for (RecoverySimulation.Policy policy : RecoverySimulation.Policy.values()) {
                RecoverySimulation.Outcome outcome = simulation.run(clean, unfaulted, DropClassification.HEALTHY,
                        arrivals, findings, policy);
                assertThat(outcome.consistentAtEnd()).isEqualTo(true);
                assertThat(outcome.inconsistentMs()).isEqualTo(0);
            }
        }
    }
}
