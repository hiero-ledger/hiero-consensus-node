// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.EventOrigin;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.otter.fixtures.util.CursoredLog.Cursor;

/**
 * Decides which copies of each submitted event are put onto the simulated network, by which node, and when they arrive.
 *
 * <p>Terms used throughout:
 * <ul>
 *     <li><b>Node index</b>: a node's index in the roster, which identifies it here.</li>
 *     <li><b>Connection</b>: one direction between two nodes. <b>Link</b>: both directions together. A link is up only
 *     if both of its connections are.</li>
 *     <li><b>Copy</b>: one transmission of an event from one node to another. The <b>own</b> copy is sent by the
 *     event's creator; a <b>forwarded</b> copy by any other node that has the event.</li>
 *     <li><b>Holder</b>: a node that has the event: its creator, or any node through whose intake the event has
 *     passed. Every such node offers the event to the network, and is recorded as a holder from the tick that
 *     submission is scheduled, whether or not a copy is ever sent from it, see {@link TrackedEvent#holders()}.</li>
 *     <li><b>In flight</b>: a copy that has been put on a connection and not yet delivered. A copy put on a connection
 *     whose link is down is <b>held</b>: it stays in flight and is delivered once the link is back up.</li>
 *     <li><b>First arrival</b>: for each event and node, the time the first copy in flight to the node is delivered,
 *     and who sent it, as kept by {@link TrackedEvent}. That is the arrival time drawn for the copy, or the end of its
 *     link's reconnect delay if that is later, see {@link LinkStates#deliveryTime(int, int, long)}. A held copy is not
 *     recorded as the first arrival until its link is up, because its delivery time is not known before.</li>
 * </ul>
 *
 * <p>What is sent:
 * <ul>
 *     <li>When a node submits an event, the creator's own copy is always sent; a copy forwarded by any other node
 *     only if it would be the first arrival, see {@link #scheduleSubmission(TrackedEvent, int, long)}.</li>
 *     <li>When a link goes down, the copies on it that receivers were counting on are sent again by the node that can
 *     deliver them soonest, unless another copy already on its way arrives first. When a node restarts, it is sent
 *     every event again, and what it had in flight to its peers is dealt with as on a link that goes down.</li>
 *     <li>When a link comes up, its two ends are sent the events they lack, as a sync would once the connection is
 *     established again.</li>
 * </ul>
 *
 * <p>Everything sent again goes by sync: broadcast only pushes a self event once, when it is created.
 *
 * <p>Times are nanoseconds since the start of the simulation. This class is not safe to use from more than one thread.
 */
final class EventRouter {

    /**
     * Which holders of an event may send it, by the state of their link to the receiver.
     */
    private enum Holders {
        /** Any node that has the event, even one whose link is down, which holds the copy until the link comes back. */
        ANY_LINK,
        /** Only a node that has the event and whose link to the receiver is up. */
        LINK_UP_ONLY
    }

    /**
     * Orders copies in flight by the time they arrive.
     */
    private static final Comparator<EventInTransit> BY_ARRIVAL = Comparator.comparing(EventInTransit::arrivalTime);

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
     * The events that have been submitted. Rerouting finds the tracked event of a copy in flight here, and catching up
     * walks all of them.
     */
    private final TrackedEvents trackedEvents;

    /**
     * Whether a node is sent copies of its own events that other nodes forward.
     */
    private final Echoes echoes;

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
     * @param trackedEvents  the events that have been submitted
     * @param eventWindows   the event windows the nodes have reported
     * @param echoes         whether a node is sent copies of its own events that other nodes forward
     */
    EventRouter(
            @NonNull final Instant start,
            @NonNull final RosterWrapper roster,
            @NonNull final LinkStates links,
            @NonNull final ArrivalTimes arrivalTimes,
            @NonNull final InFlightEvents inFlightEvents,
            @NonNull final TrackedEvents trackedEvents,
            @NonNull final NodeEventWindows eventWindows,
            @NonNull final Echoes echoes) {
        this.start = requireNonNull(start);
        this.roster = requireNonNull(roster);
        this.links = requireNonNull(links);
        this.arrivalTimes = requireNonNull(arrivalTimes);
        this.inFlightEvents = requireNonNull(inFlightEvents);
        this.trackedEvents = requireNonNull(trackedEvents);
        this.eventWindows = requireNonNull(eventWindows);
        this.echoes = requireNonNull(echoes);
    }

