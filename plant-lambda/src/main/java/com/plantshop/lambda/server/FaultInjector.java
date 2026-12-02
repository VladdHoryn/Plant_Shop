package com.plantshop.lambda.server;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Lab 10: artificial errors and latency, to drive the CloudWatch alarms. Defaults from the environment
 * ({@code FAIL_RATE} 0..1, {@code DELAY_MS}); changed at runtime through {@code /chaos} without a restart.
 * Applies to every request except {@code /health} and {@code /chaos}.
 */
public final class FaultInjector {

    static final long MAX_DELAY_MS = 60_000;

    private final DoubleSupplier random;
    private volatile Settings settings;

    public FaultInjector(Settings initial, DoubleSupplier random) {
        this.settings = initial;
        this.random = random;
    }

    public static FaultInjector fromEnvironment(Map<String, String> env) {
        return new FaultInjector(Settings.of(parseDouble(env.get("FAIL_RATE")), parseLong(env.get("DELAY_MS"))),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    public static FaultInjector disabled() {
        return new FaultInjector(Settings.NONE, () -> 1.0);
    }

    public Settings settings() {
        return settings;
    }

    public void update(Settings next) {
        settings = next;
    }

    /** True for about {@code failRate} of the calls. */
    public boolean shouldFail() {
        double rate = settings.failRate();
        return rate > 0 && random.getAsDouble() < rate;
    }

    public long delayMs() {
        return settings.delayMs();
    }

    private static double parseDouble(String value) {
        return value == null || value.isBlank() ? 0 : Double.parseDouble(value.trim());
    }

    private static long parseLong(String value) {
        return value == null || value.isBlank() ? 0 : Long.parseLong(value.trim());
    }

    public record Settings(double failRate, long delayMs) {

        public static final Settings NONE = new Settings(0, 0);

        public Settings {
            if (Double.isNaN(failRate) || failRate < 0 || failRate > 1) {
                throw new IllegalArgumentException("failRate must be between 0 and 1, got " + failRate);
            }
            if (delayMs < 0 || delayMs > MAX_DELAY_MS) {
                throw new IllegalArgumentException("delayMs must be between 0 and " + MAX_DELAY_MS + ", got " + delayMs);
            }
        }

        public static Settings of(double failRate, long delayMs) {
            return new Settings(failRate, delayMs);
        }
    }
}
