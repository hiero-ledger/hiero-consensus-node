// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.status.monitor.uptime;

import static com.swirlds.base.units.TimeUnit.UNIT_MICROSECONDS;
import static com.swirlds.base.units.TimeUnit.UNIT_NANOSECONDS;
import static org.hiero.consensus.status.monitor.uptime.UptimeData.NO_ROUND;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.hiero.base.CompareTo;
import org.hiero.consensus.main.model.ConsensusEvent;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.EventOrigin;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.ConsensusRound;
import org.hiero.consensus.model.roster.RosterEntryWrapper;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.status.monitor.config.UptimeConfig;

/**
 * Monitors the uptime of nodes in the network.
 */
public class UptimeTracker {

    private final NodeId selfId;
    private final Time time;
    private final UptimeMetrics uptimeMetrics;
    private final Duration degradationThreshold;

    /**
     * The consensus time of the latest self event that was created in the current runtime and reached consensus.
     */
    private final AtomicReference<Instant> lastSelfEventTime = new AtomicReference<>();

    /**
     * The uptime data for all the nodes. It's package-private for testing purposes.
     */
    final UptimeData uptimeData;

    /**
     * Construct a new uptime detector.
     *
     * @param configuration the configuration
     * @param metrics       the metrics
     * @param time          the time source
     * @param selfId        the ID of this node
     */
    public UptimeTracker(
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final NodeId selfId) {
        this.selfId = Objects.requireNonNull(selfId, "selfId must not be null");
        this.time = Objects.requireNonNull(time);
        this.degradationThreshold =
                configuration.getConfigData(UptimeConfig.class).degradationThreshold();
        this.uptimeMetrics = new UptimeMetrics(metrics, this::isSelfDegraded);
        this.uptimeData = new UptimeData();
    }

    /**
     * Look at the events in a round to determine which nodes are up and which nodes are down.
     *
     * <p>Events that did not enter this node in the current runtime are ignored, see
     * {@link #countsTowardUptime(PlatformEvent)}.
     *
     * @param round the round to analyze
     * @return true if a new self event that was created in the current runtime was found in this round
     */
    public boolean trackRound(@NonNull final ConsensusRound round) {

        if (round.isEmpty()) {
            return false;
        }

        final Instant start = time.now();

        final RosterWrapper roster = round.getConsensusRosterWrapper();
        addAndRemoveNodes(uptimeData, roster);
        final Map<NodeId, ConsensusEvent> latestEventByCreator = getLatestEventByCreator(round);
        final boolean newSelfEvent = updateLastSelfEventTime(latestEventByCreator.get(selfId));
        updateUptimeData(roster, uptimeData, latestEventByCreator, round.getRoundNum());
        reportUptime(roster, uptimeData, round.getConsensusTimestamp(), round.getRoundNum());

        final Instant end = time.now();
        final Duration elapsed = Duration.between(start, end);
        uptimeMetrics
                .getUptimeComputationTimeMetric()
                .update(UNIT_NANOSECONDS.convertTo(elapsed.toNanos(), UNIT_MICROSECONDS));
        return newSelfEvent;
    }

    /**
     * Add and remove nodes as necessary. Will only make changes if roster membership in this round is different from
     * the roster in the previous round, or at genesis.
     *
     * @param uptimeData the uptime data
     * @param roster     the active roster
     */
    private void addAndRemoveNodes(@NonNull final UptimeData uptimeData, @NonNull final RosterWrapper roster) {
        final Set<NodeId> trackedNodes = uptimeData.getTrackedNodes();
        for (final NodeId nodeId : roster.nodeIds()) {
            if (!trackedNodes.contains(nodeId)) {
                // node was added
                uptimeMetrics.addMetricsForNode(nodeId);
                uptimeData.addNode(nodeId);
            }
        }
        for (final NodeId nodeId : trackedNodes) {
            if (!roster.contains(nodeId)) {
                // node was removed
                uptimeMetrics.removeMetricsForNode(nodeId);
                uptimeData.removeNode(nodeId);
            }
        }
    }

    /**
     * Check if this node should consider itself to be degraded.
     *
     * @return true if this node should consider itself to be degraded
     */
    public boolean isSelfDegraded() {
        final Instant eventTime = lastSelfEventTime.get();
        if (eventTime == null) {
            // Consider a node to be degraded until it has its first event reach consensus.
            return true;
        }

        final Instant now = time.now();
        final Duration durationSinceLastEvent = Duration.between(eventTime, now);
        return CompareTo.isGreaterThan(durationSinceLastEvent, degradationThreshold);
    }

