package com.plantshop.lambda.server;

import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lab 9: the Lab 8 Plant API as a long-running HTTP server, so several container instances can run behind nginx.
 * <pre>
 * GET  /health   200 UP | 503 DOWN (DynamoDB unreachable or shutting down)
 * GET  /whoami   which instance answered (no DynamoDB call), also on GET /
 * *    /plants…  delegated to the unchanged Lambda handler (PlantHandler)
 * </pre>
 * Every response carries {@code X-Instance-Id}.
 */
public class PlantHttpServer {

    static final String INSTANCE_HEADER = "X-Instance-Id";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> handler;
    private final HealthCheck healthCheck;
    private final InstanceInfo instance;
    private final Clock clock;
    private final AtomicLong served = new AtomicLong();
    private volatile boolean stopping;

    public PlantHttpServer(int port,
                           RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> handler,
                           HealthCheck healthCheck, InstanceInfo instance, Clock clock) throws IOException {
        this.handler = handler;
        this.healthCheck = healthCheck;
        this.instance = instance;
        this.clock = clock;
        this.server = HttpServer.create(new InetSocketAddress(port), 128);
        server.createContext("/", this::handle);
        server.setExecutor(executor);
    }

    public void start() {
        server.start();
    }

    /** Fails /health at once, then lets in-flight requests finish for up to {@code graceSeconds}. */
    public void stop(int graceSeconds) {
        stopping = true;
        server.stop(graceSeconds);
        executor.shutdown();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            Reply reply;
            try {
                reply = route(path, exchange);
            } catch (RuntimeException e) {
                System.err.println("Unhandled error: " + e);
                reply = json(500, Map.of("status", 500, "error", "Internal server error"));
            }
            write(exchange, reply);
        }
    }

    private Reply route(String path, HttpExchange exchange) throws IOException {
        return switch (path) {
            case "/health" -> health();
            case "/", "/whoami" -> whoami(exchange.getRequestMethod());
            default -> delegate(exchange);
        };
    }

    Reply health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("instance", instance.id());
        if (stopping) {
            return down(body, "shutting down");
        }
        try {
            healthCheck.check();
        } catch (Exception e) {
            return down(body, "dynamodb: " + e.getMessage());
        }
        body.put("status", "UP");
        return json(200, body);
    }

    private static Reply down(Map<String, Object> body, String reason) {
        body.put("status", "DOWN");
        body.put("reason", reason);
        return json(503, body);
    }

    private Reply whoami(String method) {
        long start = System.nanoTime();
        long count = served.incrementAndGet();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("instance", instance.id());
        body.put("hostname", instance.hostname());
        body.put("version", instance.version());
        body.put("startedAt", instance.startedAt().toString());
        body.put("uptimeSeconds", Duration.between(instance.startedAt(), clock.instant()).toSeconds());
        body.put("requestsServed", count);
        Reply reply = json(200, body);
        log(method, "/whoami", reply.status(), start);
        return reply;
    }

    private Reply delegate(HttpExchange exchange) throws IOException {
        served.incrementAndGet();
        byte[] body = exchange.getRequestBody().readAllBytes();
        APIGatewayProxyRequestEvent event = HttpEventMapper.toEvent(exchange.getRequestMethod(),
                exchange.getRequestURI(), exchange.getRequestHeaders(), body);
        APIGatewayProxyResponseEvent response = handler.handleRequest(event, null);
        Map<String, String> headers = response.getHeaders() == null ? Map.of() : response.getHeaders();
        return new Reply(response.getStatusCode(), headers, response.getBody());
    }

    private void write(HttpExchange exchange, Reply reply) throws IOException {
        reply.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
        exchange.getResponseHeaders().set(INSTANCE_HEADER, instance.id());
        byte[] bytes = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
        boolean empty = bytes.length == 0 || "HEAD".equals(exchange.getRequestMethod());
        exchange.sendResponseHeaders(reply.status(), empty ? -1 : bytes.length);
        if (!empty) {
            exchange.getResponseBody().write(bytes);
        }
    }

    private void log(String method, String path, int status, long startNanos) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("instance", instance.id());
        line.put("method", method);
        line.put("path", path);
        line.put("status", status);
        line.put("duration_ms", (System.nanoTime() - startNanos) / 1_000_000);
        System.out.println(toJson(line));
    }

    private static Reply json(int status, Object body) {
        return new Reply(status, Map.of("Content-Type", "application/json"), toJson(body));
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize response", e);
        }
    }

    record Reply(int status, Map<String, String> headers, String body) {
    }
}
