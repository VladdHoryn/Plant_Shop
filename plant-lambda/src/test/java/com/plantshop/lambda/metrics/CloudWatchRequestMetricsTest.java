package com.plantshop.lambda.metrics;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CloudWatchRequestMetricsTest {

    private static final Instant NOW = Instant.parse("2026-12-02T11:00:00Z");
    private static final MetricsConfig CONFIG =
            new MetricsConfig(true, "PlantShop/PlantApi", "plant-api", "plant-api-2", 10, 1);

    private final CloudWatchClient client = mock(CloudWatchClient.class);
    private final CloudWatchRequestMetrics metrics =
            new CloudWatchRequestMetrics(client, CONFIG, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void publishesCountsLatencyAndErrorRateForTheServiceAndForTheInstance() {
        metrics.record(200, 10_000_000);
        metrics.record(200, 30_000_000);
        metrics.record(404, 5_000_000);
        metrics.record(500, 75_000_000);

        assertTrue(metrics.flush());

        PutMetricDataRequest request = captured(1).getFirst();
        assertEquals("PlantShop/PlantApi", request.namespace());
        assertEquals(10, request.metricData().size());
        for (List<Dimension> dimensions : List.of(service(), instanceOnly())) {
            assertEquals(4.0, datum(request, "Requests", dimensions).value());
            assertEquals(1.0, datum(request, "Errors", dimensions).value());
            assertEquals(1.0, datum(request, "ClientErrors", dimensions).value());

            MetricDatum latency = datum(request, "Latency", dimensions);
            assertEquals(StandardUnit.MILLISECONDS, latency.unit());
            assertEquals(4.0, latency.statisticValues().sampleCount());
            assertEquals(120.0, latency.statisticValues().sum());
            assertEquals(5.0, latency.statisticValues().minimum());
            assertEquals(75.0, latency.statisticValues().maximum());

            MetricDatum errorRate = datum(request, "ErrorRate", dimensions);
            assertEquals(StandardUnit.PERCENT, errorRate.unit());
            // Average = Sum / SampleCount = 100 / 4 = 25 % of the requests were 5xx
            assertEquals(4.0, errorRate.statisticValues().sampleCount());
            assertEquals(100.0, errorRate.statisticValues().sum());
            assertEquals(0.0, errorRate.statisticValues().minimum());
            assertEquals(100.0, errorRate.statisticValues().maximum());
        }
        for (MetricDatum datum : request.metricData()) {
            assertEquals(NOW, datum.timestamp());
            assertEquals(1, datum.storageResolution());
        }
    }

    @Test
    void idleWindowPublishesZeroCountsOnly() {
        assertTrue(metrics.flush());

        PutMetricDataRequest request = captured(1).getFirst();
        assertEquals(6, request.metricData().size());
        assertEquals(0.0, datum(request, "Requests", service()).value());
        assertEquals(0.0, datum(request, "Errors", instanceOnly()).value());
        assertNull(find(request, "Latency", service()));
        assertNull(find(request, "ErrorRate", service()));
    }

    @Test
    void errorRateIsHundredWhenEveryRequestFailed() {
        metrics.record(503, 1_000_000);
        metrics.record(500, 1_000_000);

        metrics.flush();

        MetricDatum errorRate = datum(captured(1).getFirst(), "ErrorRate", service());
        assertEquals(100.0, errorRate.statisticValues().minimum());
        assertEquals(200.0, errorRate.statisticValues().sum());
    }

    @Test
    void eachFlushSendsOnlyItsOwnWindow() {
        metrics.record(200, 1_000_000);
        metrics.flush();
        metrics.record(200, 1_000_000);
        metrics.record(200, 1_000_000);
        metrics.flush();

        List<PutMetricDataRequest> requests = captured(2);
        assertEquals(1.0, datum(requests.get(0), "Requests", service()).value());
        assertEquals(2.0, datum(requests.get(1), "Requests", service()).value());
    }

    @Test
    void aFailedCallIsCountedAndDoesNotThrow() {
        when(client.putMetricData(any(PutMetricDataRequest.class)))
                .thenThrow(CloudWatchException.builder().message("throttled").build());
        metrics.record(200, 1_000_000);

        assertFalse(metrics.flush());

        assertEquals(1, metrics.failedCalls());
        assertEquals(0, metrics.publishedCalls());
    }

    @Test
    void closeSendsTheLastWindow() {
        metrics.record(200, 1_000_000);

        metrics.close();

        assertEquals(1.0, datum(captured(1).getFirst(), "Requests", service()).value());
    }

    @Test
    void configIsReadFromTheEnvironment() {
        MetricsConfig defaults = MetricsConfig.fromEnvironment(Map.of(), "i-1");
        assertFalse(defaults.enabled());
        assertEquals("PlantShop/PlantApi", defaults.namespace());
        assertEquals("plant-api", defaults.service());
        assertEquals(10, defaults.flushSeconds());
        assertEquals(1, defaults.storageResolution());

        MetricsConfig custom = MetricsConfig.fromEnvironment(Map.of("METRICS_ENABLED", "true",
                "METRICS_NAMESPACE", "Test/Ns", "SERVICE_NAME", "svc", "METRICS_FLUSH_SECONDS", "5",
                "METRICS_STORAGE_RESOLUTION", "60"), "i-2");
        assertEquals(new MetricsConfig(true, "Test/Ns", "svc", "i-2", 5, 60), custom);
    }

    private List<PutMetricDataRequest> captured(int calls) {
        ArgumentCaptor<PutMetricDataRequest> captor = ArgumentCaptor.forClass(PutMetricDataRequest.class);
        verify(client, times(calls)).putMetricData(captor.capture());
        return captor.getAllValues();
    }

    private static List<Dimension> service() {
        return List.of(Dimension.builder().name("Service").value("plant-api").build());
    }

    private static List<Dimension> instanceOnly() {
        return List.of(Dimension.builder().name("Instance").value("plant-api-2").build());
    }

    private static MetricDatum datum(PutMetricDataRequest request, String name, List<Dimension> dimensions) {
        MetricDatum datum = find(request, name, dimensions);
        if (datum == null) {
            throw new AssertionError("No " + name + " with " + dimensions);
        }
        return datum;
    }

    private static MetricDatum find(PutMetricDataRequest request, String name, List<Dimension> dimensions) {
        return request.metricData().stream()
                .filter(d -> d.metricName().equals(name) && d.dimensions().equals(dimensions))
                .findFirst().orElse(null);
    }
}
