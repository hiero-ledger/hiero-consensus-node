// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state;

import static com.swirlds.merkledb.test.fixtures.MerkleDbTestUtils.randomUtf8Bytes;
import static com.swirlds.state.test.fixtures.merkle.TestStateUtils.destroyStateLifecycleManager;
import static java.nio.file.Files.exists;
import static org.hiero.base.file.FileUtils.throwIfFileExists;
import static org.hiero.consensus.state.SignedStateFileReader.readState;
import static org.hiero.consensus.state.SignedStateFileUtils.ACTIVE_ROSTER_FILE_NAME;
import static org.hiero.consensus.state.SignedStateFileUtils.CONSENSUS_SNAPSHOT_FILE_NAME;
import static org.hiero.consensus.state.SignedStateFileUtils.HASH_INFO_FILE_NAME;
import static org.hiero.consensus.state.SignedStateFileUtils.SIGNATURE_SET_FILE_NAME;
import static org.hiero.consensus.state.SignedStateFileWriterUtils.writeHashInfoFile;
import static org.hiero.consensus.state.SignedStateFileWriterUtils.writeSignatureSetFile;
import static org.hiero.consensus.state.SignedStateFileWriterUtils.writeSignedStateToDisk;
import static org.hiero.consensus.state.StateFileManagerTests.hashState;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.pbj.runtime.ParseException;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.state.merkle.VirtualMapStateLifecycleManager;
import com.swirlds.virtualmap.VirtualMap;
import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.hiero.base.constructable.ConstructableRegistryException;
import org.hiero.base.crypto.Mnemonics;
import org.hiero.base.crypto.Signature;
import org.hiero.base.crypto.SignatureType;
import org.hiero.base.file.FileSystemManager;
import org.hiero.base.file.FileUtils;
import org.hiero.base.utility.test.fixtures.RandomUtils;
import org.hiero.base.utility.test.fixtures.file.TestFileSystemManager;
import org.hiero.consensus.constructable.ConstructableRegistration;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.state.saved.DeserializedSignedState;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SigSet;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.snapshot.StateToDiskReason;
import org.hiero.consensus.state.test.fixtures.RandomSignedStateGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.stubbing.Answer;

@DisplayName("SignedState Read/Write Test")
class SignedStateFileReadWriteTest {

    /** A file written by the state snapshot */
    private static final String STATE_METADATA_FILE = "data/state/table_metadata.pbj";

    @TempDir
    Path testDirectory;

    private static SemanticVersion platformVersion;
    private FileSystemManager fileSystemManager;
    private StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;

    @BeforeAll
    static void beforeAll() throws ConstructableRegistryException {
        platformVersion =
                SemanticVersion.newBuilder().major(RandomUtils.nextInt(1, 100)).build();
        ConstructableRegistration.registerCoreConstructables();
    }

    @BeforeEach
    void beforeEach() throws IOException {
        testDirectory = testDirectory.resolve("SignedStateFileReadWriteTest");
        if (Files.exists(testDirectory)) {
            FileUtils.delete(testDirectory);
        }
        Files.createDirectories(testDirectory);
        final Time time = Time.getCurrent();
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        fileSystemManager = new TestFileSystemManager(testDirectory);
        stateLifecycleManager =
                new VirtualMapStateLifecycleManager(new NoOpMetrics(), time, configuration, fileSystemManager);
    }

    @AfterEach
    void tearDown() {
        destroyStateLifecycleManager(stateLifecycleManager);
        RandomSignedStateGenerator.releaseAllBuiltSignedStates();
    }

    @Test
    @DisplayName("writeHashInfoFile() Test")
    void writeHashInfoFileTest() throws IOException {
        final SignedState signedState = new RandomSignedStateGenerator()
                .setSoftwareVersion(platformVersion)
                .build();
        final VirtualMapState state = signedState.getState();
        writeHashInfoFile(testDirectory, state);

        final Path hashInfoFile = testDirectory.resolve(SignedStateFileUtils.HASH_INFO_FILE_NAME);
        assertTrue(exists(hashInfoFile), "file should exist");

        final String mnemonicString = Mnemonics.generateMnemonic(state.getHash());

        final StringBuilder sb = new StringBuilder();
        try (final BufferedReader br = new BufferedReader(new FileReader(hashInfoFile.toFile()))) {
            br.lines().forEach(line -> sb.append(line).append("\n"));
        }

        final String fileString = sb.toString();
        assertTrue(fileString.contains(mnemonicString), "hash info string not found");
        state.release();
    }

