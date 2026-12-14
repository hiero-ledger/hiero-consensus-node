// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.hiero.base.utility.test.fixtures.RandomUtils;
import org.hiero.consensus.gossip.impl.gossip.Utilities;
import org.hiero.consensus.gossip.impl.network.topology.ConnectionManagerFactory;
import org.hiero.consensus.gossip.impl.network.topology.DynamicConnectionManagers;
import org.hiero.consensus.gossip.impl.network.topology.NetworkTopology;
import org.hiero.consensus.gossip.impl.network.topology.StaticTopology;
import org.hiero.consensus.gossip.impl.test.fixtures.network.TestConnectionManagerFactory;
import org.hiero.consensus.gossip.impl.test.fixtures.sync.FakeConnection;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DynamicConnectionManagersTest {

    private static List<Arguments> topologicalVariations() {
        return List.of(Arguments.of(10, 10), Arguments.of(20, 20), Arguments.of(50, 40), Arguments.of(60, 40));
    }

    @ParameterizedTest
    @MethodSource("topologicalVariations")
    void testShouldConnectToMe(final int numNodes) throws Exception {
        final Random r = RandomUtils.getRandomPrintSeed();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(r, numNodes);
        final NodeId selfId = roster.nodeIdAtIndex(r.nextInt(numNodes));

        final List<PeerInfo> peers = Utilities.createPeerInfoList(roster, selfId);
        final NetworkTopology topology = new StaticTopology(peers, selfId);

        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final DynamicConnectionManagers managers = new DynamicConnectionManagers(
                configuration,
                Time.getCurrent(),
                selfId,
                peers,
                mock(ConnectionTracker.class),
                mock(KeysAndCerts.class),
                topology,
                new TestConnectionManagerFactory(selfId));
        final List<NodeId> neighbors = topology.getNeighbors().stream().toList();
        final NodeId neighbor = neighbors.get(r.nextInt(neighbors.size()));

        if (topology.shouldConnectToMe(neighbor)) {
            final ConnectionManager manager = managers.getManager(neighbor);
            assertNotNull(manager, "should have a manager for this connection");
            assertFalse(manager.isOutbound(), "should be inbound connection");
            final Connection c1 = new FakeConnection(selfId, neighbor);
            managers.newConnection(c1);
            assertSame(c1, manager.waitForConnection(), "the manager should have received the connection supplied");
            assertTrue(c1.connected(), "a new inbound connection should be connected");
            final Connection c2 = new FakeConnection(selfId, neighbor);
            managers.newConnection(c2);
            assertFalse(c1.connected(), "the new connection should have disconnected the old one");
            assertSame(c2, manager.waitForConnection(), "c2 should have replaced c1");
        } else {
            final ConnectionManager manager = managers.getManager(neighbor);
            assertNotNull(manager, "should have a manager for this connection");
            assertTrue(manager.isOutbound(), "should be outbound connection");
            final Connection c = new FakeConnection(selfId, neighbor);
            managers.newConnection(c);
            assertFalse(
                    c.connected(), "if an illegal connection is established, it should be disconnected immediately");
        }
    }

    @ParameterizedTest
    @MethodSource("topologicalVariations")
    void testShouldConnectTo(final int numNodes) throws Exception {
        final Random r = RandomUtils.getRandomPrintSeed();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(r, numNodes);
        final NodeId selfId = roster.nodeIdAtIndex(r.nextInt(numNodes));
        final List<PeerInfo> peers = Utilities.createPeerInfoList(roster, selfId);
        final NetworkTopology topology = new StaticTopology(peers, selfId);
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final DynamicConnectionManagers managers = new DynamicConnectionManagers(
                configuration,
                Time.getCurrent(),
                selfId,
                peers,
                mock(ConnectionTracker.class),
                mock(KeysAndCerts.class),
                topology,
                new TestConnectionManagerFactory(selfId));
        final List<NodeId> neighbors = topology.getNeighbors().stream().toList();
        final NodeId neighbor = neighbors.get(r.nextInt(neighbors.size()));

        if (topology.shouldConnectTo(neighbor)) {
            final ConnectionManager manager = managers.getManager(neighbor);
            assertNotNull(manager, "should have a manager for this connection");
            assertTrue(manager.isOutbound(), "should be outbound connection");
            assertTrue(
                    manager.waitForConnection().connected(),
                    "outbound connections should be established by the manager");
        } else {
            final ConnectionManager manager = managers.getManager(neighbor);
            assertNotNull(manager, "should have a manager for this connection");
            assertFalse(manager.isOutbound(), "should be inbound connection");
        }
    }

    /**
     * Creates connection managers for a random network, with every manager a mock holding a mock connection.
     *
     * @param managers receives every manager created
     */
    private static DynamicConnectionManagers createMockedManagers(@NonNull final List<ConnectionManager> managers) {
        final Random r = RandomUtils.getRandomPrintSeed();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(r, 10);
        final NodeId selfId = roster.nodeIdAtIndex(r.nextInt(10));
        final List<PeerInfo> peers = Utilities.createPeerInfoList(roster, selfId);
        final ConnectionManagerFactory factory = new ConnectionManagerFactory() {
            @Override
            public ConnectionManager createInboundConnectionManager(@NonNull final PeerInfo otherPeer) {
                return createMockManager();
            }

            @Override
            public ConnectionManager createOutboundConnectionManager(
                    @NonNull final Configuration configuration,
                    @NonNull final Time time,
                    @NonNull final NodeId selfId,
                    @NonNull final PeerInfo otherPeer,
                    @NonNull final ConnectionTracker connectionTracker,
                    @NonNull final KeysAndCerts ownKeysAndCerts) {
                return createMockManager();
            }

            private ConnectionManager createMockManager() {
                final ConnectionManager manager = mock(ConnectionManager.class);
                final Connection connection = mock(Connection.class);
                lenient().when(manager.getConnection()).thenReturn(connection);
                managers.add(manager);
                return manager;
            }
        };
        final DynamicConnectionManagers connectionManagers = new DynamicConnectionManagers(
                new TestConfigBuilder().getOrCreateConfig(),
                Time.getCurrent(),
                selfId,
                peers,
                mock(ConnectionTracker.class),
                mock(KeysAndCerts.class),
                new StaticTopology(peers, selfId),
                factory);
        assertEquals(peers.size(), managers.size(), "there should be a manager for every peer");
        return connectionManagers;
    }

    @Test
    void closeCurrentConnectionsClosesEveryCurrentConnection() {
        final List<ConnectionManager> managers = new ArrayList<>();
        final DynamicConnectionManagers connectionManagers = createMockedManagers(managers);

        connectionManagers.closeCurrentConnections();

        for (final ConnectionManager manager : managers) {
            verify(manager.getConnection()).disconnect();
            // disconnect() waits for the manager's lock, which a running peer thread may hold indefinitely
            verify(manager, never()).disconnect();
        }
    }

    @Test
    void disconnectAllDisconnectsEveryManager() {
        final List<ConnectionManager> managers = new ArrayList<>();
        final DynamicConnectionManagers connectionManagers = createMockedManagers(managers);

        connectionManagers.disconnectAll();

        for (final ConnectionManager manager : managers) {
            verify(manager).disconnect();
        }
    }

    @Test
    void disconnectAllClosesPendingInboundConnection() throws Exception {
        final Random r = RandomUtils.getRandomPrintSeed();
        final RosterWrapper roster = RosterWrapperFactory.randomRoster(r, 10);
        // the node with the highest id has only inbound connections
        final NodeId selfId = IntStream.range(0, 10)
                .mapToObj(roster::nodeIdAtIndex)
                .max(Comparator.comparingLong(NodeId::id))
                .orElseThrow();
        final List<PeerInfo> peers = Utilities.createPeerInfoList(roster, selfId);
        final NetworkTopology topology = new StaticTopology(peers, selfId);
        final ConnectionManagerFactory factory = new ConnectionManagerFactory() {
            @Override
            public ConnectionManager createInboundConnectionManager(@NonNull final PeerInfo otherPeer) {
                return new InboundConnectionManager();
            }

            @Override
            public ConnectionManager createOutboundConnectionManager(
                    @NonNull final Configuration configuration,
                    @NonNull final Time time,
                    @NonNull final NodeId selfId,
                    @NonNull final PeerInfo otherPeer,
                    @NonNull final ConnectionTracker connectionTracker,
                    @NonNull final KeysAndCerts ownKeysAndCerts) {
                final ConnectionManager manager = mock(ConnectionManager.class);
                lenient().when(manager.getConnection()).thenReturn(mock(Connection.class));
                return manager;
            }
        };
        final DynamicConnectionManagers connectionManagers = new DynamicConnectionManagers(
                new TestConfigBuilder().getOrCreateConfig(),
                Time.getCurrent(),
                selfId,
                peers,
                mock(ConnectionTracker.class),
                mock(KeysAndCerts.class),
                topology,
                factory);
        final NodeId inboundPeer = topology.getNeighbors().stream()
                .filter(topology::shouldConnectToMe)
                .findFirst()
                .orElseThrow();
        // a connection accepted by the server, but not yet taken by the peer thread
        final FakeConnection pending = new FakeConnection(selfId, inboundPeer);
        connectionManagers.newConnection(pending);

        connectionManagers.closeCurrentConnections();
        connectionManagers.disconnectAll();

        assertFalse(pending.connected(), "the pending inbound connection should be closed");
    }
}
