// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.platformstate;

import static org.hiero.base.utility.test.fixtures.RandomUtils.nextInt;
import static org.hiero.consensus.platformstate.PbjConverter.toPbjPlatformState;
import static org.hiero.consensus.platformstate.PbjConverterTest.randomPlatformState;
import static org.hiero.consensus.platformstate.V0540PlatformStateSchema.PLATFORM_STATE_STATE_ID;
import static org.hiero.consensus.platformstate.V0540PlatformStateSchema.PLATFORM_STATE_STATE_LABEL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.platform.state.PlatformState;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.merkledb.test.fixtures.MerkleDbTestUtils;
import com.swirlds.state.merkle.StateUtils;
import com.swirlds.state.merkle.StateValue;
import com.swirlds.state.merkle.StateValue.StateValueCodec;
import com.swirlds.state.merkle.vm.VirtualMapWritableSingletonState;
import com.swirlds.state.spi.WritableStates;
import com.swirlds.state.test.fixtures.merkle.VirtualMapUtils;
import com.swirlds.virtualmap.VirtualMap;
import java.nio.file.Path;
import java.time.Instant;
import org.hiero.base.crypto.test.fixtures.CryptoRandomUtils;
import org.hiero.base.file.FileSystemManager;
import org.hiero.base.utility.test.fixtures.Randotron;
import org.hiero.base.utility.test.fixtures.file.TestFileSystemManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WritablePlatformStateStoreTest {

    @TempDir
    static Path tempDir;

    private static FileSystemManager fileSystemManager;

    @BeforeAll
    static void setupFileSystemManager() {
        fileSystemManager = new TestFileSystemManager(tempDir);
    }

    @Mock
    private WritableStates writableStates;

    private WritablePlatformStateStore store;

    private Randotron randotron;
    private VirtualMap virtualMap;

    @BeforeEach
    void setUp() {
        randotron = Randotron.create();

        virtualMap = VirtualMapUtils.createVirtualMap(fileSystemManager, 1);

        final Bytes key = StateUtils.getStateKeyForSingleton(PLATFORM_STATE_STATE_ID);
        final StateValue<PlatformState> value = StateUtils.getStateValueForSingleton(
                PLATFORM_STATE_STATE_ID, toPbjPlatformState(randomPlatformState(randotron)));

        final Codec<PlatformState> codec = PlatformState.PROTOBUF;
        final Codec<StateValue<PlatformState>> stateValueCodec = new StateValueCodec<>(PLATFORM_STATE_STATE_ID, codec);
        virtualMap.put(key, value, stateValueCodec);

        when(writableStates.<PlatformState>getSingleton(PLATFORM_STATE_STATE_ID))
                .thenReturn(new VirtualMapWritableSingletonState<>(
                        PLATFORM_STATE_STATE_ID, PLATFORM_STATE_STATE_LABEL, codec, virtualMap));
        store = new WritablePlatformStateStore(writableStates);
    }

    @Test
    void verifyCreationSoftwareVersion() {
        final var version = nextInt(1, 100);
        store.setCreationSoftwareVersion(
                SemanticVersion.newBuilder().major(version).build());
        assertEquals(version, store.getCreationSoftwareVersion().major());
    }

    @Test
    void verifyRound() {
        final var round = nextInt(1, 100);
        store.setRound(round);
        assertEquals(round, store.getRound());
    }

    @Test
    void verifyLegacyRunningEventHash() {
        final var hash = CryptoRandomUtils.randomHash();
        store.setLegacyRunningEventHash(hash);
        assertEquals(hash, store.getLegacyRunningEventHash());
    }

    @Test
    void verifyConsensusTimestamp() {
        final var consensusTimestamp = Instant.now();
        store.setConsensusTimestamp(consensusTimestamp);
        assertEquals(consensusTimestamp, store.getConsensusTimestamp());
    }

    @Test
    void verifyRoundsNonAncient() {
        final var roundsNonAncient = nextInt(1, 100);
        store.setRoundsNonAncient(roundsNonAncient);
        assertEquals(roundsNonAncient, store.getRoundsNonAncient());
    }

    @Test
    void verifySnapshot() {
        final var platformState = randomPlatformState(randotron);
        store.setSnapshot(platformState.getSnapshot());
        assertEquals(platformState.getSnapshot(), store.getSnapshot());
    }

    @Test
    void verifyFreezeTime() {
        final var freezeTime = Instant.now();
        store.setFreezeTime(freezeTime);
        assertEquals(freezeTime, store.getFreezeTime());
    }

    @Test
    void verifyLastFrozenTime() {
        final var lastFrozenTime = Instant.now();
        store.setLastFrozenTime(lastFrozenTime);
        assertEquals(lastFrozenTime, store.getLastFrozenTime());
    }

    @Test
    void verifyEventCutoverMinBirthRound() {
        final var eventCutoverMinBirthRound = nextInt(1, 100);
        store.setEventCutoverMinBirthRound(eventCutoverMinBirthRound);
        assertEquals(eventCutoverMinBirthRound, store.getEventCutoverMinBirthRound());
    }

    @AfterEach
    void tearDown() {
        virtualMap.release();
        MerkleDbTestUtils.assertAllDatabasesClosed();
    }
}
