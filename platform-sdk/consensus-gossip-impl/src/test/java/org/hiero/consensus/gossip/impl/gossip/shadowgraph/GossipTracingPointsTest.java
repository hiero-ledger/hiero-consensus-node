// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.gossip.shadowgraph;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.hiero.consensus.tracing.Point;
import org.junit.jupiter.api.Test;

class GossipTracingPointsTest {

    /**
     * Compile-time wiring check: confirms that {@link Point#EVENT_GOSSIP_RECEIVED_BROADCAST} and
     * {@link Point#EVENT_GOSSIP_RECEIVED_SYNC} exist on the {@code Point} enum (Task 1) and are
     * reachable from this module. The actual arrival-timestamp wiring is exercised by the
     * embedded-network integration tests.
     */
    @Test
    void gossipReceivedPointsExist() {
        assertNotNull(Point.EVENT_GOSSIP_RECEIVED_BROADCAST);
        assertNotNull(Point.EVENT_GOSSIP_RECEIVED_SYNC);
    }
}
