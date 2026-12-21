package dev.braintrust.trace;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.braintrust.TestHarness;
import dev.braintrust.UnitTestSpanExporter;
import dev.braintrust.config.BraintrustConfig;
import dev.braintrust.json.BraintrustJsonMapper;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

public class BraintrustTracingTest {
    @Test
    void instrumentationInfoIsPresent() {
        assertNotNull(BraintrustTracing.INSTRUMENTATION_NAME);
        assertFalse(BraintrustTracing.INSTRUMENTATION_NAME.isEmpty());
        var gradleSdkVersion = System.getenv("GRADLE_SDK_VERSION");
        assertNotNull(gradleSdkVersion);
        assertFalse(gradleSdkVersion.isEmpty());
        assertEquals(gradleSdkVersion, BraintrustTracing.INSTRUMENTATION_VERSION);
    }

    @Test
    void otlpTracesAndLogsSendSdkAndExporterUserAgent() {
        var server = new WireMockServer(wireMockConfig().dynamicPort());
        server.start();
        try {
            var config =
                    BraintrustConfig.builder()
                            .apiKey("test-key")
                            .apiUrl(server.baseUrl())
                            .defaultProjectName("test-project")
                            .build();
            server.stubFor(post(urlEqualTo(config.tracesPath())).willReturn(ok()));
            server.stubFor(post(urlEqualTo(config.logsPath())).willReturn(ok()));

            try (var sdk = (OpenTelemetrySdk) BraintrustTracing.of(config, false)) {
                sdk.getTracer("test").spanBuilder("test span").startSpan().end();
                sdk.getLogsBridge().get("test").logRecordBuilder().setBody("test log").emit();

                assertTrue(
                        sdk.getSdkTracerProvider()
                                .forceFlush()
                                .join(5, TimeUnit.SECONDS)
                                .isSuccess());
                assertTrue(
                        sdk.getSdkLoggerProvider()
                                .forceFlush()
                                .join(5, TimeUnit.SECONDS)
                                .isSuccess());
            }

            var sdkProduct = "braintrust-sdk-java/" + System.getenv("GRADLE_SDK_VERSION");
            for (var path : new String[] {config.tracesPath(), config.logsPath()}) {
                var requests = server.findAll(postRequestedFor(urlEqualTo(path)));
                assertEquals(1, requests.size());
                var headers = requests.get(0).getHeaders();
                assertEquals(List.of(sdkProduct), headers.getHeader("X-BT-User-Agent").values());
                assertTrue(
                        headers.getHeader("User-Agent")
                                .firstValue()
                                .startsWith("OTel-OTLP-Exporter-Java/"));
                assertFalse(
                        headers.getHeader("User-Agent")
                                .firstValue()
                                .contains("braintrust-sdk-java/"));
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void globalBTTracing() {
        var testHarness = TestHarness.setup();
        doSimpleOtelTrace(BraintrustTracing.getTracer());
        var spans = testHarness.awaitExportedSpans();
        assertEquals(1, spans.size());
        assertEquals(true, spans.get(0).getAttributes().get(AttributeKey.booleanKey("unit-test")));
    }

    @Test
    void customBTTracing() {
        var testHarness = TestHarness.setup();
        // TestHarness already sets up custom BT tracing with openTelemetryEnable
        // We just need to verify it works with a custom tracer
        doSimpleOtelTrace(testHarness.openTelemetry().getTracer("some-instrumentation"));
        var spans = testHarness.awaitExportedSpans();
        assertEquals(1, spans.size());
        assertEquals(true, spans.get(0).getAttributes().get(AttributeKey.booleanKey("unit-test")));
    }

    @Test
    void spanProcessorAddsParentFromConfig() {
        var testHarness = TestHarness.setup();
        // Verify that BraintrustSpanProcessor automatically adds the braintrust.parent
        // attribute from the config when no parent is explicitly set on the span
        doSimpleOtelTrace(testHarness.openTelemetry().getTracer("my tracer"));
        var spans = testHarness.awaitExportedSpans();
        assertEquals(1, spans.size());
        var span = spans.get(0);

        // The span should have the braintrust.parent attribute set from the config
        var parentAttribute = span.getAttributes().get(AttributeKey.stringKey("braintrust.parent"));
        assertNotNull(
                parentAttribute,
                "braintrust.parent attribute should be set by BraintrustSpanProcessor");
        assertEquals(
                "project_name:" + TestHarness.defaultProjectName(),
                parentAttribute,
                "braintrust.parent should be set from the config's default project name");
    }

    @Test
    void filterAISpansDropsNonAISpans() {
        // Build a tracer where the BraintrustSpanProcessor wraps a test exporter,
        // so the filter in onEnd() gates what the exporter receives.
        var config =
                BraintrustConfig.builder()
                        .apiKey("test-key")
                        .apiUrl("http://localhost:1234")
                        .filterAISpans(true)
                        .build();

        var spanExporter = new UnitTestSpanExporter();
        var processor =
                new BraintrustSpanProcessor(config, SimpleSpanProcessor.create(spanExporter));
        var tracerProvider = SdkTracerProvider.builder().addSpanProcessor(processor).build();
        var tracer = tracerProvider.get("test");

        // Non-AI span — should be filtered out
        var nonAiSpan = tracer.spanBuilder("http-call").startSpan();
        nonAiSpan.setAttribute("http.method", "GET");
        nonAiSpan.end();

        // Span with no attributes — should be filtered out
        var emptySpan = tracer.spanBuilder("empty-span").startSpan();
        emptySpan.end();

        // Substring non-match — should be filtered out
        var substringSpan = tracer.spanBuilder("not-ai").startSpan();
        substringSpan.setAttribute("zbraintrust.foo", "bar");
        substringSpan.end();

        // AI span with attribute set AFTER startSpan — should pass the filter
        var aiSpan = tracer.spanBuilder("llm-call").startSpan();
        aiSpan.setAttribute("gen_ai.model", "gpt-4");
        aiSpan.end();

        tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
        var spans = spanExporter.getFinishedSpanItems();

        assertEquals(1, spans.size(), "Only the AI span should be exported");
        assertEquals("llm-call", spans.get(0).getName());
    }

    @Test
    void spanOriginMergesWithContextJsonSetAfterSpanStart() throws Exception {
        var config =
                BraintrustConfig.builder()
                        .apiKey("test-key")
                        .apiUrl("http://localhost:1234")
                        .build();

        var spanExporter = new UnitTestSpanExporter();
        var processor =
                new BraintrustSpanProcessor(config, SimpleSpanProcessor.create(spanExporter));
        var tracerProvider = SdkTracerProvider.builder().addSpanProcessor(processor).build();
        var tracer = tracerProvider.get("springai", "2.0.0");

        var span = tracer.spanBuilder("late-context").startSpan();
        span.setAttribute(
                "braintrust.context_json", "{\"metadata\":{\"source\":\"late-attribute\"}}");
        span.end();

        tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
        var spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        var contextJson =
                spans.get(0).getAttributes().get(AttributeKey.stringKey("braintrust.context_json"));
        assertNotNull(contextJson);
        var context = BraintrustJsonMapper.get().readValue(contextJson, Map.class);
        assertEquals("late-attribute", ((Map<?, ?>) context.get("metadata")).get("source"));
        var spanOrigin = (Map<?, ?>) context.get("span_origin");
        assertEquals("braintrust.sdk.java", spanOrigin.get("name"));
        assertEquals(
                Map.of("name", "springai", "version", "2.0.0"), spanOrigin.get("instrumentation"));
        assertEquals(BraintrustTracing.INSTRUMENTATION_VERSION, spanOrigin.get("version"));
        tracerProvider.close();
    }

    @Test
    void spanOriginPreservesExplicitInstrumentationWithoutMixingVersions() throws Exception {
        var config = BraintrustConfig.builder().apiKey("test-key").build();
        var exporter = new UnitTestSpanExporter();
        try (var provider =
                SdkTracerProvider.builder()
                        .addSpanProcessor(
                                new BraintrustSpanProcessor(
                                        config, SimpleSpanProcessor.create(exporter)))
                        .build()) {
            var span = provider.get("springai", "2.0.0").spanBuilder("custom-origin").startSpan();
            span.setAttribute(
                    BraintrustSpanProcessor.CONTEXT_JSON,
                    """
                    {"span_origin":{"instrumentation":{"name":"custom"},"environment":{"name":"test"}}}
                    """);
            span.end();

            var origin =
                    BraintrustJsonMapper.get()
                            .readTree(
                                    exporter.getFinishedSpanItems()
                                            .get(0)
                                            .getAttributes()
                                            .get(BraintrustSpanProcessor.CONTEXT_JSON))
                            .path("span_origin");
            assertEquals(
                    BraintrustJsonMapper.get().readTree("{\"name\":\"custom\"}"),
                    origin.path("instrumentation"));
            assertEquals("test", origin.path("environment").path("name").asText());
        }
    }

    @Test
    void spanOriginOmitsUnknownInstrumentationVersion() throws Exception {
        var config = BraintrustConfig.builder().apiKey("test-key").build();
        var exporter = new UnitTestSpanExporter();
        try (var provider =
                SdkTracerProvider.builder()
                        .addSpanProcessor(
                                new BraintrustSpanProcessor(
                                        config, SimpleSpanProcessor.create(exporter)))
                        .build()) {
            provider.get("custom-tracer").spanBuilder("unversioned").startSpan().end();

            var instrumentation =
                    BraintrustJsonMapper.get()
                            .readTree(
                                    exporter.getFinishedSpanItems()
                                            .get(0)
                                            .getAttributes()
                                            .get(BraintrustSpanProcessor.CONTEXT_JSON))
                            .path("span_origin")
                            .path("instrumentation");
            assertEquals(
                    BraintrustJsonMapper.get().readTree("{\"name\":\"custom-tracer\"}"),
                    instrumentation);
        }
    }

    private void doSimpleOtelTrace(Tracer tracer) {
        // use tracer to create a simple trace with a root span and a child span
        var span = tracer.spanBuilder("unit-test-root").startSpan();
        try (var ignored = span.makeCurrent()) {
            span.setAttribute("unit-test", true);
        } finally {
            span.end();
        }
    }
}
