// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.swirlds.virtualmap.MerklePathUtils;
import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * Nodes that are requested from the teacher in one request: some of the {@link #MAX_SIZE} consecutive paths
 * starting at {@code firstPath}.
 *
 * <p>The traversal order requests nodes that it decides on together in one group, such as the grand children of
 * a dirty internal node, or consecutive dirty leaves, so a group doesn't request anything the traversal wouldn't
 * request anyway. A group holds either internal nodes only or leaves only.
 *
 * <p>A group is normalized when it's created: {@code firstPath} is moved to the first path in the group, so bit 0
 * of the mask is always set. Two groups with the same nodes are equal.
 *
 * @param firstPath the first path in the group
 * @param mask the group's nodes: bit {@code i} is set if the node at {@code firstPath + i} is in the group. At least
 *     one bit is set, and no bit at {@link #MAX_SIZE} or above
 */
public record NodeGroup(long firstPath, int mask) {

    /** The largest number of nodes in a group. A group's mask fits in a byte. */
    public static final int MAX_SIZE = Byte.SIZE;

    /**
     * May be returned by {@link NodeTraversalOrder#getNextInternalGroupToSend()} or
     * {@link NodeTraversalOrder#getNextLeafGroupToSend()} to indicate that no group is available at the moment. The
     * learning will not be terminated, and the traversal order will be asked for a group again shortly.
     */
    public static final NodeGroup NOT_AVAILABLE_YET = new NodeGroup(NodeTraversalOrder.PATH_NOT_AVAILABLE_YET, 1);

    /**
     * Creates a group, and normalizes it, so bit 0 of the mask is set.
     *
     * @throws IllegalArgumentException if the mask is empty or has bits at {@link #MAX_SIZE} or above
     */
    public NodeGroup {
        if ((mask == 0) || ((mask >>> MAX_SIZE) != 0)) {
            throw new IllegalArgumentException("Wrong group mask: " + mask);
        }
        final int skip = Integer.numberOfTrailingZeros(mask);
        firstPath += skip;
        mask >>>= skip;
    }

    /**
     * Creates a group of a single node.
     *
     * @param path the node path
     * @return the group with the node
     */
    public static NodeGroup single(final long path) {
        return new NodeGroup(path, 1);
    }

    /**
     * Converts a path returned by a traversal order that requests single nodes to a group.
     *
     * @param path a node path, {@link MerklePathUtils#INVALID_PATH} if there is nothing to request, or
     *     {@link NodeTraversalOrder#PATH_NOT_AVAILABLE_YET} if nothing is available at the moment
     * @return the group of the single node, {@link #NOT_AVAILABLE_YET}, or null for {@link MerklePathUtils#INVALID_PATH}
     */
    @Nullable
    public static NodeGroup ofPath(final long path) {
        if (path == MerklePathUtils.INVALID_PATH) {
            return null;
        }
        return (path == NodeTraversalOrder.PATH_NOT_AVAILABLE_YET) ? NOT_AVAILABLE_YET : single(path);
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
     * Returns the last path in this group.
     *
     * @return the path of the highest mask bit
     */
    public long lastPath() {
        return firstPath + (Integer.SIZE - 1 - Integer.numberOfLeadingZeros(mask));
    }

    /**
     * Returns whether the node at {@code firstPath + bit} is in this group.
     *
     * @param bit the node index from {@code firstPath}, from 0 to {@link #MAX_SIZE} - 1
     * @return true if the node is in the group
     */
    public boolean contains(final int bit) {
        return (mask & (1 << bit)) != 0;
    }
}
