// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.util.List;

/**
 * What the simulated network has transmitted but not yet delivered, held in a separate queue for every directed
 * connection. This is the storage that {@link InFlightEvents} and {@link InFlightEventWindows} share; how the queues
 * are drained into a receiver is up to each of them.
 *
 * <p>Nodes are identified by their index in the roster. Delivery walks the senders in roster order, so that what
 * arrives at the same instant is always handled in the same order and the simulation stays reproducible.
 *
 * <p>Each connection's queue is an {@link InFlightQueue}, which hands out what it holds in arrival
 * order. Subclasses rely on that when they deliver.
 *
 * <p>This class is not safe to use from more than one thread.
 *
 * @param <T> what is held in flight
 */
abstract class InFlightConnections<T extends InTransit> {

    /**
     * Reports whether a connection is currently up, given the roster indices of its sender and receiver.
     */
    @FunctionalInterface
    interface ConnectionCheck {

        /**
         * @param senderIndex   the roster index of the node at the sending end of the connection
         * @param receiverIndex the roster index of the node at the receiving end of the connection
         * @return {@code true} if things can travel from the sender to the receiver
         */
        boolean isUp(int senderIndex, int receiverIndex);
    }

    /**
     * Whether a connection is currently up. Supplied by the owner of the network topology, so that this class is
     * concerned only with holding what is in flight and ordering it.
     */
    private final ConnectionCheck connected;

    /**
     * What is in flight, indexed by the roster index of the node that will receive it and then by the roster index of
     * the node that sent it. A node does not send to itself, so the slot of a node's own roster index is {@code null}.
     * Fixed when this instance is created.
     */
    private final InFlightQueue<T>[][] connectionsByReceiver;

    /**
     * The instant every queue measures arrival times from. All the queues share it, so that the heads of different
     * queues can be compared with each other.
     */
    private final Instant start;

    /**
     * Constructor. Gives every node a queue for each of the other nodes. The nodes cannot be changed afterwards.
     *
     * @param nodeCount the number of nodes in the network; their roster indices are {@code 0} to {@code nodeCount - 1}
     * @param connected reports whether the connection from a sender to a receiver is currently up
     * @param start     the instant arrival times are measured from, which should be close to the start of the
     *                  simulation
     */
    InFlightConnections(final int nodeCount, @NonNull final ConnectionCheck connected, @NonNull final Instant start) {
        this.connected = requireNonNull(connected);
        this.start = requireNonNull(start);
        connectionsByReceiver = newQueueArray(nodeCount);
        for (int receiverIndex = 0; receiverIndex < nodeCount; receiverIndex++) {
            for (int senderIndex = 0; senderIndex < nodeCount; senderIndex++) {
                if (senderIndex != receiverIndex) {
                    connectionsByReceiver[receiverIndex][senderIndex] = new InFlightQueue<>(start);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends InTransit> InFlightQueue<T>[][] newQueueArray(final int nodeCount) {
        return new InFlightQueue[nodeCount][nodeCount];
    }

    /**
     * Adds something that should be delivered to a receiver in the future.
     *
     * @param senderIndex   the roster index of the node that sent the item
     * @param receiverIndex the roster index of the node the item is traveling to
     * @param item         the item, carrying the node that sent it and the time it arrives
     */
    public void add(final int senderIndex, final int receiverIndex, @NonNull final T item) {
        connectionsByReceiver[receiverIndex][senderIndex].add(item);
    }

    /**
     * Removes everything in flight on a connection and hands it out, in no particular order.
     *
     * @param senderIndex   the roster index of the node at the sending end of the connection
     * @param receiverIndex the roster index of the node at the receiving end of the connection
     * @return what was in flight on the connection
     */
    @NonNull
    List<T> drain(final int senderIndex, final int receiverIndex) {
        return connectionsByReceiver[receiverIndex][senderIndex].drain();
    }

    /**
     * Gets what is in flight on a connection, to be read without being taken off it. It is handed out in no particular
     * order, and the connection must not be changed while it is iterated over.
     *
     * @param senderIndex   the roster index of the node at the sending end of the connection
     * @param receiverIndex the roster index of the node at the receiving end of the connection
     * @return what is in flight on the connection
     */
    @NonNull
    Iterable<T> getInFlight(final int senderIndex, final int receiverIndex) {
        return connectionsByReceiver[receiverIndex][senderIndex];
    }

    /**
     * Discards everything in flight towards a node. Used when the node restarts and is about to be sent everything it
     * needs again.
     *
     * @param receiverIndex the roster index of the node whose incoming items should be discarded
     */
    public void clearIncoming(final int receiverIndex) {
        for (final InFlightQueue<T> connection : connectionsByReceiver[receiverIndex]) {
            if (connection != null) {
                connection.clear();
            }
        }
    }

    /**
     * Delivers what has arrived at the receiving node and can be delivered right now.
     *
     * @param now          the current time
     * @param receiverIndex the roster index of the receiving node
     * @param receiver     accepts what is delivered on behalf of the receiving node
     */
    abstract void deliverArrived(@NonNull Instant now, int receiverIndex, @NonNull EventReceiver receiver);

    /**
     * Gets what is in flight towards a node, indexed by the roster index of the node that sent it. The slot of the
     * receiver's own roster index is {@code null}.
     *
     * @param receiverIndex the roster index of the node the items are traveling to
     * @return the queue of each incoming connection, which the caller may drain but must not modify
     */
    @NonNull
    final InFlightQueue<T>[] incomingConnections(final int receiverIndex) {
        return connectionsByReceiver[receiverIndex];
    }

    /**
     * Gets the instant every queue measures arrival times from, see {@link SimulationTime}.
     *
     * @return the start
     */
    @NonNull
    final Instant start() {
        return start;
    }

    /**
     * Reports whether a connection is currently up. This is deliberately not folded into
     * {@link #incomingConnections(int)}, because asking is not free and a subclass may know it can put the question off
     * until it matters.
     *
     * @param senderIndex   the roster index of the node at the sending end of the connection
     * @param receiverIndex the roster index of the node at the receiving end of the connection
     * @return {@code true} if things can travel from the sender to the receiver
     */
    final boolean isUp(final int senderIndex, final int receiverIndex) {
        return connected.isUp(senderIndex, receiverIndex);
    }
}