    /**
     * Sends a node's copy of an event to every other node that needs it, see
     * {@link #sendCopyIfUseful(TrackedEvent, int, int, long)}.
     *
     * @param tracked the event, as tracked by the network
     * @param sender  the roster index of the node that submitted the event
     * @param now     the current time
     */
    void scheduleSubmission(@NonNull final TrackedEvent tracked, final int sender, final long now) {
        for (int receiver = 0; receiver < roster.size(); receiver++) {
            sendCopyIfUseful(tracked, sender, receiver, now);
        }
    }

    /**
     * Sends a restarted node an event again, from the node that can deliver it soonest. Everything that was in flight
     * to the node was lost with the restart, so whatever was recorded as the first arrival is forgotten first.
     *
     * <p>A holder whose link to the node is down may still be chosen; its copy is held until the link is back up.
     * Without {@link #echoes}, the node is not sent its own events again, just as it is never sent a forwarded copy of
     * them.
     *
     * @param tracked  the event, as tracked by the network
     * @param receiver the roster index of the node that has restarted
     * @param now      the current time
     */
    void resendToRestartedNode(@NonNull final TrackedEvent tracked, final int receiver, final long now) {
        tracked.forgetFirstCopy(receiver);
        sendFromFastestHolder(tracked, receiver, now, Holders.ANY_LINK);
    }

    /**
     * Deals with the copies in flight on a link that has gone down, in both directions. They are not lost: a copy on a
     * link that is down stays in flight, held until the link is back up. Only their delivery time changes, to whenever
     * the link is back up, so each copy that a receiver had as its first arrival is replaced by one over a link that is
     * up.
     *
     * <p>For each copy in flight on the link:
     * <ul>
     *     <li>If it is its receiver's first arrival, it stops being recorded as such. The earliest other copy already
     *     in flight to the receiver over a link that is up becomes the first arrival instead, and the event is sent
     *     again from the holder that can deliver it soonest over a link that is up, if that copy would arrive earlier
     *     still. If the receiver gets the event either way, the held copy is dropped. If not, the held copy stays, and
     *     becomes the first arrival again once the link is back up, see {@link #recordHeldCopiesOnLink(int, int)}.</li>
     *     <li>Any other copy stays held. Its receiver gets the event from the copy recorded as its first arrival, which
     *     travels over another link, or no longer needs it because the event is no longer tracked.</li>
     * </ul>
     *
     * @param lowerIndex  the lower of the roster indices of the two nodes of the link
     * @param higherIndex the higher of the roster indices of the two nodes of the link
     * @param now        the current time
     */
    void rerouteFromLinkDown(final int lowerIndex, final int higherIndex, final long now) {
        rerouteInFlight(lowerIndex, higherIndex, now);
        rerouteInFlight(higherIndex, lowerIndex, now);
    }

    /**
     * Deals with the copies in flight from a node that has restarted to one of its peers, over a link that is up. The
     * restart broke their connection, so they are held until the link has waited out its new reconnect delay, and are
     * delivered later than recorded. They are dealt with as the copies on a link that has gone down are, see
     * {@link #rerouteFromLinkDown(int, int, long)}, except that the restarted node may send the event again too: its
     * new copy is delivered once the reconnect delay has passed.
     *
     * <p>Must run once the reconnect delays of all the links of the restarted node have been started, so that the
     * delivery times compared are the ones after the restart.
     *
     * @param restarted the roster index of the node that has restarted
     * @param peer      the roster index of the peer the copies are in flight to
     * @param now       the current time
     */
    void rerouteFromRestartedNode(final int restarted, final int peer, final long now) {
        rerouteInFlight(restarted, peer, now);
    }

    /**
     * Records the copies held on a link that has come up as the first arrivals at their receivers, in both directions,
     * unless a copy recorded before is delivered earlier. They are delivered once the link has waited out its reconnect
     * delay.
     *
     * <p>Must run for every link that came up at the same time before {@link #catchUp(BitSet, long)} runs for
     * any of them, so that an event that is held on one of them is not sent again over another.
     *
     * @param lowerIndex  the lower of the roster indices of the two nodes of the link
     * @param higherIndex the higher of the roster indices of the two nodes of the link
     */
    void recordHeldCopiesOnLink(final int lowerIndex, final int higherIndex) {
        recordHeldCopies(lowerIndex, higherIndex);
        recordHeldCopies(higherIndex, lowerIndex);
    }

