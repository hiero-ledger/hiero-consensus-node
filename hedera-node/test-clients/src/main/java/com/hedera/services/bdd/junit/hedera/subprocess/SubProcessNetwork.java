// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.hedera.subprocess;

import static com.hedera.node.app.hapi.utils.CommonPbjConverters.fromPbj;
import static com.hedera.node.app.info.DiskStartupNetworks.GENESIS_NETWORK_JSON;
import static com.hedera.node.app.info.DiskStartupNetworks.OVERRIDE_NETWORK_JSON;
import static com.hedera.services.bdd.junit.hedera.ExternalPath.APPLICATION_PROPERTIES;
import static com.hedera.services.bdd.junit.hedera.ExternalPath.BLOCK_STREAMS_PARENT_DIR;
import static com.hedera.services.bdd.junit.hedera.ExternalPath.DATA_CONFIG_DIR;
import static com.hedera.services.bdd.junit.hedera.ExternalPath.LOG4J2_XML;
import static com.hedera.services.bdd.junit.hedera.ExternalPath.WORKING_DIR;
import static com.hedera.services.bdd.junit.hedera.NodeSelector.byNodeId;
import static com.hedera.services.bdd.junit.hedera.subprocess.ProcessUtils.awaitStatus;
import static com.hedera.services.bdd.junit.hedera.utils.NetworkUtils.classicMetadataFor;
import static com.hedera.services.bdd.junit.hedera.utils.NetworkUtils.generateNetworkConfig;
import static com.hedera.services.bdd.junit.hedera.utils.WorkingDirUtils.CANDIDATE_ROSTER_JSON;
import static com.hedera.services.bdd.spec.TargetNetworkType.SUBPROCESS_NETWORK;
import static com.hedera.services.bdd.suites.utils.sysfiles.BookEntryPojo.asOctets;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.WAITING_FOR_LEDGER_ID;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toMap;
import static org.hiero.base.concurrent.interrupt.Uninterruptable.abortAndThrowIfInterrupted;
import static org.hiero.consensus.model.status.PlatformStatus.ACTIVE;

import com.google.protobuf.ByteString;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.node.app.info.DiskStartupNetworks;
import com.hedera.node.app.tss.TssBlockHashSigner;
import com.hedera.node.app.workflows.handle.HandleWorkflow;
import com.hedera.node.internal.network.Network;
import com.hedera.node.internal.network.NodeMetadata;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.stream.ReadableStreamingData;
import com.hedera.services.bdd.junit.extensions.NetworkTargetingExtension;
import com.hedera.services.bdd.junit.hedera.AbstractGrpcNetwork;
import com.hedera.services.bdd.junit.hedera.BlockNodeMode;
import com.hedera.services.bdd.junit.hedera.HederaNetwork;
import com.hedera.services.bdd.junit.hedera.HederaNode;
import com.hedera.services.bdd.junit.hedera.NodeSelector;
import com.hedera.services.bdd.junit.hedera.subprocess.SubProcessNode.ReassignPorts;
import com.hedera.services.bdd.junit.hedera.utils.NetworkUtils;
import com.hedera.services.bdd.junit.hedera.utils.WorkingDirUtils;
import com.hedera.services.bdd.spec.HapiPropertySource;
import com.hedera.services.bdd.spec.TargetNetworkType;
import com.hedera.services.bdd.spec.infrastructure.HapiClients;
import com.hedera.services.bdd.spec.props.MapPropertySource;
import com.hedera.services.bdd.spec.utilops.FakeNmt;
import com.hederahashgraph.api.proto.java.ServiceEndpoint;
import com.hederahashgraph.api.proto.java.Transaction;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;

/**
 * A network of Hedera nodes started in subprocesses and accessed via gRPC. Unlike
 * nodes in a remote or embedded network, its nodes support lifecycle operations like
 * stopping and restarting.
 */
public class SubProcessNetwork extends AbstractGrpcNetwork implements HederaNetwork {
    private static final Logger log = LogManager.getLogger(SubProcessNetwork.class);

    public static final String SHARED_NETWORK_NAME = "SHARED_NETWORK";
    public static final Duration LEDGER_ID_TIMEOUT = Duration.ofMinutes(1);
    private static final Duration LEDGER_ID_RETRY_BACKOFF = Duration.ofMillis(100);

    // 3 gRPC ports, 2 gossip ports, 1 Prometheus
    private static final int PORTS_PER_NODE = 6;
    private static final SplittableRandom RANDOM = new SplittableRandom();
    private static final int FIRST_CANDIDATE_PORT = 30000;
    private static final int LAST_CANDIDATE_PORT = 40000;

    private static final String SUBPROCESS_HOST = "127.0.0.1";
    private static final ByteString SUBPROCESS_ENDPOINT = asOctets(SUBPROCESS_HOST);
    private static final GrpcPinger GRPC_PINGER = new GrpcPinger();
    private static final PrometheusClient PROMETHEUS_CLIENT = new PrometheusClient();

    private static int nextGrpcPort;
    private static int nextNodeOperatorPort;
    private static int nextInternalGossipPort;
    private static int nextExternalGossipPort;
    private static int nextPrometheusPort;
    private static boolean nextPortsInitialized = false;

    /**
     * The port bases of one network, captured from the static {@code next*Port} cursors when the network is built
     * (or its ports are reassigned). Node {@code i} binds {@code grpc + 2i}, {@code nodeOperator + i},
     * {@code internalGossip + 2i}, {@code externalGossip + 2i} and {@code prometheus + i}. Several isolated networks
     * coexist in one JVM, so a network must never derive ports for nodes added later from the static cursors,
     * which by then hold whichever network was built last.
     */
    private record PortLayout(int grpc, int nodeOperator, int internalGossip, int externalGossip, int prometheus) {
        static PortLayout current() {
            return new PortLayout(
                    nextGrpcPort,
                    nextNodeOperatorPort,
                    nextInternalGossipPort,
                    nextExternalGossipPort,
                    nextPrometheusPort);
        }
    }

