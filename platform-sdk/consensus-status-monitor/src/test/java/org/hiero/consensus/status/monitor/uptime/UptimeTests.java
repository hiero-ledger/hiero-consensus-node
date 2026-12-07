// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.status.monitor.uptime;

import static org.hiero.base.utility.test.fixtures.RandomUtils.getRandomPrintSeed;
import static org.hiero.consensus.model.PbjConverters.toPbjTimestamp;
import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory.addRandomRosterEntryToRoster;
import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory.dropRosterEntryFromRoster;
import static org.hiero.consensus.status.monitor.uptime.UptimeData.NO_ROUND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hedera.hapi.platform.state.ConsensusSnapshot;
import com.swirlds.base.test.fixtures.time.FakeTime;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.ConsensusEvent;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.EventOrigin;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.ConsensusRound;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.test.fixtures.event.TestingEventBuilder;
import org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@DisplayName("Uptime Tests")
class UptimeTests {

    private static List<PlatformEvent> generateEvents(
            @NonNull final Random random,
            @NonNull final FakeTime time,
            @NonNull final Duration roundDuration,
            @NonNull final RosterWrapper roster,
            final int count,
            @NonNull Set<NodeId> noEvents,
            @NonNull Set<NodeId> noJudges) {
        return generateEvents(random, time, roundDuration, roster, count, noEvents, noJudges, EventOrigin.GOSSIP);
    }

    private static List<PlatformEvent> generateEvents(
            @NonNull final Random random,
            @NonNull final FakeTime time,
            @NonNull final Duration roundDuration,
            @NonNull final RosterWrapper roster,
            final int count,
            @NonNull final Set<NodeId> noEvents,
            @NonNull final Set<NodeId> noJudges,
            @NonNull final EventOrigin origin) {

        final List<PlatformEvent> events = new ArrayList<>(count);
        final Set<NodeId> firstEventCreated = new HashSet<>();
        final int size = roster.size();
        while (events.size() < count) {

            final NodeId nodeId = roster.nodeIdAtIndex(random.nextInt(size));
            if (noEvents.contains(nodeId)) {
                continue;
            }
            final PlatformEvent platformEvent = new TestingEventBuilder(random)
                    .setCreatorId(nodeId)
                    .setConsensusTimestamp(time.now())
                    .setOrigin(origin)
                    .build();

            if (!noJudges.contains(nodeId) && firstEventCreated.add(nodeId)) {
                // event.setFamous(true);
                // event.setJudgeTrue();
                firstEventCreated.add(nodeId);
            }
            time.tick(roundDuration.dividedBy(count));

            events.add(platformEvent);
        }

        return events;
    }

    private static ConsensusRound mockRound(
            @NonNull final List<PlatformEvent> events, @NonNull final RosterWrapper roster, final long roundNum) {
        final ConsensusSnapshot snapshot = mock(ConsensusSnapshot.class);
        final ConsensusRound round =
                new ConsensusRound(roster, events, mock(EventWindow.class), snapshot, false, Instant.now());
        final Instant consensusTimestamp = events.get(events.size() - 1).getConsensusTimestamp();
        when(snapshot.consensusTimestamp()).thenReturn(toPbjTimestamp(consensusTimestamp));
        when(snapshot.round()).thenReturn(roundNum);
        when(round.getRoundNum()).thenReturn(roundNum);
        return round;
    }

