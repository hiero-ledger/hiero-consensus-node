// SPDX-License-Identifier: Apache-2.0
package com.swirlds.platform.builder;

import static com.swirlds.platform.state.NoOpConsensusStateEventHandler.NO_OP_CONSENSUS_STATE_EVENT_HANDLER;
import static org.hiero.consensus.AdapterModuleBuilder.createModule;

import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.node.base.ServiceEndpoint;
import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.hiero.base.concurrent.BlockingResourceProvider;
import org.hiero.base.crypto.KeyGeneratingException;
import org.hiero.base.crypto.SigningSchema;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.adapter.common.NodeStatusProxy;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.event.NoOpIntakeEventCounter;
import org.hiero.consensus.event.creator.EventCreatorModule;
import org.hiero.consensus.event.intake.EventIntakeModule;
import org.hiero.consensus.fakes.crypto.KeysAndCertsGenerator;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.gossip.GossipModule;
import org.hiero.consensus.gossip.ReservedSignedStateResult;
import org.hiero.consensus.hashgraph.HashgraphModule;
import org.hiero.consensus.io.RecycleBin;
import org.hiero.consensus.io.SimpleRecycleBin;
import org.hiero.consensus.iss.detection.FatalErrorConsumer;
import org.hiero.consensus.iss.detection.IssDetectionModule;
import org.hiero.consensus.main.ConsensusLayer;
import org.hiero.consensus.main.ConsensusModuleBuilder;
import org.hiero.consensus.main.ModulesConfig;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.TransactionLimits;
import org.hiero.consensus.metrics.statistics.EventPipelineTracker;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.roster.RosterWrapperHistory;
import org.hiero.consensus.monitoring.FallenBehindMonitor;
import org.hiero.consensus.pces.PcesModule;
import org.hiero.consensus.state.SavedStateController;
import org.hiero.consensus.state.StateModule;
import org.hiero.consensus.state.nexus.DefaultLatestCompleteStateNexus;
import org.hiero.consensus.state.nexus.LatestCompleteStateNexus;
import org.hiero.consensus.state.nexus.LockFreeStateNexus;
import org.hiero.consensus.state.nexus.SignedStateNexus;
import org.hiero.consensus.state.persistence.DefaultSavedStateController;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.status.monitor.StatusMonitorModule;
import org.hiero.consensus.transaction.handling.TransactionHandlingModule;
import org.hiero.consensus.wiring.framework.model.WiringModel;

/**
 * A factory class for creating no-op instances of various consensus modules.
 */
public class ConsensusNoOpModules {
    /**
     * Create and initialize a no-op instance of the {@link EventCreatorModule}.
     *
     * @param model         the wiring model
     * @param configuration the configuration
     * @return an initialized no-op instance of {@code EventCreatorModule}
     */
    public static EventCreatorModule createNoOpEventCreatorModule(
            @NonNull final WiringModel model, @NonNull final Configuration configuration) {
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final SecureRandom random = new SecureRandom();
        final KeysAndCerts keysAndCerts;
        try {
            keysAndCerts = KeysAndCertsGenerator.generate(selfId, SigningSchema.ED25519, random, random);
        } catch (final Exception e) {
            throw new RuntimeException("Exception thrown while creating dummy KeysAndCerts", e);
        }
        final RosterEntry rosterEntry = new RosterEntry(selfId.id(), 0L, Bytes.EMPTY, List.of());
        final RosterWrapper roster = RosterWrapper.of(new Roster(List.of(rosterEntry)));

        final String eventCreatorImplementation =
                configuration.getConfigData(ModulesConfig.class).eventCreator();
        final EventCreatorModule eventCreatorModule =
                createModule(EventCreatorModule.class, eventCreatorImplementation);
        eventCreatorModule.initialize(
                model, configuration, metrics, time, random, keysAndCerts, roster, selfId, List::of, () -> false);
        return eventCreatorModule;
    }

