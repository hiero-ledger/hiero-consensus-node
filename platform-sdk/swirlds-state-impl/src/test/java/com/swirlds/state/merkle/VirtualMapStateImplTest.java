// SPDX-License-Identifier: Apache-2.0
package com.swirlds.state.merkle;

import static com.swirlds.merkledb.test.fixtures.MerkleDbTestUtils.assertAllDatabasesClosed;
import static com.swirlds.state.StateChangeListener.StateType.MAP;
import static com.swirlds.state.StateChangeListener.StateType.QUEUE;
import static com.swirlds.state.StateChangeListener.StateType.SINGLETON;
import static com.swirlds.state.test.fixtures.merkle.VirtualMapStateTestUtils.createTestState;
import static com.swirlds.virtualmap.MerklePathUtils.INVALID_PATH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.hiero.base.crypto.Cryptography.NULL_HASH;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.state.MutabilityException;
import com.swirlds.state.StateChangeListener;
import com.swirlds.state.binary.MerkleProof;
import com.swirlds.state.binary.QueueState;
import com.swirlds.state.binary.SiblingHash;
import com.swirlds.state.lifecycle.StateDefinition;
import com.swirlds.state.lifecycle.StateMetadata;
import com.swirlds.state.spi.CommittableWritableStates;
import com.swirlds.state.spi.ReadableKVState;
import com.swirlds.state.spi.ReadableQueueState;
import com.swirlds.state.spi.ReadableSingletonState;
import com.swirlds.state.spi.ReadableStates;
import com.swirlds.state.spi.WritableKVState;
import com.swirlds.state.spi.WritableQueueState;
import com.swirlds.state.spi.WritableSingletonState;
import com.swirlds.state.spi.WritableStates;
import com.swirlds.state.test.fixtures.StateTestBase;
import com.swirlds.state.test.fixtures.merkle.MerkleTestBase;
import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.Mnemonics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class VirtualMapStateImplTest extends MerkleTestBase {

    private VirtualMapStateImpl virtualMapState;

    /**
     * Start with an empty Virtual Map State, but with the "fruit" map and metadata created and ready to
     * be added.
     */
    @BeforeEach
    void setUp() {
        virtualMapState = createTestState();
    }

    @Nested
    @DisplayName("Service Registration Tests")
    final class RegistrationTest {
        @Test
        @DisplayName("Adding a null service metadata will throw an NPE")
        void addingNullServiceMetaDataThrows() {
            //noinspection ConstantConditions
            assertThatThrownBy(() -> virtualMapState.initializeState(null)).isInstanceOf(NullPointerException.class);
        }

        @Test
        @DisplayName("Adding a singleton service")
        void addingSingletonService() {
            // Given a singleton
            setupSingletonCountry();
            final int singletonStateId = countryMetadata.stateDefinition().stateId();

            // When added to the state
            virtualMapState.initializeState(countryMetadata);

            // Then we can see it in the state
            assertThat(virtualMapState.getServices().size()).isEqualTo(1);
            assertTrue(virtualMapState.getServices().containsKey(countryMetadata.serviceName()));
            assertDoesNotThrow(() -> virtualMapState
                    .getReadableStates(countryMetadata.serviceName())
                    .getSingleton(singletonStateId));
            assertDoesNotThrow(() -> virtualMapState
                    .getWritableStates(countryMetadata.serviceName())
                    .getSingleton(singletonStateId));
        }

        @Test
        @DisplayName("Adding a queue service")
        void addingQueueService() {
            // Given a queue
            setupSteamQueue();
            final int queueStateId = steamMetadata.stateDefinition().stateId();

            // When added to the state
            virtualMapState.initializeState(steamMetadata);

            // Then we can see it in the state
            assertThat(virtualMapState.getServices().size()).isEqualTo(1);
            assertTrue(virtualMapState.getServices().containsKey(steamMetadata.serviceName()));
            assertDoesNotThrow(() -> virtualMapState
                    .getReadableStates(steamMetadata.serviceName())
                    .getQueue(queueStateId)
                    .peek());
            assertDoesNotThrow(() -> virtualMapState
                    .getWritableStates(steamMetadata.serviceName())
                    .getQueue(queueStateId)
                    .peek());
        }

        @Test
        @DisplayName("Adding a k/v service")
        void addingKvService() {
            // Given a virtual map
            setupFruitVirtualMap();
            final int kvStateId = fruitMetadata.stateDefinition().stateId();

            // When added to the state
            virtualMapState.initializeState(fruitMetadata);

            // Then we can see it in the state
            assertThat(virtualMapState.getServices().size()).isEqualTo(1);
            assertTrue(virtualMapState.getServices().containsKey(fruitMetadata.serviceName()));
            assertDoesNotThrow(() -> virtualMapState
                    .getReadableStates(fruitMetadata.serviceName())
                    .get(kvStateId));
            assertDoesNotThrow(() -> virtualMapState
                    .getWritableStates(fruitMetadata.serviceName())
                    .get(kvStateId));
        }

        @Test
        @DisplayName("Adding the same service twice with two different metadata replaces the metadata")
        void addingServiceTwiceWithDifferentMetadata() {
            // Given an empty merkle tree, when I add the same node twice but with different
            // metadata,
            setupFruitVirtualMap();
            final var fruitVirtualMetadata2 = new StateMetadata<>(
                    StateTestBase.FIRST_SERVICE,
                    StateDefinition.keyValue(
                            FRUIT_STATE_ID, FRUIT_STATE_KEY, ProtoBytes.PROTOBUF, ProtoBytes.PROTOBUF));

            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(fruitVirtualMetadata2);

            // Then the original node is kept and the second node ignored
            assertThat(virtualMapState.getServices().size()).isEqualTo(1);
            assertTrue(virtualMapState.getServices().containsKey(fruitMetadata.serviceName()));
            assertTrue(virtualMapState
                    .getServices()
                    .get(fruitMetadata.serviceName())
                    .containsKey(FRUIT_STATE_ID));
        }
    }

    @Nested
    @DisplayName("Remove Tests")
    final class RemoveTest {
        @Test
        @DisplayName("You cannot remove with a null service name")
        void usingNullServiceNameToRemoveThrows() {
            //noinspection ConstantConditions
            assertThatThrownBy(() -> virtualMapState.removeServiceState(null, StateTestBase.FRUIT_STATE_ID))
                    .isInstanceOf(NullPointerException.class);
        }

        @Test
        @DisplayName("Removing an unknown service name does nothing")
        void removeWithUnknownServiceName() {
            // Given a virtual map state with a random service
            setupFruitVirtualMap();
            virtualMapState.initializeState(fruitMetadata);
            final var stateMetadataSize = virtualMapState
                    .getServices()
                    .get(fruitMetadata.serviceName())
                    .size();
            final var writableStatesSize = virtualMapState
                    .getReadableStates(fruitMetadata.serviceName())
                    .size();

            // When you try to remove an unknown service
            virtualMapState.removeServiceState(UNKNOWN_SERVICE, FRUIT_STATE_ID);

            // It has no effect on anything
            assertThat(virtualMapState
                            .getServices()
                            .get(fruitMetadata.serviceName())
                            .size())
                    .isEqualTo(stateMetadataSize);
            assertThat(virtualMapState
                            .getWritableStates(fruitMetadata.serviceName())
                            .size())
                    .isEqualTo(writableStatesSize);
        }

        @Test
        @DisplayName("Removing an unknown state key does nothing")
        void removeWithUnknownStateKey() {
            // Given a virtual map state with a random service
            setupFruitVirtualMap();
            virtualMapState.initializeState(fruitMetadata);
            final var stateMetadataSize = virtualMapState
                    .getServices()
                    .get(fruitMetadata.serviceName())
                    .size();
            final var writableStatesSize = virtualMapState
                    .getWritableStates(fruitMetadata.serviceName())
                    .size();

            // When you try to remove an unknown service
            virtualMapState.removeServiceState(FIRST_SERVICE, UNKNOWN_STATE_ID);

            // It has no effect on anything
            assertThat(virtualMapState
                            .getServices()
                            .get(fruitMetadata.serviceName())
                            .size())
                    .isEqualTo(stateMetadataSize);
            assertThat(virtualMapState
                            .getWritableStates(fruitMetadata.serviceName())
                            .size())
                    .isEqualTo(writableStatesSize);
        }

        @Test
        @DisplayName("Calling `remove` removes the right service")
        void remove() {
            // Given a virtual map state with a first service
            setupFruitVirtualMap();
            virtualMapState.initializeState(fruitMetadata);

            // When you try to remove a first service
            virtualMapState.removeServiceState(FIRST_SERVICE, FRUIT_STATE_ID);

            // First service would be removed
            assertThat(virtualMapState
                            .getServices()
                            .get(fruitMetadata.serviceName())
                            .size())
                    .isEqualTo(0);
            assertThat(virtualMapState
                            .getWritableStates(fruitMetadata.serviceName())
                            .size())
                    .isEqualTo(0);
        }
    }

    @Nested
    @DisplayName("ReadableStates Tests")
    final class ReadableStatesTest {
        @BeforeEach
        void setUp() {
            // calling below setup methods only for metadata init
            // FUTURE WORK: refactor after MerkleStateRootTest will be removed
            setupFruitVirtualMap();
            setupSingletonCountry();
            setupSteamQueue();

            // adding k/v and singleton states directly to the virtual map
            final var virtualMap = virtualMapState.getRoot();
            addKvState(virtualMap, fruitMetadata, A_KEY, APPLE);
            addKvState(virtualMap, fruitMetadata, B_KEY, BANANA);
            addSingletonState(virtualMap, countryMetadata, GHANA);

            // adding queue state via State API, to init the QueueState
            virtualMapState.initializeState(steamMetadata);
            final var writableStates = virtualMapState.getWritableStates(FIRST_SERVICE);
            writableStates.getQueue(STEAM_STATE_ID).add(ART);
            ((CommittableWritableStates) writableStates).commit();
        }

        @Test
        @DisplayName("Getting ReadableStates on an unknown service returns an empty entity")
        void unknownServiceNameUsingReadableStates() {
            final var states = virtualMapState.getReadableStates(UNKNOWN_SERVICE);
            assertThat(states).isNotNull();
            assertThat(states.isEmpty()).isTrue();
        }

        @Test
        @DisplayName("Reading an unknown state on ReadableStates should throw IAE")
        void unknownState() {
            // Given a State with the fruit and animal and country states
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            // When we get the ReadableStates
            final var states = virtualMapState.getReadableStates(FIRST_SERVICE);

            // Then query it for an unknown state and get an IAE
            assertThatThrownBy(() -> states.get(UNKNOWN_STATE_ID)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("Read a virtual map")
        void readVirtualMap() {
            try {
                // Given a State with the fruit virtual map
                virtualMapState.initializeState(fruitMetadata);

                // When we get the ReadableStates
                final var states = virtualMapState.getReadableStates(FIRST_SERVICE);

                // Then it isn't null
                assertThat(states.get(FRUIT_STATE_ID)).isNotNull();
            } finally {
                fruitVirtualMap.release();
            }
        }

        @Test
        @DisplayName("Contains is true for all states in stateKeys and false for unknown ones")
        void contains() {
            // Given a State with the fruit and animal and country and steam states
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            // When we get the ReadableStates and the state keys
            final var states = virtualMapState.getReadableStates(FIRST_SERVICE);
            final var stateIds = states.stateIds();

            // Then we find "contains" is true for every state in stateIds
            assertThat(stateIds).hasSize(3);
            for (final var stateId : stateIds) {
                assertThat(states.contains(stateId)).isTrue();
            }

            // And we find other nonsense states are false for contains
            assertThat(states.contains(UNKNOWN_STATE_ID)).isFalse();
        }

        @Test
        @DisplayName("Getting the same readable state twice returns the same instance")
        void getReturnsSameInstanceIfCalledTwice() {
            // Given a State with the fruit and the ReadableStates for it
            virtualMapState.initializeState(fruitMetadata);
            final var states = virtualMapState.getReadableStates(FIRST_SERVICE);

            // When we call get twice
            final var kvState1 = states.get(FRUIT_STATE_ID);
            final var kvState2 = states.get(FRUIT_STATE_ID);

            // Then we must find both variables are the same instance
            assertThat(kvState1).isSameAs(kvState2);
        }

        @Test
        @DisplayName("Getting ReadableStates on a known service returns an object with all the state")
        void knownServiceNameUsingReadableStates() {
            // Given a State with the fruit and animal and country states
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            // When we get the ReadableStates
            final var states = virtualMapState.getReadableStates(FIRST_SERVICE);

            // Then query it, we find the data we expected to find
            assertThat(states).isNotNull();
            assertThat(states.isEmpty()).isFalse();
            assertThat(states.size()).isEqualTo(3); // fruit and country and steam

            final ReadableKVState<ProtoBytes, ProtoBytes> fruitState = states.get(FRUIT_STATE_ID);
            assertFruitState(fruitState);

            final ReadableSingletonState<ProtoBytes> countryState = states.getSingleton(COUNTRY_STATE_ID);
            assertCountryState(countryState);

            final ReadableQueueState<ProtoBytes> steamState = states.getQueue(STEAM_STATE_ID);
            assertSteamState(steamState);

            // And the states we got back CANNOT be cast to WritableState
            assertThatThrownBy(
                            () -> { //noinspection rawtypes
                                final var ignored = (WritableKVState) fruitState;
                            })
                    .isInstanceOf(ClassCastException.class);

            assertThatThrownBy(
                            () -> { //noinspection rawtypes
                                final var ignored = (WritableSingletonState) countryState;
                            })
                    .isInstanceOf(ClassCastException.class);

            assertThatThrownBy(
                            () -> { //noinspection rawtypes
                                final var ignored = (WritableQueueState) steamState;
                            })
                    .isInstanceOf(ClassCastException.class);
        }

        private static void assertFruitState(ReadableKVState<ProtoBytes, ProtoBytes> fruitState) {
            assertThat(fruitState).isNotNull();
            assertThat(fruitState.get(A_KEY)).isSameAs(APPLE);
            assertThat(fruitState.get(B_KEY)).isSameAs(BANANA);
            assertThat(fruitState.get(C_KEY)).isNull();
            assertThat(fruitState.get(D_KEY)).isNull();
            assertThat(fruitState.get(E_KEY)).isNull();
            assertThat(fruitState.get(F_KEY)).isNull();
            assertThat(fruitState.get(G_KEY)).isNull();
        }

        private void assertCountryState(ReadableSingletonState<ProtoBytes> countryState) {
            assertThat(countryState.getStateId()).isEqualTo(COUNTRY_STATE_ID);
            assertThat(countryState.get()).isEqualTo(GHANA);
        }

        private void assertSteamState(ReadableQueueState<ProtoBytes> steamState) {
            assertThat(steamState.getStateId()).isEqualTo(STEAM_STATE_ID);
            assertThat(steamState.peek()).isEqualTo(ART);
        }
    }

    @Nested
    @DisplayName("WritableStates Tests")
    final class WritableStatesTest {

        @BeforeEach
        void setUp() {
            // calling below setup methods only for metadata init
            // FUTURE WORK: refactor after MerkleStateRootTest will be removed
            setupFruitVirtualMap();
            setupSingletonCountry();
            setupSteamQueue();

            // adding k/v and singleton states directly to the virtual map
            final var virtualMap = virtualMapState.getRoot();
            addKvState(virtualMap, fruitMetadata, A_KEY, APPLE);
            addKvState(virtualMap, fruitMetadata, B_KEY, BANANA);
            addSingletonState(virtualMap, countryMetadata, GHANA);

            // adding queue state via State API, to init the QueueState
            virtualMapState.initializeState(steamMetadata);
            final var writableStates = virtualMapState.getWritableStates(FIRST_SERVICE);
            writableStates.getQueue(STEAM_STATE_ID).add(ART);
            ((CommittableWritableStates) writableStates).commit();
        }

        @Test
        @DisplayName("Getting WritableStates on an unknown service returns an empty entity")
        void unknownServiceNameUsingWritableStates() {
            final var states = virtualMapState.getWritableStates(UNKNOWN_SERVICE);
            assertThat(states).isNotNull();
            assertThat(states.isEmpty()).isTrue();
        }

        @Test
        @DisplayName("Reading an unknown state on WritableState should throw IAE")
        void unknownState() {
            // Given a State with the fruit and animal and country states
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            // When we get the WritableStates
            final var states = virtualMapState.getWritableStates(FIRST_SERVICE);

            // Then query it for an unknown state and get an IAE
            assertThatThrownBy(() -> states.get(UNKNOWN_STATE_ID)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("Read a virtual map")
        void readVirtualMap() {
            try {
                // Given a State with the fruit virtual map
                virtualMapState.initializeState(fruitMetadata);

                // When we get the WritableStates
                final var states = virtualMapState.getWritableStates(FIRST_SERVICE);

                // Then it isn't null
                assertThat(states.get(FRUIT_STATE_ID)).isNotNull();
            } finally {
                fruitVirtualMap.release();
            }
        }

        @Test
        @DisplayName("Contains is true for all states in stateKeys and false for unknown ones")
        void contains() {
            // Given a State with the fruit and animal and country states
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            // When we get the WritableStates and the state keys
            final var states = virtualMapState.getWritableStates(FIRST_SERVICE);
            final var stateIds = states.stateIds();

            // Then we find "contains" is true for every state in stateIds
            assertThat(stateIds).hasSize(3);
            for (final var stateId : stateIds) {
                assertThat(states.contains(stateId)).isTrue();
            }

            // And we find other nonsense states are false for contains
            assertThat(states.contains(UNKNOWN_STATE_ID)).isFalse();
        }

        @Test
        @DisplayName("Getting the same writable state twice returns the same instance")
        void getReturnsSameInstanceIfCalledTwice() {
            // Given a State with the fruit and the WritableStates for it
            virtualMapState.initializeState(fruitMetadata);
            final var states = virtualMapState.getWritableStates(FIRST_SERVICE);

            // When we call get twice
            final var kvState1 = states.get(FRUIT_STATE_ID);
            final var kvState2 = states.get(FRUIT_STATE_ID);

            // Then we must find both variables are the same instance
            assertThat(kvState1).isSameAs(kvState2);
        }

        @Test
        @DisplayName("Getting WritableStates on a known service returns an object with all the state")
        void knownServiceNameUsingWritableStates() {
            // Given a State with the fruit and animal and country states
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            // When we get the WritableStates
            final var states = virtualMapState.getWritableStates(FIRST_SERVICE);

            // We find the data we expected to find
            assertThat(states).isNotNull();
            assertThat(states.isEmpty()).isFalse();
            assertThat(states.size()).isEqualTo(3);

            final WritableKVState<ProtoBytes, ProtoBytes> fruitStates = states.get(FRUIT_STATE_ID);
            assertThat(fruitStates).isNotNull();

            final var countryState = states.getSingleton(COUNTRY_STATE_ID);
            assertThat(countryState).isNotNull();

            final var steamState = states.getQueue(STEAM_STATE_ID);
            assertThat(steamState).isNotNull();

            // And the states we got back are writable
            fruitStates.put(C_KEY, CHERRY);
            assertThat(fruitStates.get(C_KEY)).isSameAs(CHERRY);
            countryState.put(ESTONIA);
            assertThat(countryState.get()).isEqualTo(ESTONIA);
        }
    }

    @Nested
    @DisplayName("Concurrent Access Tests")
    final class ConcurrentAccessTest {
        private static final int THREADS = 8;
        private static final int ROUNDS = 200;

        @BeforeEach
        void setUp() {
            setupFruitVirtualMap();
            setupSingletonCountry();
            setupSteamQueue();

            final var virtualMap = virtualMapState.getRoot();
            addKvState(virtualMap, fruitMetadata, A_KEY, APPLE);
            addSingletonState(virtualMap, countryMetadata, GHANA);
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);
        }

        @Test
        @DisplayName("Threads sharing a ReadableStates all get the same state instances")
        void concurrentReadersShareStateInstances() throws Exception {
            final ExecutorService executor = Executors.newFixedThreadPool(THREADS);
            try {
                for (int round = 0; round < ROUNDS; round++) {
                    // initializeState replaces the cached ReadableStates, so every round starts with empty
                    // per-state instance maps that all threads then fill at the same time
                    virtualMapState.initializeState(fruitMetadata);
                    final ReadableStates states = virtualMapState.getReadableStates(FIRST_SERVICE);
                    final CyclicBarrier barrier = new CyclicBarrier(THREADS);
                    final List<Future<Object[]>> futures = new ArrayList<>();
                    for (int t = 0; t < THREADS; t++) {
                        futures.add(executor.submit(() -> {
                            barrier.await();
                            return new Object[] {
                                states.get(FRUIT_STATE_ID),
                                states.getSingleton(COUNTRY_STATE_ID),
                                states.getQueue(STEAM_STATE_ID)
                            };
                        }));
                    }
                    final Object[] first = futures.getFirst().get(10, TimeUnit.SECONDS);
                    for (final Future<Object[]> future : futures) {
                        final Object[] result = future.get(10, TimeUnit.SECONDS);
                        for (int i = 0; i < first.length; i++) {
                            assertSame(first[i], result[i], "round " + round + ": two state instances created");
                        }
                    }
                    assertSame(first[0], states.get(FRUIT_STATE_ID));
                    assertSame(first[1], states.getSingleton(COUNTRY_STATE_ID));
                    assertSame(first[2], states.getQueue(STEAM_STATE_ID));
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Nested
    @DisplayName("Copy Tests")
    final class CopyTest {
        @Test
        @DisplayName("Cannot call copy on original after copy")
        void callCopyTwiceOnOriginalThrows() {
            final var stateRootCopy = virtualMapState.copy();
            assertThatThrownBy(virtualMapState::copy).isInstanceOf(MutabilityException.class);
            stateRootCopy.release();
        }

        @Test
        @DisplayName("Cannot call putServiceStateIfAbsent on original after copy")
        void addServiceOnOriginalAfterCopyThrows() {
            setupFruitVirtualMap();
            final var stateRootCopy = virtualMapState.copy();
            assertThatThrownBy(() -> virtualMapState.initializeState(fruitMetadata))
                    .isInstanceOf(MutabilityException.class);
            stateRootCopy.release();
        }

        @Test
        @DisplayName("Cannot call removeServiceState on original after copy")
        void removeServiceOnOriginalAfterCopyThrows() {
            setupFruitVirtualMap();
            virtualMapState.initializeState(fruitMetadata);
            final var stateRootCopy = virtualMapState.copy();
            assertThatThrownBy(() -> virtualMapState.removeServiceState(FIRST_SERVICE, FRUIT_STATE_ID))
                    .isInstanceOf(MutabilityException.class);
            stateRootCopy.release();
        }

        @Test
        @DisplayName("Cannot call createWritableStates on original after copy")
        void createWritableStatesOnOriginalAfterCopyThrows() {
            final var stateRootCopy = virtualMapState.copy();
            assertThatThrownBy(() -> virtualMapState.getWritableStates(FRUIT_STATE_KEY))
                    .isInstanceOf(MutabilityException.class);
            stateRootCopy.release();
        }
    }

    @Nested
    @DisplayName("with registered listeners")
    class WithRegisteredListeners {
        @Mock
        private StateChangeListener kvListener;

        @Mock
        private StateChangeListener singletonListener;

        @Mock
        private StateChangeListener queueListener;

        @BeforeEach
        void setUp() {
            given(kvListener.stateTypes()).willReturn(EnumSet.of(MAP));
            given(singletonListener.stateTypes()).willReturn(EnumSet.of(SINGLETON));
            given(queueListener.stateTypes()).willReturn(EnumSet.of(QUEUE));

            // calling below setup methods only for metadata init
            // FUTURE WORK: refactor after MerkleStateRootTest will be removed
            setupFruitVirtualMap();
            setupSingletonCountry();
            setupSteamQueue();

            // adding k/v and singleton states directly to the virtual map
            final var virtualMap = virtualMapState.getRoot();
            addKvState(fruitVirtualMap, fruitMetadata, C_KEY, CHERRY);
            addSingletonState(virtualMap, countryMetadata, FRANCE);

            // adding queue state via State API, to init the QueueState
            virtualMapState.initializeState(steamMetadata);
            final var writableStates = virtualMapState.getWritableStates(FIRST_SERVICE);
            writableStates.getQueue(STEAM_STATE_ID).add(ART);
            ((CommittableWritableStates) writableStates).commit();
        }

        @Test
        void appropriateListenersAreInvokedOnCommit() {
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            virtualMapState.registerCommitListener(kvListener);
            virtualMapState.registerCommitListener(singletonListener);
            virtualMapState.registerCommitListener(queueListener);

            final var states = virtualMapState.getWritableStates(FIRST_SERVICE);
            final var fruitState = states.get(FRUIT_STATE_ID);
            final var countryState = states.getSingleton(COUNTRY_STATE_ID);
            final var steamState = states.getQueue(STEAM_STATE_ID);

            fruitState.put(E_KEY, EGGPLANT);
            fruitState.remove(C_KEY);
            countryState.put(ESTONIA);
            steamState.poll();
            steamState.add(BIOLOGY);

            ((CommittableWritableStates) states).commit();

            verify(kvListener).mapUpdateChange(FRUIT_STATE_ID, E_KEY, EGGPLANT);
            verify(kvListener).mapDeleteChange(FRUIT_STATE_ID, C_KEY);
            verify(singletonListener).singletonUpdateChange(COUNTRY_STATE_ID, ESTONIA);
            verify(queueListener).queuePushChange(STEAM_STATE_ID, BIOLOGY);
            verify(queueListener).queuePopChange(STEAM_STATE_ID);

            verifyNoMoreInteractions(kvListener);
            verifyNoMoreInteractions(singletonListener);
            verifyNoMoreInteractions(queueListener);
        }

        @Test
        @DisplayName("Listeners registered after the writable states were created are invoked on commit")
        void listenersRegisteredOnExistingWritableStatesAreInvokedOnCommit() {
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);

            // the writable states and their state instances exist before the listeners are registered
            final var states = virtualMapState.getWritableStates(FIRST_SERVICE);
            final var fruitState = states.get(FRUIT_STATE_ID);
            final var countryState = states.getSingleton(COUNTRY_STATE_ID);
            final var steamState = states.getQueue(STEAM_STATE_ID);

            virtualMapState.registerCommitListener(kvListener);
            virtualMapState.registerCommitListener(singletonListener);
            virtualMapState.registerCommitListener(queueListener);

            fruitState.put(E_KEY, EGGPLANT);
            fruitState.remove(C_KEY);
            countryState.put(ESTONIA);
            steamState.poll();
            steamState.add(BIOLOGY);

            ((CommittableWritableStates) states).commit();

            verify(kvListener).mapUpdateChange(FRUIT_STATE_ID, E_KEY, EGGPLANT);
            verify(kvListener).mapDeleteChange(FRUIT_STATE_ID, C_KEY);
            verify(singletonListener).singletonUpdateChange(COUNTRY_STATE_ID, ESTONIA);
            verify(queueListener).queuePushChange(STEAM_STATE_ID, BIOLOGY);
            verify(queueListener).queuePopChange(STEAM_STATE_ID);

            verifyNoMoreInteractions(kvListener);
            verifyNoMoreInteractions(singletonListener);
            verifyNoMoreInteractions(queueListener);
        }

        @AfterEach
        void tearDown() {
            fruitVirtualMap.release();
        }
    }

    @Nested
    @DisplayName("Hashing test")
    class HashingTest {

        @BeforeEach
        void setUp() {
            // calling below setup methods only for metadata init
            // FUTURE WORK: refactor after MerkleStateRootTest will be removed
            setupFruitVirtualMap();
            setupSingletonCountry();
            setupSteamQueue();

            // adding k/v and singleton states directly to the virtual map
            final var virtualMap = virtualMapState.getRoot();
            addKvState(fruitVirtualMap, fruitMetadata, A_KEY, APPLE);
            addKvState(fruitVirtualMap, fruitMetadata, B_KEY, BANANA);
            addSingletonState(virtualMap, countryMetadata, GHANA);

            // Given a State with the fruit and animal and country states
            virtualMapState.initializeState(fruitMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(steamMetadata);
            // adding queue state via State API, to init the QueueState
            final var writableStates = virtualMapState.getWritableStates(FIRST_SERVICE);
            writableStates.getQueue(STEAM_STATE_ID).add(ART);
            ((CommittableWritableStates) writableStates).commit();
        }

        @Test
        @DisplayName("Calling getHash will perform hashing if needed")
        void hashByDefault() {
            assertNotNull(virtualMapState.getHash());
        }

        @Test
        @DisplayName("computeHash is doesn't work on mutable states")
        void calculateHashOnMutable() {
            assertThrows(IllegalStateException.class, virtualMapState::computeHash);
        }

        @Test
        @DisplayName("Hash is computed after computeHash invocation")
        void calculateHash() {
            final var stateRootCopy = virtualMapState.copy();
            virtualMapState.computeHash();
            assertNotNull(virtualMapState.getHash());
            stateRootCopy.release();
        }

        @Test
        @DisplayName("computeHash is idempotent")
        void calculateHash_idempotent() {
            final var stateRootCopy = virtualMapState.copy();
            virtualMapState.computeHash();
            Hash hash1 = virtualMapState.getHash();
            virtualMapState.computeHash();
            Hash hash2 = virtualMapState.getHash();
            assertSame(hash1, hash2);
            stateRootCopy.release();
        }
    }

    @Nested
    @DisplayName("Path lookup tests")
    class PathLookupTest {

        private VirtualMap virtualMap;

        @BeforeEach
        void setUp() {
            // Initialize metadata for all relevant states
            setupFruitVirtualMap();
            setupSingletonCountry();
            setupSteamQueue();
            virtualMap = virtualMapState.getRoot();
            virtualMapState.initializeState(steamMetadata);
            virtualMapState.initializeState(countryMetadata);
            virtualMapState.initializeState(fruitMetadata);

            addSingletonState(virtualMap, countryMetadata, GHANA);
            addKvState(virtualMap, fruitMetadata, A_KEY, APPLE);
            // Initialize a queue state and add three elements via the API to ensure QueueState is set up
            final WritableStates writable = virtualMapState.getWritableStates(FIRST_SERVICE);
            final WritableQueueState<ProtoBytes> queue = writable.getQueue(STEAM_STATE_ID);
            queue.add(ART);
            queue.add(BIOLOGY);
            queue.add(CHEMISTRY);
            ((CommittableWritableStates) writable).commit();
        }

        @Test
        @DisplayName("getSingletonPath returns path for existing singleton")
        void singletonPath_found() {

            // Expected path using records.findPath on the singleton key
            final long expected = virtualMapState
                    .getRoot()
                    .getRecords()
                    .findPath(StateUtils.getStateKeyForSingleton(COUNTRY_STATE_ID));

            final long actual = virtualMapState.getSingletonPath(COUNTRY_STATE_ID);
            assertThat(actual).isEqualTo(expected);
        }

        @Test
        @DisplayName("getSingletonPath returns path for existing singleton after state update")
        void singletonPath_found_after_update() {
            // releasing pre-created test fixtures, we're not going to need them
            virtualMapState.release();
            fruitVirtualMap.release();

            // create and prepare a new state
            virtualMapState = createTestState();
            setupFruitVirtualMap();
            setupSingletonCountry();
            virtualMap = virtualMapState.getRoot();
            virtualMapState.initializeState(steamMetadata);

            addSingletonState(virtualMap, countryMetadata, GHANA);

            final long initialPath = virtualMapState
                    .getRoot()
                    .getRecords()
                    .findPath(StateUtils.getStateKeyForSingleton(COUNTRY_STATE_ID));
            assertThat(initialPath).isEqualTo(1);

            addKvState(virtualMap, fruitMetadata, B_KEY, BANANA);
            addKvState(virtualMap, fruitMetadata, C_KEY, CHERRY);
            ((CommittableWritableStates) virtualMapState.getWritableStates(FIRST_SERVICE)).commit();

            // after the update of the state we expect the path of the singleton to be updated as well
            final long actual = virtualMapState.getSingletonPath(COUNTRY_STATE_ID);
            assertThat(actual).isEqualTo(initialPath + 2);
        }

        @Test
        @DisplayName("getSingletonPath returns invalid path for unkown singleton state ID")
        void singletonPath_unknownState() {
            final long actual = virtualMapState.getSingletonPath(rand.nextInt(65535));
            assertThat(actual).isEqualTo(INVALID_PATH);
        }

        @Test
        @DisplayName("getKvPath returns path for existing keyValue key")
        void kvPath_found() {
            final var kvKey = StateUtils.getStateKeyForKv(FRUIT_STATE_ID, A_KEY, ProtoBytes.PROTOBUF);
            final long expected = (virtualMapState.getRoot()).getRecords().findPath(kvKey);

            final long actualForBytes = virtualMapState.getKvPath(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(A_KEY));
            final long actualForObj = virtualMapState.getKvPath(FRUIT_STATE_ID, A_KEY, ProtoBytes.PROTOBUF);
            assertThat(actualForBytes).isEqualTo(expected);
            assertThat(actualForObj).isEqualTo(expected);
        }

        @Test
        @DisplayName("getKvPath lookup for non-existing key")
        void kvPath_notFound() {
            final long actual = virtualMapState.getKvPath(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(B_KEY));
            assertThat(actual).isEqualTo(INVALID_PATH);
        }

        @Test
        @DisplayName("getKvPath lookup for unknown state")
        void kvPath_unknownState() {
            final long actual = virtualMapState.getKvPath(rand.nextInt(65535), ProtoBytes.PROTOBUF.toBytes(A_KEY));
            assertThat(actual).isEqualTo(INVALID_PATH);
        }

        @Test
        @DisplayName("getQueueElementPath returns correct path for existing element and INVALID_PATH otherwise")
        void queueElementPath_foundAndNotFound() {
            final var firstIdxKey = StateUtils.getStateKeyForQueue(STEAM_STATE_ID, 1);
            // normally this shouldn't be happening as we don't delete values from VM directly.
            // This is needed to cover the case when VM returns null
            virtualMap.remove(firstIdxKey);

            final var thirdIdxKey = StateUtils.getStateKeyForQueue(STEAM_STATE_ID, 3);
            final var expectedPath = virtualMap.getRecords().findPath(thirdIdxKey);

            // Found case
            final long actualPathForBytes =
                    virtualMapState.getQueueElementPath(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(CHEMISTRY));
            assertThat(actualPathForBytes).isEqualTo(expectedPath);

            final long actualPathForObj =
                    virtualMapState.getQueueElementPath(STEAM_STATE_ID, CHEMISTRY, ProtoBytes.PROTOBUF);
            assertThat(actualPathForObj).isEqualTo(expectedPath);
        }

        @Test
        @DisplayName("getQueueElementPath returns INVALID_PATH for a not found value")
        void queueElementPath_notFound() {
            final long actual =
                    virtualMapState.getQueueElementPath(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(DISCIPLINE));
            assertThat(actual).isEqualTo(INVALID_PATH);
        }

        @Test
        @DisplayName("getQueueElementPath returns INVALID_PATH for unknown state")
        void queueElementPath_unknownState() {
            final int unknownStateId = rand.nextInt(65535);
            final long unknownStatePath =
                    virtualMapState.getQueueElementPath(unknownStateId, ProtoBytes.PROTOBUF.toBytes(CHEMISTRY));
            assertThat(unknownStatePath).isEqualTo(INVALID_PATH);
        }

        @Test
        @DisplayName("getHashByPath for existing path")
        void getHashByPath_existingPath() {
            // trigger hash calculation for the state
            Hash rootHash = virtualMapState.getHash();

            /*
                                             Tree configuration:
                                                  root (0)
                                       /                               \
                               hash(1)                                 hash (2)
                             /         \                                /       \
                      hash(3)           hash(4)                 Apple (5)        Queue state (6)
                    /    \               /    \
            Ghana(7)   Biology(8)  Art(9)    Chemistry (10)
            */
            assertThat(virtualMapState.getHashForPath(0)).isEqualTo(rootHash);
            for (int i = 1; i <= 10; i++) {
                assertNotNull(virtualMapState.getHashForPath(i));
            }
        }

        @Test
        @DisplayName("getHashByPath for non-existent path")
        void getHashByPath_nonExistentPath() {
            virtualMapState.getHash();
            assertNull(virtualMapState.getHashForPath(777));
        }

        @Test
        @DisplayName("getMerkleProof for non-existent path")
        void getMerkleProof_nonExistentPath() {
            virtualMapState.getHash();
            assertThat(virtualMapState.getMerkleProof(777)).isNull();
        }

        @Test
        @DisplayName("getMerkleProof returns correct proof for keyValue")
        void getMerkleProof_kv() throws ParseException {
            // Ensure the tree is hashed
            virtualMapState.getHash();

            // Compute the path for the KV entry (FRUIT: A_KEY -> APPLE)
            final long path = virtualMapState.getKvPath(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(A_KEY));
            assertThat(path).isNotEqualTo(INVALID_PATH);

            // Build expected state item content from the actual leaf record
            final VirtualMap vm = virtualMapState.getRoot();

            final VirtualLeafBytes leaf = vm.getRecords()
                    .findLeafRecord(StateUtils.getStateKeyForKv(FRUIT_STATE_ID, A_KEY, ProtoBytes.PROTOBUF));
            assertNotNull(leaf);

            // Get Merkle proof and verify state item content
            final MerkleProof proof = virtualMapState.getMerkleProof(path);
            final StateItem parsedStateItem =
                    StateItem.CODEC.parse(proof.stateItem().toReadableSequentialData());
            assertThat(parsedStateItem.key()).isEqualTo(leaf.keyBytes());
            assertThat(parsedStateItem.value()).isEqualTo(leaf.valueBytes());

            final List<SiblingHash> siblingHashes = proof.siblingHashes();

            // Siblings along the path from leaf(5) -> internal(2)
            assertThat(siblingHashes.size()).isEqualTo(2);

            assertThat(siblingHashes.get(0).hash()).isEqualTo(getHash(6));
            assertFalse(siblingHashes.get(0).isLeft());

            assertThat(siblingHashes.get(1).hash()).isEqualTo(getHash(1));
            assertTrue(siblingHashes.get(1).isLeft());

            // Parent hashes leaf(5) -> internal(2) -> root(0)
            final List<Hash> innerParentHashes = proof.innerParentHashes();
            // hash of leaf (Apple, 5)
            assertThat(innerParentHashes.get(0)).isEqualTo(getHash(5));
            // hash of internal(2)
            assertThat(innerParentHashes.get(1)).isEqualTo(getHash(2));
            // root hash
            assertThat(innerParentHashes.get(2)).isEqualTo(virtualMap.getHash());

            // Verify hashes

            // hash(5) + hash (6) == hash(2)
            assertThat(hash(innerParentHashes.get(0), siblingHashes.get(0).hash()))
                    .isEqualTo(innerParentHashes.get(1));
            // hash(1) + hash (2) == root hash
            assertThat(hash(siblingHashes.get(1).hash(), innerParentHashes.get(1)))
                    .isEqualTo(innerParentHashes.get(2));
        }

        /**
         * This is a method that has the same logic as {@code VirtualHasher.ChunkHashTask#hash(Hash, Hash)}
         * We need it to make sure that sibling and inner parent hashes are computed correctly.
         * @param left left hash
         * @param right right hash
         * @return combined hash
         */
        static Hash hash(final Hash left, final Hash right) {
            try {
                final MessageDigest md = MessageDigest.getInstance(Cryptography.DEFAULT_DIGEST_TYPE.algorithmName());
                md.reset();
                // Unique value to make sure internal node hashes are different from leaf hashes
                md.update((byte) 0x02);
                md.update(left.copyToByteArray());
                md.update(right.copyToByteArray());

                return new Hash(md.digest(), Cryptography.DEFAULT_DIGEST_TYPE);
            } catch (NoSuchAlgorithmException e) {
                throw new RuntimeException(e);
            }
        }

        @Test
        @DisplayName("getMerkleProof returns correct proof for singleton")
        void getMerkleProof_singleton() throws ParseException {
            // Ensure the tree is hashed
            virtualMapState.getHash();

            // Compute the path for the singleton entry (COUNTRY -> GHANA)
            final long path = virtualMapState.getSingletonPath(COUNTRY_STATE_ID);
            assertThat(path).isNotEqualTo(INVALID_PATH);

            // Build expected state item content from the actual leaf record
            final VirtualMap vm = virtualMapState.getRoot();
            final VirtualLeafBytes leaf =
                    vm.getRecords().findLeafRecord(StateUtils.getStateKeyForSingleton(COUNTRY_STATE_ID));
            assertNotNull(leaf);

            // Get Merkle proof and verify state item content
            final MerkleProof proof = virtualMapState.getMerkleProof(path);
            final StateItem parsedStateItem =
                    StateItem.CODEC.parse(proof.stateItem().toReadableSequentialData());
            assertThat(parsedStateItem.key()).isEqualTo(leaf.keyBytes());
            assertThat(parsedStateItem.value()).isEqualTo(leaf.valueBytes());

            final List<SiblingHash> siblingHashes = proof.siblingHashes();
            assertThat(siblingHashes.size()).isEqualTo(3);
            // Siblings along the path from leaf(7) -> internal(3) -> internal(1)
            assertThat(siblingHashes.get(0).hash()).isEqualTo(getHash(8));
            assertFalse(siblingHashes.get(0).isLeft());

            assertThat(siblingHashes.get(1).hash()).isEqualTo(getHash(4));
            assertFalse(siblingHashes.get(1).isLeft());

            assertThat(siblingHashes.get(2).hash()).isEqualTo(getHash(2));
            assertFalse(siblingHashes.get(2).isLeft());

            final List<Hash> innerParentHashes = proof.innerParentHashes();
            // leaf hash, then internal(3), then internal(1), then root
            assertThat(innerParentHashes.get(0)).isEqualTo(getHash(7));
            assertThat(innerParentHashes.get(1)).isEqualTo(getHash(3));
            assertThat(innerParentHashes.get(2)).isEqualTo(getHash(1));
            assertThat(innerParentHashes.get(3)).isEqualTo(getHash(0));

            // Verify hashes

            // hash(7) + hash (8) == hash(3)
            assertThat(hash(innerParentHashes.get(0), siblingHashes.get(0).hash()))
                    .isEqualTo(innerParentHashes.get(1));
            // hash(3) + hash (4) == hash(1)
            assertThat(hash(innerParentHashes.get(1), siblingHashes.get(1).hash()))
                    .isEqualTo(innerParentHashes.get(2));
            // hash(1) + hash (2) == root hash
            assertThat(hash(innerParentHashes.get(2), siblingHashes.get(2).hash()))
                    .isEqualTo(innerParentHashes.get(3));
        }

        @Test
        @DisplayName("getMerkleProof returns correct proof for queue element")
        void getMerkleProof_queue() throws ParseException {
            // Ensure the tree is hashed
            virtualMapState.getHash();

            // Compute the path for the queue entry (STEAM: CHEMISTRY at index 3)
            final long path =
                    virtualMapState.getQueueElementPath(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(CHEMISTRY));
            assertThat(path).isNotEqualTo(INVALID_PATH);

            // Build expected state item content from the actual leaf record
            final VirtualMap vm = virtualMapState.getRoot();
            final VirtualLeafBytes leaf =
                    vm.getRecords().findLeafRecord(StateUtils.getStateKeyForQueue(STEAM_STATE_ID, 3));
            assertNotNull(leaf);

            // Get Merkle proof and verify state item content
            final MerkleProof proof = virtualMapState.getMerkleProof(path);
            final StateItem parsedStateItem =
                    StateItem.CODEC.parse(proof.stateItem().toReadableSequentialData());
            assertThat(parsedStateItem.key()).isEqualTo(leaf.keyBytes());
            assertThat(parsedStateItem.value()).isEqualTo(leaf.valueBytes());

            final List<SiblingHash> siblingHashes = proof.siblingHashes();
            assertThat(siblingHashes.size()).isEqualTo(3);
            // Path from leaf(10) -> internal(4) -> internal(1)
            assertThat(siblingHashes.get(0).hash()).isEqualTo(getHash(9));
            assertTrue(siblingHashes.get(0).isLeft());

            assertThat(siblingHashes.get(1).hash()).isEqualTo(getHash(3));
            assertTrue(siblingHashes.get(1).isLeft());

            assertThat(siblingHashes.get(2).hash()).isEqualTo(getHash(2));
            assertFalse(siblingHashes.get(2).isLeft());

            final List<Hash> innerParentHashes = proof.innerParentHashes();
            // leaf hash, then internal(4), then internal(1), then root
            assertThat(innerParentHashes.get(0)).isEqualTo(getHash(10));
            assertThat(innerParentHashes.get(1)).isEqualTo(getHash(4));
            assertThat(innerParentHashes.get(2)).isEqualTo(getHash(1));
            assertThat(innerParentHashes.get(3)).isEqualTo(getHash(0));

            // Verify hashes

            // hash(7) + hash (8) == hash(3)
            assertThat(hash(siblingHashes.get(0).hash(), innerParentHashes.get(0)))
                    .isEqualTo(innerParentHashes.get(1));
            // hash(3) + hash (4) == hash(1)
            assertThat(hash(siblingHashes.get(1).hash(), innerParentHashes.get(1)))
                    .isEqualTo(innerParentHashes.get(2));
            // hash(1) + hash (2) == root hash
            assertThat(hash(innerParentHashes.get(2), siblingHashes.get(2).hash()))
                    .isEqualTo(innerParentHashes.get(3));
        }

        @Test
        @DisplayName("getMerkleProof for a state with a single leaf with no sibling")
        void leaf_with_no_sibling() {
            // releasing pre-created test fixtures, we're not going to need them
            virtualMapState.release();
            fruitVirtualMap.release();

            // create and prepare a new state
            virtualMapState = createTestState();
            setupFruitVirtualMap();
            setupSingletonCountry();
            virtualMap = virtualMapState.getRoot();
            virtualMapState.initializeState(steamMetadata);

            addSingletonState(virtualMap, countryMetadata, GHANA);

            virtualMap.getHash();

            MerkleProof merkleProof = virtualMapState.getMerkleProof(1);

            assertThat(merkleProof.siblingHashes().size()).isEqualTo(1);
            assertThat(merkleProof.siblingHashes().get(0).hash()).isEqualTo(NULL_HASH);
        }

        @Test
        @DisplayName("getMerkleProof for the state which was not hashed previously")
        void getMerkleProof_nonHashedMap() {
            assertThrows(IllegalStateException.class, () -> virtualMapState.getMerkleProof(10));
        }

        private Hash getHash(int path) {
            return virtualMapState.getHashForPath(path);
        }
    }

    @AfterEach
    void tearDown() {
        if (virtualMapState.getRoot().getReservationCount() >= 0) {
            virtualMapState.release();
        }
        if (fruitVirtualMap != null && fruitVirtualMap.getReservationCount() >= 0) {
            fruitVirtualMap.release();
        }
        assertAllDatabasesClosed();
    }

    @Test
    @DisplayName("Checking the content of getInfoJson")
    void testGetInfoJson() {
        setupFruitVirtualMap();
        setupSingletonCountry();
        setupSteamQueue();
        // adding k/v and singleton states directly to the virtual map
        final var virtualMap = virtualMapState.getRoot();
        addKvState(fruitVirtualMap, fruitMetadata, A_KEY, APPLE);
        addKvState(fruitVirtualMap, fruitMetadata, B_KEY, BANANA);
        addSingletonState(virtualMap, countryMetadata, GHANA);

        // Given a State with the fruit and animal and country states
        virtualMapState.initializeState(fruitMetadata);
        virtualMapState.initializeState(countryMetadata);
        virtualMapState.initializeState(steamMetadata);
        // adding queue state via State API, to init the QueueState
        final var writableStates = virtualMapState.getWritableStates(FIRST_SERVICE);
        writableStates.getQueue(STEAM_STATE_ID).add(ART);
        ((CommittableWritableStates) writableStates).commit();

        // hash the state
        virtualMapState.getHash();

        // The singleton mnemonic is derived from its leaf hash, which depends on the default digest type
        final String countryMnemonic =
                Mnemonics.generateMnemonic(virtualMap.getRecords().findHash(3));

        // Then we can check the content of getInfoJson
        final String infoJson = virtualMapState.getInfoJson();
        assertThat(infoJson)
                .isEqualTo("{" + "\"Queues (Queue States)\":"
                        + "{\"First-Service." + STEAM_STATE_KEY + "\":{\"head\":1,\"path\":4,\"tail\":2}},"
                        + "\"VirtualMapMetadata\":{\"firstLeafPath\":2,\"lastLeafPath\":4},"
                        + "\"Singletons\":"
                        + "{\"First-Service." + COUNTRY_STATE_KEY
                        + "\":{\"path\":3,\"mnemonic\":\"" + countryMnemonic + "\"}}}");
    }

    @Test
    @DisplayName("getKv returns value for existing key and null for missing key")
    void testGetKv() {
        setupFruitVirtualMap();
        final VirtualMap vm = virtualMapState.getRoot();

        addKvState(vm, fruitMetadata, A_KEY, APPLE);

        virtualMapState.initializeState(fruitMetadata);

        final Bytes found = virtualMapState.getKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(A_KEY));
        final Bytes missing = virtualMapState.getKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(B_KEY));

        // Then
        assertThat(found).isEqualTo(ProtoBytes.PROTOBUF.toBytes(APPLE));
        assertThat(missing).isNull();
    }

    @Test
    @DisplayName("singleton returns bytes for valid singleton and null for invalid IDs")
    void testSingletonAccessor() {
        setupSingletonCountry();
        final VirtualMap vm = virtualMapState.getRoot();
        addSingletonState(vm, countryMetadata, GHANA);

        virtualMapState.initializeState(countryMetadata);

        // When
        final Bytes value = virtualMapState.getSingleton(COUNTRY_STATE_ID);
        final Bytes invalidNegative = virtualMapState.getSingleton(-1);
        final Bytes invalidLarge = virtualMapState.getSingleton(999_999);

        // Then
        assertThat(value).isEqualTo(ProtoBytes.PROTOBUF.toBytes(GHANA));
        assertThat(invalidNegative).isNull();
        assertThat(invalidLarge).isNull();
    }

    @Test
    @DisplayName("getQueueState returns null when not present and parses head/tail when present")
    void testGetQueueStateAccessor() {
        setupSteamQueue();

        final QueueState empty = virtualMapState.getQueueState(STEAM_STATE_ID);
        assertThat(empty).isNull();

        virtualMapState.initializeState(steamMetadata);
        final WritableStates writable = virtualMapState.getWritableStates(FIRST_SERVICE);
        writable.getQueue(STEAM_STATE_ID).add(ART);
        writable.getQueue(STEAM_STATE_ID).add(BIOLOGY);
        ((CommittableWritableStates) writable).commit();

        final QueueState state = virtualMapState.getQueueState(STEAM_STATE_ID);
        // Queue indices are 1-based when populated
        assertThat(state.head()).isEqualTo(1L);
        assertThat(state.tail()).isEqualTo(3L);
    }

    @Test
    @DisplayName("peekQueueHead/Tail and peekQueue/index behave correctly")
    void testPeekQueueAndAsList() {
        setupSteamQueue();
        virtualMapState.initializeState(steamMetadata);
        final WritableStates writable = virtualMapState.getWritableStates(FIRST_SERVICE);

        // Initially empty
        assertThat(virtualMapState.peekQueueHead(STEAM_STATE_ID)).isNull();
        assertThat(virtualMapState.peekQueueTail(STEAM_STATE_ID)).isNull();

        // Add elements and commit (indices are 1-based)
        writable.getQueue(STEAM_STATE_ID).add(ART); // index 1
        writable.getQueue(STEAM_STATE_ID).add(BIOLOGY); // index 2
        writable.getQueue(STEAM_STATE_ID).add(CHEMISTRY); // index 3
        ((CommittableWritableStates) writable).commit();

        // Head and tail
        assertThat(virtualMapState.peekQueueHead(STEAM_STATE_ID)).isEqualTo(ProtoBytes.PROTOBUF.toBytes(ART));
        assertThat(virtualMapState.peekQueueTail(STEAM_STATE_ID)).isEqualTo(ProtoBytes.PROTOBUF.toBytes(CHEMISTRY));

        // Peek by index
        assertThat(virtualMapState.peekQueue(STEAM_STATE_ID, 1)).isEqualTo(ProtoBytes.PROTOBUF.toBytes(ART));
        assertThat(virtualMapState.peekQueue(STEAM_STATE_ID, 2)).isEqualTo(ProtoBytes.PROTOBUF.toBytes(BIOLOGY));
        assertThat(virtualMapState.peekQueue(STEAM_STATE_ID, 3)).isEqualTo(ProtoBytes.PROTOBUF.toBytes(CHEMISTRY));

        // Out of bounds
        assertThatThrownBy(() -> virtualMapState.peekQueue(STEAM_STATE_ID, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> virtualMapState.peekQueue(STEAM_STATE_ID, 4))
                .isInstanceOf(IllegalArgumentException.class);

        // As list
        final List<Bytes> list = virtualMapState.getQueueAsList(STEAM_STATE_ID);
        assertThat(list)
                .containsExactly(
                        ProtoBytes.PROTOBUF.toBytes(ART),
                        ProtoBytes.PROTOBUF.toBytes(BIOLOGY),
                        ProtoBytes.PROTOBUF.toBytes(CHEMISTRY));
    }

    @Test
    @DisplayName("queue peek methods return null when queue state is missing")
    void testQueuePeekWhenGetQueueStateMissing() {
        // Given a queue definition but no initialization/commits yet
        setupSteamQueue();

        // Then peeks should all return null rather than throwing
        assertThat(virtualMapState.peekQueueHead(STEAM_STATE_ID)).isNull();
        assertThat(virtualMapState.peekQueueTail(STEAM_STATE_ID)).isNull();
        assertThat(virtualMapState.peekQueue(STEAM_STATE_ID, 1)).isNull();
        assertThat(virtualMapState.getQueueAsList(STEAM_STATE_ID)).isNull();
    }

    @Test
    @DisplayName("isHashed is false before hashing and true after computing hash")
    void testIsHashed() {
        // Initially should be false
        assertFalse(virtualMapState.isHashed());

        // After computing hash
        virtualMapState.getHash();
        assertTrue(virtualMapState.isHashed());
    }

    @Test
    @DisplayName("updateSingleton writes raw bytes and singleton() returns them")
    void testUpdateSingleton() {
        // Given
        setupSingletonCountry();
        virtualMapState.initializeState(countryMetadata);

        // When
        virtualMapState.updateSingleton(COUNTRY_STATE_ID, ProtoBytes.PROTOBUF.toBytes(GHANA));

        // Then
        final Bytes value = virtualMapState.getSingleton(COUNTRY_STATE_ID);
        assertThat(value).isEqualTo(ProtoBytes.PROTOBUF.toBytes(GHANA));
        assertThat(virtualMapState.getSingletonPath(COUNTRY_STATE_ID)).isNotEqualTo(INVALID_PATH);
    }

    @Test
    @DisplayName("updateKv inserts/updates and removeKv removes map entries using raw bytes")
    void testUpdateAndRemoveKv() {
        // Given
        setupFruitVirtualMap();
        virtualMapState.initializeState(fruitMetadata);

        // Insert
        virtualMapState.updateKv(
                FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(A_KEY), ProtoBytes.PROTOBUF.toBytes(APPLE));
        assertThat(virtualMapState.getKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(A_KEY)))
                .isEqualTo(ProtoBytes.PROTOBUF.toBytes(APPLE));

        // Update with null -> remove
        virtualMapState.updateKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(A_KEY), null);
        assertThat(virtualMapState.getKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(A_KEY)))
                .isNull();

        // Insert again and removeKv
        virtualMapState.updateKv(
                FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(B_KEY), ProtoBytes.PROTOBUF.toBytes(BANANA));
        assertThat(virtualMapState.getKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(B_KEY)))
                .isEqualTo(ProtoBytes.PROTOBUF.toBytes(BANANA));
        virtualMapState.removeKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(B_KEY));
        assertThat(virtualMapState.getKv(FRUIT_STATE_ID, ProtoBytes.PROTOBUF.toBytes(B_KEY)))
                .isNull();
    }

    @Test
    @DisplayName("pushQueue adds elements and popQueue pops in FIFO order; null when empty")
    void testPushQueueAndPop() {
        // Given
        setupSteamQueue();
        virtualMapState.initializeState(steamMetadata);

        // Initially empty
        assertThat(virtualMapState.getQueueState(STEAM_STATE_ID)).isNull();

        // Push two elements
        virtualMapState.pushQueue(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(ART));
        var stateAfterFirst = virtualMapState.getQueueState(STEAM_STATE_ID);
        assertThat(stateAfterFirst.head()).isEqualTo(1L);
        assertThat(stateAfterFirst.tail()).isEqualTo(2L);

        virtualMapState.pushQueue(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(BIOLOGY));
        var stateAfterSecond = virtualMapState.getQueueState(STEAM_STATE_ID);
        assertThat(stateAfterSecond.head()).isEqualTo(1L);
        assertThat(stateAfterSecond.tail()).isEqualTo(3L);

        // Pop in order
        final Bytes first = virtualMapState.popQueue(STEAM_STATE_ID);
        assertThat(first).isEqualTo(ProtoBytes.PROTOBUF.toBytes(ART));
        var stateAfterPop1 = virtualMapState.getQueueState(STEAM_STATE_ID);
        assertThat(stateAfterPop1.head()).isEqualTo(2L);
        assertThat(stateAfterPop1.tail()).isEqualTo(3L);

        final Bytes second = virtualMapState.popQueue(STEAM_STATE_ID);
        assertThat(second).isEqualTo(ProtoBytes.PROTOBUF.toBytes(BIOLOGY));
        var stateAfterPop2 = virtualMapState.getQueueState(STEAM_STATE_ID);
        assertThat(stateAfterPop2.head()).isEqualTo(3L);
        assertThat(stateAfterPop2.tail()).isEqualTo(3L);

        // Empty now
        assertThat(virtualMapState.popQueue(STEAM_STATE_ID)).isNull();
    }

    @Test
    @DisplayName("removeSingleton removes the singleton entry from the map")
    void testRemoveSingleton() {
        // Given
        setupSingletonCountry();
        virtualMapState.initializeState(countryMetadata);
        virtualMapState.updateSingleton(COUNTRY_STATE_ID, ProtoBytes.PROTOBUF.toBytes(GHANA));
        assertThat(virtualMapState.getSingleton(COUNTRY_STATE_ID)).isNotNull();

        // When
        virtualMapState.removeSingleton(COUNTRY_STATE_ID);

        // Then
        assertThat(virtualMapState.getSingleton(COUNTRY_STATE_ID)).isNull();
    }

    @Test
    @DisplayName("removeQueue removes all elements and the queue state itself")
    void testRemoveQueue() {
        // Given
        setupSteamQueue();
        virtualMapState.initializeState(steamMetadata);
        virtualMapState.pushQueue(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(ART));
        virtualMapState.pushQueue(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(BIOLOGY));
        assertThat(virtualMapState.getQueueState(STEAM_STATE_ID)).isNotNull();
        assertThat(virtualMapState.peekQueueHead(STEAM_STATE_ID)).isNotNull();

        // When
        virtualMapState.removeQueue(STEAM_STATE_ID);

        // Then
        assertThat(virtualMapState.getQueueState(STEAM_STATE_ID)).isNull();
        assertThat(virtualMapState.peekQueueHead(STEAM_STATE_ID)).isNull();
    }

    @Test
    @DisplayName("pushQueue/popQueue produce identical hashes to State API queue operations")
    void testBinaryQueueApiMatchesStateApi() {
        // --- State API path ---
        setupSteamQueue();
        virtualMapState.initializeState(steamMetadata);
        final WritableStates writable = virtualMapState.getWritableStates(FIRST_SERVICE);
        final WritableQueueState<ProtoBytes> queue = writable.getQueue(STEAM_STATE_ID);
        queue.add(ART);
        queue.add(BIOLOGY);
        ((CommittableWritableStates) writable).commit();

        final VirtualMapStateImpl stateApiCopy = virtualMapState.copy();
        final Hash stateApiHash = virtualMapState.getHash();

        // --- BinaryState API path ---
        // Start from a fresh state
        stateApiCopy.release();
        final VirtualMapStateImpl freshState = createTestState();
        setupSteamQueue();
        freshState.initializeState(steamMetadata);

        freshState.pushQueue(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(ART));
        freshState.pushQueue(STEAM_STATE_ID, ProtoBytes.PROTOBUF.toBytes(BIOLOGY));

        final var binaryApiCopy = freshState.copy();
        final Hash binaryApiHash = freshState.getHash();

        // --- Assert identical hashes ---
        assertThat(binaryApiHash).isEqualTo(stateApiHash);

        binaryApiCopy.release();
        freshState.release();
    }

    @Test
    @DisplayName("popQueue produces identical hash to State API queue poll")
    void testBinaryPopQueueMatchesStateApi() {
        // --- State API path: push via State API, then pop via State API ---
        setupSteamQueue();
        virtualMapState.initializeState(steamMetadata);
        var writable = virtualMapState.getWritableStates(FIRST_SERVICE);
        writable.getQueue(STEAM_STATE_ID).add(ART);
        writable.getQueue(STEAM_STATE_ID).add(BIOLOGY);
        ((CommittableWritableStates) writable).commit();

        writable = virtualMapState.getWritableStates(FIRST_SERVICE);
        writable.getQueue(STEAM_STATE_ID).poll();
        ((CommittableWritableStates) writable).commit();

        final var stateApiCopy = virtualMapState.copy();
        final Hash stateApiHash = virtualMapState.getHash();
        stateApiCopy.release();

        // --- BinaryState API path: push via State API, then pop via BinaryState ---
        virtualMapState.release();
        final var freshState = createTestState();
        setupSteamQueue();
        freshState.initializeState(steamMetadata);
        var freshWritable = freshState.getWritableStates(FIRST_SERVICE);
        freshWritable.getQueue(STEAM_STATE_ID).add(ART);
        freshWritable.getQueue(STEAM_STATE_ID).add(BIOLOGY);
        ((CommittableWritableStates) freshWritable).commit();

        freshState.popQueue(STEAM_STATE_ID);

        final var binaryApiCopy = freshState.copy();
        final Hash binaryApiHash = freshState.getHash();
        binaryApiCopy.release();

        // --- Assert identical hashes ---
        assertThat(binaryApiHash).isEqualTo(stateApiHash);

        freshState.release();
    }
}
