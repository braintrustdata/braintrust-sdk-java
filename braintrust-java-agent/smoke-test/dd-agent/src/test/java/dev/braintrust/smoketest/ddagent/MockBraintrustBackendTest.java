package dev.braintrust.smoketest.ddagent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.proto.collector.trace.v1.ExportTracePartialSuccess;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MockBraintrustBackendTest {
    private static final String CREDENTIAL = "Bearer secret-test-credential";
    private static final String PROJECT = "project_id:test-project";
    private static final String RESPONSE_SECRET = "private-upstream-response";
    private static final String URL_SECRET = "private-url-token";
    private static final String TRACE_ID = "0123456789abcdeffedcba9876543210";
    private static final String SPAN_ID = "0123456789abcdef";
    private static final String PARENT_ID = "fedcba9876543210";

    private final HttpClient client =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
    private final List<MockBraintrustBackend> backends = new ArrayList<>();
    private final List<HttpServer> upstreams = new ArrayList<>();
    private final ExecutorService waiters = Executors.newFixedThreadPool(2);

    @AfterEach
    void closeServers() {
        for (var backend : backends) backend.stop();
        for (var upstream : upstreams) upstream.stop(0);
        waiters.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(classes = {DdAgentSmokeTest.class, DdNoOtelSmokeTest.class})
    void smokeProcessExitsWhenBackendPortIsOccupied(Class<?> mainClass, @TempDir Path temporary)
            throws Exception {
        try (var occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            var output = temporary.resolve("smoke.log");
            var command =
                    new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-Dbraintrust.smoketest.dd.mock.port=0",
                            "-Dbraintrust.smoketest.bt.mock.port=" + occupied.getLocalPort(),
                            "-cp",
                            System.getProperty("smokeTestClasspath"),
                            mainClass.getName());
            for (String variable :
                    List.of(
                            "JAVA_TOOL_OPTIONS",
                            "JDK_JAVA_OPTIONS",
                            "_JAVA_OPTIONS",
                            "BT_AGENT_EXPECTED")) {
                command.environment().remove(variable);
            }
            var process = command.redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                boolean exited = process.waitFor(5, TimeUnit.SECONDS);
                String log = Files.readString(output);
                assertTrue(exited, "Smoke JVM stayed alive after a startup failure:\n" + log);
                assertNotEquals(0, process.exitValue(), log);
                assertTrue(log.contains("java.net.BindException"), log);
            } finally {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void forwardsOriginalGzipAndOnlyExporterHeadersAndCapturesCompleteSpans() throws Exception {
        var observed = new CompletableFuture<ObservedRequest>();
        byte[] accepted =
                ExportTraceServiceResponse.newBuilder()
                        .setPartialSuccess(
                                ExportTracePartialSuccess.newBuilder().setErrorMessage("warning"))
                        .build()
                        .toByteArray();
        var upstream =
                startUpstream(
                        exchange -> {
                            observed.complete(
                                    new ObservedRequest(
                                            exchange.getRequestMethod(),
                                            exchange.getRequestURI().getPath(),
                                            exchange.getRequestBody().readAllBytes(),
                                            exchange.getRequestHeaders()));
                            exchange.sendResponseHeaders(200, accepted.length);
                            exchange.getResponseBody().write(accepted);
                            exchange.close();
                        });
        var backend = startBackend(endpoint(upstream));
        byte[] decoded = traces();
        byte[] compressed = gzip(decoded);
        var response =
                client.send(
                        request(backend, compressed)
                                .header("Content-Encoding", "gzip")
                                .header("X-Do-Not-Forward", "private-local-header")
                                .header("Cookie", "private-local-cookie")
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        var forwarded = observed.get(2, TimeUnit.SECONDS);
        assertEquals("POST", forwarded.method());
        assertEquals("/otel/v1/traces", forwarded.path());
        assertArrayEquals(compressed, forwarded.body());
        assertEquals("application/x-protobuf", forwarded.headers().getFirst("Content-Type"));
        assertEquals("gzip", forwarded.headers().getFirst("Content-Encoding"));
        assertEquals(CREDENTIAL, forwarded.headers().getFirst("Authorization"));
        assertEquals(PROJECT, forwarded.headers().getFirst("x-bt-parent"));
        assertNull(forwarded.headers().getFirst("X-Do-Not-Forward"));
        assertNull(forwarded.headers().getFirst("Cookie"));
        assertTrue(backend.awaitTraces(0, TimeUnit.SECONDS));
        assertTrue(backend.awaitSpan("child", 0, TimeUnit.SECONDS));
        assertEquals(1, backend.traceRequestCount());
        var captured = backend.getTraceRequests().get(0);
        assertArrayEquals(decoded, captured.body);
        assertEquals(CREDENTIAL, captured.authorization());
        assertEquals(PROJECT, captured.btParent());
        assertEquals(List.of("root", "child"), captured.spans.stream().map(s -> s.name).toList());
        var span = backend.findSpanByName("child");
        assertEquals(TRACE_ID, span.traceId);
        assertEquals(SPAN_ID, span.spanId);
        assertEquals(PARENT_ID, span.parentSpanId);
        assertEquals(Span.SpanKind.SPAN_KIND_CLIENT, span.kind);
        assertEquals(123456789L, span.startTimeUnixNano);
        assertEquals(123456999L, span.endTimeUnixNano);
        assertEquals("value", span.stringAttr("text"));
        assertEquals(Boolean.TRUE, span.boolAttr("flag"));
        assertEquals(Long.valueOf(42), span.longAttr("count"));
        assertEquals(1.25, span.attributes.get("ratio"));
        assertEquals(Status.StatusCode.STATUS_CODE_ERROR_VALUE, span.statusCode);
        assertEquals("span failure", span.statusMessage);
    }

    @Test
    void waitsForUpstreamAcceptanceBeforePublishingOrWakingWaiters() throws Exception {
        var received = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var upstream =
                startUpstream(
                        exchange -> {
                            exchange.getRequestBody().readAllBytes();
                            received.countDown();
                            try {
                                if (!release.await(5, TimeUnit.SECONDS)) return;
                                exchange.sendResponseHeaders(204, -1);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                exchange.close();
                            }
                        });
        var backend = startBackend(endpoint(upstream));
        Future<Boolean> traces = waiters.submit(() -> backend.awaitTraces(5, TimeUnit.SECONDS));
        Future<Boolean> span =
                waiters.submit(() -> backend.awaitSpan("child", 5, TimeUnit.SECONDS));
        var response =
                client.sendAsync(
                        request(backend, traces()).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        try {
            assertTrue(received.await(2, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> traces.get(100, TimeUnit.MILLISECONDS));
            assertThrows(TimeoutException.class, () -> span.get(100, TimeUnit.MILLISECONDS));
            assertEquals(0, backend.traceRequestCount());
            assertNull(backend.findSpanByName("child"));
            assertFalse(backend.awaitTraces(0, TimeUnit.SECONDS));
            assertFalse(backend.awaitSpan("child", 0, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(traces.get(2, TimeUnit.SECONDS));
        assertTrue(span.get(2, TimeUnit.SECONDS));
        assertEquals(200, response.get(2, TimeUnit.SECONDS).statusCode());
        assertFalse(backend.awaitSpan("missing", 1, TimeUnit.MILLISECONDS));
    }

    @Test
    void rejectsNonSuccessResponsesWithoutExposingSecrets() throws Exception {
        for (int status : List.of(401, 503)) {
            var received = new AtomicInteger();
            var upstream =
                    startUpstream(
                            exchange -> {
                                received.incrementAndGet();
                                exchange.getRequestBody().readAllBytes();
                                byte[] body =
                                        (RESPONSE_SECRET + CREDENTIAL)
                                                .getBytes(StandardCharsets.UTF_8);
                                exchange.sendResponseHeaders(status, body.length);
                                exchange.getResponseBody().write(body);
                                exchange.close();
                            });
            var failure = assertProxyFailure(startBackend(endpoint(upstream)));
            assertTrue(failure.getMessage().contains("HTTP " + status));
            assertEquals(1, received.get());
        }
    }

    @Test
    void rejectsRedirectWithoutFollowingItOrLeakingAuthorization() throws Exception {
        var redirected = new AtomicInteger();
        var received = new AtomicInteger();
        var upstream =
                startUpstream(
                        exchange -> {
                            exchange.getRequestBody().readAllBytes();
                            if (exchange.getRequestURI().getPath().equals("/redirect-target")) {
                                redirected.incrementAndGet();
                                exchange.sendResponseHeaders(200, -1);
                            } else {
                                received.incrementAndGet();
                                exchange.getResponseHeaders().set("Location", "/redirect-target");
                                exchange.sendResponseHeaders(307, -1);
                            }
                            exchange.close();
                        });
        var failure = assertProxyFailure(startBackend(endpoint(upstream)));
        assertTrue(failure.getMessage().contains("HTTP 307"));
        assertEquals(1, received.get());
        assertEquals(0, redirected.get());
    }

    @Test
    void rejectsPartialSuccessAndKeepsFirstFailureEvenAfterLaterAcceptance() throws Exception {
        var received = new AtomicInteger();
        byte[] rejected =
                ExportTraceServiceResponse.newBuilder()
                        .setPartialSuccess(
                                ExportTracePartialSuccess.newBuilder()
                                        .setRejectedSpans(1)
                                        .setErrorMessage(RESPONSE_SECRET + CREDENTIAL))
                        .build()
                        .toByteArray();
        var upstream =
                startUpstream(
                        exchange -> {
                            exchange.getRequestBody().readAllBytes();
                            if (received.incrementAndGet() == 1) {
                                exchange.sendResponseHeaders(200, rejected.length);
                                exchange.getResponseBody().write(rejected);
                            } else {
                                exchange.sendResponseHeaders(200, -1);
                            }
                            exchange.close();
                        });
        var backend = startBackend(endpoint(upstream));
        var firstFailure = assertProxyFailure(backend);
        assertTrue(firstFailure.getMessage().contains("rejected spans"));
        assertEquals(
                200,
                client.send(
                                request(backend, traces()).build(),
                                HttpResponse.BodyHandlers.discarding())
                        .statusCode());
        assertEquals(1, backend.traceRequestCount());
        assertSame(
                firstFailure,
                assertThrows(
                        IllegalStateException.class,
                        () -> backend.awaitTraces(0, TimeUnit.SECONDS)));
        assertSame(
                firstFailure,
                assertThrows(
                        IllegalStateException.class,
                        () -> backend.awaitSpan("child", 0, TimeUnit.SECONDS)));
    }

    @Test
    void laterFailureOverridesAlreadySatisfiedTraceAndSpanWaits() throws Exception {
        var received = new AtomicInteger();
        var upstream =
                startUpstream(
                        exchange -> {
                            exchange.getRequestBody().readAllBytes();
                            exchange.sendResponseHeaders(
                                    received.incrementAndGet() == 1 ? 200 : 403, -1);
                            exchange.close();
                        });
        var backend = startBackend(endpoint(upstream));
        assertEquals(
                200,
                client.send(
                                request(backend, traces()).build(),
                                HttpResponse.BodyHandlers.discarding())
                        .statusCode());
        assertTrue(backend.awaitTraces(0, TimeUnit.SECONDS));
        assertTrue(backend.awaitSpan("child", 0, TimeUnit.SECONDS));

        assertEquals(
                502,
                client.send(
                                request(backend, traces()).build(),
                                HttpResponse.BodyHandlers.discarding())
                        .statusCode());
        assertEquals(1, backend.traceRequestCount());
        assertThrows(IllegalStateException.class, () -> backend.awaitTraces(0, TimeUnit.SECONDS));
        assertThrows(
                IllegalStateException.class, () -> backend.awaitSpan("child", 0, TimeUnit.SECONDS));
    }

    @Test
    void rejectsInvalidProtobufResponseWithoutExposingItsBody() throws Exception {
        var upstream =
                startUpstream(
                        exchange -> {
                            exchange.getRequestBody().readAllBytes();
                            byte[] invalid =
                                    ("\0" + RESPONSE_SECRET + CREDENTIAL)
                                            .getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(200, invalid.length);
                            exchange.getResponseBody().write(invalid);
                            exchange.close();
                        });
        var failure = assertProxyFailure(startBackend(endpoint(upstream)));
        assertTrue(failure.getMessage().contains("invalid OTLP protobuf"));
    }

    @Test
    void connectionFailureWakesWaitersWithoutExposingEndpoint() throws Exception {
        var upstream = startUpstream(exchange -> exchange.close());
        URI unavailable = endpoint(upstream);
        upstream.stop(0);
        var failure = assertProxyFailure(startBackend(unavailable));
        assertFalse(failure.getMessage().contains(unavailable.toString()));
    }

    @Test
    void originalConstructorStillCapturesLocallyAndSupportsSpanWaits() throws Exception {
        var backend = new MockBraintrustBackend(1, 0);
        backends.add(backend);
        backend.start();
        assertFalse(backend.awaitTraces(1, TimeUnit.MILLISECONDS));
        var span = waiters.submit(() -> backend.awaitSpan("child", 5, TimeUnit.SECONDS));
        byte[] decoded = traces();
        var response =
                client.send(
                        request(backend, gzip(decoded)).header("Content-Encoding", "gzip").build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode());
        assertEquals(0, response.body().length);
        assertTrue(backend.awaitTraces(0, TimeUnit.SECONDS));
        assertTrue(span.get(2, TimeUnit.SECONDS));
        assertArrayEquals(decoded, backend.getTraceRequests().get(0).body);
        assertEquals(2, backend.getAllSpans().size());
        assertFalse(backend.awaitSpan("missing", 1, TimeUnit.MILLISECONDS));
    }

    @Test
    void proxyModeStillCapturesLogsWithoutForwardingThem() throws Exception {
        var received = new AtomicInteger();
        var upstream =
                startUpstream(
                        exchange -> {
                            received.incrementAndGet();
                            exchange.sendResponseHeaders(200, -1);
                            exchange.close();
                        });
        var backend = startBackend(endpoint(upstream));
        byte[] logs = {1, 2, 3};
        var response =
                client.send(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + backend.getPort()
                                                        + "/otel/v1/logs"))
                                .timeout(Duration.ofSeconds(5))
                                .POST(HttpRequest.BodyPublishers.ofByteArray(logs))
                                .build(),
                        HttpResponse.BodyHandlers.discarding());
        assertEquals(200, response.statusCode());
        assertEquals(0, received.get());
        assertEquals(0, backend.traceRequestCount());
        assertEquals(1, backend.logRequestCount());
        assertArrayEquals(logs, backend.getLogRequests().get(0).body);
        assertFalse(backend.awaitTraces(0, TimeUnit.SECONDS));
    }

    private IllegalStateException assertProxyFailure(MockBraintrustBackend backend)
            throws Exception {
        var started = new CountDownLatch(2);
        var traceFailure =
                waiters.submit(
                        () -> {
                            started.countDown();
                            return assertThrows(
                                    IllegalStateException.class,
                                    () -> backend.awaitTraces(30, TimeUnit.SECONDS));
                        });
        var spanFailure =
                waiters.submit(
                        () -> {
                            started.countDown();
                            return assertThrows(
                                    IllegalStateException.class,
                                    () -> backend.awaitSpan("child", 30, TimeUnit.SECONDS));
                        });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        var response =
                client.send(
                        request(backend, traces()).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(502, response.statusCode());
        assertEquals(0, response.body().length);
        var failure = traceFailure.get(2, TimeUnit.SECONDS);
        assertSame(failure, spanFailure.get(2, TimeUnit.SECONDS));
        assertEquals(0, backend.traceRequestCount());
        assertTrue(backend.getAllSpans().isEmpty());
        assertSame(
                failure,
                assertThrows(
                        IllegalStateException.class,
                        () -> backend.awaitTraces(0, TimeUnit.SECONDS)));
        var diagnostic = new StringWriter();
        failure.printStackTrace(new PrintWriter(diagnostic));
        assertFalse(diagnostic.toString().contains(CREDENTIAL));
        assertFalse(diagnostic.toString().contains(RESPONSE_SECRET));
        assertFalse(diagnostic.toString().contains(URL_SECRET));
        assertNull(failure.getCause());
        return failure;
    }

    private MockBraintrustBackend startBackend(URI upstream) throws Exception {
        var backend = new MockBraintrustBackend(1, 0, upstream);
        backends.add(backend);
        backend.start();
        return backend;
    }

    private HttpServer startUpstream(HttpHandler handler) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreams.add(server);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static URI endpoint(HttpServer server) {
        return URI.create(
                "http://127.0.0.1:"
                        + server.getAddress().getPort()
                        + "/otel/v1/traces?token="
                        + URL_SECRET);
    }

    private static HttpRequest.Builder request(MockBraintrustBackend backend, byte[] body) {
        return HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + backend.getPort() + "/otel/v1/traces"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-protobuf")
                .header("Authorization", CREDENTIAL)
                .header("x-bt-parent", PROJECT)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    }

    private static byte[] gzip(byte[] body) throws Exception {
        var output = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(output)) {
            gzip.write(body);
        }
        return output.toByteArray();
    }

    private static byte[] traces() {
        var root =
                Span.newBuilder()
                        .setName("root")
                        .setTraceId(bytes(TRACE_ID))
                        .setSpanId(bytes(PARENT_ID));
        var child =
                Span.newBuilder()
                        .setName("child")
                        .setTraceId(bytes(TRACE_ID))
                        .setSpanId(bytes(SPAN_ID))
                        .setParentSpanId(bytes(PARENT_ID))
                        .setKind(Span.SpanKind.SPAN_KIND_CLIENT)
                        .setStartTimeUnixNano(123456789L)
                        .setEndTimeUnixNano(123456999L)
                        .addAttributes(
                                attribute("text", AnyValue.newBuilder().setStringValue("value")))
                        .addAttributes(attribute("flag", AnyValue.newBuilder().setBoolValue(true)))
                        .addAttributes(attribute("count", AnyValue.newBuilder().setIntValue(42)))
                        .addAttributes(
                                attribute("ratio", AnyValue.newBuilder().setDoubleValue(1.25)))
                        .setStatus(
                                Status.newBuilder()
                                        .setCode(Status.StatusCode.STATUS_CODE_ERROR)
                                        .setMessage("span failure"));
        return ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(
                        ResourceSpans.newBuilder()
                                .addScopeSpans(ScopeSpans.newBuilder().addSpans(root)))
                .addResourceSpans(
                        ResourceSpans.newBuilder()
                                .addScopeSpans(ScopeSpans.newBuilder().addSpans(child)))
                .build()
                .toByteArray();
    }

    private static KeyValue attribute(String name, AnyValue.Builder value) {
        return KeyValue.newBuilder().setKey(name).setValue(value).build();
    }

    private static ByteString bytes(String hex) {
        return ByteString.copyFrom(HexFormat.of().parseHex(hex));
    }

    private record ObservedRequest(String method, String path, byte[] body, Headers headers) {}
}
