package com.plantshop.lambda.server;

import com.plantshop.lambda.PlantHandler;
import com.plantshop.lambda.repository.DynamoDbClientFactory;
import com.plantshop.lambda.repository.DynamoDbPlantRepository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.util.Map;

/**
 * {@code java -jar plant-lambda.jar}: one instance of the Plant API for the nginx load balancer of Lab 9.
 * Environment: {@code TABLE_NAME} (required), {@code PORT} (8080), {@code INSTANCE_ID} (default: hostname),
 * {@code AWS_ENDPOINT_URL} (LocalStack), {@code AWS_REGION}, AWS credentials.
 */
public final class ServerMain {

    static final int DEFAULT_PORT = 8080;
    static final int SHUTDOWN_GRACE_SECONDS = 2;

    private ServerMain() {
    }

    public static void main(String[] args) throws IOException {
        // The JDK server writes headers and body as separate packets; without TCP_NODELAY, Nagle's algorithm
        // plus the client's delayed ACK add ~40 ms to every keep-alive response (measured: 45 ms -> ~1 ms).
        // Must be set before the first HttpServer is created (read once in a static initializer).
        System.setProperty("sun.net.httpserver.nodelay", System.getProperty("sun.net.httpserver.nodelay", "true"));
        Map<String, String> env = System.getenv();
        String table = env.get("TABLE_NAME");
        if (table == null || table.isBlank()) {
            throw new IllegalStateException("Environment variable TABLE_NAME is not set");
        }
        Clock clock = Clock.systemUTC();
        InstanceInfo instance = instanceInfo(env, hostname(), clock);
        DynamoDbClient dynamoDb = DynamoDbClientFactory.fromEnvironment(env);

        PlantHttpServer server = new PlantHttpServer(port(env),
                new PlantHandler(new DynamoDbPlantRepository(dynamoDb, table)),
                new DynamoDbHealthCheck(dynamoDb, table), instance, clock);
        // docker stop sends SIGTERM to PID 1 (java, exec-form ENTRYPOINT): finish in-flight requests, then exit
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("{\"instance\":\"" + instance.id() + "\",\"event\":\"stopping\"}");
            server.stop(SHUTDOWN_GRACE_SECONDS);
        }));
        server.start();
        System.out.println("{\"instance\":\"" + instance.id() + "\",\"event\":\"started\",\"port\":"
                + server.port() + ",\"version\":\"" + instance.version() + "\"}");
    }

    static int port(Map<String, String> env) {
        String port = env.get("PORT");
        return port == null || port.isBlank() ? DEFAULT_PORT : Integer.parseInt(port.trim());
    }

    static InstanceInfo instanceInfo(Map<String, String> env, String hostname, Clock clock) {
        String id = env.get("INSTANCE_ID");
        String version = env.get("APP_VERSION");
        if (version == null || version.isBlank()) {
            String fromJar = ServerMain.class.getPackage().getImplementationVersion();
            version = fromJar == null ? "dev" : fromJar;
        }
        return new InstanceInfo(id == null || id.isBlank() ? hostname : id, hostname, version, clock.instant());
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return System.getenv().getOrDefault("HOSTNAME", "unknown");
        }
    }
}
