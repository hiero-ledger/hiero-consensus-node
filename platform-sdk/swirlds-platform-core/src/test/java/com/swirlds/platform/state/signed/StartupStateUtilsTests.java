// SPDX-License-Identifier: Apache-2.0
package com.swirlds.platform.state.signed;

import static com.swirlds.platform.state.signed.StartupStateUtils.loadStateFile;
import static com.swirlds.state.test.fixtures.merkle.TestStateUtils.destroyStateLifecycleManager;
import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;
import static org.hiero.base.utility.test.fixtures.RandomUtils.getRandomPrintSeed;
import static org.hiero.consensus.state.SignedStateFileWriterUtils.writeSignedStateToDisk;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.hedera.hapi.node.base.SemanticVersion;
import com.swirlds.base.test.fixtures.time.FakeTime;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.api.ConfigurationBuilder;
import com.swirlds.config.extensions.sources.SimpleConfigSource;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.merkledb.config.MerkleDbConfig;
import com.swirlds.merkledb.config.MerkleDbConfig_;
import com.swirlds.merkledb.test.fixtures.MerkleDbTestUtils;
import com.swirlds.platform.internal.SignedStateLoadingException;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.state.merkle.VirtualMapStateLifecycleManager;
import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.config.VirtualMapConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.hiero.base.constructable.ConstructableRegistryException;
import org.hiero.base.crypto.config.CryptoConfig;
import org.hiero.base.file.FileSystemManager;
import org.hiero.base.file.FileUtils;
import org.hiero.consensus.PathsConfig;
import org.hiero.consensus.PathsConfig_;
import org.hiero.consensus.adapter.common.BasicConfig;
import org.hiero.consensus.constructable.ConstructableRegistration;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.io.RecycleBin;
import org.hiero.consensus.io.RecycleBinImpl;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.reconnect.config.ReconnectConfig;
import org.hiero.consensus.state.config.StateConfig;
import org.hiero.consensus.state.config.StateConfig_;
import org.hiero.consensus.state.persistence.SignedStateFilePath;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.snapshot.StateToDiskReason;
import org.hiero.consensus.state.test.fixtures.RandomSignedStateGenerator;
import org.hiero.consensus.test.fixtures.io.TestRecycleBin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("StartupStateUtilities Tests")
public class StartupStateUtilsTests {

    private static final Configuration CONFIGURATION = ConfigurationBuilder.create()
            .withConfigDataType(BasicConfig.class)
            .withConfigDataType(MerkleDbConfig.class)
            .withSource(new SimpleConfigSource().withValue(MerkleDbConfig_.INITIAL_CAPACITY, "" + 65_536L))
            .withConfigDataType(VirtualMapConfig.class)
            .withConfigDataType(PathsConfig.class)
            .withConfigDataType(CryptoConfig.class)
            .withConfigDataType(StateConfig.class)
            .withConfigDataType(PathsConfig.class)
            .withConfigDataType(ReconnectConfig.class)
            .build();

    /**
     * Location to save states
     */
    @TempDir
    Path savedStateDir;

    private FileSystemManager fileSystemManager;

    private SignedStateFilePath signedStateFilePath;

    private final NodeId selfId = NodeId.of(0);
    private final String mainClassName = "mainClassName";
    private final String swirldName = "swirldName";
    private SemanticVersion currentSoftwareVersion;

    @BeforeEach
    void beforeEach() throws IOException {
        FileUtils.deleteDirectory(savedStateDir);
        fileSystemManager = new FileSystemManager(savedStateDir);
        signedStateFilePath = new SignedStateFilePath(fileSystemManager, mainClassName, selfId, swirldName);
        currentSoftwareVersion = SemanticVersion.newBuilder().major(1).build();
    }

    @AfterEach
    void afterEach() {
        RandomSignedStateGenerator.releaseAllBuiltSignedStates();
        MerkleDbTestUtils.assertAllDatabasesClosed();
    }

    @BeforeAll
    static void beforeAll() throws ConstructableRegistryException {
        ConstructableRegistration.registerAllConstructables();
    }

