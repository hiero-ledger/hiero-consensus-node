// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network.connectivity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hiero.base.crypto.config.CryptoConfig;
import org.hiero.base.crypto.config.CryptoConfig_;
import org.hiero.base.utility.test.fixtures.Randotron;
import org.hiero.consensus.gossip.config.SocketConfig_;
import org.hiero.consensus.gossip.impl.gossip.Utilities;
import org.hiero.consensus.gossip.impl.network.NetworkUtils;
import org.hiero.consensus.gossip.impl.network.PeerInfo;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.test.fixtures.WeightGenerators;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.test.fixtures.roster.RosterWithKeys;
import org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The tests in this class are unidirectional server socket tests. For bidirectional tests, see
 * {@link SocketFactoryTest}
 */
class TlsFactoryTest extends ConnectivityTestBase {

    private static SocketFactory socketFactoryA;
    private static SocketFactory socketFactoryC;
    private static Socket clientSocketB;
    private static ServerSocket serverSocket;
    private static Thread serverThread;
    private final AtomicBoolean closeSeverConnection = new AtomicBoolean(false);
    List<PeerInfo> peersA;
    private int ephemeralPort;

    /**
     * Set up the test by creating the address book, keys and certs, and the socket factories for nodes A and B. The
     * base case is that the client socket of a node B can connect to the server socket of another node A. Subsequent
     * tests verify the different behaviours of a third node C
     */
    @BeforeEach
    void setUp() throws Throwable {
        // create addressBook, keysAndCerts
        final RosterWithKeys rosterAndCerts = genRosterLoadKeys(2);
        final RosterWrapper roster = rosterAndCerts.roster();
        final Map<NodeId, KeysAndCerts> keysAndCerts = rosterAndCerts.privateKeys();
        assertTrue(roster.rosterEntries().size() > 1, "Roster must contain at least 2 nodes");

        // choose 2 nodes to test connections
        final NodeId nodeA = roster.nodeIdAtIndex(0);
        final NodeId nodeB = roster.nodeIdAtIndex(1);

        peersA = Utilities.createPeerInfoList(roster, nodeA);
        final List<PeerInfo> peersB = Utilities.createPeerInfoList(roster, nodeB);

        // create their socket factories
        socketFactoryA = NetworkUtils.createSocketFactory(nodeA, peersA, keysAndCerts.get(nodeA), TLS_NO_IP_TOS_CONFIG);
        final SocketFactory socketFactoryB =
                NetworkUtils.createSocketFactory(nodeB, peersB, keysAndCerts.get(nodeB), TLS_NO_IP_TOS_CONFIG);

        // test that B can talk to A - A(serverSocket) -> B(clientSocket1)
        serverSocket = socketFactoryA.createServerSocket(0);
        this.ephemeralPort = serverSocket.getLocalPort();
        serverThread = createSocketThread(serverSocket, closeSeverConnection);

        clientSocketB = socketFactoryB.createClientSocket(STRING_IP, ephemeralPort);
        testSocket(serverThread, clientSocketB);
        Assertions.assertFalse(serverSocket.isClosed());

        // create a new address book with keys and new set of nodes
        final RosterWithKeys updatedRosterAndCerts = genRosterLoadKeys(6);
        final List<RosterEntry> updatedEntries =
                updatedRosterAndCerts.roster().toPbj().rosterEntries();
        final Roster updatedPbjRoster = Roster.newBuilder()
                .rosterEntries(updatedEntries.stream()
                        .map(entry -> {
                            if (entry.nodeId() == nodeA.id()) {
                                return entry.copyBuilder()
                                        .nodeId(updatedEntries.stream()
                                                        .mapToLong(RosterEntry::nodeId)
                                                        .max()
                                                        .getAsLong()
                                                + 1)
                                        .build();
                            } else {
                                return entry;
                            }
                        })
                        .toList())
                .build();
        final RosterWrapper updatedRoster = RosterWrapper.of(updatedPbjRoster);
        final Map<NodeId, KeysAndCerts> updatedKeysAndCerts = updatedRosterAndCerts.privateKeys();
        assertTrue(updatedRoster.rosterEntries().size() > 1, "Roster must contain at least 2 nodes");

        peersA = Utilities.createPeerInfoList(updatedRoster, nodeA); // Peers of A as in updated addressBook

        // pick a node for the 3rd connection C.
        final NodeId nodeC = updatedRoster.nodeIdAtIndex(4);
        final List<PeerInfo> peersC = Utilities.createPeerInfoList(updatedRoster, nodeC);
        socketFactoryC =
                NetworkUtils.createSocketFactory(nodeC, peersC, updatedKeysAndCerts.get(nodeC), TLS_NO_IP_TOS_CONFIG);
    }

