// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.hiero.consensus.gossip.config.BroadcastConfig;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.otter.fixtures.internal.network.ConnectionKey;
import org.hiero.otter.fixtures.network.Topology.ConnectionState;

/**
 * The state of every connection and every link of a simulated network: what the connection data says about each
 * connection, whether each link is up, its round trip, the reconnect delay it may be waiting out, and whether it is in
 * broadcast mode.
 *
 * <p>A connection goes one way, from a sender to a receiver. A link is a pair of nodes and covers the connections in
 * both directions; it is up only if both of them are connected. Nodes are identified by their index in the roster.
 * Everything is kept in arrays indexed by the roster indices of the two nodes involved, because it is read for every
 * copy of every event. The state of a link is kept the same both ways round, so that it can be read without first
 * ordering the two roster indices.
 *
 * <p>Times are nanoseconds since the start of the simulation.
 *
 * <p>This class is not safe to use from more than one thread.
 */
final class LinkStates {

    /**
     * How many round trips of a link pass between it coming up and anything being delivered over it. This stands in
     * for the TCP and TLS handshakes, protocol negotiation and first sync.
     */
    private static final double RECONNECT_ROUND_TRIPS = 5.0;

    /**
     * The reconnect delay is randomly varied by up to this fraction in either direction, so that links which come up
     * together do not all become usable at the same moment.
     */
    private static final double RECONNECT_JITTER = 0.2;

    /**
     * The start of the simulation. No time lies before it, so it stands for a time that has always passed, such as the
     * end of a reconnect delay that a link is not waiting out. It is zero, which is what new arrays are filled with.
     */
    private static final long START = 0L;

    /**
     * Stands for a time that never comes, such as the time a link that is too slow returns to broadcast mode.
     */
    private static final long NEVER = Long.MAX_VALUE;

    /**
     * A link between two nodes, given by their roster indices, the lower one first.
     *
     * @param lowerIndex  the lower of the roster indices of the two nodes of the link
     * @param higherIndex the higher of the roster indices of the two nodes of the link
     */
    record Link(int lowerIndex, int higherIndex) {}

    /**
     * Is told about the links that change.
     */
    interface LinkListener {

        /**
         * Called once for each change of the connection data that brings links up or down, after the state of every
         * link has been settled: the links that have come up have their reconnect delays started, and those that have
         * gone down have lost theirs.
         *
         * @param cameUp   the links that have come up, in roster order
         * @param wentDown the links that have gone down, in roster order
         */
        void linksChanged(@NonNull List<Link> cameUp, @NonNull List<Link> wentDown);

        /**
         * Called once when a node restarts, with its links that are up. They have been up all along, but the restarted
         * node has to establish each of those connections again.
         *
         * @param restarted the links of the restarted node that are up, ordered by the roster index of the peer
         */
        void linksRestarted(@NonNull List<Link> restarted);
    }

    /**
     * The roster of the network, which gives the roster index of each node in the connection data.
     */
    private final RosterWrapper roster;

    /**
     * The random number generator the reconnect delays are varied with.
     */
    private final Random random;

    /**
     * The production broadcast settings that decide when a link is in broadcast mode.
     */
    private final BroadcastConfig broadcastConfig;

    /**
     * The number of nodes in the network.
     */
    private final int nodeCount;

    /**
     * Whether any connection data has been given yet. The first connection data is taken to describe links that are
     * already established.
     */
    private boolean connectionsInitialized = false;

    /**
     * The latency of the connection from one node to another, indexed by the roster index of the sender and then by
     * the roster index of the receiver.
     */
    private final long[][] latencies;

    /**
     * The standard deviation of the jitter of the connection from one node to another, indexed like
     * {@link #latencies}.
     */
    private final double[][] jitterSigmas;

    /**
     * Whether the link between two nodes is up, indexed by the roster indices of the two nodes in either order.
     *
     * <p>A link is up only if the connection data has the connections in both directions connected. In production the
     * two nodes share one TCP connection, and the side that stops receiving closes it, so a cut in one direction stops
     * both. This is what decides whether something can be delivered in either direction, and its changes are what count
     * as a link coming up or going down.
     */
    private final boolean[][] linkUp;

    /**
     * Whether each link was up before the connection data was last replaced, indexed like {@link #linkUp}. Only used
     * during {@link #update(Map, long, LinkListener)}, and kept between calls only so that it does not
     * have to be allocated on every call.
     */
    private final boolean[][] wasLinkUp;

