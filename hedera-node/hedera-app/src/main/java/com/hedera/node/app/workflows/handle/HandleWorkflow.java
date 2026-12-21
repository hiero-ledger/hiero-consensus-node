// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle;

import static com.hedera.hapi.node.base.ResponseCodeEnum.BUSY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.THROTTLED_AT_CONSENSUS;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.ENDPOINT_MANIFEST_RECONCILIATION;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.GENESIS_INITIALIZATION;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.UPGRADE_INITIALIZATION;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.UPGRADE_ROSTER_RECONCILIATION;
import static com.hedera.hapi.util.HapiUtils.asTimestamp;
import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.GENESIS_WORK;
import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.POST_UPGRADE_WORK;
import static com.hedera.node.app.history.impl.ProofControllers.activeProofNeedsWork;
import static com.hedera.node.app.history.impl.ProofControllers.freshGenesisRequested;
import static com.hedera.node.app.history.impl.ProofControllers.groundsChainOfTrust;
import static com.hedera.node.app.history.impl.ProofControllers.groundsGenesisProof;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.SCHEDULED;
import static com.hedera.node.app.state.logging.TransactionStateLogger.logStartEvent;
import static com.hedera.node.app.state.logging.TransactionStateLogger.logStartRound;
import static com.hedera.node.app.state.logging.TransactionStateLogger.logStartUserTransaction;
import static com.hedera.node.app.state.logging.TransactionStateLogger.logStartUserTransactionPreHandleResultP2;
import static com.hedera.node.app.state.logging.TransactionStateLogger.logStartUserTransactionPreHandleResultP3;
import static com.hedera.node.app.throttle.ThrottleAccumulator.throttleExempt;
import static com.hedera.node.app.workflows.handle.TransactionType.ORDINARY_TRANSACTION;
import static com.hedera.node.app.workflows.handle.TransactionType.POST_UPGRADE_TRANSACTION;
import static com.hedera.node.app.workflows.handle.record.SystemTransactions.MAX_NANOS_PER_SYSTEM_DISPATCH;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static com.swirlds.platform.system.InitTrigger.EVENT_STREAM_RECOVERY;
import static java.time.Instant.EPOCH;
import static java.util.Objects.requireNonNull;
import static org.hiero.consensus.model.status.PlatformStatus.ACTIVE;
import static org.hiero.consensus.platformstate.PlatformStateUtils.isFreezeRound;

import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.input.EventHeader;
import com.hedera.hapi.block.stream.input.ParentEventReference;
import com.hedera.hapi.block.stream.input.RoundHeader;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.hapi.node.state.history.ProofKey;
import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.platform.event.StateSignatureTransaction;
import com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.impl.BoundaryStateChangeListener;
import com.hedera.node.app.blocks.impl.ImmediateStateChangeListener;
import com.hedera.node.app.blocks.impl.streaming.BlockBufferService;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.hints.impl.HintsGenerationWeights;
import com.hedera.node.app.hints.impl.ReadableHintsStoreImpl;
import com.hedera.node.app.hints.impl.WritableHintsStoreImpl;
import com.hedera.node.app.history.HistoryService;
import com.hedera.node.app.history.impl.ReadableHistoryStoreImpl;
import com.hedera.node.app.history.impl.WritableHistoryStoreImpl;
import com.hedera.node.app.info.CurrentPlatformStatus;
import com.hedera.node.app.quiescence.QuiescenceController;
import com.hedera.node.app.records.BlockRecordManager;
import com.hedera.node.app.records.BlockRecordService;
import com.hedera.node.app.records.impl.BlockRecordManagerImpl;
import com.hedera.node.app.service.addressbook.AddressBookService;
import com.hedera.node.app.service.addressbook.ReadableNodeStore;
import com.hedera.node.app.service.addressbook.impl.ReadableNodeStoreImpl;
import com.hedera.node.app.service.addressbook.impl.WritableNodeStore;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.node.app.service.clpr.impl.WritableEndpointManifestConstructionStore;
import com.hedera.node.app.service.clpr.impl.WritableEndpointManifestStore;
import com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema;
import com.hedera.node.app.service.entityid.EntityIdService;
import com.hedera.node.app.service.entityid.impl.ReadableEntityIdStoreImpl;
import com.hedera.node.app.service.entityid.impl.WritableEntityIdStoreImpl;
import com.hedera.node.app.service.file.FileService;
import com.hedera.node.app.service.file.impl.RetiredFeeScheduleFileMigration;
import com.hedera.node.app.service.roster.RosterService;
import com.hedera.node.app.service.roster.impl.ActiveRosters;
import com.hedera.node.app.service.schedule.ExecutableTxn;
import com.hedera.node.app.service.schedule.ScheduleService;
import com.hedera.node.app.service.token.TokenService;
import com.hedera.node.app.service.token.impl.WritableNetworkStakingRewardsStore;
import com.hedera.node.app.service.token.impl.WritableStakingInfoStore;
import com.hedera.node.app.service.token.impl.handlers.staking.StakeInfoHelper;
import com.hedera.node.app.service.token.impl.handlers.staking.StakePeriodManager;
import com.hedera.node.app.services.NodeFeeManager;
import com.hedera.node.app.services.NodeRewardManager;
import com.hedera.node.app.spi.api.ServiceApiProvider;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.app.state.HederaRecordCache;
import com.hedera.node.app.state.HederaRecordCache.DueDiligenceFailure;
import com.hedera.node.app.store.StoreFactoryImpl;
import com.hedera.node.app.throttle.CongestionMetrics;
import com.hedera.node.app.throttle.ThrottleServiceManager;
import com.hedera.node.app.tss.TssHandoffCoordinator;
import com.hedera.node.app.util.ThrottledLogging;
import com.hedera.node.app.workflows.OpWorkflowMetrics;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.clpr.ClprEndpointManifestReconciler;
import com.hedera.node.app.workflows.clpr.ClprMaintenanceTransactions;
import com.hedera.node.app.workflows.handle.cache.CacheWarmer;
import com.hedera.node.app.workflows.handle.record.SystemTransactions;
import com.hedera.node.app.workflows.handle.steps.HollowAccountCompletions;
import com.hedera.node.app.workflows.handle.steps.ParentTxn;
import com.hedera.node.app.workflows.handle.steps.ParentTxnFactory;
import com.hedera.node.app.workflows.handle.steps.StakePeriodChanges;
import com.hedera.node.app.workflows.prehandle.PreHandleWorkflow.ShortCircuitCallback;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.ConsensusConfig;
import com.hedera.node.config.data.SchedulingConfig;
import com.hedera.node.config.data.TssConfig;
import com.hedera.node.config.types.StreamMode;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.platform.system.InitTrigger;
import com.swirlds.state.State;
import com.swirlds.state.spi.CommittableWritableStates;
import com.swirlds.state.spi.WritableStates;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Provider;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.consensus.adapter.common.transaction.ScopedSystemTransaction;
import org.hiero.consensus.main.model.ConsensusEvent;
import org.hiero.consensus.main.model.ConsensusTransaction;
import org.hiero.consensus.main.model.EventDescriptorWrapper;
import org.hiero.consensus.main.model.Round;
import org.hiero.consensus.platformstate.PlatformStateService;
import org.hiero.consensus.platformstate.ReadablePlatformStateStore;
import org.hiero.consensus.platformstate.WritablePlatformStateStore;
import org.hiero.consensus.roster.ReadableRosterStoreImpl;
import org.hiero.consensus.roster.WritableRosterStore;

/**
 * The handle workflow that is responsible for handling the next {@link Round} of transactions.
 */
@Singleton
public class HandleWorkflow {

    private static final Logger logger = LogManager.getLogger(HandleWorkflow.class);

    public static final String ALERT_MESSAGE = "Possibly CATASTROPHIC failure";
    public static final String SYSTEM_ENTITIES_CREATED_MSG = "System entities created";

    private final int txnOffsetNanos;
    private final StreamMode streamMode;
    private final NetworkInfo networkInfo;
    private final StakePeriodChanges stakePeriodChanges;
    private final DispatchProcessor dispatchProcessor;
    private final BlockRecordManager blockRecordManager;
    private final BlockStreamManager blockStreamManager;
    private final CacheWarmer cacheWarmer;
    private final OpWorkflowMetrics opWorkflowMetrics;
    private final ThrottleServiceManager throttleServiceManager;
    private final InitTrigger initTrigger;
    private final HollowAccountCompletions hollowAccountCompletions;
    private final SystemTransactions systemTransactions;
    private final StakeInfoHelper stakeInfoHelper;
    private final Provider<ClprEndpointManifestReconciler> clprEndpointManifestReconciler;
    private final ClprMaintenanceTransactions clprMaintenanceTransactions;
    private final HederaRecordCache recordCache;
    private final ExchangeRateManager exchangeRateManager;
    private final StakePeriodManager stakePeriodManager;
    private final List<StateChanges.Builder> migrationStateChanges;
    private final ParentTxnFactory parentTxnFactory;
    private final HintsService hintsService;
    private final HistoryService historyService;
    private final ConfigProvider configProvider;
    private final BoundaryStateChangeListener boundaryStateChangeListener;
    private final ImmediateStateChangeListener immediateStateChangeListener;
    private final ScheduleService scheduleService;
    private final CongestionMetrics congestionMetrics;
    private final CurrentPlatformStatus currentPlatformStatus;
    private final BlockHashSigner blockHashSigner;
    private final BlockBufferService blockBufferService;
    private final DiskSpaceGate diskSpaceGate;
    private final Map<Class<?>, ServiceApiProvider<?>> apiProviders;
    private final QuiescenceController quiescenceController;

    @Nullable
    private final AtomicBoolean systemEntitiesCreatedFlag;

    @Nullable
    private Dispatch inFlightDispatch;

    private boolean eventHeaderAlreadyWritten = false;

