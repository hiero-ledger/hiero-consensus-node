// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.internal;

/**
 * How a network assigns node IDs to the nodes it creates. IDs are always assigned in increasing order.
 */
public enum NodeIdAssignment {
    /**
     * Each node gets the ID right after the previous one, starting at the first node ID.
     */
    SEQUENTIAL,

    /**
     * Each node gets an ID one to three steps after the previous one, chosen at random, so that tests do not come to
     * rely on node IDs being contiguous.
     */
    WITH_RANDOM_GAPS
}
