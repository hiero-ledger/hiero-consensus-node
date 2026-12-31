// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app;

import static com.hedera.hapi.node.base.ResponseCodeEnum.DUPLICATE_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.NOT_SUPPORTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PLATFORM_NOT_ACTIVE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.UNKNOWN;
import static com.hedera.hapi.util.HapiUtils.SEMANTIC_VERSION_COMPARATOR;
import static com.hedera.hapi.util.HapiUtils.functionOf;
import static com.hedera.node.app.history.impl.ProofControllers.isWrapsExtensible;
import static com.hedera.node.app.quiescence.QuiescenceUtils.isRelevantTransaction;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.nodeSignedTxWith;
import static com.hedera.node.app.util.HederaAsciiArt.HEDERA;
import static com.hedera.node.config.types.BlockStreamWriterMode.FILE_AND_GRPC;
import static com.hedera.node.config.types.BlockStreamWriterMode.GRPC;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.BOTH;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static com.swirlds.platform.system.InitTrigger.GENESIS;
import static com.swirlds.platform.system.InitTrigger.RECONNECT;
import static com.swirlds.platform.system.InitTrigger.RESTART;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.hiero.consensus.adapter.common.system.SystemExitCode.UPGRADE_FROM_NON_FREEZE_STATE;
import static org.hiero.consensus.adapter.common.system.SystemExitUtils.exitSystem;
import static org.hiero.consensus.main.model.ConsensusLayerConstants.GENESIS_ROUND;
import static org.hiero.consensus.model.status.PlatformStatus.STARTING_UP;
import static org.hiero.consensus.platformstate.PlatformStateUtils.consensusTimestampOf;
import static org.hiero.consensus.platformstate.PlatformStateUtils.creationSemanticVersionOf;
import static org.hiero.consensus.platformstate.PlatformStateUtils.freezeTimeOf;
import static org.hiero.consensus.platformstate.PlatformStateUtils.lastFrozenTimeOf;
import static org.hiero.consensus.platformstate.PlatformStateUtils.roundOf;
import static org.hiero.consensus.platformstate.V0540PlatformStateSchema.PLATFORM_STATE_STATE_ID;
import static org.hiero.consensus.roster.RosterUtils.rosterFrom;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.cryptography.wraps.WRAPSLibraryBridge;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.hapi.node.base.Duration;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.ThrottleDefinitions;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.platform.event.StateSignatureTransaction;
import com.hedera.hapi.platform.state.PlatformState;
import com.hedera.hapi.util.HapiUtils;
import com.hedera.hapi.util.UnknownHederaFunctionality;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.BlockStreamService;
import com.hedera.node.app.blocks.InitialStateHash;
import com.hedera.node.app.blocks.impl.BlockStreamManagerImpl;
import com.hedera.node.app.blocks.impl.BoundaryStateChangeListener;
import com.hedera.node.app.blocks.impl.ImmediateStateChangeListener;
import com.hedera.node.app.config.BootstrapConfigProviderImpl;
import com.hedera.node.app.config.ConfigProviderImpl;
import com.hedera.node.app.fees.FeeService;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.hints.impl.BlockHashSigning;
import com.hedera.node.app.hints.impl.HintsGenerationWeights;
import com.hedera.node.app.hints.impl.HintsLibraryImpl;
import com.hedera.node.app.hints.impl.ReadableHintsStoreImpl;
import com.hedera.node.app.hints.impl.RsaContext;
import com.hedera.node.app.hints.impl.WritableHintsStoreImpl;
import com.hedera.node.app.history.HistoryService;
import com.hedera.node.app.history.impl.ReadableHistoryStoreImpl;
import com.hedera.node.app.history.impl.WritableHistoryStoreImpl;
import com.hedera.node.app.info.CurrentPlatformStatusImpl;
import com.hedera.node.app.info.StateNetworkInfo;
import com.hedera.node.app.info.TssStartupNetworks;
import com.hedera.node.app.metrics.StoreMetricsServiceImpl;
import com.hedera.node.app.records.BlockRecordService;
import com.hedera.node.app.records.impl.WrappedRecordBlockHashMigration;
import com.hedera.node.app.records.impl.producers.formats.SelfNodeAccountIdManagerImpl;
import com.hedera.node.app.service.addressbook.impl.AddressBookServiceImpl;
import com.hedera.node.app.service.clpr.impl.ClprServiceImpl;
import com.hedera.node.app.service.consensus.impl.ConsensusServiceImpl;
import com.hedera.node.app.service.contract.impl.ContractServiceImpl;
import com.hedera.node.app.service.entityid.EntityIdService;
import com.hedera.node.app.service.entityid.impl.AppEntityIdFactory;
import com.hedera.node.app.service.entityid.impl.EntityIdServiceImpl;
import com.hedera.node.app.service.entityid.impl.ReadableEntityIdStoreImpl;
import com.hedera.node.app.service.entityid.impl.WritableEntityIdStoreImpl;
import com.hedera.node.app.service.file.impl.FileServiceImpl;
import com.hedera.node.app.service.networkadmin.impl.FreezeServiceImpl;
import com.hedera.node.app.service.networkadmin.impl.NetworkServiceImpl;
import com.hedera.node.app.service.roster.RosterService;
import com.hedera.node.app.service.roster.impl.RosterServiceImpl;
import com.hedera.node.app.service.schedule.impl.ScheduleServiceImpl;
import com.hedera.node.app.service.token.impl.TokenServiceImpl;
import com.hedera.node.app.service.util.impl.UtilServiceImpl;
import com.hedera.node.app.services.AppContextImpl;
import com.hedera.node.app.services.ServiceMigrator;
import com.hedera.node.app.services.ServicesRegistry;
import com.hedera.node.app.signature.AppSignatureVerifier;
import com.hedera.node.app.signature.impl.SignatureExpanderImpl;
import com.hedera.node.app.signature.impl.SignatureVerifierImpl;
import com.hedera.node.app.spi.AppContext;
import com.hedera.node.app.spi.migrate.StartupNetworks;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.state.BlockProvenStateAccessor;
import com.hedera.node.app.state.recordcache.RecordCacheService;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.node.app.throttle.AppScheduleThrottleFactory;
import com.hedera.node.app.throttle.CongestionThrottleService;
import com.hedera.node.app.throttle.ThrottleAccumulator;
import com.hedera.node.app.tss.TssBlockHashSigner;
import com.hedera.node.app.tss.TssHandoffCoordinator;
import com.hedera.node.app.tss.TssSubmissions;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.clpr.ClprSyncWorkflow;
import com.hedera.node.app.workflows.handle.HandleWorkflow;
import com.hedera.node.app.workflows.ingest.IngestWorkflow;
import com.hedera.node.app.workflows.ingest.pending.DiskPendingTransactionsStore;
import com.hedera.node.app.workflows.ingest.pending.PendingTransactionsRestorer;
import com.hedera.node.app.workflows.ingest.pending.PendingTransactionsSaver;
import com.hedera.node.app.workflows.prehandle.PreHandleResult;
import com.hedera.node.app.workflows.prehandle.PreHandleWorkflow.ShortCircuitCallback;
import com.hedera.node.app.workflows.query.QueryWorkflow;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.Utils;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.node.config.data.NetworkAdminConfig;
import com.hedera.node.config.data.QuiescenceConfig;
import com.hedera.node.config.data.TssConfig;
import com.hedera.node.config.data.VersionConfig;
import com.hedera.node.config.types.StreamMode;
import com.hedera.node.internal.network.Network;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.common.notification.NotificationEngine;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.platform.listeners.ReconnectCompleteListener;
import com.swirlds.platform.listeners.ReconnectCompleteNotification;
import com.swirlds.platform.listeners.StateWriteToDiskCompleteListener;
import com.swirlds.platform.state.ConsensusStateEventHandler;
import com.swirlds.platform.system.InitTrigger;
import com.swirlds.platform.system.Platform;
import com.swirlds.platform.system.StaleEventConsumer;
import com.swirlds.platform.system.SwirldMain;
import com.swirlds.platform.system.state.notifications.AsyncFatalIssListener;
import com.swirlds.platform.system.state.notifications.StateHashedListener;
import com.swirlds.state.State;
import com.swirlds.state.StateChangeListener;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.state.merkle.VirtualMapStateImpl;
import com.swirlds.state.merkle.VirtualMapStateLifecycleManager;
import com.swirlds.state.spi.CommittableWritableStates;
import com.swirlds.state.spi.WritableSingletonStateBase;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.constructable.ConstructableRegistry;
import org.hiero.base.constructable.RuntimeConstructable;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.Signature;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.adapter.common.transaction.ScopedSystemTransaction;
import org.hiero.consensus.adapter.common.transaction.TransactionPoolNexus;
import org.hiero.consensus.main.model.Event;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.Round;
import org.hiero.consensus.main.model.TimestampedTransaction;
import org.hiero.consensus.main.model.Transaction;
import org.hiero.consensus.main.model.TransactionLimits;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.platformstate.PlatformStateService;
import org.hiero.consensus.platformstate.ReadablePlatformStateStore;
import org.hiero.consensus.roster.ReadableRosterStore;
import org.hiero.consensus.roster.ReadableRosterStoreImpl;
import org.hiero.consensus.roster.RosterUtils;

/*
 ****************        ****************************************************************************************
 ************                ************                                                                       *
 *********                      *********                                                                       *
 ******                            ******                                                                       *
 ****                                ****      ___           ___           ___           ___           ___      *
 ***        ĦĦĦĦ          ĦĦĦĦ        ***     /\  \         /\  \         /\  \         /\  \         /\  \     *
 **         ĦĦĦĦ          ĦĦĦĦ         **    /::\  \       /::\  \       /::\  \       /::\  \       /::\  \    *
 *          ĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦ          *   /:/\:\  \     /:/\:\  \     /:/\:\  \     /:/\:\  \     /:/\:\  \   *
            ĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦ             /::\~\:\  \   /:/  \:\__\   /::\~\:\  \   /::\~\:\  \   /::\~\:\  \  *
            ĦĦĦĦ          ĦĦĦĦ            /:/\:\ \:\__\ /:/__/ \:|__| /:/\:\ \:\__\ /:/\:\ \:\__\ /:/\:\ \:\__\ *
            ĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦ            \:\~\:\ \/__/ \:\  \ /:/  / \:\~\:\ \/__/ \/_|::\/:/  / \/__\:\/:/  / *
 *          ĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦĦ          *  \:\ \:\__\    \:\  /:/  /   \:\ \:\__\      |:|::/  /       \::/  /  *
 **         ĦĦĦĦ          ĦĦĦĦ         **   \:\ \/__/     \:\/:/  /     \:\ \/__/      |:|\/__/        /:/  /   *
 ***        ĦĦĦĦ          ĦĦĦĦ        ***    \:\__\        \::/__/       \:\__\        |:|  |         /:/  /    *
 ****                                ****     \/__/         ~~            \/__/         \|__|         \/__/     *
 ******                            ******                                                                       *
 *********                      *********                                                                       *
 ************                ************                                                                       *
 ****************        ****************************************************************************************
*/