    private final Map<Long, AccountID> pendingNodeAccounts = new HashMap<>();
    private final AtomicReference<DeferredRun> ready = new AtomicReference<>();

    private long maxNodeId;

    /** How many nodes the network started with; its genesis nodes have ids {@code 0} to this size less one. */
    private final int genesisSize;

    private PortLayout ports;
    private Network network;
    private Map<NodeId, KeysAndCerts> nodeKeys;
    private final long shard;
    private final long realm;

    private final List<Consumer<HederaNode>> postInitWorkingDirActions = new ArrayList<>();
    private final List<Consumer<HederaNetwork>> onReadyListeners = new ArrayList<>();
    /** The block stream directories of removed nodes, which still hold the history before their replacements. */
    private final List<Path> departedBlockStreamDirs = new ArrayList<>();

    private BlockNodeMode blockNodeMode = BlockNodeMode.NONE;

    @Nullable
    private UnaryOperator<Network> overrideCustomizer = null;

    private final Map<Long, List<String>> applicationPropertyOverrides = new HashMap<>();

    /**
     * Wraps a runnable, allowing us to defer running it until we know we are the privileged runner
     * out of potentially several concurrent threads.
     */
    private static class DeferredRun {
        private static final Duration SCHEDULING_TIMEOUT = Duration.ofSeconds(10);

        /**
         * Counts down when the runnable has been scheduled by the creating thread.
         */
        private final CountDownLatch latch = new CountDownLatch(1);
        /**
         * The runnable to be completed asynchronously.
         */
        private final Runnable runnable;
        /**
         * The future result, if this supplier was the privileged one.
         */
        @Nullable
        private CompletableFuture<Void> future;

        public DeferredRun(@NonNull final Runnable runnable) {
            this.runnable = requireNonNull(runnable);
        }

        /**
         * Schedules the supplier to run asynchronously, marking it as the privileged supplier for this entity.
         */
        public void runAsync() {
            future = CompletableFuture.runAsync(runnable);
            latch.countDown();
        }

        /**
         * Blocks until the future result is available, then returns it.
         */
        public @NonNull CompletableFuture<Void> futureOrThrow() {
            awaitScheduling();
            return requireNonNull(future);
        }

        private void awaitScheduling() {
            if (future == null) {
                abortAndThrowIfInterrupted(
                        () -> {
                            if (!latch.await(SCHEDULING_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                                throw new IllegalStateException(
                                        "Result future not scheduled within " + SCHEDULING_TIMEOUT);
                            }
                        },
                        "Interrupted while awaiting scheduling of the result future");
            }
        }
    }

    private SubProcessNetwork(
            @NonNull final String networkName, @NonNull final List<SubProcessNode> nodes, long shard, long realm) {
        super(networkName, nodes.stream().map(node -> (HederaNode) node).toList());
        this.shard = shard;
        this.realm = realm;
        this.maxNodeId =
                Collections.max(nodes.stream().map(SubProcessNode::getNodeId).toList());
        this.genesisSize = nodes.size();
        this.ports = PortLayout.current();
        final var networkWithKeys = generateNetworkConfig(nodes(), ports.internalGossip(), ports.externalGossip());
        this.network = networkWithKeys.network();
        this.nodeKeys = networkWithKeys.keysAndCerts();
        this.postInitWorkingDirActions.add(this::configureApplicationProperties);
        this.postInitWorkingDirActions.add(SubProcessNetwork::configurePlatformSettings);
    }

    /**
     * Creates a shared network of sub-process nodes with the given size.
     *
     * @param size the number of nodes in the network
     * @return the shared network
     */
    public static synchronized HederaNetwork newSharedNetwork(
            String networkName, final int size, final long shard, final long realm) {
        if (NetworkTargetingExtension.SHARED_NETWORK.get() != null) {
            throw new UnsupportedOperationException("Only one shared network allowed per launcher session");
        }
        final var sharedNetwork = liveNetwork(networkName, size, shard, realm);
        NetworkTargetingExtension.SHARED_NETWORK.set(sharedNetwork);
        return sharedNetwork;
    }

    /**
     * Creates a new isolated subprocess network. Unlike {@link #newSharedNetwork}, multiple
     * isolated networks may coexist in the same launcher session. Used by
     * {@link com.hedera.services.bdd.junit.extensions.MultiNetworkExtension}.
     *
     * <p>Lays ports out for node ids {@code [0, nodeIdSlots)} while starting only nodes {@code [0, size)}, so nodes
     * added later (e.g. via {@link #addNode(long)}) get ports that collide neither with this network's other nodes
     * nor with another network's window.
     *
     * @param name         unique network name (used for working directory isolation)
     * @param size         number of nodes
     * @param nodeIdSlots  number of node ids to lay ports out for; must be at least {@code size}
     * @param shard        shard number
     * @param realm        realm number
     * @param firstGrpcPort starting gRPC port; pass -1 to auto-allocate
     * @return the new (not yet started) network
     */
    public static synchronized SubProcessNetwork newIsolatedNetwork(
            @NonNull final String name,
            final int size,
            final int nodeIdSlots,
            final long shard,
            final long realm,
            final int firstGrpcPort) {
        if (nodeIdSlots < size) {
            throw new IllegalArgumentException(
                    "nodeIdSlots (" + nodeIdSlots + ") must be at least the network size (" + size + ")");
        }
        if (firstGrpcPort > 0) {
            initializeNextPortsForNetwork(nodeIdSlots, firstGrpcPort);
        } else {
            initializeNextPortsForNetwork(nodeIdSlots);
        }
        final var network = new SubProcessNetwork(
                name,
                IntStream.range(0, size)
                        .mapToObj(nodeId -> new SubProcessNode(
                                classicMetadataFor(
                                        nodeId,
                                        name,
                                        SUBPROCESS_HOST,
                                        name,
                                        nextGrpcPort,
                                        nextNodeOperatorPort,
                                        nextInternalGossipPort,
                                        nextExternalGossipPort,
                                        nextPrometheusPort,
                                        shard,
                                        realm),
                                GRPC_PINGER,
                                PROMETHEUS_CLIENT))
                        .toList(),
                shard,
                realm);
        Runtime.getRuntime().addShutdownHook(new Thread(network::terminate));
        return network;
    }

