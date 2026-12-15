package dev.braintrust.instrumentation.genai.v1_18_0;

import static dev.braintrust.TestModels.GEMINI_LITE_MODEL;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.ListBatchJobsConfig;
import dev.braintrust.TestHarness;
import dev.braintrust.instrumentation.Instrumenter;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import java.util.List;
import lombok.SneakyThrows;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class BraintrustGenAITest {
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    @BeforeAll
    public static void beforeAll() {
        var instrumentation = ByteBuddyAgent.install();
        Instrumenter.install(instrumentation, BraintrustGenAITest.class.getClassLoader());
    }

    private TestHarness testHarness;

    @BeforeEach
    void beforeEach() {
        testHarness = TestHarness.setup();
    }

    @Test
    void testBatchList() {
        var geminiClient =
                new Client.Builder()
                        .apiKey(testHarness.googleApiKey())
                        .httpOptions(
                                HttpOptions.builder().baseUrl(testHarness.googleBaseUrl()).build())
                        .build();
        var parent =
                testHarness
                        .openTelemetry()
                        .getTracer("batch-test")
                        .spanBuilder("parent")
                        .startSpan();
        try (var ignored = parent.makeCurrent()) {
            var pager =
                    geminiClient.batches.list(ListBatchJobsConfig.builder().pageSize(1).build());
            // Read only the first page; iterating the pager would fetch subsequent pages.
            var page = pager.page();
            assertTrue(page.size() <= 1);
            for (var batch : page) {
                assertTrue(batch.name().orElseThrow().startsWith("batches/"));
            }
        } finally {
            parent.end();
        }

        var spans = testHarness.awaitExportedSpans(2);
        assertEquals(2, spans.size(), "one parent and one ended http span, no LLM/tool children");
        var span =
                spans.stream()
                        .filter(s -> s.getName().equals("google.http"))
                        .findFirst()
                        .orElseThrow();
        assertTrue(span.hasEnded());
        assertEquals(parent.getSpanContext().getSpanId(), span.getParentSpanId());
        assertEquals(parent.getSpanContext().getTraceId(), span.getTraceId());
        assertEquals(StatusCode.OK, span.getStatus().getStatusCode());
        assertTrue(span.getEvents().isEmpty());
        for (String attribute :
                List.of(
                        "braintrust.span_attributes",
                        "braintrust.input_json",
                        "braintrust.output_json",
                        "braintrust.metadata",
                        "braintrust.metrics")) {
            assertNull(span.getAttributes().get(AttributeKey.stringKey(attribute)), attribute);
        }
    }

    @Test
    @SneakyThrows
    void testWrapGemini() {
        HttpOptions httpOptions =
                HttpOptions.builder().baseUrl(testHarness.googleBaseUrl()).build();

        var geminiClient =
                new Client.Builder()
                        .apiKey(testHarness.googleApiKey())
                        .httpOptions(httpOptions)
                        .build();

        var config = GenerateContentConfig.builder().temperature(0.0f).maxOutputTokens(50).build();

        var response =
                geminiClient.models.generateContent(
                        GEMINI_LITE_MODEL, "What is the capital of France?", config);

        // Verify the response
        assertNotNull(response);
        assertNotNull(response.text());

        // Verify spans were exported
        var spans = testHarness.awaitExportedSpans();
        assertEquals(1, spans.size(), "Expected exactly 1 span to be created");
        var span = spans.get(0);
        var instrumentation =
                JSON_MAPPER
                        .readTree(
                                span.getAttributes()
                                        .get(AttributeKey.stringKey("braintrust.context_json")))
                        .path("span_origin")
                        .path("instrumentation");
        assertEquals("genai", instrumentation.path("name").asText());
        assertEquals(
                System.getProperty("braintrust.muzzle.minimumVersion"),
                instrumentation.path("version").asText(),
                "span origin version must match the minimum passing muzzle version");

        // Verify span name matches the operation
        assertEquals("generate_content", span.getName());

        // Verify braintrust.metadata contains provider and model
        String metadataJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.metadata"));
        assertNotNull(metadataJson, "braintrust.metadata should be set");
        var metadata = JSON_MAPPER.readTree(metadataJson);
        assertEquals("google", metadata.get("provider").asText());
        assertEquals(GEMINI_LITE_MODEL, metadata.get("model").asText());
        assertEquals(0.0, metadata.get("temperature").asDouble());
        assertEquals(50, metadata.get("maxOutputTokens").asInt());

        // Verify braintrust.metrics contains token counts
        String metricsJson = span.getAttributes().get(AttributeKey.stringKey("braintrust.metrics"));
        assertNotNull(metricsJson, "braintrust.metrics should be set");
        var metrics = JSON_MAPPER.readTree(metricsJson);
        assertTrue(metrics.get("prompt_tokens").asInt() > 0, "prompt_tokens should be > 0");
        assertTrue(metrics.get("completion_tokens").asInt() > 0, "completion_tokens should be > 0");
        assertTrue(metrics.get("tokens").asInt() > 0, "tokens should be > 0");

        // Verify braintrust.span_attributes marks this as an LLM span
        String spanAttributesJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.span_attributes"));
        assertNotNull(spanAttributesJson, "braintrust.span_attributes should be set");
        var spanAttributes = JSON_MAPPER.readTree(spanAttributesJson);
        assertEquals("llm", spanAttributes.get("type").asText());

        // Verify braintrust.input_json contains the request
        String inputJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.input_json"));
        assertNotNull(inputJson, "braintrust.input_json should be set");
        var input = JSON_MAPPER.readTree(inputJson);
        assertEquals(GEMINI_LITE_MODEL, input.get("model").asText());
        assertTrue(input.has("contents"), "input should have contents");
        assertTrue(input.has("config"), "input should have config");

        // Verify braintrust.output_json contains the response
        String outputJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.output_json"));
        assertNotNull(outputJson, "braintrust.output_json should be set");
        var output = JSON_MAPPER.readTree(outputJson);
        assertTrue(output.has("candidates"), "output should have candidates");
        assertNotNull(output.get("candidates").get(0).get("finishReason"));
        assertNotNull(
                output.get("candidates").get(0).get("content").get("parts").get(0).get("text"));
    }

    @Test
    @SneakyThrows
    void testWrapGeminiAsync() {
        HttpOptions httpOptions =
                HttpOptions.builder().baseUrl(testHarness.googleBaseUrl()).build();

        var geminiClient =
                new Client.Builder()
                        .apiKey(testHarness.googleApiKey())
                        .httpOptions(httpOptions)
                        .build();

        var config = GenerateContentConfig.builder().temperature(0.0f).maxOutputTokens(50).build();

        // Call async method and wait for completion
        var responseFuture =
                geminiClient.async.models.generateContent(
                        GEMINI_LITE_MODEL, "What is the capital of Germany?", config);

        var response = responseFuture.get(); // Wait for completion

        // Verify the response
        assertNotNull(response);
        assertNotNull(response.text());

        // Verify spans were exported
        var spans = testHarness.awaitExportedSpans();
        assertEquals(1, spans.size(), "Expected exactly 1 span to be created");
        var span = spans.get(0);
        var instrumentation =
                JSON_MAPPER
                        .readTree(
                                span.getAttributes()
                                        .get(AttributeKey.stringKey("braintrust.context_json")))
                        .path("span_origin")
                        .path("instrumentation");
        assertEquals("genai", instrumentation.path("name").asText());
        assertEquals(
                System.getProperty("braintrust.muzzle.minimumVersion"),
                instrumentation.path("version").asText(),
                "span origin version must match the minimum passing muzzle version");

        // Verify span name matches the operation
        assertEquals("generate_content", span.getName());

        // Verify braintrust.metadata contains provider and model
        String metadataJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.metadata"));
        assertNotNull(metadataJson, "braintrust.metadata should be set");
        var metadata = JSON_MAPPER.readTree(metadataJson);
        assertEquals("google", metadata.get("provider").asText());
        assertEquals(GEMINI_LITE_MODEL, metadata.get("model").asText());
        assertEquals(0.0, metadata.get("temperature").asDouble());
        assertEquals(50, metadata.get("maxOutputTokens").asInt());

        // Verify braintrust.metrics contains token counts
        String metricsJson = span.getAttributes().get(AttributeKey.stringKey("braintrust.metrics"));
        assertNotNull(metricsJson, "braintrust.metrics should be set");
        var metrics = JSON_MAPPER.readTree(metricsJson);
        assertTrue(metrics.get("prompt_tokens").asInt() > 0, "prompt_tokens should be > 0");
        assertTrue(metrics.get("completion_tokens").asInt() > 0, "completion_tokens should be > 0");
        assertTrue(metrics.get("tokens").asInt() > 0, "tokens should be > 0");

        // Verify braintrust.span_attributes marks this as an LLM span
        String spanAttributesJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.span_attributes"));
        assertNotNull(spanAttributesJson, "braintrust.span_attributes should be set");
        var spanAttributes = JSON_MAPPER.readTree(spanAttributesJson);
        assertEquals("llm", spanAttributes.get("type").asText());

        // Verify braintrust.input_json contains the request
        String inputJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.input_json"));
        assertNotNull(inputJson, "braintrust.input_json should be set");
        var input = JSON_MAPPER.readTree(inputJson);
        assertEquals(GEMINI_LITE_MODEL, input.get("model").asText());
        assertTrue(input.has("contents"), "input should have contents");
        assertTrue(input.has("config"), "input should have config");

        // Verify braintrust.output_json contains the response
        String outputJson =
                span.getAttributes().get(AttributeKey.stringKey("braintrust.output_json"));
        assertNotNull(outputJson, "braintrust.output_json should be set");
        var output = JSON_MAPPER.readTree(outputJson);
        assertTrue(output.has("candidates"), "output should have candidates");
        assertNotNull(output.get("candidates").get(0).get("finishReason"));
        assertNotNull(
                output.get("candidates").get(0).get("content").get("parts").get(0).get("text"));
    }
}
