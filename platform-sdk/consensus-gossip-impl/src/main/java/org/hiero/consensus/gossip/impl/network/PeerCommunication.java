// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network;

import static java.util.Objects.requireNonNull;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.framework.StoppableThread;
import org.hiero.base.concurrent.framework.TypedStoppableThread;
import org.hiero.base.concurrent.framework.config.StoppableThreadConfiguration;
import org.hiero.base.concurrent.interrupt.InterruptableRunnable;
import org.hiero.base.concurrent.locks.AutoClosableLock;
import org.hiero.base.concurrent.locks.Locks;
import org.hiero.base.concurrent.manager.ThreadManager;
import org.hiero.base.concurrent.throttle.StackTraceDeduplicator;
import org.hiero.consensus.concurrent.NodeThreadNameProvider;
import org.hiero.consensus.gossip.config.GossipConfig;
import org.hiero.consensus.gossip.config.SocketConfig;
import org.hiero.consensus.gossip.config.SyncConfig;
import org.hiero.consensus.gossip.impl.network.communication.NegotiationProtocols;
import org.hiero.consensus.gossip.impl.network.communication.ProtocolNegotiatorThread;
import org.hiero.consensus.gossip.impl.network.connectivity.InboundConnectionHandler;
import org.hiero.consensus.gossip.impl.network.protocol.Protocol;
import org.hiero.consensus.gossip.impl.network.protocol.ProtocolRunnable;
import org.hiero.consensus.gossip.impl.network.topology.ConnectionManagerFactory;
import org.hiero.consensus.gossip.impl.network.topology.DynamicConnectionManagers;
import org.hiero.consensus.gossip.impl.network.topology.StaticTopology;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;

/**
 * Opening and monitoring of new connections for gossip/broadcast neighbours.
 */
public class PeerCommunication implements ConnectionTracker {

    private static final Logger logger = LogManager.getLogger(PeerCommunication.class);
    public static final String PLATFORM_THREAD_POOL_NAME = "platform-core";

    private final AutoClosableLock peerLock = Locks.createAutoLock();
    private final NetworkMetrics networkMetrics;
    private StaticTopology topology;
    private final KeysAndCerts ownKeysAndCerts;
    private final Configuration configuration;
    private final Time time;
    private List<PeerInfo> peers;
    private DynamicConnectionManagers connectionManagers;
    private ThreadManager threadManager;
    private final NodeId selfId;
    private final int selfPort;
    private final StackTraceDeduplicator socketExceptionDeduplicator;
    private List<ProtocolRunnable> handshakeProtocols;
    private List<Protocol> protocolList;
    private PeerConnectionServer connectionServer;

    private final Map<Object, DedicatedStoppableThread<NodeId>> dedicatedThreads = new HashMap<>();
    private final List<DedicatedStoppableThread<NodeId>> dedicatedThreadsToModify = new ArrayList<>();
    private boolean started = false;
    private boolean stopped = false;
    private TypedStoppableThread<InterruptableRunnable> connectionServerThread;

    /**
     * Create manager of communication with neighbouring nodes for exchanging events.
     *
     * @param configuration   the platform configuration
     * @param metrics         the metrics system
     * @param time            source of time
     * @param peers           the current list of peers
     * @param selfId          this node's ID
     * @param selfPort        the port this node listens on for incoming connections
     * @param ownKeysAndCerts private keys and public certificates for this node
     * @param socketExceptionDeduplicator remembers which socket exception stack traces were already logged in full
     */
    public PeerCommunication(
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final List<PeerInfo> peers,
            @NonNull final NodeId selfId,
            final int selfPort,
            @NonNull final KeysAndCerts ownKeysAndCerts,
            @NonNull final StackTraceDeduplicator socketExceptionDeduplicator) {

        this.configuration = requireNonNull(configuration);
        this.time = requireNonNull(time);
        this.ownKeysAndCerts = requireNonNull(ownKeysAndCerts);
        this.peers = Collections.unmodifiableList(requireNonNull(peers));
        this.selfId = requireNonNull(selfId);
        this.selfPort = selfPort;
        this.socketExceptionDeduplicator = requireNonNull(socketExceptionDeduplicator);

        this.networkMetrics = new NetworkMetrics(metrics, selfId, peers);
        metrics.addUpdater(networkMetrics::update);

        this.topology = new StaticTopology(peers, selfId);
    }

    /**
     * Second half of constructor, to initialize things which cannot be passed in the constructor for whatever reasons
     *
     * @param threadManager      the thread manager
     * @param handshakeProtocols list of handshake protocols for new connections
     * @param protocols          list of peer protocols for handling data for established connection
     */
    public void initialize(
            @NonNull final ThreadManager threadManager,
            @NonNull final List<ProtocolRunnable> handshakeProtocols,
            @NonNull final List<Protocol> protocols) {

        this.threadManager = threadManager;
        this.handshakeProtocols = handshakeProtocols;
        this.protocolList = protocols;

        this.connectionManagers = new DynamicConnectionManagers(
                configuration, time, selfId, peers, this, ownKeysAndCerts, topology, ConnectionManagerFactory.DEFAULT);

        this.connectionServer = createConnectionServer();

        final GossipConfig gossipConfig = configuration.getConfigData(GossipConfig.class);

        final NodeThreadNameProvider threadNaming = new NodeThreadNameProvider()
                .setNodeId(selfId)
                .setComponent(PLATFORM_THREAD_POOL_NAME)
                .setThreadName("connectionServer");

        final StoppableThreadConfiguration<InterruptableRunnable> stc = new StoppableThreadConfiguration<>(
                        threadManager)
                .setWork(connectionServer)
                .setPriority(gossipConfig.connectionServerThreadPriority())
                .setThreadNameProvider(threadNaming.supplier());
        this.connectionServerThread = stc.build();

        registerDedicatedThreads(buildProtocolThreads(topology.getNeighbors()));
    }