    @AfterEach
    void tearDown() throws IOException, InterruptedException {
        closeSeverConnection.set(true);
        if (serverSocket != null && !serverSocket.isClosed()) {
            serverSocket.close();
        }
        if (serverThread != null && serverThread.isAlive()) {
            serverThread.join();
        }
        if (clientSocketB != null && !clientSocketB.isClosed()) {
            clientSocketB.close();
        }
    }

    /**
     * Asserts that for sockets A and B that can connect to each other, if A's peer list changes and in effect its trust
     * store reloaded, B, as well as a new peer C in the updated peer list can both connect to A.
     */
    @Test
    void tlsFactoryRefreshTest() throws Throwable {
        // we expect that C can't talk to A yet, as C's certificate is not yet in A's trust store
        assertThrows(IOException.class, () -> socketFactoryC.createClientSocket(STRING_IP, ephemeralPort));
        // re-initialize SSLContext for A using a new peer list which contains C
        socketFactoryA.reload(peersA);
        // now, we expect that C can talk to A
        final Socket clientSocketC = socketFactoryC.createClientSocket(STRING_IP, ephemeralPort);
        testSocket(serverThread, clientSocketC);
        // also, B can still talk to A
        testSocket(serverThread, clientSocketB);

        // we're done
        closeSeverConnection.set(true);
        serverThread.join();
        Assertions.assertTrue(serverSocket.isClosed());
    }

    @Test
    void tlsFactoryThrowsIfKeystorePasswordIsNull() {
        final Configuration configuration = mock(Configuration.class);
        when(configuration.getConfigData(CryptoConfig.class)).thenReturn(new CryptoConfig(null));

        final IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new TlsFactory(
                        mock(Certificate.class), mock(PrivateKey.class), List.of(), NodeId.of(0), configuration));

        final String expectedMessage = CryptoConfig_.KEYSTORE_PASSWORD + " must not be null or blank";
        final String assertionMessage =
                "TlsFactory should fail fast when " + CryptoConfig_.KEYSTORE_PASSWORD + " is null";

        assertEquals(expectedMessage, exception.getMessage(), assertionMessage);
    }

    @Test
    void tlsFactoryThrowsIfKeystorePasswordIsBlank() {
        final Configuration configuration = mock(Configuration.class);
        when(configuration.getConfigData(CryptoConfig.class)).thenReturn(new CryptoConfig("   "));

        final IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new TlsFactory(
                        mock(Certificate.class), mock(PrivateKey.class), List.of(), NodeId.of(0), configuration));

        final String expectedMessage = CryptoConfig_.KEYSTORE_PASSWORD + " must not be null or blank";
        final String assertionMessage =
                "TlsFactory should fail fast when " + CryptoConfig_.KEYSTORE_PASSWORD + " is blank";

        assertEquals(expectedMessage, exception.getMessage(), assertionMessage);
    }

    @Test
    void clientSocketIsClosedWhenHandshakeTimesOut() throws Throwable {
        final RosterWithKeys rosterAndCerts = genRosterLoadKeys(2);
        final RosterWrapper roster = rosterAndCerts.roster();
        final NodeId nodeId = roster.nodeIdAtIndex(0);
        final Configuration shortTimeoutConfig = new TestConfigBuilder()
                .withValue(SocketConfig_.IP_TOS, "-1")
                .withValue(SocketConfig_.TIMEOUT_SYNC_CLIENT_SOCKET, "200")
                .getOrCreateConfig();
        final SocketFactory socketFactory = NetworkUtils.createSocketFactory(
                nodeId,
                Utilities.createPeerInfoList(roster, nodeId),
                rosterAndCerts.privateKeys().get(nodeId),
                shortTimeoutConfig);

        // a plain TCP server that accepts the connection but never answers the TLS ClientHello
        try (final ServerSocket stallingServer = new ServerSocket(0, 1, InetAddress.getByName(STRING_IP))) {
            assertThrows(
                    SocketTimeoutException.class,
                    () -> socketFactory.createClientSocket(STRING_IP, stallingServer.getLocalPort()));

            try (final Socket accepted = stallingServer.accept()) {
                // if the client socket was closed, the server sees end-of-stream after draining the ClientHello;
                // if it leaked, the read blocks and times out
                accepted.setSoTimeout(5_000);
                final InputStream in = accepted.getInputStream();
                final byte[] buffer = new byte[4096];
                try {
                    while (in.read(buffer) != -1) {
                        // drain the ClientHello
                    }
                } catch (final SocketTimeoutException e) {
                    fail("Client socket was not closed after the TLS handshake timed out", e);
                }
            }
        }
    }

    /**
     * Creates a roster.
     *
     * @param size the size of the required roster
     */
    @NonNull
    private static RosterWithKeys genRosterLoadKeys(final int size) {
        return RosterWrapperFactory.randomRosterWithKeys(
                Randotron.create(), size, WeightGenerators.BALANCED_1000_PER_NODE);
    }
}
