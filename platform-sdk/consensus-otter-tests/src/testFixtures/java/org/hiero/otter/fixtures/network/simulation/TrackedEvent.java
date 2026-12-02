// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.BitSet;
import org.hiero.consensus.model.event.PlatformEvent;

/**
 * An event, as identified by its descriptor and signature, that has been submitted to the simulated network, with what
 * the network needs to know about it: which nodes have it.
 *
 * <p>Nodes are identified by their rank, which is their index in the roster.
 *
 * <p>This class is not safe to use from more than one thread.
 */
final class TrackedEvent {

    /**
     * One of the submitted instances of the event, which copies to send are made from.
     */
    private final PlatformEvent event;

    /**
     * The signature of the event.
     */
    private final Bytes signature;

    /**
     * The rank of the node that created the event, or {@code -1} if that node is not part of the network.
     */
    private final int creator;

    /**
     * The ranks of the nodes that have the event and can send it on: every node that has submitted it to the network.
     */
    private final BitSet holders;

    /**
     * Constructor.
     *
     * @param event     one of the submitted instances of the event
     * @param creator   the rank of the node that created the event, or {@code -1} if that node is not part of the
     *     network
     * @param nodeCount the number of nodes in the network
     */
    TrackedEvent(@NonNull final PlatformEvent event, final int creator, final int nodeCount) {
        this.event = requireNonNull(event);
        this.signature = event.getSignature();
        this.creator = creator;
        this.holders = new BitSet(nodeCount);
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
     * @return the rank of the node that created the event, or {@code -1} if that node is not part of the network
     */
    int creator() {
        return creator;
    }

    /**
     * @return the ranks of the nodes that have the event and can send it on, which the caller must not modify
     */
    @NonNull
    BitSet holders() {
        return holders;
    }

    /**
     * Records that a node holds the event, because it has submitted it to the network.
     *
     * @param holder the rank of the node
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
