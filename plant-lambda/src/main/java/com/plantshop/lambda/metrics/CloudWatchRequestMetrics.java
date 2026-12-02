package com.plantshop.lambda.metrics;

import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;
import software.amazon.awssdk.services.cloudwatch.model.StatisticSet;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lab 10: publishes request metrics to CloudWatch (LocalStack) with {@code PutMetricData}.
 * <p>
 * Requests are aggregated in memory and sent once per flush interval as one call. Every metric is sent twice:
 * with dimension {@code Service} (the aggregate over all instances: CloudWatch never aggregates across
 * dimensions by itself) and with {@code Instance} only. Not {@code Service, Instance}: LocalStack (2026.11) matches
 * a query by dimension subset, so a {@code Service}-only query would also add up the per-instance series and
 * double every count (real CloudWatch matches the exact dimension set).
 * <pre>
 * Requests      Count         handled requests (without /health)
 * Errors        Count         5xx responses
 * ClientErrors  Count         4xx responses
 * Latency       Milliseconds  StatisticSet: SampleCount = requests, Sum/Min/Max of the durations
 * ErrorRate     Percent       StatisticSet: one sample per request, 100 for a 5xx, 0 otherwise,
 *                             so Average over any period = exact share of 5xx in % (weighted by requests).
 *                             Replaces metric math (100*Errors/Requests), which LocalStack does not support.
 * </pre>
 * Counts are sent as 0 when idle; Latency and ErrorRate only when there were requests (SampleCount must be > 0).
 * A failed call is logged and its window dropped: metrics never fail or slow down a request.
 */
public final class CloudWatchRequestMetrics implements RequestMetrics {

    private final CloudWatchClient client;
    private final MetricsConfig config;
    private final Clock clock;
    private final MetricsWindow window = new MetricsWindow();
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private ScheduledExecutorService scheduler;

    public CloudWatchRequestMetrics(CloudWatchClient client, MetricsConfig config, Clock clock) {
        this.client = client;
        this.config = config;
        this.clock = clock;
    }

    public static CloudWatchClient clientFromEnvironment(Map<String, String> env) {
        var builder = CloudWatchClient.builder()
                .httpClient(UrlConnectionHttpClient.create())
                .region(Region.of(env.getOrDefault("AWS_REGION", "us-east-1")));
        String endpoint = env.get("AWS_ENDPOINT_URL");
        if (endpoint != null && !endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        return builder.build();
    }

    /** Starts the periodic flush on a daemon thread. */
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "cloudwatch-metrics");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleAtFixedRate(this::flush, config.flushSeconds(), config.flushSeconds(), TimeUnit.SECONDS);
    }

    @Override
    public void record(int status, long durationNanos) {
        window.add(status, durationNanos);
    }

    /** Sends the current window; returns false if the call failed. */
    public boolean flush() {
        MetricsWindow.Stats stats = window.drain();
        try {
            client.putMetricData(request(stats, clock.instant()));
            published.incrementAndGet();
            return true;
        } catch (RuntimeException e) {
            failed.incrementAndGet();
            System.err.println("{\"instance\":\"" + config.instance() + "\",\"event\":\"metrics-publish-failed\","
                    + "\"requests\":" + stats.requests() + ",\"error\":\"" + String.valueOf(e.getMessage())
                    .replace("\"", "'") + "\"}");
            return false;
        }
    }

    public long publishedCalls() {
        return published.get();
    }

    public long failedCalls() {
        return failed.get();
    }

    /** Stops the timer and sends the last window (called from the SIGTERM hook). */
    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        flush();
    }

    PutMetricDataRequest request(MetricsWindow.Stats stats, Instant timestamp) {
        List<MetricDatum> data = new ArrayList<>();
        Dimension service = Dimension.builder().name("Service").value(config.service()).build();
        Dimension instance = Dimension.builder().name("Instance").value(config.instance()).build();
        for (List<Dimension> dimensions : List.of(List.of(service), List.of(instance))) {
            data.add(value("Requests", stats.requests(), StandardUnit.COUNT, dimensions, timestamp));
            data.add(value("Errors", stats.errors(), StandardUnit.COUNT, dimensions, timestamp));
            data.add(value("ClientErrors", stats.clientErrors(), StandardUnit.COUNT, dimensions, timestamp));
            if (stats.requests() > 0) {
                data.add(statistics("Latency", StatisticSet.builder()
                        .sampleCount((double) stats.requests())
                        .sum(millis(stats.latencySumNanos()))
                        .minimum(millis(stats.latencyMinNanos()))
                        .maximum(millis(stats.latencyMaxNanos()))
                        .build(), StandardUnit.MILLISECONDS, dimensions, timestamp));
                data.add(statistics("ErrorRate", StatisticSet.builder()
                        .sampleCount((double) stats.requests())
                        .sum(100.0 * stats.errors())
                        .minimum(stats.errors() == stats.requests() ? 100.0 : 0.0)
                        .maximum(stats.errors() > 0 ? 100.0 : 0.0)
                        .build(), StandardUnit.PERCENT, dimensions, timestamp));
            }
        }
        return PutMetricDataRequest.builder().namespace(config.namespace()).metricData(data).build();
    }

    private MetricDatum value(String name, long value, StandardUnit unit, List<Dimension> dimensions,
                              Instant timestamp) {
        return MetricDatum.builder().metricName(name).dimensions(dimensions).timestamp(timestamp)
                .value((double) value).unit(unit).storageResolution(config.storageResolution()).build();
    }

    private MetricDatum statistics(String name, StatisticSet set, StandardUnit unit, List<Dimension> dimensions,
                                   Instant timestamp) {
        return MetricDatum.builder().metricName(name).dimensions(dimensions).timestamp(timestamp)
                .statisticValues(set).unit(unit).storageResolution(config.storageResolution()).build();
    }

    private static double millis(long nanos) {
        return Math.round(nanos / 1_000.0) / 1_000.0;
    }
}