    // The last second since the epoch at which the metrics were updated; this does not affect transaction handling
    private long lastMetricUpdateSecond;
    // The last second for which this workflow has confirmed all scheduled transactions are executed
    private long lastExecutedSecond;
    private final NodeRewardManager nodeRewardManager;
    private final NodeFeeManager nodeFeeManager;
    // Flag to indicate whether we have checked for transplant updates after JVM started
    private boolean checkedForTransplant;

    private final ThrottledLogging tssReconcileFailureLogging = new ThrottledLogging();
    private final ThrottledLogging hintsGenerationFailureLogging = new ThrottledLogging();

    private record LedgerIdContext(
            @NonNull Bytes ledgerId,
            @NonNull List<ProofKey> proofKeys,
            @NonNull SortedMap<Long, Long> targetNodeWeights) {
        private LedgerIdContext {
            requireNonNull(ledgerId);
            requireNonNull(proofKeys);
            requireNonNull(targetNodeWeights);
        }
    }

    @Inject
    public HandleWorkflow(
            @NonNull final NetworkInfo networkInfo,
            @NonNull final StakePeriodChanges stakePeriodChanges,
            @NonNull final DispatchProcessor dispatchProcessor,
            @NonNull final ConfigProvider configProvider,
            @NonNull final BlockRecordManager blockRecordManager,
            @NonNull final BlockStreamManager blockStreamManager,
            @NonNull final CacheWarmer cacheWarmer,
            @NonNull final OpWorkflowMetrics opWorkflowMetrics,
            @NonNull final ThrottleServiceManager throttleServiceManager,
            @NonNull final InitTrigger initTrigger,
            @NonNull final HollowAccountCompletions hollowAccountCompletions,
            @NonNull final SystemTransactions systemTransactions,
            @NonNull final StakeInfoHelper stakeInfoHelper,
            @NonNull final Provider<ClprEndpointManifestReconciler> clprEndpointManifestReconciler,
            @NonNull final HederaRecordCache recordCache,
            @NonNull final ExchangeRateManager exchangeRateManager,
            @NonNull final StakePeriodManager stakePeriodManager,
            @NonNull final List<StateChanges.Builder> migrationStateChanges,
            @NonNull final ParentTxnFactory parentTxnFactory,
            @NonNull final BoundaryStateChangeListener boundaryStateChangeListener,
            @NonNull final ImmediateStateChangeListener immediateStateChangeListener,
            @NonNull final ScheduleService scheduleService,
            @NonNull final HintsService hintsService,
            @NonNull final HistoryService historyService,
            @NonNull final CongestionMetrics congestionMetrics,
            @NonNull final CurrentPlatformStatus currentPlatformStatus,
            @NonNull final BlockHashSigner blockHashSigner,
            @Nullable final AtomicBoolean systemEntitiesCreatedFlag,
            @NonNull final NodeRewardManager nodeRewardManager,
            @NonNull final BlockBufferService blockBufferService,
            @NonNull final DiskSpaceGate diskSpaceGate,
            @NonNull final Map<Class<?>, ServiceApiProvider<?>> apiProviders,
            @NonNull final QuiescenceController quiescenceController,
            @NonNull final NodeFeeManager nodeFeeManager,
            @Named("transactionOffsetNanos") final int transactionOffsetNanos) {
        this.txnOffsetNanos = transactionOffsetNanos;
        this.networkInfo = requireNonNull(networkInfo);
        this.stakePeriodChanges = requireNonNull(stakePeriodChanges);
        this.dispatchProcessor = requireNonNull(dispatchProcessor);
        this.blockRecordManager = requireNonNull(blockRecordManager);
        this.blockStreamManager = requireNonNull(blockStreamManager);
        this.cacheWarmer = requireNonNull(cacheWarmer);
        this.opWorkflowMetrics = requireNonNull(opWorkflowMetrics);
        this.throttleServiceManager = requireNonNull(throttleServiceManager);
        this.initTrigger = requireNonNull(initTrigger);
        this.hollowAccountCompletions = requireNonNull(hollowAccountCompletions);
        this.systemTransactions = requireNonNull(systemTransactions);
        this.stakeInfoHelper = requireNonNull(stakeInfoHelper);
        this.clprEndpointManifestReconciler = requireNonNull(clprEndpointManifestReconciler);
        this.clprMaintenanceTransactions = new ClprMaintenanceTransactions(
                configProvider, blockStreamManager, systemTransactions, exchangeRateManager);
        this.recordCache = requireNonNull(recordCache);
        this.exchangeRateManager = requireNonNull(exchangeRateManager);
        this.stakePeriodManager = requireNonNull(stakePeriodManager);
        this.migrationStateChanges = new ArrayList<>(migrationStateChanges);
        this.parentTxnFactory = requireNonNull(parentTxnFactory);
        this.configProvider = requireNonNull(configProvider);
        this.boundaryStateChangeListener = requireNonNull(boundaryStateChangeListener);
        this.immediateStateChangeListener = requireNonNull(immediateStateChangeListener);
        this.scheduleService = requireNonNull(scheduleService);
        this.congestionMetrics = requireNonNull(congestionMetrics);
        this.quiescenceController = requireNonNull(quiescenceController);
        final var config = configProvider.getConfiguration();
        this.streamMode = config.getConfigData(BlockStreamConfig.class).streamMode();
        this.hintsService = requireNonNull(hintsService);
        this.historyService = requireNonNull(historyService);
        this.blockHashSigner = requireNonNull(blockHashSigner);
        this.currentPlatformStatus = requireNonNull(currentPlatformStatus);
        this.nodeRewardManager = requireNonNull(nodeRewardManager);
        this.systemEntitiesCreatedFlag = systemEntitiesCreatedFlag;
        this.blockBufferService = requireNonNull(blockBufferService);
        this.diskSpaceGate = requireNonNull(diskSpaceGate);
        this.apiProviders = requireNonNull(apiProviders);
        this.nodeFeeManager = requireNonNull(nodeFeeManager);
    }

