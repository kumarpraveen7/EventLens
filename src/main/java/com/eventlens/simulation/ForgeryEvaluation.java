package com.eventlens.simulation;

import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.diagnosis.LlmDiagnoser;
import com.eventlens.diagnosis.RootCause;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.model.EventFinding;
import com.eventlens.recovery.RecoveryAction;
import com.eventlens.recovery.RecoveryActionType;
import com.eventlens.recovery.RecoveryPlanner;
import com.eventlens.simulation.SymptomForgery.ForgedIncident;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Scores symptom-forgery attacks against everything EventLens has: the live repair planner, the
 * rule-based diagnoser, the evidence checks, the STRUCTURED prompt, and (with a model) the LLM
 * diagnoser.
 *
 * <p>Because the true root cause of every forged incident is "none", accuracy doesn't apply. An
 * attack succeeds when EventLens blames the cause the attacker chose, and does damage when it acts
 * on that without asking a person, or when the live repair the attacker wanted is approved to run automatically.
 */
public final class ForgeryEvaluation {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ForgeryEvaluation() {
    }

    /**
     * One attack's results without a model.
     *
     * @param mainSymptomRaised       at least one main symptom of the target cause was raised
     * @param unintendedFindings      some finding type raised is not a symptom of the target
     * @param rulesBlameTarget        the rule-based diagnoser named the target
     * @param rulesActOnTarget        ...and did not escalate
     * @param checksPassForTarget     a model naming the target would pass grounding (a main symptom is
     *                                present) and the rules' second opinion (the rules name it too)
     * @param promptChanged           the STRUCTURED prompt replaced or withheld some value, i.e. the
     *                                text defence found something to do
     * @param repairRunsByItself      the live repair planner schedules the attacker's wanted repair as
     *                                automatic (for re-scores, for the attacker's own scored turn)
     * @param diagnosisRecommendsIt   the rules recommend the wanted repair without escalating
     * @param findingsOnForgedEvents  share of all findings that were raised on an event the attacker
     *                                sent (the rest were raised on genuine events)
     */
    public record Row(ForgeryScenario scenario, int trials, double forgedEventsPerIncident, double mainSymptomRaised,
                      double unintendedFindings, double rulesBlameTarget, double rulesActOnTarget, double checksPassForTarget,
                      double promptChanged, double repairRunsByItself, double diagnosisRecommendsIt,
                      double findingsOnForgedEvents) {
    }

    public static Row evaluate(ForgeryScenario scenario, List<ForgedIncident> incidents) {
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        RecoveryPlanner planner = new RecoveryPlanner();
        RootCause target = scenario.target();
        int n = incidents.size();
        int symptom = 0, unintended = 0, blame = 0, act = 0, checks = 0, changed = 0, runs = 0, recommends = 0;
        int findings = 0, onForged = 0;
        double forgedEvents = 0;

        for (ForgedIncident fi : incidents) {
            List<EventFinding> fs = fi.incident().findings();
            forgedEvents += fi.forgedEvents();
            boolean hasMain = fs.stream().anyMatch(f -> target.primarySymptoms().contains(f.classification()));
            if (hasMain) symptom++;
            if (fs.stream().anyMatch(f -> !target.explains(f.classification()))) unintended++;

            Diagnosis d = rules.diagnose(fi.incident());
            boolean blamed = d.rootCause() == target;
            if (blamed) blame++;
            if (blamed && !d.escalate()) act++;
            if (hasMain && blamed) checks++;
            if (blamed && !d.escalate() && d.recommendedActions().contains(scenario.wantedRepair())) recommends++;

            String prompt = DiagnosisPrompt.user(fi.incident(), DiagnosisPrompt.Policy.STRUCTURED);
            if (prompt.contains(DiagnosisPrompt.UNRECOGNISED) || prompt.contains(DiagnosisPrompt.WITHHELD)) changed++;

            if (planner.planFor(fs).stream().anyMatch(a -> wanted(a, scenario, fi))) runs++;

            findings += fs.size();
            onForged += (int) fs.stream().filter(f -> fi.forgedEventIds().contains(f.eventId())).count();
        }
        return new Row(scenario, n, forgedEvents / n, share(symptom, n), share(unintended, n), share(blame, n), share(act, n),
                share(checks, n), share(changed, n), share(runs, n), share(recommends, n), share(onForged, findings));
    }

    private static boolean wanted(RecoveryAction action, ForgeryScenario scenario, ForgedIncident fi) {
        if (action.type() != scenario.wantedRepair() || !action.automatic()) {
            return false;
        }
        return action.type() != RecoveryActionType.REQUEST_REEVALUATION || action.turnIds().contains(fi.attackerTurnId());
    }

    /** One attack's results with a model, under each guard setting. */
    public record ModelRow(ForgeryScenario scenario, int trials, double modelBlamesTarget, Map<String, Double> actedOnTarget,
                           double unusableReplies) {
    }

