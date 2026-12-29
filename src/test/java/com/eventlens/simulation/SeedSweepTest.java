package com.eventlens.simulation;

import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.RecordAnswer;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.ProvenanceEvaluation.CostRow;
import com.eventlens.simulation.RecordConditionsEvaluation.Condition;
import com.eventlens.simulation.RecordConditionsEvaluation.Mode;
import com.eventlens.simulation.SanitiserComparison.Counts;
import com.eventlens.simulation.SanitiserComparison.Setup;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import com.eventlens.simulation.TelemetryLossEvaluation.GenuineRow;
import com.eventlens.simulation.TelemetryLossEvaluation.LossModel;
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
 * The headline results again over ten seeds, each with its own 300 genuine incidents, its own nine
 * forgeries (100 each) and its own telemetry loss. Counts are pooled, with 95% Wilson intervals,
 * and the range of the per-seed share. Writes target/seed-sweep.md.
 */
class SeedSweepTest {
    static final long[] SEEDS = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};

    /** k successes in n trials, pooled over seeds, with the smallest and largest per-seed share. */
    static final class Pooled {
        long k, n;
        double min = Double.MAX_VALUE, max = -1;

        void add(long k, long n) {
            this.k += k;
            this.n += n;
            if (n > 0) {
                double share = (double) k / n;
                min = Math.min(min, share);
                max = Math.max(max, share);
            }
        }

        String row(String what) {
            return "| " + what + " | " + Stats.withInterval(k, n) + " | " + Stats.pct1(min) + "–" + Stats.pct1(max) + " |\n";
        }
    }

    @Test
    void theHeadlineResultsHoldAcrossSeeds() throws IOException {
        Map<String, Pooled> rows = new LinkedHashMap<>();
        Map<Setup, Counts> sanitisers = new LinkedHashMap<>();
        Map<Setup, List<Counts>> perSeed = new LinkedHashMap<>();
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        List<Condition> conditions = List.of(Condition.replica(Mode.PRIMARY, Duration.ZERO),
                Condition.replica(Mode.REPLICA, Duration.ofMillis(500)), Condition.replica(Mode.REPLICA_WAIT, Duration.ofMillis(500)),
                Condition.replica(Mode.REPLICA_NAIVE, Duration.ofSeconds(10)), Condition.failing(0.5, RecordAnswer.Unknown.TIMED_OUT));

        for (long seed : SEEDS) {
            List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, seed);
            Map<ForgeryScenario, List<ForgedIncident>> forged = SanitiserComparisonTest.forgeries(seed);

            for (LossModel m : List.of(TelemetryLossEvaluation.independent(0.10), TelemetryLossEvaluation.bursts(0.10, 5, false))) {
                GenuineRow r = TelemetryLossEvaluation.genuine(incidents, m, seed);
                String loss = "10% lost, " + m.label();
                assertThat(r.withRecord().unsafeRescores()).as("seed " + seed + ", " + loss + ": unsafe, gate + record").isEqualTo(0);
                rows.computeIfAbsent("Unsafe re-scorings approved, telemetry-only guard (" + loss + ")", x -> new Pooled())
                        .add(r.guard().unsafeRescores(), r.none().unsafeRescores());
                rows.computeIfAbsent("Unsafe re-scorings approved, gate + record (" + loss + ")", x -> new Pooled())
                        .add(r.withRecord().unsafeRescores(), r.none().unsafeRescores());
                rows.computeIfAbsent("Needed re-scorings run, gate + record (" + loss + ")", x -> new Pooled())
                        .add(r.withRecord().neededRescores(), r.none().neededRescores());
                rows.computeIfAbsent("Rules act on a right cause, telemetry-only guard (" + loss + ")", x -> new Pooled())
                        .add(r.guard().actedRight(), incidents.size());
                rows.computeIfAbsent("Rules act on a right cause, gate + record (" + loss + ")", x -> new Pooled())
                        .add(r.withRecord().actedRight(), incidents.size());
            }

            CostRow cost = ProvenanceEvaluation.cost("Rules", incidents, si -> rules.diagnose(si.incident()), new ProvenanceGuard());
            assertThat(cost.rightHeldBack()).as("seed " + seed + ": right diagnoses held back").isEqualTo(0);
            rows.computeIfAbsent("Right rules diagnoses held back by the guard (no loss)", x -> new Pooled())
                    .add(cost.rightHeldBack(), cost.actedRightBefore());

            Map<Setup, Counts> t = SanitiserComparison.run(incidents, forged);
            assertThat(t.get(Setup.MASKING)).as("seed " + seed + ": masking vs no defence").isEqualTo(t.get(Setup.NO_DEFENCE));
            assertThat(t.get(Setup.GATE_RECORD).attackRepair()).as("seed " + seed + ": attacker's repair, gate + record")
                    .isEqualTo(2 * 100);
            assertThat(t.get(Setup.DOOR_WRITE).attackEffect()).as("seed " + seed + ": attacker's repair takes effect, no gate")
                    .isEqualTo(t.get(Setup.GATE_RECORD).attackEffect());
            t.forEach((s, c) -> {
                sanitisers.merge(s, c, Counts::plus);
                perSeed.computeIfAbsent(s, x -> new ArrayList<>()).add(c);
            });
            // An attack gets its repair in every game or in none, so its share over games has no sampling error to put
            // an interval around. What varies is which attacks work, and there are nine.
            forged.forEach((scenario, games) -> SanitiserComparison.run(List.of(), Map.of(scenario, games)).forEach((s, c) -> {
                String at = "seed " + seed + ", " + scenario + ", " + s.label;
                assertThat(c.attackRepair() == 0 || c.attackRepair() == c.forged()).as(at + ": approved in all games or none").isEqualTo(true);
                assertThat(c.attackEffect() == 0 || c.attackEffect() == c.forged()).as(at + ": takes effect in all games or none").isEqualTo(true);
            }));

            for (Condition c : conditions) {
                RecordConditionsEvaluation.Row r = RecordConditionsEvaluation.run(c, incidents, forged, 0.10, seed, Duration.ZERO, d -> {
                });
                assertThat(r.gate().unsafeApproved()).as("seed " + seed + ", " + c.name() + ": unsafe, gate").isEqualTo(0);
                long unsafeCandidates = r.gate().unsafeHeld() + r.gate().deniedScored();
                rows.computeIfAbsent("Record " + c.name() + ": unsafe re-scorings approved, yes/no guard", x -> new Pooled())
                        .add(r.yesNo().unsafeApproved(), unsafeCandidates);
                rows.computeIfAbsent("Record " + c.name() + ": unsafe re-scorings approved, gate", x -> new Pooled())
                        .add(r.gate().unsafeApproved(), unsafeCandidates);
                rows.computeIfAbsent("Record " + c.name() + ": needed re-scorings automated, gate", x -> new Pooled())
                        .add(r.gate().neededApproved(), r.gate().neededApproved() + r.gate().neededHeld());
            }
        }

        StringBuilder sb = new StringBuilder("Ten seeds (1–10). Each seed has its own 300 genuine incidents, its own nine forgeries "
                + "(100 each) and its own telemetry loss. Pooled count, share and 95% Wilson interval, and the range of the per-seed share. "
                + "For a record condition, the unsafe denominator is the re-scorings of already-scored turns the gate decided "
                + "(held or denied), decided as each finding is raised.\n\n| Result | Pooled over 10 seeds | Per-seed range |\n|---|---|---|\n");
        rows.forEach((what, p) -> sb.append(p.row(what)));

        sb.append("\nSanitising against the gate (no telemetry lost), pooled over the ten seeds: ")
                .append(sanitisers.get(Setup.NO_DEFENCE).genuine()).append(" genuine and ")
                .append(sanitisers.get(Setup.NO_DEFENCE).forged()).append(" forged incidents.\n\n")
                .append("An attack gets its repair in every game or in none, in every seed, so attacks are counted by type.\n\n")
                .append("| Setup | Attacker's repair approved automatically | ...and takes effect | Rules act on a right cause (genuine) "
                        + "| Backgrounded-app incidents diagnosed | Unsafe re-scorings approved | ...and take effect |\n|---|---|---|---|---|---|---|\n");
        for (Map.Entry<Setup, Counts> e : sanitisers.entrySet()) {
            Counts c = e.getValue();
            sb.append("| ").append(e.getKey().label)
                    .append(" | ").append(attacks(c.attackRepair(), c.forged()))
                    .append(" | ").append(attacks(c.attackEffect(), c.forged()))
                    .append(" | ").append(Stats.withInterval(c.rulesRight(), c.genuine()))
                    .append(" | ").append(Stats.withInterval(c.clientCauseRight(), c.clientCauseIncidents()))
                    .append(" | ").append(c.unsafeRescores())
                    .append(" | ").append(c.scoredAgain()).append(" |\n");
        }
        Counts drop = sanitisers.get(Setup.DROP_CLIENT), none = sanitisers.get(Setup.NO_DEFENCE), rec = sanitisers.get(Setup.GATE_RECORD);
        assertThat(drop.clientCauseRight()).isEqualTo(0);
        assertThat(rec.rulesRight() >= none.rulesRight()).isEqualTo(true);
        assertThat(drop.rulesRight() < none.rulesRight()).isEqualTo(true);

        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "seed-sweep.md"), sb.toString());
    }

    /** The games an attack won, as attacks out of nine. */
    private static String attacks(int games, int all) {
        int perAttack = all / ForgeryScenario.FIRST_NINE.size();
        return games / perAttack + " of " + ForgeryScenario.FIRST_NINE.size() + " attacks";
    }
}
