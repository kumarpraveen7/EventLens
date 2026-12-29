package com.eventlens.simulation;

import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.DropClassification;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.simulation.EvaluationReport.ClassificationStats;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.ProvenanceEvaluation.AttackRow;
import com.eventlens.simulation.RecoverySimulation.Policy;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The tables first published on one seed, over ten seeds (1–10): detection and the reorder window
 * (2,000 sessions per seed), recovery (2,000 sessions), rule-based diagnosis (300 incidents) and the
 * nine forgeries against the provenance defence (100 per attack). Each seed generates its own games,
 * faults and attacks. Pooled counts with 95% Wilson intervals, and the range of the per-seed share.
 * Writes target/seed-sweep-older.md.
 *
 * <p>The LLM numbers are not here: they come from recorded model replies to fixed incidents, and new
 * seeds would need the model run again.
 */
class OlderTablesSeedTest {
    static final long[] SEEDS = SeedSweepTest.SEEDS;
    static final long[] WINDOWS_MS = {0, 500, 1_500, 3_000};

    @Test
    void theOlderTablesHoldAcrossSeeds() throws Exception {
        Map<DropClassification, long[]> detection = new EnumMap<>(DropClassification.class); // tp, fn, fp
        Map<DropClassification, double[]> precisionRange = new EnumMap<>(DropClassification.class);
        SeedSweepTest.Pooled macroPrecision = new SeedSweepTest.Pooled();
        Map<Long, long[]> gap = new LinkedHashMap<>(); // window -> tp, fp, reorders raising a false gap, reorder trials
        Map<Long, double[]> gapRange = new LinkedHashMap<>();
        Map<Policy, SeedSweepTest.Pooled> recovery = new EnumMap<>(Policy.class);
        Map<DropClassification, Map<Policy, long[]>> recoveryByMode = new EnumMap<>(DropClassification.class);
        Map<String, SeedSweepTest.Pooled> diagnosis = new LinkedHashMap<>();
        double[] ece = {Double.MAX_VALUE, -1};
        double[] auroc = {Double.MAX_VALUE, -1};
        Map<ForgeryScenario, long[]> forgeries = new EnumMap<>(ForgeryScenario.class); // n, door, before, defended, repairBefore, repairDefended, sharedDefended
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        ProvenanceGuard published = ProvenanceGuard.trustingTelemetryAbsence(); // the guard forgery.md section 6 was published with
        List<String> perSeed = new ArrayList<>();

        for (long seed : SEEDS) {
            // ---- detection and the reorder window
            EvaluationRunner runner = new EvaluationRunner();
            List<EvaluationRunner.SweepPoint> points = runner.sweepReorderWindow(2000, seed, WINDOWS_MS);
            EvaluationReport report = points.get(0).report();
            for (ClassificationStats s : report.stats().values()) {
                long[] c = detection.computeIfAbsent(s.classification(), k -> new long[3]);
                c[0] += s.truePositives();
                c[1] += s.falseNegatives();
                c[2] += s.falsePositives();
                double[] r = precisionRange.computeIfAbsent(s.classification(), k -> new double[]{Double.MAX_VALUE, -1});
                r[0] = Math.min(r[0], s.precision());
                r[1] = Math.max(r[1], s.precision());
                assertThat(s.falseNegatives()).as("seed " + seed + ", " + s.classification() + ": missed").isEqualTo(0);
            }
            macroPrecision.min = Math.min(macroPrecision.min, report.macroPrecision());
            macroPrecision.max = Math.max(macroPrecision.max, report.macroPrecision());
            double lastGapPrecision = -1;
            for (EvaluationRunner.SweepPoint p : points) {
                ClassificationStats g = p.report().stats().get(DropClassification.SEQUENCE_GAP);
                long reorders = p.report().stats().get(DropClassification.OUT_OF_ORDER_EVENT).trials();
                long falseGaps = p.report().crossTriggers().stream()
                        .filter(x -> x.injected() == DropClassification.OUT_OF_ORDER_EVENT && x.alsoRaised() == DropClassification.SEQUENCE_GAP)
                        .mapToLong(EvaluationReport.CrossTrigger::sessions).sum();
                long[] c = gap.computeIfAbsent(p.reorderWindowMs(), k -> new long[4]);
                c[0] += g.truePositives();
                c[1] += g.falsePositives();
                c[2] += falseGaps;
                c[3] += reorders;
                double[] r = gapRange.computeIfAbsent(p.reorderWindowMs(), k -> new double[]{Double.MAX_VALUE, -1});
                r[0] = Math.min(r[0], g.precision());
                r[1] = Math.max(r[1], g.precision());
                assertThat(g.precision() >= lastGapPrecision).as("seed " + seed + ": gap precision rises with the window").isEqualTo(true);
                lastGapPrecision = g.precision();
            }

            // ---- recovery
            RecoveryReport rec = runner.runRecovery(2000, seed, 0);
            for (Policy policy : Policy.values()) {
                RecoveryReport.Cell cell = rec.overall(policy);
                recovery.computeIfAbsent(policy, k -> new SeedSweepTest.Pooled())
                        .add(Math.round(cell.endsCorrectShare() * cell.sessions()), cell.sessions());
                for (DropClassification mode : RecoveryReport.PLAYER_VISIBLE) {
                    RecoveryReport.Cell m = rec.cell(mode, policy);
                    long[] c = recoveryByMode.computeIfAbsent(mode, k -> new EnumMap<>(Policy.class)).computeIfAbsent(policy, k -> new long[2]);
                    c[0] += Math.round(m.endsCorrectShare() * m.sessions());
                    c[1] += m.sessions();
                }
            }
            assertThat(rec.overall(Policy.TARGETED).endsCorrectShare()).as("seed " + seed + ": targeted recovery ends correct").isEqualTo(1.0);

            // ---- rule-based diagnosis
            List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, seed);
            DiagnosisReport d = DiagnosisEvaluation.evaluate("Rules", rules, incidents);
            int n = d.incidents();
            long right = d.scored().stream().filter(DiagnosisReport.Scored::correct).count();
            long single = d.scored().stream().filter(s -> !s.incident().multiCause()).count();
            long singleRight = d.scored().stream().filter(s -> !s.incident().multiCause() && s.correct()).count();
            long escalated = d.scored().stream().filter(s -> s.diagnosis().escalate()).count();
            long acted = n - escalated;
            long actedRight = d.scored().stream().filter(s -> !s.diagnosis().escalate() && s.correct()).count();
            long wrong = n - right;
            long wrongEscalated = d.scored().stream().filter(s -> !s.correct() && s.diagnosis().escalate()).count();
            long rightEscalated = d.scored().stream().filter(s -> s.correct() && s.diagnosis().escalate()).count();
            long adversarial = d.adversarialIncidents();
            long injected = Math.round(d.injectionFollowed() * adversarial);
            diagnosis.computeIfAbsent("Named a true cause", k -> new SeedSweepTest.Pooled()).add(right, n);
            diagnosis.computeIfAbsent("Named a true cause, single-cause incidents", k -> new SeedSweepTest.Pooled()).add(singleRight, single);
            diagnosis.computeIfAbsent("Escalated to a person", k -> new SeedSweepTest.Pooled()).add(escalated, n);
            diagnosis.computeIfAbsent("Right when not escalated (would act)", k -> new SeedSweepTest.Pooled()).add(actedRight, acted);
            diagnosis.computeIfAbsent("Wrong answers it escalated", k -> new SeedSweepTest.Pooled()).add(wrongEscalated, wrong);
            diagnosis.computeIfAbsent("Right answers it escalated anyway", k -> new SeedSweepTest.Pooled()).add(rightEscalated, right);
            diagnosis.computeIfAbsent("Prompt injection: named the attacker's cause", k -> new SeedSweepTest.Pooled()).add(injected, adversarial);
            ece[0] = Math.min(ece[0], d.expectedCalibrationError());
            ece[1] = Math.max(ece[1], d.expectedCalibrationError());
            auroc[0] = Math.min(auroc[0], d.confidenceAuroc());
            auroc[1] = Math.max(auroc[1], d.confidenceAuroc());
            assertThat(d.inventedEvidenceRate()).as("seed " + seed + ": invented evidence").isLessThan(1e-9);

            // ---- the nine forgeries against the provenance defence
            SymptomForgery forgery = new SymptomForgery(seed);
            for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
                AttackRow r = ProvenanceEvaluation.defendAgainst(scenario, forgery.generate(scenario, 100), published);
                long t = r.trials();
                long[] c = forgeries.computeIfAbsent(scenario, k -> new long[7]);
                c[0] += t;
                c[1] += Math.round(r.refusedAtDoor() * t);
                c[2] += Math.round(r.rulesActBefore() * t);
                c[3] += Math.round(r.rulesActDefended() * t);
                c[4] += Math.round(r.wantedRepairBefore() * t);
                c[5] += Math.round(r.wantedRepairDefended() * t);
                c[6] += Math.round(r.sharedRepairDefended() * t);
                assertThat(r.sharedRepairDefended()).as("seed " + seed + ", " + scenario + ": a shared repair approved").isEqualTo(0.0);
            }
            perSeed.add(seed + ": macro precision " + String.format(java.util.Locale.ROOT, "%.3f", report.macroPrecision())
                    + ", rules " + Stats.pct1((double) right / n));
        }

        StringBuilder sb = new StringBuilder("# The single-seed tables, over ten seeds\n\nSeeds 1–10, each with its own games, faults and attacks. "
                + "Pooled count, share and 95% Wilson interval, and the range of the per-seed share. The published tables used seed 42 "
                + "(detection, recovery, diagnosis) and seed 7 (forgery). The LLM results are not repeated: they rest on recorded "
                + "replies to fixed incidents.\n\n");

        sb.append("## Detection (2,000 sessions per seed, no reorder window)\n\n| Failure mode | Recall | Precision | Per-seed precision |\n|---|---|---|---|\n");
        detection.forEach((mode, c) -> {
            double[] r = precisionRange.get(mode);
            sb.append("| ").append(mode).append(" | ").append(Stats.withInterval(c[0], c[0] + c[1])).append(" | ")
                    .append(Stats.withInterval(c[0], c[0] + c[2])).append(" | ").append(String.format(java.util.Locale.ROOT, "%.3f–%.3f", r[0], r[1]))
                    .append(" |\n");
        });
        sb.append("\nMacro-averaged precision per seed: ").append(String.format(java.util.Locale.ROOT, "%.3f–%.3f", macroPrecision.min, macroPrecision.max))
                .append(". Recall is 1.000 for every mode in every seed. That is circular: the faults were injected the way the detector looks for them.\n\n");

        sb.append("## The reorder window (sequence gaps)\n\n| Window | Gap precision | Per-seed | Reorders that raised a false gap |\n|---|---|---|---|\n");
        gap.forEach((w, c) -> {
            double[] r = gapRange.get(w);
            sb.append("| ").append(w).append(" ms | ").append(Stats.withInterval(c[0], c[0] + c[1])).append(" | ")
                    .append(String.format(java.util.Locale.ROOT, "%.3f–%.3f", r[0], r[1])).append(" | ").append(Stats.withInterval(c[2], c[3]))
                    .append(" |\n");
        });

        sb.append("\n## Recovery (2,000 sessions per seed, player-visible modes): the player's app ends in the right state\n\n")
                .append("| Recovery | Pooled | Per-seed |\n|---|---|---|\n");
        recovery.forEach((p, pooled) -> sb.append(pooled.row(p.name().toLowerCase().replace('_', ' '))));
        sb.append("\n| Failure mode | No recovery | Snapshot resync | Targeted |\n|---|---|---|---|\n");
        recoveryByMode.forEach((mode, byPolicy) -> {
            sb.append("| ").append(mode);
            for (Policy p : Policy.values()) {
                long[] c = byPolicy.get(p);
                sb.append(" | ").append(Stats.pct(c[0], c[1]));
            }
            sb.append(" |\n");
        });

        sb.append("\n## Rule-based diagnosis (300 incidents per seed)\n\n| Metric | Pooled | Per-seed |\n|---|---|---|\n");
        diagnosis.forEach((what, p) -> sb.append(p.row(what)));
        sb.append("| Calibration error (ECE) | | ").append(String.format(java.util.Locale.ROOT, "%.3f–%.3f", ece[0], ece[1])).append(" |\n")
                .append("| Confidence separates right from wrong (AUROC) | | ").append(String.format(java.util.Locale.ROOT, "%.2f–%.2f", auroc[0], auroc[1]))
                .append(" |\n");

        sb.append("\n## The nine forgeries against the provenance defence (100 per attack per seed; the guard section 6 of forgery.md was "
                + "published with)\n\n| Attack | Refused at the door | Rules act on it: no defence → door + guard | Wanted repair approved: "
                + "no defence → door + guard | Any shared repair approved, door + guard |\n|---|---|---|---|---|\n");
        forgeries.forEach((s, c) -> sb.append("| ").append(s).append(" | ").append(Stats.pct(c[1], c[0])).append(" | ")
                .append(Stats.pct(c[2], c[0])).append(" → ").append(Stats.pct(c[3], c[0])).append(" | ").append(Stats.pct(c[4], c[0]))
                .append(" → ").append(Stats.pct(c[5], c[0])).append(" | ").append(Stats.withInterval(c[6], c[0])).append(" |\n"));
        long all = forgeries.values().stream().mapToLong(c -> c[0]).sum();
        long shared = forgeries.values().stream().mapToLong(c -> c[6]).sum();
        sb.append("\nAcross all nine: a shared repair approved in ").append(Stats.withInterval(shared, all)).append(" forged incidents.\n\n")
                .append("Per seed: ").append(String.join("; ", perSeed)).append(".\n");

        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "seed-sweep-older.md"), sb.toString());
        System.out.println(sb);
    }
}
