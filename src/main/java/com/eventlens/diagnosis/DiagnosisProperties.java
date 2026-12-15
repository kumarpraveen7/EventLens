package com.eventlens.diagnosis;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param llm                 empty for the rule-based diagnoser; otherwise a model spec such as
 *                            {@code ollama:qwen2.5:7b} or {@code openai:gpt-4o-mini} (see {@link LlmClients})
 * @param escalationThreshold diagnoses below this confidence are escalated to a person
 */
@ConfigurationProperties(prefix = "eventlens.diagnosis")
public record DiagnosisProperties(String llm, double escalationThreshold) {
}