    /**
     * The sum of the latencies of both directions of a link, indexed like {@link #linkUp}.
     */
    private final long[][] roundTrips;

    /**
     * The time before which nothing is delivered over a link in either direction, indexed like {@link #linkUp}.
     * {@link #START} if the link has no reconnect delay pending.
     */
    private final long[][] reconnectReadyAt;

    /**
     * The time from which a link is in broadcast mode, indexed like {@link #linkUp}. {@link #NEVER} while the round
     * trip of the link is above the threshold, and {@link #START} if the link has always been in broadcast mode.
     */
    private final long[][] broadcastEnabledAt;

    /**
     * Constructor. Until the first call to {@link #update(Map, long, LinkListener)} no connection is
     * known.
     *
     * @param roster          the roster of the network, whose nodes the connection data is about
     * @param random          the random number generator to vary the reconnect delays with
     * @param broadcastConfig the production broadcast settings
     */
    LinkStates(
            @NonNull final RosterWrapper roster,
            @NonNull final Random random,
            @NonNull final BroadcastConfig broadcastConfig) {
        this.roster = requireNonNull(roster);
        this.nodeCount = roster.size();
        this.random = requireNonNull(random);
        this.broadcastConfig = requireNonNull(broadcastConfig);
        latencies = new long[nodeCount][nodeCount];
        jitterSigmas = new double[nodeCount][nodeCount];
        linkUp = new boolean[nodeCount][nodeCount];
        wasLinkUp = new boolean[nodeCount][nodeCount];
        roundTrips = new long[nodeCount][nodeCount];
        reconnectReadyAt = new long[nodeCount][nodeCount];
        broadcastEnabledAt = new long[nodeCount][nodeCount];
    }

    /**
     * Replaces the connection data, and works out what that means for every link.
     *
     * <p>The new state is compared with the old one link by link. A link that has gone down loses any reconnect delay
     * it was waiting out, so that nothing gets through it before a full delay has passed after it next comes up. A link
     * that has come up starts its reconnect delay, see {@link #startReconnectDelay(int, int, long)}, with the reconnect
     * delays drawn in roster order. Only then is the listener told about the links that have come up or gone down, see
     * {@link LinkListener#linksChanged(List, List)}, so that it sees the new state of all links.
     *
     * <p>The first connection data is taken to describe links that are already established, so the listener is not told
     * about any link for it.
     *
     * <p>The connection data is complete: it contains the connection from every node to every other node, so it is
     * empty only for a network of a single node. A connection that is cut is in the data as one that is not connected.
     *
     * @param connections the new connection data
     * @param now         the current time
     * @param listener    is told about every link that has come up or gone down
     * @throws IllegalArgumentException if the data is not complete, or contains a connection of a node that is not part
     *                                  of the network
     */
    void update(
            @NonNull final Map<ConnectionKey, ConnectionState> connections,
            final long now,
            @NonNull final LinkListener listener) {
        if (connections.size() != nodeCount * (nodeCount - 1)) {
            throw new IllegalArgumentException("The connection data has " + connections.size()
                    + " connections, but must have one between every two of the " + nodeCount + " nodes");
        }
        final boolean initial = !connectionsInitialized;
        connectionsInitialized = true;
        for (int node = 0; node < nodeCount; node++) {
            System.arraycopy(linkUp[node], 0, wasLinkUp[node], 0, nodeCount);
        }

        for (int sender = 0; sender < nodeCount; sender++) {
            Arrays.fill(linkUp[sender], false);
            Arrays.fill(latencies[sender], 0L);
            Arrays.fill(jitterSigmas[sender], 0.0);
        }
        for (final Map.Entry<ConnectionKey, ConnectionState> entry : connections.entrySet()) {
            final int sender = indexOf(entry.getKey().sender());
            final int receiver = indexOf(entry.getKey().receiver());
            if (sender == receiver) {
                throw new IllegalArgumentException("The connection data has a connection of a node to itself");
            }
            final ConnectionState state = entry.getValue();
            // only one direction for now; both directions of a link are made to agree below
            linkUp[sender][receiver] = state.connected();
            latencies[sender][receiver] = state.latency().toNanos();
            jitterSigmas[sender][receiver] = state.latency().toNanos() * state.jitter().value / 100.0;
        }
        for (int lowerIndex = 0; lowerIndex < nodeCount; lowerIndex++) {
            for (int higherIndex = lowerIndex + 1; higherIndex < nodeCount; higherIndex++) {
                setForLink(
                        linkUp,
                        lowerIndex,
                        higherIndex,
                        linkUp[lowerIndex][higherIndex] && linkUp[higherIndex][lowerIndex]);
                setForLink(
                        roundTrips,
                        lowerIndex,
                        higherIndex,
                        latencies[lowerIndex][higherIndex] + latencies[higherIndex][lowerIndex]);
            }
        }
        updateBroadcastModes(now);
        if (initial) {
            // No link has a reconnect delay yet, and none is taken to have come up.
            return;
        }

        // Every link is settled before the listener is told about any, so that what it sends over one link already
        // sees the reconnect delays of all the links that have come up together with it. A link that was down already
        // has no reconnect delay pending, so only the links that have just gone down lose theirs. The links are taken
        // in roster order, so that the random numbers drawn for their reconnect delays are drawn in a reproducible
        // order.
        final List<Link> cameUp = linksThatCameUp();
        final List<Link> wentDown = linksThatWentDown();
        for (final Link link : wentDown) {
            setForLink(reconnectReadyAt, link.lowerIndex(), link.higherIndex(), START);
        }
        for (final Link link : cameUp) {
            startReconnectDelay(link.lowerIndex(), link.higherIndex(), now);
        }
        if (!cameUp.isEmpty() || !wentDown.isEmpty()) {
            listener.linksChanged(cameUp, wentDown);
        }
    }