    @Test
    @DisplayName("Round Scan Test")
    void roundScanTest() {
        final Random random = getRandomPrintSeed();

        final FakeTime time = new FakeTime();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final RosterWrapper roster = RosterWrapperFactory.randomRoster(random, 10);
        final NodeId selfId = roster.nodeIdAtIndex(0);

        final UptimeTracker uptimeTracker = new UptimeTracker(configuration, new NoOpMetrics(), time, selfId);
        final UptimeData uptimeData = uptimeTracker.uptimeData;

        // First, simulate a round starting at genesis
        final int eventCount = 100;
        final Set<NodeId> noFirstRoundEvents = Set.of(roster.nodeIdAtIndex(0), roster.nodeIdAtIndex(1));
        final Set<NodeId> noFirstRoundJudges = Set.of(roster.nodeIdAtIndex(8), roster.nodeIdAtIndex(9));
        final List<PlatformEvent> firstRoundEvents = generateEvents(
                random, time, Duration.ofSeconds(1), roster, eventCount, noFirstRoundEvents, noFirstRoundJudges);

        final ConsensusRound roundOne = mockRound(firstRoundEvents, roster, 1);
        uptimeTracker.trackRound(roundOne);

        roster.rosterEntries().forEach(entry -> {
            final NodeId nodeId = entry.nodeId();
            ConsensusEvent judge = null;
            ConsensusEvent lastEvent = null;

            for (final ConsensusEvent event : firstRoundEvents) {
                if (!Objects.equals(event.getCreatorId(), nodeId)) {
                    continue;
                }
                if (judge == null && !noFirstRoundJudges.contains(nodeId)) {
                    judge = event;
                }
                lastEvent = event;
            }

            // Temporarily disabled until we properly detect judges in a round
            //            if (judge != null) {
            //                assertEquals(1, genesisUptimeData.getLastJudgeRound(nodeId));
            //                assertEquals(judge.getConsensusTimestamp(),
            // genesisUptimeData.getLastJudgeTime(nodeId));
            //            } else {

            assertEquals(NO_ROUND, uptimeData.getLastJudgeRound(nodeId));
            assertNull(uptimeData.getLastJudgeTime(nodeId));
            //            }

            if (lastEvent != null) {
                assertEquals(1, uptimeData.getLastEventRound(nodeId));
                assertEquals(lastEvent.getConsensusTimestamp(), uptimeData.getLastEventTime(nodeId));
            } else {
                assertEquals(NO_ROUND, uptimeData.getLastEventRound(nodeId));
                assertNull(uptimeData.getLastEventTime(nodeId));
            }
        });

        final Set<NodeId> noSecondRoundEvents = Set.of(roster.nodeIdAtIndex(0), roster.nodeIdAtIndex(2));
        final Set<NodeId> noSecondRoundJudges = Set.of(roster.nodeIdAtIndex(7), roster.nodeIdAtIndex(9));
        final List<PlatformEvent> secondRoundEvents = generateEvents(
                random, time, Duration.ofSeconds(1), roster, eventCount, noSecondRoundEvents, noSecondRoundJudges);

        final ConsensusRound roundTwo = mockRound(secondRoundEvents, roster, 2);
        uptimeTracker.trackRound(roundTwo);

        roster.rosterEntries().forEach(entry -> {
            final NodeId nodeId = entry.nodeId();
            ConsensusEvent judge = null;
            ConsensusEvent lastEvent = null;

            for (final ConsensusEvent event : secondRoundEvents) {
                if (!Objects.equals(event.getCreatorId(), nodeId)) {
                    continue;
                }
                if (judge == null && !noSecondRoundJudges.contains(nodeId)) {
                    judge = event;
                }
                lastEvent = event;
            }

            // Temporarily disabled until we properly detect judges in a round
            assertEquals(NO_ROUND, uptimeData.getLastJudgeRound(nodeId));
            assertNull(uptimeData.getLastJudgeTime(nodeId));
            //            if (judge != null) {
            //                assertEquals(2, nextRoundUptimeData.getLastJudgeRound(nodeId));
            //                assertEquals(judge.getConsensusTimestamp(),
            // nextRoundUptimeData.getLastJudgeTime(nodeId));
            //            } else {
            //                assertEquals(
            //                        genesisUptimeData.getLastJudgeRound(nodeId),
            //                        nextRoundUptimeData.getLastJudgeRound(nodeId));
            //                assertEquals(
            //                        genesisUptimeData.getLastJudgeTime(nodeId),
            //                        nextRoundUptimeData.getLastJudgeTime(nodeId));
            //            }

            if (lastEvent != null) {
                assertEquals(2, uptimeData.getLastEventRound(nodeId));
                assertEquals(lastEvent.getConsensusTimestamp(), uptimeData.getLastEventTime(nodeId));
            }
        });
    }