    /**
     * Sends each of the given nodes every event it lacks and has no copy in flight of, as a sync would once its
     * connections are established again. Each event comes from the holder that can deliver it soonest over a link that
     * is up, not necessarily over one of the links that came up. The nodes are those at either end of a link that has
     * come up; a node with several such links is caught up once.
     *
     * <p>A node can lack an event that its peers have, because a forwarded copy is not sent over a link that is down,
     * see {@link #sendCopyIfUseful(TrackedEvent, int, int, long)}.
     *
     * <p>Must run only once {@link #recordHeldCopiesOnLink(int, int)} has run for every link that came up at the same
     * time, so that held copies count as in flight and the reconnect delays of all those links are known.
     *
     * <p>This walks every tracked event once, and for each of them the given nodes in roster order. Links come up
     * rarely, so the walk is acceptable.
     *
     * @param nodes the roster indices of the nodes to catch up
     * @param now   the current time
     */
    void catchUp(@NonNull final BitSet nodes, final long now) {
        final Cursor<TrackedEvent> cursor = trackedEvents.newCursor();
        while (cursor.hasNext()) {
            final TrackedEvent tracked = cursor.next();
            for (int node = nodes.nextSetBit(0); node >= 0; node = nodes.nextSetBit(node + 1)) {
                sendIfMissing(tracked, node, now);
            }
        }
    }

    /**
     * Records each copy held on a connection as the first arrival at the receiver, unless a copy recorded before is
     * delivered earlier. The copy arrives once the link has waited out its reconnect delay. Links that come up together
     * have different reconnect delays, so a copy held on a link dealt with later can still be the first to arrive.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     */
    private void recordHeldCopies(final int sender, final int receiver) {
        for (final EventInTransit inTransit : inFlightEvents.getInFlight(sender, receiver)) {
            recordIfFirst(trackedEvents.find(inTransit.event()), inTransit, sender, receiver);
        }
    }

    /**
     * Records a copy in flight over a link that is up as the first arrival at its receiver, if it is delivered before
     * the copy recorded so far.
     *
     * @param tracked   the event of the copy, as tracked by the network, or {@code null} if it is no longer tracked
     * @param inTransit the copy
     * @param sender    the roster index of the node the copy is sent from
     * @param receiver  the roster index of the node the copy is sent to
     */
    private void recordIfFirst(
            final TrackedEvent tracked, final EventInTransit inTransit, final int sender, final int receiver) {
        if (tracked == null) {
            return;
        }
        final long drawnArrival = SimulationTime.nanosSince(start, inTransit.arrivalTime());
        final long delivery = links.deliveryTime(sender, receiver, drawnArrival);
        if (delivery < tracked.firstArrival(receiver)) {
            tracked.recordFirstCopy(sender, receiver, delivery);
        }
    }

    /**
     * Sends a node an event if it neither has it nor has a copy in flight, from the holder that can deliver it soonest
     * over a link that is up.
     *
     * @param tracked  the event, as tracked by the network
     * @param receiver the roster index of the node
     * @param now      the current time
     */
    private void sendIfMissing(final TrackedEvent tracked, final int receiver, final long now) {
        if (!tracked.holders().get(receiver) && tracked.firstArrival(receiver) == TrackedEvent.NOT_SCHEDULED) {
            sendFromFastestHolder(tracked, receiver, now, Holders.LINK_UP_ONLY);
        }
    }

