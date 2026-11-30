package dev.dotarec.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dotarec.gsi.GsiPayload;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.AbstractProtocol;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.TestSocketUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.ObjectMapper;

/**
 * Boots the REAL embedded Tomcat with BOTH connectors -- the bridge (a random {@code server.port})
 * and the GSI connector ({@code app.gsi.port}, added by {@link GsiConnectorConfig}) -- plus the real
 * {@link BridgeAuthFilter} and {@link GsiConnectorScopeFilter}, and drives them over actual HTTP.
 * This is the empirical proof for two posture claims that were otherwise only reasoned from code:
 *
 * <ul>
 *   <li><b>The bypass was real.</b> The GSI connector shares ONE servlet context with the bridge, so
 *       app endpoints are genuinely routed on the GSI port. {@code /probe} has a handler (proven
 *       reachable on the bridge port with a token), yet on the GSI port it returns 404 -- which can
 *       only be the scope filter actively blocking a routable request. Absent that filter, the GSI
 *       port would have served it: that is exactly the original bypass, now closed.</li>
 *   <li><b>The token gates the bridge.</b> The same {@code /probe} handler is 401 without the token
 *       and 200 with it; the GSI connector stays confined to {@code /gsi} regardless of the token.</li>
 * </ul>
 *
 * <p>Stand-in controllers are used so the proof is about connector + filter WIRING, not any real
 * controller's logic; the two connectors and both filters are the production beans.
 */
@SpringBootTest(
        classes = BridgeConnectorIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BridgeConnectorIntegrationTest {

    private static final String TOKEN = "integration-token";
    private static int gsiPort;

    @LocalServerPort private int bridgePort;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        gsiPort = TestSocketUtils.findAvailableTcpPort();
        registry.add("app.gsi.port", () -> gsiPort);
        registry.add("app.bridge.token", () -> TOKEN);
    }

    private final HttpClient http = HttpClient.newHttpClient();

    private int status(int port, String method, String path, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if ("POST".equals(method)) {
            b.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            b.GET();
        }
        if (token != null) {
            b.header(BridgeAuthFilter.TOKEN_HEADER, token);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void gsiConnectorServesOnlyGsi() throws Exception {
        // /gsi is reachable on the GSI port without a token: the connector routes app endpoints
        // (proving it shares the servlet context), and GSI ingest stays open for Dota.
        assertThat(status(gsiPort, "POST", "/gsi", null)).isEqualTo(200);
        // A handler that DOES exist is 404 on the GSI port -> the scope filter isolates it (the bypass,
        // now closed), and it does so independent of the token.
        assertThat(status(gsiPort, "GET", "/probe", null)).isEqualTo(404);
        assertThat(status(gsiPort, "GET", "/probe", TOKEN)).isEqualTo(404);
    }

    @Test
    void bridgeConnectorRequiresTheToken() throws Exception {
        // Same /probe handler: blocked without the token, served with it -> the token gates the bridge.
        assertThat(status(bridgePort, "GET", "/probe", null)).isEqualTo(401);
        assertThat(status(bridgePort, "GET", "/probe", TOKEN)).isEqualTo(200);
    }

    @Test
    void validationErrorsCarryTheirMessage() throws Exception {
        // The settings UI shows a rejected save's reason inline, read from the error body's "message"
        // (app/src/api/client.ts). That only works while application.yml switches include-message on;
        // Spring Boot 4 moved the property (server.error -> spring.web.error) and dropped the old one,
        // and without this the body silently carries no message at all.
        HttpRequest request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bridgePort + "/reject"))
                        .header(BridgeAuthFilter.TOKEN_HEADER, TOKEN)
                        .GET()
                        .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("\"message\":\"" + ProbeController.REJECTION + "\"");
    }

    @Autowired private ObjectMapper mapper;

    @Test
    void theInjectedMapperKeepsJackson2Defaults() {
        // GsiController, MatchFsm, the status socket and OpenDota parsing all use Boot's mapper. Jackson
        // 3's own defaults would reject a null for a primitive (dropping a whole GSI frame instead of
        // reading 0); application.yml's spring.jackson.use-jackson2-defaults keeps the old behaviour.
        GsiPayload payload =
                mapper.readValue("{\"map\":{\"game_time\":null,\"clock_time\":12}}", GsiPayload.class);
        assertThat(payload.map.gameTime).isZero();
        assertThat(payload.map.clockTime).isEqualTo(12);
    }

    @Autowired private ServletWebServerApplicationContext context;

    @Test
    void bothConnectorsRunSmallThreadPools() {
        // One loopback client each. The bridge pool comes from server.tomcat.threads.* in
        // application.yml; the GSI connector's from GsiConnectorConfig, because Spring's properties
        // never reach an additional connector. Tomcat's own defaults would be 200 max / 10 idle on each.
        AbstractProtocol<?> bridge = protocolOnPort(bridgePort);
        assertThat(bridge.getMaxThreads()).isEqualTo(16);
        assertThat(bridge.getMinSpareThreads()).isEqualTo(2);

        AbstractProtocol<?> gsi = protocolOnPort(gsiPort);
        assertThat(gsi.getMaxThreads()).isEqualTo(GsiConnectorConfig.MAX_THREADS);
        assertThat(gsi.getMinSpareThreads()).isEqualTo(GsiConnectorConfig.MIN_SPARE_THREADS);
    }

    @Test
    void streamingResponsesRunOnTheBoundedMvcAsyncPool() throws Exception {
        // A StreamingResponseBody is written on the MVC async executor. Without MvcAsyncConfig that
        // is Spring's thread-per-response SimpleAsyncTaskExecutor ("MvcAsync-N" threads).
        HttpRequest request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bridgePort + "/stream-thread"))
                        .header(BridgeAuthFilter.TOKEN_HEADER, TOKEN)
                        .GET()
                        .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).startsWith(MvcAsyncConfig.THREAD_NAME_PREFIX);
    }

    /** The protocol handler of the connector bound to {@code port} (the bridge's is random). */
    private AbstractProtocol<?> protocolOnPort(int port) {
        TomcatWebServer server = (TomcatWebServer) context.getWebServer();
        for (Connector connector : server.getTomcat().getService().findConnectors()) {
            if (connector.getLocalPort() == port || connector.getPort() == port) {
                return (AbstractProtocol<?>) connector.getProtocolHandler();
            }
        }
        throw new AssertionError("no Tomcat connector is bound to port " + port);
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({
        GsiConnectorConfig.class,
        MvcAsyncConfig.class,
        BridgeAuthFilter.class,
        GsiConnectorScopeFilter.class,
        BridgeConnectorIntegrationTest.ProbeController.class
    })
    static class TestApp {}

    /** Stand-in for the real controllers: a bridge endpoint ({@code /probe}) and GSI ingest. */
    @RestController
    static class ProbeController {
        static final String REJECTION = "retention cap must be > 0 GB";

        @GetMapping("/probe")
        String probe() {
            return "ok";
        }

        @PostMapping("/gsi")
        String gsi() {
            return "ok";
        }

        /** A validation rejection, shaped as the real settings controller raises one. */
        @GetMapping("/reject")
        String reject() {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, REJECTION);
        }

        /** Reports the thread a streaming body is written on (the MVC async executor). */
        @GetMapping("/stream-thread")
        StreamingResponseBody streamThread() {
            return out -> out.write(Thread.currentThread().getName().getBytes(StandardCharsets.UTF_8));
        }
    }
}