    /**
     * Returns the network type; for now this is always
     * {@link TargetNetworkType#SUBPROCESS_NETWORK}.
     *
     * @return the network type
     */
    @Override
    public TargetNetworkType type() {
        return SUBPROCESS_NETWORK;
    }

    /**
     * Starts all nodes in the network.
     */
    @Override
    public void start() {
        startAllNodes(HederaNode::start);
    }

    /**
     * Starts all nodes in the network with the given config (software) version, instead of the JVM-global
     * {@code LifecycleTest.CURRENT_CONFIG_VERSION} that {@link #start()} uses.
     *
     * <p>Multi-network tests start each network at version 0: a network may boot after another network's
     * upgrade restart has bumped the global counter, and its genesis state must not carry that higher version,
     * or a later same-version restart (e.g. {@code FakeNmt.restartNode}, which uses version 0) is refused as a
     * downgrade.
     *
     * @param configVersion the config version to start the nodes with
     */
    public void start(final int configVersion) {
        startAllNodes(node -> ((SubProcessNode) node).startWithConfigVersion(configVersion));
    }

    private void startAllNodes(@NonNull final Consumer<HederaNode> startAction) {
        nodes.forEach(node -> {
            node.initWorkingDir(network);
            writeNodeSigningKey(node);
            executePostInitWorkingDirActions(node);
            startAction.accept(node);
        });
    }

    /**
     * Add a listener to be notified when the network is ready.
     * @param listener the listener to notify when the network is ready
     */
    public void onReady(@NonNull final Consumer<HederaNetwork> listener) {
        requireNonNull(listener);
        if (ready.get() != null) {
            throw new IllegalStateException("Listeners must be registered before awaitReady()");
        }
        onReadyListeners.add(listener);
    }

    private void executePostInitWorkingDirActions(HederaNode node) {
        for (Consumer<HederaNode> action : postInitWorkingDirActions) {
            action.accept(node);
        }
    }

    /**
     * Forcibly stops all nodes in the network.
     */
    @Override
    public void terminate() {
        // Then stop network nodes first to prevent new streaming requests
        nodes.forEach(HederaNode::stopFuture);
    }

    /**
     * Waits for all nodes in the network to be ready within the given timeout.
     */
    @Override
    public void awaitReady(@NonNull final Duration timeout) {
        if (ready.get() == null) {
            log.info(
                    "Newly waiting for network '{}' to be ready in thread '{}'",
                    name(),
                    Thread.currentThread().getName());
            final var deferredRun = new DeferredRun(() -> {
                final var deadline = Instant.now().plus(timeout);
                // Block until all nodes are ACTIVE and ready to handle transactions
                nodes.forEach(node -> awaitStatus(node, Duration.between(Instant.now(), deadline), ACTIVE));
                // Even when restarting a HapiTest network, it will have always gone through genesis in the test
                // lifecycle
                nodes.forEach(node -> node.logFuture(HandleWorkflow.SYSTEM_ENTITIES_CREATED_MSG)
                        .orTimeout(10, TimeUnit.SECONDS)
                        .join());
                nodes.forEach(node -> CompletableFuture.anyOf(
                                // Only the block stream uses TSS, so it is deactivated when streamMode=RECORDS
                                node.logFuture("blockStream.streamMode = RECORDS")
                                        .orTimeout(3, TimeUnit.MINUTES),
                                node.logFuture(TssBlockHashSigner.SIGNER_READY_MSG)
                                        .orTimeout(30, TimeUnit.MINUTES))
                        .join());
                this.clients = HapiClients.clientsFor(this);
                awaitLedgerIdReady(deadline);
            });
            // We only need one thread to wait for readiness
            if (ready.compareAndSet(null, deferredRun)) {
                deferredRun.runAsync();
                // Only attach onReady listeners once
                deferredRun.futureOrThrow().thenRun(() -> onReadyListeners.forEach(listener -> listener.accept(this)));
            }
        }
        ready.get().futureOrThrow().join();
    }

    /**
     * Wait for the ledger id to be set on the target network.
     * @param timeout the maximum time to wait for the ledger id to be set
     */
    public void awaitLedgerId(@NonNull final Duration timeout) {
        awaitLedgerIdReady(Instant.now().plus(timeout));
    }

