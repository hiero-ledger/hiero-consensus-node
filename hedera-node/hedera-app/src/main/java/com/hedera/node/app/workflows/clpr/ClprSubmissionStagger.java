// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.node.app.hapi.utils.CommonUtils.sha256DigestOrThrow;
import static java.util.Objects.requireNonNull;

import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;

/**
 * Decides how long this node waits before it submits a peer's bundle, so that the nodes of a network take turns
 * instead of all paying for the same bundle at once.
 *
 * <p>Every node ranks the roster the same way for a given bundle: the ids of the nodes with weight, in ascending
 * order, rotated left by the bundle's {@link #turnKey turn key}. The key follows the bundle's channel and the last
 * message it delivers, not its bytes, so every node ranks two encodings of the same message range alike, and a sender
 * cannot make each node go first by sending each a differently encoded copy. Because the rotation follows the last
 * message, the node that goes first changes from one bundle to the next, and so does the node that pays. A node that is
 * not among the ranked nodes, such as one with zero weight, ranks after all of them.
 *
 * <p>The node of rank {@code r} waits {@code r x step}; rank {@code 0} does not wait. When the last rank would wait
 * longer than {@code max}, the ranks from the first that would wait longer than {@code max - step} share the time
 * between {@code max - step} and {@code max} evenly instead, and the last of them waits {@code max}. So no two ranks
 * wait the same time, and each node still gets a chance to see the copy of the node before it land before its own
 * turn. With {@code n} ranked nodes, a node that is not ranked waits {@code n x step}, at most {@code max}.
 */
public final class ClprSubmissionStagger {
    private ClprSubmissionStagger() {
        throw new UnsupportedOperationException("Utility Class");
    }

    /**
     * Returns the key the nodes' turns for a bundle rotate with: the SHA-256 of the channel id and then the id of the
     * last message the bundle delivers, as eight big-endian bytes.
     *
     * @param channelId the bundle's channel
     * @param lastMessageId the id of the last message the bundle delivers
     * @return the turn key, 32 bytes
     */
    @NonNull
    public static Bytes turnKey(@NonNull final Bytes channelId, final long lastMessageId) {
        requireNonNull(channelId);
        final var digest = sha256DigestOrThrow();
        channelId.writeTo(digest);
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(lastMessageId).array());
        return Bytes.wrap(digest.digest());
    }

    /**
     * Returns how long the node {@code selfNodeId} waits before it submits the bundle with turn key {@code key}.
     *
     * @param selfNodeId the id of the node that would submit
     * @param roster the nodes of the network, in any order
     * @param key the bundle's {@link #turnKey turn key}, at least 8 bytes
     * @param step how much longer each rank waits than the one before it
     * @param max the longest wait
     * @return the wait, never negative and never above {@code max}
     */
    @NonNull
    public static Duration delay(
            final long selfNodeId,
            @NonNull final Collection<? extends NodeInfo> roster,
            @NonNull final Bytes key,
            @NonNull final Duration step,
            @NonNull final Duration max) {
        requireNonNull(step);
        requireNonNull(max);
        requireNonNull(roster);
        requireNonNull(key);
        final long[] nodeIds = rankedNodeIds(roster);
        final int rank = rankAmong(selfNodeId, nodeIds, key);
        if (rank == 0 || !step.isPositive() || !max.isPositive()) {
            return Duration.ZERO;
        }
        return delayOf(rank, nodeIds.length - 1, step, max);
    }

    /**
     * Returns how long rank {@code rank} waits when the last rank is {@code lastRank}: {@code rank x step} while the
     * last rank waits no longer than {@code max}; otherwise the ranks that would wait longer than {@code max - step}
     * share the time from there to {@code max} evenly, the last of them waiting {@code max}. A rank after the last one,
     * of a node that is not ranked, waits {@code rank x step}, at most {@code max}.
     *
     * @param rank a positive rank
     * @param lastRank the last rank of a ranked node
     * @param step a positive step
     * @param max a positive maximum
     * @return the wait, positive and never above {@code max}
     */
    @NonNull
    static Duration delayOf(
            final int rank, final int lastRank, @NonNull final Duration step, @NonNull final Duration max) {
        // Compare before multiplying: rank x step can overflow a Duration when the step is large.
        if (rank > lastRank) {
            return step.compareTo(max.dividedBy(rank)) > 0 ? max : step.multipliedBy(rank);
        }
        if (step.compareTo(max.dividedBy(lastRank)) <= 0) {
            return step.multipliedBy(rank);
        }
        // The ranks waiting at most max - step keep rank x step; the others share (max - step, max] evenly.
        final var windowStart = step.compareTo(max) >= 0 ? Duration.ZERO : max.minus(step);
        final long kept = windowStart.dividedBy(step);
        if (rank <= kept) {
            return step.multipliedBy(rank);
        }
        if (rank == lastRank) {
            return max;
        }
        return windowStart.plus(
                max.minus(windowStart).dividedBy(lastRank - kept).multipliedBy(rank - kept));
    }

    /**
     * Returns the rank of node {@code selfNodeId} for the bundle with turn key {@code key}: its index among the ids of
     * the nodes in {@code roster} with weight, sorted in ascending order and rotated left by the key's first eight
     * bytes, read as a {@code long}, modulo their number. A node not among them ranks last, after every one of them.
     *
     * @param selfNodeId the id of the node to rank
     * @param roster the nodes of the network, in any order
     * @param key the bundle's {@link #turnKey turn key}, at least 8 bytes
     * @return the rank, from {@code 0}
     */
    public static int rank(
            final long selfNodeId, @NonNull final Collection<? extends NodeInfo> roster, @NonNull final Bytes key) {
        requireNonNull(roster);
        requireNonNull(key);
        return rankAmong(selfNodeId, rankedNodeIds(roster), key);
    }

    private static int rankAmong(final long selfNodeId, @NonNull final long[] nodeIds, @NonNull final Bytes key) {
        final int index = Arrays.binarySearch(nodeIds, selfNodeId);
        if (index < 0) {
            return nodeIds.length;
        }
        final int rotation = Math.floorMod(key.getLong(0), nodeIds.length);
        return Math.floorMod(index - rotation, nodeIds.length);
    }

    /** The distinct ids of the nodes in {@code roster} with weight, in ascending order. */
    @NonNull
    private static long[] rankedNodeIds(@NonNull final Collection<? extends NodeInfo> roster) {
        return roster.stream()
                .filter(node -> !node.zeroWeight())
                .mapToLong(NodeInfo::nodeId)
                .sorted()
                .distinct()
                .toArray();
    }
}