    /**
     * Deals with the copies in flight on one connection whose copies are delivered later than recorded, because its
     * link has gone down or its sender has restarted, see {@link #rerouteFromLinkDown(int, int, long)}. Every copy whose
     * event does not reach the receiver by another route is put back on the connection.
     *
     * @param sender   the roster index of the node at the sending end of the connection
     * @param receiver the roster index of the node at the receiving end of the connection
     * @param now      the current time
     */
    private void rerouteInFlight(final int sender, final int receiver, final long now) {
        final List<EventInTransit> drained = inFlightEvents.drain(sender, receiver);
        // In the order they would have arrived, so that a copy sent again does not overtake the copy of a parent that
        // is sent again by the same node: their arrival times are kept in the order they are committed in.
        drained.sort(BY_ARRIVAL);

        // The events whose first arrival was on this connection. Only looked up, never iterated, so that the order
        // events are sent again in is the order of the drained copies.
        final Set<TrackedEvent> lost = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<TrackedEvent> trackedOfDrained = new ArrayList<>(drained.size());
        for (final EventInTransit inTransit : drained) {
            final TrackedEvent tracked = trackedEvents.find(inTransit.event());
            trackedOfDrained.add(tracked);
            if (tracked != null && tracked.firstSender(receiver) == sender) {
                tracked.forgetFirstCopy(receiver);
                lost.add(tracked);
            }
        }
        if (lost.isEmpty()) {
            drained.forEach(inTransit -> inFlightEvents.add(sender, receiver, inTransit));
            return;
        }

        recordOtherCopiesInFlight(lost, sender, receiver);
        final Set<TrackedEvent> sentAgain = Collections.newSetFromMap(new IdentityHashMap<>());
        for (final TrackedEvent tracked : trackedOfDrained) {
            if (tracked != null && lost.contains(tracked) && sentAgain.add(tracked)) {
                sendFromFastestHolder(tracked, receiver, now, Holders.LINK_UP_ONLY);
            }
        }

        for (int i = 0; i < drained.size(); i++) {
            final TrackedEvent tracked = trackedOfDrained.get(i);
            if (tracked != null
                    && lost.contains(tracked)
                    && tracked.firstArrival(receiver) != TrackedEvent.NOT_SCHEDULED) {
                // the receiver gets the event from another copy
                continue;
            }
            inFlightEvents.add(sender, receiver, drained.get(i));
        }
    }

    /**
     * Records the earliest copy of each of the given events that is in flight to a node over a link that is up, other
     * than the given connection, as the first arrival at the node. Each queue in flight to the node is walked once.
     *
     * @param events   the events to look for, none of which has a first arrival recorded at the node
     * @param sender   the roster index of the node at the sending end of the connection whose copies are not looked at
     * @param receiver the roster index of the node the copies are in flight to
     */
    private void recordOtherCopiesInFlight(
            @NonNull final Set<TrackedEvent> events, final int sender, final int receiver) {
        for (int other = 0; other < roster.size(); other++) {
            if (other == sender || other == receiver || !links.isLinkUp(other, receiver)) {
                continue;
            }
            for (final EventInTransit inTransit : inFlightEvents.getInFlight(other, receiver)) {
                final TrackedEvent tracked = trackedEvents.find(inTransit.event());
                if (tracked != null && events.contains(tracked)) {
                    recordIfFirst(tracked, inTransit, other, receiver);
                }
            }
        }
    }

