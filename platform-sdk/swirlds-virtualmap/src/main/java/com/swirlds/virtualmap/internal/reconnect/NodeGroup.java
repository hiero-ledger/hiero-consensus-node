// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.swirlds.virtualmap.MerklePathUtils;

/**
 * Nodes that are requested from the teacher in one request: some or all of the nodes {@code depth} ranks below
 * {@code path}. A group of depth 0 is the node at {@code path} itself.
 *
 * <p>The traversal order requests nodes that it decides on together in one group, such as the nodes a few ranks
 * below a dirty internal node, or consecutive leaves, so a group doesn't request anything the traversal wouldn't
 * request anyway.
 *
 * @param path the path of the group's parent, or of the node itself for a group of depth 0
 * @param depth the number of ranks between {@code path} and the group's nodes, from 0 to {@link #MAX_DEPTH}
 * @param mask the group's nodes: bit {@code i} is set if the {@code i}-th node from the left, {@code depth} ranks
 *     below {@code path}, is in the group. At least one bit is set
 */
public record NodeGroup(long path, int depth, int mask) {

    /** The largest group depth. A group has at most {@code 2^MAX_DEPTH} nodes, so its mask fits in a byte. */
    public static final int MAX_DEPTH = 3;

    /**
     * May be returned by {@link NodeTraversalOrder#getNextInternalGroupToSend()} or
     * {@link NodeTraversalOrder#getNextLeafGroupToSend()} to indicate that no group is available at the moment. See
     * {@link NodeTraversalOrder#PATH_NOT_AVAILABLE_YET}.
     */
    public static final NodeGroup NOT_AVAILABLE_YET = new NodeGroup(NodeTraversalOrder.PATH_NOT_AVAILABLE_YET, 0, 1);

    /**
     * Creates a group.
     *
     * @throws IllegalArgumentException if the depth is out of range, or the mask is empty or has bits beyond the
     *     group's nodes
     */
    public NodeGroup {
        if ((depth < 0) || (depth > MAX_DEPTH)) {
            throw new IllegalArgumentException("Wrong group depth: " + depth);
        }
        if ((mask == 0) || ((mask >>> (1 << depth)) != 0)) {
            throw new IllegalArgumentException("Wrong group mask: " + mask + ", depth=" + depth);
        }
    }

    /**
     * Creates a group of a single node.
     *
     * @param path the node path
     * @return a group of depth 0 with the node
     */
    public static NodeGroup single(final long path) {
        return new NodeGroup(path, 0, 1);
    }

    /**
     * Returns the number of nodes in this group.
     *
     * @return the number of bits set in the mask
     */
    public int size() {
        return Integer.bitCount(mask);
    }

    /**
     * Returns the path of the leftmost node {@code depth} ranks below {@code path}, whether it's in the group or not.
     * The node at mask bit {@code i} has path {@code firstPath() + i}.
     *
     * @return the path of the node at mask bit 0
     */
    public long firstPath() {
        return MerklePathUtils.getLeftGrandChildPath(path, depth);
    }
}