    /**
     * Create and initialize a no-op instance of the {@link EventIntakeModule}.
     *
     * @param model         the wiring model
     * @param configuration the configuration
     * @return an initialized no-op instance of {@code EventIntakeModule}
     */
    public static EventIntakeModule createNoOpEventIntakeModule(
            @NonNull final WiringModel model, @NonNull final Configuration configuration) {
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final RosterEntry rosterEntry = new RosterEntry(selfId.id(), 0L, Bytes.EMPTY, List.of());
        final RosterWrapper roster = RosterWrapper.of(new Roster(List.of(rosterEntry)));
        final RosterWrapperHistory rosterHistory =
                new RosterWrapperHistory(List.of(new RosterWrapperHistory.Entry(0L, roster)));
        final IntakeEventCounter intakeEventCounter = new NoOpIntakeEventCounter();
        final TransactionLimits transactionLimits = new TransactionLimits(0, 0);
        final EventPipelineTracker eventPipelineTracker = null;

        final String eventIntakeImplementation =
                configuration.getConfigData(ModulesConfig.class).eventIntake();
        final EventIntakeModule eventIntakeModule = createModule(EventIntakeModule.class, eventIntakeImplementation);
        eventIntakeModule.initialize(
                model,
                configuration,
                metrics,
                time,
                rosterHistory,
                intakeEventCounter,
                transactionLimits,
                eventPipelineTracker);
        return eventIntakeModule;
    }

    /**
     * Create and initialize a no-op instance of the {@link PcesModule}.
     *
     * @param model         the wiring model
     * @param configuration the configuration
     * @param statusMonitorModule the status monitor module
     * @return an initialized no-op instance of {@code PcesModule}
     */
    @NonNull
    public static PcesModule createNoOpPcesModule(
            @NonNull final WiringModel model,
            @NonNull final Configuration configuration,
            @NonNull final StatusMonitorModule statusMonitorModule) {
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final RecycleBin recycleBin = new SimpleRecycleBin();
        final FileSystemManager fileSystemManager = new FileSystemManager();
        final long startingRound = 0L;
        final Runnable flushPrimaryPipeline = () -> {};
        final Runnable signalEndOfPcesReplay = () -> {};
        final EventPipelineTracker eventPipelineTracker = null;

        final PcesModule pcesModule = ConsensusModuleBuilder.createModule(
                PcesModule.class, "org.hiero.consensus.pces.noop.impl.test.fixtures");
        pcesModule.initialize(
                model,
                configuration,
                metrics,
                time,
                selfId,
                recycleBin,
                fileSystemManager,
                startingRound,
                flushPrimaryPipeline,
                statusMonitorModule,
                signalEndOfPcesReplay,
                eventPipelineTracker);
        return pcesModule;
    }

    /**
     * Create and initialize a no-op instance of the {@link HashgraphModule}.
     *
     * @param model         the wiring model
     * @param configuration the configuration
     * @return an initialized no-op instance of {@code HashgraphModule}
     */
    public static HashgraphModule createNoOpHashgraphModule(
            @NonNull final WiringModel model, @NonNull final Configuration configuration) {
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final RosterEntry rosterEntry = new RosterEntry(selfId.id(), 0L, Bytes.EMPTY, List.of());
        final RosterWrapper roster = RosterWrapper.of(new Roster(List.of(rosterEntry)));
        final String hashgraphImplementation =
                configuration.getConfigData(ModulesConfig.class).hashgraph();
        final HashgraphModule hashgraphModule = createModule(HashgraphModule.class, hashgraphImplementation);
        final EventPipelineTracker eventPipelineTracker = null;
        hashgraphModule.initialize(
                model, configuration, metrics, time, roster, selfId, instant -> false, eventPipelineTracker, 0L);
        return hashgraphModule;
    }

    /**
     * Create and initialize a no-op instance of the {@link GossipModule}.
     *
     * @param model                 the wiring model
     * @param configuration         the configuration
     * @param stateLifecycleManager the state lifecycle manager
     * @return an initialized no-op instance of {@code GossipModule}
     */
    @NonNull
    public static GossipModule createNoOpGossipModule(
            @NonNull final WiringModel model,
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager) {
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final KeysAndCerts keysAndCerts;
        final Bytes certificate;
        try {
            keysAndCerts = KeysAndCertsGenerator.generate(selfId);
            certificate = Bytes.wrap(keysAndCerts.sigCert().getEncoded());
        } catch (final GeneralSecurityException | KeyGeneratingException e) {
            // These exceptions should not occur since we are using default values
            throw new RuntimeException(e);
        }
        final RosterEntry rosterEntry = new RosterEntry(selfId.id(), 0L, certificate, List.of(ServiceEndpoint.DEFAULT));
        final RosterWrapper roster = RosterWrapper.of(new Roster(List.of(rosterEntry)));
        final SemanticVersion appVersion = SemanticVersion.DEFAULT;
        final IntakeEventCounter intakeEventCounter = new NoOpIntakeEventCounter();
        final Supplier<ReservedSignedState> latestCompleteStateSupplier = ReservedSignedState::createNullReservation;
        final BlockingResourceProvider<ReservedSignedStateResult> reservedSignedStateResultPromise =
                new BlockingResourceProvider<>();
        final FallenBehindMonitor fallenBehindMonitor = new FallenBehindMonitor(roster, metrics, selfId, 0);
        final String gossipImplementation =
                configuration.getConfigData(ModulesConfig.class).gossip();
        final GossipModule gossipModule = createModule(GossipModule.class, gossipImplementation);
        gossipModule.initialize(
                model,
                configuration,
                metrics,
                time,
                keysAndCerts,
                roster,
                selfId,
                appVersion,
                intakeEventCounter,
                latestCompleteStateSupplier,
                reservedSignedStateResultPromise,
                fallenBehindMonitor,
                stateLifecycleManager,
                Map.of());
        return gossipModule;
    }

