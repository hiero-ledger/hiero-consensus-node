// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.swirlds.virtualmap.MerklePathUtils;
import java.util.ArrayDeque;
import java.util.Queue;

/**
 * {@link TopToBottomTraversalOrder} that returns the nodes of every range one by one, in path order. Tests use it
 * to check the sequence of paths sent to the teacher.
 *
 * <p>The nodes of a range are returned before the next range is taken. The learner sends a whole range in one
 * request, so it's the same order the teacher receives the nodes in.
 */
class FlatTopToBottomTraversalOrder extends TopToBottomTraversalOrder {

    private final Queue<Long> internals = new ArrayDeque<>();
    private final Queue<Long> leaves = new ArrayDeque<>();

    /**
     * Returns the next internal path, or {@link MerklePathUtils#INVALID_PATH} if no internal node is available
     * at the moment or any more, like the learner, which proceeds to leaves in both cases.
     */
    public long getNextInternalPathToSend() {
        if (internals.isEmpty()) {
            final long result = takeRange(getNextInternalRangeToSend(), internals);
            if (result < 0) {
                return MerklePathUtils.INVALID_PATH;
            }
        }
        return internals.remove();
    }

    public long getNextLeafPathToSend() {
        if (leaves.isEmpty()) {
            final long result = takeRange(getNextLeafRangeToSend(), leaves);
            if (result < 0) {
                return result;
            }
        }
        return leaves.remove();
    }

    private static long takeRange(final NodeRange range, final Queue<Long> paths) {
        if (range == null) {
            return MerklePathUtils.INVALID_PATH;
        }
        if (range.isEmpty()) {
            return PATH_NOT_AVAILABLE_YET;
        }
        for (int i = 0; i < range.count(); i++) {
            paths.add(range.firstPath() + i);
        }
        return 0;
    }
}