    @Test
    @DisplayName("Write Then Read State File Test")
    void writeThenReadStateFileTest() throws IOException, ParseException {
        final SignedState signedState = new RandomSignedStateGenerator().build();
        final SigSet sigSet = new SigSet();
        sigSet.addSignature(NodeId.of(1), new Signature(SignatureType.ED25519, randomUtf8Bytes(16)));
        signedState.setSigSet(sigSet);
        final Path signatureSetFile = testDirectory.resolve(SIGNATURE_SET_FILE_NAME);

        assertFalse(exists(signatureSetFile), "signature set file should not yet exist");

        VirtualMapState state = signedState.getState();
        stateLifecycleManager.initWithState(state);
        stateLifecycleManager.getMutableState().release();
        hashState(signedState);
        stateLifecycleManager.createSnapshot(signedState.getState(), testDirectory);
        writeSignatureSetFile(testDirectory, signedState);

        assertTrue(exists(signatureSetFile), "signature set file should be present");

        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final DeserializedSignedState deserializedSignedState =
                readState(testDirectory, configuration, stateLifecycleManager);
        hashState(deserializedSignedState.reservedSignedState().get());

        final VirtualMap.Metadata originalMetadata =
                signedState.getState().getRoot().getMetadata();
        final VirtualMap.Metadata loadedMetadata = deserializedSignedState
                .reservedSignedState()
                .get()
                .getState()
                .getRoot()
                .getMetadata();

        assertEquals(originalMetadata, loadedMetadata, "metadata should be equal");

        assertNotNull(deserializedSignedState.originalHash(), "hash should not be null");
        assertEquals(signedState.getState().getHash(), deserializedSignedState.originalHash(), "hash should match");
        assertEquals(
                signedState.getState().getHash(),
                deserializedSignedState.reservedSignedState().get().getState().getHash(),
                "hash should match");
        assertNotSame(
                signedState, deserializedSignedState.reservedSignedState().get(), "state should be a different object");
        state.release();
        deserializedSignedState.reservedSignedState().get().getState().release();
    }

    @Test
    @DisplayName("writeSavedStateToDisk() Test")
    void writeSavedStateToDiskTest() throws IOException {
        final SignedState signedState = new RandomSignedStateGenerator()
                .setSoftwareVersion(platformVersion)
                .build();
        final Path directory = testDirectory.resolve("state");
        stateLifecycleManager.initWithState(signedState.getState());

        final Path hashInfoFile = directory.resolve(HASH_INFO_FILE_NAME);
        final Path settingsUsedFile = directory.resolve("settingsUsed.txt");
        final Path addressBookFile = directory.resolve(ACTIVE_ROSTER_FILE_NAME);
        final Path consensusSnapshotFile = directory.resolve(CONSENSUS_SNAPSHOT_FILE_NAME);

        throwIfFileExists(hashInfoFile, settingsUsedFile, directory);
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        // Leave the signed state as the only holder of the state, so the state is released along with it
        stateLifecycleManager.getLatestImmutableState().release();

        try (final ReservedSignedState reservedSignedState = signedState.reserve("test")) {
            writeSignedStateToDisk(
                    configuration,
                    fileSystemManager,
                    NodeId.of(0),
                    directory,
                    StateToDiskReason.PERIODIC_SNAPSHOT,
                    reservedSignedState,
                    stateLifecycleManager);
        }

        assertTrue(exists(hashInfoFile), "hash info file should exist");
        assertTrue(exists(settingsUsedFile), "settings used file should exist");
        assertTrue(exists(addressBookFile), "address book file should exist");
        assertTrue(exists(consensusSnapshotFile), "consensus snapshot file should exist");

        stateLifecycleManager.getMutableState().release();
    }