    @NonNull
    private Configuration buildConfiguration(
            final boolean deleteInvalidStateFiles, @NonNull final RecycleBin recycleBin) {
        return new TestConfigBuilder()
                .withValue(PathsConfig_.SAVED_STATE_DIR, savedStateDir.toString())
                .withValue(StateConfig_.DELETE_INVALID_STATE_FILES, deleteInvalidStateFiles)
                .getOrCreateConfig();
    }

    /**
     * Write a state to disk in a location that will be discovered by {@link StartupStateUtils}.
     *
     * @return the signed state that was written to disk
     */
    @NonNull
    private SignedState writeState(
            @NonNull final Random random,
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager,
            final long round,
            final boolean corrupted)
            throws IOException {

        final SignedState signedState =
                new RandomSignedStateGenerator(random).setRound(round).build();

        final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager = createLifecycleManager();
        final VirtualMapState state = signedState.getState();
        stateLifecycleManager.initWithState(state);
        // Leave the signed state as the only holder of the state, so the state is released along with it
        state.release();

        final Path savedStateDirectory = signedStateFilePath.getSignedStateDirectory(round);
        try (final ReservedSignedState reservedSignedState = signedState.reserve("test")) {
            writeSignedStateToDisk(
                    configuration,
                    fileSystemManager,
                    selfId,
                    savedStateDirectory,
                    StateToDiskReason.PERIODIC_SNAPSHOT,
                    reservedSignedState,
                    stateLifecycleManager);
        }

        if (corrupted) {
            final Path metadataFilePath = savedStateDirectory.resolve("data/state/table_metadata.pbj");
            Files.delete(metadataFilePath);
            final BufferedWriter writer = Files.newBufferedWriter(metadataFilePath);
            writer.write("this is not a real state file");
            writer.close();
        }

        stateLifecycleManager.getMutableState().release();
        destroyStateLifecycleManager(stateLifecycleManager);
        return signedState;
    }

    private StateLifecycleManager<VirtualMapState, VirtualMap> createLifecycleManager() {
        return new VirtualMapStateLifecycleManager(new NoOpMetrics(), new FakeTime(), CONFIGURATION, fileSystemManager);
    }

    @Test
    @DisplayName("Genesis Test")
    void genesisTest() throws SignedStateLoadingException {
        final Configuration configuration = buildConfiguration(false, TestRecycleBin.getInstance());

        final RecycleBin recycleBin = initializeRecycleBin(configuration, selfId);

        StateLifecycleManager<VirtualMapState, VirtualMap> lifecycleManager = createLifecycleManager();
        final SignedState loadedState = loadStateFile(
                        recycleBin,
                        selfId,
                        mainClassName,
                        swirldName,
                        currentSoftwareVersion,
                        configuration,
                        fileSystemManager,
                        lifecycleManager)
                .reservedSignedState()
                .getNullable();

        assertNull(loadedState);
        destroyStateLifecycleManager(lifecycleManager);
    }

    @Test
    @DisplayName("Normal Restart Test")
    void normalRestartTest() throws IOException, SignedStateLoadingException {
        final Random random = getRandomPrintSeed();
        final Configuration configuration = buildConfiguration(false, TestRecycleBin.getInstance());

        int stateCount = 5;

        int latestRound = random.nextInt(1_000, 10_000);
        SignedState latestState = null;
        for (int i = 0; i < stateCount; i++) {
            latestRound += random.nextInt(100, 200);
            latestState = writeState(random, configuration, fileSystemManager, latestRound, false);
        }

        final RecycleBin recycleBin = initializeRecycleBin(configuration, selfId);
        final StateLifecycleManager<VirtualMapState, VirtualMap> lifecycleManager = createLifecycleManager();
        final SignedState loadedState = loadStateFile(
                        recycleBin,
                        selfId,
                        mainClassName,
                        swirldName,
                        currentSoftwareVersion,
                        configuration,
                        fileSystemManager,
                        lifecycleManager)
                .reservedSignedState()
                .get();

        loadedState.getState().throwIfImmutable();
        loadedState.getState().throwIfDestroyed();

        assertEquals(latestState.getRound(), loadedState.getRound());
        assertEquals(latestState.getState().getHash(), loadedState.getState().getHash());
        RandomSignedStateGenerator.releaseReservable(loadedState.getState().getRoot());
        destroyStateLifecycleManager(lifecycleManager);
    }

