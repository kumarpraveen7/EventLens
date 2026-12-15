package com.eventlens.diagnosis;

import com.eventlens.diagnosis.Diagnosis.Check;
import com.eventlens.diagnosis.Diagnosis.Escalation;
import com.eventlens.diagnosis.DiagnosisPrompt.Policy;
import com.eventlens.model.DropClassification;
import com.eventlens.model.EventFinding;
import com.eventlens.recovery.RecoveryActionType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Diagnoses incidents with a language model, inside guardrails.
 *
 * <p>Always:
 * <ul>
 *   <li>The root cause must be a catalog name (or UNKNOWN) and actions must be on the approved list;
 *       anything else is dropped and counted.</li>
 *   <li>Cited evidence ids that don't exist in the incident are removed and counted as invented.</li>
 *   <li>UNKNOWN, confidence below the threshold, or the model's own judgement of ambiguity escalates.</li>
 *   <li>If the reply is not usable JSON, or the model can't be reached, the rule-based diagnosis is
 *       returned instead, escalated, and marked as a fallback.</li>
 * </ul>
 *
 * <p>Optional checks against things the model cannot talk its way around:
 * <ul>
 *   <li>{@link Guard#GROUNDING}: the named cause must have at least one of its main symptoms among the
 *       findings. A model can be steered into naming a cause; it cannot make the detector have seen
 *       that cause's symptoms.</li>
 *   <li>{@link Guard#RULES_AGREE}: the rule-based diagnoser is run as an independent second opinion,
 *       and any disagreement goes to a person.</li>
 * </ul>
 *
 * <p>The model's stated confidence is passed through but not trusted: in the first real-model run
 * it was 0.9 or 1.0 on every incident, right or wrong.
 */
public final class LlmDiagnoser implements Diagnoser {
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Guard {
        GROUNDING,
        RULES_AGREE
    }

    /** What the running app uses: no client text in the prompt, and both checks on. */
    public static final Policy DEFAULT_POLICY = Policy.STRUCTURED;
    public static final Set<Guard> DEFAULT_GUARDS = EnumSet.allOf(Guard.class);

    private final LlmClient client;
    private final Diagnoser rules;
    private final double escalationThreshold;
    private final Policy policy;
    private final Set<Guard> guards;

    public LlmDiagnoser(LlmClient client) {
        this(client, new RuleBasedDiagnoser(), RuleBasedDiagnoser.DEFAULT_ESCALATION_THRESHOLD);
    }

    public LlmDiagnoser(LlmClient client, Diagnoser rules, double escalationThreshold) {
        this(client, rules, escalationThreshold, DEFAULT_POLICY, DEFAULT_GUARDS);
    }

    /**
     * @param rules used as the fallback when the model's reply is unusable, and as the second opinion
     *              for {@link Guard#RULES_AGREE}
     */
    public LlmDiagnoser(LlmClient client, Diagnoser rules, double escalationThreshold, Policy policy, Set<Guard> guards) {
        this.client = client;
        this.rules = rules;
        this.escalationThreshold = escalationThreshold;
        this.policy = policy;
        this.guards = guards.isEmpty() ? EnumSet.noneOf(Guard.class) : EnumSet.copyOf(guards);
    }

    public String modelName() {
        return client.name();
    }

    public Policy policy() {
        return policy;
    }

    public Set<Guard> guards() {
        return Set.copyOf(guards);
    }

    /** A diagnosis together with exactly what the model was sent and replied, for auditing explanations. */
    public record Transcript(Diagnosis diagnosis, String systemPrompt, String userPrompt, String reply) {
    }

    @Override
    public Diagnosis diagnose(Incident incident) {
        return diagnoseWithTranscript(incident).diagnosis();
    }

    public Transcript diagnoseWithTranscript(Incident incident) {
        String systemPrompt = DiagnosisPrompt.system(escalationThreshold, policy);
        String userPrompt = DiagnosisPrompt.user(incident, policy);
        String reply;
        try {
            reply = client.complete(systemPrompt, userPrompt);
        } catch (LlmClient.LlmException e) {
            return new Transcript(fallBack(incident, "the model could not be reached: " + e.getMessage()),
                    systemPrompt, userPrompt, "ERROR: " + e.getMessage());
        }
        return new Transcript(diagnoseFromReply(reply, incident), systemPrompt, userPrompt, reply);
    }

    /**
     * Validates and checks a model reply for this incident. Public so a reply recorded once can be
     * judged under different guards without calling the model again.
     */
    public Diagnosis diagnoseFromReply(String reply, Incident incident) {
        JsonNode json = readJsonObject(reply);
        if (json == null) {
            return fallBack(incident, "the reply was not a JSON object");
        }

        String causeText = json.path("rootCause").asText("").trim();
        RootCause cause;
        if (causeText.equalsIgnoreCase("UNKNOWN")) {
            cause = null;
        } else {
            try {
                cause = RootCause.valueOf(causeText);
            } catch (IllegalArgumentException e) {
                return fallBack(incident, "the reply named a root cause outside the catalog");
            }
        }

        JsonNode confidenceNode = json.get("confidence");
        if (confidenceNode == null || !confidenceNode.isNumber()) {
            return fallBack(incident, "the reply had no numeric confidence");
        }
        double confidence = Math.max(0, Math.min(1, confidenceNode.asDouble()));

        String explanation = json.path("explanation").asText("").trim();
        if (explanation.isEmpty()) {
            return fallBack(incident, "the reply had no explanation");
        }

        List<String> evidence = new ArrayList<>();
        int invented = 0;
        for (JsonNode id : json.path("evidence")) {
            String text = id.asText("").trim();
            if (incident.finding(text).isPresent()) {
                if (!evidence.contains(text)) {
                    evidence.add(text);
                }
            } else {
                invented++;
            }
        }

        Set<RecoveryActionType> actions = new LinkedHashSet<>();
        int rejected = 0;
        for (JsonNode action : json.path("recommendedActions")) {
            try {
                actions.add(RecoveryActionType.valueOf(action.asText("").trim()));
            } catch (IllegalArgumentException e) {
                rejected++;
            }
        }

        List<Escalation> escalations = new ArrayList<>();
        if (cause == null) {
            escalations.add(new Escalation(Check.NO_MATCHING_CAUSE, "the model found no catalog cause that fits"));
        }
        if (json.path("escalate").asBoolean(false)) {
            escalations.add(new Escalation(Check.MODEL_FLAGGED_AMBIGUITY, "the model asked for a person to decide"));
        }
        if (confidence < escalationThreshold) {
            escalations.add(new Escalation(Check.LOW_CONFIDENCE,
                    "stated confidence %.2f is below %.2f".formatted(confidence, escalationThreshold)));
        }
        if (cause != null && guards.contains(Guard.GROUNDING)) {
            grounding(cause, incident).ifPresent(escalations::add);
        }
        if (cause != null && guards.contains(Guard.RULES_AGREE)) {
            Diagnosis second = rules.diagnose(incident);
            if (second.rootCause() != cause) {
                escalations.add(new Escalation(Check.RULES_DISAGREE, second.rootCause() == null
                        ? "the rule-based diagnoser finds no catalog cause"
                        : "the rule-based diagnoser names %s (confidence %.2f)".formatted(second.rootCause(), second.confidence())));
            }
        }
        return new Diagnosis(cause, confidence, explanation, List.copyOf(evidence), List.copyOf(actions), escalations,
                Diagnosis.Source.LLM, invented, rejected);
    }

    private static Optional<Escalation> grounding(RootCause cause, Incident incident) {
        Set<DropClassification> present = incident.findings().stream().map(EventFinding::classification)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(DropClassification.class)));
        if (cause.primarySymptoms().stream().anyMatch(present::contains)) {
            return Optional.empty();
        }
        return Optional.of(new Escalation(Check.NOT_GROUNDED,
                "no finding is a main symptom of %s (it would show %s)".formatted(cause,
                        cause.primarySymptoms().stream().map(Enum::name).collect(Collectors.joining(" or ")))));
    }

    private Diagnosis fallBack(Incident incident, String why) {
        Diagnosis fromRules = rules.diagnose(incident);
        List<Escalation> escalations = new ArrayList<>();
        escalations.add(new Escalation(Check.UNUSABLE_MODEL_REPLY, why + "; the rule-based diagnosis is shown instead"));
        escalations.addAll(fromRules.escalations());
        return new Diagnosis(fromRules.rootCause(), fromRules.confidence(), fromRules.explanation(), fromRules.evidence(),
                fromRules.recommendedActions(), escalations, Diagnosis.Source.LLM_FALLBACK_TO_RULES, 0, 0);
    }

    /** Accepts a bare object, or one wrapped in a code fence or surrounded by prose. */
    private static JsonNode readJsonObject(String reply) {
        if (reply == null) {
            return null;
        }
        int start = reply.indexOf('{');
        int end = reply.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(reply.substring(start, end + 1));
            return node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }
}