    /**
     * Sends a node's copy of an event to another node, if that node needs it. The rules, in the order they are applied:
     * <ol>
     *     <li>A node never sends an event to itself.</li>
     *     <li>A node is only sent its own events with {@link #echoes}.</li>
     *     <li>An event that is ancient for the receiver is not sent, because the receiver would discard it.</li>
     *     <li>The own copy is always sent. If its link is down, it is held, and recorded as the first arrival only once
     *     the link is back up.</li>
     *     <li>A forwarded copy is not sent over a link that is down. If the receiver still lacks the event when the
     *     link is back up, it is sent then, see {@link #catchUp(BitSet, long)}.</li>
     *     <li>A forwarded copy is only sent if it becomes the first arrival. Otherwise the receiver would discard it as
     *     a duplicate. The forwarded copies are tried in the order the submissions are scheduled in, each against the
     *     first arrival recorded when it is tried, so a copy sent earlier can still be in flight behind a later one
     *     that arrives before it, and is delivered too.</li>
     * </ol>
     *
     * <p>The arrival time is drawn from the random number generator by
     * {@link ArrivalTimes#propose(int, int, MessageRoute, long)}. The draw is skipped for a forwarded copy that cannot
     * become the first arrival whatever jitter it draws.
     *
     * <p>The receiver may refuse the copy that is its first arrival, because it considers the sender, or itself, to
     * have fallen behind. That copy then stays in flight and is offered again later, and forwarded copies that would
     * arrive after it are not sent. The own copy is still sent, so the receiver gets the event anyway, only later. If
     * the refused sender is the creator, no forwarded copy is sent behind its own, so the receiver gets the creator's
     * events only once it accepts the creator's copies again; a node that far behind or ahead of its peer could not
     * use them anyway.
     *
     * @param tracked  the event, as tracked by the network
     * @param sender   the roster index of the node the copy is sent from
     * @param receiver the roster index of the node the copy is sent to
     * @param now      the current time
     */
    private void sendCopyIfUseful(final TrackedEvent tracked, final int sender, final int receiver, final long now) {
        // A node never sends an event to itself, nor to a node that cannot use it
        if (receiver == sender || !isWantedBy(tracked, receiver)) {
            return;
        }

        // The creator's own copy is sent whether or not the link is up: it is held through a partition and delivered
        // when the link returns, as production would send it then. A forwarded copy over a link that is down is not
        // sent at all.
        final boolean own = sender == tracked.creator();
        final boolean linkUp = links.isLinkUp(sender, receiver);
        final MessageRoute route = routeFor(own, sender, receiver, now);
        final long firstArrival = tracked.firstArrival(receiver);
        if (!own) {
            if (!linkUp) {
                // Nothing is lost by not sending it: if the receiver still lacks the event when the link comes back,
                // the event is sent to it then, see catchUp.
                return;
            }
            // Checked before the jitter is drawn, only so that a copy that cannot win is not given a random draw;
            // the check after the draw below is the one that decides. Most forwarded copies cannot win, so skipping
            // their draws saves a noticeable share of the simulation's time.
            final long earliestPossible = arrivalTimes.earliestPossibleArrival(sender, receiver, route, now);
            if (links.deliveryTime(sender, receiver, earliestPossible) >= firstArrival) {
                // This copy cannot arrive before the first copy already in flight, whatever jitter it draws, so the
                // receiver would discard it as a duplicate. Should that earlier copy not arrive after all, because its
                // link goes down or the receiver restarts, the event is sent again from a node that has it, which
                // includes this sender, see rerouteFromLinkDown and resendToRestartedNode.
                return;
            }
        }

        final long drawnArrival = arrivalTimes.propose(sender, receiver, route, now);
        if (!own && links.deliveryTime(sender, receiver, drawnArrival) >= firstArrival) {
            // as above, with the jitter actually drawn
            return;
        }
        arrivalTimes.commit(sender, receiver, route, drawnArrival);
        // A held copy, the own copy over a link that is down, is not recorded: when it is delivered is not known yet
        if (linkUp) {
            final long delivery = links.deliveryTime(sender, receiver, drawnArrival);
            if (delivery < firstArrival) {
                tracked.recordFirstCopy(sender, receiver, delivery);
            }
        }
        putInFlight(tracked.event(), sender, receiver, SimulationTime.instantOf(start, drawnArrival));
    }

    /**
     * Sends a node an event from the holder that can deliver it soonest, by sync, if the copy becomes the first arrival
     * at the node. A caller that wants the event sent whatever copy is recorded as the first arrival forgets it first.
     *
     * <p>The holders whose link to the receiver is up are searched first. Only if none of them has the event, and
     * {@link Holders#ANY_LINK} allows it, are the holders whose link is down searched, whose copy is then held until
     * the link is back up. A held copy is only sent if no first arrival is recorded, as when it is delivered is not
     * known. See {@link #fastestHolder(TrackedEvent, int, long, boolean)} for which holder is the fastest.
     *
     * <p>The copy goes by sync even from the creator: broadcast only pushes a self event once, when it is created, and
     * production sends a peer that has just reconnected what it lacks by sync.
     *
     * @param tracked  the event, as tracked by the network
     * @param receiver the roster index of the node the copy is sent to
     * @param now      the current time
     * @param holders  which holders may send the copy; with {@link Holders#LINK_UP_ONLY}, nothing is sent if no holder
     *                 has a link to the receiver that is up
     * @return {@code true} if a copy was sent
     */
    private boolean sendFromFastestHolder(
            final TrackedEvent tracked, final int receiver, final long now, @NonNull final Holders holders) {
        if (!isWantedBy(tracked, receiver)) {
            return false;
        }

        int best = fastestHolder(tracked, receiver, now, true);
        if (best < 0 && holders == Holders.ANY_LINK) {
            best = fastestHolder(tracked, receiver, now, false);
        }
        if (best < 0) {
            return false;
        }

        final boolean linkUp = links.isLinkUp(best, receiver);
        final long firstArrival = tracked.firstArrival(receiver);
        if (firstArrival != TrackedEvent.NOT_SCHEDULED) {
            // as in sendCopyIfUseful: no random draw for a copy that cannot arrive first whatever jitter it draws
            if (!linkUp) {
                return false;
            }
            final long earliestPossible = arrivalTimes.earliestPossibleArrival(best, receiver, MessageRoute.SYNC, now);
            if (links.deliveryTime(best, receiver, earliestPossible) >= firstArrival) {
                return false;
            }
        }

        final long drawnArrival = arrivalTimes.propose(best, receiver, MessageRoute.SYNC, now);
        if (linkUp && links.deliveryTime(best, receiver, drawnArrival) >= firstArrival) {
            return false;
        }
        arrivalTimes.commit(best, receiver, MessageRoute.SYNC, drawnArrival);
        // A copy held on a link that is down is not recorded: when it is delivered is not known yet
        if (linkUp) {
            tracked.recordFirstCopy(best, receiver, links.deliveryTime(best, receiver, drawnArrival));
        }
        putInFlight(tracked.event(), best, receiver, SimulationTime.instantOf(start, drawnArrival));
        return true;
    }

