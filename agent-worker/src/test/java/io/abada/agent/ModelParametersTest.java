package io.abada.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.abada.worker.AgentWorkDescriptor;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The parameters each provider and model is sent, checked on the request body a stand-in provider receives. */
class ModelParametersTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ANSWER = "{\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true}\"}}]}";

    private static final List<Map<String, Object>> MESSAGES = List.of(Map.of("role", "user", "content", "Go"));
    private static final List<AgentGateway.ToolSpec> TOOLS =
            List.of(new AgentGateway.ToolSpec("lookup", "Looks up a record", Map.of("type", "object")));

    private final List<JsonNode> requests = new ArrayList<>();
    private HttpServer server;
    private OpenRouterDataCollection dataCollection = OpenRouterDataCollection.DENY;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude-opus-4-7", "anthropic/claude-opus-4.7", "claude-sonnet-5", "claude-sonnet-5-6",
            "claude-opus-latest", "claude-haiku-5-5", "gpt-5-mini", "openai/gpt-5.2", "gpt-6-luna",
            "gpt-6.1-terra", "o3", "o4-mini"})
    void recentModelsGetNoTemperature(String model) {
        assertFalse(ModelParameters.acceptsTemperature(model));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude-opus-4-6", "anthropic/claude-sonnet-4.6", "claude-opus-4-20250514",
            "claude-sonnet-4-5-20250929", "claude-3-5-sonnet-20241022", "gpt-4o", "gpt-4.1-mini", "gpt-35-turbo", "gpt-oss-120b",
            "gemini-3.6-flash", "deepseek-flash", "mistralai/mistral-large"})
    void otherModelsKeepIt(String model) {
        assertTrue(ModelParameters.acceptsTemperature(model));
    }

    @Test
    void recentClaudeGetsNeitherTemperatureNorResponseFormat() throws Exception {
        gateway("anthropic", 200, ANSWER).execute(work("claude-sonnet-5"), Map.of());

        JsonNode body = requests.getFirst();
        assertFalse(body.has("temperature"));
        assertFalse(body.has("response_format"));
        assertEquals(700, body.path("max_tokens").asInt());
    }

    @Test
    void openAiReasoningModelGetsMaxCompletionTokens() throws Exception {
        gateway("openai", 200, ANSWER).execute(work("gpt-5-mini"), Map.of());

        JsonNode body = requests.getFirst();
        assertFalse(body.has("temperature"));
        assertFalse(body.has("max_tokens"));
        assertEquals(700, body.path("max_completion_tokens").asInt());
        assertEquals("json_object", body.path("response_format").path("type").asText());
    }

    @Test
    void otherProvidersAreSentWhatTheyWereBefore() throws Exception {
        gateway("deepseek", 200, ANSWER).execute(work("deepseek-flash"), Map.of());

        JsonNode body = requests.getFirst();
        assertEquals(0.4, body.path("temperature").asDouble());
        assertEquals(700, body.path("max_tokens").asInt());
        assertEquals("json_object", body.path("response_format").path("type").asText());
    }

    @Test
    void deepSeekFlashAnswersWithoutThinking() throws Exception {
        gateway("deepseek", 200, ANSWER).execute(work("deepseek-flash"), Map.of());

        assertEquals(JSON.readTree("{\"type\":\"disabled\"}"), requests.getFirst().path("thinking"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"deepseek-flash", "deepseek-v4-pro"})
    void deepSeekIsOfferedToolsWithThinkingOff(String model) throws Exception {
        gateway("deepseek", 200, ANSWER).chat(work(model), model, MESSAGES, TOOLS);

        assertEquals("disabled", requests.getFirst().path("thinking").path("type").asText());
        assertTrue(requests.getFirst().has("tools"));
    }

    @Test
    void thinkingIsLeftAloneForOtherModelsAndProviders() {
        assertFalse(ModelParameters.thinkingOff("deepseek", "deepseek-v4-pro", false));
        assertFalse(ModelParameters.thinkingOff("openrouter", "deepseek/deepseek-v4-flash", true));
        assertFalse(ModelParameters.thinkingOff("openai", "gpt-6.1-terra", true));
    }

    @Test
    void anUnknownModelIsAskedAgainWithoutEachParameterItRefuses() throws Exception {
        AgentGateway.AgentResult result = gateway("openai-compatible",
                400, error("Unsupported parameter: 'max_tokens' is not supported with this model."
                        + " Use 'max_completion_tokens' instead."),
                400, error("Unsupported value: 'temperature' does not support 0.4 with this model."),
                200, ANSWER).execute(work("our-deployment"), Map.of());

        assertEquals(Map.of("ok", true), result.value());
        assertEquals(3, requests.size());
        assertEquals(700, requests.get(1).path("max_completion_tokens").asInt());
        assertTrue(requests.get(1).has("temperature"));
        assertFalse(requests.get(2).has("temperature"));
        assertFalse(requests.get(2).has("max_tokens"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"gpt-6.1-terra", "gpt-6-luna", "gpt-6-sol", "gpt-5.6-terra"})
    void toolsAreOfferedWithReasoningOffWhereTheModelRequiresIt(String model) throws Exception {
        gateway("openai", 200, ANSWER).chat(work(model), model, MESSAGES, TOOLS);

        JsonNode body = requests.getFirst();
        assertEquals("none", body.path("reasoning_effort").asText());
        assertEquals("lookup", body.path("tools").path(0).path("function").path("name").asText());
    }

    @Test
    void reasoningIsLeftAloneWithoutToolsAndThroughOpenRouter() throws Exception {
        gateway("openai", 200, ANSWER).execute(work("gpt-6.1-terra"), Map.of());
        assertFalse(requests.getFirst().has("reasoning_effort"));
        assertEquals(700, requests.getFirst().path("max_completion_tokens").asInt());

        assertFalse(ModelParameters.toolsNeedNoReasoning("openrouter", "openai/gpt-6.1-terra"));
        assertFalse(ModelParameters.toolsNeedNoReasoning("openai", "gpt-6.1-sol"));
    }

    @Test
    void anUnknownModelThatRefusesToolsWithReasoningIsAskedAgainWithoutIt() throws Exception {
        gateway("openai-compatible",
                400, error("Function tools with reasoning_effort are not supported for our-deployment in"
                        + " /v1/chat/completions. Please use /v1/responses instead."),
                200, ANSWER).chat(work("our-deployment"), "our-deployment", MESSAGES, TOOLS);

        assertEquals(2, requests.size());
        assertFalse(requests.get(0).has("reasoning_effort"));
        assertEquals("none", requests.get(1).path("reasoning_effort").asText());
        assertTrue(requests.get(1).has("tools"));
    }

    @Test
    void aModelThatTakesNoToolsHereFailsInsteadOfLooping() throws Exception {
        String refusal = error("Function tools with reasoning_effort are not supported in /v1/chat/completions.");
        AgentGateway gateway = gateway("openai", 400, refusal, 400, refusal);

        assertThrows(AgentGateway.AgentExecutionException.class,
                () -> gateway.chat(work("gpt-6.2-sol"), "gpt-6.2-sol", MESSAGES, TOOLS));

        assertEquals(2, requests.size());
    }

    @Test
    void anyOtherRefusalIsReportedAtOnce() throws Exception {
        AgentGateway gateway = gateway("openai-compatible", 400, error("temperature: must be between 0 and 1"));

        var failure = assertThrows(AgentGateway.AgentExecutionException.class,
                () -> gateway.execute(work("our-deployment"), Map.of()));

        assertTrue(failure.getMessage().contains("must be between 0 and 1"), failure.getMessage());
        assertEquals(1, requests.size());
    }

    @Test
    void anAnswerLostToTheOutputLimitSaysSo() throws Exception {
        AgentGateway gateway = gateway("openai", 200,
                "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"\"}}]}");

        var failure = assertThrows(AgentGateway.AgentExecutionException.class,
                () -> gateway.execute(work("gpt-5-mini"), Map.of()));

        assertTrue(failure.getMessage().contains("max_tokens"), failure.getMessage());
        assertTrue(failure.getMessage().contains("700"), failure.getMessage());
    }

    @Test
    void openRouterIsAskedForHostsThatDoNotCollectData() throws Exception {
        gateway("openrouter", 200, ANSWER).execute(work("deepseek/deepseek-v4-flash"), Map.of());

        assertEquals(JSON.readTree("{\"data_collection\":\"deny\"}"), requests.getFirst().path("provider"));
    }

    @Test
    void theOpenRouterRuleCanBeLifted() throws Exception {
        dataCollection = OpenRouterDataCollection.ALLOW;
        gateway("openrouter", 200, ANSWER).execute(work("deepseek/deepseek-v4-flash"), Map.of());

        assertFalse(requests.getFirst().has("provider"));
    }

    @Test
    void otherProvidersGetNoRoutingPreference() throws Exception {
        gateway("deepseek", 200, ANSWER).execute(work("deepseek-flash"), Map.of());

        assertFalse(requests.getFirst().has("provider"));
    }

    @Test
    void openRouterIsRecognisedByItsAddressToo() {
        assertTrue(OpenRouterDataCollection.isOpenRouter("openai-compatible", URI.create("https://openrouter.ai/api/v1")));
        assertTrue(OpenRouterDataCollection.isOpenRouter("openai-compatible", URI.create("https://eu.openrouter.ai/api/v1")));
        assertFalse(OpenRouterDataCollection.isOpenRouter("openai-compatible", URI.create("https://notopenrouter.ai/v1")));
    }

    @Test
    void aModelWithoutAnAcceptableHostNamesTheSetting() throws Exception {
        AgentGateway gateway = gateway("openrouter", 404,
                error("No allowed providers are available for the selected model."));

        var failure = assertThrows(AgentGateway.AgentModelNotFoundException.class,
                () -> gateway.execute(work("deepseek/deepseek-v4-flash"), Map.of()));

        assertTrue(failure.getMessage().contains("ABADA_LLM_OPENROUTER_DATA_COLLECTION=allow"), failure.getMessage());
    }

    @Test
    void theOpenRouterRuleIsStrictUnlessAllowIsSpelledOut() {
        assertEquals(OpenRouterDataCollection.DENY, OpenRouterDataCollection.parse(null));
        assertEquals(OpenRouterDataCollection.DENY, OpenRouterDataCollection.parse(" "));
        assertEquals(OpenRouterDataCollection.ALLOW, OpenRouterDataCollection.parse("Allow"));
        assertThrows(IllegalArgumentException.class, () -> OpenRouterDataCollection.parse("true"));
    }

    private WorkerConfig config() {
        return new WorkerConfig(URI.create("http://engine.invalid"), "", null, "", "", null, "", null, "",
                "gemini-3.6-flash", "w", Set.of(), Duration.ofSeconds(1), Duration.ofSeconds(30), 1, Set.of(), Set.of(),
                WorkerConfig.DEFAULT_MAX_TIMEOUT, WorkerConfig.StructuredOutput.JSON_OBJECT,
                WorkerConfig.DEFAULT_STARTUP_RETRY_BUDGET, WorkerConfig.DEFAULT_CREDENTIALS_TTL, dataCollection);
    }

    private static AgentWorkDescriptor work(String model) {
        return new AgentWorkDescriptor("abada.agent/v1", model, "Answer.", Map.of(), "answer",
                Map.of("type", "object"), List.of(), 0.0, 0.4, 700, 5_000L, 2, 100L);
    }

    private static String error(String message) throws Exception {
        return JSON.writeValueAsString(Map.of("error", Map.of("message", message)));
    }

    /** A gateway to a provider that gives these answers in turn: status, body, status, body... */
    private AgentGateway gateway(String type, Object... answers) throws Exception {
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
        URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        return new OpenAiCompatibleGateway(config(), new ProviderEndpoint(type, type, baseUrl,
                "test-key", List.of("*"), null, true, ProviderEndpoint.Source.ENGINE));
    }
}