    private void awaitLedgerIdReady(@NonNull final Instant deadline) {
        final var accountId = fromPbj(nodes.getFirst().getAccountId());
        final var ledgerIdDeadline = earlierOf(deadline, Instant.now().plus(LEDGER_ID_TIMEOUT));
        while (!Instant.now().isAfter(ledgerIdDeadline)) {
            try {
                final var status = requireNonNull(this.clients)
                        .getCryptoSvcStub(accountId, false, false)
                        .cryptoTransfer(Transaction.getDefaultInstance())
                        .getNodeTransactionPrecheckCode();
                if (status != WAITING_FOR_LEDGER_ID) {
                    return;
                }
            } catch (Throwable t) {
                // gRPC server may not be fully ready immediately after the port binds; retry
                log.info(
                        "Transient error probing ledger-id readiness for '{}', will retry: {}", name(), t.getMessage());
            }
            abortAndThrowIfInterrupted(
                    () -> TimeUnit.MILLISECONDS.sleep(LEDGER_ID_RETRY_BACKOFF.toMillis()),
                    "Interrupted while waiting for ledger id readiness");
        }
        throw new IllegalStateException("Network '" + name() + "' did not resolve ledger-id by " + ledgerIdDeadline);
    }

    private static @NonNull Instant earlierOf(@NonNull final Instant first, @NonNull final Instant second) {
        return first.isBefore(second) ? first : second;
    }

    /**
     * Updates the account id for the node with the given id.
     *
     * @param nodeId the node id
     * @param accountId the account id
     */
    public void updateNodeAccount(final long nodeId, final AccountID accountId) {
        final var nodes = nodesFor(byNodeId(nodeId));
        if (!nodes.isEmpty()) {
            ((SubProcessNode) nodes.getFirst()).reassignNodeAccountIdFrom(accountId);
        } else {
            pendingNodeAccounts.put(nodeId, accountId);
        }
    }

    /**
     * Sets a one-time use customizer for use during the next {@literal override-network.json} refresh.
     * @param overrideCustomizer the customizer to apply to the override network
     */
    public void setOneTimeOverrideCustomizer(@NonNull final UnaryOperator<Network> overrideCustomizer) {
        requireNonNull(overrideCustomizer);
        this.overrideCustomizer = overrideCustomizer;
    }

    /**
     * Refreshes the node <i>override-network.json</i> files with the weights from the latest
     * <i>candidate-roster.json</i> (if present); and reassigns ports to avoid binding conflicts.
     */
    public void refreshOverrideWithNewPorts() {
        log.info("Reassigning ports for network '{}' starting from {}", name(), ports.grpc());
        reinitializePorts();
        log.info("  -> Network '{}' ports now starting from {}", name(), ports.grpc());
        nodes.forEach(node -> {
            final int nodeId = (int) node.getNodeId();
            ((SubProcessNode) node)
                    .reassignPorts(
                            ports.grpc() + nodeId * 2,
                            ports.nodeOperator() + nodeId,
                            ports.internalGossip() + nodeId * 2,
                            ports.externalGossip() + nodeId * 2,
                            ports.prometheus() + nodeId);
        });
        final var weights = maybeLatestCandidateWeights();
        final var nwk =
                NetworkUtils.generateNetworkConfig(nodes, ports.internalGossip(), ports.externalGossip(), weights);
        network = nwk.network();
        nodeKeys = nwk.keysAndCerts();
        refreshOverrideNetworks(ReassignPorts.YES);
    }

    /**
     * Refreshes the clients for the network, e.g. after reassigning metadata.
     */
    public void refreshClients() {
        HapiClients.tearDown();
        this.clients = HapiClients.clientsFor(this);
    }

    /**
     * Rebuilds only this network's clients for its current nodes, e.g. after {@link #addNode(long)} or
     * {@link #removeNode(NodeSelector)}, closing the channels of the given departed nodes. Unlike
     * {@link #refreshClients()}, it leaves other networks' channels in this JVM untouched.
     *
     * @param departedNodeUris the {@code host:port} gRPC URIs of nodes no longer in this network
     */
    public void refreshClientsForCurrentNodes(@NonNull final List<String> departedNodeUris) {
        requireNonNull(departedNodeUris);
        HapiClients.removeChannelsFor(departedNodeUris);
        this.clients = HapiClients.clientsFor(this);
    }

    /**
     * Removes the matching node from the network and updates the <i>config.txt</i> file for the remaining nodes
     * from the given source.
     *
     * @param selector the selector for the node to remove
     */
    public void removeNode(@NonNull final NodeSelector selector) {
        requireNonNull(selector);
        final var node = getRequiredNode(selector);
        node.stopFuture();
        departedBlockStreamDirs.add(
                node.getExternalPath(BLOCK_STREAMS_PARENT_DIR).toAbsolutePath());
        nodes.remove(node);
        final var nwk = NetworkUtils.generateNetworkConfig(
                nodes, ports.internalGossip(), ports.externalGossip(), latestCandidateWeights());
        network = nwk.network();
        nodeKeys = nwk.keysAndCerts();
        refreshOverrideNetworks(ReassignPorts.NO);
    }

    /**
     * Returns the block stream directories that together hold this network's block history: those of its current
     * nodes, then those of nodes removed from it. A node added after genesis only writes the blocks from when it
     * joined, so the earlier history is only in the directories of the nodes it replaced.
     * See {@link com.hedera.node.app.hapi.utils.blocks.BlockStreamAccess#readBlockHistory(List)}.
     *
     * @return the block stream directories, current nodes first
     */
    public List<Path> blockStreamHistoryDirs() {
        final List<Path> dirs = new ArrayList<>();
        nodes.forEach(
                node -> dirs.add(node.getExternalPath(BLOCK_STREAMS_PARENT_DIR).toAbsolutePath()));
        dirs.addAll(departedBlockStreamDirs);
        return dirs.stream().distinct().toList();
    }