    /**
     * Gets the links that have come up with the latest connection data.
     *
     * @return the links, in roster order
     */
    @NonNull
    private List<Link> linksThatCameUp() {
        final List<Link> cameUp = new ArrayList<>();
        for (int lowerIndex = 0; lowerIndex < nodeCount; lowerIndex++) {
            for (int higherIndex = lowerIndex + 1; higherIndex < nodeCount; higherIndex++) {
                if (linkUp[lowerIndex][higherIndex] && !wasLinkUp[lowerIndex][higherIndex]) {
                    cameUp.add(new Link(lowerIndex, higherIndex));
                }
            }
        }
        return cameUp;
    }

    /**
     * Gets the links that have gone down with the latest connection data.
     *
     * @return the links, in roster order
     */
    @NonNull
    private List<Link> linksThatWentDown() {
        final List<Link> wentDown = new ArrayList<>();
        for (int lowerIndex = 0; lowerIndex < nodeCount; lowerIndex++) {
            for (int higherIndex = lowerIndex + 1; higherIndex < nodeCount; higherIndex++) {
                if (!linkUp[lowerIndex][higherIndex] && wasLinkUp[lowerIndex][higherIndex]) {
                    wentDown.add(new Link(lowerIndex, higherIndex));
                }
            }
        }
        return wentDown;
    }

    /**
     * Tells the listener about the links of a node that are up, because the node has restarted and has to establish
     * each of those connections again. The listener is not told anything if the node has no link that is up.
     *
     * @param node     the roster index of the node
     * @param listener is told about the links of the node that are up, ordered by the roster index of the peer
     */
    void restartLinksOf(final int node, @NonNull final LinkListener listener) {
        final List<Link> restarted = new ArrayList<>();
        for (int peer = 0; peer < nodeCount; peer++) {
            if (peer != node && linkUp[node][peer]) {
                restarted.add(new Link(Math.min(node, peer), Math.max(node, peer)));
            }
        }
        if (!restarted.isEmpty()) {
            listener.linksRestarted(restarted);
        }
    }

    /**
     * Starts the reconnect delay of a link that has just come up. The delay is a fixed number of round trips of the
     * link, varied by a little jitter drawn from the random number generator.
     *
     * @param lowerIndex  the lower of the roster indices of the two nodes of the link
     * @param higherIndex the higher of the roster indices of the two nodes of the link
     * @param now    the current time
     */
    void startReconnectDelay(final int lowerIndex, final int higherIndex, final long now) {
        final long roundTrip = latencies[lowerIndex][higherIndex] + latencies[higherIndex][lowerIndex];
        final double jitter = RECONNECT_JITTER * (2 * random.nextDouble() - 1);
        final long delay = (long) (roundTrip * RECONNECT_ROUND_TRIPS * (1 + jitter));
        setForLink(reconnectReadyAt, lowerIndex, higherIndex, now + delay);
    }