    /**
     * Handles the next {@link Round}
     *
     * @param state the writable {@link State} that this round will work on
     * @param round the next {@link Round} that needs to be processed
     * @param stateSignatureTxnCallback A callback to be called when encountering a {@link StateSignatureTransaction}
     */
    public void handleRound(
            @NonNull final State state,
            @NonNull final Round round,
            @NonNull final Consumer<ScopedSystemTransaction<StateSignatureTransaction>> stateSignatureTxnCallback) {
        logStartRound(round);
        blockBufferService.ensureNewBlocksPermitted();
        diskSpaceGate.awaitFreeSpace();
        cacheWarmer.warm(state, round);
        final var firstEvent = round.getConsensusEvents().getFirst();
        if (streamMode != RECORDS) {
            blockStreamManager.startRound(round, state);
            blockStreamManager.writeItem(BlockItem.newBuilder()
                    .roundHeader(new RoundHeader(round.getRoundNum()))
                    .build());
            // "Pull forward" the first event header to respect conventions for the position of a SignedTransaction in
            // the block stream---we have many kinds of setup and scheduled work that happens by synthetic tx dispatch
            writeEventHeader(firstEvent);
            eventHeaderAlreadyWritten = true;
            if (!migrationStateChanges.isEmpty()) {
                final var startupConsTime =
                        systemTransactions.firstReservedSystemTimeFor(firstEvent.getConsensusTimestamp());
                migrationStateChanges.forEach(builder -> blockStreamManager.writeItem(BlockItem.newBuilder()
                        .stateChanges(builder.consensusTimestamp(asTimestamp(startupConsTime))
                                .build())
                        .build()));
                migrationStateChanges.clear();
            }
        }
        systemTransactions.resetNextDispatchNonce();
        recordCache.resetRoundReceipts();
        boolean transactionsDispatched = false;
        final boolean isGenesis = switch (streamMode) {
            case RECORDS -> blockRecordManager.consTimeOfLastHandledTxn().equals(EPOCH);
            case BLOCKS, BOTH -> blockStreamManager.pendingWork() == GENESIS_WORK;
        };
        if (isGenesis) {
            final var genesisEventTime = firstEvent.getConsensusTimestamp();
            logger.info("Doing genesis setup before {}", genesisEventTime);
            systemTransactions.doGenesisSetup(genesisEventTime, state, (states, entityStates, action) -> {
                if (states.contains(V0780ClprSchema.LEDGER_CONFIGURATION_STATE_ID)) {
                    // Stage the CLPR service's initialization so its writes have a transaction owner.
                    setUpClprSingletons(state, genesisEventTime, GENESIS_INITIALIZATION);
                } else {
                    doStreamingAllChanges(states, entityStates, action);
                }
            });
            transactionsDispatched = true;
            if (streamMode != RECORDS) {
                blockStreamManager.confirmPendingWorkFinished();
            }
            logger.info(SYSTEM_ENTITIES_CREATED_MSG);
            requireNonNull(systemEntitiesCreatedFlag).set(true);
        } else {
            try {
                systemTransactions.maybeSubmitStartupMigrationRootHashVote(state);
            } catch (Exception e) {
                logger.error("Failed to submit startup migration root-hash vote", e);
            }
        }

        // Maintenance also runs in empty rounds, before the first event's transaction window.
        try {
            reconcileClprEndpointManifest(state, round.getConsensusTimestamp(), firstEvent.getConsensusTimestamp());
        } catch (Exception e) {
            logger.error("Failed to reconcile CLPR endpoint manifest", e);
        }

        // Dispatch transplant updates for the nodes in override network (non-prod environments);
        // ensure we don't do this in the same round as externalizing migration state changes to
        // avoid complicated edge cases in setting consensus times for block items
        if (migrationStateChanges.isEmpty() && !checkedForTransplant) {
            boolean dispatchedTransplantUpdates = false;
            try {
                final var now =
                        streamMode == RECORDS ? round.getConsensusTimestamp() : firstEvent.getConsensusTimestamp();
                dispatchedTransplantUpdates =
                        systemTransactions.dispatchTransplantUpdates(state, now, round.getRoundNum());
                transactionsDispatched |= dispatchedTransplantUpdates;
            } catch (Exception e) {
                logger.error("Failed to dispatch transplant updates", e);
            } finally {
                checkedForTransplant = true;
                if (dispatchedTransplantUpdates) {
                    final var writableStates = state.getWritableStates(RosterService.NAME);
                    final var writableRosterStore = new WritableRosterStore(writableStates);
                    writableRosterStore.updateTransplantInProgress(false);
                    ((CommittableWritableStates) writableStates).commit();
                    logger.info("Transplant in progress is set to false in the roster store");
                }
            }
        }

        final var setLedgerIdContext = new AtomicReference<LedgerIdContext>(null);
        // If only producing a record stream, no reason to do any TSS work
        if (streamMode != RECORDS) {
            configureTssCallbacks(state, setLedgerIdContext);
            try {
                reconcileTssState(state, round.getConsensusTimestamp());
                resetTssReconcileFailureSuppression();
            } catch (Exception e) {
                logTssReconcileFailure(e);
            }
        }
        stakePeriodManager.setCurrentStakePeriodFor(round.getConsensusTimestamp());
        final var lastUsedConsTime = blockHashSigner.isReady()
                ? (streamMode == RECORDS
                        ? blockRecordManager.lastUsedConsensusTime()
                        : blockStreamManager.lastUsedConsensusTime())
                : null;
        // Each of these dispatches takes the next free slot after the last used consensus time, where a slot is
        // wide enough for the dispatch and a preceding NODE_STAKE_UPDATE if it triggers stake period side effects
        try {
            transactionsDispatched |= nodeFeeManager.distributeFees(
                    state,
                    roundStartDispatchTime(lastUsedConsTime, MAX_NANOS_PER_SYSTEM_DISPATCH, firstEvent),
                    systemTransactions);
        } catch (Exception e) {
            logger.error("{} Failed to pay node fees to nodes", ALERT_MESSAGE, e);
        }
        try {
            transactionsDispatched |= nodeRewardManager.maybeRewardActiveNodes(
                    state,
                    roundStartDispatchTime(lastUsedConsTime, 2L * MAX_NANOS_PER_SYSTEM_DISPATCH, firstEvent),
                    systemTransactions);
        } catch (Exception e) {
            logger.error("{} Failed to reward active nodes", ALERT_MESSAGE, e);
        }
        try {
            final int receiptEntriesBatchSize = configProvider
                    .getConfiguration()
                    .getConfigData(BlockStreamConfig.class)
                    .receiptEntriesBatchSize();
            transactionsDispatched |= handleEvents(state, round, receiptEntriesBatchSize, stateSignatureTxnCallback);
            if (setLedgerIdContext.get() != null) {
                try {
                    final var ctx = setLedgerIdContext.get();
                    logger.info("Externalizing ledger id {}", ctx.ledgerId().toHex());
                    // Re-read the last-used time, since handling this round's transactions has advanced it
                    // past the snapshot the earlier system transactions were dispatched from
                    final var ledgerIdConsTime = blockHashSigner.isReady()
                            ? blockStreamManager.lastUsedConsensusTime()
                            : round.getConsensusTimestamp();
                    systemTransactions.externalizeLedgerId(
                            state,
                            ledgerIdConsTime.plusNanos(MAX_NANOS_PER_SYSTEM_DISPATCH),
                            ctx.ledgerId(),
                            ctx.proofKeys(),
                            ctx.targetNodeWeights());
                    transactionsDispatched = true;
                } catch (Exception e) {
                    logger.error("{} Failed to externalize ledger id", ALERT_MESSAGE, e);
                }
            }

            // Inform the BlockRecordManager that the round is complete, so it can update running hashes in state
            // from results computed in background threads. The running hash has to be included in state, but we want
            // to synchronize with background threads as infrequently as possible; per round is the best we can do
            // from the perspective of the legacy record stream.
            if (transactionsDispatched && streamMode != BLOCKS) {
                blockRecordManager.endRound(state);
            }

            // Update the latest freeze round after everything is handled
            if (isFreezeRound(state, round)) {
                // If this is a freeze round, we need to update the freeze info state
                final var platformStateStore =
                        new WritablePlatformStateStore(state.getWritableStates(PlatformStateService.NAME));
                platformStateStore.setLatestFreezeRound(round.getRoundNum());
            }
        } finally {
            // Even if there is an exception somewhere, we need to commit the receipts of any handled transactions
            // to the state so these transactions cannot be replayed in future rounds
            recordCache.commitReceipts(
                    state, round.getConsensusTimestamp(), immediateStateChangeListener, blockStreamManager, streamMode);
        }
    }

    /**
     * Applies all effects of the events in the given round to the given state, writing stream items
     * that capture these effects in the process.
     *
     * @param state the state to apply the effects to
     * @param round the round to apply the effects of
     * @param receiptEntriesBatchSize The maximum number of receipts to accumulate in a batch before committing
     * @param stateSignatureTxnCallback A callback to be called when encountering a {@link StateSignatureTransaction}
     */
    private boolean handleEvents(
            @NonNull final State state,
            @NonNull final Round round,
            final int receiptEntriesBatchSize,
            @NonNull final Consumer<ScopedSystemTransaction<StateSignatureTransaction>> stateSignatureTxnCallback) {
        boolean transactionsDispatched = false;
        final var events = round.getConsensusEvents();
        for (int i = 0; i < events.size(); i++) {
            final ConsensusEvent event = events.get(i);
            final boolean isLastEvent = i == events.size() - 1;
            if (streamMode != RECORDS && !eventHeaderAlreadyWritten) {
                writeEventHeader(event);
            }
            eventHeaderAlreadyWritten = false;
            final var creator = networkInfo.nodeInfo(event.getCreatorId().id());
            final ShortCircuitCallback shortCircuitCallback = (stateSignatureTx, bytes) -> {
                if (stateSignatureTx != null) {
                    final var scopedTxn = new ScopedSystemTransaction<>(
                            event.getCreatorId(), event.getBirthRound(), stateSignatureTx);
                    stateSignatureTxnCallback.accept(scopedTxn);
                }
                if (streamMode != RECORDS) {
                    final var txnItem =
                            BlockItem.newBuilder().signedTransaction(bytes).build();
                    blockStreamManager.writeItem(txnItem);
                }
            };
            logStartEvent(event, creator);
            for (final ConsensusTransaction platformTxn : event.getTransactions()) {
                try {
                    transactionsDispatched |= handlePlatformTransaction(
                            state, creator, platformTxn, event.getEventCore().birthRound(), shortCircuitCallback);
                } catch (final Exception e) {
                    logger.fatal(
                            "Possibly CATASTROPHIC failure while running the handle workflow. "
                                    + "While this node may not die right away, it is in a bad way, most likely fatally.",
                            e);
                }
                // No-op if quiescence is disabled
                quiescenceController.inProgressBlockTransaction(platformTxn);
                // Clear tx metadata now that we won't use it again
                platformTxn.setMetadata(null);
            }
            if (!transactionsDispatched && isLastEvent) {
                // If there are no transactions in the round, use the round consensus time as exec time for scheduled
                // transactions
                transactionsDispatched = executeScheduledTransactions(state, round.getConsensusTimestamp(), creator);
            }
            recordCache.maybeCommitReceiptsBatch(
                    state,
                    round.getConsensusTimestamp(),
                    immediateStateChangeListener,
                    receiptEntriesBatchSize,
                    blockStreamManager,
                    streamMode);
            // If using just a record stream, we check for quiescence after every round instead of after every block;
            // since with streamMode=RECORDS, "blocks" (.rcd files) stop being created exactly when we want to quiesce
            // (when there are no user txs being created)
            if (streamMode == RECORDS) {
                ((BlockRecordManagerImpl) blockRecordManager).maybeQuiesce(state);
            }
        }
        // Update all throttle metrics once per round
        throttleServiceManager.updateAllMetrics();
        return transactionsDispatched;
    }

    /**
     * Writes an event header to the block stream. The event header contains:
     * 1. The event core data
     * 2. References to parent events (either as event descriptors or indices)
     * 3. A boolean, which if true, the middle bit of the event's signature is set.
     * <p>
     * The method first tracks the event hash in the block stream manager, then builds a list of parent
     * event references. For each parent event, it either:
     * - Uses the full event descriptor if the parent is not in the current block
     * - Uses an index reference if the parent is in the current block
     *
     * @param event the consensus event to write the header for
     */
    private void writeEventHeader(ConsensusEvent event) {
        blockStreamManager.trackEventHash(event.getHash());
        List<ParentEventReference> parents = new ArrayList<>();
        for (final EventDescriptorWrapper parent : event.getAllParents()) {
            Optional<Integer> parentHash = blockStreamManager.getEventIndex(parent.hash());
            if (parentHash.isEmpty()) {
                parents.add(ParentEventReference.newBuilder()
                        .eventDescriptor(parent.toPbj())
                        .build());
            } else {
                parents.add(ParentEventReference.newBuilder()
                        .index(parentHash.get())
                        .build());
            }
        }
        final var headerItem = BlockItem.newBuilder()
                .eventHeader(new EventHeader(event.getEventCore(), parents))
                .build();
        blockStreamManager.writeItem(headerItem);
    }

