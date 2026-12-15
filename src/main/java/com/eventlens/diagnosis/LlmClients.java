package com.eventlens.diagnosis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Builds an {@link LlmClient} from a spec string:
 * <ul>
 *   <li>{@code ollama:<model>}, e.g. {@code ollama:qwen2.5:7b}: a local Ollama server
 *       (OLLAMA_HOST, default http://localhost:11434). Free; nothing leaves the machine.</li>
 *   <li>{@code openai:<model>}: the OpenAI API, key from OPENAI_API_KEY.</li>
 *   <li>{@code openai-compatible:<model>}: any server with an OpenAI-style chat completions
 *       endpoint, base URL from EVENTLENS_LLM_BASE_URL, optional key from EVENTLENS_LLM_API_KEY.</li>
 * </ul>
 * All requests ask for JSON output at temperature 0.
 */
public final class LlmClients {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(180);

    private LlmClients() {
    }

    public static LlmClient fromSpec(String spec) {
        String[] parts = spec.split(":", 2);
        if (parts.length < 2 || parts[1].isBlank()) {
            throw new IllegalArgumentException("Expected provider:model, e.g. ollama:qwen2.5:7b, but got " + spec);
        }
        return switch (parts[0]) {
            case "ollama" -> new Ollama(withScheme(envOr("OLLAMA_HOST", "http://localhost:11434")), parts[1]);
            case "openai" -> new OpenAiCompatible("https://api.openai.com", System.getenv("OPENAI_API_KEY"), parts[1], spec);
            case "openai-compatible" -> new OpenAiCompatible(requireEnv("EVENTLENS_LLM_BASE_URL"),
                    System.getenv("EVENTLENS_LLM_API_KEY"), parts[1], spec);
            default -> throw new IllegalArgumentException("Unknown LLM provider '" + parts[0] + "' in " + spec);
        };
    }

    private record Ollama(String baseUrl, String model) implements LlmClient {
        @Override
        public String complete(String systemPrompt, String userPrompt) {
            ObjectNode body = JSON.createObjectNode();
            body.put("model", model);
            body.put("stream", false);
            body.put("format", "json");
            body.set("options", JSON.createObjectNode().put("temperature", 0).put("seed", 42));
            body.set("messages", messages(systemPrompt, userPrompt));
            JsonNode reply = post(baseUrl + "/api/chat", body, null);
            return reply.path("message").path("content").asText();
        }

        @Override
        public String name() {
            return "ollama:" + model;
        }
    }

    private record OpenAiCompatible(String baseUrl, String apiKey, String model, String name) implements LlmClient {
        @Override
        public String complete(String systemPrompt, String userPrompt) {
            ObjectNode body = JSON.createObjectNode();
            body.put("model", model);
            body.put("temperature", 0);
            body.set("response_format", JSON.createObjectNode().put("type", "json_object"));
            body.set("messages", messages(systemPrompt, userPrompt));
            JsonNode reply = post(baseUrl.replaceAll("/+$", "") + "/v1/chat/completions", body, apiKey);
            return reply.path("choices").path(0).path("message").path("content").asText();
        }
    }

    private static ArrayNode messages(String systemPrompt, String userPrompt) {
        ArrayNode messages = JSON.createArrayNode();
        messages.add(JSON.createObjectNode().put("role", "system").put("content", systemPrompt));
        messages.add(JSON.createObjectNode().put("role", "user").put("content", userPrompt));
        return messages;
    }

    private static JsonNode post(String url, JsonNode body, String bearerToken) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            if (bearerToken != null && !bearerToken.isBlank()) {
                request.header("Authorization", "Bearer " + bearerToken);
            }
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new LlmClient.LlmException("HTTP " + response.statusCode() + " from " + url + ": "
                        + response.body().substring(0, Math.min(300, response.body().length())), null);
            }
            return JSON.readTree(response.body());
        } catch (IOException e) {
            throw new LlmClient.LlmException("Could not reach " + url + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmClient.LlmException("Interrupted calling " + url, e);
        }
    }

    /** OLLAMA_HOST is often set as host:port without a scheme. */
    private static String withScheme(String url) {
        String trimmed = url.replaceAll("/+$", "");
        return trimmed.startsWith("http://") || trimmed.startsWith("https://") ? trimmed : "http://" + trimmed;
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be set for openai-compatible models");
        }
        return value;
    }
}
