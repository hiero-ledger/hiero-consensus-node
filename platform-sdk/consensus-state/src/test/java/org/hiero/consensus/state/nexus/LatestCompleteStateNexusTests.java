// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state.nexus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.ConsensusLayerStatus;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.test.fixtures.RandomSignedStateGenerator;
import org.junit.jupiter.api.Test;

/**
 * Tests specific to the {@link LatestCompleteStateNexus}
 */
public class LatestCompleteStateNexusTests {

    /**
     * Verifies that updating the platform status to {@code FREEZING} releases a reservation on the state
     */
    @Test
    void platformStatusUpdateToFreezingTest() {
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final LatestCompleteStateNexus nexus = new DefaultLatestCompleteStateNexus(configuration, new NoOpMetrics());
        final int round = 456;
        final SignedState state =
                new RandomSignedStateGenerator().setRound(round).build();
        try (final ReservedSignedState ignored = state.reserve("test")) {
            final ReservedSignedState reservationForNexus = state.reserve("nexus");
            nexus.setState(reservationForNexus);
            assertEquals(2, state.getReservationCount(), "There should be 2 reservations: test and nexus");

            nexus.updateConsensusLayerStatus(ConsensusLayerStatus.FREEZING);
            assertEquals(
                    1,
                    state.getReservationCount(),
                    "Updating the platform status to FREEZING should reduce the reservations by 1");
            assertTrue(reservationForNexus.isClosed(), "Reservation held by nexus should be closed");
            try (final ReservedSignedState nexusState = nexus.getState("check for null")) {
                assertNull(nexusState, "Nexus should no longer have a state");
            }
        }
    }

    /**
     *
     * Verifies that updating the platform status to anything other than {@code FREEZING} does not release a reservation
     * on the state
     */
    @Test
    void platformStatusUpdateToNotFreezingTest() {
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final LatestCompleteStateNexus nexus = new DefaultLatestCompleteStateNexus(configuration, new NoOpMetrics());
        final int round = 456;
        final SignedState state =
                new RandomSignedStateGenerator().setRound(round).build();
        try (final ReservedSignedState reservationForNexus = state.reserve("nexus")) {
            nexus.setState(reservationForNexus);
            assertEquals(1, state.getReservationCount(), "There should be 1 reservation: nexus");

            for (final ConsensusLayerStatus status : ConsensusLayerStatus.values()) {
                if (!ConsensusLayerStatus.FREEZING.equals(status)) {
                    nexus.updateConsensusLayerStatus(status);
                    assertEquals(
                            1,
                            state.getReservationCount(),
                            "Updating the platform status to anything other than FREEZING should not reduce the reservations");
                    assertFalse(reservationForNexus.isClosed(), "Reservation held by nexus should remain open");
                    try (final ReservedSignedState nexusState = nexus.getState("check for null")) {
                        assertNotNull(nexusState, "Nexus should still have a state");
                    }
                }
            }
        }
    }
}
