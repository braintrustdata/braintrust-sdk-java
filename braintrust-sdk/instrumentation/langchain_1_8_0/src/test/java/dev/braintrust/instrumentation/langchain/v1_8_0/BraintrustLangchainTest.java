package dev.braintrust.instrumentation.langchain.v1_8_0;

import static dev.braintrust.TestModels.OPENAI_LITE_MODEL;
import static dev.braintrust.TestModels.OPENAI_TOOL_MODEL;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.braintrust.TestHarness;
import dev.braintrust.instrumentation.Instrumenter;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.service.AiServices;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.SneakyThrows;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class BraintrustLangchainTest {

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    @BeforeAll
    public static void beforeAll() {
        var instrumentation = ByteBuddyAgent.install();
        Instrumenter.install(instrumentation, BraintrustLangchainTest.class.getClassLoader());
    }

    private TestHarness testHarness;

    @BeforeEach
    void beforeEach() {
        testHarness = TestHarness.setup();
    }

    @Test
    @SneakyThrows
    void testSyncChatCompletion() {
        ChatModel model =
                OpenAiChatModel.builder()
                        .apiKey(testHarness.openAiApiKey())
                        .baseUrl(testHarness.openAiBaseUrl())
                        .modelName(OPENAI_LITE_MODEL)
                        .temperature(0.0)
                        .build();

        var message = UserMessage.from("What is the capital of France?");
        var response = model.chat(message);

        assertNotNull(response);
        assertNotNull(response.aiMessage().text());

        var spans = testHarness.awaitExportedSpans();
        assertEquals(1, spans.size(), "Expected one span for sync chat completion");
        var span = spans.get(0);

        assertEquals("Chat Completion", span.getName(), "Span name should be 'Chat Completion'");

        var attributes = span.getAttributes();
        var braintrustSpanAttributesJson =
                attributes.get(AttributeKey.stringKey("braintrust.span_attributes"));

        JsonNode spanAttributes = JSON_MAPPER.readTree(braintrustSpanAttributesJson);
        assertEquals("llm", spanAttributes.get("type").asText(), "Span type should be 'llm'");

        String metadataJson = attributes.get(AttributeKey.stringKey("braintrust.metadata"));
        assertNotNull(metadataJson, "Metadata should be present");
        JsonNode metadata = JSON_MAPPER.readTree(metadataJson);
        assertEquals("openai", metadata.get("provider").asText(), "Provider should be 'openai'");

        assertOpenAiIdsCaptured(span);
        assertEquals(
                OPENAI_LITE_MODEL,
                metadata.get("model").asText(),
                "Model should match the request");

        String metricsJson = attributes.get(AttributeKey.stringKey("braintrust.metrics"));
        assertNotNull(metricsJson, "Metrics should be present");
        JsonNode metrics = JSON_MAPPER.readTree(metricsJson);
        assertTrue(metrics.get("tokens").asLong() > 0, "Total tokens should be > 0");
        assertTrue(metrics.get("prompt_tokens").asLong() > 0, "Prompt tokens should be > 0");
        assertTrue(
                metrics.get("completion_tokens").asLong() > 0, "Completion tokens should be > 0");
        assertFalse(
                metrics.has("time_to_first_token"),
                "time_to_first_token should not be present for non-streaming");

        String inputJson = attributes.get(AttributeKey.stringKey("braintrust.input_json"));
        assertNotNull(inputJson, "Input should be present");
        JsonNode input = JSON_MAPPER.readTree(inputJson);
        assertTrue(input.isArray(), "Input should be an array");
        assertTrue(input.size() > 0, "Input array should not be empty");
        assertTrue(
                input.get(0).get("content").asText().contains("What is the capital of France"),
                "Input should contain the user message");

        String outputJson = attributes.get(AttributeKey.stringKey("braintrust.output_json"));
        assertNotNull(outputJson, "Output should be present");
        JsonNode output = JSON_MAPPER.readTree(outputJson);
        assertTrue(output.isArray(), "Output should be an array");
        assertTrue(output.size() > 0, "Output array should not be empty");
        assertNotNull(
                output.get(0).get("message").get("content"),
                "Output should contain assistant response content");

        // The serialized span output should reflect the full response the client received.
        assertSpanOutputReflects(response, span);
    }

    @Test
    @SneakyThrows
    void testStreamingChatCompletion() {
        var tracer = testHarness.openTelemetry().getTracer("test-tracer");

        // Auto-instrumentation intercepts OpenAiStreamingChatModel.Builder.build()
        StreamingChatModel model =
                OpenAiStreamingChatModel.builder()
                        .apiKey(testHarness.openAiApiKey())
                        .baseUrl(testHarness.openAiBaseUrl())
                        .modelName(OPENAI_LITE_MODEL)
                        .temperature(0.0)
                        .build();

        var future = new CompletableFuture<ChatResponse>();
        var responseBuilder = new StringBuilder();
        var callbackCount = new AtomicInteger(0);

        model.chat(
                "What is the capital of France?",
                new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String token) {
                        Span childSpan =
                                tracer.spanBuilder(
                                                "callback-span-" + callbackCount.incrementAndGet())
                                        .startSpan();
                        childSpan.end();
                        responseBuilder.append(token);
                    }

                    @Override
                    public void onCompleteResponse(ChatResponse response) {
                        future.complete(response);
                    }

                    @Override
                    public void onError(Throwable error) {
                        future.completeExceptionally(error);
                    }
                });

        var response = future.get();

        assertNotNull(response);
        assertFalse(responseBuilder.toString().isEmpty(), "Response should not be empty");

        int expectedMinSpans = 1 + callbackCount.get();
        var spans = testHarness.awaitExportedSpans(expectedMinSpans);
        assertTrue(
                spans.size() >= expectedMinSpans,
                "Expected at least " + expectedMinSpans + " spans, got " + spans.size());

        SpanData llmSpan = null;
        List<SpanData> callbackSpans = new java.util.ArrayList<>();

        for (var span : spans) {
            if (span.getName().equals("Chat Completion")) {
                llmSpan = span;
            } else if (span.getName().startsWith("callback-span-")) {
                callbackSpans.add(span);
            }
        }

        assertNotNull(llmSpan, "Should have an LLM span named 'Chat Completion'");
        assertEquals(
                callbackCount.get(),
                callbackSpans.size(),
                "Should have one callback span per onPartialResponse invocation");

        String llmSpanId = llmSpan.getSpanId();
        for (var callbackSpan : callbackSpans) {
            assertEquals(
                    llmSpanId,
                    callbackSpan.getParentSpanId(),
                    "Callback span '"
                            + callbackSpan.getName()
                            + "' should be parented under LLM span");
        }

        var attributes = llmSpan.getAttributes();

        var braintrustSpanAttributesJson =
                attributes.get(AttributeKey.stringKey("braintrust.span_attributes"));

        JsonNode spanAttributes = JSON_MAPPER.readTree(braintrustSpanAttributesJson);
        assertEquals("llm", spanAttributes.get("type").asText(), "Span type should be 'llm'");

        String metadataJson = attributes.get(AttributeKey.stringKey("braintrust.metadata"));
        assertNotNull(metadataJson, "Metadata should be present");
        JsonNode metadata = JSON_MAPPER.readTree(metadataJson);
        assertEquals("openai", metadata.get("provider").asText(), "Provider should be 'openai'");

        assertOpenAiIdsCaptured(llmSpan);
        assertEquals(
                OPENAI_LITE_MODEL,
                metadata.get("model").asText(),
                "Model should match the request");

        String metricsJson = attributes.get(AttributeKey.stringKey("braintrust.metrics"));
        assertNotNull(metricsJson, "Metrics should be present");
        JsonNode metrics = JSON_MAPPER.readTree(metricsJson);
        assertTrue(metrics.get("tokens").asLong() > 0, "Total tokens should be > 0");
        assertTrue(metrics.get("prompt_tokens").asLong() > 0, "Prompt tokens should be > 0");
        assertTrue(
                metrics.get("completion_tokens").asLong() > 0, "Completion tokens should be > 0");
        assertTrue(
                metrics.has("time_to_first_token"),
                "Metrics should contain time_to_first_token for streaming");
        assertTrue(
                metrics.get("time_to_first_token").isNumber(),
                "time_to_first_token should be a number");

        String inputJson = attributes.get(AttributeKey.stringKey("braintrust.input_json"));
        assertNotNull(inputJson, "Input should be present");
        JsonNode input = JSON_MAPPER.readTree(inputJson);
        assertTrue(input.isArray(), "Input should be an array");
        assertTrue(input.size() > 0, "Input array should not be empty");
        assertTrue(
                input.get(0).get("content").asText().contains("What is the capital of France"),
                "Input should contain the user message");

        String outputJson = attributes.get(AttributeKey.stringKey("braintrust.output_json"));
        assertNotNull(outputJson, "Output should be present");
        JsonNode output = JSON_MAPPER.readTree(outputJson);
        assertTrue(output.isArray(), "Output should be an array");
        assertTrue(output.size() > 0, "Output array should not be empty");
        JsonNode choice = output.get(0);
        assertNotNull(
                choice.get("message").get("content"),
                "Output should contain the complete streamed response");
        assertNotNull(choice.get("finish_reason"), "Output should have finish_reason");

        // The reconstructed streaming span output should reflect the full response the client
        // received — the instrumentation must feed every SSE event to the accumulator.
        assertSpanOutputReflects(response, llmSpan);
    }

    @Test
    @SneakyThrows
    void testStreamingChatCompletionWithTools() {
        // Auto-instrumentation intercepts OpenAiStreamingChatModel.Builder.build()
        StreamingChatModel model =
                OpenAiStreamingChatModel.builder()
                        .apiKey(testHarness.openAiApiKey())
                        .baseUrl(testHarness.openAiBaseUrl())
                        .modelName(OPENAI_TOOL_MODEL)
                        .temperature(0.0)
                        .build();

        var weatherTool =
                ToolSpecification.builder()
                        .name("get_weather")
                        .description("Get the current weather for a location")
                        .parameters(
                                JsonObjectSchema.builder()
                                        .addStringProperty(
                                                "location",
                                                "The city and state, e.g. San" + " Francisco, CA")
                                        .required("location")
                                        .build())
                        .build();

        var chatRequest =
                ChatRequest.builder()
                        .messages(UserMessage.from("What is the weather in Paris, France?"))
                        .toolSpecifications(weatherTool)
                        .build();

        var future = new CompletableFuture<ChatResponse>();
        model.chat(
                chatRequest,
                new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String token) {}

                    @Override
                    public void onCompleteResponse(ChatResponse response) {
                        future.complete(response);
                    }

                    @Override
                    public void onError(Throwable error) {
                        future.completeExceptionally(error);
                    }
                });
        var response = future.get();

        // The stream must carry tool-call deltas (merged by index) all the way to the span — the
        // original bug dropped tool_calls entirely from streaming reconstruction.
        assertTrue(
                response.aiMessage().hasToolExecutionRequests(),
                "Model should have requested a tool call");

        var llmSpan =
                testHarness.awaitExportedSpans(1).stream()
                        .filter(s -> s.getName().equals("Chat Completion"))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no 'Chat Completion' llm span"));

        assertSpanOutputReflects(response, llmSpan);
    }

    /**
     * Asserts that the llm span's serialized output ({@code braintrust.output_json}) reflects the
     * full response the langchain client received — comparing the reconstructed assistant message
     * against the client's parsed {@link ChatResponse} (content, thinking, and tool calls) rather
     * than hand-asserting individual fields per test. langchain decodes the same stream
     * independently of our accumulator, so agreement is a meaningful end-to-end check.
     */
    @SneakyThrows
    private void assertSpanOutputReflects(ChatResponse clientResponse, SpanData llmSpan) {
        String outputJson =
                llmSpan.getAttributes().get(AttributeKey.stringKey("braintrust.output_json"));
        assertNotNull(outputJson, "Span should have braintrust.output_json");
        JsonNode message = JSON_MAPPER.readTree(outputJson).get(0).get("message");
        assertNotNull(message, "Span output should contain a choice message");

        var aiMessage = clientResponse.aiMessage();

        if (aiMessage.text() != null) {
            assertEquals(
                    aiMessage.text(),
                    message.path("content").asText(),
                    "Span output content should match the client's assistant text");
        }
        if (aiMessage.thinking() != null) {
            assertEquals(
                    aiMessage.thinking(),
                    message.path("reasoning_content").asText(),
                    "Span output reasoning_content should match the client's thinking");
        }
        if (aiMessage.hasToolExecutionRequests()) {
            JsonNode toolCalls = message.get("tool_calls");
            assertNotNull(toolCalls, "Span output should contain tool_calls");
            var requests = aiMessage.toolExecutionRequests();
            assertEquals(
                    requests.size(), toolCalls.size(), "tool_calls count should match the client");
            for (int i = 0; i < requests.size(); i++) {
                var request = requests.get(i);
                JsonNode function = toolCalls.get(i).get("function");
                assertEquals(
                        request.name(), function.get("name").asText(), "tool name should match");
                assertEquals(
                        JSON_MAPPER.readTree(request.arguments()),
                        JSON_MAPPER.readTree(function.get("arguments").asText()),
                        "tool arguments should match");
                if (request.id() != null) {
                    assertEquals(
                            request.id(),
                            toolCalls.get(i).get("id").asText(),
                            "tool id should match");
                }
            }
        }
    }

    @Test
    @SneakyThrows
    void testAiServicesWithTools() {
        // Auto-instrumentation intercepts both OpenAiChatModel.Builder.build() and
        // AiServices.build()
        Assistant assistant =
                AiServices.builder(Assistant.class)
                        .chatModel(
                                OpenAiChatModel.builder()
                                        .apiKey(testHarness.openAiApiKey())
                                        .baseUrl(testHarness.openAiBaseUrl())
                                        .modelName(OPENAI_LITE_MODEL)
                                        .temperature(0.0)
                                        .build())
                        .tools(new WeatherTools())
                        .executeToolsConcurrently()
                        .build();

        var response = assistant.chat("is it hotter in Paris or New York right now?");

        assertNotNull(response);

        var spans = testHarness.awaitExportedSpans(3);
        assertTrue(spans.size() >= 3, "Expected at least 3 spans for AI Services with tools");

        int numServiceMethodSpans = 0;
        int numLLMSpans = 0;
        int numToolCallSpans = 0;

        for (var span : spans) {
            String spanName = span.getName();
            var attributes = span.getAttributes();
            var instrumentation =
                    JSON_MAPPER
                            .readTree(
                                    attributes.get(
                                            AttributeKey.stringKey("braintrust.context_json")))
                            .path("span_origin")
                            .path("instrumentation");
            assertEquals("langchain4j", instrumentation.path("name").asText());
            assertEquals(
                    System.getProperty("braintrust.muzzle.minimumVersion"),
                    instrumentation.path("version").asText(),
                    "span origin version must match the minimum passing muzzle version");

            if (spanName.equals("Assistant.chat")) {
                numServiceMethodSpans++;
            } else if (spanName.equals("Chat Completion")) {
                numLLMSpans++;
                var spanAttributesJson =
                        attributes.get(AttributeKey.stringKey("braintrust.span_attributes"));
                assertNotNull(spanAttributesJson, "LLM span should have span_attributes");
                JsonNode spanAttributes = JSON_MAPPER.readTree(spanAttributesJson);
                assertEquals(
                        "llm", spanAttributes.get("type").asText(), "Span type should be 'llm'");
            } else if (spanName.equals("getWeather")) {
                numToolCallSpans++;
                var spanAttributesJson =
                        attributes.get(AttributeKey.stringKey("braintrust.span_attributes"));
                assertNotNull(spanAttributesJson, "Tool span should have span_attributes");
                JsonNode spanAttributes = JSON_MAPPER.readTree(spanAttributesJson);
                assertEquals(
                        "tool", spanAttributes.get("type").asText(), "Span type should be 'tool'");
            }
        }
        assertEquals(1, numServiceMethodSpans, "should be exactly one service call");
        assertTrue(numLLMSpans >= 2, "should be at least two llm spans");
        assertTrue(numToolCallSpans >= 2, "should be at least two tool call spans");
    }

    /**
     * A builder's tool-executor map lives on the AiServiceContext and outlives build(), and is
     * shared with every service already built from that builder. Re-wrapping entries that are
     * already wrapped would nest a second TracingToolExecutor on each build, so one tool invocation
     * would emit duplicate — and monotonically increasing — tool spans, including through the
     * service returned by the first build.
     */
    @Test
    @SneakyThrows
    void repeatedBuildsDoNotNestToolTracing() {
        var builder =
                AiServices.builder(Assistant.class)
                        .chatModel(
                                OpenAiChatModel.builder()
                                        .apiKey(testHarness.openAiApiKey())
                                        .baseUrl(testHarness.openAiBaseUrl())
                                        .modelName(OPENAI_LITE_MODEL)
                                        .build())
                        .tools(new WeatherTools())
                        .executeToolsConcurrently();

        // Auto-instrumentation wraps on every build(); no request is issued by building.
        builder.build();
        builder.build();
        builder.build();

        Object toolService = walkField(walkField(builder, "context"), "toolService");
        @SuppressWarnings("unchecked")
        var executors =
                (Map<String, ?>)
                        toolService.getClass().getMethod("toolExecutors").invoke(toolService);
        assertFalse(executors.isEmpty(), "precondition: tools should be registered");
        executors.forEach(
                (name, executor) -> {
                    assertInstanceOf(
                            TracingToolExecutor.class, executor, name + " should be instrumented");
                    assertFalse(
                            walkField(executor, "delegate") instanceof TracingToolExecutor,
                            name + " should be wrapped once, not once per build()");
                });

        Object executor = toolService.getClass().getMethod("executor").invoke(toolService);
        assertInstanceOf(
                OtelContextPassingExecutor.class, executor, "executor should pass otel context");
        assertFalse(
                walkField(executor, "underlying") instanceof OtelContextPassingExecutor,
                "concurrent-tool executor should be wrapped once, not once per build()");
    }

    /** Reads a private field declared anywhere in the object's class hierarchy. */
    @SneakyThrows
    private static Object walkField(Object obj, String name) {
        for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
            try {
                var field = c.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(obj);
            } catch (NoSuchFieldException searchSuperclass) {
                // declared further up the hierarchy
            }
        }
        throw new NoSuchFieldException(name);
    }

    /**
     * A chat-completions stream signals an in-stream failure with an SSE frame named {@code error}.
     * LangChain4j hands that to the caller's own error handler and lets the transport finish
     * normally, so this listener's onError is never reached — without retaining the in-band failure
     * the span would be finalized as a success.
     */
    @Test
    @SneakyThrows
    void inBandStreamFailureMarksTheSpanAsAnError() {
        var tracer = testHarness.openTelemetry().getTracer("test-tracer");
        var span = tracer.spanBuilder("Chat Completion").startSpan();
        var listener =
                new WrappedHttpClient.WrappedServerSentEventListener(
                        throwable -> {}, span, "openai", tracer);

        listener.onEvent(
                new ServerSentEvent(
                        null,
                        "{\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
                                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                                + "\"content\":\"\"}}]}"));
        listener.onEvent(
                new ServerSentEvent(
                        "error",
                        "{\"error\":{\"message\":\"The server is overloaded.\","
                                + "\"type\":\"server_error\"}}"));
        // langchain4j closes the stream normally after delivering the failure.
        listener.onClose();

        var exported = testHarness.awaitExportedSpans(1).get(0);
        assertEquals(
                StatusCode.ERROR,
                exported.getStatus().getStatusCode(),
                "a failed generation must not be recorded as a successful span");
        assertEquals("The server is overloaded.", exported.getStatus().getDescription());
    }

    /** The mirror case: a stream that completes normally leaves the span status alone. */
    @Test
    @SneakyThrows
    void healthyStreamLeavesTheSpanStatusUnset() {
        var tracer = testHarness.openTelemetry().getTracer("test-tracer");
        var span = tracer.spanBuilder("Chat Completion").startSpan();
        var listener =
                new WrappedHttpClient.WrappedServerSentEventListener(
                        throwable -> {}, span, "openai", tracer);

        listener.onEvent(
                new ServerSentEvent(
                        null,
                        "{\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
                                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Paris\"},"
                                + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,"
                                + "\"completion_tokens\":1,\"total_tokens\":6}}"));
        listener.onEvent(new ServerSentEvent(null, "[DONE]"));
        listener.onClose();

        var exported = testHarness.awaitExportedSpans(1).get(0);
        assertEquals(StatusCode.UNSET, exported.getStatus().getStatusCode());
    }

    /** AI Service interface for the assistant */
    interface Assistant {
        String chat(String userMessage);
    }

    /** Example tool class with weather-related methods */
    public static class WeatherTools {
        @Tool("Get current weather for a location")
        public String getWeather(String location) {
            return String.format("The weather in %s is sunny with 72°F temperature.", location);
        }

        @Tool("Get weather forecast for next N days")
        public String getForecast(String location, int days) {
            return String.format(
                    "The %d-day forecast for %s: Mostly sunny with temperatures between 65-75°F.",
                    days, location);
        }
    }

    /**
     * Covers both places langchain4j surfaces response headers: {@code execute()} for a blocking
     * call and {@code onOpen()} for an SSE stream. Presence only for the header — OpenAI returns
     * both {@code req_*} and bare UUIDs for it.
     */
    private static void assertOpenAiIdsCaptured(SpanData span) {
        var attributes = span.getAttributes();

        String requestId = attributes.get(AttributeKey.stringKey("x-request-id"));
        assertNotNull(requestId, "x-request-id header must be captured");
        assertFalse(requestId.isBlank(), "x-request-id must not be blank");

        String responseId = attributes.get(AttributeKey.stringKey("response_id"));
        assertNotNull(responseId, "response_id must be captured from the response body");
        assertTrue(
                responseId.startsWith("resp_") || responseId.startsWith("chatcmpl-"),
                "unexpected response_id: " + responseId);
    }
}