    /**
     * Adds a node with the given id to the network and updates the <i>config.txt</i> file for the remaining nodes
     * from the given source.
     *
     * @param nodeId the id of the node to add
     */
    public void addNode(final long nodeId) {
        final var i = Collections.binarySearch(
                nodes.stream().map(HederaNode::getNodeId).toList(), nodeId);
        if (i >= 0) {
            throw new IllegalArgumentException("Node with id " + nodeId + " already exists in network");
        }
        this.maxNodeId = Math.max(maxNodeId, nodeId);
        final var insertionPoint = -i - 1;
        final var node = new SubProcessNode(
                classicMetadataFor(
                        (int) nodeId,
                        name(),
                        SUBPROCESS_HOST,
                        SHARED_NETWORK_NAME.equals(name()) ? null : name(),
                        // Port bases; classicMetadataFor adds the node id offsets itself
                        ports.grpc(),
                        ports.nodeOperator(),
                        ports.internalGossip(),
                        ports.externalGossip(),
                        ports.prometheus(),
                        shard,
                        realm),
                GRPC_PINGER,
                PROMETHEUS_CLIENT);
        final var accountId = pendingNodeAccounts.remove(nodeId);
        if (accountId != null) {
            node.reassignNodeAccountIdFrom(accountId);
        }
        nodes.add(insertionPoint, node);
        final var nwk = NetworkUtils.generateNetworkConfig(
                nodes, ports.internalGossip(), ports.externalGossip(), latestCandidateWeights());
        network = nwk.network();
        nodeKeys = nwk.keysAndCerts();
        nodes.get(insertionPoint).initWorkingDir(network);
        writeNodeSigningKey(nodes.get(insertionPoint));
        if (blockNodeMode.equals(BlockNodeMode.SIMULATOR)) {
            executePostInitWorkingDirActions(node);
        }

        refreshOverrideNetworks(ReassignPorts.NO);
    }

    /**
     * Returns the gossip endpoints that can be automatically managed by this {@link SubProcessNetwork}
     * for the given node id.
     *
     * @return the gossip endpoints
     */
    public List<ServiceEndpoint> gossipEndpointsForNextNodeId() {
        return gossipEndpointsFor(maxNodeId + 1);
    }

    /**
     * Returns the gRPC endpoint that can be automatically managed by this {@link SubProcessNetwork}
     * for the given node id.
     *
     * @return the gRPC endpoint
     */
    public ServiceEndpoint grpcEndpointForNextNodeId() {
        return grpcEndpointFor(maxNodeId + 1);
    }

    /**
     * Returns the gossip endpoints (internal, external) this network assigns to node {@code nodeId}.
     *
     * @param nodeId the node id
     * @return the gossip endpoints
     */
    public List<ServiceEndpoint> gossipEndpointsFor(final long nodeId) {
        return List.of(
                endpointFor(ports.internalGossip() + (int) nodeId * 2),
                endpointFor(ports.externalGossip() + (int) nodeId * 2));
    }

    /**
     * Returns the gRPC endpoint this network assigns to node {@code nodeId}.
     *
     * @param nodeId the node id
     * @return the gRPC endpoint
     */
    public ServiceEndpoint grpcEndpointFor(final long nodeId) {
        return endpointFor(ports.grpc() + (int) nodeId * 2);
    }

    /**
     * Returns how many nodes the network started with; its genesis nodes have ids {@code 0} to this size less one,
     * and any node with a higher id was added later.
     *
     * @return the number of genesis nodes
     */
    public int genesisSize() {
        return genesisSize;
    }

    /**
     * Returns the highest node id this network has ever had; the next node created on it gets this plus one.
     *
     * @return the highest node id
     */
    public long maxNodeId() {
        return maxNodeId;
    }

    /**
     * Runs this network's post-init working-dir actions (application properties, platform settings, and any
     * actions callers registered via {@link #getPostInitWorkingDirActions()}) for a node added by
     * {@link #addNode(long)}, which only initializes the working dir. Call it before the node first starts.
     *
     * @param nodeId the id of the added node
     */
    public void runPostInitWorkingDirActions(final long nodeId) {
        executePostInitWorkingDirActions(getRequiredNode(byNodeId(nodeId)));
    }

