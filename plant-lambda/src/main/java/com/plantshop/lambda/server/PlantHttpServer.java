package com.plantshop.lambda.server;

import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.plantshop.lambda.metrics.RequestMetrics;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lab 9: the Lab 8 Plant API as a long-running HTTP server, so several container instances can run behind nginx.
 * <pre>
 * GET  /health   200 UP | 503 DOWN (DynamoDB unreachable or shutting down)
 * GET  /whoami   which instance answered (no DynamoDB call), also on GET /
 * *    /plants…  delegated to the unchanged Lambda handler (PlantHandler)
 * GET|POST|DELETE /chaos   Lab 10: show | set (?failRate=0..1&amp;delayMs=N) | reset injected errors and latency
 * </pre>
 * Every response carries {@code X-Instance-Id}. Lab 10: every request except /health and /chaos is recorded
 * in {@link RequestMetrics} (status, duration incl. injected delay) and is subject to the {@link FaultInjector}.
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
    private final RequestMetrics metrics;
    private final FaultInjector faults;
    private final AtomicLong served = new AtomicLong();
    private volatile boolean stopping;

    public PlantHttpServer(int port,
                           RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> handler,
                           HealthCheck healthCheck, InstanceInfo instance, Clock clock) throws IOException {
        this(port, handler, healthCheck, instance, clock, RequestMetrics.noop(), FaultInjector.disabled());
    }

    public PlantHttpServer(int port,
                           RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent> handler,
                           HealthCheck healthCheck, InstanceInfo instance, Clock clock,
                           RequestMetrics metrics, FaultInjector faults) throws IOException {
        this.handler = handler;
        this.healthCheck = healthCheck;
        this.instance = instance;
        this.clock = clock;
        this.metrics = metrics;
        this.faults = faults;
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
            long start = System.nanoTime();
            String path = exchange.getRequestURI().getPath();
            boolean measured = !"/health".equals(path) && !"/chaos".equals(path);
            Reply reply;
            try {
                reply = measured ? injectOrRoute(path, exchange) : route(path, exchange);
            } catch (RuntimeException e) {
                System.err.println("Unhandled error: " + e);
                reply = json(500, Map.of("status", 500, "error", "Internal server error"));
            }
            if (measured) {
                // before the write: the reply is complete, and a client that has the response sees it counted
                metrics.record(reply.status(), System.nanoTime() - start);
            }
            write(exchange, reply);
        }
    }

    private Reply injectOrRoute(String path, HttpExchange exchange) throws IOException {
        long delay = faults.delayMs();
        if (delay > 0) {
            try {
                Thread.sleep(delay); // a virtual thread: sleeping does not hold a carrier thread
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (faults.shouldFail()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 500);
            body.put("error", "Injected failure");
            body.put("instance", instance.id());
            return json(500, body);
        }
        return route(path, exchange);
    }

    private Reply route(String path, HttpExchange exchange) throws IOException {
        return switch (path) {
            case "/health" -> health();
            case "/chaos" -> chaos(exchange.getRequestMethod(), exchange.getRequestURI().getRawQuery());
            case "/", "/whoami" -> whoami(exchange.getRequestMethod());
            default -> delegate(exchange);
        };
    }

    Reply chaos(String method, String query) {
        switch (method) {
            case "GET" -> { }
            case "DELETE" -> faults.update(FaultInjector.Settings.NONE);
            case "POST" -> {
                FaultInjector.Settings current = faults.settings();
                try {
                    Map<String, String> params = Objects.requireNonNullElse(
                            HttpEventMapper.query(query), Map.<String, String>of());
                    double failRate = params.containsKey("failRate")
                            ? Double.parseDouble(params.get("failRate")) : current.failRate();
                    long delayMs = params.containsKey("delayMs")
                            ? Long.parseLong(params.get("delayMs")) : current.delayMs();
                    faults.update(FaultInjector.Settings.of(failRate, delayMs));
                } catch (IllegalArgumentException e) { // NumberFormatException included
                    return json(400, Map.of("status", 400, "error", "Invalid chaos settings: " + e.getMessage()));
                }
            }
            default -> {
                return json(405, Map.of("status", 405, "error", "Use GET, POST or DELETE"));
            }
        }
        FaultInjector.Settings settings = faults.settings();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("instance", instance.id());
        body.put("failRate", settings.failRate());
        body.put("delayMs", settings.delayMs());
        if (!"GET".equals(method)) {
            System.out.println(toJson(Map.of("instance", instance.id(), "event", "chaos",
                    "failRate", settings.failRate(), "delayMs", settings.delayMs())));
        }
        return json(200, body);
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
