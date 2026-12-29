package com.eventlens.simulation;

import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.LayerComparison.Attacked;
import com.eventlens.simulation.LayerComparison.Genuine;
import com.eventlens.simulation.LayerComparison.Layers;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the door and a conditional write stop without the gate, over the ten seeds of
 * {@link SeedSweepTest}, and what only the gate stops (docs/evidence-gate.md §6.8).
 * Writes target/layer-comparison.md.
 */
class LayerComparisonTest {
    /** Lies about the attacker's own phone: every set of layers lets them through, because the repair stops at that phone. */
    private static final Set<ForgeryScenario> OWN_PHONE = EnumSet.of(ForgeryScenario.FAKE_CONNECTION_FLAP, ForgeryScenario.FAKE_BACKGROUNDING);
    /** Attacks that name a turn which rightly has no score. */
    private static final Set<ForgeryScenario> FAKE_SCORE = EnumSet.of(ForgeryScenario.SCORE_INVENTED_TURN, ForgeryScenario.SCORE_FORFEITED_TURN);

    @Test
    void theGateStopsWhatSenderChecksAndAConditionalWriteLetThrough() throws IOException {
        Map<ForgeryScenario, Map<Layers, Attacked>> attacks = new LinkedHashMap<>();
        Map<Layers, Genuine> noLoss = new EnumMap<>(Layers.class);
        Map<Layers, Genuine> tenPercentLost = new EnumMap<>(Layers.class);
        for (long seed : SeedSweepTest.SEEDS) {
            SymptomForgery forgery = new SymptomForgery(seed);
            for (ForgeryScenario scenario : ForgeryScenario.values()) {
                List<ForgedIncident> incidents = forgery.generate(scenario, 100);
                assertThat(incidents.size()).as(scenario + ", seed " + seed + ": incidents built").isEqualTo(100);
                for (Layers l : Layers.values()) {
                    Attacked a = LayerComparison.attack(l, scenario, incidents);
                    // An attack works in every game or in none, so shares over games carry no sampling error.
                    assertThat(a.effect() == 0 || a.effect() == a.games()).as(scenario + ", seed " + seed + ", " + l.label + ": " + a).isEqualTo(true);
                    attacks.computeIfAbsent(scenario, k -> new EnumMap<>(Layers.class)).merge(l, a, Attacked::plus);
                }
            }
            List<SimulatedIncident> genuine = new IncidentSimulator().generate(300, seed);
            for (Layers l : Layers.values()) {
                noLoss.merge(l, LayerComparison.genuine(l, genuine, 0, seed), Genuine::plus);
                tenPercentLost.merge(l, LayerComparison.genuine(l, genuine, 0.10, seed), Genuine::plus);
            }
        }

        attacks.forEach((scenario, by) -> {
            assertThat(works(by, Layers.NONE)).as(scenario + ", no defence").isEqualTo(true);
            // With the gate, only the lies about the attacker's own phone get what they asked for.
            assertThat(works(by, Layers.DOOR_GATE_WRITE)).as(scenario + ", gate").isEqualTo(OWN_PHONE.contains(scenario));
            assertThat(by.get(Layers.DOOR_GATE_WRITE).blamed() > 0).as(scenario + ", gate: blamed").isEqualTo(OWN_PHONE.contains(scenario));
        });
        // The first nine attacks don't show that the gate is needed for repairs: the door and the conditional write
        // leave the same two. Only the slowdown, whose repair adds capacity, gets past them.
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            assertThat(works(attacks.get(scenario), Layers.DOOR_WRITE)).as(scenario + ", door + rescoreIfUnscored")
                    .isEqualTo(OWN_PHONE.contains(scenario) || scenario == ForgeryScenario.FAKE_SLOWDOWN);
        }
        for (ForgeryScenario scenario : FAKE_SCORE) {
            assertThat(works(attacks.get(scenario), Layers.DOOR_WRITE)).as(scenario + ": the turn has no score, so the write goes through").isEqualTo(true);
            assertThat(works(attacks.get(scenario), Layers.DOOR_STRICTER_WRITE)).as(scenario + ": the server holds no answer").isEqualTo(false);
        }
        // No write can check whether the consumer is really slow.
        assertThat(works(attacks.get(ForgeryScenario.FAKE_SLOWDOWN), Layers.DOOR_STRICTER_WRITE)).isEqualTo(true);

        for (Map<Layers, Genuine> g : List.of(noLoss, tenPercentLost)) {
            Genuine write = g.get(Layers.DOOR_WRITE), gate = g.get(Layers.DOOR_GATE_WRITE);
            assertThat(gate.done()).as("needed scores given, with the gate").isEqualTo(write.done());
            assertThat(write.scoredTwice()).as("scored twice through rescoreIfUnscored").isEqualTo(0);
            assertThat(gate.scoredTwice()).as("scored twice with the gate").isEqualTo(0);
            assertThat(gate.capacityAdded() >= write.capacityAdded()).as("genuine slowdowns still get capacity with the gate").isEqualTo(true);
        }

        String report = "# What each layer stops by itself\n\nSeeds 1–10, each with 100 games per attack and 300 genuine incidents. An attack counts "
                + "when the effect its author wanted happens, not when a repair is approved. Each attack works in all of its games or in none, "
                + "in every seed. \"Stricter write\": a turn is scored only if it has no score and the server holds an answer for it. Capacity "
                + "counts as added when the diagnosis recommends it without escalating.\n\n## Attacks: the wanted effect happens\n\n"
                + LayerComparison.effectTable(attacks)
                + "\n## Attacks: the rules blame the attacker's cause, and nothing escalates it\n\n"
                + LayerComparison.blameTable(attacks)
                + "\n## Genuine incidents, no telemetry lost\n\n" + LayerComparison.genuineTable(noLoss)
                + "\n## Genuine incidents, 10% of telemetry lost\n\n" + LayerComparison.genuineTable(tenPercentLost);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "layer-comparison.md"), report);
        System.out.println(report);
    }

    private static boolean works(Map<Layers, Attacked> by, Layers l) {
        return by.get(l).effect() > 0;
    }
}
