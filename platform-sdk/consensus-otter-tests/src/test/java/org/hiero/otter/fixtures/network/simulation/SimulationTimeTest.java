// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SimulationTimeTest {

    /** A start that is not on a whole second, so that conversions cross second boundaries. */
    private static final Instant START = Instant.parse("2024-01-01T00:00:00.750Z");

    @Test
    @DisplayName("an instant converts to the nanoseconds since the start, before or after it")
    void nanosSinceMeasuresFromTheStart() {
        assertThat(SimulationTime.nanosSince(START, START)).isZero();
        assertThat(SimulationTime.nanosSince(START, START.plusNanos(1))).isEqualTo(1);
        assertThat(SimulationTime.nanosSince(START, START.minusNanos(1))).isEqualTo(-1);
        // crosses into the next second, so the nanoseconds within the second wrap round
        assertThat(SimulationTime.nanosSince(START, START.plusMillis(500))).isEqualTo(500_000_000L);
        assertThat(SimulationTime.nanosSince(START, START.plusSeconds(3600).plusNanos(7)))
                .isEqualTo(3_600_000_000_007L);
        assertThat(SimulationTime.nanosSince(START, START.minusSeconds(2))).isEqualTo(-2_000_000_000L);
    }

    @Test
    @DisplayName("nanoseconds since the start convert back to the instant they came from")
    void instantOfIsTheInverseOfNanosSince() {
        assertThat(SimulationTime.instantOf(START, 0)).isEqualTo(START);
        assertThat(SimulationTime.instantOf(START, 500_000_000L)).isEqualTo(START.plusMillis(500));
        assertThat(SimulationTime.instantOf(START, -1)).isEqualTo(START.minusNanos(1));
        final Instant later = START.plusSeconds(3600).plusNanos(7);
        assertThat(SimulationTime.instantOf(START, SimulationTime.nanosSince(START, later)))
                .isEqualTo(later);
    }
}
