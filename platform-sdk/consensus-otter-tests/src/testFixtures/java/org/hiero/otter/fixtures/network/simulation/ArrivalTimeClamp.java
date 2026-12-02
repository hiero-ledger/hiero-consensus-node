// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Keeps arrival times in strictly increasing order for each kind of copy on each connection. Copies of different kinds
 * do not constrain each other, so a later copy of one kind may arrive before an earlier copy of another.
 *
 * <p>A connection is identified by the ranks of its sender and receiver, which are their indices in the roster.
 * Arrival times are nanoseconds since the start of the simulation.
 *
 * <p>This class is not safe to use from more than one thread.
 */
final class ArrivalTimeClamp {

    /**
     * The last arrival time handed out for each kind of copy on each connection, indexed by the ordinal of the kind,
     * then by the rank of the sender and then by the rank of the receiver. Zero, the start of the simulation, means no arrival yet.
     */
    private final long[][][] lastArrivalTimes;

    /**
     * Constructor.
     *
     * @param nodeCount the number of nodes in the network
     */
    ArrivalTimeClamp(final int nodeCount) {
        lastArrivalTimes = new long[MessageRoute.values().length][nodeCount][nodeCount];
    }

    /**
     * Proposes the arrival time for a copy: the given time, or one nanosecond after the last committed copy of the same
     * kind on the same connection if the given time would be earlier than that. The proposal is not committed until it
     * is passed to {@link #commit(int, int, MessageRoute, long)}, so that a copy that turns out not to be sent does not
     * hold up the ones after it.
     *
     * @param senderRank   the rank of the node at the sending end of the connection
     * @param receiverRank the rank of the node at the receiving end of the connection
     * @param kind         the kind of copy
     * @param unclamped    the arrival time the copy would have without clamping
     * @return the time the copy would arrive
     */
    long propose(final int senderRank, final int receiverRank, @NonNull final MessageRoute kind, final long unclamped) {
        final long last = lastArrivalTimes[kind.ordinal()][senderRank][receiverRank];
        return unclamped < last ? last + 1 : unclamped;
    }

    /**
     * Commits the arrival time of a copy that is sent, so that later copies of the same kind on the connection arrive
     * after it.
     *
     * @param senderRank   the rank of the node at the sending end of the connection
     * @param receiverRank the rank of the node at the receiving end of the connection
     * @param kind         the kind of copy
     * @param arrival      the time the copy arrives, as returned by {@link #propose(int, int, MessageRoute, long)}
     */
    void commit(final int senderRank, final int receiverRank, @NonNull final MessageRoute kind, final long arrival) {
        lastArrivalTimes[kind.ordinal()][senderRank][receiverRank] = arrival;
    }
}