/**
 * Represents the Hedera Consensus Node.
 *
 * <p>This is the main entry point for the Hedera Consensus Node. It contains initialization logic for the node,
 * including its state. It constructs the Dagger dependency tree, and manages the gRPC server, and in all other ways,
 * controls execution of the node. If you want to understand our system, this is a great place to start!
 */
public final class Hedera implements SwirldMain, AppContext.Gossip, StaleEventConsumer, ConsensusStateEventHandler {

    private static final Logger logger = LogManager.getLogger(Hedera.class);

    private static final java.time.Duration SHUTDOWN_TIMEOUT = java.time.Duration.ofSeconds(10);

    private static final java.time.Duration PENDING_TXNS_RETRY_BACKOFF = java.time.Duration.ofMillis(100);

    private static final java.time.Duration DROPPED_TXNS_LOG_PERIOD = java.time.Duration.ofMinutes(1);

    /**
     * The application name from the platform's perspective. This is currently locked in at the old main class name and
     * requires data migration to change.
     */
    public static final String APP_NAME = "com.hedera.services.ServicesMain";

    /**
     * The swirld name. Currently, there is only one swirld.
     */
    public static final String SWIRLD_NAME = "123";
    /**
     * The registry to use.
     */
    private final ServicesRegistry servicesRegistry;
    /**
     * The services migrator to use.
     */
    private final ServiceMigrator serviceMigrator;
    /**
     * The current version of the software; it is not possible for a node's version to change
     * without restarting the process, so final.
     */
    private final SemanticVersion version;
    /**
     * The current version of the HAPI protobufs.
     */
    private final SemanticVersion hapiVersion;

    /**
     * The application context for the node.
     */
    private final AppContext appContext;

    /**
     * The contract service singleton, kept as a field here to avoid constructing twice
     * (once in constructor to register schemas, again inside Dagger component).
     */
    private final ContractServiceImpl contractServiceImpl;

    /**
     * The schedule service singleton, kept as a field here to avoid constructing twice
     * (once in constructor to register schemas, again inside Dagger component).
     */
    private final ScheduleServiceImpl scheduleServiceImpl;

    /**
     * The hinTS service singleton, kept as a field here to avoid constructing twice
     * (once in constructor to register schemas, again inside Dagger component).
     */
    private final HintsService hintsService;

    /**
     * The history service singleton, kept as a field here to avoid constructing twice
     * (once in constructor to register schemas, again inside Dagger component).
     */
    private final HistoryService historyService;

    /**
     * The RSA signing context shared by the block hash signer and the hinTS partial signature handler.
     */
    private final RsaContext rsaContext;

    /**
     * The in-progress RSA block hash signing attempts shared by the block hash signer and handler.
     */
    private final ConcurrentMap<Bytes, BlockHashSigning> rsaSignings = new ConcurrentHashMap<>();

    /**
     * The util service singleton, kept as a field here to avoid constructing twice
     * (once in constructor to register schemas, again inside Dagger component).
     */
    private final UtilServiceImpl utilServiceImpl;

    private final TokenServiceImpl tokenServiceImpl;

    private final ConsensusServiceImpl consensusServiceImpl;

    private final ClprServiceImpl clprServiceImpl;

    private final NetworkServiceImpl networkServiceImpl;

    /**
     * The file service singleton, kept as a field here to avoid constructing twice
     * (once in constructor to register schemas, again inside Dagger component).
     */
    private final FileServiceImpl fileServiceImpl;

    private final AddressBookServiceImpl addressBookServiceImpl;

    /**
     * The block stream service singleton, kept as a field here to reuse information learned
     * during the state migration phase in the later initialization phase.
     */
    private final BlockStreamService blockStreamService;

    /**
     * The block hash signer factory.
     */
    private final BlockHashSignerFactory blockHashSignerFactory;

    /**
     * The bootstrap configuration provider for the network.
     */
    private final BootstrapConfigProviderImpl bootstrapConfigProvider;

    /**
     * The stream mode the node is operating in.
     */
    private final StreamMode streamMode;

    /**
     * The factory for the startup networks.
     */
    private final StartupNetworksFactory startupNetworksFactory;

    /** Transaction size limits */
    private final TransactionLimits transactionLimits;
    /** the transaction pool, stores transactions that should be submitted to the network */
    private final TransactionPoolNexus transactionPool;
    /** Expired user transactions dropped from the transaction pool since they were last logged */
    private long droppedTxnsToLog = 0;
    /** The earliest time dropped user transactions may be logged again */
    private Instant nextDroppedTxnsLog = Instant.MIN;

    /** Saves pending user transactions at a freeze; null if disabled. */
    @Nullable
    private final PendingTransactionsSaver pendingTransactionsSaver;

    /** Resubmits pending user transactions after a restart; null if disabled. */
    @Nullable
    private final PendingTransactionsRestorer pendingTransactionsRestorer;

    /**
     * The wrapped record block hash migration instance, shared between ServicesMain (compute) and
     * SystemTransactions (state write) via Dagger.
     */
    private final WrappedRecordBlockHashMigration wrappedRecordBlockHashMigration =
            new WrappedRecordBlockHashMigration();

    /**
     * The Hashgraph Platform. This is set during state initialization.
     */
    private Platform platform;
    /**
     * The id of this node.
     */
    private final NodeId selfId;
    /**
     * The configuration for this node; non-final because its sources depend on whether
     * we are initializing the first consensus state from genesis or a saved state.
     */
    private ConfigProviderImpl configProvider;
    /**
     * DI for all objects needed to implement Hedera node lifecycles; non-final because
     * it is completely recreated every time the platform initializes a new state as the
     * basis for applying consensus transactions.
     */
    private HederaInjectionComponent daggerApp;

    /**
     * When initializing the State API, the state being initialized.
     */
    @Nullable
    private State initState;

    /**
     * The metrics object being used for reporting.
     */
    private final Metrics metrics;

    /**
     * A {@link StateChangeListener} that accumulates state changes that are only reported once per block; in the
     * current system, these are the singleton and queue updates. Every {@link VirtualMapState} will have this
     * listener registered.
     */
    private final BoundaryStateChangeListener boundaryStateChangeListener;

    /**
     * A {@link StateChangeListener} that accumulates k/v and queue state changes that must be immediately reported as they occur,
     * because the exact order of mutations---not just the final values---determines the Merkle root hash.
     */
    private final ImmediateStateChangeListener immediateStateChangeListener = new ImmediateStateChangeListener();

    /**
     * The action to take, if any, when a consensus round is sealed.
     */
    private final BiPredicate<Round, State> onSealConsensusRound;

    private final boolean quiescenceEnabled;

    /**
     * Once set, a future that resolves to the hash of the state used to initialize the application. This is known
     * immediately at genesis or on restart from a saved state; during reconnect, it is known when reconnect
     * completes. Used to inject the start-of-state hash to the {@link BlockStreamManagerImpl}.
     */
    @Nullable
    private CompletableFuture<Bytes> initialStateHashFuture;

    @Nullable
    private List<StateChanges.Builder> migrationStateChanges;

    @Nullable
    private StartupNetworks startupNetworks;

    @Nullable
    private Supplier<Network> genesisNetworkSupplier;

    @NonNull
    private final StoreMetricsServiceImpl storeMetricsService;

    @NonNull
    private final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;

    private boolean onceOnlyServiceInitializationPostDaggerHasHappened = false;

    private int txnOffsetNanos;

    @FunctionalInterface
    public interface StartupNetworksFactory {
        @NonNull
        StartupNetworks apply(@NonNull ConfigProvider configProvider);
    }

    @FunctionalInterface
    public interface HintsServiceFactory {
        @NonNull
        HintsService apply(
                @NonNull AppContext appContext,
                @NonNull Configuration bootstrapConfig,
                @NonNull RsaContext rsaContext,
                @NonNull ConcurrentMap<Bytes, BlockHashSigning> rsaSignings,
                @NonNull Supplier<Network> genesisNetworkSupplier);
    }

    @FunctionalInterface
    public interface HistoryServiceFactory {
        @NonNull
        HistoryService apply(
                @NonNull AppContext appContext,
                @NonNull Configuration bootstrapConfig,
                @NonNull Supplier<Network> genesisNetworkSupplier);
    }

    @FunctionalInterface
    public interface BlockHashSignerFactory {
        @NonNull
        BlockHashSigner apply(
                @NonNull RsaContext rsaContext,
                @NonNull ConcurrentMap<Bytes, BlockHashSigning> rsaSignings,
                @NonNull TssSubmissions submissions,
                @NonNull BlockHashSigner succinctSignatureDelegate);
    }

    /*==================================================================================================================
    *
    * Hedera Object Construction.
    *
    =================================================================================================================*/

