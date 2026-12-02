// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.hiero.consensus.main.model.EventDescriptorWrapper;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.ConsensusConstants;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.sequence.map.SequenceMap;
import org.hiero.consensus.model.sequence.map.StandardSequenceMap;

/**
 * Recognizes events that have already been submitted to the simulated network, and keeps a {@link TrackedEvent} of each
 * of them.
 *
 * <p>A node re-offers events to gossip after they have been through its intake pipeline, so the same event is submitted
 * once by the node that created it and again by every node that receives it. Each of those submissions is a distinct
 * offer to the network: it records that the submitting node has the event, and a node can only transmit it over its
 * own connections. Recording only the node that happened to submit an event first would confine the event to that
 * node's connections, and it would never reach a node that is only reachable by relay.
 *
 * <p>An event is therefore only a duplicate when the <i>same</i> node offers it twice. Uniqueness is defined the same
 * way as it is in the production deduplicator, with the submitting node added: a submission is a duplicate only when
 * the event's descriptor - which carries the event's hash - its signature, and the submitter have all been submitted
 * together before. A descriptor seen with a signature that has not accompanied it before is a distinct event rather
 * than a duplicate.
 *
 * <p>One {@link TrackedEvent} is kept per descriptor and signature, with the nodes that have submitted it recorded as
 * its holders, in a bit set indexed by rank, which is the index of the node in the roster.
 *
 * <p>This is the lookup half of {@link TrackedEvents}, which owns it: it finds the tracked event of a submission or of
 * a copy in flight by descriptor and signature. The other half, the tracked events in the order they were first
 * submitted, is kept by {@link TrackedEvents} itself. Nothing outside {@link TrackedEvents} uses this class.
 *
 * <p>This class is not safe to use from more than one thread. It is only used from the single-threaded phase of a
 * tick, after the nodes that submit events have stopped running.
 */
final class EventDeduplicator {

    /**
     * Avoid the creation of lambdas for {@link SequenceMap#computeIfAbsent} by reusing this lambda.
     */
    @NonNull
    private static final Function<EventDescriptorWrapper, List<TrackedEvent>> NEW_LIST = ignored -> new ArrayList<>(1);

    /**
     * The number of birth rounds tracked at once. The map expands beyond this as birth rounds climb.
     */
    private static final int INITIAL_CAPACITY = 1024;

    /**
     * The roster of the network, whose indices the creators and holders of the events are identified by.
     */
    private final RosterWrapper roster;

    /**
     * The tracked events by descriptor: for each descriptor, one tracked event for each signature it has been submitted
     * with.
     */
    private final SequenceMap<EventDescriptorWrapper, List<TrackedEvent>> trackedByDescriptor =
            new StandardSequenceMap<>(
                    ConsensusConstants.ROUND_FIRST, INITIAL_CAPACITY, true, EventDescriptorWrapper::birthRound);

    /**
     * The event window of the node that is furthest behind, which bounds what the rest of the network still needs.
     */
    @NonNull
    private EventWindow oldestEventWindow = EventWindow.getGenesisEventWindow();

    /**
     * The expired threshold that {@link #trackedByDescriptor} has been shifted to. The window of a {@link SequenceMap}
     * only moves towards larger values, but the oldest event window in the network can move backwards when a node
     * restarts or when a node is added to a network that is already running, so the two are tracked separately.
     */
    private long shiftedToThreshold = ConsensusConstants.ROUND_FIRST;

    /**
     * Constructor.
     *
     * @param roster the roster of the network
     */
    EventDeduplicator(@NonNull final RosterWrapper roster) {
        this.roster = requireNonNull(roster);
    }

    /**
     * Records that a node has submitted an event, unless the same node has submitted it before. The event is tracked
     * from its first submission by any node; each later submission only adds its submitter.
     *
     * <p>Events that are expired for every node in the network, or that the map has already been shifted past, are
     * returned as a new tracked event without being recorded. The map no longer tracks birth rounds that old, so there
     * is no way to tell whether such an event has been seen before. The submission is still routed: the map never moves
     * back, but the event window of a node can, when it restarts, so a node may still need the event. Since it is not
     * recorded, it is not found again, nor sent again to a node that restarts later.
     *
     * @param event     the submitted event
     * @param submitter the rank of the node submitting the event
     * @return the tracked event if the submission was recorded, or is too old to be checked, and {@code null} if the
     *     node has submitted the event before
     */
    @Nullable
    TrackedEvent recordSubmission(@NonNull final PlatformEvent event, final int submitter) {
        if (isTooOldToBeTracked(event)) {
            return newTrackedEvent(event);
        }

        final List<TrackedEvent> trackedEvents = trackedByDescriptor.computeIfAbsent(event.getDescriptor(), NEW_LIST);
        if (trackedEvents == null) {
            // Not expected: the check above rules out every birth round outside the window of the map
            return newTrackedEvent(event);
        }

        final Bytes signature = event.getSignature();
        TrackedEvent tracked = null;
        for (final TrackedEvent candidate : trackedEvents) {
            if (candidate.signature().equals(signature)) {
                tracked = candidate;
                break;
            }
        }
        if (tracked == null) {
            tracked = newTrackedEvent(event);
            trackedEvents.add(tracked);
        }
        return tracked.addHolder(submitter) ? tracked : null;
    }

    /**
     * Finds the tracked event of an event that has been submitted.
     *
     * @param event an instance of the event
     * @return the tracked event, or {@code null} if it has not been submitted or is too old to be remembered
     */
    @Nullable
    TrackedEvent find(@NonNull final PlatformEvent event) {
        if (isTooOldToBeTracked(event)) {
            return null;
        }
        final List<TrackedEvent> trackedEvents = trackedByDescriptor.get(event.getDescriptor());
        if (trackedEvents == null) {
            return null;
        }
        final Bytes signature = event.getSignature();
        for (final TrackedEvent candidate : trackedEvents) {
            if (candidate.signature().equals(signature)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Reports whether an event is too old to be tracked: it is expired for every node in the network, or its birth
     * round is below the window of {@link #trackedByDescriptor}. The two differ when the oldest event window has moved
     * backwards, since the window of the map never does.
     *
     * @param event the event
     * @return {@code true} if the event is not tracked
     */
    private boolean isTooOldToBeTracked(@NonNull final PlatformEvent event) {
        final long threshold = Math.max(oldestEventWindow.expiredThreshold(), shiftedToThreshold);
        return event.getBirthRound() < threshold;
    }

    /**
     * Creates the tracked event of an event that has not been submitted before.
     *
     * @param event the first submitted instance of the event
     * @return the tracked event, with no holders yet; its creator is {@code -1} if the node that created the event
     *     is not part of the network
     */
    @NonNull
    private TrackedEvent newTrackedEvent(@NonNull final PlatformEvent event) {
        return new TrackedEvent(event, roster.index(event.getCreatorId()), roster.size());
    }

    /**
     * Reports the event window of the node that is furthest behind. Descriptors with a birth round that is expired for
     * every node are forgotten. An event that old can still be submitted, see
     * {@link #recordSubmission(PlatformEvent, int)}, but is no longer recognized as one submitted before.
     *
     * @param eventWindow the oldest event window in the network
     */
    void setOldestEventWindow(@NonNull final EventWindow eventWindow) {
        oldestEventWindow = requireNonNull(eventWindow);

        final long expiredThreshold = eventWindow.expiredThreshold();
        if (expiredThreshold > shiftedToThreshold) {
            trackedByDescriptor.shiftWindow(expiredThreshold);
            shiftedToThreshold = expiredThreshold;
        }
    }
}