    /**
     * Create and initialize a no-op instance of the {@link IssDetectionModule}.
     *
     * @param model             the wiring model
     * @param configuration     the configuration
     * @param fileSystemManager the file system manager
     * @return an initialized no-op instance of {@code IssDetectionModule}
     */
    @NonNull
    public static IssDetectionModule createNoOpIssDetectionModule(
            @NonNull final WiringModel model,
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager) {
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final RosterEntry rosterEntry = new RosterEntry(selfId.id(), 0L, Bytes.EMPTY, List.of());
        final Roster roster = new Roster(List.of(rosterEntry));
        final long initialStateRound = 0L;
        final long latestFreezeRound = 0L;
        final FatalErrorConsumer fatalErrorConsumer = (_, _, _) -> {};

        return new IssDetectionModule(
                model,
                configuration,
                metrics,
                time,
                roster,
                selfId,
                fileSystemManager,
                initialStateRound,
                latestFreezeRound,
                fatalErrorConsumer);
    }

    /**
     * Create and initialize a no-op instance of the {@link TransactionHandlingModule}.
     *
     * @param model                 the wiring model
     * @param configuration         the configuration
     * @param stateLifecycleManager the state lifecycle manager
     * @return an initialized no-op instance of {@code TransactionHandlingModule}
     */
    @NonNull
    public static TransactionHandlingModule createNoOpTransactionHandlingModule(
            @NonNull final WiringModel model,
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager,
            @NonNull final NodeStatusProxy nodeStatusProxy) {
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final SignedStateNexus latestImmutableStateNexus = new LockFreeStateNexus();
        final SemanticVersion appVersion = SemanticVersion.DEFAULT;

        return new TransactionHandlingModule(
                model,
                configuration,
                metrics,
                time,
                latestImmutableStateNexus,
                NO_OP_CONSENSUS_STATE_EVENT_HANDLER,
                stateLifecycleManager,
                nodeStatusProxy,
                appVersion,
                selfId);
    }

    /**
     * Create and initialize a no-op instance of the {@link StateModule}.
     *
     * @param model             the wiring model
     * @param configuration     the configuration
     * @param fileSystemManager the file system manager
     * @return an initialized no-op instance of {@code StateModule}
     */
    @NonNull
    public static StateModule createNoOpStateManagementModule(
            @NonNull final WiringModel model,
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager,
            @NonNull final ConsensusLayer consensusLayer) {
        final NodeId selfId = NodeId.FIRST_NODE_ID;
        final KeysAndCerts keysAndCerts;
        try {
            keysAndCerts = KeysAndCertsGenerator.generate(selfId);
        } catch (final Exception e) {
            throw new RuntimeException("Exception thrown while creating dummy KeysAndCerts", e);
        }
        final String mainClassName = "mainClassName";
        final String swirldName = "swirldName";
        final LatestCompleteStateNexus latestCompleteStateNexus =
                new DefaultLatestCompleteStateNexus(configuration, metrics);
        final SavedStateController savedStateController = new DefaultSavedStateController(configuration);

        return new StateModule(
                model,
                configuration,
                metrics,
                time,
                fileSystemManager,
                keysAndCerts,
                mainClassName,
                selfId,
                swirldName,
                stateLifecycleManager,
                latestCompleteStateNexus,
                savedStateController,
                consensusLayer);
    }

    /**
     * Create and initialize a no-op instance of the {@link StatusMonitorModule}.
     *
     * @param model the {@link WiringModel}
     * @param configuration the {@link Configuration}
     * @return the no-op {@link StatusMonitorModule}
     */
    public static StatusMonitorModule createNoOpStatusMonitorModule(
            @NonNull final WiringModel model, @NonNull final Configuration configuration) {
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final NodeId selfId = NodeId.FIRST_NODE_ID;

        return new StatusMonitorModule(model, configuration, metrics, time, selfId);
    }
}
