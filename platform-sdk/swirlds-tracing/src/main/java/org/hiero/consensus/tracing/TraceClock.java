// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.time.Instant;
import java.util.function.LongSupplier;

/**
 * Converts {@link System#nanoTime()} into epoch nanoseconds using a single calibration pair
 * captured once at construction. {@code System.nanoTime()}'s own javadoc guarantees the origin is
 * fixed for the lifetime of one JVM instance, so a single calibration is sufficient — no periodic
 * resync is needed. All CN nodes and clients are PTP-synced, so {@code epochNanos()} values from
 * different processes are directly comparable.
 */
public final class TraceClock {

    private final LongSupplier nanoTimeSource;
    private final long nanoTime0;
    private final long epochNanos0;

    public TraceClock() {
        this(System::nanoTime, TraceClock::realEpochNanos);
    }

    /** Package-private: lets tests calibrate against fake clocks instead of real ones. */
    TraceClock(final LongSupplier nanoTimeSource, final LongSupplier epochNanosSource) {
        this.nanoTimeSource = nanoTimeSource;
        this.nanoTime0 = nanoTimeSource.getAsLong();
        this.epochNanos0 = epochNanosSource.getAsLong();
    }

    private static long realEpochNanos() {
        final Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }

    /** The current wall-clock time, in epoch nanoseconds, derived from the calibrated offset. */
    public long epochNanos() {
        return epochNanos0 + (nanoTimeSource.getAsLong() - nanoTime0);
    }
}