    @Test
    @DisplayName("Round Scan Changing Address Book Test")
    void roundScanChangingRosterTest() {
        final Random random = getRandomPrintSeed();

        final FakeTime time = new FakeTime();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final RosterWrapper roster = RosterWrapperFactory.randomRoster(random, 10);
        final NodeId selfId = roster.nodeIdAtIndex(0);

        final UptimeTracker uptimeTracker = new UptimeTracker(configuration, new NoOpMetrics(), time, selfId);
        final UptimeData uptimeData = uptimeTracker.uptimeData;
        // First, simulate a round starting at genesis
        final int eventCount = 100;
        final Set<NodeId> noFirstRoundEvents = Set.of(roster.nodeIdAtIndex(0), roster.nodeIdAtIndex(1));
        final Set<NodeId> noFirstRoundJudges = Set.of(roster.nodeIdAtIndex(8), roster.nodeIdAtIndex(9));
        final List<PlatformEvent> firstRoundEvents = generateEvents(
                random, time, Duration.ofSeconds(1), roster, eventCount, noFirstRoundEvents, noFirstRoundJudges);

        roster.rosterEntries().forEach(entry -> {
            final NodeId nodeId = entry.nodeId();
            assertNull(uptimeData.getLastEventTime(nodeId));
            assertNull(uptimeData.getLastJudgeTime(nodeId));
            assertEquals(NO_ROUND, uptimeData.getLastEventRound(nodeId));
            assertEquals(NO_ROUND, uptimeData.getLastJudgeRound(nodeId));
        });

        final ConsensusRound roundOne = mockRound(firstRoundEvents, roster, 1);
        uptimeTracker.trackRound(roundOne);

        roster.rosterEntries().forEach(entry -> {
            final NodeId nodeId = entry.nodeId();
            ConsensusEvent judge = null;
            ConsensusEvent lastEvent = null;

            for (final ConsensusEvent event : firstRoundEvents) {
                if (!Objects.equals(event.getCreatorId(), nodeId)) {
                    continue;
                }
                if (judge == null && !noFirstRoundJudges.contains(nodeId)) {
                    judge = event;
                }
                lastEvent = event;
            }

            // Temporarily disabled until we properly detect judges in a round
            //            if (judge != null) {
            //                assertEquals(1, genesisUptimeData.getLastJudgeRound(nodeId));
            //                assertEquals(judge.getConsensusTimestamp(),
            // genesisUptimeData.getLastJudgeTime(nodeId));
            //            } else {
            assertEquals(NO_ROUND, uptimeData.getLastJudgeRound(nodeId));
            assertNull(uptimeData.getLastJudgeTime(nodeId));
            //            }

            if (lastEvent != null) {
                assertEquals(1, uptimeData.getLastEventRound(nodeId));
                assertEquals(lastEvent.getConsensusTimestamp(), uptimeData.getLastEventTime(nodeId));
            } else {
                assertEquals(NO_ROUND, uptimeData.getLastEventRound(nodeId));
                assertNull(uptimeData.getLastEventTime(nodeId));
            }
        });

        // Simulate a following round with a different address book
        final NodeId nodeToRemove = roster.nodeIdAtIndex(0);
        final RosterWrapper intermediateRoster = dropRosterEntryFromRoster(roster, nodeToRemove);
        final RosterWrapper newRoster = addRandomRosterEntryToRoster(intermediateRoster, NodeId.of(12345L), random);
        final Set<NodeId> noSecondRoundEvents = Set.of();
        final Set<NodeId> noSecondRoundJudges = Set.of();
        final List<PlatformEvent> secondRoundEvents = generateEvents(
                random, time, Duration.ofSeconds(1), newRoster, eventCount, noSecondRoundEvents, noSecondRoundJudges);

        final ConsensusRound roundTwo = mockRound(secondRoundEvents, newRoster, 2);

        uptimeTracker.trackRound(roundTwo);

        newRoster.rosterEntries().forEach(entry -> {
            final NodeId nodeId = entry.nodeId();
            ConsensusEvent judge = null;
            ConsensusEvent lastEvent = null;

            for (final ConsensusEvent event : secondRoundEvents) {
                if (!Objects.equals(event.getCreatorId(), nodeId)) {
                    continue;
                }
                if (judge == null) {
                    judge = event;
                }
                lastEvent = event;
            }

            // Temporarily disabled until we properly detect judges in a round
            assertEquals(NO_ROUND, uptimeData.getLastJudgeRound(nodeId));
            assertNull(uptimeData.getLastJudgeTime(nodeId));
            //            if (judge != null) {
            //                assertEquals(2, nextRoundUptimeData.getLastJudgeRound(nodeId));
            //                assertEquals(judge.getConsensusTimestamp(),
            // nextRoundUptimeData.getLastJudgeTime(nodeId));
            //            }

            if (lastEvent != null) {
                assertEquals(2, uptimeData.getLastEventRound(nodeId));
                assertEquals(lastEvent.getConsensusTimestamp(), uptimeData.getLastEventTime(nodeId));
            }
        });

        final NodeId nodeIdToRemove = nodeToRemove;
        assertNull(uptimeData.getLastJudgeTime(nodeIdToRemove));
        assertNull(uptimeData.getLastEventTime(nodeIdToRemove));
        assertEquals(NO_ROUND, uptimeData.getLastJudgeRound(nodeIdToRemove));
        assertEquals(NO_ROUND, uptimeData.getLastEventRound(nodeIdToRemove));
    }

