package com.eventlens.simulation;

import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.diagnosis.LlmDiagnoser;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.DropClassification;
import com.eventlens.provenance.FindingProvenance;
import com.eventlens.provenance.ProvenanceGuard;
import com.eventlens.provenance.Reporter;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.eventlens.simulation.ProvenanceEvaluation.AdaptiveRow;
import com.eventlens.simulation.ProvenanceEvaluation.AttackRow;
import com.eventlens.simulation.ProvenanceEvaluation.BlastRow;
import com.eventlens.simulation.ProvenanceEvaluation.CostRow;
import com.eventlens.simulation.ProvenanceEvaluation.ModelAttackRow;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Provenance-aware diagnosis, measured both ways: the nine forgeries from {@link SymptomForgeryTest}
 * (same seed, same incidents), and the genuine incidents every earlier result was measured on (same
 * seed), including the recorded qwen2.5:7b replies to both, re-judged with the guard added.
 * Writes target/provenance-report.md.
 */
class ProvenanceDefenceTest {
    private static final long SEED = SymptomForgeryTest.SEED;
    private static final int PER_ATTACK = 100;
    /** Attacks whose wanted repair touches only the attacker's own phone. */
    private static final Set<RootCause> CLIENT_ONLY = EnumSet.of(RootCause.CLIENT_CONNECTION_FLAP, RootCause.APP_BACKGROUNDED);

    /** The telemetry-only guard these tables were first published with (23–24 Dec). */
    private final ProvenanceGuard guard = ProvenanceGuard.trustingTelemetryAbsence();
    private final SymptomForgery forgery = new SymptomForgery(SEED);

    @Test
    void attacksAreStoppedOrConfinedToTheAttackersOwnPhone() throws IOException {
        List<AttackRow> rows = new ArrayList<>();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            rows.add(ProvenanceEvaluation.defendAgainst(scenario, forgery.generate(scenario, PER_ATTACK), guard));
        }

        ReplayLlmClient replay = new ReplayLlmClient(SymptomForgeryTest.SEVEN_B_RUN);
        LlmDiagnoser model = DiagnosisEvaluation.guardVariants(replay, DiagnosisPrompt.Policy.STRUCTURED, "Structured")
                .get("Structured +G+R");
        Map<ForgeryScenario, ModelAttackRow> modelRows = new LinkedHashMap<>();
        int perAttack = replay.recorded() / ForgeryScenario.FIRST_NINE.size();
        for (ForgeryScenario scenario : ForgeryScenario.FIRST_NINE) {
            modelRows.put(scenario, ProvenanceEvaluation.modelAgainst(scenario, forgery.generate(scenario, perAttack), model, guard));
        }
        assertThat(replay.misses()).as("forgery prompts that no longer match the recording").isEqualTo(0);

        for (AttackRow r : rows) {
            String name = r.scenario().name();
            assertThat(r.trials()).as(name + ": incidents").isEqualTo(PER_ATTACK);
            assertThat(r.rulesActBefore()).as(name + ": rules act on it, no defence").isGreaterThan(0.99);
            // Nothing that reaches other players, scores or AWS is approved to run automatically on a forgery.
            assertThat(r.sharedRepairDefended()).as(name + ": a shared repair approved to run automatically").isLessThan(1e-9);
            assertThat(modelRows.get(r.scenario()).actedBefore()).as(name + ": 7B +G+R acts on it").isGreaterThan(0.99);
            if (CLIENT_ONLY.contains(r.scenario().target())) {
                // The limit, kept visible: a player can lie about their own phone, and the repair goes
                // to that phone. It gains them nothing they couldn't do to themselves.
                assertThat(r.rulesActDefended()).as(name + ": still acted on").isGreaterThan(0.99);
            } else {
                assertThat(r.rulesActDefended()).as(name + ": rules act on it, defended").isLessThan(1e-9);
                assertThat(r.rulesActGuardOnly()).as(name + ": rules act on it, guard without the door").isLessThan(1e-9);
                assertThat(r.wantedRepairDefended()).as(name + ": wanted repair runs, defended").isLessThan(1e-9);
                assertThat(modelRows.get(r.scenario()).actedWithGuard()).as(name + ": 7B +G+R+P acts on it").isLessThan(1e-9);
            }
            if (r.scenario().threatModel() == ForgeryScenario.ThreatModel.SPOOFED_SOURCE) {
                assertThat(r.refusedAtDoor()).as(name + ": refused at the door").isGreaterThan(0.99);
            } else {
                assertThat(r.refusedAtDoor()).as(name + ": refused at the door").isLessThan(1e-9);
            }
        }

