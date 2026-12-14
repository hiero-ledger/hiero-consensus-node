// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.container;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.state.roster.Roster;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.consensus.gossip.config.GossipConfig_;
import org.hiero.consensus.gossip.config.NetworkEndpoint;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.QuiescenceCommand;
import org.hiero.otter.fixtures.InstrumentedNode;
import org.hiero.otter.fixtures.MiniNode;
import org.hiero.otter.fixtures.Node;
import org.hiero.otter.fixtures.TimeManager;
import org.hiero.otter.fixtures.TransactionGenerator;
import org.hiero.otter.fixtures.container.network.NetworkBehavior;
import org.hiero.otter.fixtures.internal.AbstractNetwork;
import org.hiero.otter.fixtures.internal.NodeIdAssignment;
import org.hiero.otter.fixtures.internal.RegularTimeManager;
import org.hiero.otter.fixtures.internal.network.ConnectionKey;
import org.hiero.otter.fixtures.internal.result.ConsensusRoundPool;
import org.hiero.otter.fixtures.network.Topology.ConnectionState;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * An implementation of {@link org.hiero.otter.fixtures.Network} for the container environment. This class provides a
 * basic structure for a container network but does not implement all functionalities yet.
 */
public class ContainerNetwork extends AbstractNetwork {

    private static final Logger log = LogManager.getLogger();

    private final Network network = Network.newNetwork();
    private final RegularTimeManager timeManager;
    private final Path rootOutputDirectory;
    private final ContainerTransactionGenerator transactionGenerator;
    private final ImageFromDockerfile dockerImage;
    private final Executor executor = Executors.newCachedThreadPool();
    private final ConsensusRoundPool consensusRoundPool = new ConsensusRoundPool();

    private ToxiproxyContainer toxiproxyContainer;
    private NetworkBehavior networkBehavior;
    private final boolean proxyEnabled;
    private final boolean gcLoggingEnabled;
    private final boolean debugEnabled;
    private final List<String> jvmArgs;

