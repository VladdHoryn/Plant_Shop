package com.plantshop.lambda.metrics;

/**
 * Lab 10: one call per handled HTTP request. Implementations must be cheap and thread-safe:
 * they run on the request thread of every request.
 */
public interface RequestMetrics extends AutoCloseable {

    void record(int status, long durationNanos);

    /** Flushes what is left and releases resources; never throws. */
    @Override
    default void close() {
    }

    static RequestMetrics noop() {
        return (status, durationNanos) -> { };
    }
}
