package com.abada.engine.llm;

import com.abada.engine.insight.InsightProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The engine's own model calls (replay, Insight, authoring, connection tests) fit the model they are sent to. */
class ModelParametersTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ANSWER = "{\"choices\":[{\"message\":{\"content\":\"OK\"}}],"
            + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3}}";

    private final List<JsonNode> requests = new ArrayList<>();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude-opus-4-7", "anthropic/claude-opus-4.7", "claude-sonnet-5", "claude-sonnet-5-6",
            "claude-opus-latest", "claude-haiku-5-5", "gpt-5-mini", "openai/gpt-5.2", "gpt-6-luna",
            "gpt-6.1-terra", "o3", "o4-mini"})
    void recentModelsGetNoTemperature(String model) {
        assertThat(ModelParameters.acceptsTemperature(model)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude-opus-4-6", "anthropic/claude-sonnet-4.6", "claude-opus-4-20250514",
            "claude-sonnet-4-5-20250929", "claude-3-5-sonnet-20241022", "gpt-4o", "gpt-4.1-mini", "gpt-35-turbo", "gpt-oss-120b",
            "gemini-3.6-flash", "deepseek-chat", "mistralai/mistral-large"})
    void otherModelsKeepIt(String model) {
        assertThat(ModelParameters.acceptsTemperature(model)).isTrue();
    }

    @Test
    void recentClaudeIsAskedWithoutTemperature() throws Exception {
        assertThat(ask(AiProviderType.ANTHROPIC, "claude-sonnet-5", 200, ANSWER)).isEqualTo("OK");

        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().has("temperature")).isFalse();
    }

    @Test
    void otherModelsKeepTheLowTemperature() throws Exception {
        ask(AiProviderType.DEEPSEEK, "deepseek-chat", 200, ANSWER);

        assertThat(requests.getFirst().path("temperature").asDouble()).isEqualTo(0.2);
    }

    @Test
    void anUnknownModelThatRefusesTemperatureIsAskedOnceMore() throws Exception {
        assertThat(ask(AiProviderType.OPENAI_COMPATIBLE, "our-deployment",
                400, "{\"error\":{\"message\":\"'temperature' is not supported with this model.\"}}",
                200, ANSWER)).isEqualTo("OK");

        assertThat(requests).hasSize(2);
        assertThat(requests.get(1).has("temperature")).isFalse();
    }

    @Test
    void anyOtherRefusalIsReportedAtOnce() {
        assertThatThrownBy(() -> ask(AiProviderType.OPENAI_COMPATIBLE, "our-deployment",
                400, "{\"error\":{\"message\":\"prompt is too long\"}}"))
                .hasMessageContaining("prompt is too long");

        assertThat(requests).hasSize(1);
    }

    private String ask(AiProviderType type, String model, Object... answers) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            int index = requests.size() * 2;
            requests.add(JSON.readTree(exchange.getRequestBody()));
            byte[] response = ((String) answers[index + 1]).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders((Integer) answers[index], response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        var provider = new ResolvedAiProvider("test", type, "Test",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "test-key", List.of("*"), model, 5_000,
                ResolvedAiProvider.Source.STUDIO, false, "fingerprint");
        return new OpenAiCompatibleLlmClient(new InsightProperties(), null, JSON)
                .completeWith(provider, model, "system", "user", Duration.ofSeconds(5));
    }
}