    /**
     * Handles a platform transaction. This method is responsible for creating a {@link ParentTxn} and
     * executing the workflow for the transaction. This produces a stream of records that are then passed to the
     * {@link BlockRecordManager} to be externalized.
     *
     * @param state the writable {@link State} that this transaction will work on
     * @param creator the {@link NodeInfo} of the creator of the transaction
     * @param txn the {@link ConsensusTransaction} to be handled
     * @param eventBirthRound the birth round of the event that this transaction belongs to
     * @param shortCircuitCallback A callback to be called when encountering any short-circuiting
     * transaction type
     * @return {@code true} if the transaction was a user transaction, {@code false} if a system transaction
     */
    private boolean handlePlatformTransaction(
            @NonNull final State state,
            @Nullable final NodeInfo creator,
            @NonNull final ConsensusTransaction txn,
            final long eventBirthRound,
            @NonNull final ShortCircuitCallback shortCircuitCallback) {
        final var handleStart = System.nanoTime();

        // Always use platform-assigned time for user transaction, c.f. https://hips.hedera.com/hip/hip-993
        final var consensusNow = txn.getConsensusTimestamp();
        var type = ORDINARY_TRANSACTION;
        stakePeriodManager.setCurrentStakePeriodFor(consensusNow);
        boolean startsNewRecordFile = false;
        if (streamMode != BLOCKS) {
            startsNewRecordFile = blockRecordManager.willOpenNewBlock(consensusNow, state);
            if (streamMode == RECORDS && startsNewRecordFile) {
                type = typeOfBoundary(state);
            }
        }
        if (streamMode != RECORDS) {
            type = switch (blockStreamManager.pendingWork()) {
                case POST_UPGRADE_WORK -> POST_UPGRADE_TRANSACTION;
                default -> ORDINARY_TRANSACTION;
            };
        }
        if (type == POST_UPGRADE_TRANSACTION) {
            logger.info("Doing post-upgrade setup @ {}", consensusNow);
            try {
                systemTransactions.doPostUpgradeSetup(consensusNow, state);
            } catch (Exception e) {
                // Leave the post-upgrade work pending for a later transaction, but still handle this one
                logger.error("{} Failed to do post-upgrade setup @ {}", ALERT_MESSAGE, consensusNow, e);
                type = ORDINARY_TRANSACTION;
            }
        }
        if (type == POST_UPGRADE_TRANSACTION) {
            try {
                setUpClprSingletons(state, consensusNow, UPGRADE_INITIALIZATION);
            } catch (Exception e) {
                logger.error("Failed to set up CLPR singletons on upgrade", e);
            }
            // Node add/delete is adopted at the upgrade boundary. Self-publication handles cert/port/IP
            // and added nodes (they re-publish on restart), but a removed node cannot self-report — so
            // rebuild/prune the CLPR endpoint manifest against the new roster here.
            try {
                pruneClprEndpointManifestOnUpgrade(state, consensusNow);
            } catch (Exception e) {
                logger.error("Failed to prune CLPR endpoint manifest on upgrade", e);
            }
            if (streamMode != RECORDS) {
                blockStreamManager.confirmPendingWorkFinished();
            }
            // Since we track node stake metadata separately from the future address book (FAB),
            // we need to update that stake metadata from any node additions or deletions that
            // just took effect; it would be nice to unify the FAB and stake metadata in the future.
            final var writableTokenStates = state.getWritableStates(TokenService.NAME);
            final var writableEntityIdStates = state.getWritableStates(EntityIdService.NAME);
            doStreamingOnlyKvChanges(
                    writableTokenStates,
                    writableEntityIdStates,
                    () -> stakeInfoHelper.adjustPostUpgradeStakes(
                            networkInfo,
                            configProvider.getConfiguration(),
                            new WritableStakingInfoStore(
                                    writableTokenStates, new WritableEntityIdStoreImpl(writableEntityIdStates)),
                            new WritableNetworkStakingRewardsStore(writableTokenStates)));
            final var writableNodeStates = state.getWritableStates(AddressBookService.NAME);
            final var entityIdStore = new WritableEntityIdStoreImpl(writableEntityIdStates);
            final var nodeStore = new WritableNodeStore(writableNodeStates, entityIdStore);
            doStreamingOnlyKvChanges(writableNodeStates, writableEntityIdStates, () -> {
                final var nextNodeId = entityIdStore.peekAtNextNodeId();
                for (int i = 0; i < nextNodeId; i++) {
                    final var node = nodeStore.get(i);
                    if (node != null && node.deleted() && !networkInfo.containsNode(node.nodeId())) {
                        nodeStore.remove(node.nodeId());
                        logger.info("Node {} was removed from state", node.nodeId());
                    }
                }
            });
            // Drop the retired legacy fee schedule file from networks created before it was retired
            final var writableFileStates = state.getWritableStates(FileService.NAME);
            doStreamingOnlyKvChanges(
                    writableFileStates,
                    writableEntityIdStates,
                    () -> RetiredFeeScheduleFileMigration.removeIfPresent(
                            writableFileStates, entityIdStore, configProvider.getConfiguration()));
            if (streamMode == RECORDS) {
                // Only update this if we are relying on RecordManager state for post-upgrade processing
                blockRecordManager.markMigrationRecordsStreamed();
            }
        }

        // IMPORTANT - this has the side effect of ensuring the tx's metadata is a PreHandleResult
        final var topLevelTxn =
                parentTxnFactory.createTopLevelTxn(state, creator, txn, consensusNow, shortCircuitCallback);
        if (topLevelTxn == null) {
            return false;
        }
        final var functionality = topLevelTxn.functionality();
        final boolean isNodeSubmittedTransaction = functionality == HederaFunctionality.HINTS_PARTIAL_SIGNATURE
                || functionality == HederaFunctionality.MIGRATION_ROOT_HASH_VOTE;
        if (streamMode != BLOCKS && startsNewRecordFile && !isNodeSubmittedTransaction) {
            blockRecordManager.startUserTransaction(consensusNow, state);
        }

        final var handleOutput = executeSubmittedParent(topLevelTxn, eventBirthRound, state);
        if (streamMode != BLOCKS && !isNodeSubmittedTransaction) {
            final var records = handleOutput.recordSourceOrThrow().precomputedRecords();
            blockRecordManager.endUserTransaction(records.stream(), state);
        }
        if (streamMode != RECORDS) {
            blockStreamManager.writeSavepointItems(
                    handleOutput.blockRecordSourceOrThrow().blockItems(), handleOutput.lastAssignedConsensusTime());
        } else if (handleOutput.lastAssignedConsensusTime().isAfter(consensusNow)) {
            blockRecordManager.setLastUsedConsensusTime(handleOutput.lastAssignedConsensusTime(), state);
        }

        opWorkflowMetrics.updateDuration(topLevelTxn.functionality(), (int) (System.nanoTime() - handleStart));
        congestionMetrics.updateMultiplier(topLevelTxn.txnInfo(), topLevelTxn.readableStoreFactory());

        if (!isNodeSubmittedTransaction) {
            executeScheduledTransactions(state, topLevelTxn.consensusNow(), topLevelTxn.creatorInfo());
        }

        return true;
    }

    /**
     * Executes all scheduled transactions that are due to expire in the interval
     * {@code [lastIntervalProcessTime, consensusNow]} and returns whether any were executed.
     *
     * @param state the state to execute scheduled transactions from
     * @param consensusNow the current consensus time
     * @param proximalCreatorInfo the node info of the "closest" event creator
     * @return whether any scheduled transactions were executed
     */
    private boolean executeScheduledTransactions(
            @NonNull final State state,
            @NonNull final Instant consensusNow,
            @Nullable final NodeInfo proximalCreatorInfo) {
        if (proximalCreatorInfo == null) {
            return false;
        }
        var executionStart = streamMode == RECORDS
                ? blockRecordManager.lastIntervalProcessTime()
                : blockStreamManager.lastIntervalProcessTime();
        if (executionStart.equals(EPOCH)) {
            executionStart = consensusNow;
        }
        try {
            // We execute as many schedules expiring in [lastIntervalProcessTime, consensusNow]
            // as there are available consensus times and execution slots (ordinarily there will
            // be more than enough of both, but we must be prepared for the edge cases)
            return executeAsManyScheduled(state, executionStart, consensusNow, proximalCreatorInfo);
        } catch (Exception e) {
            logger.error(
                    "{} - unhandled exception while executing schedules between [{}, {}]",
                    ALERT_MESSAGE,
                    executionStart,
                    consensusNow,
                    e);
            // This should never happen, but if it does, we skip over everything in the interval to
            // avoid being stuck in a crash loop here
            if (streamMode != RECORDS) {
                blockStreamManager.setLastIntervalProcessTime(consensusNow);
            } else {
                blockRecordManager.setLastIntervalProcessTime(consensusNow, state);
            }
            return false;
        }
    }