    /**
     * Creates a Hedera node and registers its own and its services' {@link RuntimeConstructable} factories
     * with the given {@link ConstructableRegistry}.
     *
     * <p>This registration is a critical side effect that must happen called before any Platform initialization
     * steps that try to create or deserialize a {@link VirtualMapState}.
     *
     * @param constructableRegistry the registry to register {@link RuntimeConstructable} factories with
     * @param registryFactory the factory to use for creating the services registry
     * @param migrator the migrator to use with the services
     * @param instantSource the source of wall-clock instants
     * @param selfId the node id of this node
     * @param startupNetworksFactory the factory for the startup networks
     * @param hintsServiceFactory the factory for the hinTS service
     * @param historyServiceFactory the factory for the history service
     * @param blockHashSignerFactory the factory for the block hash signer
     * @param configuration the configuration to use for the node
     * @param fileSystemManager the file system manager to use for the node
     * @param metrics the metrics object to use for reporting
     * @param time the time source to use for measuring time
     */
    public Hedera(
            @NonNull final ConstructableRegistry constructableRegistry,
            @NonNull final ServicesRegistry.Factory registryFactory,
            @NonNull final ServiceMigrator migrator,
            @NonNull final InstantSource instantSource,
            @NonNull final NodeId selfId,
            @NonNull final StartupNetworksFactory startupNetworksFactory,
            @NonNull final HintsServiceFactory hintsServiceFactory,
            @NonNull final HistoryServiceFactory historyServiceFactory,
            @NonNull final BlockHashSignerFactory blockHashSignerFactory,
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager,
            @NonNull final Metrics metrics,
            @NonNull final Time time) {
        requireNonNull(registryFactory);
        requireNonNull(constructableRegistry);
        requireNonNull(hintsServiceFactory);
        requireNonNull(historyServiceFactory);
        this.metrics = requireNonNull(metrics);
        this.serviceMigrator = requireNonNull(migrator);
        this.selfId = requireNonNull(selfId);
        this.startupNetworksFactory = requireNonNull(startupNetworksFactory);
        this.blockHashSignerFactory = requireNonNull(blockHashSignerFactory);
        this.storeMetricsService = new StoreMetricsServiceImpl(metrics);
        logger.info("""

                        {}

                        Welcome to Hedera! Developed with ❤\uFE0F by the Open Source Community.
                        https://github.com/hashgraph/hedera-services

                        """, HEDERA);
        bootstrapConfigProvider = new BootstrapConfigProviderImpl();
        final var bootstrapConfig = bootstrapConfigProvider.getConfiguration();
        hapiVersion = bootstrapConfig.getConfigData(VersionConfig.class).hapiVersion();
        quiescenceEnabled =
                bootstrapConfig.getConfigData(QuiescenceConfig.class).enabled();
        final var versionConfig = bootstrapConfig.getConfigData(VersionConfig.class);
        version = versionConfig
                .servicesVersion()
                .copyBuilder()
                .build("" + bootstrapConfig.getConfigData(HederaConfig.class).configVersion())
                .build();
        streamMode = bootstrapConfig.getConfigData(BlockStreamConfig.class).streamMode();
        servicesRegistry = registryFactory.create(constructableRegistry, bootstrapConfig);
        logger.info(
                "Creating Hedera Consensus Node {} with HAPI {}",
                () -> HapiUtils.toString(version),
                () -> HapiUtils.toString(hapiVersion));
        fileServiceImpl = new FileServiceImpl();
        addressBookServiceImpl = new AddressBookServiceImpl();

        final Supplier<Configuration> configSupplier = () -> configProvider().getConfiguration();
        this.appContext = new AppContextImpl(
                instantSource,
                new AppSignatureVerifier(
                        bootstrapConfig.getConfigData(HederaConfig.class),
                        new SignatureExpanderImpl(),
                        new SignatureVerifierImpl()),
                this,
                configSupplier,
                () -> requireNonNull(daggerApp).networkInfo().selfNodeInfo(),
                () -> this.metrics,
                new AppScheduleThrottleFactory(
                        configSupplier,
                        () -> requireNonNull(daggerApp).workingStateAccessor().getState(),
                        () -> requireNonNull(daggerApp).throttleServiceManager().activeThrottleDefinitionsOrThrow(),
                        ThrottleAccumulator::new),
                () -> requireNonNull(daggerApp).appFeeCharging(),
                new AppEntityIdFactory(bootstrapConfig));
        boundaryStateChangeListener = new BoundaryStateChangeListener(storeMetricsService, configSupplier);
        rsaContext = new RsaContext(configSupplier);
        final Supplier<Network> genesisNetworkSupplier =
                () -> requireNonNull(this.genesisNetworkSupplier).get();
        hintsService =
                hintsServiceFactory.apply(appContext, bootstrapConfig, rsaContext, rsaSignings, genesisNetworkSupplier);
        historyService = historyServiceFactory.apply(appContext, bootstrapConfig, genesisNetworkSupplier);
        utilServiceImpl = new UtilServiceImpl(
                appContext,
                (txnBytes, config) -> requireNonNull(daggerApp)
                        .transactionChecker()
                        .parseSignedAndCheck(txnBytes)
                        .txBody());
        tokenServiceImpl = new TokenServiceImpl(appContext);
        consensusServiceImpl = new ConsensusServiceImpl();
        clprServiceImpl = new ClprServiceImpl();
        networkServiceImpl = new NetworkServiceImpl();
        contractServiceImpl = new ContractServiceImpl(appContext, metrics);
        scheduleServiceImpl = new ScheduleServiceImpl(appContext);
        final var rosterServiceImpl = new RosterServiceImpl(
                this::canAdoptRoster, this::onAdoptRoster, this::startupNetworks, this::onOverrideNetwork);
        final var platformStateService = new PlatformStateService();
        blockStreamService = new BlockStreamService();
        transactionLimits = new TransactionLimits(
                bootstrapConfig.getConfigData(HederaConfig.class).nodeTransactionMaxBytes(),
                bootstrapConfig.getConfigData(HederaConfig.class).maxTransactionBytesPerEvent());
        transactionPool = new TransactionPoolNexus(
                transactionLimits,
                bootstrapConfig.getConfigData(HederaConfig.class).throttleTransactionQueueSize(),
                java.time.Duration.ofSeconds(
                        bootstrapConfig.getConfigData(HederaConfig.class).maximumPermissibleUnhealthySeconds()),
                metrics,
                instantSource,
                dropped -> onExpiredTransactionsDropped(dropped, instantSource.instant()));

        final var hederaConfig = bootstrapConfig.getConfigData(HederaConfig.class);
        if (hederaConfig.pendingTransactionsPersistenceEnabled()) {
            final var store = new DiskPendingTransactionsStore(Path.of(hederaConfig.pendingTransactionsDirectory()));
            final var executor = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("pending-txns-", 0).factory());
            pendingTransactionsSaver = new PendingTransactionsSaver(transactionPool, store, executor);
            pendingTransactionsRestorer =
                    new PendingTransactionsRestorer(store, executor, instantSource, PENDING_TXNS_RETRY_BACKOFF);
        } else {
            pendingTransactionsSaver = null;
            pendingTransactionsRestorer = null;
        }