    @Test
    @DisplayName("Corrupted State No Recycling Test")
    void corruptedStateNoRecyclingTest() throws IOException {
        final Random random = getRandomPrintSeed();
        final Configuration configuration = buildConfiguration(false, TestRecycleBin.getInstance());

        int stateCount = 5;

        int latestRound = random.nextInt(1_000, 10_000);
        for (int i = 0; i < stateCount; i++) {
            latestRound += random.nextInt(100, 200);
            final boolean corrupted = i == stateCount - 1;
            writeState(random, configuration, fileSystemManager, latestRound, corrupted);
        }
        final RecycleBin recycleBin = initializeRecycleBin(configuration, selfId);

        StateLifecycleManager<VirtualMapState, VirtualMap> lifecycleManager = createLifecycleManager();
        assertThrows(SignedStateLoadingException.class, () -> {
            // loadStateFile itself may throw SignedStateLoadingException for corrupted states
            // when deleteInvalidStateFiles is false
            loadStateFile(
                    recycleBin,
                    selfId,
                    mainClassName,
                    swirldName,
                    currentSoftwareVersion,
                    configuration,
                    fileSystemManager,
                    lifecycleManager);
        });
        destroyStateLifecycleManager(lifecycleManager);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5})
    @DisplayName("Corrupted State Recycling Permitted Test")
    void corruptedStateRecyclingPermittedTest(final int invalidStateCount)
            throws IOException, SignedStateLoadingException {
        final Random random = getRandomPrintSeed();

        final AtomicInteger recycleCount = new AtomicInteger(0);
        final RecycleBin recycleBin = spy(TestRecycleBin.getInstance());
        // increment recycle count every time recycleBin.recycle() is called
        doAnswer(invocation -> {
                    invocation.callRealMethod();
                    recycleCount.incrementAndGet();
                    return null;
                })
                .when(recycleBin)
                .recycle(any());

        final Configuration configuration = buildConfiguration(true, TestRecycleBin.getInstance());

        int stateCount = 5;

        int latestRound = random.nextInt(1_000, 10_000);
        SignedState latestUncorruptedState = null;
        for (int i = 0; i < stateCount; i++) {
            latestRound += random.nextInt(100, 200);
            final boolean corrupted = (stateCount - i) <= invalidStateCount;
            final SignedState state = writeState(random, configuration, fileSystemManager, latestRound, corrupted);
            if (!corrupted) {
                latestUncorruptedState = state;
            }
        }
        RandomSignedStateGenerator.releaseAllBuiltSignedStates();

        StateLifecycleManager<VirtualMapState, VirtualMap> lifecycleManager = createLifecycleManager();
        final SignedState loadedState = loadStateFile(
                        recycleBin,
                        selfId,
                        mainClassName,
                        swirldName,
                        currentSoftwareVersion,
                        configuration,
                        fileSystemManager,
                        lifecycleManager)
                .reservedSignedState()
                .getNullable();

        if (latestUncorruptedState != null) {
            loadedState.getState().throwIfImmutable();
            loadedState.getState().throwIfDestroyed();

            assertEquals(latestUncorruptedState.getRound(), loadedState.getRound());
            assertEquals(
                    latestUncorruptedState.getState().getHash(),
                    loadedState.getState().getHash());
        } else {
            assertNull(loadedState);
        }

        if (loadedState != null) {
            RandomSignedStateGenerator.releaseReservable(loadedState.getState().getRoot());
        }

        final Path savedStateDirectory =
                signedStateFilePath.getSignedStateDirectory(latestRound).getParent();
        int filesCount;
        try (Stream<Path> list = Files.list(savedStateDirectory)) {
            filesCount = (int) list.count();
        }
        assertEquals(5 - invalidStateCount, filesCount, "Unexpected number of files " + filesCount);
        assertEquals(invalidStateCount, recycleCount.get());
        destroyStateLifecycleManager(lifecycleManager);
    }

    private RecycleBin initializeRecycleBin(@NonNull final Configuration configuration, @NonNull final NodeId selfId) {
        final var metrics = new NoOpMetrics();
        final var time = Time.getCurrent();
        return RecycleBinImpl.create(metrics, configuration, getStaticThreadManager(), time, fileSystemManager, selfId);
    }
}