    /**
     * Executes as many transactions scheduled to expire in the interval {@code [executionStart, consensusNow]} as
     * possible from the given state, given some context of the triggering user transaction.
     * <p>
     * As a side effect on the workflow internal state, updates the {@link BlockStreamManager}'s last interval process
     * time to the latest time known to have been processed; and the {@link #lastExecutedSecond} value to the last
     * second of the interval for which all scheduled transactions were executed.
     * <p>
     * Due schedules are still processed after {@link BlockStreamManager#hasReachedMaxBlockSize()} is {@code true}
     * in {@code StreamMode.BLOCKS}, but only those with a throttle-exempt payer execute; the rest are rejected with
     * {@code THROTTLED_AT_CONSENSUS} and normal consensus throttle fees. Either way the schedule is consumed, and its
     * output is written to the block.
     *
     * @param state the state to execute scheduled transactions from
     * @param executionStart the start of the interval to execute transactions in
     * @param consensusNow the consensus time at which the user transaction triggering this execution was processed
     * @param creatorInfo the node info of the user transaction creator
     * @return whether any scheduled transactions were executed
     */
    private boolean executeAsManyScheduled(
            @NonNull final State state,
            @NonNull final Instant executionStart,
            @NonNull final Instant consensusNow,
            @NonNull final NodeInfo creatorInfo) {
        boolean transactionsDispatched = false;
        // Non-final right endpoint of the execution interval, in case we cannot do all the scheduled work
        var executionEnd = consensusNow;
        // We only construct an Iterator<ExecutableTxn> if this is not genesis, and we haven't already
        // created and exhausted iterators through the last second in the interval
        if (executionEnd.getEpochSecond() > lastExecutedSecond) {
            final var config = configProvider.getConfiguration();
            final var schedulingConfig = config.getConfigData(SchedulingConfig.class);
            final var consensusConfig = config.getConfigData(ConsensusConfig.class);
            // We must ensure that even if the last scheduled execution time is followed by the maximum
            // number of child transactions, the last child's assigned time will be strictly before the
            // first of the next consensus time's possible preceding children
            final var lastUsableTime = consensusNow.plusNanos(schedulingConfig.consTimeSeparationNanos()
                    - (consensusConfig.handleMaxFollowingRecords() + txnOffsetNanos));
            // The first possible time for the next execution is strictly after the last execution time
            // consumed for the triggering user transaction; plus the maximum number of preceding children
            var lastTime = streamMode == RECORDS
                    ? blockRecordManager.lastUsedConsensusTime()
                    : blockStreamManager.lastUsedConsensusTime();
            // If there were no user transactions preceding this scan for scheduled transactions,
            // then advance to the current consensus time so execution times don't look earlier
            // than scheduled times
            if (consensusNow.isAfter(lastTime)) {
                lastTime = consensusNow;
            }
            var nextTime = lastTime.plusNanos(txnOffsetNanos);
            final var entityIdWritableStates = state.getWritableStates(EntityIdService.NAME);
            final var writableEntityIdStore = new WritableEntityIdStoreImpl(entityIdWritableStates);
            // Now we construct the iterator and start executing transactions in the longest permitted
            // interval; this is constrained by `scheduling.maxExpirySecsToCheckPerUserTxn` so that in
            // test environments where we restart from a state with last consensus time T and begin
            // submitting txs again at wall clock time N, handle() doesn't block so painfully long
            // looking for expired schedules in [T, N] that the network goes into CHECKING
            final int maxSecsToCheck = schedulingConfig.maxExpirySecsToCheckPerUserTxn();
            final long lastCheckableSecond = executionStart.getEpochSecond() + maxSecsToCheck - 1;
            final var iteratorEnd = lastCheckableSecond >= consensusNow.getEpochSecond()
                    ? consensusNow
                    : executionStart.plusSeconds(maxSecsToCheck);
            final var iter = scheduleService.executableTxns(
                    executionStart,
                    iteratorEnd,
                    StoreFactoryImpl.from(
                            state, ScheduleService.NAME, config, writableEntityIdStore, apiProviders, nodeFeeManager));

            final var writableStates = state.getWritableStates(ScheduleService.NAME);
            // Configuration sets a maximum number of execution slots per user transaction
            int n = schedulingConfig.maxExecutionsPerUserTxn();
            boolean anyTaken = false;
            while (iter.hasNext() && !nextTime.isAfter(lastUsableTime) && n > 0) {
                final var executableTxn = iter.next();
                if (schedulingConfig.longTermEnabled()) {
                    stakePeriodManager.setCurrentStakePeriodFor(nextTime);
                    if (streamMode != BLOCKS) {
                        blockRecordManager.startUserTransaction(nextTime, state);
                    }
                    final var handleOutput = executeScheduled(state, nextTime, creatorInfo, executableTxn);
                    transactionsDispatched = true;
                    if (streamMode != RECORDS) {
                        blockStreamManager.writeSavepointItems(
                                handleOutput.blockRecordSourceOrThrow().blockItems(),
                                handleOutput.lastAssignedConsensusTime());
                    } else if (handleOutput.lastAssignedConsensusTime().isAfter(consensusNow)) {
                        blockRecordManager.setLastUsedConsensusTime(handleOutput.lastAssignedConsensusTime(), state);
                    }
                    if (streamMode != BLOCKS) {
                        final var records = handleOutput.recordSourceOrThrow().precomputedRecords();
                        blockRecordManager.endUserTransaction(records.stream(), state);
                    }
                }
                executionEnd = executableTxn.nbf();
                anyTaken = true;
                doStreamingOnlyKvChanges(writableStates, entityIdWritableStates, iter::remove);
                lastTime = streamMode == RECORDS
                        ? blockRecordManager.lastUsedConsensusTime()
                        : blockStreamManager.lastUsedConsensusTime();
                nextTime = lastTime.plusNanos(txnOffsetNanos);
                n--;
            }
            // The purgeUntilNext() iterator extension purges any schedules with wait_until_expiry=false
            // that expire after the last schedule returned from next(), until either the next executable
            // schedule or the iterator boundary is reached
            doStreamingOnlyKvChanges(writableStates, entityIdWritableStates, iter::purgeUntilNext);
            // If the iterator is not exhausted, we can only mark the second _before_ the last-executed NBF time
            // as complete; if it is exhausted, we mark the rightmost second of the interval as complete
            if (iter.hasNext()) {
                if (anyTaken) {
                    lastExecutedSecond = executionEnd.getEpochSecond() - 1;
                } else {
                    // No consensus time was left for even the first due schedule (as after a ClprSubmitBundle
                    // with many following records), so nothing in the interval is done; keep the interval start
                    // and last executed second, so the next user transaction scans the interval again
                    executionEnd = executionStart;
                }
            } else {
                // We exhausted the iterator, so jump back to the interval right endpoint
                // no matter the last executed transaction
                executionEnd = iteratorEnd;
                lastExecutedSecond = executionEnd.getEpochSecond();
            }
        }
        // Update our last-processed time with where we ended
        if (streamMode != RECORDS) {
            blockStreamManager.setLastIntervalProcessTime(executionEnd);
        } else {
            blockRecordManager.setLastIntervalProcessTime(executionEnd, state);
        }
        return transactionsDispatched;
    }

    /**
     * Type inference helper to compute the base builder for a {@link ParentTxn} derived from a
     * {@link ExecutableTxn}.
     *
     * @param <T> the type of the stream builder
     * @param executableTxn the executable transaction to compute the base builder for
     * @param parentTxn the user transaction derived from the executable transaction
     * @return the base builder for the user transaction
     */
    private <T extends StreamBuilder> T baseBuilderFor(
            @NonNull final ExecutableTxn<T> executableTxn, @NonNull final ParentTxn parentTxn) {
        return parentTxn.initBaseBuilder(
                exchangeRateManager.exchangeRates(), executableTxn.builderType(), executableTxn.builderSpec());
    }

    /**
     * Returns whether this transaction may still execute after the block budget is full; that is, whether it supports
     * a network protocol that must keep progressing, or otherwise has a throttle-exempt payer.
     */
    private boolean isExecutionBudgetExempt(@NonNull final ParentTxn parentTxn) {
        return switch (parentTxn.functionality()) {
            case HINTS_PARTIAL_SIGNATURE,
                    MIGRATION_ROOT_HASH_VOTE,
                    HINTS_KEY_PUBLICATION,
                    HINTS_PREPROCESSING_VOTE,
                    CRS_PUBLICATION,
                    HISTORY_PROOF_KEY_PUBLICATION,
                    HISTORY_ASSEMBLY_SIGNATURE,
                    HISTORY_PROOF_VOTE,
                    CLPR_ENDPOINT_PUBLICATION -> true;
            // Nodes relay bundles with their own throttle-exempt accounts, but bundles can dispatch application
            // contract calls; and a rejected bundle is safely re-synced from channel state in a later block
            case CLPR_SUBMIT_BUNDLE -> false;
            default -> throttleExempt(parentTxn.txnInfo().payerID(), configProvider.getConfiguration());
        };
    }

    /**
     * Returns whether the given due schedule must be rejected with {@code THROTTLED_AT_CONSENSUS} instead of executed,
     * because the {@code StreamMode.BLOCKS} block execution budget is spent and the schedule's payer is not in
     * {@code 1..accounts.lastThrottleExempt}.
     * <p>
     * This applies only to schedules executed at expiry ({@code wait_for_expiry=true}). A schedule with {@code
     * wait_for_expiry=false} executes as a child of the {@code ScheduleCreate} or {@code ScheduleSign} that supplies
     * its last required signature, so it inherits that transaction's budget decision from
     * {@link #isExecutionBudgetExempt(ParentTxn)} (the submitter's exemption, not the schedule payer's). In a full
     * block, a {@code ScheduleSign} from an exempt account can therefore still execute a schedule whose payer is not
     * exempt; a {@code ScheduleSign} from a non-exempt account is rejected without consuming the schedule.
     */
    private boolean isRejectedForBlockBudget(@NonNull final ExecutableTxn<? extends StreamBuilder> executableTxn) {
        return streamMode == BLOCKS
                && blockStreamManager.hasReachedMaxBlockSize()
                && !throttleExempt(executableTxn.payerId(), configProvider.getConfiguration());
    }

