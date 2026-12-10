// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.reconnect.impl;

import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;
import static org.hiero.consensus.model.status.PlatformStatus.ACTIVE;
import static org.hiero.consensus.model.status.PlatformStatus.CHECKING;
import static org.hiero.consensus.state.signed.ReservedSignedState.createNullReservation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.hiero.base.ValueReference;
import org.hiero.base.concurrent.BlockingResourceProvider;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.gossip.ReservedSignedStateResult;
import org.hiero.consensus.gossip.impl.network.Connection;
import org.hiero.consensus.gossip.impl.network.protocol.PeerProtocol;
import org.hiero.consensus.gossip.impl.network.protocol.Protocol;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.monitoring.FallenBehindMonitor;
import org.hiero.consensus.reconnect.config.ReconnectConfig;
import org.hiero.consensus.reconnect.config.ReconnectConfig_;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.test.fixtures.RandomSignedStateGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 */
class ReconnectStatePeerProtocolTests {
    private static final NodeId PEER_ID = NodeId.of(1L);

    private ReconnectStateTeacherThrottle teacherThrottle;
    private ReconnectMetrics reconnectMetrics;
    private BlockingResourceProvider<ReservedSignedStateResult> reservedSignedStateResultPromise;

    private static Stream<Arguments> initiateParams() {
        return Stream.of(
                Arguments.of(new InitiateParams(
                        true, true, true, "Permit acquired and peer is a reconnect neighbor, initiate")),
                Arguments.of(new InitiateParams(false, true, false, "Permit not acquired, do not initiate")),
                Arguments.of(
                        new InitiateParams(true, false, false, "Peer is not a reconnect neighbor, do not initiate")),
                Arguments.of(new InitiateParams(
                        false,
                        false,
                        false,
                        "Permit not acquired and peer is not a reconnect neighbor, do not initiate")));
    }

    private record InitiateParams(
            boolean getsPermit, boolean isReconnectNeighbor, boolean shouldInitiate, String desc) {
        @Override
        public String toString() {
            return desc;
        }
    }

    private static Stream<Arguments> acceptParams() {
        final List<Arguments> arguments = new ArrayList<>();

        for (final boolean teacherIsThrottled : List.of(true, false)) {
            for (final boolean selfIsBehind : List.of(true, false)) {
                for (final boolean teacherHasValidState : List.of(true, false)) {
                    arguments.add(
                            Arguments.of(new AcceptParams(teacherIsThrottled, selfIsBehind, teacherHasValidState)));
                }
            }
        }

        return arguments.stream();
    }

    private record AcceptParams(boolean teacherIsThrottled, boolean selfIsBehind, boolean teacherHasValidState) {

        public boolean shouldAccept() {
            return !teacherIsThrottled && !selfIsBehind && teacherHasValidState;
        }

        @Override
        public String toString() {
            return (teacherIsThrottled ? "throttled teacher" : "un-throttled teacher") + ", "
                    + (selfIsBehind ? "teacher is behind" : "teacher not behind")
                    + ", " + (teacherHasValidState ? "teacher has valid state" : "teacher has no valid state");
        }
    }

    @BeforeEach
    void setup() {
        reservedSignedStateResultPromise = mock(BlockingResourceProvider.class);
        when(reservedSignedStateResultPromise.tryBlockProvidePermit()).thenReturn(true);

        teacherThrottle = mock(ReconnectStateTeacherThrottle.class);
        when(teacherThrottle.initiateReconnect(any())).thenReturn(true);

        var nopMetrics = new NoOpMetrics();
        reconnectMetrics = mock(ReconnectMetrics.class);

        when(reconnectMetrics.getMetrics()).thenReturn(nopMetrics);
    }

    @AfterEach
    void tearDown() {
        RandomSignedStateGenerator.releaseAllBuiltSignedStates();
    }

    @DisplayName("Test the conditions under which the protocol should and should not be initiated")
    @ParameterizedTest
    @MethodSource("initiateParams")
    void shouldInitiateTest(final InitiateParams params) {
        when(reservedSignedStateResultPromise.acquireProvidePermit()).thenReturn(params.getsPermit);

        final List<NodeId> neighborsForReconnect = LongStream.range(0L, 10L)
                .filter(id -> id != PEER_ID.id() || params.isReconnectNeighbor)
                .mapToObj(NodeId::of)
                .toList();

        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        when(fallenBehindManager.hasFallenBehind()).thenReturn(true);
        when(fallenBehindManager.isBehindPeer(any()))
                .thenAnswer(a -> neighborsForReconnect.contains(a.getArgument(0, NodeId.class)));

        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                configuration,
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                mock(ReconnectStateTeacherThrottle.class),
                () -> null,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(ACTIVE);

        assertEquals(
                params.shouldInitiate,
                reconnectProtocol.createPeerInstance(PEER_ID).shouldInitiate(),
                "unexpected initiation result");
    }