    @Test
    @DisplayName("Degraded Test")
    void degradedTest() {
        final Random random = getRandomPrintSeed();

        final FakeTime time = new FakeTime();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final RosterWrapper roster = RosterWrapperFactory.randomRoster(random, 3);
        final NodeId selfId = roster.nodeIdAtIndex(0);

        final UptimeTracker uptimeTracker = new UptimeTracker(configuration, new NoOpMetrics(), time, selfId);
        final UptimeData uptimeData = uptimeTracker.uptimeData;

        // First, simulate a round starting at genesis. Only self events that were created in the current runtime count
        // towards the degraded status.
        final int eventCount = 100;
        final List<PlatformEvent> firstRoundEvents = generateEvents(
                random, time, Duration.ofSeconds(1), roster, eventCount, Set.of(), Set.of(), EventOrigin.RUNTIME);

        roster.rosterEntries().forEach(entry -> {
            final NodeId nodeId = entry.nodeId();
            assertNull(uptimeData.getLastEventTime(nodeId));
            assertNull(uptimeData.getLastJudgeTime(nodeId));
            assertEquals(NO_ROUND, uptimeData.getLastEventRound(nodeId));
            assertEquals(NO_ROUND, uptimeData.getLastJudgeRound(nodeId));
        });

        final ConsensusRound roundOne = mockRound(firstRoundEvents, roster, 1);
        uptimeTracker.trackRound(roundOne);

        // Simulate a following round, but allow a long time to pass
        time.tick(Duration.ofSeconds(30));

        final Set<NodeId> noSecondRoundEvents = Set.of(roster.nodeIdAtIndex(0));
        final List<PlatformEvent> secondRoundEvents =
                generateEvents(random, time, Duration.ofSeconds(1), roster, eventCount, noSecondRoundEvents, Set.of());

        final ConsensusRound roundTwo = mockRound(secondRoundEvents, roster, 2);
        uptimeTracker.trackRound(roundTwo);

        assertTrue(uptimeTracker.isSelfDegraded());

        // Once one of the node's events reaches consensus again, it should no longer be degraded

        final List<PlatformEvent> thirdRoundEvents = generateEvents(
                random, time, Duration.ofSeconds(1), roster, eventCount, Set.of(), Set.of(), EventOrigin.RUNTIME);

        final ConsensusRound roundThree = mockRound(thirdRoundEvents, roster, 3);
        uptimeTracker.trackRound(roundThree);

        assertFalse(uptimeTracker.isSelfDegraded());
    }

    @Test
    @DisplayName("trackRound returns false when the round has no self event")
    void noSelfEventInRound() {
        final Random random = getRandomPrintSeed();
        final FakeTime time = new FakeTime();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(random, 4);
        final NodeId selfId = roster.nodeIdAtIndex(0);
        final UptimeTracker tracker = new UptimeTracker(configuration, new NoOpMetrics(), time, selfId);

        final List<PlatformEvent> events =
                generateEvents(random, time, Duration.ofSeconds(1), roster, 20, Set.of(selfId), Set.of());

        assertFalse(tracker.trackRound(mockRound(events, roster, 1)));
    }

    @ParameterizedTest
    @EnumSource(
            value = EventOrigin.class,
            names = {"STORAGE", "GOSSIP"})
    @DisplayName("trackRound ignores self events that were not created in the current runtime")
    void selfEventNotCreatedInCurrentRuntimeIsIgnored(@NonNull final EventOrigin origin) {
        final Random random = getRandomPrintSeed();
        final FakeTime time = new FakeTime();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(random, 4);
        final NodeId selfId = roster.nodeIdAtIndex(0);
        final UptimeTracker tracker = new UptimeTracker(configuration, new NoOpMetrics(), time, selfId);
        final UptimeData uptimeData = tracker.uptimeData;

        // Events of the other nodes, received via gossip, plus one explicitly added self event, so the round is
        // guaranteed to contain a self event (no reliance on random).
        final List<PlatformEvent> events = new ArrayList<>(generateEvents(
                random, time, Duration.ofSeconds(1), roster, 20, Set.of(selfId), Set.of(), EventOrigin.GOSSIP));
        events.add(new TestingEventBuilder(random)
                .setCreatorId(selfId)
                .setConsensusTimestamp(time.now())
                .setOrigin(origin)
                .build());

        assertFalse(tracker.trackRound(mockRound(events, roster, 1)));

        // the self event is ignored
        assertNull(uptimeData.getLastEventTime(selfId));
        assertEquals(NO_ROUND, uptimeData.getLastEventRound(selfId));
        assertTrue(tracker.isSelfDegraded());

        // the gossiped events of the other nodes are tracked
        final NodeId otherId = events.getFirst().getCreatorId();
        assertEquals(1, uptimeData.getLastEventRound(otherId));
    }