    /**
     * @return {@code true} if any connection data has been given yet
     */
    boolean connectionsInitialized() {
        return connectionsInitialized;
    }

    /**
     * @return the latency of the connection from the sender to the receiver
     */
    long latency(final int sender, final int receiver) {
        return latencies[sender][receiver];
    }

    /**
     * @return the standard deviation of the jitter of the connection from the sender to the receiver
     */
    double jitterSigma(final int sender, final int receiver) {
        return jitterSigmas[sender][receiver];
    }

    /**
     * @return the sum of the latencies of both directions of the link between two nodes
     */
    long roundTrip(final int a, final int b) {
        return roundTrips[a][b];
    }

    /**
     * Reports whether things can currently be delivered from a sender to a receiver.
     *
     * <p>This requires the connection to be up in both directions, not only from the sender to the receiver. In
     * production the two nodes share one TCP connection, and the side that stops receiving closes it. It also requires
     * the reconnect delay, if the link came up recently, to have passed.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param now      the current time
     * @return {@code true} if things can travel from the sender to the receiver
     */
    boolean isConnected(final int sender, final int receiver, final long now) {
        return linkUp[sender][receiver] && now >= reconnectReadyAt[sender][receiver];
    }

    /**
     * Reports whether the link between two nodes is up, which it is if both of its connections are connected. A link
     * that is up may still be waiting out a reconnect delay, see {@link #deliveryTime(int, int, long)}.
     *
     * @param a the roster index of one node of the link
     * @param b the roster index of the other node of the link
     * @return {@code true} if the link is up
     */
    boolean isLinkUp(final int a, final int b) {
        return linkUp[a][b];
    }

    /**
     * Gets the time something that arrives at the given time over a link that is up is delivered: the arrival time, or
     * the end of the link's reconnect delay if that is later. Nothing is delivered over a link before its reconnect
     * delay has passed, whatever its latency.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param arrival  the time it arrives, as drawn or expected
     * @return the time it is delivered
     */
    long deliveryTime(final int sender, final int receiver, final long arrival) {
        return Math.max(arrival, reconnectReadyAt[sender][receiver]);
    }

    /**
     * Reports whether the link between two nodes is in broadcast mode.
     *
     * @param a   the roster index of one node of the link
     * @param b   the roster index of the other node of the link
     * @param now the current time
     * @return {@code true} if the link is in broadcast mode
     */
    boolean isBroadcastMode(final int a, final int b, final long now) {
        return now >= broadcastEnabledAt[a][b];
    }

    /**
     * Updates the broadcast mode of every link in the connection data from its current round trip. A link leaves
     * broadcast mode when its round trip exceeds the threshold, and returns to it a fixed time after the round trip
     * falls below the threshold again.
     *
     * @param now the current time
     */
    private void updateBroadcastModes(final long now) {
        for (int lowerIndex = 0; lowerIndex < nodeCount; lowerIndex++) {
            for (int higherIndex = lowerIndex + 1; higherIndex < nodeCount; higherIndex++) {
                if (roundTrips[lowerIndex][higherIndex]
                        > broadcastConfig.disablePingThreshold().toNanos()) {
                    setForLink(broadcastEnabledAt, lowerIndex, higherIndex, NEVER);
                } else if (broadcastEnabledAt[lowerIndex][higherIndex] == NEVER) {
                    setForLink(
                            broadcastEnabledAt,
                            lowerIndex,
                            higherIndex,
                            now + broadcastConfig.pauseOnLag().toNanos());
                }
            }
        }
    }

    private static void setForLink(@NonNull final boolean[][] array, final int a, final int b, final boolean value) {
        array[a][b] = value;
        array[b][a] = value;
    }

    private static void setForLink(@NonNull final long[][] array, final int a, final int b, final long value) {
        array[a][b] = value;
        array[b][a] = value;
    }

    /**
     * Gets the roster index of a node in the connection data.
     *
     * @param nodeId the id of the node
     * @return the roster index of the node
     * @throws IllegalArgumentException if the node is not part of the network
     */
    private int indexOf(@NonNull final NodeId nodeId) {
        final int index = roster.index(nodeId);
        if (index < 0) {
            throw new IllegalArgumentException(
                    "The connection data has a node that is not part of the network: " + nodeId);
        }
        return index;
    }
}