    @Test
    @DisplayName("writeSignedStateToDisk() snapshots a periodic state synchronously and leaves the reservation open")
    void writeSignedStateToDiskKeepsReservationTest() throws IOException {
        final SignedState signedState = new RandomSignedStateGenerator()
                .setSoftwareVersion(platformVersion)
                .build();
        signedState.markAsStateToSave(StateToDiskReason.PERIODIC_SNAPSHOT);
        stateLifecycleManager.initWithState(signedState.getState());
        stateLifecycleManager.getLatestImmutableState().release();
        final Path directory = testDirectory.resolve("state");

        // An asynchronous snapshot couldn't complete while the state is reserved, so this would time out
        try (final ReservedSignedState reservedSignedState = signedState.reserve("test")) {
            writeSignedStateToDisk(
                    new TestConfigBuilder().getOrCreateConfig(),
                    fileSystemManager,
                    NodeId.of(0),
                    directory,
                    StateToDiskReason.PERIODIC_SNAPSHOT,
                    reservedSignedState,
                    stateLifecycleManager);

            assertFalse(reservedSignedState.isClosed(), "the reservation should be left to the caller");
        }

        assertTrue(exists(directory.resolve(STATE_METADATA_FILE)), "the state snapshot should exist");
        stateLifecycleManager.getMutableState().release();
    }

    @Test
    @DisplayName("WriteStateTask completes an async snapshot without the state once it is released")
    void writeStateTaskAsyncTest() throws IOException {
        final SignedState signedState = spy(new RandomSignedStateGenerator()
                .setSoftwareVersion(platformVersion)
                .build());
        signedState.markAsStateToSave(StateToDiskReason.PERIODIC_SNAPSHOT);
        stateLifecycleManager.initWithState(signedState.getState());
        // The async snapshot is written when the state is flushed, which needs every reference to it released
        stateLifecycleManager.getLatestImmutableState().release();
        final Path directory = testDirectory.resolve("state");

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
        doAnswer(recordReadAfterRelease).when(signedState).getState();

        try (final WriteStateTask writeStateTask = new WriteStateTask(
                new TestConfigBuilder().getOrCreateConfig(), fileSystemManager, NodeId.of(0), stateLifecycleManager)) {
            try (reservedSignedState) {
                writeStateTask.start(reservedSignedState, directory, StateToDiskReason.PERIODIC_SNAPSHOT);
            }
            writeStateTask.complete();
        }

        assertFalse(readAfterRelease.get(), "the state should not be read after the reservation is released");
        assertTrue(exists(directory.resolve(HASH_INFO_FILE_NAME)), "hash info file should exist");
        assertTrue(exists(directory.resolve(STATE_METADATA_FILE)), "the state snapshot should exist");
        stateLifecycleManager.getMutableState().release();
    }

    @Test
    @DisplayName("Closing an incomplete WriteStateTask cancels the async snapshot and writes nothing")
    void closeIncompleteWriteStateTaskTest() throws IOException {
        final SignedState signedState = new RandomSignedStateGenerator()
                .setSoftwareVersion(platformVersion)
                .build();
        signedState.markAsStateToSave(StateToDiskReason.PERIODIC_SNAPSHOT);
        stateLifecycleManager.initWithState(signedState.getState());
        stateLifecycleManager.getLatestImmutableState().release();
        final VirtualMap virtualMap = signedState.getState().getRoot();
        final Path directory = testDirectory.resolve("state");

        // Capture the temporary directory the task writes to
        final FileSystemManager spiedFileSystemManager = spy(fileSystemManager);
        final AtomicReference<Path> tmpDirectory = new AtomicReference<>();
        doAnswer(invocation -> {
                    final Path path = (Path) invocation.callRealMethod();
                    tmpDirectory.set(path);
                    return path;
                })
                .when(spiedFileSystemManager)
                .resolveNewTemp();

        final ReservedSignedState reservedSignedState = signedState.reserve("test");
        final WriteStateTask writeStateTask = new WriteStateTask(
                new TestConfigBuilder().getOrCreateConfig(),
                spiedFileSystemManager,
                NodeId.of(0),
                stateLifecycleManager);
        writeStateTask.start(reservedSignedState, directory, StateToDiskReason.PERIODIC_SNAPSHOT);
        // Closed before the release, so the snapshot is cancelled before the state can be flushed
        writeStateTask.close();
        reservedSignedState.close();
        assertTimeoutPreemptively(Duration.ofSeconds(30), virtualMap::waitUntilFlushed);

        assertFalse(exists(directory), "an incomplete state should not be written");
        // If the cancellation didn't reach the virtual map, the flush would write the snapshot there
        assertFalse(exists(tmpDirectory.get()), "the cancelled snapshot should not be written");
        stateLifecycleManager.getMutableState().release();
    }
}