    /**
     * Rewrites the <i>genesis-network.json</i> of a node added by {@link #addNode(long)} with the network as it is now.
     * {@link #addNode(long)} writes it from the network at that point, so of several nodes added for the same
     * upgrade, all but the last would start with a roster missing the nodes added after them (and fail to reconnect
     * to a state with the full roster). Call before the node first starts.
     *
     * @param nodeId the id of the added node
     */
    public void refreshGenesisNetwork(final long nodeId) {
        final var node = getRequiredNode(byNodeId(nodeId));
        try {
            Files.writeString(
                    node.getExternalPath(DATA_CONFIG_DIR).resolve(GENESIS_NETWORK_JSON), Network.JSON.toJSON(network));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    protected HapiPropertySource networkOverrides() {
        return WorkingDirUtils.hapiTestStartupProperties();
    }

    /**
     * Creates a network of live (sub-process) nodes with the given name and size. This method is
     * synchronized because we don't want to re-use any ports across different networks.
     *
     * @param name the name of the network
     * @param size the number of nodes in the network
     * @return the network
     */
    private static synchronized HederaNetwork liveNetwork(
            @NonNull final String name, final int size, final long shard, final long realm) {
        if (!nextPortsInitialized) {
            initializeNextPortsForNetwork(size);
        }
        final var network = new SubProcessNetwork(
                name,
                IntStream.range(0, size)
                        .mapToObj(nodeId -> new SubProcessNode(
                                classicMetadataFor(
                                        nodeId,
                                        name,
                                        SUBPROCESS_HOST,
                                        SHARED_NETWORK_NAME.equals(name) ? null : name,
                                        nextGrpcPort,
                                        nextNodeOperatorPort,
                                        nextInternalGossipPort,
                                        nextExternalGossipPort,
                                        nextPrometheusPort,
                                        shard,
                                        realm),
                                GRPC_PINGER,
                                PROMETHEUS_CLIENT))
                        .toList(),
                shard,
                realm);
        Runtime.getRuntime().addShutdownHook(new Thread(network::terminate));
        return network;
    }

    /**
     * Writes the override <i>config.txt</i> and <i>override-network.json</i> files for each node in the network,
     * as implied by the current {@link SubProcessNetwork#network} field. (Note the weights in this {@code configTxt}
     * field are maintained in very brittle fashion by getting up-to-date values from {@code node0}'s
     * <i>candidate-roster.json</i> file during the {@link FakeNmt} operations that precede the upgrade; at some point
     * we should clean this up.)
     */
    private void refreshOverrideNetworks(@NonNull final ReassignPorts reassignPorts) {
        log.info("Refreshing override networks for '{}' - \n{}", name(), network);
        nodes.forEach(node -> {
            var overrideNetwork = network;
            if (overrideCustomizer != null) {
                // Apply the override customizer to the network
                overrideNetwork = overrideCustomizer.apply(overrideNetwork);
            }
            final var genesisNetworkPath = node.getExternalPath(DATA_CONFIG_DIR).resolve(GENESIS_NETWORK_JSON);
            final var isGenesis = genesisNetworkPath.toFile().exists();
            // Only write override-network.json if a node is not starting from genesis; otherwise it will adopt
            // an override roster in a later round after its genesis reconnect and immediately ISS
            if (!isGenesis) {
                try {
                    Files.writeString(
                            node.getExternalPath(DATA_CONFIG_DIR).resolve(OVERRIDE_NETWORK_JSON),
                            Network.JSON.toJSON(overrideNetwork));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            } else if (reassignPorts == ReassignPorts.YES) {
                // If reassigning points, ensure any genesis-network.json for this node has the new ports
                final var genesisNetwork =
                        DiskStartupNetworks.loadNetworkFrom(genesisNetworkPath).orElseThrow();
                final var nodePorts = overrideNetwork.nodeMetadata().stream()
                        .map(NodeMetadata::rosterEntryOrThrow)
                        .collect(toMap(RosterEntry::nodeId, RosterEntry::gossipEndpoint));
                final var updatedNetwork = genesisNetwork
                        .copyBuilder()
                        .nodeMetadata(genesisNetwork.nodeMetadata().stream()
                                .map(metadata -> withReassignedPorts(
                                        metadata,
                                        nodePorts.get(
                                                metadata.rosterEntryOrThrow().nodeId())))
                                .toList())
                        .build();
                try {
                    Files.writeString(genesisNetworkPath, Network.JSON.toJSON(updatedNetwork));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        });
        overrideCustomizer = null;
    }

    private NodeMetadata withReassignedPorts(
            @NonNull final NodeMetadata metadata,
            @NonNull final List<com.hedera.hapi.node.base.ServiceEndpoint> endpoints) {
        return new NodeMetadata(
                metadata.rosterEntryOrThrow()
                        .copyBuilder()
                        .gossipEndpoint(endpoints)
                        .build(),
                metadata.nodeOrThrow()
                        .copyBuilder()
                        .gossipEndpoint(endpoints.getLast(), endpoints.getFirst())
                        .build());
    }

    private void reinitializePorts() {
        final var effectiveSize = (int) (maxNodeId + 1);
        final var firstGrpcPort = nodes().getFirst().getGrpcPort();
        final var totalPortsUsed = effectiveSize * PORTS_PER_NODE;
        final var newFirstGrpcPort = firstGrpcPort + totalPortsUsed;
        initializeNextPortsForNetwork(effectiveSize, newFirstGrpcPort);
        ports = PortLayout.current();
    }

    private ServiceEndpoint endpointFor(final int port) {
        return ServiceEndpoint.newBuilder()
                .setIpAddressV4(SUBPROCESS_ENDPOINT)
                .setPort(port)
                .build();
    }

    private static void initializeNextPortsForNetwork(final int size) {
        initializeNextPortsForNetwork(size, randomPortAfter(FIRST_CANDIDATE_PORT, size * PORTS_PER_NODE));
    }

    /**
     * Initializes the next ports for the network with the given size and first gRPC port.
     *
     * @param size the number of nodes in the network
     * @param firstGrpcPort the first gRPC port
     */
    public static void initializeNextPortsForNetwork(final int size, final int firstGrpcPort) {
        // Suppose firstGrpcPort is 10000 with 4 nodes in the network, then the port assignments are,
        //   - grpcPort = 10000, 10002, 10004, 10006
        //   - nodeOperatorPort = 10008, 10009, 10010, 10011
        //   - gossipPort = 10012, 10014, 10016, 10018
        //   - gossipTlsPort = 10013, 10015, 10017, 10019
        //   - prometheusPort = 10020, 10021, 10022, 10023
        nextGrpcPort = firstGrpcPort;
        nextNodeOperatorPort = nextGrpcPort + 2 * size;
        nextInternalGossipPort = nextNodeOperatorPort + size;
        nextExternalGossipPort = nextInternalGossipPort + 1;
        nextPrometheusPort = nextInternalGossipPort + 2 * size;
        nextPortsInitialized = true;
    }

    private static int randomPortAfter(final int firstAvailable, final int numRequired) {
        return RANDOM.nextInt(firstAvailable, LAST_CANDIDATE_PORT + 1 - numRequired);
    }

    /**
     * Loads and returns the node weights for the latest candidate roster, if available.
     *
     * @return the node weights, or an empty map if there is no <i>candidate-roster.json</i>
     */
    private Map<Long, Long> maybeLatestCandidateWeights() {
        try {
            return latestCandidateWeights();
        } catch (Exception ignore) {
            return Collections.emptyMap();
        }
    }

    /**
     * Loads and returns the node weights for the latest candidate roster.
     *
     * @return the node weights
     * @throws IllegalStateException if the <i>candidate-roster.json</i> file cannot be read or parsed
     */
    private Map<Long, Long> latestCandidateWeights() {
        final var candidateRosterPath =
                nodes().getFirst().metadata().workingDirOrThrow().resolve(CANDIDATE_ROSTER_JSON);
        try (final var fin = Files.newInputStream(candidateRosterPath)) {
            final var network = Network.JSON.parse(new ReadableStreamingData(fin));
            return network.nodeMetadata().stream()
                    .map(NodeMetadata::rosterEntryOrThrow)
                    .collect(toMap(RosterEntry::nodeId, RosterEntry::weight));
        } catch (IOException | ParseException e) {
            throw new IllegalStateException(e);
        }
    }

    public static int findAvailablePort() {
        // Find a random available port between 30000 and 40000
        int attempts = 0;
        while (attempts < 100) {
            int port = RANDOM.nextInt(FIRST_CANDIDATE_PORT, LAST_CANDIDATE_PORT);
            try (ServerSocket socket = new ServerSocket(port)) {
                return port;
            } catch (IOException e) {
                attempts++;
            }
        }
        throw new RuntimeException("Could not find available port after 100 attempts");
    }

    private void writeNodeSigningKey(@NonNull final HederaNode node) {
        final var nodeId = NodeId.of(node.getNodeId());
        final var kac = nodeKeys.get(nodeId);
        if (kac != null) {
            WorkingDirUtils.writeSigningKey(node.metadata().workingDirOrThrow(), node.getNodeId(), kac);
        }
    }

    public void configureApplicationProperties(HederaNode node) {
        // Update bootstrap properties for the node from bootstrapPropertyOverrides if there are any
        final var nodeId = node.getNodeId();
        // Overridable per-task defaults (build.gradle.kts prCheckDefaultOverrides -> hapi.spec.test.defaultOverrides,
        // e.g. accounts.clprAdmin=601) are applied via application.properties (ordinal 100), not the environment
        // (ordinal 300, used by ProcessUtils for the forced prCheckOverrides), so a spec can still override them with
        // overriding(...) / @ConfigOverride (ordinal 101). Merge them with any per-node overrides; a per-node override
        // wins.
        final var properties = new ArrayList<>(applicationPropertyOverrides.getOrDefault(nodeId, List.of()));
        ProcessUtils.prCheckDefaultOverrides().forEach((key, value) -> {
            if (!properties.contains(key)) {
                properties.add(key);
                properties.add(value);
            }
        });
        if (!properties.isEmpty()) {
            log.info("Configuring application properties for node {}: {}", nodeId, properties);
            Path appPropertiesPath = node.getExternalPath(APPLICATION_PROPERTIES);
            log.info(
                    "Attempting to update application.properties at path {} for node {}",
                    appPropertiesPath,
                    node.getNodeId());

            try {
                // First check if file exists and log current content
                if (Files.exists(appPropertiesPath)) {
                    String currentContent = Files.readString(appPropertiesPath);
                    log.info(
                            "Current application.properties content for node {}: {}", node.getNodeId(), currentContent);
                } else {
                    log.info(
                            "application.properties does not exist yet for node {}, will create new file",
                            node.getNodeId());
                }

                // Prepare the block stream config string
                StringBuilder propertyBuilder = new StringBuilder();
                for (int i = 0; i < properties.size(); i += 2) {
                    propertyBuilder.append(properties.get(i)).append("=").append(properties.get(i + 1));
                    if (i < properties.size() - 1) {
                        propertyBuilder.append(System.lineSeparator());
                    }
                }

                // Write the properties with CREATE and APPEND options
                Files.writeString(
                        appPropertiesPath,
                        propertyBuilder.toString(),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);

                // Verify the file was updated
                String updatedContent = Files.readString(appPropertiesPath);
                log.info(
                        "application.properties content after update for node {}: {}",
                        node.getNodeId(),
                        updatedContent);
            } catch (IOException e) {
                log.error("Failed to update application.properties for node {}: {}", node.getNodeId(), e.getMessage());
                throw new RuntimeException("Failed to update application.properties for node " + node.getNodeId(), e);
            }
        } else {
            log.info("No bootstrap property overrides for node {}", nodeId);
        }
    }

    private static final String PLATFORM_OVERRIDES_PROPERTY = "hapi.spec.platform.overrides";

    /**
     * Appends platform settings overrides to the {@code settings.txt} in the node's working directory.
     * These overrides only affect HAPI test subprocess nodes, not the shared dev configuration.
     * <p>
     * Defaults can be overridden per Gradle task via the {@code hapi.spec.platform.overrides} system
     * property, which accepts comma-separated {@code key=value} pairs.
     */
    private static void configurePlatformSettings(@NonNull final HederaNode node) {
        final var settingsPath = node.getExternalPath(WORKING_DIR).resolve("settings.txt");
        final var platformSettings = new LinkedHashMap<String, String>();
        platformSettings.put("platformStatus.observingStatusDelay", "0s");
        final var overrides = System.getProperty(PLATFORM_OVERRIDES_PROPERTY, "");
        if (!overrides.isBlank()) {
            for (final var override : overrides.split(",")) {
                final var parts = override.split("=", 2);
                if (parts.length == 2) {
                    platformSettings.put(parts[0].trim(), parts[1].trim());
                }
            }
        }
        try {
            final var sb = new StringBuilder();
            for (final var entry : platformSettings.entrySet()) {
                sb.append(System.lineSeparator())
                        .append(entry.getKey())
                        .append(",             ")
                        .append(entry.getValue());
            }
            sb.append(System.lineSeparator());
            Files.writeString(settingsPath, sb.toString(), StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public List<Consumer<HederaNode>> getPostInitWorkingDirActions() {
        return postInitWorkingDirActions;
    }

    @Override
    public long shard() {
        return shard;
    }

    @Override
    public long realm() {
        return realm;
    }

    @Override
    public PrometheusClient prometheusClient() {
        return PROMETHEUS_CLIENT;
    }

    /**
     * Configures the log level for the block node communication package in the node's log4j2.xml file.
     * This allows for more detailed logging of block streaming operations during tests.
     *
     * @param node the node whose logging configuration should be updated
     * @param logLevel the log level to set (e.g., "DEBUG", "INFO", "WARN")
     */
    public void configureBlockNodeCommunicationLogLevel(
            @NonNull final HederaNode node, @NonNull final String logLevel) {
        requireNonNull(node, "Node cannot be null");
        requireNonNull(logLevel, "Log level cannot be null");
        final Path loggerConfigPath = node.getExternalPath(LOG4J2_XML);
        try {
            // Read the existing XML file
            String xmlContent = Files.readString(loggerConfigPath);

            // Check if the logger configuration for streaming package exists
            if (xmlContent.contains("<Logger name=\"com.hedera.node.app.blocks.impl.streaming\" level=")) {
                // Update the existing logger configuration
                final String updatedXmlContent = xmlContent.replaceAll(
                        "<Logger name=\"com.hedera.node.app.blocks.impl.streaming\" level=\"[^\"]*\"",
                        "<Logger name=\"com.hedera.node.app.blocks.impl.streaming\" level=\"" + logLevel + "\"");

                // Write the updated XML back to the file
                Files.writeString(loggerConfigPath, updatedXmlContent);

                log.info("Updated existing com.hedera.node.app.blocks.impl.streaming logger to level {}", logLevel);
            } else {
                // If the logger configuration doesn't exist, add it
                final int insertPosition = xmlContent.lastIndexOf("</Loggers>");
                if (insertPosition != -1) {
                    // Create the new logger configuration
                    final StringBuilder newLogger = new StringBuilder();
                    newLogger
                            .append("    <Logger name=\"com.hedera.node.app.blocks.impl.streaming\" ")
                            .append("level=\"" + logLevel + "\" additivity=\"false\">\n")
                            .append("      <AppenderRef ref=\"Console\"/>\n")
                            .append("      <AppenderRef ref=\"RollingFile\"/>\n")
                            .append("    </Logger>\n\n");

                    // Insert the new logger configuration
                    final String updatedXmlContent =
                            xmlContent.substring(0, insertPosition) + newLogger + xmlContent.substring(insertPosition);

                    // Write the updated XML back to the file
                    Files.writeString(loggerConfigPath, updatedXmlContent);

                    log.info(
                            "Successfully added com.hedera.node.app.blocks.impl.streaming logger at level {}",
                            logLevel);
                } else {
                    log.info("Could not find </Loggers> tag in log4j2.xml");
                }
            }
        } catch (IOException e) {
            log.error("Error updating log4j2.xml: {}", e.getMessage());
        }
    }

    /**
     * Gets the current block node mode for this network.
     *
     * @return the current block node mode
     */
    public @NonNull BlockNodeMode getBlockNodeMode() {
        return blockNodeMode;
    }

    /**
     * Configure the block node mode for this network.
     * @param mode the block node mode to use
     */
    public void setBlockNodeMode(@NonNull final BlockNodeMode mode) {
        requireNonNull(mode, "Block node mode cannot be null");
        log.info("Setting block node mode from {} to {}", this.blockNodeMode, mode);
        this.blockNodeMode = mode;
    }

    public Map<Long, List<String>> getApplicationPropertyOverrides() {
        return applicationPropertyOverrides;
    }

    /**
     * Returns the effective startup properties as seen by the given node, in the node's own precedence: the
     * per-task PR-check overrides (process environment) beat that node's per-node application-property
     * overrides (e.g. those supplied by {@code @GenesisSubprocessTest}/{@code @HapiBlockNode}), which beat
     * the rest of this network's {@link #startupProperties() startup properties}.
     *
     * <p>This reads the <em>in-memory</em> per-node override map, not the node's on-disk
     * {@code application.properties}. That file also carries the {@code configuration/dev} base config
     * (e.g. {@code blockStream.streamMode}), which would otherwise mask the
     * per-task PR-check {@code streamMode}/{@code writerMode} overrides that reach the node only via the
     * process environment (and so are present in {@code startupProperties()} but not in the file).
     *
     * @param nodeId the node whose effective startup properties to resolve
     * @return startup properties with that node's per-node overrides layered under the PR-check overrides
     */
    @NonNull
    public HapiPropertySource effectiveStartupProperties(final long nodeId) {
        final var overrides = applicationPropertyOverrides.get(nodeId);
        if (overrides == null || overrides.isEmpty()) {
            return startupProperties();
        }
        // Overrides are a flat [key, value, key, value, ...] list (see configureApplicationProperties).
        final Map<String, String> overrideMap = new LinkedHashMap<>();
        for (int i = 0; i + 1 < overrides.size(); i += 2) {
            overrideMap.put(overrides.get(i), overrides.get(i + 1));
        }
        // The node gets PR-check overrides as environment variables, which beat its application.properties
        return HapiPropertySource.inPriorityOrder(
                new MapPropertySource(ProcessUtils.prCheckOverrides()),
                new MapPropertySource(overrideMap),
                startupProperties());
    }

    public Map<NodeId, KeysAndCerts> getNodeKeys() {
        return nodeKeys;
    }
}
