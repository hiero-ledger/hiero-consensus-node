// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.swirlds.virtualmap.MerklePathUtils;
import java.util.ArrayDeque;
import java.util.Queue;

/**
 * {@link TopToBottomTraversalOrder} that returns the nodes of every group one by one, in path order. Tests use it
 * to check the sequence of paths sent to the teacher.
 *
 * <p>The nodes of a group are returned before the next group is taken. The learner sends a whole group in one
 * request, so it's the same order the teacher receives the nodes in.
 */
class FlatTopToBottomTraversalOrder extends TopToBottomTraversalOrder {

    private final Queue<Long> internals = new ArrayDeque<>();
    private final Queue<Long> leaves = new ArrayDeque<>();

    @Override
    public long getNextInternalPathToSend() {
        if (internals.isEmpty()) {
            final long result = takeGroup(getNextInternalGroupToSend(), internals);
            if (result < 0) {
                return result;
            }
        }
        return internals.remove();
    }

    @Override
    public long getNextLeafPathToSend() {
        if (leaves.isEmpty()) {
            final long result = takeGroup(getNextLeafGroupToSend(), leaves);
            if (result < 0) {
                return result;
            }
        }
        return leaves.remove();
    }

    private static long takeGroup(final NodeGroup group, final Queue<Long> paths) {
        if (group == null) {
            return MerklePathUtils.INVALID_PATH;
        }
        if (group == NodeGroup.NOT_AVAILABLE_YET) {
            return PATH_NOT_AVAILABLE_YET;
        }
        final long firstPath = group.firstPath();
        for (int bit = 0; bit < (1 << group.depth()); bit++) {
            if ((group.mask() & (1 << bit)) != 0) {
                paths.add(firstPath + bit);
            }
        }
        return 0;
    }
}
