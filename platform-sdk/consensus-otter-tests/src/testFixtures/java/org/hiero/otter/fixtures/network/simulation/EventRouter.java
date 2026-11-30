// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.util.BitSet;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.roster.RosterWrapper;

/**
 * Decides which copies of each submitted event are put onto the simulated network, by which node, and when they arrive.
 *
 * <p>Terms used throughout:
 * <ul>
 *     <li><b>Rank</b>: a node's index in the roster, which identifies it here.</li>
 *     <li><b>Copy</b>: one transmission of an event from one node to another. The <b>own</b> copy is sent by the
 *     event's creator; a <b>forwarded</b> copy by any other node that has the event.</li>
 *     <li><b>Holder</b>: a node that has the event: its creator, or any node through whose intake the event has
 *     passed. Every such node offers the event to the network, and is recorded as a holder from the tick that
 *     submission is scheduled, see {@link TrackedEvent#holders()}.</li>
 * </ul>
 *
 * <p>What is sent:
 * <ul>
 *     <li>When a node submits an event, it sends a copy to every other node that can use it, see
 *     {@link #scheduleSubmission(TrackedEvent, int, long)}.</li>
 *     <li>When a node restarts, every holder of an event sends it a copy again, see
 *     {@link #resendToRestartedNode(TrackedEvent, int, long)}.</li>
 * </ul>
 *
 * <p>Whether the link a copy travels on is up is decided at delivery, not here: a copy on a link that is down stays in
 * flight until the link is back up.
 *
 * <p>Times are nanoseconds since the start of the simulation. This class is not safe to use from more than one thread.
 */
final class EventRouter {

    /**
     * The instant the simulation started at, which the times kept internally are measured from.
     */
    private final Instant start;

    /**
     * The roster of the network.
     */
    private final RosterWrapper roster;

    /**
     * The state of every connection and link.
     */
    private final LinkStates links;

    /**
     * Decides the arrival times of the copies that are sent.
     */
    private final ArrivalTimes arrivalTimes;

    /**
     * Where the copies that are sent are put.
     */
    private final InFlightEvents inFlightEvents;

    /**
     * The event windows the nodes have reported. An event that is ancient for a node by its latest window is not sent
     * to it.
     */
    private final NodeEventWindows eventWindows;

    /**
     * Constructor.
     *
     * @param start          the instant the simulation started at
     * @param roster         the roster of the network
     * @param links          the state of every connection and link
     * @param arrivalTimes   decides the arrival times of the copies that are sent
     * @param inFlightEvents where the copies that are sent are put
     * @param eventWindows   the event windows the nodes have reported
     */
    EventRouter(
            @NonNull final Instant start,
            @NonNull final RosterWrapper roster,
            @NonNull final LinkStates links,
            @NonNull final ArrivalTimes arrivalTimes,
            @NonNull final InFlightEvents inFlightEvents,
            @NonNull final NodeEventWindows eventWindows) {
        this.start = requireNonNull(start);
        this.roster = requireNonNull(roster);
        this.links = requireNonNull(links);
        this.arrivalTimes = requireNonNull(arrivalTimes);
        this.inFlightEvents = requireNonNull(inFlightEvents);
        this.eventWindows = requireNonNull(eventWindows);
    }

    /**
     * Sends a node's copy of an event to every other node that can use it, see
     * {@link #sendCopy(TrackedEvent, int, int, long)}.
     *
     * @param tracked the event, as tracked by the network
     * @param sender  the rank of the node that submitted the event
     * @param now     the current time
     */
    void scheduleSubmission(@NonNull final TrackedEvent tracked, final int sender, final long now) {
        for (int receiver = 0; receiver < roster.size(); receiver++) {
            sendCopy(tracked, sender, receiver, now);
        }
    }

    /**
     * Sends a restarted node an event again, from every holder of the event, as each of them sent it when it submitted
     * the event, see {@link #sendCopy(TrackedEvent, int, int, long)}.
     *
     * @param tracked  the event, as tracked by the network
     * @param receiver the rank of the node that has restarted
     * @param now      the current time
     */
    void resendToRestartedNode(@NonNull final TrackedEvent tracked, final int receiver, final long now) {
        final BitSet holders = tracked.holders();
        for (int holder = holders.nextSetBit(0); holder >= 0; holder = holders.nextSetBit(holder + 1)) {
            sendCopy(tracked, holder, receiver, now);
        }
    }

    /**
     * Sends a node's copy of an event to another node, unless the node is the sender itself, or the event is ancient
     * for it, as it would discard the event.
     *
     * <p>The arrival time is drawn from the random number generator by
     * {@link ArrivalTimes#propose(int, int, MessageRoute, long)}. The copy is put in flight even if the link is down;
     * whether it is delivered is decided at delivery.
     *
     * @param tracked  the event, as tracked by the network
     * @param sender   the rank of the node the copy is sent from
     * @param receiver the rank of the node the copy is sent to
     * @param now      the current time
     */
    private void sendCopy(final TrackedEvent tracked, final int sender, final int receiver, final long now) {
        if (receiver == sender || eventWindows.latest(receiver).isAncient(tracked.event())) {
            return;
        }
        final MessageRoute route = routeFor(sender == tracked.creator(), sender, receiver, now);
        final long arrival = arrivalTimes.propose(sender, receiver, route, now);
        arrivalTimes.commit(sender, receiver, route, arrival);
        putInFlight(tracked.event(), sender, receiver, SimulationTime.instantOf(start, arrival));
    }

    /**
     * Gets the route a copy sent by a node takes: broadcast if the sender created the event and the link is in
     * broadcast mode, sync otherwise.
     *
     * @param own      whether the sender created the event
     * @param sender   the rank of the node the event is sent from
     * @param receiver the rank of the node the event is traveling to
     * @param now      the current time
     * @return the route
     */
    private MessageRoute routeFor(final boolean own, final int sender, final int receiver, final long now) {
        return own && links.isBroadcastMode(sender, receiver, now) ? MessageRoute.BROADCAST : MessageRoute.SYNC;
    }

    /**
     * Puts a copy of an event in flight.
     *
     * @param event       the event to send, of which a copy is made so that nodes don't modify each other's events
     * @param sender      the rank of the node the event is sent from
     * @param receiver    the rank of the node the event is traveling to
     * @param arrivalTime the time the event arrives
     */
    private void putInFlight(
            final PlatformEvent event, final int sender, final int receiver, final Instant arrivalTime) {
        final NodeId senderId = roster.nodeIdAtIndex(sender);
        final PlatformEvent eventToDeliver = event.copyGossipedData();
        eventToDeliver.setSenderId(senderId);
        eventToDeliver.setTimeReceived(arrivalTime);
        inFlightEvents.add(sender, receiver, new EventInTransit(eventToDeliver, senderId, arrivalTime));
    }
}
