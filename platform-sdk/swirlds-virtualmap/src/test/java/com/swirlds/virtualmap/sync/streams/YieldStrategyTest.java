// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.hiero.base.concurrent.SpinThenParkBackoff;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class YieldStrategyTest {

    @ParameterizedTest
    @EnumSource(
            value = YieldStrategy.class,
            names = {"BACK_OFF"},
            mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("Strategies other than BACK_OFF don't change the step")
    void stepUnchanged(final YieldStrategy strategy) {
        assertEquals(0, strategy.yield(0));
        assertEquals(5, strategy.yield(5));
    }

    @Test
    @DisplayName("BACK_OFF spins, then parks longer and longer, up to its cap")
    void backOffSteps() {
        int step = 0;
        for (int i = 0; i < SpinThenParkBackoff.SPIN_LIMIT; i++) {
            step = YieldStrategy.BACK_OFF.yield(step);
        }
        assertEquals(SpinThenParkBackoff.SPIN_LIMIT, step, "Spins first");

        // Parks of 1µs, 2µs, ... up to the 1ms cap, about 11ms in total
        int last = step;
        for (int i = 0; i < 20; i++) {
            step = YieldStrategy.BACK_OFF.yield(step);
            assertTrue(step >= last, "The step never goes back");
            last = step;
        }
        assertEquals(SpinThenParkBackoff.SPIN_LIMIT + 10, step, "Parks are capped at 1µs << 10");
    }

    @Test
    @DisplayName("BACK_OFF doesn't wait while the thread is interrupted, and leaves the flag set")
    void backOffKeepsInterrupt() {
        Thread.currentThread().interrupt();
        try {
            final long start = System.nanoTime();
            int step = SpinThenParkBackoff.SPIN_LIMIT + 10;
            for (int i = 0; i < 1_000; i++) {
                step = YieldStrategy.BACK_OFF.yield(step);
            }
            assertTrue(System.nanoTime() - start < 1_000_000_000L, "1000 parks of 1ms must not wait");
            assertTrue(Thread.currentThread().isInterrupted(), "The interrupt flag stays set");
        } finally {
            Thread.interrupted();
        }
    }
}