    /**
     * Reports whether a node can use a copy of an event at all. Without {@link #echoes}, a node is not sent its own
     * events. An event that is ancient for the node is not sent, because the node would discard it.
     *
     * @param tracked  the event, as tracked by the network
     * @param receiver the roster index of the node
     * @return {@code true} if the event may be sent to the node
     */
    private boolean isWantedBy(@NonNull final TrackedEvent tracked, final int receiver) {
        if (receiver == tracked.creator() && echoes == Echoes.NOT_SEND) {
            return false;
        }
        return !eventWindows.latest(receiver).isAncient(tracked.event());
    }

    /**
     * Finds the holder of an event that can deliver it to a node soonest, by sync, among the holders whose link to the
     * node is in the given state: the one whose copy would be delivered earliest on average, jitter aside. Between
     * equally fast holders, the one with the lower roster index is chosen.
     *
     * @param tracked  the event, as tracked by the network
     * @param receiver the roster index of the node the copy would be sent to
     * @param now      the current time
     * @param linkUp   whether to search the holders whose link to the node is up, or those whose link is down
     * @return the roster index of the fastest holder, or {@code -1} if no holder's link is in the given state
     */
    private int fastestHolder(final TrackedEvent tracked, final int receiver, final long now, final boolean linkUp) {
        int best = -1;
        long bestDelivery = Long.MAX_VALUE;
        final BitSet holders = tracked.holders();
        for (int holder = holders.nextSetBit(0); holder >= 0; holder = holders.nextSetBit(holder + 1)) {
            if (holder == receiver || links.isLinkUp(holder, receiver) != linkUp) {
                continue;
            }
            final long expected = arrivalTimes.expectedArrival(holder, receiver, MessageRoute.SYNC, now);
            // over a link that is down, the copy is held, so its delivery time is not known; the expected arrival is
            // used to compare such holders with each other
            final long delivery = linkUp ? links.deliveryTime(holder, receiver, expected) : expected;
            if (delivery < bestDelivery) {
                best = holder;
                bestDelivery = delivery;
            }
        }
        return best;
    }

    /**
     * Gets the route a copy sent by a node takes: broadcast if the sender created the event and the link is in
     * broadcast mode, sync otherwise.
     *
     * @param own      whether the sender created the event
     * @param sender   the roster index of the node the event is sent from
     * @param receiver the roster index of the node the event is traveling to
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
     * @param sender      the roster index of the node the event is sent from
     * @param receiver    the roster index of the node the event is traveling to
     * @param arrivalTime the time the event arrives
     */
    private void putInFlight(
            final PlatformEvent event, final int sender, final int receiver, final Instant arrivalTime) {
        final NodeId senderId = roster.nodeIdAtIndex(sender);
        // A received event has GOSSIP origin, as in production; a RUNTIME origin would skip signature validation
        final PlatformEvent eventToDeliver = new PlatformEvent(event.getGossipEvent(), EventOrigin.GOSSIP);
        eventToDeliver.setHash(event.getHash());
        eventToDeliver.setSenderId(senderId);
        eventToDeliver.setTimeReceived(arrivalTime);
        inFlightEvents.add(sender, receiver, new EventInTransit(eventToDeliver, senderId, arrivalTime));
    }
}