    @Test
    @DisplayName("trackRound ignores the events of all nodes that were replayed from local storage")
    void replayedEventsAreIgnored() {
        final Random random = getRandomPrintSeed();
        final FakeTime time = new FakeTime();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(random, 4);
        final NodeId selfId = roster.nodeIdAtIndex(0);
        final NodeId otherId = roster.nodeIdAtIndex(1);
        final UptimeTracker tracker = new UptimeTracker(configuration, new NoOpMetrics(), time, selfId);
        final UptimeData uptimeData = tracker.uptimeData;

        // A round that reached consensus with replayed events only
        final List<PlatformEvent> replayedEvents = generateEvents(
                random, time, Duration.ofSeconds(1), roster, 20, Set.of(), Set.of(), EventOrigin.STORAGE);

        assertFalse(tracker.trackRound(mockRound(replayedEvents, roster, 1)));

        roster.nodeIds().forEach(nodeId -> {
            assertNull(uptimeData.getLastEventTime(nodeId));
            assertEquals(NO_ROUND, uptimeData.getLastEventRound(nodeId));
        });

        // A node is tracked once one of its events that was received via gossip reaches consensus. A replayed event
        // of the same node later in the round does not replace it.
        final PlatformEvent gossipedEvent = new TestingEventBuilder(random)
                .setCreatorId(otherId)
                .setConsensusTimestamp(time.now())
                .setOrigin(EventOrigin.GOSSIP)
                .build();
        time.tick(Duration.ofMillis(10));
        final PlatformEvent replayedEvent = new TestingEventBuilder(random)
                .setCreatorId(otherId)
                .setConsensusTimestamp(time.now())
                .setOrigin(EventOrigin.STORAGE)
                .build();

        assertFalse(tracker.trackRound(mockRound(List.of(gossipedEvent, replayedEvent), roster, 2)));

        assertEquals(gossipedEvent.getConsensusTimestamp(), uptimeData.getLastEventTime(otherId));
        assertEquals(2, uptimeData.getLastEventRound(otherId));
        roster.nodeIds().stream().filter(nodeId -> !nodeId.equals(otherId)).forEach(nodeId -> {
            assertNull(uptimeData.getLastEventTime(nodeId));
            assertEquals(NO_ROUND, uptimeData.getLastEventRound(nodeId));
        });
    }

    @Test
    @DisplayName("trackRound returns true when a self event created in the current runtime reaches consensus")
    void selfEventCreatedInCurrentRuntimeIsTracked() {
        final Random random = getRandomPrintSeed();
        final FakeTime time = new FakeTime();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(random, 4);
        final NodeId selfId = roster.nodeIdAtIndex(0);
        final UptimeTracker tracker = new UptimeTracker(configuration, new NoOpMetrics(), time, selfId);
        final UptimeData uptimeData = tracker.uptimeData;

        // A round of replayed events, which may include self events, followed by one self event that was created in
        // the current runtime
        final List<PlatformEvent> events = new ArrayList<>(generateEvents(
                random, time, Duration.ofSeconds(1), roster, 10, Set.of(), Set.of(), EventOrigin.STORAGE));
        final PlatformEvent runtimeSelfEvent = new TestingEventBuilder(random)
                .setCreatorId(selfId)
                .setConsensusTimestamp(time.now())
                .setOrigin(EventOrigin.RUNTIME)
                .build();
        events.add(runtimeSelfEvent);

        assertTrue(tracker.trackRound(mockRound(events, roster, 1)));

        assertEquals(runtimeSelfEvent.getConsensusTimestamp(), uptimeData.getLastEventTime(selfId));
        assertEquals(1, uptimeData.getLastEventRound(selfId));
        assertFalse(tracker.isSelfDegraded());
    }
}