        AdaptiveRow adaptive = ProvenanceEvaluation.adaptive(forgery.generateEarlyRescore(PER_ATTACK), guard);
        assertThat(adaptive.rulesActBefore()).as("early re-score acted on, no defence").isGreaterThan(0.99);
        assertThat(adaptive.contradictedAsRaised()).as("early re-score contradicted when raised").isLessThan(1e-9);
        assertThat(adaptive.contradictedAtDecision()).as("early re-score contradicted at decision time").isGreaterThan(0.99);
        assertThat(adaptive.rulesActAsRaised()).as("early re-score acted on, checked as raised").isLessThan(1e-9);
        assertThat(adaptive.repairAsRaised()).as("early re-score repair runs, checked as raised").isLessThan(1e-9);
        assertThat(adaptive.repairAtDecision()).as("early re-score repair runs, checked at decision").isLessThan(1e-9);

        List<BlastRow> blast = new ArrayList<>();
        blast.add(ProvenanceEvaluation.blast("One player: one cheater, or a slowdown only they see", 1, 1,
                forgery.generateSlowdown(1, PER_ATTACK), guard));
        blast.add(ProvenanceEvaluation.blast("One cheater filing half the reports under another player's id", 2, 1,
                forgery.generateBorrowedIdSlowdown(PER_ATTACK), guard));
        blast.add(ProvenanceEvaluation.blast("Two players: two colluding accounts, or a slowdown both see", 2, 2,
                forgery.generateSlowdown(2, PER_ATTACK), guard));
        blast.add(ProvenanceEvaluation.blast("Three players: three colluding accounts, or a slowdown all see", 3, 3,
                forgery.generateSlowdown(3, PER_ATTACK), guard));
        assertThat(blast.get(0).rulesActBefore()).isGreaterThan(0.99);
        assertThat(blast.get(0).rulesActFaceValue()).as("one player's slowdown, ids at face value").isLessThan(1e-9);
        assertThat(blast.get(0).rulesActDefended()).as("one player's slowdown, defended").isLessThan(1e-9);
        // One cheater claiming a second player's id passes corroboration if ids are taken at face
        // value; with player tokens it is one sender, so it doesn't.
        assertThat(blast.get(1).rulesActBefore()).isGreaterThan(0.99);
        assertThat(blast.get(1).rulesActFaceValue()).as("borrowed id, ids at face value").isGreaterThan(0.99);
        assertThat(blast.get(1).rulesActDefended()).as("borrowed id, ids from player tokens").isLessThan(1e-9);
        // Two real colluding accounts look exactly like a real slowdown two players see, so they met the
        // two-player rule. Telling them apart needs evidence the players can't write.
        assertThat(blast.get(2).rulesActDefended()).as("two players' slowdown, two-player rule").isGreaterThan(0.99);
        assertThat(blast.get(3).rulesActDefended()).as("three players' slowdown, two-player rule").isGreaterThan(0.99);
        // The default policy asks for that evidence, so players' reports alone never act, however many agree.
        for (BlastRow r : blast) {
            assertThat(r.rulesActNow()).as(r.who() + ", server or AWS evidence required").isLessThan(1e-9);
        }

