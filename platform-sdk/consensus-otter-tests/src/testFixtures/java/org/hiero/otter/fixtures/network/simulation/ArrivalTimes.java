// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.time.Instant;
import java.util.Random;
import org.hiero.consensus.gossip.config.BroadcastConfig;
import org.hiero.consensus.gossip.config.SyncConfig;

/**
 * Decides when something put onto a connection of a simulated network arrives at the other end.
 *
 * <p>The arrival time is the current time plus the connection's latency, offset by a jitter value drawn from a
 * truncated Gaussian distribution. A copy sent by sync also waits for the next sync to start. Jitter can pull an
 * arrival time earlier than one already committed on the same connection, so the result is clamped to be no earlier
 * than the last committed one of the same kind on the same connection. That clamp keeps each kind of route in order.
 * Delivery does not rely on it: each connection's queue of what is in flight is ordered by arrival time anyway.
 *
 * <p>Nodes are identified by their index in the roster. Times are nanoseconds since the start of the simulation.
 *
 * <p>This class is not safe to use from more than one thread.
 */
final class ArrivalTimes {

    /**
     * How many standard deviations the jitter is truncated at, either way. The earliest possible arrival time relies on
     * the same bound, so a copy is only ever skipped if it could not have arrived first.
     */
    private static final double JITTER_SIGMAS = 3.0;

    /**
     * The instant the simulation starts at, which the times kept internally are measured from.
     */
    private final Instant start;

    /**
     * The random number generator the jitter is drawn from.
     */
    private final Random random;

    /**
     * The state of the connections the arrival times are decided for.
     */
    private final LinkStates links;

    /**
     * The production broadcast settings the delays of copies sent by sync are derived from.
     */
    private final BroadcastConfig broadcastConfig;

    /**
     * The production sync settings the delays of copies sent by sync are derived from.
     */
    private final SyncConfig syncConfig;

    /**
     * Keeps the arrival times of each kind of route on each connection in order, even when jitter is applied.
     */
    private final ArrivalTimeClamp clamp;

    /**
     * Constructor.
     *
     * @param start           the instant the simulation starts at
     * @param random          the random number generator to draw the jitter from
     * @param links           the state of the connections
     * @param nodeCount       the number of nodes in the network
     * @param broadcastConfig the production broadcast settings
     * @param syncConfig      the production sync settings
     */
    ArrivalTimes(
            @NonNull final Instant start,
            @NonNull final Random random,
            @NonNull final LinkStates links,
            final int nodeCount,
            @NonNull final BroadcastConfig broadcastConfig,
            @NonNull final SyncConfig syncConfig) {
        this.start = requireNonNull(start);
        this.random = requireNonNull(random);
        this.links = requireNonNull(links);
        this.broadcastConfig = requireNonNull(broadcastConfig);
        this.syncConfig = requireNonNull(syncConfig);
        this.clamp = new ArrivalTimeClamp(nodeCount);
    }

    /**
     * Decides when something broadcast onto a connection now arrives at the other end: proposes an arrival time on the
     * {@link MessageRoute#BROADCAST} route and commits it, see {@link #propose(int, int, MessageRoute, long)} and
     * {@link #commit(int, int, MessageRoute, long)}.
     *
     * <p>The simulated network sends event windows this way, which is a simplification: a window arrives after the link
     * latency and jitter only. Production sends a node's window only inside the sync data at the start of each sync, so
     * a peer learns it on average about half a sync cycle later. Peers' windows feed the fallen-behind check of a node,
     * and in Falcon they are where the mini-nodes take their own event window from, so the simulation is slightly
     * optimistic about how soon nodes learn each other's progress. Since windows share the broadcast route with the
     * creators' own event copies, a window and an event broadcast on the same connection stay in the order they were
     * sent.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param now      the current time
     * @return the time of arrival at the receiving end
     */
    @NonNull
    Instant decideBroadcastArrival(final int sender, final int receiver, final long now) {
        final long arrival = propose(sender, receiver, MessageRoute.BROADCAST, now);
        commit(sender, receiver, MessageRoute.BROADCAST, arrival);
        return SimulationTime.instantOf(start, arrival);
    }

