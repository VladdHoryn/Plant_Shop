package com.plantshop.lambda.metrics;

/**
 * Aggregates requests between two flushes: client-side aggregation keeps it to one PutMetricData call per
 * flush interval instead of one per request (CloudWatch bills and throttles per call).
 */
final class MetricsWindow {

    private long requests;
    private long errors;
    private long clientErrors;
    private long latencySumNanos;
    private long latencyMinNanos = Long.MAX_VALUE;
    private long latencyMaxNanos;

    synchronized void add(int status, long durationNanos) {
        long nanos = Math.max(0, durationNanos);
        requests++;
        if (status >= 500) {
            errors++;
        } else if (status >= 400) {
            clientErrors++;
        }
        latencySumNanos += nanos;
        latencyMinNanos = Math.min(latencyMinNanos, nanos);
        latencyMaxNanos = Math.max(latencyMaxNanos, nanos);
    }

    /** Returns the totals since the previous call and starts a new window. */
    synchronized Stats drain() {
        Stats stats = new Stats(requests, errors, clientErrors, latencySumNanos,
                requests == 0 ? 0 : latencyMinNanos, latencyMaxNanos);
        requests = 0;
        errors = 0;
        clientErrors = 0;
        latencySumNanos = 0;
        latencyMinNanos = Long.MAX_VALUE;
        latencyMaxNanos = 0;
        return stats;
    }

    /** Totals of one window; latencies in nanoseconds. Errors are 5xx, client errors 4xx. */
    record Stats(long requests, long errors, long clientErrors,
                 long latencySumNanos, long latencyMinNanos, long latencyMaxNanos) {
    }
}