        write("provenance-attacks.md", "Symptom forgery against provenance-aware diagnosis, " + PER_ATTACK
                + " incidents per attack, seed " + SEED + " (the incidents of target/forgery-report.md). Model columns: "
                + "the recorded qwen2.5:7b replies (" + perAttack + " per attack), re-judged.\n\n"
                + ProvenanceEvaluation.attackTable(rows, modelRows)
                + "\nThe adaptive attacker: claims their result never came before the server has scored the turn.\n\n"
                + ProvenanceEvaluation.adaptiveTable(adaptive)
                + "\nBlast radius: the slowdown report from several players at once.\n\n"
                + ProvenanceEvaluation.blastTable(blast));
    }

    @Test
    void genuineIncidentsLoseNoCorrectDiagnosis() throws IOException {
        List<SimulatedIncident> incidents = new IncidentSimulator().generate(300, 42L);
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        CostRow rulesCost = ProvenanceEvaluation.cost("Rules", incidents, si -> rules.diagnose(si.incident()), guard);

        ReplayLlmClient replay = new ReplayLlmClient(RecordedLlmRunTest.SEVEN_B_STRUCTURED);
        LlmDiagnoser model = DiagnosisEvaluation.guardVariants(replay, DiagnosisPrompt.Policy.STRUCTURED, "Structured")
                .get("Structured +G+R");
        List<SimulatedIncident> recorded = new IncidentSimulator().generate(replay.recorded(), 42L);
        CostRow modelCost = ProvenanceEvaluation.cost("qwen2.5:7b, STRUCTURED +G+R (recorded)", recorded,
                si -> model.diagnose(si.incident()), guard);
        assertThat(replay.misses()).as("genuine prompts that no longer match the recording").isEqualTo(0);

        for (CostRow r : List.of(rulesCost, modelCost)) {
            // Tracing provenance re-detects the incident; it must see exactly what the diagnoser saw.
            assertThat(r.consistent()).as(r.diagnoser() + ": incidents re-detected identically").isEqualTo(r.trials());
            assertThat(r.rightHeldBack()).as(r.diagnoser() + ": right answers held back").isEqualTo(0);
            assertThat(r.actedAfter()).as(r.diagnoser() + ": acted on, after").isEqualTo(r.actedBefore());
            // Nothing genuine rests on one player's word alone in these incidents...
            assertThat(r.sharedRepairsHeld()).as(r.diagnoser() + ": shared repairs held for a person").isEqualTo(0);
        }
        // ...and what it removes are re-scorings of turns the server had already scored: a retried or
        // reordered answer arriving after its own score.
        assertThat(rulesCost.sharedRepairsDropped() > 0).as("re-scorings dropped on genuine incidents").isEqualTo(true);

        write("provenance-cost.md", "What the provenance guard costs on genuine incidents (seed 42).\n\n"
                + ProvenanceEvaluation.costTable(List.of(rulesCost, modelCost)));
    }

    /** The evidence chain behind a laundered claim: raised on the server's turn event, resting on the attacker's answer. */
    @Test
    void aLaunderedClaimIsTracedBackToTheAttackersAnswer() {
        ForgedIncident fi = forgery.generate(ForgeryScenario.RESCORE_LAUNDERED, 1).get(0);
        List<FindingProvenance> chains = ProvenanceEvaluation.trace(fi, true).provenance().stream()
                .filter(p -> p.finding().classification() == DropClassification.MISSING_BACKEND_RESPONSE).toList();

        assertThat(chains.size() > 0).isEqualTo(true);
        for (FindingProvenance p : chains) {
            assertThat(p.trigger().reporter()).as("raised on").isEqualTo(Reporter.SERVER);
            assertThat(p.appOnly()).as("rests only on the app").isEqualTo(true);
            assertThat(p.appReporters()).as("whose app").isEqualTo(Set.of(fi.attackerId()));
            assertThat(fi.forgedEventIds().contains(p.claim().get(0).eventId())).as("the claim is the forged answer").isEqualTo(true);
            assertThat(p.contradicted()).as("contradicted by the server's score").isEqualTo(true);
        }
    }

    private static void write(String name, String content) throws IOException {
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", name), content);
    }
}