    private static Stream<Arguments> stateSnapshotParams() {
        return Stream.of(
                Arguments.of(null, true),
                Arguments.of(Duration.ofSeconds(30), false),
                // past the warning threshold, the learner still waits
                Arguments.of(Duration.ofMinutes(5), false),
                Arguments.of(Duration.ofHours(1), false));
    }

    @DisplayName("A reconnect as the learner waits for as long as a state snapshot copy is open")
    @ParameterizedTest(name = "snapshot copy open for {0}, initiate: {1}")
    @MethodSource("stateSnapshotParams")
    void learnerWaitsForStateSnapshot(final Duration snapshotCopyOpen, final boolean shouldInitiate) {
        when(reservedSignedStateResultPromise.acquireProvidePermit()).thenReturn(true);

        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        when(fallenBehindManager.hasFallenBehind()).thenReturn(true);
        when(fallenBehindManager.isBehindPeer(any())).thenReturn(true);

        final VirtualMap root = mock(VirtualMap.class);
        when(root.snapshotCopyOpenDuration()).thenReturn(snapshotCopyOpen);
        final VirtualMapState state = mock(VirtualMapState.class);
        when(state.getRoot()).thenReturn(root);
        final StateLifecycleManager stateLifecycleManager = mock(StateLifecycleManager.class);
        when(stateLifecycleManager.getMutableState()).thenReturn(state);

        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                configuration,
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                mock(ReconnectStateTeacherThrottle.class),
                () -> null,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                reservedSignedStateResultPromise,
                stateLifecycleManager);
        reconnectProtocol.updatePlatformStatus(ACTIVE);

