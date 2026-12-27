package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Optional LLM client supporting Gemini and OpenAI grounded synthesis over real tool outputs.
 * When no API key is configured (or the upstream call fails/times out), callers fall back
 * cleanly to the deterministic grounded engine.
 */
@Component
public class LlmSupportClient {

    private static final Logger log = LoggerFactory.getLogger(LlmSupportClient.class);

    private static final String SYSTEM_PROMPT = """
            You are Tomato Live's order support assistant.
            Rules:
            1. ONLY state facts present in the provided tool results JSON.
            2. Always mention the exact order status string verbatim (e.g., PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED).
            3. NEVER invent a status, ETA, rider name, or delay cause not present in the tool results.
            4. Keep answers concise, polite, and direct (2-3 sentences max).
            """;

    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LlmSupportClient(AppProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(2000, properties.support().llmTimeoutMs())))
                .build();
    }

    public boolean isConfigured() {
        return hasText(properties.support().geminiApiKey()) || hasText(properties.support().openaiApiKey());
    }

    public Optional<String> synthesizeAnswer(String question,
                                             Map<String, Object> toolResults,
                                             String expectedStatus) {
        try {
            String toolJson = objectMapper.writeValueAsString(toolResults);
            String rawAnswer = null;
            if (hasText(properties.support().geminiApiKey())) {
                rawAnswer = callGemini(question, toolJson);
            } else if (hasText(properties.support().openaiApiKey())) {
                rawAnswer = callOpenAi(question, toolJson);
            }
            if (rawAnswer == null || rawAnswer.isBlank()) {
                return Optional.empty();
            }
            // Grounding guard: reject any LLM output that omits or contradicts the exact order status
            if (!rawAnswer.toUpperCase().contains(expectedStatus.toUpperCase())) {
                log.warn("LLM response failed grounding check (missing exact status {}), using deterministic fallback",
                        expectedStatus);
                return Optional.empty();
            }
            return Optional.of(rawAnswer.trim());
        } catch (Exception ex) {
            log.warn("LLM support call failed, falling back to deterministic answer: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private String callGemini(String question, String toolJson) throws Exception {
        var cfg = properties.support();
        String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                + cfg.geminiModel() + ":generateContent?key=" + cfg.geminiApiKey();

        String userPrompt = "Question: " + question + "\nTool results (authoritative DB facts):\n" + toolJson;
        Map<String, Object> payload = Map.of(
                "system_instruction", Map.of("parts", List.of(Map.of("text", SYSTEM_PROMPT))),
                "contents", List.of(Map.of("parts", List.of(Map.of("text", userPrompt)))),
                "generationConfig", Map.of("temperature", 0.0, "maxOutputTokens", 220)
        );

        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(cfg.llmTimeoutMs()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Gemini HTTP " + resp.statusCode());
        }
        JsonNode root = objectMapper.readTree(resp.body());
        JsonNode text = root.path("candidates").path(0).path("content").path("parts").path(0).path("text");
        return text.isTextual() ? text.asText() : null;
    }

    private String callOpenAi(String question, String toolJson) throws Exception {
        var cfg = properties.support();
        String url = "https://api.openai.com/v1/chat/completions";
        String userPrompt = "Question: " + question + "\nTool results (authoritative DB facts):\n" + toolJson;
        Map<String, Object> payload = Map.of(
                "model", cfg.openaiModel(),
                "temperature", 0.0,
                "max_tokens", 220,
                "messages", List.of(
                        Map.of("role", "system", "content", SYSTEM_PROMPT),
                        Map.of("role", "user", "content", userPrompt)
                )
        );

        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(cfg.llmTimeoutMs()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + cfg.openaiApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("OpenAI HTTP " + resp.statusCode());
        }
        JsonNode root = objectMapper.readTree(resp.body());
        JsonNode text = root.path("choices").path(0).path("message").path("content");
        return text.isTextual() ? text.asText() : null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
