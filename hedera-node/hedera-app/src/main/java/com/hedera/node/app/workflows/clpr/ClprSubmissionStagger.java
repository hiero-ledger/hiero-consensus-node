// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.requireNonNull;

import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;

/**
 * Decides how long this node waits before it submits a peer's bundle, so that the nodes of a network take turns
 * instead of all paying for the same bundle at once.
 *
 * <p>Every node ranks the roster the same way for a given bundle: the ids of the nodes with weight, in ascending
 * order, rotated left by the bundle's digest. The node of rank {@code r} waits {@code r x step}, at most {@code max};
 * rank {@code 0} does not wait. Because the rotation follows the digest, the node that goes first changes from one
 * bundle to the next, and so does the node that pays. A node that is not among the ranked nodes, such as one with zero
 * weight, ranks after all of them.
 */
public final class ClprSubmissionStagger {
    private ClprSubmissionStagger() {
        throw new UnsupportedOperationException("Utility Class");
    }

    /**
     * Returns how long the node {@code selfNodeId} waits before it submits the bundle with digest {@code digest}.
     *
     * @param selfNodeId the id of the node that would submit
     * @param roster the nodes of the network, in any order
     * @param digest the bundle's digest, at least 8 bytes
     * @param step how much longer each rank waits than the one before it
     * @param max the longest wait
     * @return the wait, never negative and never above {@code max}
     */
    @NonNull
    public static Duration delay(
            final long selfNodeId,
            @NonNull final Collection<? extends NodeInfo> roster,
            @NonNull final Bytes digest,
            @NonNull final Duration step,
            @NonNull final Duration max) {
        requireNonNull(step);
        requireNonNull(max);
        final int rank = rank(selfNodeId, roster, digest);
        if (rank == 0 || !step.isPositive() || !max.isPositive()) {
            return Duration.ZERO;
        }
        // Compare before multiplying: rank x step can overflow a Duration when the step is large.
        return step.compareTo(max.dividedBy(rank)) > 0 ? max : step.multipliedBy(rank);
    }

    /**
     * Returns the rank of node {@code selfNodeId} for the bundle with digest {@code digest}: its index among the ids of
     * the nodes in {@code roster} with weight, sorted in ascending order and rotated left by the digest's first eight
     * bytes, read as a {@code long}, modulo their number. A node not among them ranks last, after every one of them.
     *
     * @param selfNodeId the id of the node to rank
     * @param roster the nodes of the network, in any order
     * @param digest the bundle's digest, at least 8 bytes
     * @return the rank, from {@code 0}
     */
    public static int rank(
            final long selfNodeId, @NonNull final Collection<? extends NodeInfo> roster, @NonNull final Bytes digest) {
        requireNonNull(roster);
        requireNonNull(digest);
        final long[] nodeIds = roster.stream()
                .filter(node -> !node.zeroWeight())
                .mapToLong(NodeInfo::nodeId)
                .sorted()
                .distinct()
                .toArray();
        final int index = Arrays.binarySearch(nodeIds, selfNodeId);
        if (index < 0) {
            return nodeIds.length;
        }
        final int rotation = Math.floorMod(digest.getLong(0), nodeIds.length);
        return Math.floorMod(index - rotation, nodeIds.length);
    }
}