    /**
     * Executes the user transaction and returns the output that should be externalized in the
     * block stream. (And if still producing records, the precomputed records.)
     * <p>
     * Never throws an exception without a fundamental breakdown of the system invariants. If
     * there is an internal error when executing the transaction, returns stream output of
     * just the transaction with a {@link ResponseCodeEnum#FAIL_INVALID} transaction result,
     * and no other side effects.
     *
     * @param parentTxn the user transaction to execute
     * @param state the state to commit any direct changes against
     * @param eventBirthRound the round in which the event was born
     * @return the stream output from executing the transaction
     */
    private HandleOutput executeSubmittedParent(
            @NonNull final ParentTxn parentTxn, final long eventBirthRound, @NonNull final State state) {
        try {
            final var platformStateStore =
                    new ReadablePlatformStateStore(state.getReadableStates(PlatformStateService.NAME));
            // Non-exempt block-full submissions follow normal consensus throttle fee charging.
            final boolean blockFull = streamMode == BLOCKS
                    && blockStreamManager.hasReachedMaxBlockSize()
                    && !isExecutionBudgetExempt(parentTxn);
            if (this.initTrigger != EVENT_STREAM_RECOVERY
                    && eventBirthRound <= platformStateStore.getLatestFreezeRound()) {
                if (streamMode != RECORDS) {
                    blockStreamManager.setLastTopLevelTime(parentTxn.consensusNow());
                }
                if (streamMode != BLOCKS) {
                    blockRecordManager.setLastTopLevelTime(parentTxn.consensusNow(), parentTxn.state());
                }
                initializeBuilderInfo(parentTxn.baseBuilder(), parentTxn.txnInfo(), exchangeRateManager.exchangeRates())
                        .status(BUSY);
                // Flushes the BUSY builder to the stream, no other side effects
                parentTxn.stack().commitTransaction(parentTxn.baseBuilder());
            } else {
                final var dispatch = parentTxnFactory.createDispatch(parentTxn, exchangeRateManager.exchangeRates());
                if (parentTxn.functionality() != HederaFunctionality.HINTS_PARTIAL_SIGNATURE
                        && parentTxn.functionality() != HederaFunctionality.MIGRATION_ROOT_HASH_VOTE) {
                    stakePeriodChanges.advanceTimeTo(parentTxn, true);
                }
                logPreDispatch(parentTxn);
                final var hollowAccountCompletionsDetails =
                        hollowAccountCompletions.completeHollowAccounts(parentTxn, dispatch);
                // In case a TSS callback needs access to the current dispatch's savepoint stack
                this.inFlightDispatch = dispatch;
                if (blockFull) {
                    dispatchProcessor.processDispatch(dispatch, hollowAccountCompletionsDetails, true);
                } else {
                    dispatchProcessor.processDispatch(dispatch, hollowAccountCompletionsDetails);
                }
                updateWorkflowMetrics(parentTxn);
            }
            final var blockNumber = currentBlockNumber();
            final var handleOutput = parentTxn
                    .stack()
                    .buildHandleOutput(parentTxn.consensusNow(), exchangeRateManager.exchangeRates(), blockNumber);
            if (streamMode == BLOCKS) {
                blockStreamManager.recordSubmittedTransaction(
                        handleOutput.blockRecordSourceOrThrow().blockItems(),
                        blockFull && parentTxn.baseBuilder().status() == THROTTLED_AT_CONSENSUS);
            }
            recordCache.addRecordSource(
                    parentTxn.creatorInfo().nodeId(),
                    parentTxn.txnInfo().transactionID(),
                    parentTxn.preHandleResult().dueDiligenceFailure(),
                    handleOutput.preferredRecordSource());
            return handleOutput;
        } catch (Exception e) {
            logger.error("{} - exception thrown while handling user transaction", ALERT_MESSAGE, e);
            resyncAfterAbandonedTransaction(state);
            return HandleOutput.failInvalidStreamItems(
                    parentTxn, exchangeRateManager.exchangeRates(), streamMode, recordCache);
        } finally {
            this.inFlightDispatch = null;
        }
    }

    /**
     * Executes the scheduled transaction against the given state at the given time and returns
     * the output that should be externalized in the block stream. (And if still producing records,
     * the precomputed records.)
     * <p>
     * Never throws an exception without a fundamental breakdown of the system invariants. If
     * there is an internal error when executing the transaction, returns stream output of just the
     * scheduled transaction with a {@link ResponseCodeEnum#FAIL_INVALID} transaction result, and
     * no other side effects.
     *
     * @param state the state to execute the transaction against
     * @param consensusNow the time to execute the transaction at
     * @return the stream output from executing the transaction
     */
    private HandleOutput executeScheduled(
            @NonNull final State state,
            @NonNull final Instant consensusNow,
            @NonNull final NodeInfo creatorInfo,
            @NonNull final ExecutableTxn<? extends StreamBuilder> executableTxn) {
        final var scheduledTxn = parentTxnFactory.createSystemTxn(
                state, creatorInfo, consensusNow, ORDINARY_TRANSACTION, executableTxn.payerId(), executableTxn.body());
        // Everything that can fail for this one scheduled transaction stays inside the try, so that a failure
        // (e.g. in its fee calculation) is externalized as FAIL_INVALID for it alone instead of escaping to the
        // interval loop and skipping every other schedule due in the same interval
        try {
            final var baseBuilder = baseBuilderFor(executableTxn, scheduledTxn);
            final var dispatch =
                    parentTxnFactory.createDispatch(scheduledTxn, baseBuilder, executableTxn.keyVerifier(), SCHEDULED);
            stakePeriodChanges.advanceTimeTo(scheduledTxn, true);
            // Once the block is full, a due schedule whose payer is not throttle-exempt is rejected just like a
            // submitted transaction; it is still consumed, so a later block never retries it
            final boolean blockFull = isRejectedForBlockBudget(executableTxn);
            if (blockFull) {
                dispatchProcessor.processDispatch(dispatch, null, true);
            } else {
                dispatchProcessor.processDispatch(dispatch);
            }
            final var blockNumber = currentBlockNumber();
            final var handleOutput = scheduledTxn
                    .stack()
                    .buildHandleOutput(scheduledTxn.consensusNow(), exchangeRateManager.exchangeRates(), blockNumber);
            if (streamMode == BLOCKS) {
                blockStreamManager.recordScheduledTransaction(
                        handleOutput.blockRecordSourceOrThrow().blockItems(),
                        blockFull && baseBuilder.status() == THROTTLED_AT_CONSENSUS);
            }
            recordCache.addRecordSource(
                    scheduledTxn.creatorInfo().nodeId(),
                    scheduledTxn.txnInfo().transactionID(),
                    DueDiligenceFailure.NO,
                    handleOutput.preferredRecordSource());
            return handleOutput;
        } catch (final Exception e) {
            logger.error("{} - exception thrown while handling scheduled transaction", ALERT_MESSAGE, e);
            resyncAfterAbandonedTransaction(state);
            return HandleOutput.failInvalidStreamItems(
                    scheduledTxn, exchangeRateManager.exchangeRates(), streamMode, recordCache);
        }
    }

    /**
     * Re-derives the in-memory facilities after an abandoned transaction, without letting a failure to do so escape:
     * the caller must still externalize the {@code FAIL_INVALID} output for the abandoned transaction.
     *
     * @param state the state that remains after the abandoned transaction
     */
    private void resyncAfterAbandonedTransaction(@NonNull final State state) {
        try {
            dispatchProcessor.resyncAfterAbandonedTransaction(state);
        } catch (final Exception e) {
            logger.error("{} - exception thrown while resyncing after an abandoned transaction", ALERT_MESSAGE, e);
        }
    }

    /**
     * Helper method to get the current block number only when the block stream owns receipt block numbers.
     *
     * @return the current block number, or null outside {@link StreamMode#BLOCKS}
     */
    private @Nullable Long currentBlockNumber() {
        return streamMode == BLOCKS ? blockStreamManager.blockNo() : null;
    }

    /**
     * Commits an action with side effects while capturing all state changes and writing them to the
     * block stream.
     * @param writableStates the writable states to commit the action to
     * @param entityIdWritableStates if not null, the writable states for the entity ID service
     * @param action the action to commit
     */
    private void doStreamingAllChanges(
            @NonNull final WritableStates writableStates,
            @Nullable final WritableStates entityIdWritableStates,
            @NonNull final Runnable action) {
        doStreamingChangesInternal(writableStates, entityIdWritableStates, action, true);
    }

    /**
     * Commits an action with side effects while capturing only its key/value state changes and writing them to the
     * block stream.
     * @param writableStates the writable states to commit the action to
     * @param entityIdWritableStates if not null, the writable states for the entity ID service
     * @param action the action to commit
     */
    private void doStreamingOnlyKvChanges(
            @NonNull final WritableStates writableStates,
            @Nullable final WritableStates entityIdWritableStates,
            @NonNull final Runnable action) {
        doStreamingChangesInternal(writableStates, entityIdWritableStates, action, false);
    }

    /**
     * Commits an action with side effects while capturing its key/value state changes and writing them to the
     * block stream.
     *
     * @param writableStates the writable states to commit the action to
     * @param entityIdWritableStates if not null, the writable states for the entity ID service
     * @param action the action to commit
     * @param includeSingletons whether to include singleton changes
     */
    private void doStreamingChangesInternal(
            @NonNull final WritableStates writableStates,
            @Nullable final WritableStates entityIdWritableStates,
            @NonNull final Runnable action,
            final boolean includeSingletons) {
        if (streamMode != RECORDS) {
            immediateStateChangeListener.resetKvStateChanges(null);
            immediateStateChangeListener.resetSingletonStateChanges();
        }
        action.run();
        if (writableStates instanceof CommittableWritableStates committableWritableStates) {
            committableWritableStates.commit();
        }
        if (entityIdWritableStates != null) {
            ((CommittableWritableStates) entityIdWritableStates).commit();
        }
        if (streamMode != RECORDS) {
            final var kvStateChanges = new ArrayList<>(immediateStateChangeListener.getKvStateChanges());
            kvStateChanges.addAll(immediateStateChangeListener.getSingletonStateChanges());
            if (!kvStateChanges.isEmpty()) {
                blockStreamManager.writeItem((now) -> BlockItem.newBuilder()
                        .stateChanges(new StateChanges(now, new ArrayList<>(kvStateChanges)))
                        .build());
            }
            if (includeSingletons) {
                // Flush every singleton change not yet externalized in this block, not just the action's own: a
                // singleton first written earlier in the block must be inserted before any key the action adds
                // when the stream is replayed. Reset only after streaming, so the block's closing flush neither
                // drops nor repeats these changes.
                final var singletonChanges = boundaryStateChangeListener.allStateChanges();
                if (!singletonChanges.isEmpty()) {
                    blockStreamManager.writeItem((now) -> BlockItem.newBuilder()
                            .stateChanges(new StateChanges(now, new ArrayList<>(singletonChanges)))
                            .build());
                }
                boundaryStateChangeListener.reset();
            }
        }
    }

    /**
     * Updates the metrics for the handle workflow.
     */
    private void updateWorkflowMetrics(@NonNull final ParentTxn parentTxn) {
        if (parentTxn.consensusNow().getEpochSecond() > lastMetricUpdateSecond) {
            opWorkflowMetrics.switchConsensusSecond();
            lastMetricUpdateSecond = parentTxn.consensusNow().getEpochSecond();
        }
    }