        assertEquals(
                shouldInitiate,
                reconnectProtocol.createPeerInstance(PEER_ID).shouldInitiate(),
                "unexpected initiation result");
        // A delayed reconnect must not hold the permit, or no other peer could start the reconnect later
        verify(reservedSignedStateResultPromise, times(shouldInitiate ? 1 : 0)).acquireProvidePermit();
    }

    @DisplayName("Test the conditions under which the protocol should accept protocol initiation")
    @ParameterizedTest
    @MethodSource("acceptParams")
    void testShouldAccept(final AcceptParams params) {
        final ReconnectStateTeacherThrottle teacherThrottle = mock(ReconnectStateTeacherThrottle.class);
        when(teacherThrottle.initiateReconnect(any())).thenReturn(!params.teacherIsThrottled);

        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        when(fallenBehindManager.hasFallenBehind()).thenReturn(params.selfIsBehind);

        final SignedState signedState;
        if (params.teacherHasValidState) {
            signedState = spy(new RandomSignedStateGenerator().build());
            when(signedState.isComplete()).thenReturn(true);
        } else {
            signedState = null;
        }

        final ReservedSignedState reservedSignedState =
                signedState == null ? createNullReservation() : signedState.reserve("test");

        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                configuration,
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                teacherThrottle,
                () -> reservedSignedState,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(ACTIVE);
        assertEquals(
                params.shouldAccept(),
                reconnectProtocol.createPeerInstance(PEER_ID).shouldAccept(),
                "unexpected protocol acceptance");
    }

    @DisplayName("Tests if teacher throttle gets released")
    @Test
    void testTeacherThrottleReleased() {
        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        final Configuration config = new TestConfigBuilder()
                // we don't want the time based throttle to interfere
                .withValue(ReconnectConfig_.MINIMUM_TIME_BETWEEN_RECONNECTS, "0s")
                .getOrCreateConfig();
        final ReconnectStateTeacherThrottle reconnectThrottle =
                new ReconnectStateTeacherThrottle(config.getConfigData(ReconnectConfig.class), Time.getCurrent());

        final NodeId node1 = NodeId.of(1L);
        final NodeId node2 = NodeId.of(2L);

        final ReconnectStatePeerProtocol peer1 = new ReconnectStatePeerProtocol(
                config,
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                node1,
                reconnectThrottle,
                () -> null,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                () -> ACTIVE,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class),
                new AtomicLong(-1));
        final SignedState signedState = spy(new RandomSignedStateGenerator().build());
        when(signedState.isComplete()).thenReturn(true);
        final VirtualMapState state = mock(VirtualMapState.class);
        when(signedState.getState()).thenReturn(state);

        final ReservedSignedState reservedSignedState = signedState.reserve("test");

        final ReconnectStatePeerProtocol peer2 = new ReconnectStatePeerProtocol(
                config,
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                node2,
                reconnectThrottle,
                () -> reservedSignedState,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                () -> ACTIVE,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class),
                new AtomicLong(-1));

        // pretend we have fallen behind
        when(fallenBehindManager.hasFallenBehind()).thenReturn(true);
        assertFalse(peer1.shouldAccept(), "we should not accept because we have fallen behind");
        assertFalse(peer2.shouldAccept(), "we should not accept because we have fallen behind");

        // now we have not fallen behind
        when(fallenBehindManager.hasFallenBehind()).thenReturn(false);
        assertTrue(peer2.shouldAccept(), "we should accept because we have not fallen behind");
    }

    @DisplayName("Tests if the reconnect learner permit gets released")
    @Test
    void testPermitReleased() {
        Thread t = null;
        try {
            final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
            when(fallenBehindManager.isBehindPeer(any())).thenReturn(false);
            BlockingResourceProvider<ReservedSignedStateResult> reservedSignedStateResultPromise =
                    new BlockingResourceProvider<>();

            final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                    new TestConfigBuilder().getOrCreateConfig(),
                    new NoOpMetrics(),
                    Time.getCurrent(),
                    getStaticThreadManager(),
                    mock(ReconnectStateTeacherThrottle.class),
                    () -> null,
                    Duration.of(100, ChronoUnit.MILLIS),
                    reconnectMetrics,
                    fallenBehindManager,
                    reservedSignedStateResultPromise,
                    mock(StateLifecycleManager.class));
            reconnectProtocol.updatePlatformStatus(ACTIVE);
            assertFalse(
                    reservedSignedStateResultPromise.acquireProvidePermit(),
                    "the while loop should have acquired the permit, so it should not be available");

            t = new Thread(() -> {
                try {
                    reservedSignedStateResultPromise.waitForResource();
                } catch (InterruptedException ie) {

                }
            });
            t.start();

            Thread.sleep(500);
            assertFalse(
                    reconnectProtocol.createPeerInstance(PEER_ID).shouldInitiate(),
                    "we expect that a reconnect should not be initiated because of FallenBehindMonitor");
            assertTrue(
                    reservedSignedStateResultPromise.acquireProvidePermit(),
                    "a permit should still be available for other peers");

        } catch (InterruptedException e) {
            fail();
        } finally {
            if (t != null) t.interrupt();
        }
    }

    @Test
    @DisplayName("Aborted Learner")
    void abortedLearner() {
        when(reservedSignedStateResultPromise.acquireProvidePermit()).thenReturn(true);
        final ValueReference<Boolean> permitCancelled = new ValueReference<>(false);
        doAnswer(invocation -> {
                    assertFalse(permitCancelled.getValue(), "permit should only be cancelled once");
                    permitCancelled.setValue(true);
                    return null;
                })
                .when(reservedSignedStateResultPromise)
                .releaseProvidePermit();

        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        when(fallenBehindManager.hasFallenBehind()).thenReturn(true);
        when(fallenBehindManager.isBehindPeer(any())).thenReturn(true);

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                new TestConfigBuilder().getOrCreateConfig(),
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                mock(ReconnectStateTeacherThrottle.class),
                () -> mock(ReservedSignedState.class),
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(ACTIVE);
        final PeerProtocol peerProtocol = reconnectProtocol.createPeerInstance(NodeId.of(0));
        assertTrue(peerProtocol.shouldInitiate());
        peerProtocol.initiateFailed();

        assertTrue(permitCancelled.getValue(), "permit should have been cancelled");
    }

    @Test
    @DisplayName("Aborted Teacher")
    void abortedTeacher() {
        final ReconnectStateTeacherThrottle reconnectThrottle = mock(ReconnectStateTeacherThrottle.class);
        when(reconnectThrottle.initiateReconnect(any())).thenReturn(true);
        final ValueReference<Boolean> throttleReleased = new ValueReference<>(false);
        doAnswer(invocation -> {
                    assertFalse(throttleReleased.getValue(), "throttle should not be released twice");
                    throttleReleased.setValue(true);
                    return null;
                })
                .when(reconnectThrottle)
                .reconnectAttemptFinished();

        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        when(fallenBehindManager.hasFallenBehind()).thenReturn(false);

        final SignedState signedState = spy(new RandomSignedStateGenerator().build());
        when(signedState.isComplete()).thenReturn(true);

        final ReservedSignedState reservedSignedState = signedState.reserve("test");

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                new TestConfigBuilder().getOrCreateConfig(),
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                reconnectThrottle,
                () -> reservedSignedState,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(ACTIVE);
        final PeerProtocol peerProtocol = reconnectProtocol.createPeerInstance(NodeId.of(0));
        assertTrue(peerProtocol.shouldAccept());
        peerProtocol.acceptFailed();

        assertTrue(throttleReleased.getValue(), "throttle should be released");
        assertEquals(-1, signedState.getReservationCount(), "state should be released");
    }

    @Test
    @DisplayName("Teacher Has No Signed State")
    void teacherHasNoSignedState() {
        final ReconnectStateTeacherThrottle reconnectThrottle = mock(ReconnectStateTeacherThrottle.class);
        doAnswer(invocation -> {
                    fail("throttle should not be engaged if there is not available state");
                    return null;
                })
                .when(reconnectThrottle)
                .initiateReconnect(any());

        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        when(fallenBehindManager.hasFallenBehind()).thenReturn(false);

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                new TestConfigBuilder().getOrCreateConfig(),
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                reconnectThrottle,
                ReservedSignedState::createNullReservation,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(ACTIVE);
        final PeerProtocol peerProtocol = reconnectProtocol.createPeerInstance(NodeId.of(0));
        assertFalse(peerProtocol.shouldAccept());
    }

    @Test
    @DisplayName("Teacher doesn't have a status of ACTIVE")
    void teacherNotActive() {
        final FallenBehindMonitor fallenBehindManager = mock(FallenBehindMonitor.class);
        when(fallenBehindManager.hasFallenBehind()).thenReturn(false);

        final SignedState signedState = spy(new RandomSignedStateGenerator().build());
        when(signedState.isComplete()).thenReturn(true);

        final ReservedSignedState reservedSignedState = signedState.reserve("test");

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                new TestConfigBuilder().getOrCreateConfig(),
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                teacherThrottle,
                () -> reservedSignedState,
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                fallenBehindManager,
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(CHECKING);
        final PeerProtocol peerProtocol = reconnectProtocol.createPeerInstance(NodeId.of(0));
        assertFalse(peerProtocol.shouldAccept());
    }

    @Test
    @DisplayName("Teacher holds the learner permit while teaching")
    void teacherHoldsLearnerPermit() {
        final SignedState signedState = spy(new RandomSignedStateGenerator().build());
        when(signedState.isComplete()).thenReturn(true);
        signedState.reserve("test");

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                new TestConfigBuilder().getOrCreateConfig(),
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                teacherThrottle,
                () -> signedState.reserve("test"),
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                mock(FallenBehindMonitor.class),
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(ACTIVE);
        final PeerProtocol peerProtocol = reconnectProtocol.createPeerInstance(NodeId.of(0));
        assertTrue(peerProtocol.shouldAccept());

        verify(reservedSignedStateResultPromise, times(1)).tryBlockProvidePermit();
        verify(reservedSignedStateResultPromise, times(0)).releaseProvidePermit();

        peerProtocol.acceptFailed();

        verify(reservedSignedStateResultPromise, times(1)).tryBlockProvidePermit();
        verify(reservedSignedStateResultPromise, times(1)).releaseProvidePermit();

        assertTrue(peerProtocol.shouldAccept());

        verify(reservedSignedStateResultPromise, times(2)).tryBlockProvidePermit();
        verify(reservedSignedStateResultPromise, times(1)).releaseProvidePermit();

        assertThrows(Exception.class, () -> peerProtocol.runProtocol(mock(Connection.class)));

        verify(reservedSignedStateResultPromise, times(2)).tryBlockProvidePermit();
        verify(reservedSignedStateResultPromise, times(2)).releaseProvidePermit();
    }

    @Test
    @DisplayName("Teacher holds the learner permit while teaching")
    void teacherCantAcquireLearnerPermit() {
        final SignedState signedState = spy(new RandomSignedStateGenerator().build());
        when(signedState.isComplete()).thenReturn(true);
        signedState.reserve("test");

        when(reservedSignedStateResultPromise.tryBlockProvidePermit()).thenReturn(false);

        final Protocol reconnectProtocol = new ReconnectStateSyncProtocol(
                new TestConfigBuilder().getOrCreateConfig(),
                new NoOpMetrics(),
                Time.getCurrent(),
                getStaticThreadManager(),
                teacherThrottle,
                () -> signedState.reserve("test"),
                Duration.of(100, ChronoUnit.MILLIS),
                reconnectMetrics,
                mock(FallenBehindMonitor.class),
                reservedSignedStateResultPromise,
                mock(StateLifecycleManager.class));
        reconnectProtocol.updatePlatformStatus(ACTIVE);
        final PeerProtocol peerProtocol = reconnectProtocol.createPeerInstance(NodeId.of(0));
        assertFalse(peerProtocol.shouldAccept());

        verify(reservedSignedStateResultPromise, times(1)).tryBlockProvidePermit();
        verify(reservedSignedStateResultPromise, times(0)).releaseProvidePermit();
    }
}
