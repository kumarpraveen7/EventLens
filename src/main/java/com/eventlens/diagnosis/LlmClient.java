package com.eventlens.diagnosis;

/** One request/response exchange with a language model that is asked to answer in JSON. */
public interface LlmClient {

    /** Returns the model's reply text. Throws {@link LlmException} if the model cannot be reached. */
    String complete(String systemPrompt, String userPrompt);

    /** A short label for reports, e.g. "ollama:qwen2.5:7b". */
    String name();

    final class LlmException extends RuntimeException {
        public LlmException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