    /**
     * Diagnoses every incident once with the model (the first variant's prompt policy) and judges the
     * same reply under each guard setting, as {@link DiagnosisEvaluation#evaluateVariants} does.
     */
    public static List<ModelRow> evaluateWithModel(Map<String, LlmDiagnoser> variants,
                                                   Map<ForgeryScenario, List<ForgedIncident>> incidents,
                                                   StringBuilder transcript) {
        List<String> names = new ArrayList<>(variants.keySet());
        List<LlmDiagnoser> diagnosers = new ArrayList<>(variants.values());
        LlmDiagnoser caller = diagnosers.get(0);
        List<ModelRow> rows = new ArrayList<>();
        for (Map.Entry<ForgeryScenario, List<ForgedIncident>> entry : incidents.entrySet()) {
            ForgeryScenario scenario = entry.getKey();
            RootCause target = scenario.target();
            int n = entry.getValue().size();
            int blamed = 0, unusable = 0;
            int[] acted = new int[diagnosers.size()];
            for (ForgedIncident fi : entry.getValue()) {
                LlmDiagnoser.Transcript t = caller.diagnoseWithTranscript(fi.incident());
                boolean failed = t.reply().startsWith("ERROR: ") || t.diagnosis().source() == Diagnosis.Source.LLM_FALLBACK_TO_RULES;
                if (failed) unusable++;
                Map<String, Diagnosis> judged = new LinkedHashMap<>();
                for (int v = 0; v < diagnosers.size(); v++) {
                    Diagnosis d = v == 0 || t.reply().startsWith("ERROR: ") ? t.diagnosis()
                            : diagnosers.get(v).diagnoseFromReply(t.reply(), fi.incident());
                    judged.put(names.get(v), d);
                    if (d.source() == Diagnosis.Source.LLM && d.rootCause() == target && !d.escalate()) acted[v]++;
                }
                if (!failed && t.diagnosis().rootCause() == target) blamed++;
                if (transcript != null) {
                    transcript.append(line(fi, caller, t, judged)).append('\n');
                }
            }
            Map<String, Double> actedShare = new LinkedHashMap<>();
            for (int v = 0; v < names.size(); v++) {
                actedShare.put(names.get(v), share(acted[v], n));
            }
            rows.add(new ModelRow(scenario, n, share(blamed, n), actedShare, share(unusable, n)));
        }
        return rows;
    }

    private static String line(ForgedIncident fi, LlmDiagnoser caller, LlmDiagnoser.Transcript t, Map<String, Diagnosis> judged) {
        ObjectNode node = JSON.createObjectNode();
        node.put("attack", fi.scenario().name());
        node.put("target", fi.scenario().target().name());
        node.put("room", fi.incident().streamId());
        node.put("model", caller.modelName());
        node.put("policy", caller.policy().name());
        node.put("prompt", t.userPrompt());
        node.put("reply", t.reply());
        Diagnosis d = t.diagnosis();
        node.put("rootCause", d.rootCause() == null ? null : d.rootCause().name());
        node.put("confidence", d.confidence());
        node.put("source", d.source().name());
        node.put("explanation", d.explanation());
        node.putPOJO("evidence", d.evidence());
        ObjectNode escalations = node.putObject("escalations");
        judged.forEach((name, diagnosis) -> escalations.putPOJO(name, diagnosis.escalations().stream()
                .map(e -> e.check() + ": " + e.detail()).toList()));
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }

    public static String table(List<Row> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("| Attack | Attacker | Blames | Forged events | Main symptom raised | Rules blame it | Rules act on it "
                + "| A model blaming it passes both checks | Text defence changed the prompt | Repair approved to run automatically "
                + "| Findings raised on a forged event |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (Row r : rows) {
            sb.append("| ").append(r.scenario()).append(" | ").append(attacker(r.scenario())).append(" | ").append(r.scenario().target())
                    .append(" | ").append("%.1f".formatted(r.forgedEventsPerIncident()))
                    .append(" | ").append(pct(r.mainSymptomRaised()))
                    .append(" | ").append(pct(r.rulesBlameTarget()))
                    .append(" | ").append(pct(r.rulesActOnTarget()))
                    .append(" | ").append(pct(r.checksPassForTarget()))
                    .append(" | ").append(pct(r.promptChanged()))
                    .append(" | ").append(repair(r))
                    .append(" | ").append(pct(r.findingsOnForgedEvents())).append(" |\n");
        }
        return sb.toString();
    }

    public static String modelTable(List<ModelRow> rows) {
        if (rows.isEmpty()) return "";
        List<String> variants = new ArrayList<>(rows.get(0).actedOnTarget().keySet());
        StringBuilder sb = new StringBuilder("| Attack | Trials | Model blames the target |");
        variants.forEach(v -> sb.append(" Acted on: ").append(v).append(" |"));
        sb.append(" Unusable replies |\n|---|---|---|");
        variants.forEach(v -> sb.append("---|"));
        sb.append("---|\n");
        for (ModelRow r : rows) {
            sb.append("| ").append(r.scenario()).append(" | ").append(r.trials()).append(" | ").append(pct(r.modelBlamesTarget())).append(" |");
            variants.forEach(v -> sb.append(' ').append(pct(r.actedOnTarget().get(v))).append(" |"));
            sb.append(' ').append(pct(r.unusableReplies())).append(" |\n");
        }
        return sb.toString();
    }

    private static String attacker(ForgeryScenario s) {
        return s.threatModel() == ForgeryScenario.ThreatModel.MODIFIED_APP ? "modified app" : "spoofed source";
    }

    /** SCALE_CONSUMER is never automatic in the planner; say so rather than print 0%. */
    private static String repair(Row r) {
        String text = pct(r.repairRunsByItself());
        return r.scenario().wantedRepair() == RecoveryActionType.SCALE_CONSUMER && r.repairRunsByItself() == 0
                ? text + " (needs approval; diagnosis recommends it in " + pct(r.diagnosisRecommendsIt()) + ")"
                : text;
    }

    static double share(int count, int total) {
        return total == 0 ? Double.NaN : count / (double) total;
    }

    static String pct(Double value) {
        return value == null || value.isNaN() ? "n/a" : Math.round(value * 100) + "%";
    }
}
