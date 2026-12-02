package com.plantshop.lambda.server;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FaultInjectorTest {

    @Test
    void failsAboutTheConfiguredShare() {
        Random random = new Random(42);
        FaultInjector faults = new FaultInjector(FaultInjector.Settings.of(0.3, 0), random::nextDouble);

        int failures = 0;
        for (int i = 0; i < 10_000; i++) {
            if (faults.shouldFail()) {
                failures++;
            }
        }

        assertEquals(3_000, failures, 150);
    }

    @Test
    void zeroAndOneAreExact() {
        assertFalse(new FaultInjector(FaultInjector.Settings.NONE, () -> 0.0).shouldFail());
        assertTrue(new FaultInjector(FaultInjector.Settings.of(1, 0), () -> 0.999_999).shouldFail());
    }

    @Test
    void readsDefaultsFromTheEnvironment() {
        FaultInjector faults = FaultInjector.fromEnvironment(Map.of("FAIL_RATE", "0.25", "DELAY_MS", "150"));
        assertEquals(FaultInjector.Settings.of(0.25, 150), faults.settings());
        assertEquals(150, faults.delayMs());

        assertEquals(FaultInjector.Settings.NONE, FaultInjector.fromEnvironment(Map.of()).settings());
    }

    @Test
    void rejectsInvalidSettings() {
        assertThrows(IllegalArgumentException.class, () -> FaultInjector.Settings.of(1.5, 0));
        assertThrows(IllegalArgumentException.class, () -> FaultInjector.Settings.of(-0.1, 0));
        assertThrows(IllegalArgumentException.class, () -> FaultInjector.Settings.of(Double.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> FaultInjector.Settings.of(0, -1));
        assertThrows(IllegalArgumentException.class, () -> FaultInjector.Settings.of(0, 60_001));
    }

    @Test
    void disabledNeverFails() {
        FaultInjector faults = FaultInjector.disabled();
        assertFalse(faults.shouldFail());
        assertEquals(0, faults.delayMs());
    }
}
