// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.gossip.modular;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.hapi.node.base.SemanticVersion;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.api.ConfigurationBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hiero.base.concurrent.throttle.StackTraceDeduplicator;
import org.hiero.consensus.fakes.crypto.KeysAndCertsGenerator;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.gossip.impl.network.PeerCommunication;
import org.hiero.consensus.gossip.impl.network.PeerInfo;
import org.hiero.consensus.gossip.impl.network.RecordingThreadManager;
import org.hiero.consensus.gossip.impl.network.communication.handshake.VersionCompareHandshake;
import org.hiero.consensus.gossip.impl.network.protocol.HeartbeatProtocol;
import org.hiero.consensus.gossip.impl.network.protocol.Protocol;
import org.hiero.consensus.gossip.impl.test.fixtures.network.FreePortExtension;
import org.hiero.consensus.gossip.impl.test.fixtures.network.FreePortExtension.FreePort;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests that {@link PeerCommunication#destroy()} stops every thread and closes every socket, so that a new network can
 * be created in the same JVM.
 */
@Timeout(120)
@ExtendWith(FreePortExtension.class)
class PeerCommunicationDestroyTests {

    /** must match the number of ports injected into {@link #setUp(int, int, int)} */
    private static final int NODE_COUNT = 3;
    /** how long to wait for each thread to exit, and for nodes to start communicating */
    private static final Duration WAIT = Duration.ofSeconds(15);
    /** how long to watch for communication which should not happen */
    private static final Duration QUIET_PERIOD = Duration.ofSeconds(1);

    private Configuration configuration;
    private final Map<NodeId, KeysAndCerts> perNodeCerts = new HashMap<>();
    private final List<PeerInfo> allPeers = new ArrayList<>();
    private final List<PeerCommunication> created = new ArrayList<>();
    private final List<CommunicationEvent> events = new ArrayList<>();
    private PeerCommunication[] peerCommunications;
    private RecordingThreadManager[] threadManagers;

    @BeforeEach
    void setUp(@FreePort final int port0, @FreePort final int port1, @FreePort final int port2) throws Exception {
        final int[] ports = {port0, port1, port2};
        configuration = ConfigurationBuilder.create()
                .autoDiscoverExtensions()
                .withValue("socket.timeoutServerAcceptConnect", "100")
                .withValue("socket.timeoutSyncClientSocket", "100")
                .withValue("socket.timeoutSyncClientConnect", "100")
                .build();
        for (int i = 0; i < NODE_COUNT; i++) {
            final NodeId nodeId = NodeId.of(i);
            final KeysAndCerts keysAndCerts = KeysAndCertsGenerator.generate(nodeId);
            perNodeCerts.put(nodeId, keysAndCerts);
            allPeers.add(new PeerInfo(nodeId, "127.0.0.1", ports[i], keysAndCerts.sigCert()));
        }
    }

    @AfterEach
    void tearDown() {
        // destroy is idempotent, so this cleans up after failed tests without affecting the passing ones
        created.forEach(PeerCommunication::destroy);
    }

    /**
     * Creates and initializes a fully connected network, without starting it.
     */
    private void createNetwork() {
        peerCommunications = new PeerCommunication[NODE_COUNT];
        threadManagers = new RecordingThreadManager[NODE_COUNT];
        for (int i = 0; i < NODE_COUNT; i++) {
            final PeerInfo self = allPeers.get(i);
            final List<PeerInfo> others = allPeers.stream()
                    .filter(peer -> !peer.nodeId().equals(self.nodeId()))
                    .toList();
            final PeerCommunication pc = new PeerCommunication(
                    configuration,
                    new NoOpMetrics(),
                    Time.getCurrent(),
                    others,
                    self.nodeId(),
                    self.port(),
                    perNodeCerts.get(self.nodeId()),
                    new StackTraceDeduplicator());
            final List<Protocol> protocols = List.of(
                    new TestProtocol(self.nodeId(), events, Collections.synchronizedList(new ArrayList<>())),
                    HeartbeatProtocol.create(configuration, Time.getCurrent(), pc.getNetworkMetrics()));
            threadManagers[i] = new RecordingThreadManager();
            pc.initialize(
                    threadManagers[i],
                    List.of(new VersionCompareHandshake(
                            SemanticVersion.newBuilder().major(1).build(), true)),
                    protocols);
            peerCommunications[i] = pc;
            created.add(pc);
        }
    }

    private void startNetwork() {
        createNetwork();
        for (final PeerCommunication pc : peerCommunications) {
            pc.start();
        }
    }

    private long countEvents(final int nodeA, final int nodeB) {
        synchronized (events) {
            return events.stream()
                    .filter(event -> event.isBetween(nodeA, nodeB))
                    .count();
        }
    }

    private void clearEvents() {
        synchronized (events) {
            events.clear();
        }
    }

    /**
     * Waits until both nodes have recorded communication with each other.
     */
    private void awaitCommunication(final int nodeA, final int nodeB) throws InterruptedException {
        final long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            synchronized (events) {
                if (events.stream().anyMatch(event -> event.isFrom(nodeA, nodeB))
                        && events.stream().anyMatch(event -> event.isFrom(nodeB, nodeA))) {
                    return;
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Expected communication between " + nodeA + " and " + nodeB);
    }

    private void awaitFullCommunication() throws InterruptedException {
        for (int i = 0; i < NODE_COUNT; i++) {
            for (int j = i + 1; j < NODE_COUNT; j++) {
                awaitCommunication(i, j);
            }
        }
    }

    /**
     * @param port the port to check
     * @return {@code true} if a connection to the port on localhost is refused, i.e. nothing listens on it
     */
    private static boolean isConnectionRefused(final int port) {
        try (final Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            return false;
        } catch (final ConnectException e) {
            return true;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Asserts that the node's threads have all terminated and that nothing listens on its port anymore.
     */
    private void assertReleased(final int node) throws InterruptedException {
        threadManagers[node].assertAllThreadsTerminated(WAIT);
        assertTrue(
                isConnectionRefused(allPeers.get(node).port()),
                () -> "Node " + node + " should not listen on its port anymore");
    }

    @Test
    void destroyStopsAllThreadsAndClosesAllSockets() throws Exception {
        startNetwork();
        awaitFullCommunication();

        for (final PeerCommunication pc : peerCommunications) {
            pc.destroy();
        }

        for (int i = 0; i < NODE_COUNT; i++) {
            assertFalse(threadManagers[i].getThreads().isEmpty(), "the node should have created threads");
            assertReleased(i);
        }
        clearEvents();
        Thread.sleep(QUIET_PERIOD);
        synchronized (events) {
            assertEquals(0, events.size(), "there should be no communication after destroy");
        }
    }

    @Test
    void networkCanBeRecreatedOnSamePortsAfterDestroy() throws Exception {
        startNetwork();
        awaitFullCommunication();
        for (final PeerCommunication pc : peerCommunications) {
            pc.destroy();
        }
        clearEvents();

        startNetwork();

        awaitFullCommunication();
    }

    @Test
    void destroyOneNodeWhileOthersKeepRunning() throws Exception {
        startNetwork();
        awaitFullCommunication();

        peerCommunications[0].destroy();

        assertReleased(0);
        clearEvents();
        awaitCommunication(1, 2);
        Thread.sleep(QUIET_PERIOD);
        assertEquals(0, countEvents(0, 1), "the destroyed node should not communicate");
        assertEquals(0, countEvents(0, 2), "the destroyed node should not communicate");
    }

    @Test
    void destroyAfterStop() throws Exception {
        startNetwork();
        awaitFullCommunication();
        for (final PeerCommunication pc : peerCommunications) {
            pc.stop();
        }

        for (final PeerCommunication pc : peerCommunications) {
            pc.destroy();
        }

        for (int i = 0; i < NODE_COUNT; i++) {
            assertReleased(i);
        }
    }

    @Test
    void destroyBeforeStart() throws Exception {
        createNetwork();

        for (final PeerCommunication pc : peerCommunications) {
            assertDoesNotThrow(pc::destroy, "destroying a network that was never started should work");
        }

        for (int i = 0; i < NODE_COUNT; i++) {
            assertReleased(i);
        }
    }

    @Test
    void destroyWithoutInitialize() {
        final PeerInfo self = allPeers.getFirst();
        final PeerCommunication pc = new PeerCommunication(
                configuration,
                new NoOpMetrics(),
                Time.getCurrent(),
                List.of(),
                self.nodeId(),
                self.port(),
                perNodeCerts.get(self.nodeId()),
                new StackTraceDeduplicator());

        assertDoesNotThrow(pc::destroy, "destroying an uninitialized network should work");
    }

    @Test
    void destroyIsIdempotent() throws Exception {
        startNetwork();
        awaitFullCommunication();

        for (final PeerCommunication pc : peerCommunications) {
            pc.destroy();
            assertDoesNotThrow(pc::destroy, "destroying twice should work");
        }

        for (int i = 0; i < NODE_COUNT; i++) {
            assertReleased(i);
        }
    }
}
