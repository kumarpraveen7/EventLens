package com.eventlens.simulation;

import com.eventlens.diagnosis.LlmClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Answers with replies recorded in a transcript file (one JSON object per line with "prompt" and
 * "reply", as {@link DiagnosisEvaluation} writes them), looked up by the exact user prompt.
 *
 * <p>This makes a real-model run reproducible without the model: the same simulated incidents give
 * byte-identical prompts, so every recorded reply can be re-judged under new guards or metrics. A
 * prompt with no recorded reply fails like an unreachable model, so a change to the simulator or the
 * prompt shows up as fallbacks rather than as silently different results.
 */
public final class ReplayLlmClient implements LlmClient {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, String> replies = new HashMap<>();
    private final String name;
    private final int recorded;
    private int misses;

    public ReplayLlmClient(Path transcript) throws IOException {
        List<String> lines = Files.readAllLines(transcript);
        String model = null;
        int count = 0;
        for (String line : lines) {
            if (line.isBlank()) continue;
            JsonNode node = JSON.readTree(line);
            replies.put(node.path("prompt").asText(), node.path("reply").asText());
            if (model == null && node.hasNonNull("model")) {
                model = node.get("model").asText();
            }
            count++;
        }
        this.recorded = count;
        this.name = "replay of " + (model == null ? transcript.getFileName().toString() : model);
    }

    @Override
    public String complete(String systemPrompt, String userPrompt) {
        String reply = replies.get(userPrompt);
        if (reply == null) {
            misses++;
            throw new LlmException("no recorded reply for this prompt", null);
        }
        return reply;
    }

    @Override
    public String name() {
        return name;
    }

    public int recorded() {
        return recorded;
    }

    public int misses() {
        return misses;
    }
}
