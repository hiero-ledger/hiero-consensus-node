// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state;

import static com.swirlds.state.test.fixtures.merkle.TestStateUtils.destroyStateLifecycleManager;
import static java.nio.file.Files.exists;
import static org.hiero.base.utility.test.fixtures.RandomUtils.getRandomPrintSeed;
import static org.hiero.base.utility.test.fixtures.assertions.AssertionUtils.assertEventuallyEquals;
import static org.hiero.consensus.state.SignedStateFileReader.readState;
import static org.hiero.consensus.state.snapshot.StateToDiskReason.FATAL_ERROR;
import static org.hiero.consensus.state.snapshot.StateToDiskReason.ISS;
import static org.hiero.consensus.state.snapshot.StateToDiskReason.PERIODIC_SNAPSHOT;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.hedera.pbj.runtime.ParseException;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.state.merkle.VirtualMapStateLifecycleManager;
import com.swirlds.virtualmap.VirtualMap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.hiero.base.CompareTo;
import org.hiero.base.constructable.ConstructableRegistryException;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.constructable.ConstructableRegistration;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.ConsensusLayer;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.state.config.StateConfig_;
import org.hiero.consensus.state.persistence.DefaultSavedStateController;
import org.hiero.consensus.state.persistence.DefaultStateSnapshotManager;
import org.hiero.consensus.state.persistence.SignedStateFilePath;
import org.hiero.consensus.state.persistence.StateSnapshotManager;
import org.hiero.consensus.state.saved.DeserializedSignedState;
import org.hiero.consensus.state.saved.SavedStateInfo;
import org.hiero.consensus.state.saved.SavedStateMetadata;
import org.hiero.consensus.state.saved.StateDumpRequest;
import org.hiero.consensus.state.saved.StateSavingResult;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.signed.StateWithHashComplexity;
import org.hiero.consensus.state.test.fixtures.RandomSignedStateGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

class StateFileManagerTests {

    private static final NodeId SELF_ID = NodeId.of(1234);
    private static final String MAIN_CLASS_NAME = "com.swirlds.foobar";
    private static final String SWIRLD_NAME = "mySwirld";

    private Configuration configuration;
    private Metrics metrics;
    private Time time;
    private SignedStateFilePath signedStateFilePath;

    @TempDir
    private Path tmpDir;

    private Path testDirectory;
    private FileSystemManager fileSystemManager;
    private StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;
    private ConsensusLayer consensusLayer;

    @BeforeAll
    static void beforeAll() throws ConstructableRegistryException {
        ConstructableRegistration.registerAllConstructables();
    }

    @BeforeEach
    void beforeEach() {
        testDirectory = tmpDir.resolve("StateFileManagerTests");
        fileSystemManager = new FileSystemManager(testDirectory);
        configuration = new TestConfigBuilder().getOrCreateConfig();
        metrics = new NoOpMetrics();
        time = Time.getCurrent();
        signedStateFilePath = new SignedStateFilePath(fileSystemManager, MAIN_CLASS_NAME, SELF_ID, SWIRLD_NAME);
        stateLifecycleManager = new VirtualMapStateLifecycleManager(metrics, time, configuration, fileSystemManager);
        consensusLayer = mock(ConsensusLayer.class);
    }

    @AfterEach
    void tearDown() {
        destroyStateLifecycleManager(stateLifecycleManager);
        RandomSignedStateGenerator.releaseAllBuiltSignedStates();
    }

    /**
     * Make sure the signed state was properly saved.
     */
    private void validateSavingOfState(final SignedState originalState) throws IOException, ParseException {

        final Path stateDirectory = signedStateFilePath.getSignedStateDirectory(originalState.getRound());

        validateSavingOfState(originalState, stateDirectory);
    }

