// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;
import org.hiero.consensus.fakes.crypto.KeysAndCertsGenerator;
import org.hiero.consensus.gossip.impl.network.connectivity.SocketFactory;
import org.hiero.consensus.gossip.impl.test.fixtures.network.FreePortExtension;
import org.hiero.consensus.gossip.impl.test.fixtures.network.FreePortExtension.FreePort;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

@Timeout(60)
@ExtendWith(FreePortExtension.class)
class OutboundConnectionManagerTest {

    private static final NodeId SELF_ID = NodeId.of(0);
    private static final NodeId PEER_ID = NodeId.of(1);
    /** how long the peer waits for data before concluding the connection is still open */
    private static final int PEER_READ_TIMEOUT_MS = 10_000;

    private Configuration configuration;
    private KeysAndCerts selfKeys;
    private KeysAndCerts peerKeys;
    private int peerPort;
    private PeerInfo selfInfo;
    private PeerInfo peerInfo;

    @BeforeEach
    void setUp(@FreePort final int peerPort, @FreePort final int selfPort) throws Exception {
        configuration = new TestConfigBuilder()
                .withValue("socket.timeoutServerAcceptConnect", "10000")
                .getOrCreateConfig();
        selfKeys = KeysAndCertsGenerator.generate(SELF_ID);
        peerKeys = KeysAndCertsGenerator.generate(PEER_ID);
        this.peerPort = peerPort;
        selfInfo = new PeerInfo(SELF_ID, "127.0.0.1", selfPort, selfKeys.sigCert());
        peerInfo = new PeerInfo(PEER_ID, "127.0.0.1", peerPort, peerKeys.sigCert());
    }

    private OutboundConnectionManager createManager() {
        return new OutboundConnectionManager(
                configuration, Time.getCurrent(), SELF_ID, peerInfo, mock(ConnectionTracker.class), selfKeys);
    }

    /**
     * Accepts one connection on the peer side, completes the TLS handshake and waits for the other side to close the
     * connection.
     *
     * @return a future completing with {@code true} if the other side closed the connection, {@code false} if it was
     * still open after {@link #PEER_READ_TIMEOUT_MS}
     */
    private static CompletableFuture<Boolean> acceptAndAwaitClose(final ServerSocket serverSocket) {
        final CompletableFuture<Boolean> closed = new CompletableFuture<>();
        final Thread peer = new Thread(
                () -> {
                    try (final Socket socket = serverSocket.accept()) {
                        ((SSLSocket) socket).startHandshake();
                        socket.setSoTimeout(PEER_READ_TIMEOUT_MS);
                        closed.complete(socket.getInputStream().read() == -1);
                    } catch (final SocketTimeoutException e) {
                        closed.complete(false);
                    } catch (final IOException e) {
                        // a reset connection is a closed connection too
                        closed.complete(true);
                    } catch (final RuntimeException e) {
                        closed.completeExceptionally(e);
                    }
                },
                "test-peer");
        peer.setDaemon(true);
        peer.start();
        return closed;
    }

    @Test
    void disconnectClosesSocket() throws Exception {
        final SocketFactory peerSocketFactory =
                NetworkUtils.createSocketFactory(PEER_ID, List.of(selfInfo), peerKeys, configuration);
        try (final ServerSocket serverSocket = peerSocketFactory.createServerSocket(peerPort)) {
            final CompletableFuture<Boolean> closedByManager = acceptAndAwaitClose(serverSocket);
            final OutboundConnectionManager manager = createManager();
            final Connection connection = manager.waitForConnection();
            assertTrue(connection.connected(), "the manager should have connected to the peer");

            manager.disconnect();

            assertFalse(connection.connected(), "the connection should be closed");
            assertFalse(manager.getConnection().connected(), "the manager should not have a live connection");
            assertTrue(
                    closedByManager.get(PEER_READ_TIMEOUT_MS * 2L, TimeUnit.MILLISECONDS),
                    "the peer should see the connection closed");
        }
    }

    @Test
    void disconnectWithoutConnection() {
        final OutboundConnectionManager manager = createManager();

        assertDoesNotThrow(manager::disconnect, "disconnecting a manager that never connected should work");
        assertFalse(manager.getConnection().connected(), "there should be no connection");
    }

    @Test
    void disconnectIsIdempotent() throws Exception {
        final SocketFactory peerSocketFactory =
                NetworkUtils.createSocketFactory(PEER_ID, List.of(selfInfo), peerKeys, configuration);
        try (final ServerSocket serverSocket = peerSocketFactory.createServerSocket(peerPort)) {
            acceptAndAwaitClose(serverSocket);
            final OutboundConnectionManager manager = createManager();
            final Connection connection = manager.waitForConnection();

            manager.disconnect();
            assertDoesNotThrow(manager::disconnect, "disconnecting twice should work");

            assertFalse(connection.connected(), "the connection should be closed");
        }
    }

    @Test
    void unresolvableHostIsRetried() throws Exception {
        // the .invalid TLD is guaranteed never to resolve (RFC 6761)
        peerInfo = new PeerInfo(PEER_ID, "peer.invalid", peerPort, peerKeys.sigCert());
        final OutboundConnectionManager manager = createManager();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicReference<Connection> result = new AtomicReference<>();
        final Thread connector = new Thread(
                () -> {
                    try {
                        result.set(manager.waitForConnection());
                    } catch (final Throwable t) {
                        failure.set(t);
                    }
                },
                "test-connector");
        connector.setDaemon(true);
        connector.start();

        // give the manager time for several resolution attempts
        connector.join(1_000);
        assertTrue(connector.isAlive(), "the manager should keep retrying while the host cannot be resolved");
        assertNull(failure.get(), "a resolution failure must not escape the manager");

        connector.interrupt();
        connector.join(PEER_READ_TIMEOUT_MS);
        assertFalse(connector.isAlive(), "the manager should stop retrying when interrupted");
        assertNull(failure.get(), "a resolution failure must not escape the manager");
        assertFalse(result.get().connected(), "there should be no connection");
    }
}
