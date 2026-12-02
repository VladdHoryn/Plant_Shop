package com.plantshop.lambda.metrics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MetricsWindowTest {

    @Test
    void classifiesStatusesAndAggregatesLatency() {
        MetricsWindow window = new MetricsWindow();
        window.add(200, 2_000_000);
        window.add(201, 4_000_000);
        window.add(404, 1_000_000);
        window.add(500, 9_000_000);
        window.add(503, 3_000_000);

        MetricsWindow.Stats stats = window.drain();

        assertEquals(5, stats.requests());
        assertEquals(2, stats.errors());
        assertEquals(1, stats.clientErrors());
        assertEquals(19_000_000, stats.latencySumNanos());
        assertEquals(1_000_000, stats.latencyMinNanos());
        assertEquals(9_000_000, stats.latencyMaxNanos());
    }

    @Test
    void drainStartsANewWindow() {
        MetricsWindow window = new MetricsWindow();
        window.add(500, 5_000_000);
        window.drain();

        MetricsWindow.Stats empty = window.drain();

        assertEquals(new MetricsWindow.Stats(0, 0, 0, 0, 0, 0), empty);
    }

    @Test
    void negativeDurationsCountAsZero() {
        MetricsWindow window = new MetricsWindow();
        window.add(200, -5);

        MetricsWindow.Stats stats = window.drain();

        assertEquals(0, stats.latencyMinNanos());
        assertEquals(0, stats.latencySumNanos());
    }

    @Test
    void isThreadSafe() throws InterruptedException {
        MetricsWindow window = new MetricsWindow();
        Thread[] threads = new Thread[8];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 10_000; i++) {
                    window.add(i % 10 == 0 ? 500 : 200, 1_000);
                }
            });
        }
        for (Thread thread : threads) {
            thread.join();
        }

        MetricsWindow.Stats stats = window.drain();

        assertEquals(80_000, stats.requests());
        assertEquals(8_000, stats.errors());
        assertEquals(80_000_000, stats.latencySumNanos());
    }
}
