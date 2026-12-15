package com.eventlens.diagnosis;

import org.springframework.stereotype.Component;

/**
 * The diagnoser the running app uses: rule-based unless eventlens.diagnosis.llm names a model. With a
 * model, the prompt carries no text from players' apps ({@link DiagnosisPrompt.Policy#STRUCTURED}),
 * and an answer is escalated unless its cause has a main symptom among the findings and the
 * rule-based diagnoser independently agrees. The rules are also the fallback.
 */
@Component
public class DiagnosisService {
    private final Diagnoser diagnoser;
    private final String description;

    public DiagnosisService(DiagnosisProperties properties) {
        double threshold = properties.escalationThreshold() > 0
                ? properties.escalationThreshold()
                : RuleBasedDiagnoser.DEFAULT_ESCALATION_THRESHOLD;
        RuleBasedDiagnoser rules = new RuleBasedDiagnoser(threshold);
        if (properties.llm() == null || properties.llm().isBlank()) {
            this.diagnoser = rules;
            this.description = "rules";
        } else {
            LlmDiagnoser llm = new LlmDiagnoser(LlmClients.fromSpec(properties.llm()), rules, threshold);
            this.diagnoser = llm;
            this.description = llm.modelName();
        }
    }

    public Diagnosis diagnose(Incident incident) {
        return diagnoser.diagnose(incident);
    }

    public String description() {
        return description;
    }
}