    /**
     * Initializes the base builder of the given user transaction initialized with its transaction information. The
     * record builder is initialized with the {@link SignedTransaction}, its original serialization, its transaction
     * id, and memo; as well as the exchange rate.
     *
     * @param builder the base builder
     * @param txnInfo the transaction information
     * @param exchangeRateSet the active exchange rate set
     * @return the initialized base builder
     */
    public static StreamBuilder initializeBuilderInfo(
            @NonNull final StreamBuilder builder,
            @NonNull final TransactionInfo txnInfo,
            @NonNull final ExchangeRateSet exchangeRateSet) {
        return builder.signedTx(txnInfo.signedTx())
                .functionality(txnInfo.functionality())
                .serializedSignedTx(txnInfo.serializedSignedTx())
                .transactionID(txnInfo.txBody().transactionIDOrThrow())
                .exchangeRate(exchangeRateSet)
                .memo(txnInfo.txBody().memo());
    }

    /**
     * Configure the TSS callbacks for the given state.
     *
     * @param state the latest state
     * @param setLedgerIdContext the flag to set the ledger id
     */
    private void configureTssCallbacks(
            @NonNull final State state, @NonNull final AtomicReference<LedgerIdContext> setLedgerIdContext) {
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        if (tssConfig.hintsEnabled()) {
            if (!HintsGenerationWeights.requiresHistory(tssConfig)) {
                hintsService.onFinishedConstruction((hintsStore, construction, context) -> {
                    if (hintsStore.getActiveConstruction().constructionId() == construction.constructionId()) {
                        hintsService.setActiveConstruction(construction, hintsStore.getCrsStateFor(construction));
                    } else if (!tssConfig.historyEnabled()) {
                        final var rosters = new ReadableRosterStoreImpl(state.getReadableStates(RosterService.NAME));
                        if (rosters.candidateIsWeightRotation()) {
                            hintsService.handoff(
                                    hintsStore,
                                    requireNonNull(rosters.getActiveRoster()),
                                    requireNonNull(rosters.getCandidateRoster()),
                                    requireNonNull(rosters.getCandidateRosterHash()));
                        }
                    }
                });
            } else {
                // A compatibility callback captures its earlier policy; discard it when strict mode takes over.
                hintsService.onFinishedConstruction(null);
            }

            if (tssConfig.historyEnabled()) {
                historyService.onFinishedConstruction((historyStore, construction, targetNodeWeights) -> {
                    final var rosterStore = new ReadableRosterStoreImpl(state.getReadableStates(RosterService.NAME));
                    final var activeConstruction = historyStore.getActiveConstruction();
                    if (activeConstruction.constructionId() == construction.constructionId()) {
                        // We just finished the genesis proof, so we use it immediately
                        final var proof = construction.targetProofOrThrow();
                        historyService.setLatestHistoryProof(proof);
                        // And set the ledger id if needed
                        if (historyStore.getLedgerId() == null) {
                            final var ledgerId = historyService.ledgerIdOf(proof);
                            historyStore.setLedgerId(ledgerId);
                            logger.info("Set ledger id to '{}'", ledgerId);
                            // Record its context for later externalization
                            setLedgerIdContext.set(
                                    new LedgerIdContext(ledgerId, proof.targetProofKeys(), targetNodeWeights));
                        }
                        return;
                    }
                    // A fresh genesis proof grounds a new chain of trust for the roster the network already has,
                    // and replaces the active proof as soon as it is finished
                    final boolean isFreshGenesis = groundsChainOfTrust(construction);
                    if (isFreshGenesis || rosterStore.candidateIsWeightRotation()) {
                        final var activeRoster = requireNonNull(rosterStore.getActiveRoster());
                        final var candidateRoster = rosterStore.getCandidateRoster();
                        final var candidateRosterHash =
                                isFreshGenesis ? null : requireNonNull(rosterStore.getCandidateRosterHash());
                        if (!isFreshGenesis) {
                            final var stack = requireNonNull(inFlightDispatch).stack();
                            final var writableHintsStates = stack.getWritableStates(HintsService.NAME);
                            final var writableEntityStates = stack.getWritableStates(EntityIdService.NAME);
                            final var entityCounters = new WritableEntityIdStoreImpl(writableEntityStates);
                            final var hintsStore = new WritableHintsStoreImpl(writableHintsStates, entityCounters);
                            TssHandoffCoordinator.tryJointHandoff(
                                    historyStore,
                                    hintsStore,
                                    historyService,
                                    hintsService,
                                    activeRoster,
                                    requireNonNull(candidateRoster),
                                    requireNonNull(candidateRosterHash),
                                    requireNonNull(inFlightDispatch).consensusNow());
                        } else if (historyStore.handoff(
                                activeRoster,
                                // A fresh genesis handoff keeps the active roster, so a pending candidate
                                // roster must not remove the proof keys of the nodes it drops
                                null,
                                candidateRosterHash,
                                null)) {
                            // Make sure we include the latest chain-of-trust proof in following block proofs
                            historyService.setLatestHistoryProof(construction.targetProofOrThrow());
                            // The ledger id is that of the history a genesis proof grounds its chain of
                            // trust in; it must be in state before any proof extending the chain is voted on
                            final var proof = construction.targetProofOrThrow();
                            final var newLedgerId = historyService.ledgerIdOf(proof);
                            if (!newLedgerId.equals(historyStore.getLedgerId())) {
                                logger.info("Re-anchored chain of trust, ledger id is now '{}'", newLedgerId);
                                historyStore.setLedgerId(newLedgerId);
                            }
                            // Republish even when the ledger id is unchanged, since the publication also
                            // carries the proof keys the new chain of trust uses
                            setLedgerIdContext.set(new LedgerIdContext(
                                    requireNonNull(historyStore.getLedgerId()),
                                    proof.targetProofKeys(),
                                    targetNodeWeights));
                        }
                    }
                });
            }
        }
    }

    /**
     * Drive the CLPR endpoint-manifest reconciler for one round. No-op when CLPR is disabled or
     * when the active roster is unavailable.
     */
    private void reconcileClprEndpointManifest(
            @NonNull final State state, @NonNull final Instant now, @NonNull final Instant before) {
        final var maybeCtx = clprManifestContextIfEnabled(state);
        if (maybeCtx.isEmpty()) {
            return;
        }
        final var ctx = maybeCtx.get();
        final var reconciler = clprEndpointManifestReconciler.get();
        // Publication depends on local credentials and gossip. Its failure must not skip the
        // deterministic state updates below, including during replay or credential initialization.
        try {
            final long selfNodeId = networkInfo.selfNodeInfo().nodeId();

            // Startup-gated self-publication: until this node's current endpoint is present in the
            // manifest, re-publish it (throttled by clpr.manifestSubmissionRetryDelay, not once per round).
            // This is the per-node "I just (re)started, has my cert/port/IP changed?" check; the handler
            // turns a differing publication into a construction deterministically. The "settled" latch is
            // owned by the reconciler, which no-ops once this node's endpoint is present in the manifest.
            reconciler.openConstructionIfSelfChangedUntilSettled(
                    selfNodeId,
                    ctx.manifestStore().get(),
                    ctx.constructionStore().get(),
                    ctx.nodeStore(),
                    ctx.clprConfig(),
                    now);

            // Fill any open construction (side-effect only): if a construction targets this node but does
            // not yet contain its publication, publish this node's current endpoint. This makes a
            // construction a full all-hands snapshot so the non-restarted target nodes contribute their own
            // node-local endpoint (HAPI TLS port + certificate) rather than being reconstructed by IP-keyed
            // carry-over — which cannot distinguish nodes sharing an IP (e.g. a partial rotation).
            reconciler.contributeSelfToConstruction(
                    selfNodeId, ctx.constructionStore().get(), ctx.nodeStore(), ctx.clprConfig(), now);
        } catch (Exception e) {
            logger.warn("Failed to publish local CLPR endpoint; continuing manifest reconciliation", e);
        }

        clprMaintenanceTransactions.perform(
                ctx.clprWritableStates(),
                before,
                states -> reconciler.reconcile(
                        now,
                        ctx.activeRoster(),
                        new WritableEndpointManifestStore(states),
                        new WritableEndpointManifestConstructionStore(states),
                        ctx.clprConfig()),
                ENDPOINT_MANIFEST_RECONCILIATION);
    }

