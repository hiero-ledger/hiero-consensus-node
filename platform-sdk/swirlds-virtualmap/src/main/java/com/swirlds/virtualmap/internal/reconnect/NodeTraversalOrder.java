// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * Defines which nodes the learner requests from the teacher, and in which order.
 *
 * <p>The learner sends requests for ranges of nodes, see {@link #getNextInternalRangeToSend()} and
 * {@link #getNextLeafRangeToSend()}. A traversal order that requests single nodes returns ranges of one node, see
 * {@link NodeRange#ofPath(long)}.
 */
public interface NodeTraversalOrder {

    /**
     * The path of {@link NodeRange#NOT_AVAILABLE_YET}. A traversal order that requests single nodes may use it to
     * indicate that no path to send is available at the moment, see {@link NodeRange#ofPath(long)}.
     */
    long PATH_NOT_AVAILABLE_YET = -2L;

    /**
     * This method is called when the first node, which is always the root node, is received from
     * the teacher along with information about virtual tree leaf path range.
     *
     * @param oldFirstLeafPath the first leaf path in learner's virtual tree
     * @param oldLastLeafPath the last leaf path in learner's virtual tree
     * @param firstLeafPath the first leaf path in teacher's virtual tree
     * @param lastLeafPath the last leaf path in teacher's virtual tree
     */
    void start(
            final long oldFirstLeafPath, final long oldLastLeafPath, final long firstLeafPath, final long lastLeafPath);

    /**
     * Returns the next range of internal nodes to send to the teacher. This method may be called in parallel on
     * multiple threads.
     *
     * <p>This method may return null, to indicate that there is no internal node to send at the moment. The
     * learner may decide to proceed with sending leaves and / or call this method again later.
     *
     * @return the next range of internal nodes, {@link NodeRange#NOT_AVAILABLE_YET}, or null if no internal node to
     *     send is known at the moment
     */
    @Nullable
    NodeRange getNextInternalRangeToSend();

    /**
     * Returns the next range of leaves to send to the teacher. Leaves are sent in path order. This method may be
     * called on multiple threads, but not simultaneously.
     *
     * <p>Once this method returns null, it indicates no more requests will be sent to the teacher. All requests
     * currently in flight will be processed by the receiving threads, and reconnects will complete.
     *
     * @return the next range of leaves, {@link NodeRange#NOT_AVAILABLE_YET}, or null to indicate there are no more
     *     nodes to synchronize from the teacher
     */
    @Nullable
    NodeRange getNextLeafRangeToSend();

    /**
     * Notifies this object that a node response is received from the teacher. This method may be called
     * concurrently from multiple threads, except for root response (path == 0), which is always received
     * first.
     *
     * @param path the received node path
     * @param isClean indicates if the node at the given path matches the corresponding node on the teacher
     */
    void nodeReceived(final long path, final boolean isClean);

    /**
     * Returns a human-readable summary of traversal statistics collected during this reconnect. It's
     * logged when the reconnect completes. Implementations that don't collect any statistics return
     * an empty string.
     *
     * @return traversal statistics summary
     */
    default String getStatistics() {
        return "";
    }

    /**
     * Returns a short human-readable summary of the current traversal state, such as how much state is
     * kept for nodes that are not fully processed yet. It's logged once a minute during reconnect, on the
     * thread that feeds leaves to the hasher, so it must not block, and its cost must be small compared to
     * that interval. May be called concurrently with other methods of this object. Implementations that
     * don't report any state return an empty string.
     *
     * @return current traversal state summary
     */
    default String getStatus() {
        return "";
    }
}