        // Register all service schema RuntimeConstructable factories before platform init
        Set.of(
                        new EntityIdServiceImpl(),
                        new ConsensusServiceImpl(),
                        contractServiceImpl,
                        fileServiceImpl,
                        hintsService,
                        historyService,
                        new FreezeServiceImpl(),
                        scheduleServiceImpl,
                        new TokenServiceImpl(appContext),
                        utilServiceImpl,
                        new RecordCacheService(),
                        new BlockRecordService(),
                        blockStreamService,
                        new FeeService(),
                        new CongestionThrottleService(),
                        networkServiceImpl,
                        addressBookServiceImpl,
                        rosterServiceImpl,
                        platformStateService,
                        clprServiceImpl)
                .forEach(servicesRegistry::register);
        onSealConsensusRound = this::sealConsensusRound;
        stateLifecycleManager = new VirtualMapStateLifecycleManager(metrics, time, configuration, fileSystemManager);
    }

    /**
     * {@inheritDoc}
     */
    @NonNull
    @Override
    public SemanticVersion getSemanticVersion() {
        return version;
    }

    /**
     * Returns the shared {@link WrappedRecordBlockHashMigration} instance.
     */
    public WrappedRecordBlockHashMigration wrappedRecordBlockHashMigration() {
        return wrappedRecordBlockHashMigration;
    }

    /*==================================================================================================================
    *
    * Initialization Step 1: Create a new state (either genesis or restart, once per node).
    *
    =================================================================================================================*/

    /**
     * {@inheritDoc}
     */
    @Override
    public ConsensusStateEventHandler newConsensusStateEvenHandler() {
        return this;
    }

    @Override
    public void reportUnhealthyDuration(@NonNull final java.time.Duration duration) {
        transactionPool.reportUnhealthyDuration(duration);
    }

    @SuppressWarnings("unchecked")
    @Override
    public void processStaleEvent(@NonNull final Event event) {
        requireNonNull(event);
        if (quiescenceEnabled) {
            final var app = requireNonNull(daggerApp);
            // First set a minimal PreHandleResult on every event so the quiescence controller can classify them
            final var transactions = (List<Transaction>) event.getTransactions();
            final int maxBytes = configProvider
                    .getConfiguration()
                    .getConfigData(HederaConfig.class)
                    .nodeTransactionMaxBytes();
            transactions.stream().parallel().forEach(tx -> {
                TransactionInfo txInfo = null;
                try {
                    txInfo = app.transactionChecker().parseSignedAndCheck(tx.getApplicationTransaction(), maxBytes);
                } catch (PreCheckException ignore) {
                }
                tx.setMetadata(PreHandleResult.shortCircuitingTransaction(txInfo));
            });
            app.quiescenceController().staleEvent(event);
            // If this is a self-created event, decrement in-flight counts by stale transactions that landed
            if (event.getCreatorId().equals(platform.getSelfId())) {
                app.txPipelineTracker().countLanded(transactions);
            }
        }
    }

    @Override
    public void newPlatformStatus(@NonNull final PlatformStatus platformStatus) {
        final var app = requireNonNull(daggerApp);
        transactionPool.updatePlatformStatus(platformStatus);
        // No-op if quiescence is disabled
        app.quiescenceController().platformStatusUpdate(platformStatus);
        logger.info("HederaNode#{} is {}", platform.getSelfId(), platformStatus.name());
        switch (platformStatus) {
            case ACTIVE -> {
                startGrpcServer();
                daggerApp.clprRuntime().start();
                if (pendingTransactionsRestorer != null) {
                    final long maxValidSecs = configProvider
                            .getConfiguration()
                            .getConfigData(HederaConfig.class)
                            .transactionMaxValidDuration();
                    pendingTransactionsRestorer.restoreAsync(
                            bytes -> ingestWorkflow().submitRestoredTransaction(bytes),
                            java.time.Duration.ofSeconds(maxValidSecs));
                }
            }
            case FREEZE_COMPLETE -> {
                logger.info("Platform status is now FREEZE_COMPLETE");
                shutdownGrpcServer();
                daggerApp.clprRuntime().stop();
                closeRecordStreams();
                // Not conditioned on the configuration in effect, which a transaction may still be trying out; the
                // shutdown does nothing if the connections were never started
                if (isNotEmbedded()) {
                    logger.info("FREEZE_COMPLETE - Shutting down connections to Block Nodes");
                    app.blockNodeConnectionManager().shutdown();
                }
            }
            case CATASTROPHIC_FAILURE -> {
                logger.error("Platform status is now CATASTROPHIC_FAILURE");
                shutdownGrpcServer();
                daggerApp.clprRuntime().stop();

                // Stop the block stream and schedule a handler-thread flush of any open/pending blocks (we may need
                // them for triage), then wait (bounded) for that flush to complete. This MUST run before the block
                // node connections are shut down: their shutdown clears the in-memory block buffer that the gRPC
                // writer flushes open/pending blocks from, so flushing afterwards would capture nothing.
                blockStreamManager().notifyFatalEvent();
                blockStreamManager().awaitFatalShutdown(SHUTDOWN_TIMEOUT);

                // Capture and stage the exact ISS-round block for the halting ISS (no-op unless
                // failureBlockStaging.issBlockStagingEnabled, or if the detection path already staged it).
                // This MUST run before the block node connections are shut down: in gRPC mode a closed ISS block lives
                // only in the in-memory buffer that their shutdown clears, so resolving it afterwards would find
                // nothing. It only WRITES the artifact to failureBlockStaging.issBlockDir; a separate uploader ships it
                // (see FailureBlockStagingConfig for the DevOps deployment prerequisites).
                app.issDetectionStagingCoordinator().stageDetectedIssOnFailure();

                if (isNotEmbedded()) {
                    logger.info("CATASTROPHIC_FAILURE - Shutting down connections to Block Nodes");
                    app.blockNodeConnectionManager().shutdown();
                }
                // The open/pending blocks flushed above are on disk; stage them for the deployment's uploader (no-op
                // unless failureBlockStaging.triageStagingEnabled), grouped under the SAME per-incident folder as the
                // exact ISS block so one incident is one directory.
                app.triageBlockStagingCoordinator()
                        .stageFlushedTriageBlocks(
                                app.issDetectionStagingCoordinator().currentIncidentFolder());
            }
            case BEHIND -> {
                // A node that has fallen behind will never produce the blocks these signing attempts are for
                BlockHashSigning.cancelAndRemoveAll(rsaSignings);
                hintsService.cancelSignings();
            }
            case FREEZING -> {
                if (pendingTransactionsSaver != null) {
                    pendingTransactionsSaver.drain();
                }
            }
            case REPLAYING_EVENTS, STARTING_UP, OBSERVING, RECONNECT_COMPLETE, CHECKING -> {
                // Nothing to do here, just enumerate for completeness
            }
        }
    }

    /*==================================================================================================================
    *
    * Initialization Step 2: Initialize the state. Either genesis or restart or reconnect or some other trigger.
    * Includes migration when needed.
    *
    =================================================================================================================*/

    /**
     * Initializes the States API in the given state based on the given startup conditions.
     *
     * @param state the state to initialize
     * @param trigger the trigger that is calling migration
     * @param platformConfig the platform configuration
     */
    public void initializeStatesApi(
            @NonNull final State state,
            @NonNull final InitTrigger trigger,
            @NonNull final Configuration platformConfig) {
        requireNonNull(state);
        requireNonNull(platformConfig);
        this.configProvider = new ConfigProviderImpl(trigger == GENESIS, metrics);
        this.genesisNetworkSupplier = () -> startupNetworks().genesisNetworkOrThrow(platformConfig);
        final var deserializedVersion = creationSemanticVersionOf(state);
        logger.info(
                "Initializing Hedera state version {} in {} mode with trigger {} and previous version {}",
                version,
                configProvider
                        .getConfiguration()
                        .getConfigData(HederaConfig.class)
                        .activeProfile(),
                trigger,
                deserializedVersion == null ? "<NONE>" : deserializedVersion);
        if (trigger != GENESIS) {
            requireNonNull(deserializedVersion, "Deserialized version cannot be null for trigger " + trigger);
        }
        if (isBlockStreamEnabled()) {
            withListeners(state);
        }
        if (SEMANTIC_VERSION_COMPARATOR.compare(version, deserializedVersion) < 0) {
            logger.fatal(
                    "Fatal error, state source version {} is higher than node software version {}",
                    deserializedVersion,
                    version);
            throw new IllegalStateException("Cannot downgrade from " + deserializedVersion + " to " + version);
        }
        assertFreezeStateOnUpgrade(state, trigger, deserializedVersion, version);
        try {
            migrateSchemas(state, deserializedVersion, trigger, platformConfig);
            logConfiguration();
        } catch (final Throwable t) {
            logger.fatal("Critical failure during schema migration", t);
            throw new IllegalStateException("Critical failure during migration", t);
        }
        if (trigger != GENESIS) {
            logger.info(
                    "Platform state includes freeze time={} and last frozen={}",
                    freezeTimeOf(state),
                    lastFrozenTimeOf(state));
        }
    }

    /**
     * Fails fast if the node is attempting a software upgrade while resuming from a state that is not a freeze state.
     * A coordinated upgrade always resumes from the freeze state written at the freeze boundary; every node migrates
     * from that identical state, which is what keeps the post-migration root hash consistent across the network.
     * Migrating from any other saved state produces a divergent hash, i.e. an ISS.
     *
     * @param state the loaded state
     * @param trigger the startup trigger
     * @param deserializedVersion the software version of the loaded state, or null at genesis
     * @param currentVersion the current node software version
     */
    @VisibleForTesting
    static void assertFreezeStateOnUpgrade(
            @NonNull final State state,
            @NonNull final InitTrigger trigger,
            @Nullable final SemanticVersion deserializedVersion,
            @NonNull final SemanticVersion currentVersion) {
        final var isUpgrade = SEMANTIC_VERSION_COMPARATOR.compare(currentVersion, deserializedVersion) > 0;
        if (isUpgrade && trigger == RESTART && !isFreezeState(state)) {
            final var message = "Cannot upgrade from " + deserializedVersion + " to " + currentVersion
                    + " while resuming from a non-freeze state at round " + roundOf(state)
                    + "; an upgrade must resume from the network freeze state."
                    + " Restore state from a healthy node before upgrading.";
            logger.fatal(message);
            exitSystem(UPGRADE_FROM_NON_FREEZE_STATE, message);
            // Not reachable in production, where the JVM exits above; reachable in tests that mock the system exit
            throw new IllegalStateException(message);
        }
    }

    /**
     * Returns whether the given state is a freeze state, i.e. the last state saved before a network freeze. Only a
     * freeze state has a non-null {@code freezeTime} equal to its {@code lastFrozenTime}, since that equality is
     * committed to disk atomically with the freeze-state save.
     *
     * @param state the state to check
     * @return true if the state is a freeze state
     */
    private static boolean isFreezeState(@NonNull final State state) {
        final var freezeTime = freezeTimeOf(state);
        return freezeTime != null && freezeTime.equals(lastFrozenTimeOf(state));
    }

    /**
     * Invoked by the platform when the state should be initialized.
     */
    @Override
    @SuppressWarnings("java:S1181") // catching Throwable instead of Exception when we do a direct System.exit()
    public void onStateInitialized(
            @NonNull final State state,
            @NonNull final Platform platform,
            @NonNull final InitTrigger trigger,
            @Nullable final SemanticVersion previousVersion) {
        // A Hedera object can receive multiple onStateInitialized() calls throughout its lifetime if
        // the platform needs to initialize a learned state after reconnect; however, it cannot be
        // used by multiple platform instances
        if (this.platform != null && this.platform != platform) {
            logger.fatal("Fatal error, platform should never change once set");
            throw new IllegalStateException("Platform should never change once set");
        }
        this.platform = requireNonNull(platform);
        //  Reconnect states are constructed from raw VirtualMap and need schema metadata initialization.
        if (trigger == InitTrigger.RECONNECT) {
            // The TSS services outlive the Dagger application graph rebuilt below, so their process-local
            // controllers may still reflect the pre-reconnect state. Construction IDs alone cannot detect
            // a learned state that has advanced the same construction; discard the cached controllers so
            // the first post-reconnect reconciliation rebuilds them from the learned state.
            hintsService.stop();
            historyService.stop();
            initializeStatesApi(state, trigger, platform.getContext().getConfiguration());
        }
        // With the States API grounded in the working state, we can create the object graph from it
        initializeDagger(state, trigger);

        // Genesis TSS singletons are populated by HandleWorkflow.doGenesisSetup in the first round.
        if (trigger != GENESIS) {
            initializeHintsSigning(state);
        }

        initializePendingTransactions(state, trigger);

        // Perform any service initialization that has to be postponed until Dagger is available
        // (simple boolean is usable since we're still single-threaded when `onStateInitialized` is called)
        if (!onceOnlyServiceInitializationPostDaggerHasHappened) {
            contractServiceImpl.createMetrics();
            onceOnlyServiceInitializationPostDaggerHasHappened = true;
            try {
                // Verify the native libraries
                contractServiceImpl.nativeLibVerifier().verifyNativeLibs();
            } catch (final IllegalStateException e) {
                // This block will be invoked only if the contracts.evm.nativeLibVerification.halt is enabled
                // We should be shutting down the node if the verification fails
                // to ensure that no unhandled exceptions from the native libs are thrown
                // so that we prevent possibly catastrophic failures.
                shutdown();
                System.exit(1);
            }
            contractServiceImpl.initializeEvms();
        }

        final var platformSelfId = platform.getSelfId();
        assertEnvSanityChecks(platformSelfId);
        logger.info("Initializing Hedera app with HederaNode#{}", platformSelfId);
        Locale.setDefault(Locale.US);
        logger.info("Locale to set to US en");

        // It is possible a network interrupt could make a node reconnect in a window where
        // the hinTS signing scheme was changed; so we clear the cached assets just-in-case
        new HintsLibraryImpl().resetCache();
    }

    private void initializeHintsSigning(@NonNull final State state) {
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        if (!tssConfig.hintsEnabled()) {
            return;
        }
        final var hintsStore = new ReadableHintsStoreImpl(
                state.getReadableStates(HintsService.NAME),
                new ReadableEntityIdStoreImpl(state.getReadableStates(EntityIdService.NAME)));
        final var active = hintsStore.getActiveConstruction();
        if (active.hasHintsScheme()) {
            if (!HintsGenerationWeights.requiresHistory(tssConfig)) {
                hintsService.setActiveConstruction(active, hintsStore.getCrsStateFor(active));
                return;
            }
            final var historyStore = new ReadableHistoryStoreImpl(state.getReadableStates(HistoryService.NAME));
            final var history = historyStore.getActiveConstruction();
            // Legacy books are recovered and persisted in consensus before thresholds or signing use them.
            if (history.hasTargetProof()
                    && history.targetProofOrThrow().targetNodeWeights().isEmpty()
                    && history.targetRosterHash().equals(active.targetRosterHash())
                    && history.targetProofOrThrow().hasTargetHistory()
                    && history.targetProofOrThrow()
                            .targetHistoryOrThrow()
                            .metadata()
                            .equals(active.hintsSchemeOrThrow()
                                    .preprocessedKeysOrThrow()
                                    .verificationKey())) {
                if (!isWrapsExtensible(history.targetProofOrThrow())) {
                    throw new IllegalStateException("Cannot recover history snapshot #" + history.constructionId()
                            + " for hinTS #" + active.constructionId() + " (target " + active.targetRosterHash()
                            + "): legacy proof is not WRAPS-extensible; restore a verified snapshot or reset TSS");
                }
                logger.info(
                        "Deferring hinTS signing for construction #{} until legacy history #{} book recovery",
                        active.constructionId(),
                        history.constructionId());
                return;
            }
            if (!history.hasTargetProof()) {
                logger.info(
                        "Deferring hinTS signing for construction #{} (target {}) until history #{} completes",
                        active.constructionId(),
                        active.targetRosterHash(),
                        history.constructionId());
                return;
            }
            hintsService.setActiveConstruction(active, hintsStore.getCrsStateFor(active), history);
        }
    }

    /**
     * Keeps or discards pending user transactions saved at a freeze, based on the round the state just initialized
     * from. Uses the null-safe {@link org.hiero.consensus.platformstate.PlatformStateUtils#roundOf}, since at
     * {@code GENESIS} the platform state singleton is still empty.
     */
    void initializePendingTransactions(@NonNull final State state, @NonNull final InitTrigger trigger) {
        if (pendingTransactionsRestorer != null) {
            pendingTransactionsRestorer.onStateInitialized(trigger, roundOf(state));
        }
    }

    /**
     * Called by this class when we detect it is time to initialize the state's services. The {@code deserializedVersion}
     * must not be newer than the current software version. Every service's registered schemas are applied in order no
     * matter what the two versions are; the versions only determine whether this is an upgrade (and hence whether
     * post-upgrade work is pending) and are made available to each latest schema's restart hook.
     *
     * <p>If the {@code deserializedVersion} is {@code null}, then this is the first time the node has been started.
     *
     * @param state current state
     * @param deserializedVersion version deserialized
     * @param trigger trigger that is calling migration
     * @param platformConfig platform configuration
     */
    private void migrateSchemas(
            @NonNull final State state,
            @Nullable final SemanticVersion deserializedVersion,
            @NonNull final InitTrigger trigger,
            @NonNull final Configuration platformConfig) {
        final var isUpgrade = SEMANTIC_VERSION_COMPARATOR.compare(version, deserializedVersion) > 0;
        logger.info(
                "{} from Services version {} @ current {} with trigger {}",
                () -> isUpgrade ? "Upgrading" : (deserializedVersion == null ? "Starting" : "Restarting"),
                () -> HapiUtils.toString(deserializedVersion),
                () -> HapiUtils.toString(version),
                () -> trigger);
        startupNetworks = startupNetworksFactory.apply(configProvider);
        this.initState = state;
        final var migrationChanges = serviceMigrator.doMigrations(
                state,
                servicesRegistry,
                deserializedVersion,
                version,
                // (FUTURE) In principle, the FileService could change the active configuration during a
                // migration, implying we should pass a config provider; but we don't need this yet
                configProvider.getConfiguration(),
                platformConfig,
                startupNetworks,
                storeMetricsService,
                configProvider,
                trigger);
        this.initState = null;
        migrationStateChanges = new ArrayList<>(migrationChanges);
        immediateStateChangeListener.reset(null);
        boundaryStateChangeListener.reset();
        // If still using BlockRecordManager state, then for specifically a non-genesis upgrade,
        // set in state that post-upgrade work is pending
        if (isUpgrade && trigger != RECONNECT && trigger != GENESIS) {
            if (streamMode != BLOCKS) {
                unmarkMigrationRecordsStreamed(state);
            }
            if (streamMode != RECORDS && blockStreamService.isBsiSchemaOverwriteExecuted()) {
                markBsiSchemaOverwriteExecuted(state);
            }
            migrationStateChanges.add(
                    StateChanges.newBuilder().stateChanges(boundaryStateChangeListener.allStateChanges()));
            boundaryStateChangeListener.reset();
        }
        logger.info("Migration complete");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void submit(@NonNull final TransactionBody body) {
        requireNonNull(body);
        if (daggerApp == null) {
            throw new IllegalStateException("" + PLATFORM_NOT_ACTIVE);
        }
        final var app = daggerApp;
        final HederaFunctionality function;
        try {
            function = functionOf(body);
        } catch (UnknownHederaFunctionality e) {
            throw new IllegalArgumentException("" + UNKNOWN);
        }
        try {
            final var config = configProvider.getConfiguration();
            final var adminConfig = config.getConfigData(NetworkAdminConfig.class);
            final var allowList = adminConfig.nodeTransactionsAllowList().functionalitySet();
            if (!allowList.contains(function)) {
                throw new IllegalArgumentException("" + NOT_SUPPORTED);
            }
            final var payload = SignedTransaction.PROTOBUF.toBytes(nodeSignedTxWith(body));
            // Always use priority=true for node gossip submissions
            app.submissionManager().submit(body, payload, true);
            if (quiescenceEnabled && isRelevantTransaction(body)) {
                app.txPipelineTracker().incrementInFlight();
            }
        } catch (PreCheckException e) {
            final var reason = e.responseCode();
            if (reason == DUPLICATE_TRANSACTION) {
                // In this case the client must not retry with the same transaction, but
                // could retry with a different transaction id if desired.
                throw new IllegalArgumentException("" + DUPLICATE_TRANSACTION);
            }
            throw new IllegalStateException("" + reason);
        }
    }

    @Override
    public Signature sign(final byte[] ledgerId) {
        return platform.sign(ledgerId);
    }

    @Override
    public boolean isAvailable() {
        if (daggerApp == null) {
            return false;
        }
        final var status = daggerApp.currentPlatformStatus().get();
        return isGossipAvailableForNodeTransactions(status);
    }

    static boolean isGossipAvailableForNodeTransactions(@NonNull final PlatformStatus platformStatus) {
        requireNonNull(platformStatus);
        return switch (platformStatus) {
            case ACTIVE, CHECKING, FREEZING -> true;
            case BEHIND,
                    CATASTROPHIC_FAILURE,
                    FREEZE_COMPLETE,
                    OBSERVING,
                    RECONNECT_COMPLETE,
                    REPLAYING_EVENTS,
                    STARTING_UP -> false;
        };
    }

    /**
     * Test-only accessor for the {@link ClprSyncWorkflow}
     * singleton, used by embedded tests to invoke the inbound sync handler directly
     * without going through the gRPC transport.
     *
     * @return the {@code ClprSyncWorkflow} from the current dagger graph, or
     *         {@code null} if the application has not been started yet
     */
    public ClprSyncWorkflow clprSyncWorkflow() {
        return daggerApp == null ? null : daggerApp.clprSyncWorkflow();
    }

    /**
     * Called to perform orderly close record streams.
     */
    private void closeRecordStreams() {
        requireNonNull(daggerApp).blockRecordManager().close();
    }

    /**
     * Gets whether the default charset is UTF-8.
     */
    private boolean isUTF8(@NonNull final Charset defaultCharset) {
        if (!UTF_8.equals(defaultCharset)) {
            logger.error("Default charset is {}, not UTF-8", defaultCharset);
            return false;
        }
        return true;
    }

    /**
     * Gets whether the sha384 digest is available
     */
    private boolean sha384DigestIsAvailable() {
        try {
            MessageDigest.getInstance("SHA-384");
            return true;
        } catch (final NoSuchAlgorithmException e) {
            logger.error(e);
            return false;
        }
    }

    /*==================================================================================================================
    *
    * Other app lifecycle methods
    *
    =================================================================================================================*/

    /**
     * {@inheritDoc}
     *
     * <p>Called by the platform after <b>ALL</b> initialization to start the gRPC servers and begin operation, or by
     * the notification listener when it is time to restart the gRPC server after it had been stopped (such as during
     * reconnect).
     */
    @Override
    public void run() {
        logger.info("Starting the Hedera node");
    }

    /**
     * Called for an orderly shutdown.
     */
    public void shutdown() {
        logger.info("Shutting down Hedera node");
        shutdownGrpcServer();

        if (daggerApp != null) {
            final var app = daggerApp;
            logger.debug("Stopping CLPR sync orchestrator");
            app.clprRuntime().stop();
            logger.debug("Shutting down the Block Node Connection Manager");
            app.blockNodeConnectionManager().shutdown();

            logger.debug("Shutting down the state");
            final var state = app.workingStateAccessor().getState();
            if (state instanceof VirtualMapStateImpl msr) {
                msr.close();
            }

            logger.debug("Shutting down the block manager");
            app.blockRecordManager().close();
        }

        platform = null;
        daggerApp = null;
    }

    /**
     * Invoked by the platform to handle pre-consensus events. This only happens after {@link #run()} has been called.
     */
    @SuppressWarnings("unchecked")
    @Override
    public void onPreHandle(
            @NonNull final Event event,
            @NonNull final State state,
            @NonNull final Consumer<ScopedSystemTransaction<StateSignatureTransaction>> stateSignatureTxnCallback) {
        final var app = requireNonNull(daggerApp);
        final var readableStoreFactory = new ReadableStoreFactoryImpl(state);
        // Will be null if the submitting node is no longer in the address book
        final var creatorInfo = app.networkInfo().nodeInfo(event.getCreatorId().id());
        final ShortCircuitCallback shortCircuitTxnCallback = (stateSignatureTx, ignored) -> {
            if (stateSignatureTx != null) {
                final var scopedTxn =
                        new ScopedSystemTransaction<>(event.getCreatorId(), event.getBirthRound(), stateSignatureTx);
                stateSignatureTxnCallback.accept(scopedTxn);
            }
        };
        final var transactions = (List<Transaction>) event.getTransactions();
        app.preHandleWorkflow()
                .preHandle(readableStoreFactory, creatorInfo, transactions.stream(), shortCircuitTxnCallback);
        if (quiescenceEnabled) {
            app.quiescenceController().onPreHandle(transactions);
            // If this is a self-created event, decrement in-flight counts by the transactions that landed
            if (event.getCreatorId().equals(platform.getSelfId())) {
                app.txPipelineTracker().countLanded(transactions);
            }
        }
    }

    @Override
    public void onNewRecoveredState(@NonNull final State recoveredStateRoot) {
        // Always close the block manager so replay will end with a complete record file
        requireNonNull(daggerApp).blockRecordManager().close();
    }

    /**
     * Invoked by the platform to handle a round of consensus events.  This only happens after {@link #run()} has been
     * called.
     */
    @Override
    public void onHandleConsensusRound(
            @NonNull final Round round,
            @NonNull final State state,
            @NonNull final Consumer<ScopedSystemTransaction<StateSignatureTransaction>> stateSignatureTxnCallback) {
        final var app = requireNonNull(daggerApp);
        app.workingStateAccessor().setState(state);
        app.handleWorkflow().handleRound(state, round, stateSignatureTxnCallback);
    }

    /**
     * Called by the platform after it has made all its changes to this state for the given round.
     *
     * @param round the round whose platform state changes are completed
     * @param state the state after the platform has made all its changes
     * @return true if a block has closed, signaling a safe time to sign the state without risking loss
     * of transactions in the event of an incident
     */
    @Override
    public boolean onSealConsensusRound(@NonNull final Round round, @NonNull final State state) {
        requireNonNull(state);
        requireNonNull(round);
        return onSealConsensusRound.test(round, state);
    }

    /*==================================================================================================================
    *
    * gRPC Server Lifecycle
    *
    =================================================================================================================*/

    /**
     * Start the gRPC Server if it is not already running.
     */
    void startGrpcServer() {
        if (isNotEmbedded()) {
            final var app = requireNonNull(daggerApp);
            if (!app.grpcServerManager().isRunning()) {
                app.grpcServerManager().start();
            }
        }
    }

    /**
     * Called to perform orderly shutdown of the gRPC servers.
     */
    public void shutdownGrpcServer() {
        if (isNotEmbedded()) {
            requireNonNull(daggerApp).grpcServerManager().stop();
        }
    }

    /**
     * Called to set the starting state hash after genesis or restart.
     *
     * @param stateHash the starting state hash
     */
    public void setInitialStateHash(@NonNull final Hash stateHash) {
        requireNonNull(stateHash);
        initialStateHashFuture = completedFuture(stateHash.getBytes());
    }

    public void setTxnOffsetNanos(final int txnOffsetNanos) {
        this.txnOffsetNanos = txnOffsetNanos;
    }

    /**
     * Returns the startup networks.
     */
    public @NonNull StartupNetworks startupNetworks() {
        return requireNonNull(startupNetworks);
    }

    /**
     * Returns the genesis roster, or throws if none is available.
     */
    public @NonNull Roster genesisRosterOrThrow() {
        return rosterFrom(startupNetworks().genesisNetworkOrThrow(configProvider.getConfiguration()));
    }

    /*==================================================================================================================
    *
    * Exposed for use by embedded Hedera
    *
    =================================================================================================================*/
    public IngestWorkflow ingestWorkflow() {
        return requireNonNull(daggerApp).ingestWorkflow();
    }

    public QueryWorkflow queryWorkflow() {
        return requireNonNull(daggerApp).queryWorkflow();
    }

    public QueryWorkflow operatorQueryWorkflow() {
        return requireNonNull(daggerApp).operatorQueryWorkflow();
    }

    public HandleWorkflow handleWorkflow() {
        return requireNonNull(daggerApp).handleWorkflow();
    }

    public ConfigProvider configProvider() {
        return configProvider;
    }

    public BootstrapConfigProviderImpl bootstrapConfigProvider() {
        return bootstrapConfigProvider;
    }

    public BlockStreamManager blockStreamManager() {
        return requireNonNull(daggerApp).blockStreamManager();
    }

    public ThrottleDefinitions activeThrottleDefinitions() {
        return requireNonNull(daggerApp).throttleServiceManager().activeThrottleDefinitionsOrThrow();
    }

    public boolean isBlockStreamEnabled() {
        return streamMode != RECORDS;
    }

    public ImmediateStateChangeListener immediateStateChangeListener() {
        return immediateStateChangeListener;
    }

    public BoundaryStateChangeListener boundaryStateChangeListener() {
        return boundaryStateChangeListener;
    }

    public boolean systemEntitiesCreated() {
        return Optional.ofNullable(requireNonNull(daggerApp).systemEntitiesCreationFlag())
                .map(AtomicBoolean::get)
                .orElse(true);
    }

    public @NonNull Supplier<Network> genesisNetworkSupplierOrThrow() {
        return requireNonNull(genesisNetworkSupplier);
    }

    public Bytes encodeSystemTransaction(@NonNull final StateSignatureTransaction stateSignatureTransaction) {
        final var nodeAccountID = appContext.selfNodeInfoSupplier().get().accountId();

        final var transactionID = TransactionID.newBuilder()
                .transactionValidStart(Timestamp.DEFAULT)
                .accountID(nodeAccountID);

        final var transactionBody = TransactionBody.newBuilder()
                .transactionID(transactionID)
                .nodeAccountID(nodeAccountID)
                .transactionValidDuration(Duration.DEFAULT)
                .stateSignatureTransaction(stateSignatureTransaction);

        final var signedTx = SignedTransaction.newBuilder()
                .bodyBytes(TransactionBody.PROTOBUF.toBytes(transactionBody.build()))
                .sigMap(SignatureMap.DEFAULT)
                .build();

        return SignedTransaction.PROTOBUF.toBytes(signedTx);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void submitStateSignature(@NonNull final StateSignatureTransaction stateSignatureTransaction) {
        transactionPool.submitPriorityTransaction(encodeSystemTransaction(stateSignatureTransaction));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public @NonNull List<TimestampedTransaction> getTransactionsForEvent() {
        // Logs drops held back by the once-a-minute limit even if no more come; done before taking any transactions
        // out of the pool, so it can never lose them
        logDroppedTransactions(0, appContext.instantSource().instant());
        return transactionPool.getTransactionsForEvent();
    }

    /**
     * Called by the transaction pool, while it holds its lock, with the number of user transactions it dropped because
     * they had expired before an event was built for them. They will never land in an event, so quiescence must stop
     * waiting for them. Logs the drops at most once per {@link #DROPPED_TXNS_LOG_PERIOD}.
     * <p>
     * Never throws: the pool calls this after taking the event's transactions out of its queue, so an exception would
     * lose them.
     *
     * @param count the number of dropped transactions
     * @param now the current time
     */
    void onExpiredTransactionsDropped(final int count, @NonNull final Instant now) {
        try {
            final var app = daggerApp;
            if (app != null) {
                app.txPipelineTracker().countDropped(count);
            }
            logDroppedTransactions(count, now);
        } catch (RuntimeException e) {
            logger.error("Failed to account for {} expired transactions dropped from the transaction pool", count, e);
        }
    }

    private synchronized void logDroppedTransactions(final int newlyDropped, @NonNull final Instant now) {
        droppedTxnsToLog += newlyDropped;
        if (droppedTxnsToLog > 0 && !now.isBefore(nextDroppedTxnsLog)) {
            logger.info("Dropped {} expired user transactions from the transaction pool", droppedTxnsToLog);
            droppedTxnsToLog = 0;
            nextDroppedTxnsLog = now.plus(DROPPED_TXNS_LOG_PERIOD);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean hasBufferedSignatureTransactions() {
        final var app = requireNonNull(daggerApp);
        return transactionPool.hasBufferedSignatureTransactions()
                || !app.blockStreamManager().allBlocksSigned()
                || !app.blockRecordManager().allBlocksSigned();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public @NonNull TransactionLimits getTransactionLimits() {
        return transactionLimits;
    }

    /**
     * {@inheritDoc}
     */
    @NonNull
    @Override
    public StateLifecycleManager<VirtualMapState, VirtualMap> getStateLifecycleManager() {
        return stateLifecycleManager;
    }

    /*==================================================================================================================
    *
    * Random private helper methods
    *
    =================================================================================================================*/

    private void initializeDagger(@NonNull final State state, @NonNull final InitTrigger trigger) {
        final var notifications = platform.getNotificationEngine();
        final var blockStreamEnabled = isBlockStreamEnabled();
        // The Dagger component should be constructed every time we reach this point, even if
        // it exists (this avoids any problems with mutable singleton state by reconstructing
        // everything); but we must ensure the gRPC server in the old component is fully stopped,
        // as well as unregister listeners from the last time this method ran
        if (daggerApp != null) {
            final var app = daggerApp;
            shutdownGrpcServer();
            app.clprRuntime().stop();
            notifications.unregister(ReconnectCompleteListener.class, app.reconnectListener());
            notifications.unregister(StateWriteToDiskCompleteListener.class, app.stateWriteToDiskListener());
            notifications.unregister(AsyncFatalIssListener.class, app.fatalIssListener());
            if (blockStreamEnabled) {
                notifications.unregister(StateHashedListener.class, app.blockStreamManager());
                app.blockNodeConnectionManager().shutdown();
                // The old manager handles no more rounds; close its block writers before the new one opens files
                app.blockStreamManager().abandonOpenBlocks();
            }
            final var blockProvenStateAccessor = app.blockProvenStateAccessor();
            if (blockProvenStateAccessor != null) {
                // The node stopped handling rounds before this re-initialization, so the old accessor won't
                // evict its cached states anymore. Release them, or they keep the old state's data source open
                notifications.unregister(StateHashedListener.class, blockProvenStateAccessor);
                blockProvenStateAccessor.close();
            }
        }
        if (trigger == RECONNECT) {
            // During a reconnect, we wait for reconnect to complete successfully and then set the initial hash
            // from the immutable state in the ReconnectCompleteNotification
            initialStateHashFuture = new CompletableFuture<>();
            notifications.register(ReconnectCompleteListener.class, new ReadReconnectStartingStateHash(notifications));
        }
        // For other triggers the initial state hash must have been set already
        requireNonNull(initialStateHashFuture);
        final long roundNum = trigger == GENESIS
                ? GENESIS_ROUND
                : requireNonNull(state.getReadableStates(PlatformStateService.NAME)
                                .<PlatformState>getSingleton(PLATFORM_STATE_STATE_ID)
                                .get())
                        .consensusSnapshotOrThrow()
                        .round();
        final var initialStateHash = new InitialStateHash(initialStateHashFuture, roundNum);

        final var rosterStore = new ReadableStoreFactoryImpl(state).readableStore(ReadableRosterStore.class);
        final var currentRoster =
                trigger == GENESIS ? genesisRosterOrThrow() : requireNonNull(rosterStore.getActiveRoster());
        rsaContext.initialize(currentRoster, nodeId -> {
            final var entry = RosterUtils.getRosterEntryOrNull(currentRoster, nodeId);
            return entry == null ? 0L : entry.weight();
        });
        final var networkInfo = new StateNetworkInfo(
                platform.getSelfId().id(),
                trigger == GENESIS ? null : state,
                currentRoster,
                configProvider,
                () -> requireNonNull(genesisNetworkSupplier).get());
        final var selfNodeAccountIdManager = new SelfNodeAccountIdManagerImpl(configProvider, networkInfo, state);
        final var succinctSignatureDelegate = new TssBlockHashSigner(hintsService, historyService, configProvider);
        final var blockHashSigner = blockHashSignerFactory.apply(
                rsaContext, rsaSignings, hintsService.submissions(), succinctSignatureDelegate);
        final var clprEnabled = configProvider
                .getConfiguration()
                .getConfigData(ClprConfig.class)
                .enabled();
        final var blockProvenStateAccessor = clprEnabled ? new BlockProvenStateAccessor(stateLifecycleManager) : null;
        // Fully qualified so as to not confuse javadoc
        daggerApp = DaggerHederaInjectionComponent.builder()
                .configProviderImpl(configProvider)
                .bootstrapConfigProviderImpl(bootstrapConfigProvider)
                .fileServiceImpl(fileServiceImpl)
                .contractServiceImpl(contractServiceImpl)
                .utilServiceImpl(utilServiceImpl)
                .networkServiceImpl(networkServiceImpl)
                .tokenServiceImpl(tokenServiceImpl)
                .clprServiceImpl(clprServiceImpl)
                .consensusServiceImpl(consensusServiceImpl)
                .scheduleService(scheduleServiceImpl)
                .addressBookService(addressBookServiceImpl)
                .initTrigger(trigger)
                .softwareVersion(version)
                .self(networkInfo.selfNodeInfo())
                .platform(platform)
                .transactionPool(transactionPool)
                .currentPlatformStatus(new CurrentPlatformStatusImpl(platform))
                .servicesRegistry(servicesRegistry)
                .instantSource(appContext.instantSource())
                .throttleFactory(appContext.throttleFactory())
                .metrics(metrics)
                .immediateStateChangeListener(immediateStateChangeListener)
                .boundaryStateChangeListener(boundaryStateChangeListener)
                .migrationStateChanges(migrationStateChanges != null ? migrationStateChanges : new ArrayList<>())
                .initialStateHash(initialStateHash)
                .networkInfo(networkInfo)
                .selfNodeAccountIdManager(selfNodeAccountIdManager)
                .startupNetworks(startupNetworks)
                .hintsService(hintsService)
                .historyService(historyService)
                .blockHashSigner(blockHashSigner)
                .appContext(appContext)
                .wrappedRecordBlockHashMigration(wrappedRecordBlockHashMigration)
                .transactionOffsetNanos(txnOffsetNanos)
                .blockProvenStateAccessor(blockProvenStateAccessor)
                .build();
        // Initialize infrastructure for fees, exchange rates, and throttles from the working state
        daggerApp.initializer().initialize(state, streamMode);
        logConfiguration();
        notifications.register(ReconnectCompleteListener.class, daggerApp.reconnectListener());
        notifications.register(StateWriteToDiskCompleteListener.class, daggerApp.stateWriteToDiskListener());
        notifications.register(AsyncFatalIssListener.class, daggerApp.fatalIssListener());
        if (blockProvenStateAccessor != null) {
            notifications.register(StateHashedListener.class, blockProvenStateAccessor);
        }
        if (blockStreamEnabled) {
            notifications.register(StateHashedListener.class, daggerApp.blockStreamManager());
            final var digestType = configProvider
                    .getConfiguration()
                    .getConfigData(BlockStreamConfig.class)
                    .digestType();
            final var lastBlockHash = (trigger == GENESIS) ? BlockStreamManager.hashOfZero(digestType) : null;
            daggerApp
                    .blockStreamManager()
                    .init(state, lastBlockHash, blockStreamService.consumeBsiSchemaOverwriteExecuted());
            migrationStateChanges = null;
        }
    }

    private void logConfiguration() {
        if (logger.isInfoEnabled()) {
            final var config = configProvider.getConfiguration();
            final var lines = new ArrayList<String>();
            lines.add("Active Configuration:");
            Utils.allProperties(config).forEach((key, value) -> lines.add(key + " = " + value));
            logger.info(String.join("\n", lines));
        }
    }

    private void unmarkMigrationRecordsStreamed(@NonNull final State state) {
        final var blockServiceState = state.getWritableStates(BlockRecordService.NAME);
        final var blockInfoState = blockServiceState.<BlockInfo>getSingleton(BLOCKS_STATE_ID);
        final var currentBlockInfo = requireNonNull(blockInfoState.get());
        final var nextBlockInfo =
                currentBlockInfo.copyBuilder().migrationRecordsStreamed(false).build();
        blockInfoState.put(nextBlockInfo);
        logger.info("Unmarked post-upgrade work as done");
        ((WritableSingletonStateBase<BlockInfo>) blockInfoState).commit();
    }

    private void markBsiSchemaOverwriteExecuted(@NonNull final State state) {
        final var blockServiceState = state.getWritableStates(BlockRecordService.NAME);
        final var blockInfoState = blockServiceState.<BlockInfo>getSingleton(BLOCKS_STATE_ID);
        final var currentBlockInfo = requireNonNull(blockInfoState.get());
        final var nextBlockInfo =
                currentBlockInfo.copyBuilder().previewStreamOverwritten(true).build();
        blockInfoState.put(nextBlockInfo);
        ((WritableSingletonStateBase<BlockInfo>) blockInfoState).commit();
        logger.info("Preview block stream's info overwritten for cutover; state is notified");
    }

    private void assertEnvSanityChecks(@NonNull final NodeId nodeId) {
        // Check that UTF-8 is in use. Otherwise, the node will be subject to subtle bugs in string handling that will
        // lead to ISS.
        final var defaultCharset = requireNonNull(daggerApp).nativeCharset().get();
        if (!isUTF8(defaultCharset)) {
            logger.error(
                    """
                            Fatal precondition violation in HederaNode#{}: default charset is {} and not UTF-8
                            LC_ALL={}
                            LANG={}
                            file.encoding={}
                            """,
                    nodeId,
                    defaultCharset,
                    System.getenv("LC_ALL"),
                    System.getenv("LANG"),
                    System.getProperty("file.encoding"));
            System.exit(1);
        }

        // Check that the digest factory supports SHA-384.
        if (!sha384DigestIsAvailable()) {
            logger.error(
                    "Fatal precondition violation in HederaNode#{}: digest factory does not support SHA-384", nodeId);
            System.exit(1);
        }

        initializeWrapsLibraries(configProvider.getConfiguration());
    }

    /**
     * Loads the independent WRAPS verification and proving material before handling transactions. CLPR verifies
     * other ledgers' proofs even when this node does not construct history proofs, so it only needs the verifier.
     */
    static void initializeWrapsLibraries(@NonNull final Configuration config) {
        requireNonNull(config);
        final boolean historyEnabled = config.getConfigData(TssConfig.class).historyEnabled();
        if (!historyEnabled && !config.getConfigData(ClprConfig.class).enabled()) {
            return;
        }
        // The bridge instance must load its native library before either readiness check initializes native state.
        WRAPSLibraryBridge.getInstance();
        if (!WRAPSLibraryBridge.isVerificationSupported()) {
            logger.error("WRAPS proof verification enabled but this node cannot load the compressed verification key");
        }
        if (historyEnabled && !WRAPSLibraryBridge.isProofSupported()) {
            logger.error("History proofs enabled but this node cannot load the WRAPS library public parameters");
        }
    }

    private <T extends State> T withListeners(@NonNull final T state) {
        state.registerCommitListener(boundaryStateChangeListener);
        state.registerCommitListener(immediateStateChangeListener);
        return state;
    }

    private boolean sealConsensusRound(@NonNull final Round round, @NonNull final State state) {
        final boolean sealClosedBoundary;
        if (streamMode == RECORDS) {
            sealClosedBoundary = daggerApp
                    .blockRecordManager()
                    .closeCurrentRecordFileIfConsTimeElapsed(state, round.getConsensusTimestamp());
        } else {
            daggerApp.nodeRewardManager().updateJudgesOnEndRound(state);
            if (streamMode == BOTH) {
                final var closesBlock = daggerApp.blockStreamManager().willCloseBlock(state, round.getRoundNum());
                if (closesBlock) {
                    daggerApp.blockRecordManager().closeCurrentRecordFileIfOpen(state);
                }
                sealClosedBoundary = daggerApp.blockStreamManager().endRound(state, round.getRoundNum());
            } else {
                sealClosedBoundary = daggerApp.blockStreamManager().endRound(state, round.getRoundNum());
            }
        }
        if (isLatestFreezeRound(round, state)) {
            final CompletableFuture<Void> pendingTransactionsSaved = pendingTransactionsSaver == null
                    ? completedFuture(null)
                    : pendingTransactionsSaver.drainAndSaveAsync(round.getRoundNum());
            awaitFreezeRoundBlockProofsAndAcks(round, pendingTransactionsSaved);
        }
        return sealClosedBoundary;
    }

    private boolean isLatestFreezeRound(@NonNull final Round round, @NonNull final State state) {
        final var storeFactory = new ReadableStoreFactoryImpl(state);
        final var platformStateStore = storeFactory.readableStore(ReadablePlatformStateStore.class);
        return platformStateStore.getLatestFreezeRound() == round.getRoundNum();
    }

    void awaitFreezeRoundBlockProofsAndAcks(
            @NonNull final Round round, @NonNull final CompletableFuture<Void> pendingTransactionsSaved) {
        final var config = configProvider.getConfiguration();
        final var nowFrozenWriteTimeout =
                config.getConfigData(HederaConfig.class).nowFrozenWriteTimeout();
        final var blockStreamConfig = config.getConfigData(BlockStreamConfig.class);
        try {
            // Capture the freeze block's number here, on the handle thread right after endRound() closed it;
            // the buffer's lastProducedBlockNumber can still lag behind the freeze block at this point, so
            // waiting on that watermark instead can resolve vacuously and lose the freeze block (never
            // delivered to any block node) when connections shut down at FREEZE_COMPLETE.
            final long freezeBlockNumber = daggerApp.blockStreamManager().blockNo();
            final var blockStreamFuture =
                    requireNonNull(daggerApp.blockStreamManager().pendingBlockProofsFuture());
            final var wrbWritersFuture =
                    requireNonNull(daggerApp.blockRecordManager().noOpenWrbWritersFuture());
            final var signingFuture = CompletableFuture.allOf(blockStreamFuture, wrbWritersFuture);
            final var freezeStateReadyFuture = waitsForBlockNodeAcknowledgements(blockStreamConfig)
                    ? signingFuture.thenCompose(ignore -> blockNodeAcknowledgementsFuture(round, freezeBlockNumber))
                    : signingFuture;
            logger.info(
                    "Freeze round {} sealed; waiting up to {} for pending block proofs, WRB writers, "
                            + "and block node acknowledgements if enabled "
                            + "before returning the freeze state to the platform; "
                            + "blockStreamFutureDone={}, wrbWritersFutureDone={}, waitForBlockNodeAck={}, "
                            + "pendingTxnsSavedDone={}",
                    round.getRoundNum(),
                    nowFrozenWriteTimeout,
                    blockStreamFuture.isDone(),
                    wrbWritersFuture.isDone(),
                    waitsForBlockNodeAcknowledgements(blockStreamConfig),
                    pendingTransactionsSaved.isDone());
            // The save runs in parallel with the signing and acknowledgement waits
            CompletableFuture.allOf(freezeStateReadyFuture, pendingTransactionsSaved)
                    .get(nowFrozenWriteTimeout.toNanos(), NANOSECONDS);
        } catch (final TimeoutException e) {
            logger.warn(
                    "Timed out waiting for pending block proofs, WRB writers, block node acknowledgements, "
                            + "or the pending transactions save "
                            + "after sealing freeze round {}; "
                            + "returning the freeze state to the platform anyway",
                    round.getRoundNum());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn(
                    "Interrupted while waiting for pending block proofs, WRB writers, block node acknowledgements, "
                            + "or the pending transactions save "
                            + "after sealing freeze round {}; "
                            + "returning the freeze state to the platform anyway",
                    round.getRoundNum(),
                    e);
        } catch (final ExecutionException e) {
            logger.warn(
                    "Pending block proof, WRB writer, block node acknowledgement, or pending transactions save "
                            + "future completed exceptionally "
                            + "after sealing freeze round {}; "
                            + "returning the freeze state to the platform anyway",
                    round.getRoundNum(),
                    e.getCause());
        } catch (final RuntimeException e) {
            logger.warn(
                    "Unable to get pending block proof, WRB writer, block node acknowledgement, "
                            + "or pending transactions save future "
                            + "after sealing freeze round {}; "
                            + "returning the freeze state to the platform anyway",
                    round.getRoundNum(),
                    e);
        }
    }

    private boolean waitsForBlockNodeAcknowledgements(@NonNull final BlockStreamConfig blockStreamConfig) {
        requireNonNull(blockStreamConfig);
        final var writerMode = blockStreamConfig.writerMode();
        return (writerMode == GRPC || writerMode == FILE_AND_GRPC)
                && daggerApp.blockNodeConnectionManager().hasActiveStreamingConnection();
    }

    private @NonNull CompletableFuture<Void> blockNodeAcknowledgementsFuture(
            @NonNull final Round round, final long freezeBlockNumber) {
        requireNonNull(round);
        if (!daggerApp.blockNodeConnectionManager().hasActiveStreamingConnection()) {
            logger.info(
                    "Freeze round {} block signing completed; skipping block node acknowledgement wait because "
                            + "there is no active block node streaming connection",
                    round.getRoundNum());
            return completedFuture(null);
        }
        final var blockBufferService = daggerApp.blockBufferService();
        logger.info(
                "Freeze round {} block signing completed; waiting for block node acknowledgement through "
                        + "freeze block {}; lastProducedBlock={}, highestAckedBlock={}",
                round.getRoundNum(),
                freezeBlockNumber,
                blockBufferService.getLastBlockNumberProduced(),
                blockBufferService.getHighestAckedBlockNumber());
        return requireNonNull(blockBufferService.acknowledgedThroughFuture(freezeBlockNumber));
    }

    /**
     * Returns true if the source of time is the system time. Always true for live networks.
     *
     * @return true if the source of time is the system time
     */
    private boolean isNotEmbedded() {
        return appContext.instantSource() == InstantSource.system();
    }

    private class ReadReconnectStartingStateHash implements ReconnectCompleteListener {
        private final NotificationEngine notifications;

        private ReadReconnectStartingStateHash(@NonNull final NotificationEngine notifications) {
            this.notifications = requireNonNull(notifications);
        }

        @Override
        public void notify(@NonNull final ReconnectCompleteNotification notification) {
            requireNonNull(notification);
            requireNonNull(initialStateHashFuture)
                    .complete(requireNonNull(notification.getState().getHash()).getBytes());
            notifications.unregister(ReconnectCompleteListener.class, this);
        }
    }

    private boolean canAdoptRoster(@NonNull final Roster roster) {
        requireNonNull(initState);
        final var rosterHash = RosterUtils.hash(roster).getBytes();
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        final var entityCounters = new ReadableEntityIdStoreImpl(initState.getWritableStates(EntityIdService.NAME));
        final var readableHistoryStore = new ReadableHistoryStoreImpl(initState.getReadableStates(HistoryService.NAME));
        final var hintsStore =
                new ReadableHintsStoreImpl(initState.getReadableStates(HintsService.NAME), entityCounters);
        if (readableHistoryStore.getLedgerId() == null
                && (!tssConfig.hintsEnabled()
                        || !hintsStore.getActiveConstruction().hasHintsScheme())) {
            // Initial TSS cutover has no prepared construction. Once hinTS exists, its CRS prerequisites apply
            // even while history bootstrap is incomplete, or when history is disabled.
            return true;
        }
        if (!tssConfig.hintsEnabled()) {
            return !tssConfig.historyEnabled() || readableHistoryStore.isReadyToAdopt(rosterHash);
        }
        final var rosterStore = new ReadableRosterStoreImpl(initState.getReadableStates(RosterService.NAME));
        final var next = hintsStore.getNextConstruction();
        final var preparedRosterHash = TssHandoffCoordinator.preparedRosterHashForAdoption(
                        next.targetRosterHash(), roster, rosterHash, rosterStore.get(next.targetRosterHash()))
                .orElse(rosterHash);
        if (next.numParties() >= HintsService.partySizeForRoster(roster)
                && TssHandoffCoordinator.isReadyForHandoff(
                        hintsStore, readableHistoryStore, preparedRosterHash, tssConfig.historyEnabled())) {
            return true;
        }
        // Weight-only transitions can promote their TSS constructions before the platform adopts
        // the candidate roster at restart. Recognize the already prepared active generation too.
        final var previousRoster = rosterStore.getActiveRoster();
        return previousRoster != null
                && TssHandoffCoordinator.canRetainActiveConstruction(
                        hintsStore,
                        readableHistoryStore,
                        previousRoster,
                        roster,
                        rosterHash,
                        tssConfig.historyEnabled(),
                        rosterStore.get(hintsStore.getActiveConstruction().targetRosterHash()));
    }

    private void onOverrideNetwork(@NonNull final Network network) {
        requireNonNull(initState);
        requireNonNull(network);
        final var config = configProvider.getConfiguration();
        if (!TssStartupNetworks.shouldImportTssMetadata(network, config)) {
            return;
        }
        logger.warn("Initializing dev-only TSS state, runtime, and local private keys from override network JSON");
        final var writableHintsStates = initState.getWritableStates(HintsService.NAME);
        final var activeHintsConstruction =
                TssStartupNetworks.initializeHintsState(writableHintsStates, network, config);
        ((CommittableWritableStates) writableHintsStates).commit();
        final var writableHistoryStates = initState.getWritableStates(HistoryService.NAME);
        final var activeProofConstruction =
                TssStartupNetworks.initializeHistoryState(writableHistoryStates, network, config);
        ((CommittableWritableStates) writableHistoryStates).commit();
        TssStartupNetworks.initializeRuntime(
                activeHintsConstruction,
                new ReadableHintsStoreImpl(
                                initState.getReadableStates(HintsService.NAME),
                                new ReadableEntityIdStoreImpl(initState.getReadableStates(EntityIdService.NAME)))
                        .getCrsState(),
                activeProofConstruction,
                hintsService,
                historyService);
        TssStartupNetworks.writePrivateKeys(network, config, selfId.id());
    }

    private void onAdoptRoster(@NonNull final Roster previousRoster, @NonNull final Roster adoptedRoster) {
        requireNonNull(initState);
        final var readableHistoryStore = new ReadableHistoryStoreImpl(initState.getReadableStates(HistoryService.NAME));
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        final var hintsStore = new ReadableHintsStoreImpl(
                initState.getReadableStates(HintsService.NAME),
                new ReadableEntityIdStoreImpl(initState.getReadableStates(EntityIdService.NAME)));
        if (readableHistoryStore.getLedgerId() == null
                && (!tssConfig.hintsEnabled()
                        || !hintsStore.getActiveConstruction().hasHintsScheme())) {
            // Initial cutover bootstraps TSS for the adopted roster after startup.
            return;
        }
        final var adoptedRosterHash = RosterUtils.hash(adoptedRoster).getBytes();
        final var rosterStore = new ReadableRosterStoreImpl(initState.getReadableStates(RosterService.NAME));
        final var writableHistoryStates = initState.getWritableStates(HistoryService.NAME);
        final var writableHistoryStore = new WritableHistoryStoreImpl(writableHistoryStates);
        final var writableHintsStates = initState.getWritableStates(HintsService.NAME);
        final var writableEntityStates = initState.getWritableStates(EntityIdService.NAME);
        final var writableHintsStore =
                new WritableHintsStoreImpl(writableHintsStates, new WritableEntityIdStoreImpl(writableEntityStates));
        final var next = hintsStore.getNextConstruction();
        // Override networks may change transport details after a candidate's cryptographic work completes.
        // Resolve to that prepared target only with its full persisted weighted membership as evidence.
        final var preparedRosterHash = tssConfig.hintsEnabled()
                ? TssHandoffCoordinator.preparedRosterHashForAdoption(
                                next.targetRosterHash(),
                                adoptedRoster,
                                adoptedRosterHash,
                                rosterStore.get(next.targetRosterHash()))
                        .orElse(adoptedRosterHash)
                : adoptedRosterHash;
        if (tssConfig.hintsEnabled()
                && (next.numParties() < HintsService.partySizeForRoster(adoptedRoster)
                        || !TssHandoffCoordinator.isReadyForHandoff(
                                hintsStore, readableHistoryStore, preparedRosterHash, tssConfig.historyEnabled()))) {
            // Override networks bypass canAdoptRoster(). They may keep an existing signing scheme only for
            // transport changes, or when the override explicitly supplied a completed, matching TSS snapshot.
            if (TssHandoffCoordinator.rebindActiveTargetsForAdoption(
                    writableHintsStore,
                    writableHistoryStore,
                    previousRoster,
                    adoptedRoster,
                    adoptedRosterHash,
                    tssConfig.historyEnabled(),
                    rosterStore.get(hintsStore.getActiveConstruction().targetRosterHash()))) {
                ((CommittableWritableStates) writableHintsStates).commit();
                if (tssConfig.historyEnabled()) {
                    ((CommittableWritableStates) writableHistoryStates).commit();
                }
                return;
            }
            throw new IllegalStateException(
                    "Cannot adopt roster before its CRS, hinTS and history prerequisites complete");
        }
        if (tssConfig.hintsEnabled() && tssConfig.historyEnabled()) {
            if (!TssHandoffCoordinator.tryJointHandoff(
                    writableHistoryStore,
                    writableHintsStore,
                    historyService,
                    hintsService,
                    previousRoster,
                    adoptedRoster,
                    preparedRosterHash,
                    requireNonNull(
                            consensusTimestampOf(initState), "Roster adoption requires a consensus timestamp"))) {
                throw new IllegalStateException("Prepared TSS constructions failed to promote with the adopted roster");
            }
        } else if (tssConfig.historyEnabled()) {
            writableHistoryStore.handoff(
                    previousRoster, adoptedRoster, adoptedRosterHash, consensusTimestampOf(initState));
        } else if (tssConfig.hintsEnabled()
                && !hintsService.handoff(writableHintsStore, previousRoster, adoptedRoster, preparedRosterHash)) {
            throw new IllegalStateException("Prepared hinTS construction failed to promote with the adopted roster");
        }
        if (tssConfig.hintsEnabled()) {
            // Keep the complete weighted-membership evidence reachable through the active platform roster,
            // even after the roster store prunes the prepared candidate or older transport configurations.
            if (!TssHandoffCoordinator.rebindActiveTargetsForAdoption(
                    writableHintsStore,
                    writableHistoryStore,
                    previousRoster,
                    adoptedRoster,
                    adoptedRosterHash,
                    tssConfig.historyEnabled(),
                    rosterStore.get(writableHintsStore.getActiveConstruction().targetRosterHash()))) {
                throw new IllegalStateException("Prepared TSS target does not match the adopted weighted roster");
            }
            ((CommittableWritableStates) writableHintsStates).commit();
        }
        if (tssConfig.historyEnabled()) {
            ((CommittableWritableStates) writableHistoryStates).commit();
        }
    }
}
