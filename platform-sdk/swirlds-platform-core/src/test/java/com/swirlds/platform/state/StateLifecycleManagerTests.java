// SPDX-License-Identifier: Apache-2.0
package com.swirlds.platform.state;

import static com.swirlds.state.test.fixtures.merkle.TestStateUtils.destroyStateLifecycleManager;
import static org.hiero.base.file.FileUtils.rethrowIO;
import static org.hiero.base.utility.test.fixtures.RandomUtils.nextInt;
import static org.hiero.consensus.platformstate.PlatformStateUtils.setCreationSoftwareVersionTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.node.state.roster.Roster;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.merkledb.test.fixtures.MerkleDbTestUtils;
import com.swirlds.platform.SwirldsPlatform;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.state.merkle.VirtualMapStateLifecycleManager;
import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.datasource.VirtualDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hiero.base.Reservable;
import org.hiero.base.constructable.ConstructableRegistryException;
import org.hiero.base.file.FileSystemManager;
import org.hiero.base.utility.test.fixtures.Randotron;
import org.hiero.base.utility.test.fixtures.file.TestFileSystemManager;
import org.hiero.consensus.constructable.ConstructableRegistration;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.roster.test.fixtures.RosterFactory;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.test.fixtures.RandomSignedStateGenerator;
import org.hiero.consensus.state.test.fixtures.TestingAppStateInitializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StateLifecycleManagerTests {

    private StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;
    private VirtualMapState initialState;

    @BeforeAll
    static void beforeAll() throws ConstructableRegistryException {
        ConstructableRegistration.registerCoreConstructables();
    }

    @BeforeEach
    void setup() {
        final SwirldsPlatform platform = mock(SwirldsPlatform.class);
        final Roster roster = RosterFactory.randomRoster(Randotron.create(), 4);
        when(platform.getRoster()).thenReturn(roster);

        final Path defaultRootLocation = rethrowIO(() -> Files.createTempDirectory("testRootDir"));
        final FileSystemManager fileSystemManager = new TestFileSystemManager(defaultRootLocation);
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        stateLifecycleManager = new VirtualMapStateLifecycleManager(
                new NoOpMetrics(), Time.getCurrent(), configuration, fileSystemManager);

        // copy just to init immutableLastState
        initialState = stateLifecycleManager.copyMutableState();
        TestingAppStateInitializer.initPlatformState(initialState);

        setCreationSoftwareVersionTo(
                initialState,
                SemanticVersion.newBuilder().major(nextInt(1, 100)).build());
    }

    @AfterEach
    void tearDown() {
        if (!initialState.isDestroyed()) {
            initialState.release();
        }
        destroyStateLifecycleManager(stateLifecycleManager);
        MerkleDbTestUtils.assertAllDatabasesClosed();
    }

    @Test
    @DisplayName("Initial State - state reference counts")
    void initialStateReferenceCount() {
        assertEquals(
                1,
                initialState.getRoot().getReservationCount(),
                "The initial state is copied and should be referenced once as the previous immutable state.");
        Reservable consensusStateAsReservable =
                stateLifecycleManager.getMutableState().getRoot();
        assertEquals(
                1, consensusStateAsReservable.getReservationCount(), "The consensus state should have one reference.");
    }

    @Test
    @DisplayName("Load From Signed State - state reference counts")
    void initStateRefCount() {
        final SignedState ss1 = newSignedState();
        final VirtualMapState state1 = ss1.getState();
        stateLifecycleManager.initWithState(state1);

        assertEquals(
                2,
                state1.getRoot().getReservationCount(),
                "Loading from signed state should increment the reference count, because it is now referenced by the "
                        + "signed state and the previous immutable state in VirtualMapStateLifecycleManager.");
        final VirtualMapState consensusState1 = stateLifecycleManager.getMutableState();
        assertEquals(
                1,
                consensusState1.getRoot().getReservationCount(),
                "The current consensus state should have a single reference count.");

        final SignedState ss2 = newSignedState();
        final VirtualMapState state2 = ss2.getState();
        stateLifecycleManager.initWithState(state2);
        final VirtualMapState consensusState2 = stateLifecycleManager.getMutableState();

        assertEquals(
                2,
                state2.getRoot().getReservationCount(),
                "Loading from signed state should increment the reference count, because it is now referenced by the "
                        + "signed state and the previous immutable state in VirtualMapStateLifecycleManager.");
        assertEquals(
                1,
                consensusState2.getRoot().getReservationCount(),
                "The current consensus state should have a single reference count.");
        assertEquals(
                1,
                state1.getRoot().getReservationCount(),
                "The previous immutable state was replaced, so the old state's reference count should have been "
                        + "decremented.");
        state1.release();
        state2.release();
        state2.release();
        consensusState2.release();
    }

    @Test
    @DisplayName("copyMutableState() updates references and reservation counts")
    void copyMutableStateReferenceCounts() {
        final VirtualMapState beforeMutable = stateLifecycleManager.getMutableState();
        final VirtualMapState beforeImmutable = stateLifecycleManager.getLatestImmutableState();

        final VirtualMapState afterMutable = stateLifecycleManager.copyMutableState();
        final VirtualMapState newLatestImmutable = stateLifecycleManager.getLatestImmutableState();

        assertSame(beforeMutable, newLatestImmutable, "Previous mutable should become latest immutable");
        assertNotSame(beforeMutable, afterMutable, "A new mutable state instance should be created");

        assertEquals(1, afterMutable.getRoot().getReservationCount(), "Mutable state should have one reference");
        assertEquals(1, newLatestImmutable.getRoot().getReservationCount(), "Latest immutable should have one ref");
        assertEquals(-1, beforeImmutable.getRoot().getReservationCount(), "Old immutable should be released");
    }

    @Test
    @DisplayName("Preparing for a freeze disables background compaction")
    void prepareForFreezeDisablesBackgroundCompaction() {
        final VirtualMapStateLifecycleManager manager = spy((VirtualMapStateLifecycleManager) stateLifecycleManager);
        final VirtualMapState state = mock(VirtualMapState.class);
        final VirtualMap virtualMap = mock(VirtualMap.class);
        final VirtualDataSource dataSource = mock(VirtualDataSource.class);
        doReturn(state).when(manager).getMutableState();
        when(state.getRoot()).thenReturn(virtualMap);
        when(virtualMap.getDataSource()).thenReturn(dataSource);

        manager.prepareForFreeze();

        verify(dataSource).stopAndDisableBackgroundCompaction(false);
    }

    @Test
    @DisplayName("Snapshots written - completes once no snapshot is in progress, also if it fails")
    void snapshotsWrittenCompletesWhenSnapshotFinishes() throws Exception {
        assertTrue(stateLifecycleManager.snapshotsWritten().isDone(), "No snapshot is in progress yet");

        final BlockingSnapshot snapshot = startBlockingSnapshot(true);
        try {
            final Future<Void> snapshotsWritten = stateLifecycleManager.snapshotsWritten();
            assertFalse(snapshotsWritten.isDone(), "A snapshot is in progress");
            snapshot.finish();
            snapshotsWritten.get(5, TimeUnit.SECONDS);
        } finally {
            snapshot.finishAndJoin();
        }
        assertTrue(stateLifecycleManager.snapshotsWritten().isDone(), "No snapshot is in progress anymore");
    }

    @Test
    @DisplayName("Snapshots written - completes once the last of overlapping snapshots finishes")
    void snapshotsWrittenCompletesWhenLastOverlappingSnapshotFinishes() throws Exception {
        final BlockingSnapshot first = startBlockingSnapshot(false);
        final BlockingSnapshot second = startBlockingSnapshot(false);
        try {
            final Future<Void> snapshotsWritten = stateLifecycleManager.snapshotsWritten();
            // A caller can't complete the future for other callers
            stateLifecycleManager.snapshotsWritten().cancel(false);
            assertFalse(
                    stateLifecycleManager.snapshotsWritten().isDone(), "Cancelling a returned future has no effect");

            first.finishAndJoin();
            assertFalse(snapshotsWritten.isDone(), "The second snapshot is still in progress");
            second.finish();
            snapshotsWritten.get(5, TimeUnit.SECONDS);
        } finally {
            first.finishAndJoin();
            second.finishAndJoin();
        }
        assertTrue(stateLifecycleManager.snapshotsWritten().isDone(), "No snapshot is in progress anymore");
    }

    @Test
    @DisplayName("Snapshots written - a snapshot started after the previous ones finished gets a new future")
    void snapshotsWrittenIsNewForNextSnapshot() throws Exception {
        startBlockingSnapshot(false).finishAndJoin();
        final Future<Void> previousWritten = stateLifecycleManager.snapshotsWritten();
        assertTrue(previousWritten.isDone(), "The previous snapshot is finished");

        final BlockingSnapshot next = startBlockingSnapshot(false);
        try {
            final Future<Void> nextWritten = stateLifecycleManager.snapshotsWritten();
            assertFalse(nextWritten.isDone(), "The next snapshot is in progress");
            next.finish();
            nextWritten.get(5, TimeUnit.SECONDS);
        } finally {
            next.finishAndJoin();
        }
    }

    /**
     * Starts a snapshot on its own thread, and waits until it's in progress. The snapshot is in progress until
     * {@link BlockingSnapshot#finish()} is called.
     *
     * @param fail whether the snapshot fails when it's finished
     * @return the snapshot in progress
     */
    private BlockingSnapshot startBlockingSnapshot(final boolean fail) throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final VirtualMap root = mock(VirtualMap.class);
        doAnswer(invocation -> {
                    started.countDown();
                    finish.await();
                    if (fail) {
                        throw new IOException("Test: snapshot failed");
                    }
                    return null;
                })
                .when(root)
                .createSnapshot(any());
        final VirtualMapState state = mock(VirtualMapState.class);
        when(state.getRoot()).thenReturn(root);

        final Thread writer = new Thread(() -> {
            try {
                stateLifecycleManager.createSnapshot(state, Path.of("snapshotsWritten"));
            } catch (final Exception e) {
                // Expected, if the snapshot fails
            }
        });
        writer.start();
        assertTrue(started.await(5, TimeUnit.SECONDS), "The snapshot should have started");
        return new BlockingSnapshot(finish, writer);
    }

    /**
     * A snapshot in progress, started with {@link #startBlockingSnapshot(boolean)}.
     *
     * @param finishLatch counted down to finish the snapshot
     * @param writer the thread writing the snapshot
     */
    private record BlockingSnapshot(CountDownLatch finishLatch, Thread writer) {
        void finish() {
            finishLatch.countDown();
        }

        void finishAndJoin() throws InterruptedException {
            finish();
            writer.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(writer.isAlive(), "The snapshot should have finished");
        }
    }

    private static SignedState newSignedState() {
        final SignedState ss = new RandomSignedStateGenerator().build();
        final Reservable state = ss.getState().getRoot();
        assertEquals(
                1, state.getReservationCount(), "Creating a signed state should increment the state reference count.");
        return ss;
    }
}
