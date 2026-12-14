// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TraceClockTest {

    @Test
    void epochNanosTracksFakeNanoTimeSourceFromCalibration() {
        final AtomicLong fakeNanoTime = new AtomicLong(1_000_000_000L);
        final TraceClock clock = new TraceClock(fakeNanoTime::get, () -> 5_000_000_000_000L);

        assertEquals(5_000_000_000_000L, clock.epochNanos());

        fakeNanoTime.addAndGet(250_000L);
        assertEquals(5_000_000_250_000L, clock.epochNanos());

        fakeNanoTime.addAndGet(1_000_000_000L);
        assertEquals(5_001_000_250_000L, clock.epochNanos());
    }

    @Test
    void realClockProducesPlausibleEpochNanos() {
        final TraceClock clock = new TraceClock();
        final long nowNanos = clock.epochNanos();
        final long wallClockNanos = System.currentTimeMillis() * 1_000_000L;
        // Allow a generous 5-second tolerance band — this is a sanity check, not a precision test.
        assertTrue(Math.abs(nowNanos - wallClockNanos) < 5_000_000_000L);
    }
}
