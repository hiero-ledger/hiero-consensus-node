// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import org.hiero.consensus.main.model.ConsensusLayerConstants;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.otter.fixtures.util.CursoredLog;
import org.hiero.otter.fixtures.util.CursoredLog.Cursor;

/**
 * The events that have been submitted to the simulated network and are not expired for every node yet, each as a
 * {@link TrackedEvent}.
 *
 * <p>This is the one place the rest of the network keeps and finds tracked events. They are kept twice: by descriptor
 * and signature in an {@link EventDeduplicator}, which recognizes repeated submissions and finds the event of a copy in
 * flight, and in the order they were first submitted in a log, which is walked to send a node everything again when it
 * restarts, and to send the nodes of a link that comes up what they lack. Both are pruned by the event window of the
 * node that is furthest behind.
 *
 * <p>This class is not safe to use from more than one thread.
 */
final class TrackedEvents {

    /**
     * The initial capacity of the sequence number space for the log of events. This should match the number of
     * non-expired rounds according to the default configuration of the nodes in the network, but it does not have to be
     * exact because the log will expand as needed.
     */
    private static final int INITIAL_SEQUENCE_NUMBER_CAPACITY = 1000;

    /**
     * The initial capacity of the log of events. This should be large enough to hold all events that are not expired,
     * but it does not have to be exact because the log will expand as needed. Must be a power of 2.
     */
    private static final int INITIAL_EVENT_LOG_CAPACITY = 1 << 8;

    /**
     * Recognizes events that have already been submitted by a node, and keeps the tracked event of each.
     */
    private final EventDeduplicator deduplicator;

    /**
     * The tracked events, one entry for each event and signature, in the order they were first submitted. It is only
     * walked when a node restarts or a link comes up.
     */
    private final CursoredLog<TrackedEvent> eventLog = new CursoredLog<>(
            ConsensusLayerConstants.ROUND_FIRST,
            INITIAL_SEQUENCE_NUMBER_CAPACITY,
            INITIAL_EVENT_LOG_CAPACITY,
            trackedEvent -> trackedEvent.event().getBirthRound());

    /**
     * The highest birth round that has been pruned from {@link #eventLog}. Birth rounds must be pruned in strictly
     * increasing order, so this records how far the pruning has already progressed.
     */
    private long lastPrunedBirthRound = ConsensusLayerConstants.ROUND_FIRST - 1;

    /**
     * Constructor.
     *
     * @param roster the roster of the network
     */
    TrackedEvents(@NonNull final RosterWrapper roster) {
        deduplicator = new EventDeduplicator(roster);
    }

    /**
     * Records that a node has submitted an event, see {@link EventDeduplicator#recordSubmission(PlatformEvent, int)}.
     * An event that is submitted for the first time, by any node, is added to the log, unless it is too old to be
     * tracked, in which case the log would no longer accept it.
     *
     * @param event     the submitted event
     * @param submitter the roster index of the node that submitted it
     * @return the tracked event, or {@code null} if the node has submitted the event before
     */
    @Nullable
    TrackedEvent recordSubmission(@NonNull final PlatformEvent event, final int submitter) {
        final TrackedEvent tracked = deduplicator.recordSubmission(event, submitter);
        // The first submission of the event is the one that leaves its first submitter as its only holder
        final boolean firstSubmission = tracked != null && tracked.holders().cardinality() == 1;
        if (firstSubmission && event.getBirthRound() > lastPrunedBirthRound) {
            eventLog.add(tracked);
        }
        return tracked;
    }

    /**
     * Finds the tracked event of an instance of an event.
     *
     * @param event an instance of the event
     * @return the tracked event, or {@code null} if it is not tracked
     */
    @Nullable
    TrackedEvent find(@NonNull final PlatformEvent event) {
        return deduplicator.find(event);
    }

    /**
     * Creates a cursor over the tracked events, in the order they were first submitted.
     *
     * @return the cursor, positioned at the oldest tracked event
     */
    @NonNull
    Cursor<TrackedEvent> newCursor() {
        return eventLog.newCursor();
    }

    /**
     * Forgets the events that are expired for the node that is furthest behind, and so for the whole network.
     *
     * @param oldestEventWindow the event window of the node that is furthest behind
     */
    void applyOldestEventWindow(@NonNull final EventWindow oldestEventWindow) {
        deduplicator.setOldestEventWindow(oldestEventWindow);

        // An event is expired for a node when its birth round is strictly below that node's expired threshold,
        // so the highest birth round that is expired for all of them is one below the lowest threshold.
        final long pruneThroughBirthRound = oldestEventWindow.expiredThreshold() - 1;
        if (pruneThroughBirthRound > lastPrunedBirthRound) {
            eventLog.removeSequenceNumber(pruneThroughBirthRound);
            lastPrunedBirthRound = pruneThroughBirthRound;
        }
    }
}
