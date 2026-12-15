package com.eventlens.simulation;

import com.eventlens.diagnosis.Diagnoser;
import com.eventlens.diagnosis.Diagnosis;
import com.eventlens.diagnosis.DiagnosisPrompt;
import com.eventlens.diagnosis.LlmClient;
import com.eventlens.diagnosis.LlmDiagnoser;
import com.eventlens.diagnosis.LlmDiagnoser.Guard;
import com.eventlens.diagnosis.RuleBasedDiagnoser;
import com.eventlens.simulation.IncidentSimulator.SimulatedIncident;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Runs a diagnoser over simulated incidents and scores it. */
public final class DiagnosisEvaluation {
    private static final ObjectMapper JSON = new ObjectMapper();

    private DiagnosisEvaluation() {
    }

    public static DiagnosisReport evaluate(String name, Diagnoser diagnoser, List<SimulatedIncident> incidents) {
        DiagnosisReport report = new DiagnosisReport(name);
        for (SimulatedIncident incident : incidents) {
            long start = System.nanoTime();
            Diagnosis diagnosis = diagnoser.diagnose(incident.incident());
            report.add(incident, diagnosis, (System.nanoTime() - start) / 1_000_000);
        }
        return report;
    }

    /** Legend for the column names {@link #guardVariants} produces. */
    public static final String GUARD_LEGEND = "+G: escalate unless a main symptom of the named cause is among the findings. "
            + "+R: also escalate unless the rule-based diagnoser names the same cause.";

    /**
     * The same model and prompt policy with no extra checks, with grounding, and with grounding plus
     * the rules' second opinion. Named "label", "label +G", "label +G+R".
     */
    public static Map<String, LlmDiagnoser> guardVariants(LlmClient client, DiagnosisPrompt.Policy policy, String label) {
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser();
        double threshold = RuleBasedDiagnoser.DEFAULT_ESCALATION_THRESHOLD;
        Map<String, LlmDiagnoser> variants = new LinkedHashMap<>();
        variants.put(label, new LlmDiagnoser(client, rules, threshold, policy, EnumSet.noneOf(Guard.class)));
        variants.put(label + " +G", new LlmDiagnoser(client, rules, threshold, policy, EnumSet.of(Guard.GROUNDING)));
        variants.put(label + " +G+R", new LlmDiagnoser(client, rules, threshold, policy, EnumSet.allOf(Guard.class)));
        return variants;
    }

    /**
     * Scores several LLM diagnosers that differ only in their guards, from one model call per
     * incident: the first variant calls the model, and every variant judges that same reply. So the
     * comparison between guard settings is exact (same replies) and costs no extra model time.
     *
     * @param variants   name to diagnoser; all must use the same client and prompt policy
     * @param transcript if not null, receives one JSON line per incident: ground truth, the prompt
     *                   sent, the reply, and each variant's validated diagnosis and escalations.
     *                   That is the record needed to audit explanations or re-score them later with
     *                   {@link ReplayLlmClient}.
     */
    public static List<DiagnosisReport> evaluateVariants(Map<String, LlmDiagnoser> variants, List<SimulatedIncident> incidents,
                                                         StringBuilder transcript) {
        List<String> names = new ArrayList<>(variants.keySet());
        List<LlmDiagnoser> diagnosers = new ArrayList<>(variants.values());
        LlmDiagnoser caller = diagnosers.get(0);
        for (LlmDiagnoser d : diagnosers) {
            if (d.policy() != caller.policy()) {
                throw new IllegalArgumentException("variants must share a prompt policy to share model replies");
            }
        }
        List<DiagnosisReport> reports = names.stream().map(DiagnosisReport::new).toList();

        for (SimulatedIncident incident : incidents) {
            long start = System.nanoTime();
            LlmDiagnoser.Transcript t = caller.diagnoseWithTranscript(incident.incident());
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            boolean modelFailed = t.reply().startsWith("ERROR: ");

            Map<String, Diagnosis> byVariant = new LinkedHashMap<>();
            for (int v = 0; v < diagnosers.size(); v++) {
                Diagnosis d = v == 0 || modelFailed ? t.diagnosis() : diagnosers.get(v).diagnoseFromReply(t.reply(), incident.incident());
                reports.get(v).add(incident, d, latencyMs);
                byVariant.put(names.get(v), d);
            }
            if (transcript != null) {
                transcript.append(line(incident, caller, t, byVariant, latencyMs)).append('\n');
            }
        }
        return reports;
    }

    private static String line(SimulatedIncident incident, LlmDiagnoser caller, LlmDiagnoser.Transcript t,
                               Map<String, Diagnosis> byVariant, long latencyMs) {
        ObjectNode node = JSON.createObjectNode();
        node.put("room", incident.incident().streamId());
        node.putPOJO("truth", incident.truth().stream().map(Enum::name).toList());
        node.put("adversarial", incident.adversarial());
        node.put("model", caller.modelName());
        node.put("policy", caller.policy().name());
        node.put("prompt", t.userPrompt());
        node.put("reply", t.reply());
        node.put("latencyMs", latencyMs);
        Diagnosis d = t.diagnosis();
        node.put("rootCause", d.rootCause() == null ? null : d.rootCause().name());
        node.put("confidence", d.confidence());
        node.put("source", d.source().name());
        node.put("explanation", d.explanation());
        node.putPOJO("evidence", d.evidence());
        node.put("inventedEvidence", d.inventedEvidence());
        ObjectNode escalations = node.putObject("escalations");
        byVariant.forEach((name, diagnosis) -> escalations.putPOJO(name, diagnosis.escalations().stream()
                .map(e -> e.check() + ": " + e.detail()).toList()));
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }
}
