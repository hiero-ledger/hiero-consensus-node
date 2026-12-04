// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

/**
 * Whether a node is sent copies of its own events that other nodes forward.
 */
public enum Echoes {
    /**
     * A node is sent a forwarded copy of its own event like it is sent any other, which is subject to the rule that
     * only a copy that arrives before every other copy in flight to the node is sent.
     */
    SEND,

    /**
     * A node is sent no forwarded copy of its own event.
     */
    NOT_SEND
}
