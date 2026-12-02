package com.plantshop.lambda;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.plantshop.lambda.model.Plant;
import com.plantshop.lambda.repository.PlantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlantHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private InMemoryPlantRepository repository;
    private PlantHandler handler;

    @BeforeEach
    void setUp() {
        repository = new InMemoryPlantRepository();
        AtomicInteger seq = new AtomicInteger();
        handler = new PlantHandler(repository, Clock.fixed(NOW, ZoneOffset.UTC), () -> "id-" + seq.incrementAndGet());
    }

    @Test
    void postCreatesPlantAndReturns201WithLocation() throws Exception {
        APIGatewayProxyResponseEvent response = call("POST", "/plants",
                "{\"name\":\" Monstera \",\"species\":\"Monstera deliciosa\",\"price\":25.50}");

        assertEquals(201, response.getStatusCode());
        assertEquals("/plants/id-1", response.getHeaders().get("Location"));
        assertEquals("application/json", response.getHeaders().get("Content-Type"));
        JsonNode body = JSON.readTree(response.getBody());
        assertEquals("id-1", body.get("id").asText());
        assertEquals("Monstera", body.get("name").asText());
        assertEquals("2026-12-01T10:00:00Z", body.get("createdAt").asText());
        assertEquals(new Plant("id-1", "Monstera", "Monstera deliciosa", new BigDecimal("25.50"),
                "2026-12-01T10:00:00Z"), repository.plants.get("id-1"));
    }

    @Test
    void postWithOnlyNameOmitsOptionalFields() throws Exception {
        APIGatewayProxyResponseEvent response = call("POST", "/plants", "{\"name\":\"Ficus\",\"species\":\"  \"}");

        assertEquals(201, response.getStatusCode());
        JsonNode body = JSON.readTree(response.getBody());
        assertFalse(body.has("species"));
        assertFalse(body.has("price"));
    }

    @Test
    void postDecodesBase64Body() {
        APIGatewayProxyRequestEvent event = event("POST", "/plants",
                Base64.getEncoder().encodeToString("{\"name\":\"Aloe\"}".getBytes(StandardCharsets.UTF_8)));
        event.setIsBase64Encoded(true);

        assertEquals(201, handler.handleRequest(event, null).getStatusCode());
        assertEquals("Aloe", repository.plants.get("id-1").name());
    }

    @Test
    void postWithoutNameReturns400() throws Exception {
        assertError(call("POST", "/plants", "{\"species\":\"Ficus\"}"), 400, "Field 'name' is required");
        assertTrue(repository.plants.isEmpty());
    }

    @Test
    void postWithTooLongNameReturns400() {
        String name = "x".repeat(PlantHandler.MAX_NAME_LENGTH + 1);
        assertEquals(400, call("POST", "/plants", "{\"name\":\"" + name + "\"}").getStatusCode());
    }

    @Test
    void postWithNegativePriceReturns400() throws Exception {
        assertError(call("POST", "/plants", "{\"name\":\"Ficus\",\"price\":-1}"), 400,
                "Field 'price' must not be negative");
    }

    @Test
    void postWithInvalidJsonReturns400() {
        APIGatewayProxyResponseEvent response = call("POST", "/plants", "{not json");
        assertEquals(400, response.getStatusCode());
        assertTrue(response.getBody().contains("Invalid JSON body"));
    }

    @Test
    void postWithEmptyBodyReturns400() throws Exception {
        assertError(call("POST", "/plants", null), 400, "Request body is required");
        assertError(call("POST", "/plants", "null"), 400, "Request body is required");
    }

    @Test
    void getListReturnsAllPlants() throws Exception {
        call("POST", "/plants", "{\"name\":\"Monstera\"}");
        call("POST", "/plants", "{\"name\":\"Ficus\"}");

        APIGatewayProxyResponseEvent response = call("GET", "/plants/", null);

        assertEquals(200, response.getStatusCode());
        JsonNode body = JSON.readTree(response.getBody());
        assertEquals(2, body.size());
        assertEquals("Ficus", body.get(1).get("name").asText());
    }

    @Test
    void getByIdReturnsPlantOr404() throws Exception {
        call("POST", "/plants", "{\"name\":\"Monstera\"}");

        APIGatewayProxyResponseEvent found = call("GET", "/plants/id-1", null);
        assertEquals(200, found.getStatusCode());
        assertEquals("Monstera", JSON.readTree(found.getBody()).get("name").asText());

        assertError(call("GET", "/plants/missing", null), 404, "Plant not found: missing");
    }

    @Test
    void getByIdPrefersApiGatewayPathParameter() {
        call("POST", "/plants", "{\"name\":\"Monstera\"}");
        APIGatewayProxyRequestEvent event = event("GET", "/plants/whatever", null);
        event.setPathParameters(Map.of("id", "id-1"));

        assertEquals(200, handler.handleRequest(event, null).getStatusCode());
    }

    @Test
    void deleteRemovesPlantThen404() throws Exception {
        call("POST", "/plants", "{\"name\":\"Monstera\"}");

        APIGatewayProxyResponseEvent deleted = call("DELETE", "/plants/id-1", null);
        assertEquals(204, deleted.getStatusCode());
        assertNull(deleted.getBody());
        assertTrue(repository.plants.isEmpty());

        assertError(call("DELETE", "/plants/id-1", null), 404, "Plant not found: id-1");
        assertError(call("GET", "/plants/id-1", null), 404, "Plant not found: id-1");
    }

    @Test
    void unsupportedMethodReturns405WithAllowHeader() {
        APIGatewayProxyResponseEvent onCollection = call("DELETE", "/plants", null);
        assertEquals(405, onCollection.getStatusCode());
        assertEquals("GET, POST", onCollection.getHeaders().get("Allow"));

        APIGatewayProxyResponseEvent onItem = call("put", "/plants/id-1", "{}");
        assertEquals(405, onItem.getStatusCode());
        assertEquals("GET, DELETE", onItem.getHeaders().get("Allow"));
    }

    @Test
    void unknownRouteReturns404() {
        assertEquals(404, call("GET", "/orders", null).getStatusCode());
        assertEquals(404, call("GET", "/plants/a/b", null).getStatusCode());
        assertEquals(404, call("GET", null, null).getStatusCode());
    }

    @Test
    void repositoryFailureReturns500WithoutDetails() throws Exception {
        PlantRepository failing = mock(PlantRepository.class);
        when(failing.findAll()).thenThrow(new IllegalStateException("DynamoDB is down"));
        doThrow(new IllegalStateException("DynamoDB is down")).when(failing).save(any());
        PlantHandler failingHandler = new PlantHandler(failing, Clock.systemUTC(), () -> "x");

        assertError(failingHandler.handleRequest(event("GET", "/plants", null), null), 500, "Internal server error");
        assertError(failingHandler.handleRequest(event("POST", "/plants", "{\"name\":\"A\"}"), null), 500,
                "Internal server error");
    }

    @Test
    void invalidRequestDoesNotTouchRepository() {
        PlantRepository repo = mock(PlantRepository.class);
        PlantHandler h = new PlantHandler(repo, Clock.systemUTC(), () -> "x");

        h.handleRequest(event("POST", "/plants", "{}"), null);

        verify(repo, never()).save(any());
    }

    private APIGatewayProxyResponseEvent call(String method, String path, String body) {
        return handler.handleRequest(event(method, path, body), null);
    }

    private static APIGatewayProxyRequestEvent event(String method, String path, String body) {
        return new APIGatewayProxyRequestEvent().withHttpMethod(method).withPath(path).withBody(body);
    }

    private static void assertError(APIGatewayProxyResponseEvent response, int status, String message)
            throws Exception {
        assertEquals(status, response.getStatusCode());
        JsonNode body = JSON.readTree(response.getBody());
        assertEquals(status, body.get("status").asInt());
        assertEquals(message, body.get("error").asText());
    }
}
