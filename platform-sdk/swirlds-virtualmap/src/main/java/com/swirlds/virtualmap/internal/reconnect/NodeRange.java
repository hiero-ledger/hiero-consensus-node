// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.swirlds.virtualmap.MerklePathUtils;
import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * Nodes that are requested from the teacher in one request: {@code count} consecutive paths starting at
 * {@code firstPath}.
 *
 * <p>The traversal order requests nodes that it decides on together in one range, such as the grand children of
 * a dirty internal node, or consecutive dirty leaves, so a range doesn't request anything the traversal wouldn't
 * request anyway. A range holds either internal nodes only or leaves only.
 *
 * @param firstPath the first path in the range
 * @param count the number of nodes in the range, from 1 to {@link #MAX_SIZE}
 */
public record NodeRange(long firstPath, int count) {

    /** The largest number of nodes in a range. A response marks the range's dirty nodes in a byte. */
    public static final int MAX_SIZE = Byte.SIZE;

    /**
     * May be returned by {@link NodeTraversalOrder#getNextInternalRangeToSend()} or
     * {@link NodeTraversalOrder#getNextLeafRangeToSend()} to indicate that no range is available at the moment. The
     * learning will not be terminated, and the traversal order will be asked for a range again shortly.
     */
    public static final NodeRange NOT_AVAILABLE_YET = new NodeRange(NodeTraversalOrder.PATH_NOT_AVAILABLE_YET, 1);

    /**
     * Creates a range.
     *
     * @throws IllegalArgumentException if the count is less than 1 or greater than {@link #MAX_SIZE}
     */
    public NodeRange {
        if ((count < 1) || (count > MAX_SIZE)) {
            throw new IllegalArgumentException("Wrong range node count: " + count);
        }
    }

    /**
     * Creates a range of a single node.
     *
     * @param path the node path
     * @return the range with the node
     */
    public static NodeRange single(final long path) {
        return new NodeRange(path, 1);
    }

    /**
     * Converts a path returned by a traversal order that requests single nodes to a range.
     *
     * @param path a node path, {@link MerklePathUtils#INVALID_PATH} if there is nothing to request, or
     *     {@link NodeTraversalOrder#PATH_NOT_AVAILABLE_YET} if nothing is available at the moment
     * @return the range of the single node, {@link #NOT_AVAILABLE_YET}, or null for {@link MerklePathUtils#INVALID_PATH}
     */
    @Nullable
    public static NodeRange ofPath(final long path) {
        if (path == MerklePathUtils.INVALID_PATH) {
            return null;
        }
        return (path == NodeTraversalOrder.PATH_NOT_AVAILABLE_YET) ? NOT_AVAILABLE_YET : single(path);
    }

    /**
     * Returns the last path in this range.
     *
     * @return {@code firstPath + count - 1}
     */
    public long lastPath() {
        return firstPath + count - 1;
    }
}
