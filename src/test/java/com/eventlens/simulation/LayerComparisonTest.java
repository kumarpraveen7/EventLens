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
 * What the door, a conditional write and ignoring phones each stop without the gate, over the ten seeds
 * of {@link SeedSweepTest}, and what the gate adds to them (docs/evidence-gate.md §6.8).
 * Writes target/layer-comparison.md.
 */
class LayerComparisonTest {
    /** Lies about the attacker's own phone: every set of layers lets them through, because the repair stops at that phone. */
    private static final Set<ForgeryScenario> OWN_PHONE = EnumSet.of(ForgeryScenario.FAKE_CONNECTION_FLAP, ForgeryScenario.FAKE_BACKGROUNDING);
    /** Attacks that name a turn which rightly has no score. */
    private static final Set<ForgeryScenario> FAKE_SCORE = EnumSet.of(ForgeryScenario.SCORE_INVENTED_TURN, ForgeryScenario.SCORE_FORFEITED_TURN);

    @Test
    void whatReachesOthersNeedsEvidenceFromTheServerOrAws() throws IOException {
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
            Map<Layers, List<Genuine>> bySeed = new EnumMap<>(Layers.class);
            for (Layers l : Layers.values()) {
                bySeed.put(l, List.of(LayerComparison.genuine(l, genuine, 0, seed), LayerComparison.genuine(l, genuine, 0.10, seed)));
                noLoss.merge(l, bySeed.get(l).get(0), Genuine::plus);
                tenPercentLost.merge(l, bySeed.get(l).get(1), Genuine::plus);
            }
            // The gate stops attacks and changes nothing else: with the same record and no gate, every count is the same.
            assertThat(bySeed.get(Layers.DOOR_GATE_WRITE)).as("seed " + seed + ": genuine incidents with and without the gate")
                    .isEqualTo(bySeed.get(Layers.DOOR_RECORD_WRITE));
        }

        attacks.forEach((scenario, by) -> {
            assertThat(works(by, Layers.NONE)).as(scenario + ", no defence").isEqualTo(true);
            // Once what reaches others needs evidence from the server or AWS, only the lies about the attacker's own phone get
            // what they asked for. Ignoring phones asks for it as well as the gate does.
            for (Layers l : List.of(Layers.DOOR_GATE_WRITE, Layers.IGNORE_PHONES, Layers.IGNORE_PHONES_RECORD)) {
                assertThat(works(by, l)).as(scenario + ", " + l.label).isEqualTo(OWN_PHONE.contains(scenario));
                assertThat(by.get(l).blamed() > 0).as(scenario + ", " + l.label + ": blamed").isEqualTo(OWN_PHONE.contains(scenario));
            }
        });
        // The first nine attacks don't show that more than the door and the conditional write is needed for repairs: the
        // same two are left. Only the slowdown, whose repair is to scale up, gets past them.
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
            assertThat(gate.scaledRightly() >= write.scaledRightly()).as("genuine slowdowns still get a scale recommendation with the gate").isEqualTo(true);

            // Ignoring phones does change decisions. With the same record behind both, it acts on more right causes than the
            // gate, and on more wrong ones that affect everyone. Neither changes a repair that was needed.
            Genuine ignoring = g.get(Layers.IGNORE_PHONES_RECORD);
            assertThat(ignoring.done()).as("needed scores given, ignoring phones").isEqualTo(gate.done());
            assertThat(ignoring.scoredTwice()).as("scored twice, ignoring phones").isEqualTo(0);
            assertThat(gate.wrongShared()).as("wrong causes that affect everyone").isLessThan(ignoring.wrongShared());
            assertThat(gate.rightCause()).as("right causes").isLessThan(ignoring.rightCause());
        }

        String report = "# What each layer stops by itself\n\nSeeds 1–10, each with 100 games per attack and 300 genuine incidents. An attack counts "
                + "when the effect its author wanted happens, not when a repair is approved. Each attack works in all of its games or in none, "
                + "in every seed. \"Stricter write\": a turn is scored only if it has no score and the server holds an answer for it. \"Ignore "
                + "phones\": a cause or repair that reaches others is worked out only from what the server and AWS reported. An automatic scale "
                + "recommendation is a diagnosis that recommends scaling and that nothing escalates; the app itself leaves scaling to a person."
                + "\n\n## Attacks: the wanted effect happens\n\n"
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