    /**
     * Find the latest event of each creator in the round. Only events that count towards the uptime of their creator
     * are considered, see {@link #countsTowardUptime(PlatformEvent)}.
     *
     * @param round the round
     * @return the latest event in the round by creator
     */
    @NonNull
    private Map<NodeId, ConsensusEvent> getLatestEventByCreator(@NonNull final ConsensusRound round) {
        final Map<NodeId, ConsensusEvent> latestEventByCreator = new HashMap<>();
        for (final PlatformEvent event : round.getConsensusEvents()) {
            if (countsTowardUptime(event)) {
                latestEventByCreator.put(event.getCreatorId(), event);
            }
        }
        return latestEventByCreator;
    }

    /**
     * Check if an event counts towards the uptime of its creator. Only events that entered this node in the current
     * runtime count:
     * <ul>
     *     <li>{@link EventOrigin#STORAGE}: never counts. An event that was replayed from local storage was already
     *     known before this runtime started, so it says nothing about the current state of the network.</li>
     *     <li>{@link EventOrigin#GOSSIP}: counts for all nodes except this one. A self event that was received via
     *     gossip was created before this runtime started, so it says nothing about whether this node is currently
     *     able to create events that reach consensus.</li>
     *     <li>{@link EventOrigin#RUNTIME}: always counts. Only this node creates events with this origin.</li>
     * </ul>
     *
     * @param event the event to check
     * @return true if the event counts towards the uptime of its creator
     */
    private boolean countsTowardUptime(@NonNull final PlatformEvent event) {
        return switch (event.getOrigin()) {
            case STORAGE -> false;
            case GOSSIP -> !event.getCreatorId().equals(selfId);
            case RUNTIME -> true;
        };
    }

    /**
     * Record the consensus time of the latest self event in a round.
     *
     * @param latestSelfEvent the latest self event in the round, or null if the round contains none
     * @return true if the event is a new self event, i.e. its consensus time differs from the one recorded before
     */
    private boolean updateLastSelfEventTime(@Nullable final ConsensusEvent latestSelfEvent) {
        if (latestSelfEvent == null) {
            return false;
        }
        final Instant consensusTimestamp = latestSelfEvent.getConsensusTimestamp();
        final Instant previousConsensusTimestamp = lastSelfEventTime.getAndSet(consensusTimestamp);
        return !consensusTimestamp.equals(previousConsensusTimestamp);
    }

    /**
     * Update the uptime data based on the events in this round.
     *
     * @param roster                     the active roster
     * @param uptimeData                 the uptime data to be updated
     * @param lastEventsInRoundByCreator the last event in the round by creator
     * @param roundNum                   the round number
     */
    private void updateUptimeData(
            @NonNull final RosterWrapper roster,
            @NonNull final UptimeData uptimeData,
            @NonNull final Map<NodeId, ConsensusEvent> lastEventsInRoundByCreator,
            final long roundNum) {

        for (final NodeId nodeId : roster.nodeIds()) {
            final ConsensusEvent lastEvent = lastEventsInRoundByCreator.get(nodeId);
            if (lastEvent != null) {
                uptimeData.recordLastEvent(lastEvent, roundNum);
            }

            // Temporarily disabled until we properly detect judges in a round
            //            final ConsensusEvent judge = judgesByCreator.get(address.getNodeId());
            //            if (judge != null) {
            //                uptimeData.recordLastJudge((EventImpl) judge);
            //            }
        }
    }

    /**
     * Report the uptime data.
     *
     * @param uptimeData the uptime data
     */
    private void reportUptime(
            @NonNull final RosterWrapper roster,
            @NonNull final UptimeData uptimeData,
            @NonNull final Instant lastRoundEndTime,
            final long currentRound) {

        long nonDegradedConsensusWeight = 0;
        for (final RosterEntryWrapper entry : roster.rosterEntries()) {
            final NodeId id = entry.nodeId();

            final Instant lastConsensusEventTime = uptimeData.getLastEventTime(id);
            if (lastConsensusEventTime != null) {
                final Duration timeSinceLastConsensusEvent = Duration.between(lastConsensusEventTime, lastRoundEndTime);

                if (CompareTo.isLessThanOrEqualTo(timeSinceLastConsensusEvent, degradationThreshold)) {
                    nonDegradedConsensusWeight += entry.weight();
                }
            }

            final long lastEventRound = uptimeData.getLastEventRound(id);
            if (lastEventRound != NO_ROUND) {
                uptimeMetrics.getRoundsSinceLastConsensusEventMetric(id).update(currentRound - lastEventRound);
            }

            // Temporarily disabled until we properly detect judges in a round
            //            final long lastJudgeRound = uptimeData.getLastJudgeRound(id);
            //            if (lastJudgeRound != NO_ROUND) {
            //                uptimeMetrics.getRoundsSinceLastJudgeMetric(id).update(currentRound - lastJudgeRound);
            //            }
        }
        final double fractionOfNetworkAlive = (double) nonDegradedConsensusWeight / roster.totalWeight();
        uptimeMetrics.getHealthyNetworkFraction().update(fractionOfNetworkAlive);
    }
}