    /**
     * @return network metrics to register data about communication traffic and latencies
     */
    public NetworkMetrics getNetworkMetrics() {
        return networkMetrics;
    }

    /**
     * Modify list of current connected peers. Notify all underlying components. In case data for the same peer changes
     * (one with same nodeId), it should be present in both removed and added lists, with old data in removed and fresh
     * data in added. Internally it will be first removed and then added, so there can be a short moment when it will
     * drop out of the network if disconnect happens at a bad moment.
     *
     * @param added   peers to be added
     * @param removed peers to be removed
     */
    public void addRemovePeers(@NonNull final List<PeerInfo> added, @NonNull final List<PeerInfo> removed) {
        requireNonNull(added);
        requireNonNull(removed);

        if (added.isEmpty() && removed.isEmpty()) {
            return;
        }

        List<DedicatedStoppableThread<NodeId>> threads = new ArrayList<>();

        try (final var ignored = peerLock.lock()) {
            Map<NodeId, PeerInfo> newPeers = new HashMap<>();
            for (PeerInfo peer : peers) {
                newPeers.put(peer.nodeId(), peer);
            }

            for (PeerInfo peerInfo : removed) {
                PeerInfo previousPeer = newPeers.remove(peerInfo.nodeId());
                if (previousPeer == null) {
                    logger.warn("Peer info for nodeId: {} not found for removal", peerInfo.nodeId());
                } else {

                    threads.add(new DedicatedStoppableThread<NodeId>(peerInfo.nodeId(), null));
                }
            }

            for (PeerInfo peerInfo : added) {
                PeerInfo oldData = newPeers.put(peerInfo.nodeId(), peerInfo);
                if (oldData != null) {
                    logger.warn(
                            "Peer info for nodeId: {} replaced without removal, new data {}, old data {}",
                            peerInfo.nodeId(),
                            peerInfo,
                            oldData);
                }
            }

            // maybe sort peers before converting to list to preserve similar order for various interations/prinouts?
            this.peers = List.copyOf(newPeers.values());
            this.topology = new StaticTopology(peers, selfId);

            connectionManagers.addRemovePeers(added, removed, topology);
            connectionServer.replacePeers(peers);

            threads.addAll(
                    buildProtocolThreads(added.stream().map(PeerInfo::nodeId).toList()));

            // having it inside the locked block is not really helping much, if addRemovePeers is called
            // concurrently, things WILL get messed up, but at least we won't fail with concurrent modification exc
            registerDedicatedThreads(threads);
            applyDedicatedThreadsToModify();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void newConnectionOpened(@NonNull final Connection sc) {
        requireNonNull(sc);
        networkMetrics.connectionEstablished(sc);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void connectionClosed(final boolean outbound, @NonNull final Connection conn) {
        requireNonNull(conn);
        networkMetrics.recordDisconnect(conn);
    }

    /**
     * Spin up all the threads registered for already existing peers
     */
    public void start() {
        if (started) {
            throw new IllegalStateException("Gossip already started");
        }
        started = true;

        this.connectionServerThread.start();

        applyDedicatedThreadsToModify();
    }

    /**
     * Stop all network threads
     */
    public void stop() {
        if (!started) {
            throw new IllegalStateException("Gossip not started");
        }
        stopped = true;

        this.connectionServerThread.stop();

        for (final DedicatedStoppableThread dst : dedicatedThreads.values()) {
            dst.thread().interrupt(); // aggressive interrupt to avoid hanging for a long time
            dst.thread().stop();
        }
    }

    /**
     * Stop all network threads (if still running), close the server socket and every peer socket, and shut down the
     * pool handling incoming connections. After this call, this object must not be used anymore.
     */
    public void destroy() {
        try (final var ignored = peerLock.lock()) {
            final boolean threadsRunning = started && !stopped;
            stopped = true;
            if (threadsRunning) {
                // accept() has a timeout, so the server thread notices the stop request and closes the server socket
                connectionServerThread.stop();
            }
            if (connectionServer != null) {
                connectionServer.destroy();
            }
            if (connectionManagers != null) {
                // closing the sockets first unblocks protocol threads waiting in socket I/O
                connectionManagers.closeCurrentConnections();
            }
            if (threadsRunning) {
                for (final DedicatedStoppableThread<NodeId> dst : dedicatedThreads.values()) {
                    dst.thread().interrupt();
                    dst.thread().stop();
                }
            }
            dedicatedThreads.clear();
            dedicatedThreadsToModify.clear();
            if (connectionManagers != null) {
                // close connections opened by outbound managers while their threads were being stopped
                connectionManagers.disconnectAll();
            }
        }
    }

    private List<DedicatedStoppableThread<NodeId>> buildProtocolThreads(Collection<NodeId> peers) {

        final GossipConfig gossipConfig = configuration.getConfigData(GossipConfig.class);
        final SyncConfig syncConfig = configuration.getConfigData(SyncConfig.class);
        final Duration hangingThreadDuration = gossipConfig.hangingThreadDuration();
        final ArrayList<DedicatedStoppableThread<NodeId>> syncProtocolThreads =
                new ArrayList<DedicatedStoppableThread<NodeId>>();
        for (final NodeId otherId : peers) {

            StoppableThreadConfiguration stc = new StoppableThreadConfiguration<>(threadManager)
                    .setPriority(Thread.NORM_PRIORITY)
                    .setHangingThreadPeriod(hangingThreadDuration)
                    .setWork(new ProtocolNegotiatorThread(
                            connectionManagers.getManager(otherId),
                            syncConfig.syncSleepAfterFailedNegotiation(),
                            handshakeProtocols,
                            new NegotiationProtocols(protocolList.stream()
                                    .map(protocol -> protocol.createPeerInstance(otherId))
                                    .toList()),
                            socketExceptionDeduplicator));
            stc.setThreadNameProvider(new NodeThreadNameProvider()
                    .setOtherNodeId(otherId)
                    .setNodeId(selfId)
                    .setComponent(PLATFORM_THREAD_POOL_NAME)
                    .setThreadName("SyncProtocolWith" + otherId)
                    .supplier());

            syncProtocolThreads.add(new DedicatedStoppableThread<NodeId>(otherId, stc.build()));
        }
        return syncProtocolThreads;
    }

    private PeerConnectionServer createConnectionServer() {
        var inboundConnectionHandler = new InboundConnectionHandler(
                configuration, time, this, peers, selfId, connectionManagers::newConnection);
        // allow other members to create connections to me
        // Assume all ServiceEndpoints use the same port and use the port from the first endpoint.
        // Previously, this code used a "local port" corresponding to the internal endpoint,
        // which should normally be the second entry in the endpoints list if it's obtained via
        // a regular AddressBook -> Roster conversion.
        // The assumption must be correct, otherwise, if ports were indeed different, then the old code
        // using the AddressBook would never have listened on a port associated with the external endpoint,
        // thus not allowing anyone to connect to the node from outside the local network, which we'd have noticed.
        var socketFactory = NetworkUtils.createSocketFactory(selfId, peers, ownKeysAndCerts, configuration);
        return new PeerConnectionServer(
                threadManager,
                selfPort,
                inboundConnectionHandler,
                socketFactory,
                configuration.getConfigData(SocketConfig.class).maxSocketAcceptThreads());
    }

    /**
     * Registers threads which should be started when {@link #start()} method is called and stopped on {@link #stop()}
     * Order in which this method is called is important, so don't call it concurrently without external control.
     *
     * @param things thread to start
     */
    private void registerDedicatedThreads(final @NonNull Collection<DedicatedStoppableThread<NodeId>> things) {
        requireNonNull(things);
        dedicatedThreadsToModify.addAll(things);
    }

    /**
     * Should be called after {@link #registerDedicatedThreads(Collection)} to actually start/stop threads; it is split
     * into half because this method can be called only for running system, so during startup, dedicated threads will be
     * registered a lot earlier than started Method can be called many times, it will be no-op if no dedicate thread
     * changes were made in meantime Do NOT call this method concurrently; it is not protected against such access and
     * can have undefined behaviour
     */
    private void applyDedicatedThreadsToModify() {
        if (!started) {
            logger.warn("Cannot apply dedicated threads status when gossip is not started");
            return;
        }
        for (DedicatedStoppableThread<NodeId> dst : dedicatedThreadsToModify) {
            var newThread = dst.thread();
            var oldThread = dedicatedThreads.remove(dst.key());
            if (newThread == null) {
                if (oldThread != null && oldThread.thread() != null) {
                    // we are doing interrupt here (and below) instead of stop(), because stop() can block forever
                    // in case of non-cooperating thread blocking in strange place; as future extension, stop()
                    // behaviour can be extended to do best effort stop only, to avoid locking thread
                    oldThread.thread().interrupt();
                } else {
                    logger.warn("Dedicated thread {} was not found, but we were asked to stop it", dst.key());
                }
            } else {
                if (oldThread != null && oldThread.thread() != null) {
                    oldThread.thread().interrupt();
                }
                dedicatedThreads.put(dst.key(), dst);
                newThread.start();
            }
        }
        dedicatedThreadsToModify.clear();
    }
}

/**
 * Represents a thread created for a specific context
 *
 * @param key    opaque context for which this thread is created
 * @param thread thread itself, to be started/stopped/forgotten depending on the key context
 */
record DedicatedStoppableThread<E>(@NonNull E key, @Nullable StoppableThread thread) {}