    /**
     * Proposes the time something put onto a connection now would arrive at the other end, for a caller that has yet to
     * decide whether to send it. The jitter is drawn either way. The time is not committed: it only holds up later
     * arrivals of the same kind on the connection once it is passed to {@link #commit(int, int, MessageRoute, long)}.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param kind     the route over which the message is sent
     * @param now      the current time
     * @return the time of arrival in nanoseconds
     */
    long propose(final int sender, final int receiver, @NonNull final MessageRoute kind, final long now) {
        // Simulate network latency and jitter using truncated Gaussian distribution
        final double sigma = links.jitterSigma(sender, receiver);
        final double jitter = Math.clamp(random.nextGaussian() * sigma, -JITTER_SIGMAS * sigma, JITTER_SIGMAS * sigma);
        long arrivalTime = now + links.latency(sender, receiver) + (long) jitter;
        if (kind == MessageRoute.SYNC) {
            arrivalTime += syncDelay(sender, receiver, now);
        }

        // Ensure arrival time is always monotonic within the same route
        return clamp.propose(sender, receiver, kind, arrivalTime);
    }

    /**
     * Commits a proposed arrival time, because what it was proposed for is put onto the connection. Later arrivals of
     * the same kind on the connection are kept after it.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param kind     the route over which the message is sent
     * @param arrival  the arrival time, as returned by {@link #propose(int, int, MessageRoute, long)}
     */
    void commit(final int sender, final int receiver, @NonNull final MessageRoute kind, final long arrival) {
        clamp.commit(sender, receiver, kind, arrival);
    }

    /**
     * Gets the earliest time something put onto a connection now can arrive, whatever jitter is drawn. No draw is made.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param kind     the route over which the message is sent
     * @param now      the current time
     * @return the earliest time of arrival in nanoseconds
     */
    long earliestPossibleArrival(
            final int sender, final int receiver, @NonNull final MessageRoute kind, final long now) {
        final double sigma = links.jitterSigma(sender, receiver);
        return expectedArrival(sender, receiver, kind, now) - (long) (JITTER_SIGMAS * sigma);
    }

    /**
     * Gets the time something put onto a connection now arrives at the other end on average, without jitter. No draw is
     * made.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param kind     the route over which the message is sent
     * @param now      the current time
     * @return the average time of arrival in nanoseconds
     */
    long expectedArrival(final int sender, final int receiver, @NonNull final MessageRoute kind, final long now) {
        final long arrivalTime = now + links.latency(sender, receiver);
        return kind == MessageRoute.SYNC ? arrivalTime + syncDelay(sender, receiver, now) : arrivalTime;
    }

    /**
     * The time a copy sent by sync waits on top of the link latency: the hold-back applied by the sender, and the
     * average wait for the next sync to start. Syncs of a pair run back to back, each taking about two round trips plus
     * a pause, so the average wait is one round trip plus half the pause. Without broadcast there is no hold-back and
     * the pause is shorter.
     *
     * <p>The hold-back of 3 seconds that production applies to events the forwarder does not build on is not simulated.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param now      the current time
     * @return the delay in nanoseconds
     */
    private long syncDelay(final int sender, final int receiver, final long now) {
        final boolean broadcastMode = links.isBroadcastMode(sender, receiver, now);
        final long holdBack =
                broadcastMode ? syncConfig.ancestorFilterThreshold().toNanos() : 0L;
        final Duration pause =
                broadcastMode ? broadcastConfig.rpcSleepAfterSyncWhileBroadcasting() : syncConfig.rpcSleepAfterSync();
        return holdBack + links.roundTrip(sender, receiver) + pause.toNanos() / 2;
    }
}
