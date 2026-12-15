package com.eventlens.diagnosis;

import com.eventlens.recovery.RecoveryActionType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Diagnoses incidents with a language model, inside guardrails:
 * <ul>
 *   <li>The root cause must be a catalog name (or UNKNOWN) and actions must be on the approved list;
 *       anything else is dropped and counted.</li>
 *   <li>Cited evidence ids that don't exist in the incident are removed and counted as invented.</li>
 *   <li>Low confidence, UNKNOWN, or the model's own judgement of ambiguity escalates to a person.</li>
 *   <li>If the reply is not usable JSON, or the model can't be reached, the rule-based diagnosis is
 *       returned instead, escalated, and marked as a fallback.</li>
 * </ul>
 */
public final class LlmDiagnoser implements Diagnoser {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final LlmClient client;
    private final Diagnoser fallback;
    private final double escalationThreshold;

    public LlmDiagnoser(LlmClient client) {
        this(client, new RuleBasedDiagnoser(), RuleBasedDiagnoser.DEFAULT_ESCALATION_THRESHOLD);
    }

    public LlmDiagnoser(LlmClient client, Diagnoser fallback, double escalationThreshold) {
        this.client = client;
        this.fallback = fallback;
        this.escalationThreshold = escalationThreshold;
    }

    public String modelName() {
        return client.name();
    }

    /** A diagnosis together with exactly what the model was sent and replied, for auditing explanations. */
    public record Transcript(Diagnosis diagnosis, String systemPrompt, String userPrompt, String reply) {
    }

    @Override
    public Diagnosis diagnose(Incident incident) {
        return diagnoseWithTranscript(incident).diagnosis();
    }

    public Transcript diagnoseWithTranscript(Incident incident) {
        String systemPrompt = DiagnosisPrompt.system(escalationThreshold);
        String userPrompt = DiagnosisPrompt.user(incident);
        String reply;
        try {
            reply = client.complete(systemPrompt, userPrompt);
        } catch (LlmClient.LlmException e) {
            return new Transcript(fallBack(incident), systemPrompt, userPrompt, "ERROR: " + e.getMessage());
        }
        return new Transcript(parse(reply, incident), systemPrompt, userPrompt, reply);
    }

    Diagnosis parse(String reply, Incident incident) {
        JsonNode json = readJsonObject(reply);
        if (json == null) {
            return fallBack(incident);
        }

        String causeText = json.path("rootCause").asText("").trim();
        RootCause cause;
        if (causeText.equalsIgnoreCase("UNKNOWN")) {
            cause = null;
        } else {
            try {
                cause = RootCause.valueOf(causeText);
            } catch (IllegalArgumentException e) {
                return fallBack(incident);
            }
        }

        JsonNode confidenceNode = json.get("confidence");
        if (confidenceNode == null || !confidenceNode.isNumber()) {
            return fallBack(incident);
        }
        double confidence = Math.max(0, Math.min(1, confidenceNode.asDouble()));

        String explanation = json.path("explanation").asText("").trim();
        if (explanation.isEmpty()) {
            return fallBack(incident);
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

        boolean escalate = json.path("escalate").asBoolean(false) || cause == null || confidence < escalationThreshold;
        return new Diagnosis(cause, confidence, explanation, List.copyOf(evidence), List.copyOf(actions), escalate,
                Diagnosis.Source.LLM, invented, rejected);
    }

    private Diagnosis fallBack(Incident incident) {
        Diagnosis rules = fallback.diagnose(incident);
        return new Diagnosis(rules.rootCause(), rules.confidence(), rules.explanation(), rules.evidence(),
                rules.recommendedActions(), true, Diagnosis.Source.LLM_FALLBACK_TO_RULES, 0, 0);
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
