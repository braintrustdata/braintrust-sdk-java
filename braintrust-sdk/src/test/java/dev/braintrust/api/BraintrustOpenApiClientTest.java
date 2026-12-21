package dev.braintrust.api;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.sun.net.httpserver.HttpServer;
import dev.braintrust.config.BraintrustConfig;
import dev.braintrust.openapi.api.LogsApi;
import dev.braintrust.openapi.api.ProjectsApi;
import dev.braintrust.openapi.model.InsertProjectLogsEvent;
import dev.braintrust.openapi.model.InsertProjectLogsEventRequest;
import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class BraintrustOpenApiClientTest {

    @RegisterExtension
    static WireMockExtension wireMock =
            WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    // HTTPS WireMock server using a keytool-generated cert with localhost SAN,
    // set up in @BeforeAll so we can generate the keystore first.
    static WireMockServer wireMockHttps;
    static Path httpsKeystoreFile;
    static SSLContext customSslContext; // trusts the generated cert

    @BeforeAll
    static void setUpHttps() throws Exception {
        httpsKeystoreFile = Files.createTempFile("test-keystore", ".jks");
        Files.delete(httpsKeystoreFile); // keytool requires the file not exist yet
        var password = "changeit";

        // Generate a self-signed cert with localhost SAN
        var keytool =
                new ProcessBuilder(
                                "keytool", "-genkeypair",
                                "-alias", "test",
                                "-keyalg", "RSA",
                                "-keystore", httpsKeystoreFile.toString(),
                                "-storepass", password,
                                "-keypass", password,
                                "-dname", "CN=localhost",
                                "-ext", "san=dns:localhost,ip:127.0.0.1",
                                "-validity", "1")
                        .redirectErrorStream(true)
                        .start();
        int exitCode = keytool.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException(
                    "keytool failed: " + new String(keytool.getInputStream().readAllBytes()));
        }

        // Build client SSLContext that trusts the generated cert
        var keyStore = KeyStore.getInstance("JKS");
        try (var fis = new FileInputStream(httpsKeystoreFile.toFile())) {
            keyStore.load(fis, password.toCharArray());
        }
        var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        var trustStore = KeyStore.getInstance("JKS");
        trustStore.load(null, null);
        trustStore.setCertificateEntry("test-server", keyStore.getCertificate("test"));
        tmf.init(trustStore);
        customSslContext = SSLContext.getInstance("TLS");
        customSslContext.init(null, tmf.getTrustManagers(), new SecureRandom());

        // Start WireMock HTTPS with our keystore
        wireMockHttps =
                new WireMockServer(
                        wireMockConfig()
                                .dynamicPort()
                                .dynamicHttpsPort()
                                .keystorePath(httpsKeystoreFile.toString())
                                .keystorePassword(password)
                                .keyManagerPassword(password));
        wireMockHttps.start();
    }

    @AfterAll
    static void tearDownHttps() throws Exception {
        if (wireMockHttps != null) wireMockHttps.stop();
        if (httpsKeystoreFile != null) Files.deleteIfExists(httpsKeystoreFile);
    }

    private BraintrustConfig config;
    private BraintrustOpenApiClient client;

    @BeforeEach
    void beforeEach() {
        wireMock.resetAll();
        config =
                BraintrustConfig.builder()
                        .apiKey("test-key")
                        .apiUrl("http://localhost:" + wireMock.getPort())
                        .appUrl("http://app.example.com")
                        .defaultProjectName("test-project")
                        .build();
        client = BraintrustOpenApiClient.of(config);
    }

    private static final String SDK_USER_AGENT =
            "braintrust-sdk-java/" + System.getenv("GRADLE_SDK_VERSION");

    // ── Construction ──────────────────────────────────────────────────────────

    @Test
    void of_setsBaseUri() {
        assertEquals("http://localhost:" + wireMock.getPort(), client.getBaseUri());
    }

    @Test
    void of_addsAuthorizationAndUserAgentHeaders() throws Exception {
        wireMock.stubFor(
                get(urlPathEqualTo("/v1/project"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{\"objects\":[]}")));

        // Trigger any request so the interceptor fires
        new ProjectsApi(client).getProject(null, null, null, null, "any", null);

        wireMock.verify(
                getRequestedFor(urlPathEqualTo("/v1/project"))
                        .withHeader("Authorization", equalTo("Bearer test-key"))
                        .withHeader("X-BT-User-Agent", equalTo(SDK_USER_AGENT)));
    }

    @Test
    void generatedApiPreservesCallerUserAgent() {
        wireMock.stubFor(get(urlPathEqualTo("/v1/project")).willReturn(okJson("{\"objects\":[]}")));

        new ProjectsApi(client)
                .getProject(null, null, null, null, "any", null, Map.of("user-agent", "caller/1"));

        var request = wireMock.findAll(getRequestedFor(urlPathEqualTo("/v1/project"))).get(0);
        assertEquals(List.of("caller/1"), request.getHeaders().getHeader("User-Agent").values());
        assertEquals(
                List.of(SDK_USER_AGENT),
                request.getHeaders().getHeader("X-BT-User-Agent").values());
    }

    @Test
    void nativeIngestionSendsSdkUserAgent() {
        var projectId = UUID.randomUUID();
        var path = "/v1/project_logs/" + projectId + "/insert";
        wireMock.stubFor(post(urlEqualTo(path)).willReturn(okJson("{\"row_ids\":[]}")));

        new LogsApi(client)
                .postProjectLogsIdInsert(
                        projectId,
                        new InsertProjectLogsEventRequest()
                                .addEventsItem(new InsertProjectLogsEvent().input("test event")));

        wireMock.verify(
                postRequestedFor(urlEqualTo(path))
                        .withHeader("X-BT-User-Agent", equalTo(SDK_USER_AGENT)));
    }

    @Test
    void legacyClientSendsSdkUserAgentOnGetAndPost() {
        wireMock.stubFor(
                get(urlPathEqualTo("/v1/experiment")).willReturn(okJson("{\"objects\":[]}")));
        wireMock.stubFor(post(urlEqualTo("/btql")).willReturn(okJson("{\"data\":[]}")));

        var legacy = BraintrustApiClient.of(config);
        legacy.listExperiments("test-project");
        legacy.btqlQuery("SELECT 1");

        wireMock.verify(
                getRequestedFor(urlPathEqualTo("/v1/experiment"))
                        .withHeader("X-BT-User-Agent", equalTo(SDK_USER_AGENT)));
        wireMock.verify(
                postRequestedFor(urlEqualTo("/btql"))
                        .withHeader("X-BT-User-Agent", equalTo(SDK_USER_AGENT)));
    }

    @Test
    void of_supportsHttpServersThatDisconnectUpgradeRequests() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext(
                "/v1/project",
                exchange -> {
                    try (exchange) {
                        if (exchange.getRequestHeaders().containsKey("Upgrade")) {
                            return;
                        }
                        var body = "{\"objects\":[]}".getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
        server.start();
        try {
            var httpClient =
                    BraintrustOpenApiClient.of(
                            BraintrustConfig.builder()
                                    .apiKey("test-key")
                                    .apiUrl("http://localhost:" + server.getAddress().getPort())
                                    .build());
            var projects =
                    new ProjectsApi(httpClient).getProject(null, null, null, null, "any", null);
            assertTrue(projects.getObjects().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void of_preservesHttp2ForHttps() throws Exception {
        wireMockHttps.stubFor(get(urlEqualTo("/protocol")).willReturn(aResponse().withStatus(204)));
        var httpsUrl = "https://localhost:" + wireMockHttps.httpsPort();
        var httpsClient =
                BraintrustOpenApiClient.of(
                        BraintrustConfig.builder()
                                .apiKey("test-key")
                                .apiUrl(httpsUrl)
                                .sslContext(customSslContext)
                                .build());
        var response =
                httpsClient
                        .getHttpClient()
                        .send(
                                HttpRequest.newBuilder(URI.create(httpsUrl + "/protocol"))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.discarding());
        assertEquals(204, response.statusCode());
        assertEquals(HttpClient.Version.HTTP_2, response.version());
    }

    @Test
    void of_usesSslContextFromConfig() throws Exception {
        // WireMock's HTTPS port uses a self-signed cert that the default SSLContext
        // will reject. A trust-all SSLContext passed through config should allow it.
        // This proves the custom SSLContext is actually wired into the HttpClient
        // rather than silently ignored.
        String httpsUrl = "https://localhost:" + wireMockHttps.httpsPort();

        wireMockHttps.stubFor(
                post(urlEqualTo("/api/apikey/login"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"org_info\":[{\"id\":\"org-1\",\"name\":\"Test"
                                                        + " Org\"}]}")));

        // Client with the custom SSLContext that trusts our cert → should succeed
        var customClient =
                BraintrustOpenApiClient.of(
                        BraintrustConfig.builder()
                                .apiKey("test-key")
                                .apiUrl(httpsUrl)
                                .sslContext(customSslContext)
                                .build());
        var response = customClient.login();
        assertEquals("Test Org", response.orgInfo().get(0).name());

        // Client with the default SSLContext → should reject our self-signed cert,
        // proving the custom context is actually wired in and not just ignored
        var defaultClient =
                BraintrustOpenApiClient.of(
                        BraintrustConfig.builder()
                                .apiKey("test-key")
                                .apiUrl(httpsUrl)
                                .sslContext(SSLContext.getDefault())
                                .build());
        assertThrows(
                Exception.class,
                defaultClient::login,
                "Default SSLContext should reject our self-signed cert");
    }

    // ── login() ───────────────────────────────────────────────────────────────

    @Test
    void login_parsesOrgInfo() {
        wireMock.stubFor(
                post(urlEqualTo("/api/apikey/login"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                        {
                                          "org_info": [
                                            {"id": "org-1", "name": "My Org"}
                                          ]
                                        }
                                        """)));

        var response = client.login();

        assertNotNull(response);
        assertEquals(1, response.orgInfo().size());
        assertEquals("org-1", response.orgInfo().get(0).id());
        assertEquals("My Org", response.orgInfo().get(0).name());
    }

    @Test
    void login_sendsApiKeyAsToken() {
        wireMock.stubFor(
                post(urlEqualTo("/api/apikey/login"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{\"org_info\":[]}")));

        client.login();

        wireMock.verify(
                postRequestedFor(urlEqualTo("/api/apikey/login"))
                        .withHeader("X-BT-User-Agent", equalTo(SDK_USER_AGENT))
                        .withRequestBody(matchingJsonPath("$.token", equalTo("test-key"))));
    }

    @Test
    void login_throwsOnNon2xx() {
        wireMock.stubFor(
                post(urlEqualTo("/api/apikey/login"))
                        .willReturn(aResponse().withStatus(401).withBody("Unauthorized")));

        assertThrows(RuntimeException.class, () -> client.login());
    }

    // ── btqlQuery() ───────────────────────────────────────────────────────────

    @Test
    void btqlQuery_parsesResponse() {
        wireMock.stubFor(
                post(urlEqualTo("/btql"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                        {
                                          "data": [
                                            {"version": "12345"},
                                            {"version": "12346"}
                                          ]
                                        }
                                        """)));

        var result = client.btqlQuery("SELECT max(_xact_id) FROM dataset('abc')");

        assertNotNull(result);
        assertEquals(2, result.data().size());
        assertEquals("12345", result.data().get(0).get("version"));
    }

    @Test
    void btqlQuery_sendsQueryInBody() {
        wireMock.stubFor(
                post(urlEqualTo("/btql"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{\"data\":[]}")));

        client.btqlQuery("SELECT 1");

        wireMock.verify(
                postRequestedFor(urlEqualTo("/btql"))
                        .withHeader("X-BT-User-Agent", equalTo(SDK_USER_AGENT))
                        .withRequestBody(matchingJsonPath("$.query", equalTo("SELECT 1"))));
    }

    @Test
    void btqlQuery_throwsOnNon2xx() {
        wireMock.stubFor(
                post(urlEqualTo("/btql"))
                        .willReturn(aResponse().withStatus(500).withBody("Server Error")));

        assertThrows(RuntimeException.class, () -> client.btqlQuery("SELECT 1"));
    }
}
