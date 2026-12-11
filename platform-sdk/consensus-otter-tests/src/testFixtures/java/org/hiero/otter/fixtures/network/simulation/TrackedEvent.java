// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Arrays;
import java.util.BitSet;
import org.hiero.consensus.model.event.PlatformEvent;

/**
 * An event, as identified by its descriptor and signature, that has been submitted to the simulated network, with what
 * the network needs to know about it: which nodes have it, and when it first arrives at each node.
 *
 * <p>The first arrival at a node is the time the first copy of the event that is in flight to that node is delivered:
 * its drawn arrival time, or the end of its link's reconnect delay if that is later. A copy is in flight once it is put
 * on a connection; until it is delivered, it is held if the link it travels on is down. A held copy is not scheduled:
 * when it is delivered depends on when the link comes back, so it is recorded as the first arrival only once the link
 * is up again.
 *
 * <p>Nodes are identified by their index in the roster.
 *
 * <p>This class is not safe to use from more than one thread.
 */
final class TrackedEvent {

    /**
     * Stands for the first arrival at a node that has no copy of the event scheduled to arrive. A copy can still be in
     * flight then: any copy on a link that is down is held, whoever sent it, and only scheduled once the link comes
     * back.
     */
    static final long NOT_SCHEDULED = Long.MAX_VALUE;

    /**
     * One of the submitted instances of the event, which copies to send are made from.
     */
    private final PlatformEvent event;

    /**
     * The signature of the event.
     */
    private final Bytes signature;

    /**
     * The roster index of the node that created the event, or {@code -1} if that node is not part of the network.
     */
    private final int creator;

    /**
     * The roster indices of the nodes that have the event and can send it on: every node that has submitted it to the
     * network.
     */
    private final BitSet holders = new BitSet();

    /**
     * The first arrival of the event at each node, indexed by the roster index of the node, or {@link #NOT_SCHEDULED}
     * if no copy is scheduled to arrive. It stays set once that copy has arrived, so that later copies are not sent. It
     * is forgotten when the copy will not arrive when recorded after all, or when the node restarts and has to be sent
     * the event again.
     */
    private final long[] firstArrivals;

    /**
     * The roster index of the node that sent the copy that arrives first, indexed by the roster index of the receiver,
     * see {@link #firstArrivals}.
     */
    private final int[] firstSenders;

    /**
     * Constructor.
     *
     * @param event     one of the submitted instances of the event
     * @param creator   the roster index of the node that created the event, or {@code -1} if that node is not part of
     *     the network
     * @param nodeCount the number of nodes in the network
     */
    TrackedEvent(@NonNull final PlatformEvent event, final int creator, final int nodeCount) {
        this.event = requireNonNull(event);
        this.signature = event.getSignature();
        this.creator = creator;
        firstArrivals = new long[nodeCount];
        firstSenders = new int[nodeCount];
        Arrays.fill(firstArrivals, NOT_SCHEDULED);
        Arrays.fill(firstSenders, -1);
    }

    /**
     * @return one of the submitted instances of the event, which must not be modified
     */
    @NonNull
    PlatformEvent event() {
        return event;
    }

    /**
     * @return the signature of the event
     */
    @NonNull
    Bytes signature() {
        return signature;
    }

    /**
     * @return the roster index of the node that created the event, or {@code -1} if that node is not part of the
     *         network
     */
    int creator() {
        return creator;
    }

    /**
     * @return the roster indices of the nodes that have the event and can send it on, which the caller must not modify
     */
    @NonNull
    BitSet holders() {
        return holders;
    }

    /**
     * Gets the time the event first arrives at a node. The time stays the same once that copy has arrived, unless the
     * node restarts.
     *
     * @param receiver the roster index of the node
     * @return the arrival time, which may have passed, or {@link #NOT_SCHEDULED} if no copy is scheduled to arrive
     */
    long firstArrival(final int receiver) {
        return firstArrivals[receiver];
    }

    /**
     * Gets the node that sent the copy that arrives first at a node, see {@link #firstArrival(int)}.
     *
     * @param receiver the roster index of the node
     * @return the roster index of the sender, or {@code -1} if no copy is scheduled to arrive
     */
    int firstSender(final int receiver) {
        return firstSenders[receiver];
    }

    /**
     * Records the copy that is now the first to arrive at a node, because it is delivered before any other copy in
     * flight there.
     *
     * @param sender   the roster index of the node that sends the copy
     * @param receiver the roster index of the node the copy is sent to
     * @param delivery the time the copy is delivered
     */
    void recordFirstCopy(final int sender, final int receiver, final long delivery) {
        firstArrivals[receiver] = delivery;
        firstSenders[receiver] = sender;
    }

    /**
     * Forgets the copy recorded as the first to arrive at a node, because it will not arrive.
     *
     * @param receiver the roster index of the node
     */
    void forgetFirstCopy(final int receiver) {
        firstArrivals[receiver] = NOT_SCHEDULED;
        firstSenders[receiver] = -1;
    }

    /**
     * Records that a node holds the event, because it has submitted it to the network.
     *
     * @param holder the roster index of the node
     * @return {@code true} if the node did not hold the event before
     */
    boolean addHolder(final int holder) {
        if (holders.get(holder)) {
            return false;
        }
        holders.set(holder);
        return true;
    }
}