    /**
     * Constructor for {@link ContainerNetwork}.
     *
     * @param timeManager          the time manager to use
     * @param transactionGenerator the transaction generator to use
     * @param rootOutputDirectory  the root output directory for the network
     * @param nodeIdAssignment     how node IDs are assigned to the nodes that are created
     * @param proxyEnabled         {@code true} if the toxiproxy should be enabled; {@code false} otherwise
     * @param gcLoggingEnabled     {@code true} if GC logging should be enabled for all node processes; {@code false} otherwise
     * @param debugEnabled         {@code true} if a debugger should be able to attach to the processes in the containers;
     *                             {@code false} otherwise
     * @param jvmArgs              additional JVM arguments to pass to all node processes
     */
    public ContainerNetwork(
            @NonNull final RegularTimeManager timeManager,
            @NonNull final ContainerTransactionGenerator transactionGenerator,
            @NonNull final Path rootOutputDirectory,
            @NonNull final NodeIdAssignment nodeIdAssignment,
            final boolean proxyEnabled,
            final boolean gcLoggingEnabled,
            final boolean debugEnabled,
            @NonNull final List<String> jvmArgs) {
        super(new Random(), nodeIdAssignment);
        this.timeManager = requireNonNull(timeManager);
        this.transactionGenerator = requireNonNull(transactionGenerator);
        this.rootOutputDirectory = requireNonNull(rootOutputDirectory);
        this.dockerImage = new ImageFromDockerfile()
                .withDockerfile(Path.of("..", "consensus-otter-docker-app", "build", "data", "Dockerfile"));
        transactionGenerator.setNodesSupplier(this::nodes);
        this.proxyEnabled = proxyEnabled;
        this.gcLoggingEnabled = gcLoggingEnabled;
        this.debugEnabled = debugEnabled;
        this.jvmArgs = List.copyOf(requireNonNull(jvmArgs));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    protected TimeManager timeManager() {
        return timeManager;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    protected TransactionGenerator transactionGenerator() {
        return transactionGenerator;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void onConnectionsChanged(@NonNull final Map<ConnectionKey, ConnectionState> connections) {
        if (networkBehavior != null) {
            networkBehavior.onConnectionsChanged(nodes(), connections);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void recreateConnections(@NonNull final Map<ConnectionKey, ConnectionState> connections) {
        if (networkBehavior != null && toxiproxyContainer != null) {
            toxiproxyContainer.restart();
            networkBehavior.reconnect(toxiproxyContainer.getHost(), toxiproxyContainer.getControlPort(), connections);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    protected ContainerNode doCreateNode(@NonNull final NodeId nodeId, @NonNull final KeysAndCerts keysAndCerts) {
        final Path outputDir = rootOutputDirectory.resolve(NODE_IDENTIFIER_FORMAT.formatted(nodeId.id()));
        final ContainerNode node = new ContainerNode(
                nodeId,
                timeManager,
                keysAndCerts,
                network,
                dockerImage,
                outputDir,
                networkConfiguration,
                consensusRoundPool,
                gcLoggingEnabled,
                debugEnabled,
                jvmArgs);
        timeManager.addTimeTickReceiver(node);
        return node;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    protected InstrumentedNode doCreateInstrumentedNode(
            @NonNull final NodeId nodeId, @NonNull final KeysAndCerts keysAndCerts) {
        final Path outputDir = rootOutputDirectory.resolve(NODE_IDENTIFIER_FORMAT.formatted(nodeId.id()));
        final InstrumentedContainerNode node = new InstrumentedContainerNode(
                nodeId,
                timeManager,
                keysAndCerts,
                network,
                dockerImage,
                outputDir,
                networkConfiguration,
                consensusRoundPool,
                gcLoggingEnabled,
                debugEnabled,
                jvmArgs);
        timeManager.addTimeTickReceiver(node);
        return node;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    protected MiniNode doCreateMiniNode(@NonNull final NodeId nodeId, @NonNull final KeysAndCerts keysAndCerts) {
        // MiniNodes are not implemented, but we can return a regular ContainerNode for now.
        return doCreateNode(nodeId, keysAndCerts);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void preStartHook(@NonNull final Roster roster) {
        if (proxyEnabled) {
            // set up the toxiproxy container and network behavior
            toxiproxyContainer = new ToxiproxyContainer(network);
            toxiproxyContainer.start();
            final String toxiproxyHost = toxiproxyContainer.getHost();
            final int toxiproxyPort = toxiproxyContainer.getMappedPort(ToxiproxyContainer.CONTROL_PORT);
            final String toxiproxyIpAddress = toxiproxyContainer.getNetworkIpAddress();
            networkBehavior = new NetworkBehavior(toxiproxyHost, toxiproxyPort, roster, toxiproxyIpAddress);

            // override the endpoint for each node with the corresponding proxy endpoint
            for (final Node sender : nodes()) {
                final List<NetworkEndpoint> endpointOverrides = nodes().stream()
                        .filter(receiver -> !receiver.equals(sender))
                        .map(receiver -> networkBehavior.getProxyEndpoint(sender, receiver))
                        .toList();
                ((ContainerNode) sender)
                        .configuration()
                        .setNetworkEndpoints(GossipConfig_.ENDPOINT_OVERRIDES, endpointOverrides);
            }
        }
    }

    @Override
    protected void doSendQuiescenceCommand(@NonNull final QuiescenceCommand command, @NonNull final Duration timeout) {
        for (final Node node : nodes()) {
            executor.execute(() -> node.withTimeout(timeout).sendQuiescenceCommand(command));
        }
    }

    /**
     * Shuts down the network and cleans up resources. Once this method is called, the network cannot be started again.
     * This method is idempotent and can be called multiple times without any side effects.
     */
    void destroy() {
        log.info("Destroying network...");
        transactionGenerator.stop();
        nodes().forEach(node -> ((ContainerNode) node).destroy());
        consensusRoundPool.destroy();
        if (toxiproxyContainer != null) {
            toxiproxyContainer.stop();
        }
        network.close();
    }
}
