package com.plantshop.lambda.server;

import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.plantshop.lambda.InMemoryPlantRepository;
import com.plantshop.lambda.PlantHandler;
import com.plantshop.lambda.metrics.RequestMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlantHttpServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant STARTED = Instant.parse("2026-12-02T10:00:00Z");
    private static final InstanceInfo INSTANCE = new InstanceInfo("app-2", "c0ffee", "1.1.0", STARTED);

    private final HttpClient client = HttpClient.newHttpClient();
    private PlantHttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void whoamiReportsTheInstanceAndCountsRequests() throws Exception {
        start(new PlantHandler(new InMemoryPlantRepository()), () -> { });

        send("GET", "/whoami", null);
        HttpResponse<String> response = send("GET", "/whoami", null);

        assertEquals(200, response.statusCode());
        assertEquals("app-2", response.headers().firstValue("X-Instance-Id").orElseThrow());
        JsonNode body = JSON.readTree(response.body());
        assertEquals("app-2", body.get("instance").asText());
        assertEquals("c0ffee", body.get("hostname").asText());
        assertEquals("1.1.0", body.get("version").asText());
        assertEquals(90, body.get("uptimeSeconds").asLong());
        assertEquals(2, body.get("requestsServed").asLong());
    }

    @Test
    void rootPathIsAnAliasOfWhoami() throws Exception {
        start(new PlantHandler(new InMemoryPlantRepository()), () -> { });

        HttpResponse<String> response = send("GET", "/", null);

        assertEquals(200, response.statusCode());
        assertEquals("app-2", JSON.readTree(response.body()).get("instance").asText());
    }

    @Test
    void healthIsUpWhenTheCheckPasses() throws Exception {
        start(new PlantHandler(new InMemoryPlantRepository()), () -> { });

        HttpResponse<String> response = send("GET", "/health", null);

        assertEquals(200, response.statusCode());
        JsonNode body = JSON.readTree(response.body());
        assertEquals("UP", body.get("status").asText());
        assertEquals("app-2", body.get("instance").asText());
    }

    @Test
    void healthIsDownWhenDynamoDbIsUnreachable() throws Exception {
        start(new PlantHandler(new InMemoryPlantRepository()), () -> {
            throw new IllegalStateException("connection refused");
        });

        HttpResponse<String> response = send("GET", "/health", null);

        assertEquals(503, response.statusCode());
        assertEquals("app-2", response.headers().firstValue("X-Instance-Id").orElseThrow());
        JsonNode body = JSON.readTree(response.body());
        assertEquals("DOWN", body.get("status").asText());
        assertEquals("dynamodb: connection refused", body.get("reason").asText());
    }

    @Test
    void healthIsDownWhileShuttingDown() throws Exception {
        start(new PlantHandler(new InMemoryPlantRepository()), () -> { });
        server.stop(0);

        PlantHttpServer.Reply reply = server.health();

        assertEquals(503, reply.status());
        assertTrue(reply.body().contains("shutting down"));
        server = null;
    }

    @Test
    void plantRoutesGoThroughTheLambdaHandler() throws Exception {
        start(new PlantHandler(new InMemoryPlantRepository()), () -> { });

        HttpResponse<String> created = send("POST", "/plants", "{\"name\":\"Monstera\",\"price\":25.5}");
        assertEquals(201, created.statusCode());
        assertEquals("app-2", created.headers().firstValue("X-Instance-Id").orElseThrow());
        String location = created.headers().firstValue("Location").orElseThrow();

        HttpResponse<String> found = send("GET", location, null);
        assertEquals(200, found.statusCode());
        assertEquals("Monstera", JSON.readTree(found.body()).get("name").asText());

        assertEquals(204, send("DELETE", location, null).statusCode());
        assertEquals(404, send("GET", location, null).statusCode());
        assertEquals(400, send("POST", "/plants", "{bad json").statusCode());
    }

    @Test
    void requestIsMappedToAnApiGatewayProxyEvent() throws Exception {
        AtomicReference<APIGatewayProxyRequestEvent> seen = new AtomicReference<>();
        start((event, context) -> {
            seen.set(event);
            return new APIGatewayProxyResponseEvent().withStatusCode(202)
                    .withHeaders(Map.of("Content-Type", "text/plain")).withBody("ok");
        }, () -> { });

        HttpResponse<String> response = send("PUT", "/plants/abc?x=1&name=Ficus%20lyrata", "payload");

        assertEquals(202, response.statusCode());
        assertEquals("ok", response.body());
        assertEquals("text/plain", response.headers().firstValue("Content-Type").orElseThrow());
        APIGatewayProxyRequestEvent event = seen.get();
        assertEquals("PUT", event.getHttpMethod());
        assertEquals("/plants/abc", event.getPath());
        assertEquals(Map.of("x", "1", "name", "Ficus lyrata"), event.getQueryStringParameters());
        assertEquals("payload", event.getBody());
        assertEquals("test", event.getHeaders().get("X-test"));
    }

    @Test
    void handlerFailureBecomesA500WithTheInstanceHeader() throws Exception {
        start((event, context) -> {
            throw new IllegalStateException("boom");
        }, () -> { });

        HttpResponse<String> response = send("GET", "/plants", null);

        assertEquals(500, response.statusCode());
        assertEquals("app-2", response.headers().firstValue("X-Instance-Id").orElseThrow());
    }

    @Test
    void metricsRecordEveryRequestExceptHealthAndChaos() throws Exception {
        List<Integer> statuses = new CopyOnWriteArrayList<>();
        startWith(new PlantHandler(new InMemoryPlantRepository()),
                (status, nanos) -> statuses.add(status), FaultInjector.disabled());

        send("GET", "/whoami", null);
        send("GET", "/health", null);
        send("GET", "/chaos", null);
        send("GET", "/plants/missing", null);
        send("POST", "/plants", "{bad json");

        assertEquals(List.of(200, 404, 400), statuses);
    }

    @Test
    void chaosEndpointInjectsFailuresAndDelayAtRuntime() throws Exception {
        List<Long> durations = new CopyOnWriteArrayList<>();
        startWith(new PlantHandler(new InMemoryPlantRepository()),
                (status, nanos) -> durations.add(nanos), new FaultInjector(FaultInjector.Settings.NONE, () -> 0.5));

        HttpResponse<String> set = send("POST", "/chaos?failRate=0.6&delayMs=120", null);
        assertEquals(200, set.statusCode());
        assertEquals(0.6, JSON.readTree(set.body()).get("failRate").asDouble());
        assertEquals(120, JSON.readTree(set.body()).get("delayMs").asLong());

        HttpResponse<String> failed = send("GET", "/whoami", null);
        assertEquals(500, failed.statusCode());
        assertEquals("Injected failure", JSON.readTree(failed.body()).get("error").asText());
        assertEquals("app-2", failed.headers().firstValue("X-Instance-Id").orElseThrow());
        assertTrue(durations.getFirst() >= 120_000_000L, "injected delay is part of the measured duration");

        assertEquals(200, send("GET", "/health", null).statusCode(), "health is never affected");

        // only the given parameter changes: 0.4 < 0.5 -> no failure, delay stays
        send("POST", "/chaos?failRate=0.4", null);
        JsonNode current = JSON.readTree(send("GET", "/chaos", null).body());
        assertEquals(0.4, current.get("failRate").asDouble());
        assertEquals(120, current.get("delayMs").asLong());
        assertEquals(200, send("GET", "/whoami", null).statusCode());

        assertEquals(200, send("DELETE", "/chaos", null).statusCode());
        assertEquals(0, JSON.readTree(send("GET", "/chaos", null).body()).get("delayMs").asLong());
    }

    @Test
    void chaosEndpointRejectsInvalidValues() throws Exception {
        start(new PlantHandler(new InMemoryPlantRepository()), () -> { });

        assertEquals(400, send("POST", "/chaos?failRate=2", null).statusCode());
        assertEquals(400, send("POST", "/chaos?delayMs=abc", null).statusCode());
        assertEquals(405, send("PUT", "/chaos", "x").statusCode());
    }

    private void start(RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> handler,
                       HealthCheck healthCheck) throws IOException {
        Clock clock = Clock.fixed(STARTED.plusSeconds(90), ZoneOffset.UTC);
        server = new PlantHttpServer(0, handler, healthCheck, INSTANCE, clock);
        server.start();
    }

    private void startWith(RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> handler,
                           RequestMetrics metrics, FaultInjector faults) throws IOException {
        Clock clock = Clock.fixed(STARTED.plusSeconds(90), ZoneOffset.UTC);
        server = new PlantHttpServer(0, handler, () -> { }, INSTANCE, clock, metrics, faults);
        server.start();
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path))
                .header("X-Test", "test")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
