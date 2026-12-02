package com.plantshop.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.plantshop.lambda.exception.ApiException;
import com.plantshop.lambda.model.Plant;
import com.plantshop.lambda.model.PlantRequest;
import com.plantshop.lambda.repository.DynamoDbClientFactory;
import com.plantshop.lambda.repository.DynamoDbPlantRepository;
import com.plantshop.lambda.repository.PlantRepository;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lambda entry point behind an API Gateway REST API with Lambda proxy integration.
 * <pre>
 * POST   /plants       create a plant        201 | 400
 * GET    /plants       list all plants       200
 * GET    /plants/{id}  get one plant         200 | 404
 * DELETE /plants/{id}  delete one plant      204 | 404
 * </pre>
 */
public class PlantHandler implements RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> {

    static final int MAX_NAME_LENGTH = 100;

    private static final Pattern ITEM_PATH = Pattern.compile("^/plants/([^/]+)$");
    private static final String COLLECTION_PATH = "/plants";
    /** Set only for the container instances of Lab 9, so their log lines say which instance served them. */
    private static final String INSTANCE_ID = System.getenv("INSTANCE_ID");

    private static final ObjectMapper JSON = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private final PlantRepository repository;
    private final Clock clock;
    private final Supplier<String> idGenerator;

    /** Used by the Lambda runtime: one DynamoDB client per container, reused by warm invocations. */
    public PlantHandler() {
        this(new DynamoDbPlantRepository(
                        DynamoDbClientFactory.fromEnvironment(System.getenv()),
                        requiredEnv("TABLE_NAME")),
                Clock.systemUTC(),
                () -> UUID.randomUUID().toString());
    }

    /** Used by the HTTP server of Lab 9 (several container instances behind nginx share one repository). */
    public PlantHandler(PlantRepository repository) {
        this(repository, Clock.systemUTC(), () -> UUID.randomUUID().toString());
    }

    PlantHandler(PlantRepository repository, Clock clock, Supplier<String> idGenerator) {
        this.repository = repository;
        this.clock = clock;
        this.idGenerator = idGenerator;
    }

    @Override
    public APIGatewayProxyResponseEvent handleRequest(APIGatewayProxyRequestEvent event, Context context) {
        long start = System.nanoTime();
        String method = event.getHttpMethod() == null ? "" : event.getHttpMethod().toUpperCase(Locale.ROOT);
        String path = normalize(event.getPath());
        APIGatewayProxyResponseEvent response;
        try {
            response = route(method, path, event);
        } catch (ApiException e) {
            response = error(e.status(), e.getMessage());
        } catch (RuntimeException e) {
            System.err.println("Unhandled error: " + e);
            response = error(500, "Internal server error");
        }
        logRequest(method, path, response.getStatusCode(), (System.nanoTime() - start) / 1_000_000, context);
        return response;
    }

    private APIGatewayProxyResponseEvent route(String method, String path, APIGatewayProxyRequestEvent event) {
        if (COLLECTION_PATH.equals(path)) {
            return switch (method) {
                case "GET" -> json(200, repository.findAll());
                case "POST" -> create(event);
                default -> methodNotAllowed("GET, POST");
            };
        }
        Matcher item = ITEM_PATH.matcher(path);
        if (item.matches()) {
            String id = pathId(event, item.group(1));
            return switch (method) {
                case "GET" -> json(200, repository.findById(id)
                        .orElseThrow(() -> notFound(id)));
                case "DELETE" -> {
                    if (!repository.deleteById(id)) {
                        throw notFound(id);
                    }
                    yield new APIGatewayProxyResponseEvent().withStatusCode(204).withHeaders(Map.of());
                }
                default -> methodNotAllowed("GET, DELETE");
            };
        }
        throw new ApiException(404, "Route not found: " + method + " " + path);
    }

    private APIGatewayProxyResponseEvent create(APIGatewayProxyRequestEvent event) {
        PlantRequest request = parse(body(event));
        String name = request.name() == null ? "" : request.name().trim();
        if (name.isEmpty()) {
            throw new ApiException(400, "Field 'name' is required");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new ApiException(400, "Field 'name' must be at most " + MAX_NAME_LENGTH + " characters");
        }
        BigDecimal price = request.price();
        if (price != null && price.signum() < 0) {
            throw new ApiException(400, "Field 'price' must not be negative");
        }
        String species = request.species() == null || request.species().isBlank() ? null : request.species().trim();

        Plant plant = new Plant(idGenerator.get(), name, species, price, Instant.now(clock).toString());
        repository.save(plant);
        APIGatewayProxyResponseEvent response = json(201, plant);
        response.getHeaders().put("Location", COLLECTION_PATH + "/" + plant.id());
        return response;
    }

    private static PlantRequest parse(String body) {
        if (body == null || body.isBlank()) {
            throw new ApiException(400, "Request body is required");
        }
        try {
            PlantRequest request = JSON.readValue(body, PlantRequest.class);
            if (request == null) {
                throw new ApiException(400, "Request body is required");
            }
            return request;
        } catch (JsonProcessingException e) {
            throw new ApiException(400, "Invalid JSON body: " + e.getOriginalMessage());
        }
    }

    private static String body(APIGatewayProxyRequestEvent event) {
        String body = event.getBody();
        if (body != null && Boolean.TRUE.equals(event.getIsBase64Encoded())) {
            return new String(Base64.getDecoder().decode(body), StandardCharsets.UTF_8);
        }
        return body;
    }

    /** Prefers the {id} path parameter that API Gateway extracted; falls back to the raw path segment. */
    private static String pathId(APIGatewayProxyRequestEvent event, String fromPath) {
        Map<String, String> params = event.getPathParameters();
        if (params != null && params.get("id") != null && !params.get("id").isBlank()) {
            return params.get("id");
        }
        return fromPath;
    }

    private static String normalize(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static ApiException notFound(String id) {
        return new ApiException(404, "Plant not found: " + id);
    }

    private static APIGatewayProxyResponseEvent methodNotAllowed(String allowed) {
        APIGatewayProxyResponseEvent response = error(405, "Method not allowed");
        response.getHeaders().put("Allow", allowed);
        return response;
    }

    private static APIGatewayProxyResponseEvent error(int status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("error", message);
        return json(status, body);
    }

    private static APIGatewayProxyResponseEvent json(int status, Object body) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        try {
            return new APIGatewayProxyResponseEvent()
                    .withStatusCode(status)
                    .withHeaders(headers)
                    .withBody(JSON.writeValueAsString(body));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize response", e);
        }
    }

    /** One JSON line per request in the function's log group (/aws/lambda/<function>). */
    private static void logRequest(String method, String path, int status, long durationMs, Context context) {
        Map<String, Object> line = new LinkedHashMap<>();
        if (INSTANCE_ID != null) {
            line.put("instance", INSTANCE_ID);
        }
        line.put("method", method);
        line.put("path", path);
        line.put("status", status);
        line.put("duration_ms", durationMs);
        if (context != null) {
            line.put("request_id", context.getAwsRequestId());
        }
        try {
            System.out.println(JSON.writeValueAsString(line));
        } catch (JsonProcessingException e) {
            System.out.println(line);
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Environment variable " + name + " is not set");
        }
        return value;
    }
}