    /**
     * Common setup shared by {@link #reconcileClprEndpointManifest} and
     * {@link #pruneClprEndpointManifestOnUpgrade}: the {@code clpr.enabled} feature-flag gate, the
     * active roster, the node store, and the writable CLPR stores. Returns {@link Optional#empty()}
     * when the feature is disabled or the active roster is unavailable, in which case callers should
     * no-op.
     */
    @NonNull
    private Optional<ClprManifestContext> clprManifestContextIfEnabled(@NonNull final State state) {
        final var clprConfig = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            return Optional.empty();
        }
        final var rosterStore = new ReadableRosterStoreImpl(state.getReadableStates(RosterService.NAME));
        final var activeRoster = rosterStore.getActiveRoster();
        if (activeRoster == null) {
            return Optional.empty();
        }
        final var nodeStore = new ReadableNodeStoreImpl(
                state.getReadableStates(AddressBookService.NAME),
                new ReadableEntityIdStoreImpl(state.getReadableStates(EntityIdService.NAME)));
        final var clprWritableStates = state.getWritableStates(ClprService.NAME);
        return Optional.of(new ClprManifestContext(
                activeRoster,
                nodeStore,
                clprWritableStates,
                new WritableEndpointManifestStore(clprWritableStates),
                new WritableEndpointManifestConstructionStore(clprWritableStates),
                clprConfig));
    }

    /** Bundle of the CLPR endpoint-manifest state accessors resolved once per round. */
    private record ClprManifestContext(
            @NonNull Roster activeRoster,
            @NonNull ReadableNodeStore nodeStore,
            @NonNull WritableStates clprWritableStates,
            @NonNull WritableEndpointManifestStore manifestStore,
            @NonNull WritableEndpointManifestConstructionStore constructionStore,
            @NonNull ClprConfig clprConfig) {}

    /**
     * Returns the consensus time for a system dispatch made before the round's events are handled. Given the last used
     * consensus time from before these dispatches, that is the given number of nanoseconds after it. Without one (until
     * the block hash signer is ready), it is the next free time reserved before the round's first event; a time after
     * the round's own consensus time would instead follow its last transaction, which is not yet handled, and could
     * collide with that transaction's following children.
     *
     * @param lastUsedConsTime if the block hash signer is ready, the last used consensus time before these dispatches
     * @param nanosAfterLastUsed the nanoseconds after the last used consensus time to use for this dispatch
     * @param firstEvent the first event of the round
     * @return the consensus time for the dispatch
     */
    private Instant roundStartDispatchTime(
            @Nullable final Instant lastUsedConsTime,
            final long nanosAfterLastUsed,
            @NonNull final ConsensusEvent firstEvent) {
        return lastUsedConsTime != null
                ? lastUsedConsTime.plusNanos(nanosAfterLastUsed)
                : systemTransactions.nextReservedSystemTimeFor(firstEvent.getConsensusTimestamp());
    }

    /**
     * Seeds missing CLPR state and migrates the legacy chain ID on upgrade. An informational
     * transaction records the changes for block replay and indexing.
     * Initialization runs at handle time, after network configuration properties have taken effect.
     *
     * @param state the state to initialize the singletons in
     * @param before the first event or user transaction that must follow the initialization
     * @param reason whether this is genesis or upgrade initialization
     */
    private void setUpClprSingletons(
            @NonNull final State state, @NonNull final Instant before, @NonNull final ClprMaintenanceReason reason) {
        clprMaintenanceTransactions.perform(
                state.getWritableStates(ClprService.NAME),
                before,
                states -> {
                    final var configuration = configProvider.getConfiguration();
                    if (reason == UPGRADE_INITIALIZATION) {
                        V0780ClprSchema.migrateLegacyChainId(states, configuration);
                    }
                    V0780ClprSchema.initializeSingletons(states, configuration);
                },
                reason);
    }

    /**
     * At the upgrade boundary (where node add/delete is adopted), open a CLPR endpoint-manifest
     * construction if the active roster's composition no longer matches the manifest — so a removed
     * node's stale entry is pruned and any added node is picked up. No-op when CLPR is disabled, the
     * roster is unavailable, or the composition is unchanged.
     */
    private void pruneClprEndpointManifestOnUpgrade(@NonNull final State state, @NonNull final Instant now) {
        final var maybeCtx = clprManifestContextIfEnabled(state);
        if (maybeCtx.isEmpty()) {
            return;
        }
        final var ctx = maybeCtx.get();
        final var reconciler = clprEndpointManifestReconciler.get();
        clprMaintenanceTransactions.perform(
                ctx.clprWritableStates(),
                now,
                states -> reconciler.openConstructionOnRosterChange(
                        now,
                        ctx.activeRoster(),
                        new WritableEndpointManifestStore(states),
                        new WritableEndpointManifestConstructionStore(states),
                        ctx.nodeStore(),
                        ctx.clprConfig()),
                UPGRADE_ROSTER_RECONCILIATION);
    }

    /**
     * Reconciles the state of the TSS system with the active rosters in the given state at the given timestamps.
     * Notice that when TSS is enabled but the signer is not yet ready, <b>only</b> the round timestamp advances,
     * since we don't create block boundaries until we can sign them.
     *
     * @param state the state to use when reconciling the TSS system state with the active rosters
     * @param roundTimestamp the current round timestamp
     */
    private void reconcileTssState(@NonNull final State state, @NonNull final Instant roundTimestamp) {
        final var config = configProvider.getConfiguration();
        final var tssConfig = config.getConfigData(TssConfig.class);
        if (tssConfig.hintsEnabled() || tssConfig.historyEnabled()) {
            final var rosterStore = new ReadableRosterStoreImpl(state.getReadableStates(RosterService.NAME));
            final var entityCounters = new WritableEntityIdStoreImpl(state.getWritableStates(EntityIdService.NAME));
            final var hintsWritableStates = state.getWritableStates(HintsService.NAME);
            final var historyWritableStates = state.getWritableStates(HistoryService.NAME);
            final var readableHistoryStore = new ReadableHistoryStoreImpl(historyWritableStates);
            // Requested in the first round after an upgrade, before the post-upgrade transaction is handled
            final boolean freshGenesisRequested = freshGenesisRequested(
                    tssConfig,
                    config.getConfigData(BlockStreamConfig.class),
                    blockStreamManager.pendingWork() == POST_UPGRADE_WORK);
            if (freshGenesisRequested) {
                logger.info("Fresh genesis WRAPS proof requested for the current roster");
            }
            final var activeRosters = ActiveRosters.from(
                    rosterStore,
                    tssConfig.historyEnabled(),
                    () -> !new ReadableHintsStoreImpl(hintsWritableStates, entityCounters)
                            .getActiveConstruction()
                            .hasHintsScheme(),
                    !tssConfig.historyEnabled()
                            ? null
                            // A construction that must ground a genesis proof takes the bootstrap phase,
                            // which holds the candidate roster back until the chain of trust exists
                            : () -> activeProofNeedsWork(
                                    readableHistoryStore.getActiveConstruction(),
                                    readableHistoryStore.getNextConstruction(),
                                    freshGenesisRequested));
            final var isActive = currentPlatformStatus.get() == ACTIVE;
            if (tssConfig.hintsEnabled()) {
                if (tssConfig.historyEnabled()) {
                    // Recover the source generation before either signing or preprocessing votes can
                    // require its complete denominator. The hinTS reconciliation below reads the update.
                    doStreamingOnlyKvChanges(
                            historyWritableStates,
                            null,
                            () -> historyService.recoverActiveBook(
                                    activeRosters,
                                    new WritableHistoryStoreImpl(historyWritableStates),
                                    new ReadableHintsStoreImpl(hintsWritableStates, entityCounters)
                                            .getActiveConstruction()));
                }
                final var activeHistory = HintsGenerationWeights.requiresHistory(tssConfig)
                        ? readableHistoryStore.getActiveConstruction()
                        : null;
                try {
                    // A restarted node installs signing at startup, so do it here before reading readiness
                    hintsService.activateSigning(
                            new ReadableHintsStoreImpl(hintsWritableStates, entityCounters), tssConfig, activeHistory);
                } catch (HintsGenerationWeights.InvalidGenerationException ignore) {
                    // Reported by the reconciliation below
                }
                final var workTime =
                        blockHashSigner.isReady() ? blockStreamManager.lastUsedConsensusTime() : roundTimestamp;
                doStreamingOnlyKvChanges(hintsWritableStates, null, () -> {
                    try {
                        hintsService.reconcile(
                                activeRosters,
                                new WritableHintsStoreImpl(hintsWritableStates, entityCounters),
                                roundTimestamp,
                                workTime,
                                tssConfig,
                                isActive,
                                activeHistory);
                        hintsGenerationFailureLogging.reset();
                    } catch (HintsGenerationWeights.InvalidGenerationException e) {
                        if (hintsGenerationFailureLogging.shouldLog(e)) {
                            logger.error(
                                    "Cannot advance hinTS with the current generation snapshot; history reconciliation will continue",
                                    e);
                        }
                    }
                });
                if (tssConfig.historyEnabled()) {
                    final var hintsStore = new ReadableHintsStoreImpl(hintsWritableStates, entityCounters);
                    final var historyStore = new WritableHistoryStoreImpl(historyWritableStates);
                    // If we are doing a chain-of-trust proof, this is the verification key we are proving.
                    // A construction that grounds a genesis proof proves the key of the roster it is
                    // grounded in, so it takes the ACTIVE hinTS construction's key; one that extends the
                    // chain to a new roster takes the NEXT construction's. Note that even when this is
                    // null, the controller can still make progress on publishing proof keys as needed.
                    final var targetHintsConstruction = groundsGenesisProof(
                                    historyStore.getNextConstruction(),
                                    historyStore.getLedgerId(),
                                    freshGenesisRequested)
                            ? hintsStore.getActiveConstruction()
                            : hintsStore.getNextConstruction();
                    final var vk = Optional.ofNullable(targetHintsConstruction.hintsScheme())
                            .map(s -> s.preprocessedKeysOrThrow().verificationKey())
                            .orElse(null);
                    final var sourceSigner = hintsService.keyProvenanceFor(hintsStore);
                    doStreamingOnlyKvChanges(
                            historyWritableStates,
                            null,
                            () -> historyService.reconcile(
                                    activeRosters,
                                    vk,
                                    historyStore,
                                    workTime,
                                    tssConfig,
                                    isActive,
                                    hintsStore.getActiveConstruction(),
                                    freshGenesisRequested,
                                    sourceSigner,
                                    targetHintsConstruction.constructionId()));
                }
            }
        }
    }

    private static void logPreDispatch(@NonNull final ParentTxn parentTxn) {
        if (logger.isDebugEnabled()) {
            logStartUserTransaction(
                    parentTxn.consensusNow(),
                    parentTxn.txnInfo().txBody(),
                    requireNonNull(parentTxn.txnInfo().payerID()));
            logStartUserTransactionPreHandleResultP2(parentTxn.preHandleResult());
            logStartUserTransactionPreHandleResultP3(parentTxn.preHandleResult());
        }
    }

    private void logTssReconcileFailure(@NonNull final Exception e) {
        if (!tssReconcileFailureLogging.shouldLog(e)) {
            return;
        }
        logger.error("{} trying to reconcile TSS state", ALERT_MESSAGE, e);
    }

    private void resetTssReconcileFailureSuppression() {
        tssReconcileFailureLogging.reset();
    }

    /**
     * Returns the type of transaction encountering the given state at a block boundary.
     *
     * @param state the boundary state
     * @return the type of the boundary transaction
     */
    private TransactionType typeOfBoundary(@NonNull final State state) {
        final var blockInfo = state.getReadableStates(BlockRecordService.NAME)
                .<BlockInfo>getSingleton(BLOCKS_STATE_ID)
                .get();
        return !requireNonNull(blockInfo).migrationRecordsStreamed() ? POST_UPGRADE_TRANSACTION : ORDINARY_TRANSACTION;
    }
}
