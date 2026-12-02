package com.plantshop.lambda.metrics;

import java.util.Map;

/**
 * Environment: {@code METRICS_ENABLED} (default false, so the Lambda of Lab 8 and the tests publish nothing),
 * {@code METRICS_NAMESPACE} (PlantShop/PlantApi), {@code METRICS_FLUSH_SECONDS} (10), {@code SERVICE_NAME}
 * (plant-api), {@code METRICS_STORAGE_RESOLUTION} (1 = high resolution, allows alarm periods of 10/30 s; or 60).
 */
public record MetricsConfig(boolean enabled, String namespace, String service, String instance,
                            int flushSeconds, int storageResolution) {

    public static final String DEFAULT_NAMESPACE = "PlantShop/PlantApi";
    public static final String DEFAULT_SERVICE = "plant-api";
    static final int DEFAULT_FLUSH_SECONDS = 10;
    static final int DEFAULT_STORAGE_RESOLUTION = 1;

    public MetricsConfig {
        if (flushSeconds < 1) {
            throw new IllegalArgumentException("METRICS_FLUSH_SECONDS must be >= 1, got " + flushSeconds);
        }
        if (storageResolution != 1 && storageResolution != 60) {
            throw new IllegalArgumentException("METRICS_STORAGE_RESOLUTION must be 1 or 60, got " + storageResolution);
        }
    }

    public static MetricsConfig fromEnvironment(Map<String, String> env, String instance) {
        return new MetricsConfig(
                Boolean.parseBoolean(value(env, "METRICS_ENABLED", "false")),
                value(env, "METRICS_NAMESPACE", DEFAULT_NAMESPACE),
                value(env, "SERVICE_NAME", DEFAULT_SERVICE),
                instance,
                Integer.parseInt(value(env, "METRICS_FLUSH_SECONDS", String.valueOf(DEFAULT_FLUSH_SECONDS))),
                Integer.parseInt(value(env, "METRICS_STORAGE_RESOLUTION", String.valueOf(DEFAULT_STORAGE_RESOLUTION))));
    }

    private static String value(Map<String, String> env, String name, String fallback) {
        String value = env.get(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