    /**
     * Make sure the signed state was properly saved.
     */
    private void validateSavingOfState(final SignedState originalState, final Path stateDirectory)
            throws IOException, ParseException {
        assertEventuallyEquals(
                -1, originalState::getReservationCount, Duration.ofSeconds(1), "invalid reservation count");

        final Path hashInfoFile = stateDirectory.resolve(SignedStateFileUtils.HASH_INFO_FILE_NAME);
        final Path settingsUsedFile = stateDirectory.resolve("settingsUsed.txt");

        assertTrue(exists(hashInfoFile), "no hash info file found");
        assertTrue(exists(settingsUsedFile), "no settings used file found");

        assertEquals(-1, originalState.getReservationCount(), "invalid reservation count");

        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final DeserializedSignedState deserializedSignedState =
                readState(stateDirectory, configuration, stateLifecycleManager);
        SignedState signedState = deserializedSignedState.reservedSignedState().get();
        hashState(signedState);

        assertNotNull(deserializedSignedState.originalHash(), "hash should not be null");
        assertNotSame(signedState, originalState, "deserialized object should not be the same");

        assertEquals(originalState.getState().getHash(), signedState.getState().getHash(), "hash should match");
        assertEquals(originalState.getState().getHash(), deserializedSignedState.originalHash(), "hash should match");

        signedState.getState().release();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Standard Operation Test")
    void standardOperationTest(final boolean successExpected) throws IOException, ParseException {
        final SignedState signedState = new RandomSignedStateGenerator().build();
        initLifecycleManagerAndMakeStateImmutable(signedState);

        if (!successExpected) {
            // To make the save fail, create a file with the name of the directory the state will try to be saved to
            final Path savedDir = signedStateFilePath.getSignedStateDirectory(signedState.getRound());
            Files.createDirectories(savedDir.getParent());
            Files.createFile(savedDir);
        }

        final StateSnapshotManager manager = new DefaultStateSnapshotManager(
                configuration,
                metrics,
                time,
                fileSystemManager,
                MAIN_CLASS_NAME,
                SELF_ID,
                SWIRLD_NAME,
                stateLifecycleManager,
                consensusLayer);

        final StateSavingResult stateSavingResult = manager.saveStateTask(signedState.reserve("test"));
        // This state is irrelevant in this test context and thus should be released
        stateLifecycleManager.getMutableState().release();

        if (successExpected) {
            assertNotNull(stateSavingResult, "If succeeded, should return a StateSavingResult");
            validateSavingOfState(signedState);
        } else {
            assertNull(stateSavingResult, "If unsuccessful, should return null");
        }
    }

    @Test
    @DisplayName("saveStateTask() doesn't read the state after an async snapshot releases it")
    void saveStateTaskDoesNotReadReleasedStateTest() {
        final SignedState signedState =
                spy(new RandomSignedStateGenerator().setRound(42).build());
        signedState.markAsStateToSave(PERIODIC_SNAPSHOT);
        final long expectedRound = signedState.getRound();
        final Instant expectedConsensusTimestamp = signedState.getConsensusTimestamp();
        initLifecycleManagerAndMakeStateImmutable(signedState);

        final StateSnapshotManager manager = new DefaultStateSnapshotManager(
                configuration,
                metrics,
                time,
                fileSystemManager,
                MAIN_CLASS_NAME,
                SELF_ID,
                SWIRLD_NAME,
                stateLifecycleManager,
                consensusLayer);

        // Once released, the state may be the last copy of its virtual map, and then its data source
        // is closed right after the snapshot is written
        final ReservedSignedState reservedSignedState = signedState.reserve("test");
        final AtomicBoolean readAfterRelease = new AtomicBoolean();
        final Answer<?> recordReadAfterRelease = invocation -> {
            if (reservedSignedState.isClosed()) {
                readAfterRelease.set(true);
            }
            return invocation.callRealMethod();
        };
        doAnswer(recordReadAfterRelease).when(signedState).getRound();
        doAnswer(recordReadAfterRelease).when(signedState).getConsensusTimestamp();

        final StateSavingResult stateSavingResult = manager.saveStateTask(reservedSignedState);
        stateLifecycleManager.getMutableState().release();

        assertNotNull(stateSavingResult, "the state should be saved");
        assertTrue(reservedSignedState.isClosed(), "the reservation should be released");
        assertFalse(readAfterRelease.get(), "the state should not be read after the reservation is released");
        assertEquals(expectedRound, stateSavingResult.round(), "unexpected round");
        assertEquals(
                expectedConsensusTimestamp, stateSavingResult.consensusTimestamp(), "unexpected consensus timestamp");
    }

    @Test
    @DisplayName("Save ISS Signed State")
    void saveISSignedState() throws IOException, ParseException {
        final SignedState signedState = new RandomSignedStateGenerator().build();

        final StateSnapshotManager manager = new DefaultStateSnapshotManager(
                configuration,
                metrics,
                time,
                fileSystemManager,
                MAIN_CLASS_NAME,
                SELF_ID,
                SWIRLD_NAME,
                stateLifecycleManager,
                consensusLayer);
        signedState.markAsStateToSave(ISS);
        initLifecycleManagerAndMakeStateImmutable(signedState);
        manager.dumpStateTask(StateDumpRequest.create(signedState.reserve("test")));
        stateLifecycleManager.getMutableState().release();

        final Path stateDirectory = testDirectory.resolve("iss").resolve("node1234_round" + signedState.getRound());
        validateSavingOfState(signedState, stateDirectory);
    }

    /**
     * Simulate a sequence of states where a state is saved periodically. Ensure that the proper states are saved, and
     * ensure that states on disk are deleted when they get too old.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Sequence Of States Test")
    void sequenceOfStatesTest(final boolean startAtGenesis) throws IOException, ParseException {
        final Random random = getRandomPrintSeed();

        // Save state every 100 (simulated) seconds
        final int stateSavePeriod = 100;
        final int statesOnDisk = 3;
        final TestConfigBuilder configBuilder = new TestConfigBuilder()
                .withValue(StateConfig_.SAVE_STATE_PERIOD, stateSavePeriod)
                .withValue(StateConfig_.SIGNED_STATE_DISK, statesOnDisk);
        final Configuration configuration = configBuilder.getOrCreateConfig();

        // Each state now has a VirtualMap for ROSTERS, and each VirtualMap consumes a lot of RAM.
        // So one cannot keep too many VirtualMaps in memory at once, or OOMs pop up.
        // Therefore, the number of states this test can use at once should be reasonably small:
        final int totalStates = 10;
        final int averageTimeBetweenStates = 10;
        final double standardDeviationTimeBetweenStates = 0.5;

        final StateSnapshotManager manager = new DefaultStateSnapshotManager(
                configuration,
                metrics,
                time,
                fileSystemManager,
                MAIN_CLASS_NAME,
                SELF_ID,
                SWIRLD_NAME,
                stateLifecycleManager,
                consensusLayer);
        final SavedStateController controller = new DefaultSavedStateController(configuration);

        Instant timestamp;
        final long firstRound;
        Instant nextBoundary;
        final List<SignedState> savedStates = new ArrayList<>();

        if (startAtGenesis) {
            timestamp = Instant.EPOCH;
            firstRound = 1;
            nextBoundary = null;
        } else {
            firstRound = random.nextInt(1000);
            timestamp = Instant.ofEpochSecond(random.nextInt(1000));

            final SignedState initialState = new RandomSignedStateGenerator(random)
                    .setConsensusTimestamp(timestamp)
                    .setRound(firstRound)
                    .build();
            savedStates.add(initialState);
            controller.registerSignedStateFromDisk(initialState);

            nextBoundary = Instant.ofEpochSecond(
                    timestamp.getEpochSecond() / stateSavePeriod * stateSavePeriod + stateSavePeriod);
        }

        for (long round = firstRound; round < totalStates + firstRound; round++) {

            final int secondsDelta = (int)
                    Math.max(1, random.nextGaussian() * standardDeviationTimeBetweenStates + averageTimeBetweenStates);

            timestamp = timestamp.plus(secondsDelta, ChronoUnit.SECONDS);

            final SignedState signedState = new RandomSignedStateGenerator(random)
                    .setConsensusTimestamp(timestamp)
                    .setRound(round)
                    .build();
            final ReservedSignedState reservedSignedState = signedState.reserve("initialTestReservation");

            initLifecycleManagerAndMakeStateImmutable(reservedSignedState.get());
            controller.markSavedState(new StateWithHashComplexity(reservedSignedState, 1));
            hashState(signedState);

            if (signedState.isStateToSave()) {
                assertTrue(
                        nextBoundary == null || CompareTo.isGreaterThanOrEqualTo(timestamp, nextBoundary),
                        "timestamp should be after the boundary");
                final StateSavingResult stateSavingResult = manager.saveStateTask(reservedSignedState);

                savedStates.add(signedState);

                validateSavingOfState(signedState);

                final List<SavedStateInfo> currentStatesOnDisk = new SignedStateFilePath(
                                fileSystemManager, MAIN_CLASS_NAME, SELF_ID, SWIRLD_NAME)
                        .getSavedStateFiles();

                final SavedStateMetadata oldestMetadata =
                        currentStatesOnDisk.getLast().metadata();

                assertNotNull(stateSavingResult, "state should have been saved");
                assertEquals(
                        oldestMetadata.minimumBirthRoundNonAncient(),
                        stateSavingResult
                                .oldestRestartableConsensusSnapshot()
                                .minimumJudgeInfoList()
                                .getFirst()
                                .minimumJudgeBirthRound());

                assertTrue(
                        currentStatesOnDisk.size() <= statesOnDisk,
                        "unexpected number of states on disk, current number = " + currentStatesOnDisk.size());

                for (int index = 0; index < currentStatesOnDisk.size(); index++) {

                    final SavedStateInfo savedStateInfo = currentStatesOnDisk.get(index);

                    final SignedState stateFromDisk = assertDoesNotThrow(
                            () -> SignedStateFileReader.readState(
                                            savedStateInfo.stateDirectory(), configuration, stateLifecycleManager)
                                    .reservedSignedState()
                                    .get(),
                            "should be able to read state on disk");

                    final SignedState originalState = savedStates.get(savedStates.size() - index - 1);
                    assertEquals(originalState.getRound(), stateFromDisk.getRound(), "round should match");
                    assertEquals(
                            originalState.getConsensusTimestamp(),
                            stateFromDisk.getConsensusTimestamp(),
                            "timestamp should match");
                    stateFromDisk.getState().release();
                }

                // The first state with a timestamp after this boundary should be saved
                nextBoundary = Instant.ofEpochSecond(
                        timestamp.getEpochSecond() / stateSavePeriod * stateSavePeriod + stateSavePeriod);
            } else {
                assertNotNull(nextBoundary, "if the next boundary is null then the state should have been saved");
                assertTrue(
                        CompareTo.isGreaterThan(nextBoundary, timestamp),
                        "next boundary should be after current timestamp");
            }
        }

        stateLifecycleManager.getMutableState().release();
    }

    @Test
    @DisplayName("State Deletion Test")
    void stateDeletionTest() throws IOException, ParseException {
        final Random random = getRandomPrintSeed();
        final int statesOnDisk = 3;

        final TestConfigBuilder configBuilder =
                new TestConfigBuilder().withValue(StateConfig_.SIGNED_STATE_DISK, statesOnDisk);
        final Configuration configuration = configBuilder.getOrCreateConfig();

        final int count = 10;

        final StateSnapshotManager manager = new DefaultStateSnapshotManager(
                configuration,
                metrics,
                time,
                fileSystemManager,
                MAIN_CLASS_NAME,
                SELF_ID,
                SWIRLD_NAME,
                stateLifecycleManager,
                consensusLayer);

        final Path statesDirectory = signedStateFilePath.getSignedStatesDirectoryForSwirld();

        // Simulate the saving of an ISS state
        final int issRound = 666;
        final Path issDirectory = fileSystemManager.resolve("iss").resolve("node" + SELF_ID + "_round" + issRound);
        final SignedState issState =
                new RandomSignedStateGenerator(random).setRound(issRound).build();
        initLifecycleManagerAndMakeStateImmutable(issState);
        issState.markAsStateToSave(ISS);
        manager.dumpStateTask(StateDumpRequest.create(issState.reserve("test")));
        stateLifecycleManager.getMutableState().release();
        validateSavingOfState(issState, issDirectory);

        // Simulate the saving of a fatal state
        final int fatalRound = 667;
        final Path fatalDirectory =
                fileSystemManager.resolve("fatal").resolve("node" + SELF_ID + "_round" + fatalRound);
        final SignedState fatalState =
                new RandomSignedStateGenerator(random).setRound(fatalRound).build();
        initLifecycleManagerAndMakeStateImmutable(fatalState);
        fatalState.markAsStateToSave(FATAL_ERROR);
        manager.dumpStateTask(StateDumpRequest.create(fatalState.reserve("test")));
        stateLifecycleManager.getMutableState().release();
        validateSavingOfState(fatalState, fatalDirectory);

        // Save a bunch of states. After each time, check the states that are still on disk.
        final List<SignedState> states = new ArrayList<>();
        for (int round = 1; round <= count; round++) {
            final SignedState signedState =
                    new RandomSignedStateGenerator(random).setRound(round).build();
            issState.markAsStateToSave(PERIODIC_SNAPSHOT);
            states.add(signedState);
            initLifecycleManagerAndMakeStateImmutable(signedState);
            manager.saveStateTask(signedState.reserve("test"));
            stateLifecycleManager.getMutableState().release();

            // Verify that the states we want to be on disk are still on disk
            for (int i = 1; i <= statesOnDisk; i++) {
                final int roundToValidate = round - i;
                if (roundToValidate < 0) {
                    continue;
                }
                validateSavingOfState(states.get(roundToValidate));
            }

            // Verify that old states are properly deleted
            int filesCount;
            try (Stream<Path> list = Files.list(statesDirectory)) {
                filesCount = (int) list.count();
            }
            assertEquals(
                    Math.min(statesOnDisk, round),
                    filesCount,
                    "unexpected number of states on disk after saving round " + round);

            // ISS/fatal state should still be in place
            validateSavingOfState(issState, issDirectory);
            validateSavingOfState(fatalState, fatalDirectory);
        }
    }

    /**
     * A partially deleted state must not be left among the saved states, even if the deletion of the state does not
     * complete. This test stops the deletion of a state part way through by making one of its directories read-only.
     */
    @Test
    @DisplayName("Interrupted State Deletion Test")
    void interruptedStateDeletionTest() throws IOException, ParseException {
        final Random random = getRandomPrintSeed();
        final Configuration configuration = new TestConfigBuilder()
                .withValue(StateConfig_.SIGNED_STATE_DISK, 1)
                .getOrCreateConfig();
        final StateSnapshotManager manager = new DefaultStateSnapshotManager(
                configuration,
                metrics,
                time,
                fileSystemManager,
                MAIN_CLASS_NAME,
                SELF_ID,
                SWIRLD_NAME,
                stateLifecycleManager,
                consensusLayer);

        saveState(manager, random, 1);

        // A file can not be deleted from a read-only directory, so the deletion of the state stops there
        final String readOnlyDirectoryName = "readOnly";
        final Path readOnlyDirectory =
                signedStateFilePath.getSignedStateDirectory(1).resolve(readOnlyDirectoryName);
        Files.createDirectory(readOnlyDirectory);
        Files.createFile(readOnlyDirectory.resolve("file.txt"));

        try {
            // Some platforms, such as Windows, can't make a directory read-only this way, and some users, such as
            // root, can write to it anyway
            assumeTrue(
                    readOnlyDirectory.toFile().setWritable(false) && !Files.isWritable(readOnlyDirectory),
                    "read-only directories are not enforced here");

            // Only one state is kept on disk, so saving the second state deletes the first one
            saveState(manager, random, 2);

            try (final Stream<Path> savedStateDirectories =
                    Files.list(signedStateFilePath.getSignedStatesDirectoryForSwirld())) {
                assertEquals(
                        List.of(signedStateFilePath.getSignedStateDirectory(2)),
                        savedStateDirectories.toList(),
                        "the state that could not be fully deleted should not be among the saved states");
            }
        } finally {
            // Allow the test directory to be cleaned up
            try (final Stream<Path> paths = Files.walk(testDirectory)) {
                paths.filter(path -> path.getFileName().toString().equals(readOnlyDirectoryName))
                        .forEach(path -> path.toFile().setWritable(true));
            }
        }
    }

    private void saveState(final StateSnapshotManager manager, final Random random, final long round)
            throws IOException, ParseException {
        final SignedState signedState =
                new RandomSignedStateGenerator(random).setRound(round).build();
        initLifecycleManagerAndMakeStateImmutable(signedState);
        manager.saveStateTask(signedState.reserve("test"));
        stateLifecycleManager.getMutableState().release();
        validateSavingOfState(signedState);
    }

    // Ensures the state is hashed by calling getHash, which hashes the state if it hasn't been hashed yet
    static void hashState(SignedState signedState) {
        signedState.getState().getRoot().getHash();
    }

    void initLifecycleManagerAndMakeStateImmutable(final SignedState state) {
        stateLifecycleManager.initWithState(state.getState());
        stateLifecycleManager.getLatestImmutableState().release();
    }
}
