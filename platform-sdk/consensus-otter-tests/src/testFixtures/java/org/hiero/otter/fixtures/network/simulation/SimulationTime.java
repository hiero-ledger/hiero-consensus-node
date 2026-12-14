// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;

/**
 * Converts between instants and the longs the simulated network keeps internally: nanoseconds since the instant the
 * simulation started at.
 */
final class SimulationTime {

    /** The number of nanoseconds in a second. */
    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private SimulationTime() {}

    /**
     * Converts an instant to the nanoseconds since the start. Does not allocate. The result overflows for an instant
     * more than about 292 years from the start.
     *
     * @param start the instant the simulation started at
     * @param time  the instant to convert
     * @return the nanoseconds from {@code start} to {@code time}, negative if {@code time} is before {@code start}
     */
    static long nanosSince(@NonNull final Instant start, @NonNull final Instant time) {
        final long seconds = time.getEpochSecond() - start.getEpochSecond();
        return seconds * NANOS_PER_SECOND + (time.getNano() - start.getNano());
    }

    /**
     * Converts nanoseconds since the start to an instant.
     *
     * @param start the instant the simulation started at
     * @param nanosOffset the nanoseconds since the start
     * @return the instant
     */
    @NonNull
    static Instant instantOf(@NonNull final Instant start, final long nanosOffset) {
        return start.plusNanos(nanosOffset);
    }
}
