// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

/**
 * Nodes that are requested from the teacher in one request: {@code count} consecutive paths starting at
 * {@code firstPath}.
 *
 * <p>The traversal order requests nodes that it decides on together in one range, such as the grand children of
 * a dirty internal node, or consecutive dirty leaves, so a range doesn't request anything the traversal wouldn't
 * request anyway. A range holds either internal nodes only or leaves only.
 *
 * <p>An empty range, with no nodes, is never requested. Traversal orders return it when no node is available to
 * request at the moment, see {@link NodeTraversalOrder#NOT_AVAILABLE_YET}.
 *
 * @param firstPath the first path in the range
 * @param count the number of nodes in the range, from 0 to {@link #MAX_SIZE}
 */
public record NodeRange(long firstPath, int count) {

    /** The largest number of nodes in a range. A response marks the range's dirty nodes in a byte. */
    public static final int MAX_SIZE = Byte.SIZE;

    /**
     * Creates a range.
     *
     * @throws IllegalArgumentException if the count is negative or greater than {@link #MAX_SIZE}
     */
    public NodeRange {
        if ((count < 0) || (count > MAX_SIZE)) {
            throw new IllegalArgumentException("Wrong range node count: " + count);
        }
    }

    /**
     * Creates a range of a single node.
     *
     * @param path the node path
     */
    public NodeRange(final long path) {
        this(path, 1);
    }

    /**
     * Checks whether this range has no nodes.
     *
     * @return true if the count is 0
     */
    public boolean isEmpty() {
        return count == 0;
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
