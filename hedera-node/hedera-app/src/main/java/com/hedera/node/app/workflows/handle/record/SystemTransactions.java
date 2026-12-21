// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.record;

import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS_BUT_MISSING_EXPECTED_OPERATION;
import static com.hedera.hapi.util.HapiUtils.asTimestamp;
import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.GENESIS_WORK;
import static com.hedera.node.app.hapi.utils.keys.KeyUtils.IMMUTABILITY_SENTINEL_KEY;
import static com.hedera.node.app.service.addressbook.impl.schemas.V053AddressBookSchema.parseEd25519NodeAdminKeysFrom;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.LEDGER_CONFIGURATION_STATE_ID;
import static com.hedera.node.app.service.entityid.impl.schemas.V0490EntityIdSchema.ENTITY_ID_STATE_ID;
import static com.hedera.node.app.service.file.impl.schemas.V0490FileSchema.dispatchSynthFileUpdate;
import static com.hedera.node.app.service.file.impl.schemas.V0490FileSchema.parseConfigList;
import static com.hedera.node.app.service.token.impl.handlers.staking.EndOfStakingPeriodUpdater.END_OF_PERIOD_MEMO;
import static com.hedera.node.app.service.token.impl.handlers.staking.EndOfStakingPeriodUtils.fromStakingInfo;
import static com.hedera.node.app.service.token.impl.handlers.staking.EndOfStakingPeriodUtils.lastInstantOfPreviousPeriodFor;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.ACCOUNTS_STATE_ID;
import static com.hedera.node.app.service.token.impl.schemas.V0610TokenSchema.dispatchSynthNodeRewards;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.INTERNAL_SYSTEM_TRANSACTION;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.SYSTEM_TXN_CREATION_ENTITY_NUM;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.NODE;
import static com.hedera.node.app.util.FileUtilities.createFileID;
import static com.hedera.node.app.workflows.handle.HandleOutput.failInvalidStreamItems;
import static com.hedera.node.app.workflows.handle.HandleWorkflow.ALERT_MESSAGE;
import static com.hedera.node.app.workflows.handle.TransactionType.INTERNAL_TRANSACTION;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static java.util.Objects.requireNonNull;
import static org.hiero.consensus.node.NodeUtilities.formatNodeName;
import static org.hiero.consensus.platformstate.V0540PlatformStateSchema.PLATFORM_STATE_STATE_ID;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.addressbook.AssociatedRegisteredNodeList;
import com.hedera.hapi.node.addressbook.NodeCreateTransactionBody;
import com.hedera.hapi.node.addressbook.NodeDeleteTransactionBody;
import com.hedera.hapi.node.addressbook.NodeUpdateTransactionBody;
import com.hedera.hapi.node.addressbook.RegisteredNodeCreateTransactionBody;
import com.hedera.hapi.node.addressbook.RegisteredNodeDeleteTransactionBody;
import com.hedera.hapi.node.addressbook.RegisteredNodeUpdateTransactionBody;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.Duration;
import com.hedera.hapi.node.base.FileID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.ServiceEndpoint;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.base.TransferList;
import com.hedera.hapi.node.clpr.ClprUpdateLedgerConfigurationTransactionBody;
import com.hedera.hapi.node.state.addressbook.Node;
import com.hedera.hapi.node.state.addressbook.RegisteredNode;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.hapi.node.state.blockrecords.NodeMigrationRootHashVote;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.state.common.EntityNumber;
import com.hedera.hapi.node.state.file.File;
import com.hedera.hapi.node.state.history.ProofKey;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.state.token.StakingNodeInfo;
import com.hedera.hapi.node.token.CryptoCreateTransactionBody;
import com.hedera.hapi.node.token.CryptoTransferTransactionBody;
import com.hedera.hapi.node.transaction.NodeStake;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.node.transaction.TransactionReceipt;
import com.hedera.hapi.node.tss.LedgerIdNodeContribution;
import com.hedera.hapi.node.tss.LedgerIdPublicationTransactionBody;
import com.hedera.hapi.platform.state.NodeId;
import com.hedera.hapi.platform.state.PlatformState;
import com.hedera.hapi.services.auxiliary.blockrecords.MigrationRootHashVoteTransactionBody;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.info.TssStartupNetworks;
import com.hedera.node.app.records.BlockRecordManager;
import com.hedera.node.app.records.BlockRecordService;
import com.hedera.node.app.records.impl.WrappedRecordBlockHashMigration;
import com.hedera.node.app.records.schemas.V0490BlockRecordSchema;
import com.hedera.node.app.service.addressbook.ReadableNodeStore;
import com.hedera.node.app.service.addressbook.ReadableRegisteredNodeStore;
import com.hedera.node.app.service.addressbook.impl.schemas.V053AddressBookSchema;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.node.app.service.clpr.impl.ClprLedgerConfigurationFile;
import com.hedera.node.app.service.entityid.EntityIdFactory;
import com.hedera.node.app.service.entityid.EntityIdService;
import com.hedera.node.app.service.entityid.ReadableEntityIdStore;
import com.hedera.node.app.service.entityid.impl.WritableEntityIdStoreImpl;
import com.hedera.node.app.service.file.FileService;
import com.hedera.node.app.service.file.impl.FileServiceImpl;
import com.hedera.node.app.service.file.impl.schemas.V0490FileSchema;
import com.hedera.node.app.service.token.NodeRewardAmounts;
import com.hedera.node.app.service.token.TokenService;
import com.hedera.node.app.service.token.impl.BlocklistParser;
import com.hedera.node.app.service.token.impl.WritableStakingInfoStore;
import com.hedera.node.app.service.token.impl.handlers.staking.EndOfStakingPeriodUtils;
import com.hedera.node.app.services.ServicesRegistry;
import com.hedera.node.app.spi.AppContext;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.migrate.StartupNetworks;
import com.hedera.node.app.spi.records.RecordSource;
import com.hedera.node.app.spi.records.SelfNodeAccountIdManager;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.SystemContext;
import com.hedera.node.app.state.HederaRecordCache;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.node.app.workflows.handle.Dispatch;
import com.hedera.node.app.workflows.handle.DispatchProcessor;
import com.hedera.node.app.workflows.handle.HandleOutput;
import com.hedera.node.app.workflows.handle.steps.ParentTxnFactory;
import com.hedera.node.app.workflows.handle.steps.StakePeriodChanges;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.AccountsConfig;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.BootstrapConfig;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.ConsensusConfig;
import com.hedera.node.config.data.FilesConfig;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.node.config.data.LedgerConfig;
import com.hedera.node.config.data.NetworkAdminConfig;
import com.hedera.node.config.data.NodesConfig;
import com.hedera.node.config.data.SchedulingConfig;
import com.hedera.node.config.data.StakingConfig;
import com.hedera.node.config.types.StreamMode;
import com.hedera.node.internal.network.Network;
import com.hedera.node.internal.network.NodeMetadata;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.State;
import com.swirlds.state.spi.WritableSingletonState;
import com.swirlds.state.spi.WritableStates;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.consensus.platformstate.PlatformStateService;
import org.hiero.consensus.roster.ReadableRosterStore;
import org.hiero.hapi.support.fees.FeeSchedule;

/**
 * This class is responsible for storing the system accounts created during node startup, and then creating
 * the corresponding synthetic records when a consensus time becomes available.
 */
@Singleton
@SuppressWarnings("deprecation")
public class SystemTransactions {

    private static final Logger log = LogManager.getLogger(SystemTransactions.class);

    /**
     * The number of consensus times a single system transaction dispatch can consume when it applies stake period
     * side effects; one for the dispatch itself, and an earlier one for a preceding {@code NODE_STAKE_UPDATE}. A
     * caller choosing the first free time for such a dispatch must thus advance this many nanos past the last used
     * consensus time.
     */
    public static final int MAX_NANOS_PER_SYSTEM_DISPATCH = 2;

    private static final int DEFAULT_GENESIS_WEIGHT = 500;
    private static final long FIRST_RESERVED_SYSTEM_CONTRACT = 350L;
    private static final long LAST_RESERVED_SYSTEM_CONTRACT = 399L;
    private static final long FIRST_POST_SYSTEM_FILE_ENTITY = 200L;
    private static final long FIRST_MISC_ACCOUNT_NUM = 900L;
    private static final List<ServiceEndpoint> UNKNOWN_HAPI_ENDPOINT =
            List.of(V053AddressBookSchema.endpointFor("1.0.0.0", 1));

    private static final EnumSet<ResponseCodeEnum> SUCCESSES =
            EnumSet.of(SUCCESS, SUCCESS_BUT_MISSING_EXPECTED_OPERATION);
    private static final Consumer<Dispatch> DEFAULT_DISPATCH_ON_SUCCESS = dispatch -> {};

    private final BlocklistParser blocklistParser = new BlocklistParser();
    private final FileServiceImpl fileService;
    private final ParentTxnFactory parentTxnFactory;
    private final StreamMode streamMode;
    private final NetworkInfo networkInfo;
    private final DispatchProcessor dispatchProcessor;
    private final ConfigProvider configProvider;
    private final EntityIdFactory idFactory;
    private final ServicesRegistry servicesRegistry;
    private final BlockRecordManager blockRecordManager;
    private final BlockStreamManager blockStreamManager;
    private final ExchangeRateManager exchangeRateManager;
    private final HederaRecordCache recordCache;
    private final StartupNetworks startupNetworks;
    private final StakePeriodChanges stakePeriodChanges;
    private final SelfNodeAccountIdManager selfNodeAccountIdManager;
    private final WrappedRecordBlockHashMigration wrappedRecordBlockHashMigration;
    private final MigrationRootHashSubmissions migrationRootHashSubmissions;
    private boolean startupMigrationVoteSubmissionRequested = false;
    private int nextDispatchNonce = 1;

    @FunctionalInterface
    public interface StateChangeStreaming {
        void doStreamingChanges(
                @NonNull WritableStates writableStates,
                @Nullable WritableStates entityIdWritableStates,
                @NonNull Runnable action);
    }

    /**
     * Constructs a new {@link SystemTransactions}.
     */
    @Inject
    public SystemTransactions(
            @NonNull final ParentTxnFactory parentTxnFactory,
            @NonNull final FileServiceImpl fileService,
            @NonNull final NetworkInfo networkInfo,
            @NonNull final ConfigProvider configProvider,
            @NonNull final DispatchProcessor dispatchProcessor,
            @NonNull final AppContext appContext,
            @NonNull final ServicesRegistry servicesRegistry,
            @NonNull final BlockRecordManager blockRecordManager,
            @NonNull final BlockStreamManager blockStreamManager,
            @NonNull final ExchangeRateManager exchangeRateManager,
            @NonNull final HederaRecordCache recordCache,
            @NonNull final StartupNetworks startupNetworks,
            @NonNull final StakePeriodChanges stakePeriodChanges,
            @NonNull final SelfNodeAccountIdManager selfNodeAccountIdManager,
            @NonNull final WrappedRecordBlockHashMigration wrappedRecordBlockHashMigration,
            @NonNull final MigrationRootHashSubmissions migrationRootHashSubmissions) {
        this.fileService = requireNonNull(fileService);
        this.parentTxnFactory = requireNonNull(parentTxnFactory);
        this.networkInfo = requireNonNull(networkInfo);
        this.dispatchProcessor = requireNonNull(dispatchProcessor);
        this.configProvider = requireNonNull(configProvider);
        this.streamMode = configProvider
                .getConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .streamMode();
        this.idFactory = appContext.idFactory();
        this.servicesRegistry = requireNonNull(servicesRegistry);
        this.blockRecordManager = requireNonNull(blockRecordManager);
        this.blockStreamManager = requireNonNull(blockStreamManager);
        this.exchangeRateManager = requireNonNull(exchangeRateManager);
        this.recordCache = requireNonNull(recordCache);
        this.startupNetworks = requireNonNull(startupNetworks);
        this.stakePeriodChanges = requireNonNull(stakePeriodChanges);
        this.selfNodeAccountIdManager = requireNonNull(selfNodeAccountIdManager);
        this.wrappedRecordBlockHashMigration = requireNonNull(wrappedRecordBlockHashMigration);
        this.migrationRootHashSubmissions = requireNonNull(migrationRootHashSubmissions);
    }

    /**
     * Used to reset the system transaction dispatch nonce at the start of a round.
     */
    public void resetNextDispatchNonce() {
        nextDispatchNonce = 1;
    }

    /**
     * Sets up genesis state for the system.
     *
     * @param now the current time
     * @param state the state to set up
     * @param stateChangeStreaming the callback to stream KV state changes
     */
    public void doGenesisSetup(
            @NonNull final Instant now,
            @NonNull final State state,
            @NonNull final StateChangeStreaming stateChangeStreaming) {
        requireNonNull(now);
        requireNonNull(state);
        final var config = configProvider.getConfiguration();
        // Do genesis setup per-service, forcing the PlatformState singleton to be externalized first
        final var writablePlatformStates = state.getWritableStates(PlatformStateService.NAME);
        stateChangeStreaming.doStreamingChanges(writablePlatformStates, null, () -> {
            // Externalize the platform state singleton as it is with a little in-place write
            final var platformStateSingleton =
                    writablePlatformStates.<PlatformState>getSingleton(PLATFORM_STATE_STATE_ID);
            platformStateSingleton.put(platformStateSingleton.get());
        });
        final int networkSize = networkInfo.addressBook().size();
        for (final var r : servicesRegistry.registrations()) {
            final var service = r.service();
            if (PlatformStateService.NAME.equals(service.getServiceName())) {
                continue;
            }
            // Maybe EmptyWritableStates if the service's schemas register no state definitions at all
            final var writableStates = state.getWritableStates(service.getServiceName());
            stateChangeStreaming.doStreamingChanges(
                    writableStates, null, () -> service.doGenesisSetup(writableStates, config, networkSize));
        }
        maybeWriteGenesisTssPrivateKeys(config);

        final AtomicReference<Consumer<Dispatch>> onSuccess = new AtomicReference<>(DEFAULT_DISPATCH_ON_SUCCESS);
        final var systemContext = newSystemContext(
                now,
                state,
                dispatch -> onSuccess.get().accept(dispatch),
                UseReservedConsensusTimes.YES,
                TriggerStakePeriodSideEffects.NO);

        final var ledgerConfig = config.getConfigData(LedgerConfig.class);
        final var accountsConfig = config.getConfigData(AccountsConfig.class);
        final var bootstrapConfig = config.getConfigData(BootstrapConfig.class);
        final var systemKey =
                Key.newBuilder().ed25519(bootstrapConfig.genesisPublicKey()).build();
        final var systemAutoRenewPeriod = new Duration(ledgerConfig.autoRenewPeriodMaxDuration());
        // Create the system accounts
        for (int i = 1, n = ledgerConfig.numSystemAccounts(); i <= n; i++) {
            final long num = i;
            systemContext.dispatchCreation(
                    b -> b.memo("Synthetic system creation")
                            .cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                                    .key(systemKey)
                                    .autoRenewPeriod(systemAutoRenewPeriod)
                                    .initialBalance(
                                            num == accountsConfig.treasury() ? ledgerConfig.totalTinyBarFloat() : 0L)
                                    .build())
                            .build(),
                    i);
        }
        // Create the treasury clones
        for (long i : LongStream.rangeClosed(FIRST_POST_SYSTEM_FILE_ENTITY, ledgerConfig.numReservedSystemEntities())
                .filter(j -> j < FIRST_RESERVED_SYSTEM_CONTRACT || j > LAST_RESERVED_SYSTEM_CONTRACT)
                .toArray()) {
            systemContext.dispatchCreation(
                    b -> b.memo("Synthetic zero-balance treasury clone")
                            .cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                                    .key(systemKey)
                                    .autoRenewPeriod(systemAutoRenewPeriod)
                                    .build())
                            .build(),
                    i);
        }
        // Create the staking reward accounts
        for (long i : List.of(accountsConfig.stakingRewardAccount(), accountsConfig.nodeRewardAccount())) {
            systemContext.dispatchCreation(
                    b -> b.memo("Release 0.24.1 migration record")
                            .cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                                    .key(IMMUTABILITY_SENTINEL_KEY)
                                    .autoRenewPeriod(systemAutoRenewPeriod)
                                    .build())
                            .build(),
                    i);
        }
        // Create fee collection account
        systemContext.dispatchCreation(
                b -> b.memo("Fee collection account creation record")
                        .cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                                .key(IMMUTABILITY_SENTINEL_KEY)
                                .autoRenewPeriod(systemAutoRenewPeriod)
                                .build())
                        .build(),
                accountsConfig.feeCollectionAccount());
        // Create the CLPR staking account only if CLPR is enabled at genesis; otherwise post-upgrade
        // setup creates it at the upgrade that enables CLPR
        if (config.getConfigData(ClprConfig.class).enabled()) {
            dispatchClprStakingAccountCreation(systemContext, systemAutoRenewPeriod, config);
        }
        // Create the miscellaneous accounts
        final var hederaConfig = config.getConfigData(HederaConfig.class);
        for (long i : LongStream.range(FIRST_MISC_ACCOUNT_NUM, hederaConfig.firstUserEntity())
                .toArray()) {
            systemContext.dispatchCreation(
                    b -> b.cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                                    .key(systemKey)
                                    .autoRenewPeriod(systemAutoRenewPeriod)
                                    .build())
                            .build(),
                    i);
        }
        // Create the CLPR admin account only if CLPR is enabled and its number is not one of the accounts
        // created above (the default is a treasury clone)
        if (isClprAdminAccountMissing(state, config)) {
            dispatchClprAdminAccountCreation(systemContext, systemKey, systemAutoRenewPeriod, config);
        }
        // If requested, create accounts with aliases from the blocklist
        if (accountsConfig.blocklistEnabled()) {
            for (final var info : blocklistParser.parse(accountsConfig.blocklistResource())) {
                systemContext.dispatchAdmin(b -> b.cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                        .key(systemKey)
                        .autoRenewPeriod(systemAutoRenewPeriod)
                        .receiverSigRequired(true)
                        .declineReward(true)
                        .alias(info.evmAddress())
                        .memo(info.memo())
                        .build()));
            }
        }

        // Create any registered nodes in the genesis network, before the consensus nodes that may associate them
        final var genesisNetwork = maybeGenesisNetwork(config);
        final var consensusNodeIds =
                networkInfo.addressBook().stream().map(NodeInfo::nodeId).collect(Collectors.toSet());
        final var genesisRegisteredNodes =
                genesisNetwork.map(Network::registeredNodes).orElse(List.of());
        final Set<Long> genesisRegisteredNodeIds = new HashSet<>();
        for (final var registeredNode : usableRegisteredNodes(genesisRegisteredNodes, consensusNodeIds, config)) {
            dispatchSynthRegisteredNodeCreation(systemContext, registeredNode);
            genesisRegisteredNodeIds.add(registeredNode.registeredNodeId());
        }
        final var registeredNodeIdsInState = registeredNodeIdsInState(state, genesisRegisteredNodeIds);
        final var maxAssociatedRegisteredNodes =
                config.getConfigData(NodesConfig.class).maxAssociatedRegisteredNodes();
        final Map<Long, List<Long>> genesisAssociations = genesisNetwork
                .map(network -> network.nodeMetadata().stream()
                        .filter(NodeMetadata::hasNode)
                        .map(NodeMetadata::nodeOrThrow)
                        .collect(Collectors.toMap(
                                Node::nodeId, Node::associatedRegisteredNode, (first, second) -> first)))
                .orElse(Map.of());

        // Create the address book nodes
        final var stakingConfig = config.getConfigData(StakingConfig.class);
        final var numStoredPeriods = stakingConfig.rewardHistoryNumStoredPeriods();
        final var nodeAdminKeys = parseEd25519NodeAdminKeysFrom(bootstrapConfig.nodeAdminKeysPath());
        final List<NodeStake> nodeStakes = new ArrayList<>();
        for (final var nodeInfo : networkInfo.addressBook()) {
            final var adminKey = nodeAdminKeys.getOrDefault(nodeInfo.nodeId(), systemKey);
            if (adminKey != systemKey) {
                log.info("Override admin key for node{} is :: {}", nodeInfo.nodeId(), adminKey);
            }
            final var hapiEndpoints =
                    nodeInfo.hapiEndpoints().isEmpty() ? UNKNOWN_HAPI_ENDPOINT : nodeInfo.hapiEndpoints();
            final var associatedRegisteredNodes = associationsIn(
                    registeredNodeIdsInState,
                    nodeInfo.nodeId(),
                    genesisAssociations.getOrDefault(nodeInfo.nodeId(), List.of()),
                    maxAssociatedRegisteredNodes);
            onSuccess.set(dispatch -> {
                final var stack = dispatch.stack();
                final var writableStakingInfoStore = new WritableStakingInfoStore(
                        stack.getWritableStates(TokenService.NAME),
                        new WritableEntityIdStoreImpl(stack.getWritableStates(EntityIdService.NAME)));
                if (writableStakingInfoStore.get(nodeInfo.nodeId()) == null) {
                    log.info("Creating staking info for node{}", nodeInfo.nodeId());
                    final var rewardSumHistory = new Long[numStoredPeriods + 1];
                    Arrays.fill(rewardSumHistory, 0L);
                    final var stakingNodeInfo = StakingNodeInfo.newBuilder()
                            .nodeNumber(nodeInfo.nodeId())
                            .maxStake(stakingConfig.maxStake())
                            .minStake(stakingConfig.minStake())
                            .rewardSumHistory(Arrays.asList(rewardSumHistory))
                            .weight(DEFAULT_GENESIS_WEIGHT)
                            .build();
                    writableStakingInfoStore.putAndIncrementCount(nodeInfo.nodeId(), stakingNodeInfo);
                    stack.commitFullStack();
                    nodeStakes.add(fromStakingInfo(0L, stakingNodeInfo));
                }
            });
            systemContext.dispatchCreation(
                    b -> {
                        final var nodeCreate = NodeCreateTransactionBody.newBuilder()
                                .adminKey(adminKey)
                                .accountId(nodeInfo.accountId())
                                .description(formatNodeName(nodeInfo.nodeId()))
                                .gossipEndpoint(nodeInfo.gossipEndpoints())
                                .gossipCaCertificate(nodeInfo.sigCertBytes())
                                .serviceEndpoint(hapiEndpoints)
                                .declineReward(true)
                                .associatedRegisteredNode(associatedRegisteredNodes);
                        Optional.ofNullable(nodeInfo.grpcCertHash()).ifPresent(nodeCreate::grpcCertificateHash);
                        b.nodeCreate(nodeCreate.build());
                    },
                    nodeInfo.nodeId());
        }
        networkInfo.updateFrom(state);

        // Now that the onSuccess callback has executed for all the node create transactions, set the callback back to
        // its benign, do-nothing default
        onSuccess.set(DEFAULT_DISPATCH_ON_SUCCESS);

        // Now that the node metadata is correct, create the system files
        final var nodeStore = new ReadableStoreFactoryImpl(state).readableStore(ReadableNodeStore.class);
        fileService.createSystemEntities(systemContext, nodeStore);

        // And dispatch a node stake update transaction for mirror node benefit
        final var nodeStakeUpdate = EndOfStakingPeriodUtils.newNodeStakeUpdate(
                lastInstantOfPreviousPeriodFor(now), nodeStakes, stakingConfig, 0L, 0L, 0L, 0L);
        systemContext.dispatchAdmin(b -> b.memo(END_OF_PERIOD_MEMO).nodeStakeUpdate(nodeStakeUpdate));
        startupNetworks.clearCachedNetworks();
    }

    /**
     * Sets up post-upgrade state for the system.
     * @param now the current time
     * @param state the state to set up
     */
    public void doPostUpgradeSetup(@NonNull final Instant now, @NonNull final State state) {
        final var systemContext = newSystemContext(
                now, state, dispatch -> {}, UseReservedConsensusTimes.YES, TriggerStakePeriodSideEffects.YES);
        final var config = configProvider.getConfiguration();

        // We update the node details file from the address book that resulted from all pre-upgrade HAPI node changes
        final var nodesConfig = config.getConfigData(NodesConfig.class);
        if (nodesConfig.enableDAB()) {
            final var nodeStore = new ReadableStoreFactoryImpl(state).readableStore(ReadableNodeStore.class);
            fileService.updateAddressBookAndNodeDetailsAfterFreeze(systemContext, nodeStore);
        }
        selfNodeAccountIdManager.setSelfNodeAccountId(networkInfo.selfNodeInfo().accountId());

        // And then we update the system files for fees schedules, throttles, override properties, and override
        // permissions from any upgrade files that are present in the configured directory
        final var filesConfig = config.getConfigData(FilesConfig.class);
        final var adminConfig = config.getConfigData(NetworkAdminConfig.class);
        final List<AutoEntityUpdate<Bytes>> autoSysFileUpdates = new ArrayList<>(List.of(
                new AutoEntityUpdate<>(
                        (ctx, bytes) -> dispatchSynthFileUpdate(
                                ctx, createFileID(filesConfig.throttleDefinitions(), config), bytes),
                        adminConfig.upgradeThrottlesFile(),
                        SystemTransactions::parseThrottles),
                new AutoEntityUpdate<>(
                        (ctx, bytes) -> dispatchSynthFileUpdate(
                                ctx, createFileID(filesConfig.networkProperties(), config), bytes),
                        adminConfig.upgradePropertyOverridesFile(),
                        in -> parseConfig("override network properties", in)),
                new AutoEntityUpdate<>(
                        (ctx, bytes) -> dispatchSynthFileUpdate(
                                ctx, createFileID(filesConfig.hapiPermissions(), config), bytes),
                        adminConfig.upgradePermissionOverridesFile(),
                        in -> parseConfig("override HAPI permissions", in))));
        final var simpleFeesFileId = createFileID(filesConfig.simpleFeesSchedules(), config);
        final var filesState =
                state.getReadableStates(FileService.NAME).<FileID, File>get(V0490FileSchema.FILES_STATE_ID);
        if (filesState.get(simpleFeesFileId) == null) {
            log.info(
                    "Creating simple fee schedule file {}.{}.{} (upgrading from pre-simple-fees version)",
                    simpleFeesFileId.shardNum(),
                    simpleFeesFileId.realmNum(),
                    simpleFeesFileId.fileNum());
            fileService.fileSchema().createGenesisSimpleFeesSchedule(systemContext);
        }
        autoSysFileUpdates.add(new AutoEntityUpdate<>(
                (ctx, bytes) ->
                        dispatchSynthFileUpdate(ctx, createFileID(filesConfig.simpleFeesSchedules(), config), bytes),
                adminConfig.upgradeSimpleFeeSchedulesFile(),
                SystemTransactions::parseSimpleFeesSchedules));

        autoSysFileUpdates.forEach(update -> update.tryIfPresent(adminConfig.upgradeSysFilesLoc(), systemContext));
        final var autoNodeAdminKeyUpdates = new AutoEntityUpdate<Map<Long, Key>>(
                (ctx, nodeAdminKeys) -> nodeAdminKeys.forEach(
                        (nodeId, key) -> ctx.dispatchAdmin(b -> b.nodeUpdate(NodeUpdateTransactionBody.newBuilder()
                                .nodeId(nodeId)
                                .adminKey(key)
                                .build()))),
                adminConfig.upgradeNodeAdminKeysFile(),
                SystemTransactions::parseNodeAdminKeys);
        autoNodeAdminKeyUpdates.tryIfPresent(adminConfig.upgradeSysFilesLoc(), systemContext);
        // Use the configuration as of now, so the upgrade's property overrides can enable CLPR
        final var currentConfig = configProvider.getConfiguration();
        if (isClprStakingAccountMissing(state, currentConfig)) {
            createClprStakingAccount(systemContext, currentConfig);
        }
        if (isClprAdminAccountMissing(state, currentConfig)) {
            createClprAdminAccount(state, systemContext, currentConfig);
        }
        maybeUpdateClprLedgerConfiguration(state, systemContext, currentConfig, adminConfig.upgradeSysFilesLoc());
        startupNetworks.clearCachedNetworks();
    }

    /**
     * Submits this node's startup migration root-hash vote once round handling is active.
     *
     * <p>If this node's vote is already present in state or voting is complete, this is a no-op.
     * If no local migration result is available, this is also a no-op.
     *
     * @param state the writable state in the current handling context
     */
    public void maybeSubmitStartupMigrationRootHashVote(@NonNull final State state) {
        requireNonNull(state);

        final var migration = wrappedRecordBlockHashMigration.result();
        if (migration == null) {
            return;
        }

        final var selfNodeId = networkInfo.selfNodeInfo().nodeId();
        final var blockRecordStates = state.getWritableStates(BlockRecordService.NAME);
        final var blockInfo = blockRecordStates
                .<BlockInfo>getSingleton(V0490BlockRecordSchema.BLOCKS_STATE_ID)
                .get();
        if (blockInfo == null) {
            return;
        }
        final var existingVote = blockInfo.migrationRootHashVotes().stream()
                .filter(vote -> vote.nodeIdOrElse(NodeId.DEFAULT).id() == selfNodeId)
                .map(NodeMigrationRootHashVote::vote)
                .findFirst()
                .orElse(null);
        if (existingVote != null || blockInfo.votingComplete() || startupMigrationVoteSubmissionRequested) {
            return;
        }

        final var voteBody = MigrationRootHashVoteTransactionBody.newBuilder()
                .previousWrappedRecordBlockRootHash(migration.previousWrappedRecordBlockRootHash())
                .wrappedIntermediatePreviousBlockRootHashes(migration.wrappedIntermediatePreviousBlockRootHashes())
                .wrappedIntermediateBlockRootsLeafCount(migration.wrappedIntermediateBlockRootsLeafCount())
                .build();
        log.info("Submitting startup migration root hash vote for node{} during round handling", selfNodeId);
        startupMigrationVoteSubmissionRequested = migrationRootHashSubmissions.submitStartupVoteIfActive(voteBody);
    }

    /**
     * Dispatches a synthetic node fee payment crypto transfer for the current staking period.
     *
     * @param state The state.
     * @param now The current time.
     * @param transfers The transfers to dispatch.
     */
    public void dispatchNodePayments(
            @NonNull final State state, @NonNull final Instant now, @NonNull final TransferList transfers) {
        requireNonNull(state);
        requireNonNull(now);
        requireNonNull(transfers);

        if (transfers.accountAmounts().isEmpty()) {
            log.info("No fees to distribute for nodes");
            return;
        }
        final var systemContext =
                newSystemContext(now, state, _ -> {}, UseReservedConsensusTimes.NO, TriggerStakePeriodSideEffects.YES);
        systemContext.dispatchAdmin(b -> b.memo("Synthetic node fees payment")
                .cryptoTransfer(CryptoTransferTransactionBody.newBuilder()
                        .transfers(transfers)
                        .build())
                .build());
    }

    /**
     * Externalizes the ledger id and the node contributions to the chain of trust it identifies.
     *
     * @param state the current state
     * @param now the consensus time for the synthetic transaction
     * @param ledgerId the new ledger id
     * @param proofKeys the proof keys for the new ledger id
     * @param targetNodeWeights the weights of the nodes in the target roster
     */
    public void externalizeLedgerId(
            @NonNull final State state,
            @NonNull final Instant now,
            @NonNull final Bytes ledgerId,
            @NonNull final List<ProofKey> proofKeys,
            @NonNull final SortedMap<Long, Long> targetNodeWeights) {
        requireNonNull(now);
        requireNonNull(ledgerId);
        requireNonNull(proofKeys);
        requireNonNull(targetNodeWeights);
        final var systemContext = newSystemContext(
                now, state, dispatch -> {}, UseReservedConsensusTimes.NO, TriggerStakePeriodSideEffects.YES);
        final List<LedgerIdNodeContribution> contributions = proofKeys.stream()
                .map(proofKey -> LedgerIdNodeContribution.newBuilder()
                        .nodeId(proofKey.nodeId())
                        .historyProofKey(proofKey.key())
                        .weight(targetNodeWeights.get(proofKey.nodeId()))
                        .build())
                .toList();
        systemContext.dispatchAdmin(b -> b.memo("Ledger id")
                .ledgerIdPublication(LedgerIdPublicationTransactionBody.newBuilder()
                        .ledgerId(ledgerId)
                        .nodeContributions(contributions)
                        .build()));
    }

    /**
     * Dispatches node rewards using pre-calculated reward amounts.
     *
     * @param state the current state
     * @param now the current time
     * @param rewardAmounts the pre-calculated reward amounts to dispatch
     */
    public void dispatchNodeRewards(
            @NonNull final State state, @NonNull final Instant now, @NonNull final NodeRewardAmounts rewardAmounts) {
        requireNonNull(state);
        requireNonNull(now);
        requireNonNull(rewardAmounts);

        if (rewardAmounts.isEmpty()) {
            log.info("No node rewards to distribute for nodes");
            return;
        }

        final var systemContext = newSystemContext(
                now, state, dispatch -> {}, UseReservedConsensusTimes.NO, TriggerStakePeriodSideEffects.YES);

        dispatchSynthNodeRewards(systemContext, rewardAmounts);
    }

    /**
     * Returns whether CLPR is enabled but its staking account does not exist yet. Reads no state while CLPR is
     * disabled.
     *
     * @param state the current state
     * @param config the current configuration
     * @return whether the CLPR staking account needs to be created
     */
    private boolean isClprStakingAccountMissing(@NonNull final State state, @NonNull final Configuration config) {
        final var clprConfig = config.getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            return false;
        }
        final var stakingAccountId = idFactory.newAccountId(clprConfig.stakingAccount());
        final var accounts = state.getReadableStates(TokenService.NAME).<AccountID, Account>get(ACCOUNTS_STATE_ID);
        return accounts.get(stakingAccountId) == null;
    }

    /**
     * Returns whether CLPR is enabled but its admin account does not exist yet. Only an account number in the
     * reserved system range, outside the system file and system contract numbers, is eligible, since synthetic
     * creations do not advance the entity allocator. Reads no state while CLPR is disabled or the admin account
     * number is ineligible.
     *
     * @param state the current state
     * @param config the current configuration
     * @return whether the CLPR admin account needs to be created
     */
    private boolean isClprAdminAccountMissing(@NonNull final State state, @NonNull final Configuration config) {
        if (!config.getConfigData(ClprConfig.class).enabled()) {
            return false;
        }
        final var adminAccountNum = config.getConfigData(AccountsConfig.class).clprAdmin();
        if (adminAccountNum < FIRST_POST_SYSTEM_FILE_ENTITY
                || adminAccountNum >= config.getConfigData(HederaConfig.class).firstUserEntity()
                || (adminAccountNum >= FIRST_RESERVED_SYSTEM_CONTRACT
                        && adminAccountNum <= LAST_RESERVED_SYSTEM_CONTRACT)) {
            return false;
        }
        final var adminAccountId = idFactory.newAccountId(adminAccountNum);
        final var accounts = state.getReadableStates(TokenService.NAME).<AccountID, Account>get(ACCOUNTS_STATE_ID);
        return accounts.get(adminAccountId) == null;
    }

    /**
     * Applies the throttles in the CLPR ledger configuration upgrade file, if present, with a synthetic
     * {@code ClprUpdateLedgerConfiguration}. Without a valid file, re-applies the existing throttles instead, so
     * {@code max_gas_per_message} is capped at the effective gas limit of the upgraded configuration.
     * Skipped when CLPR is disabled (the handler would fail), when the
     * ledger configuration does not exist yet (it is seeded from the same file right after post-upgrade setup),
     * while the effective gas limit is not positive (the handler would reject any {@code max_gas_per_message}),
     * and when the throttles are unchanged (every update sets a new timestamp, which queues a config update on
     * every channel).
     *
     * @param state the current state
     * @param systemContext the system context to dispatch in
     * @param config the current configuration
     * @param upgradeSysFilesLoc the directory with the post-upgrade system files
     */
    private void maybeUpdateClprLedgerConfiguration(
            @NonNull final State state,
            @NonNull final SystemContext systemContext,
            @NonNull final Configuration config,
            @NonNull final String upgradeSysFilesLoc) {
        final var clprConfig = config.getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            log.info("CLPR is disabled, not applying any CLPR ledger configuration upgrade file");
            return;
        }
        final var existing = state.getReadableStates(ClprService.NAME)
                .<ClprLedgerConfiguration>getSingleton(LEDGER_CONFIGURATION_STATE_ID)
                .get();
        if (existing == null) {
            log.info("CLPR ledger configuration not yet initialized, not applying its upgrade file");
            return;
        }
        final var autoClprLedgerConfigurationUpdate = new AutoEntityUpdate<ClprThrottles>(
                (ctx, throttles) -> applyClprThrottles(ctx, existing, throttles, config),
                clprConfig.upgradeLedgerConfigurationFile(),
                ClprLedgerConfigurationFile::parse);
        if (!autoClprLedgerConfigurationUpdate.tryIfPresent(upgradeSysFilesLoc, systemContext)) {
            // No upgrade file was applied, so re-apply the stored throttles: the upgrade may have lowered the
            // effective gas limit below the advertised max_gas_per_message
            applyClprThrottles(systemContext, existing, existing.throttlesOrElse(ClprThrottles.DEFAULT), config);
        }
    }

    /**
     * Dispatches a synthetic {@code ClprUpdateLedgerConfiguration} with the given throttles, unless they match
     * the existing ones once capped.
     *
     * @param systemContext the system context to dispatch in
     * @param existing the existing ledger configuration
     * @param throttles the validated throttles from the upgrade file, or the existing ones to re-cap them
     * @param config the current configuration
     */
    private static void applyClprThrottles(
            @NonNull final SystemContext systemContext,
            @NonNull final ClprLedgerConfiguration existing,
            @NonNull final ClprThrottles throttles,
            @NonNull final Configuration config) {
        final var maybeUpdate = ClprLedgerConfigurationFile.upgradeConfiguration(existing, throttles, config);
        if (maybeUpdate.isEmpty()) {
            log.info("CLPR ledger configuration throttles left unchanged at upgrade");
            return;
        }
        log.info(
                "Updating CLPR ledger configuration throttles at upgrade from {} to {}",
                existing.throttles(),
                maybeUpdate.get().throttles());
        final var body = ClprUpdateLedgerConfigurationTransactionBody.newBuilder()
                .configuration(maybeUpdate.get())
                .build();
        systemContext.dispatchAdmin(b -> b.clprUpdateLedgerConfiguration(body));
    }

    private void createClprStakingAccount(
            @NonNull final SystemContext systemContext, @NonNull final Configuration config) {
        log.info(
                "Creating CLPR staking account {}",
                idFactory.newAccountId(config.getConfigData(ClprConfig.class).stakingAccount()));
        dispatchClprStakingAccountCreation(
                systemContext,
                new Duration(config.getConfigData(LedgerConfig.class).autoRenewPeriodMaxDuration()),
                config);
    }

    /**
     * Creates the CLPR admin account with the treasury's current key, so an upgrade honors any treasury key
     * rotation since genesis.
     *
     * @param state the current state
     * @param systemContext the system context to dispatch in
     * @param config the current configuration
     */
    private void createClprAdminAccount(
            @NonNull final State state,
            @NonNull final SystemContext systemContext,
            @NonNull final Configuration config) {
        final var accountsConfig = config.getConfigData(AccountsConfig.class);
        final var accounts = state.getReadableStates(TokenService.NAME).<AccountID, Account>get(ACCOUNTS_STATE_ID);
        final var treasury = requireNonNull(accounts.get(idFactory.newAccountId(accountsConfig.treasury())));
        log.info("Creating CLPR admin account {}", idFactory.newAccountId(accountsConfig.clprAdmin()));
        dispatchClprAdminAccountCreation(
                systemContext,
                treasury.keyOrThrow(),
                new Duration(config.getConfigData(LedgerConfig.class).autoRenewPeriodMaxDuration()),
                config);
    }

    private static void dispatchClprStakingAccountCreation(
            @NonNull final SystemContext systemContext,
            @NonNull final Duration autoRenewPeriod,
            @NonNull final Configuration config) {
        systemContext.dispatchCreation(
                b -> b.memo("CLPR staking account creation record")
                        .cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                                .key(IMMUTABILITY_SENTINEL_KEY)
                                .autoRenewPeriod(autoRenewPeriod)
                                .build())
                        .build(),
                config.getConfigData(ClprConfig.class).stakingAccount());
    }

    private static void dispatchClprAdminAccountCreation(
            @NonNull final SystemContext systemContext,
            @NonNull final Key key,
            @NonNull final Duration autoRenewPeriod,
            @NonNull final Configuration config) {
        systemContext.dispatchCreation(
                b -> b.memo("CLPR admin account creation record")
                        .cryptoCreateAccount(CryptoCreateTransactionBody.newBuilder()
                                .key(key)
                                .autoRenewPeriod(autoRenewPeriod)
                                .build())
                        .build(),
                config.getConfigData(AccountsConfig.class).clprAdmin());
    }

    public boolean dispatchTransplantUpdates(final State state, final Instant now, final long currentRoundNum) {
        requireNonNull(state);
        requireNonNull(now);
        final var readableStoreFactory = new ReadableStoreFactoryImpl(state);
        final var rosterStore = readableStoreFactory.readableStore(ReadableRosterStore.class);
        final var nodeStore = readableStoreFactory.readableStore(ReadableNodeStore.class);
        final var systemContext = newSystemContext(
                now, state, dispatch -> {}, UseReservedConsensusTimes.YES, TriggerStakePeriodSideEffects.YES);
        final var network = startupNetworks.lastUsedOverrideNetwork(configProvider.getConfiguration());
        if (rosterStore.isTransplantInProgress() && network.isPresent()) {
            log.info("Roster transplant in progress, dispatching node updates for round {}", currentRoundNum - 1);
            final var overrideNodes = network.get().nodeMetadata().stream()
                    .filter(NodeMetadata::hasRosterEntry)
                    .map(NodeMetadata::rosterEntryOrThrow)
                    .map(RosterEntry::nodeId)
                    .toList();
            // Create or update the override network's registered nodes before any consensus node that may
            // associate them; while registered nodes are enabled, the override network's list is authoritative,
            // so an empty list means every registered node in state will be deleted
            final var config = configProvider.getConfiguration();
            final var overrideRegisteredNodes = network.get().registeredNodes();
            final var reconcileRegisteredNodes =
                    config.getConfigData(NodesConfig.class).registeredNodesEnabled();
            final Set<Long> consensusNodeIds = new HashSet<>(overrideNodes);
            network.get().nodeMetadata().stream()
                    .filter(NodeMetadata::hasNode)
                    .map(meta -> meta.nodeOrThrow().nodeId())
                    .forEach(consensusNodeIds::add);
            final var initialNextNodeId = readableStoreFactory
                    .readableStore(ReadableEntityIdStore.class)
                    .peekAtNextNodeId();
            LongStream.range(0, initialNextNodeId)
                    .filter(id -> nodeStore.get(id) != null)
                    .forEach(consensusNodeIds::add);
            final var initialRegisteredNodeStore =
                    readableStoreFactory.readableStore(ReadableRegisteredNodeStore.class);
            final Set<Long> overrideRegisteredNodeIds = new HashSet<>();
            for (final var registeredNode : usableRegisteredNodes(overrideRegisteredNodes, consensusNodeIds, config)) {
                final var registeredNodeId = registeredNode.registeredNodeId();
                if (initialRegisteredNodeStore.get(registeredNodeId) == null) {
                    dispatchSynthRegisteredNodeCreation(systemContext, registeredNode);
                    log.info("Registered node {} is new in override network and is being created", registeredNodeId);
                } else {
                    systemContext.dispatchAdmin(b -> b.memo("Synthetic registered node update")
                            .registeredNodeUpdate(RegisteredNodeUpdateTransactionBody.newBuilder()
                                    .registeredNodeId(registeredNodeId)
                                    .adminKey(registeredNode.adminKey())
                                    .description(registeredNode.description())
                                    .serviceEndpoint(registeredNode.serviceEndpoint())
                                    .build()));
                    log.info(
                            "Registered node {} in state is part of the override network and is being updated",
                            registeredNodeId);
                }
                overrideRegisteredNodeIds.add(registeredNodeId);
            }
            // Consensus nodes may only associate registered nodes that exist in state; and, when reconciling,
            // only those that are also in the override network (since all others are about to be deleted)
            final var associableRegisteredNodeIds = reconcileRegisteredNodes
                    ? registeredNodeIdsInState(state, overrideRegisteredNodeIds)
                    : registeredNodeIdsInState(state, nodeIdsUpToNext(state));
            final var maxAssociatedRegisteredNodes =
                    config.getConfigData(NodesConfig.class).maxAssociatedRegisteredNodes();
            for (final var meta : network.get().nodeMetadata()) {
                final var node = meta.node();
                if (node == null) {
                    continue;
                }
                final var associatedRegisteredNodes = associationsIn(
                        associableRegisteredNodeIds,
                        node.nodeId(),
                        node.associatedRegisteredNode(),
                        maxAssociatedRegisteredNodes);
                final var currentNode = nodeStore.get(node.nodeId());
                if (currentNode == null || currentNode.deleted()) {
                    // Node is new in the override roster, dispatch a node creation transaction
                    systemContext.dispatchCreation(
                            b -> b.memo("Synthetic node creation")
                                    .nodeCreate(NodeCreateTransactionBody.newBuilder()
                                            .adminKey(node.adminKey())
                                            .accountId(node.accountId())
                                            .description(node.description())
                                            .gossipEndpoint(node.gossipEndpoint())
                                            .gossipCaCertificate(node.gossipCaCertificate())
                                            .serviceEndpoint(node.serviceEndpoint())
                                            .declineReward(node.declineReward())
                                            .grpcProxyEndpoint(node.grpcProxyEndpoint())
                                            .grpcCertificateHash(node.grpcCertificateHash())
                                            .associatedRegisteredNode(associatedRegisteredNodes)
                                            .build())
                                    .build(),
                            node.nodeId());
                    log.info("Node {} is new in override network and is being created", node.nodeId());
                } else {
                    // Node is in the override roster and in current state, dispatch a node update transaction
                    final var nodeUpdate = NodeUpdateTransactionBody.newBuilder()
                            .nodeId(node.nodeId())
                            .adminKey(node.adminKey())
                            .description(node.description())
                            .gossipEndpoint(node.gossipEndpoint())
                            .gossipCaCertificate(node.gossipCaCertificate())
                            .serviceEndpoint(node.serviceEndpoint())
                            .declineReward(node.declineReward())
                            .grpcProxyEndpoint(node.grpcProxyEndpoint())
                            .grpcCertificateHash(node.grpcCertificateHash());
                    if (reconcileRegisteredNodes) {
                        nodeUpdate.associatedRegisteredNodeList(
                                new AssociatedRegisteredNodeList(associatedRegisteredNodes));
                    }
                    systemContext.dispatchAdmin(
                            b -> b.memo("Synthetic node update").nodeUpdate(nodeUpdate.build()));
                    log.info("Node {} in state is part of the override network and is being updated", node.nodeId());
                }
            }
            final var nextNodeId = readableStoreFactory
                    .readableStore(ReadableEntityIdStore.class)
                    .peekAtNextNodeId();
            for (var i = 0; i < nextNodeId; i++) {
                final long nodeId = i;
                final var existingNode = nodeStore.get(i);
                if (existingNode != null && !overrideNodes.contains(nodeId) && !existingNode.deleted()) {
                    // Node is in the current state but not in the override roster, mark it as deleted
                    systemContext.dispatchAdmin(b -> b.memo("Synthetic node deletion")
                            .nodeDelete(NodeDeleteTransactionBody.newBuilder()
                                    .nodeId(nodeId)
                                    .build()));
                    log.info("Node {} in state is not part of the override network and is being marked deleted", i);
                }
            }
            // Only after no remaining consensus node can still associate them, delete the registered nodes in
            // state that are not in the override network
            if (reconcileRegisteredNodes) {
                for (final long registeredNodeId : registeredNodeIdsInState(state, nodeIdsUpToNext(state))) {
                    if (!overrideRegisteredNodeIds.contains(registeredNodeId)) {
                        systemContext.dispatchAdmin(b -> b.memo("Synthetic registered node deletion")
                                .registeredNodeDelete(RegisteredNodeDeleteTransactionBody.newBuilder()
                                        .registeredNodeId(registeredNodeId)
                                        .build()));
                        log.info(
                                "Registered node {} in state is not part of the override network and is being deleted",
                                registeredNodeId);
                    }
                }
            }
            log.info("Roster transplant completed, node updates dispatched");
            return true;
        }
        return false;
    }

    /**
     * Returns the genesis network, if one is available.
     *
     * @param config the configuration to use
     * @return the genesis network, if available
     */
    private Optional<Network> maybeGenesisNetwork(@NonNull final Configuration config) {
        try {
            return Optional.of(startupNetworks.genesisNetworkOrThrow(config));
        } catch (IllegalStateException e) {
            log.debug("No genesis startup network available for registered nodes", e);
            return Optional.empty();
        }
    }

    /**
     * Returns the registered nodes in the given startup network list that can be created or updated with their
     * given ids; that is, those whose id is neither used by a consensus node nor by an earlier registered node
     * in the list. Returns no registered nodes if registered nodes are disabled.
     *
     * @param registeredNodes the registered nodes from a startup network
     * @param consensusNodeIds the ids already used by consensus nodes
     * @param config the configuration to use
     * @return the usable registered nodes, in list order
     */
    private static List<RegisteredNode> usableRegisteredNodes(
            @NonNull final List<RegisteredNode> registeredNodes,
            @NonNull final Set<Long> consensusNodeIds,
            @NonNull final Configuration config) {
        if (registeredNodes.isEmpty()) {
            return List.of();
        }
        if (!config.getConfigData(NodesConfig.class).registeredNodesEnabled()) {
            log.warn(
                    "Ignoring {} registered node(s) in startup network since registered nodes are disabled",
                    registeredNodes.size());
            return List.of();
        }
        final Set<Long> usedIds = new HashSet<>(consensusNodeIds);
        final List<RegisteredNode> usable = new ArrayList<>();
        for (final var registeredNode : registeredNodes) {
            final var registeredNodeId = registeredNode.registeredNodeId();
            if (usedIds.add(registeredNodeId)) {
                usable.add(registeredNode);
            } else {
                log.error(
                        "Ignoring registered node {} in startup network since its id is already used by another node",
                        registeredNodeId);
            }
        }
        return usable;
    }

    /**
     * Dispatches a synthetic creation of the given registered node with its given id.
     *
     * @param systemContext the system context to dispatch in
     * @param registeredNode the registered node to create
     */
    private static void dispatchSynthRegisteredNodeCreation(
            @NonNull final SystemContext systemContext, @NonNull final RegisteredNode registeredNode) {
        systemContext.dispatchCreation(
                b -> b.memo("Synthetic registered node creation")
                        .registeredNodeCreate(RegisteredNodeCreateTransactionBody.newBuilder()
                                .adminKey(registeredNode.adminKey())
                                .description(registeredNode.description())
                                .serviceEndpoint(registeredNode.serviceEndpoint())
                                .build())
                        .build(),
                registeredNode.registeredNodeId());
    }

    /**
     * Returns every id a consensus or registered node in the given state could have; that is, all ids
     * less than the next node id.
     *
     * @param state the state to read from
     * @return the possible node ids, in ascending order
     */
    private static List<Long> nodeIdsUpToNext(@NonNull final State state) {
        final var nextNodeId = new ReadableStoreFactoryImpl(state)
                .readableStore(ReadableEntityIdStore.class)
                .peekAtNextNodeId();
        return LongStream.range(0, nextNodeId).boxed().toList();
    }

    /**
     * Returns the given candidate ids that are ids of registered nodes in the given state.
     *
     * @param state the state to read from
     * @param candidateIds the candidate registered node ids
     * @return the ids of registered nodes in state, in ascending order
     */
    private static SortedSet<Long> registeredNodeIdsInState(
            @NonNull final State state, @NonNull final Collection<Long> candidateIds) {
        if (candidateIds.isEmpty()) {
            return Collections.emptySortedSet();
        }
        final var registeredNodeStore =
                new ReadableStoreFactoryImpl(state).readableStore(ReadableRegisteredNodeStore.class);
        return candidateIds.stream()
                .filter(id -> registeredNodeStore.get(id) != null)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * Returns the given consensus node's associations with registered nodes, dropping (with a warning) any
     * association with a registered node not in the given set, any duplicate association, and any association
     * past the given maximum; so a consensus node is never left uncreated or un-updated just because its startup
     * network entry has an association the node create and update handlers would reject.
     *
     * @param registeredNodeIds the ids of the registered nodes that may be associated
     * @param nodeId the consensus node id
     * @param associations the consensus node's associations from the startup network
     * @param maxAssociations the maximum number of associations a consensus node may have
     * @return the first {@code maxAssociations} distinct associations with registered nodes in the given set,
     * in their original order
     */
    private static List<Long> associationsIn(
            @NonNull final Set<Long> registeredNodeIds,
            final long nodeId,
            @NonNull final List<Long> associations,
            final int maxAssociations) {
        final var present =
                associations.stream().filter(registeredNodeIds::contains).toList();
        if (present.size() < associations.size()) {
            log.warn(
                    "Dropping association(s) of node{} with missing registered node(s) {}",
                    nodeId,
                    associations.stream()
                            .filter(id -> !registeredNodeIds.contains(id))
                            .toList());
        }
        final var distinct = present.stream().distinct().toList();
        if (distinct.size() < present.size()) {
            log.warn("Dropping duplicate association(s) of node{} in {}", nodeId, present);
        }
        if (distinct.size() > maxAssociations) {
            log.warn(
                    "Dropping association(s) of node{} with registered node(s) {} past the maximum of {}",
                    nodeId,
                    distinct.subList(maxAssociations, distinct.size()),
                    maxAssociations);
            return distinct.subList(0, maxAssociations);
        }
        return distinct;
    }

    private void maybeWriteGenesisTssPrivateKeys(@NonNull final Configuration config) {
        requireNonNull(config);
        try {
            final var network = startupNetworks.genesisNetworkOrThrow(config);
            if (!TssStartupNetworks.shouldImportTssMetadata(network, config)) {
                return;
            }
            log.warn("Writing dev-only local TSS private keys from startup network JSON");
            TssStartupNetworks.writePrivateKeys(
                    network, config, networkInfo.selfNodeInfo().nodeId());
        } catch (IllegalStateException e) {
            log.debug("No genesis startup network available for TSS private key bootstrap", e);
        }
    }

    /**
     * Defines an update based on a new representation of one or more system entities within a context.
     *
     * @param <T> the type of the update representation
     */
    @FunctionalInterface
    private interface AutoUpdate<T> {
        void doUpdate(@NonNull SystemContext systemContext, @NonNull T update);
    }

    /**
     * Process object encapsulating the automatic update of a system entity. Attempts to parse a
     * representation of an update from a given file and then apply it within a system context
     * using the given {@link AutoUpdate} function.
     *
     * @param updateFileName the name of the upgrade file
     * @param updateParser the function to parse the upgrade file
     * @param <T> the type of the update representation
     */
    private record AutoEntityUpdate<T>(
            @NonNull AutoUpdate<T> autoUpdate,
            @NonNull String updateFileName,
            @NonNull Function<InputStream, T> updateParser) {
        /**
         * Attempts to update the system file using the given system context if the corresponding upgrade file is
         * present at the given location and can be parsed with this update's parser.
         *
         * @return whether the upgrade file was present and parsed, so its update was attempted
         */
        boolean tryIfPresent(@NonNull final String postUpgradeLoc, @NonNull final SystemContext systemContext) {
            final var path = Paths.get(postUpgradeLoc, updateFileName);
            if (!Files.exists(path)) {
                log.info(
                        "No post-upgrade file for {} found at {}, not updating", updateFileName, path.toAbsolutePath());
                return false;
            }
            T update = null;
            try (final var fin = Files.newInputStream(path)) {
                try {
                    update = updateParser.apply(fin);
                } catch (Exception e) {
                    log.error("Failed to parse update file at {}", path.toAbsolutePath(), e);
                    return false;
                }
            } catch (IOException e) {
                if (update == null) {
                    log.error("Failed to read update file at {}", path.toAbsolutePath(), e);
                    return false;
                }
                // A failure to close the file after parsing it does not invalidate the parsed update
                log.warn("Failed to close update file at {}, applying its parsed update", path.toAbsolutePath(), e);
            }
            // Dispatch only after the file is closed, so every node that parsed the file dispatches its update
            // exactly once, whatever happens on close
            log.info("Dispatching synthetic update based on contents of {}", path.toAbsolutePath());
            autoUpdate.doUpdate(systemContext, update);
            return true;
        }
    }

    /**
     * Returns the first consensus time reserved for system work before the given event or user transaction. While
     * genesis work is pending, the reservation steps further back to make room for creating the system entities.
     *
     * @param firstEventTime the timestamp of the first event in the current round
     */
    public Instant firstReservedSystemTimeFor(@NonNull final Instant firstEventTime) {
        requireNonNull(firstEventTime);
        final var config = configProvider.getConfiguration();
        final var consensusConfig = config.getConfigData(ConsensusConfig.class);
        return firstEventTime
                // Avoid overlap with a possible user transaction first in the event
                .minusNanos(1)
                // Avoid overlap with possible preceding records of this user transaction
                .minusNanos(consensusConfig.handleMaxPrecedingRecords())
                // Then back up to the first reserved system transaction time
                .minusNanos(config.getConfigData(SchedulingConfig.class).reservedSystemTxnNanos())
                // And at genesis, further step back to accommodate creating system entities
                .minusNanos(
                        isGenesisWorkPending()
                                ? (int) config.getConfigData(HederaConfig.class).firstUserEntity()
                                : 0);
    }

    /**
     * Whether genesis work is still pending in the current round. Unlike how this process started, this is the same on
     * every node, so reserved consensus times derived from it are deterministic.
     */
    private boolean isGenesisWorkPending() {
        return switch (streamMode) {
            case RECORDS -> Instant.EPOCH.equals(blockRecordManager.consTimeOfLastHandledTxn());
            case BLOCKS, BOTH -> blockStreamManager.pendingWork() == GENESIS_WORK;
        };
    }

    /**
     * Returns the next unused reserved consensus time before the given event or user transaction.
     * Leaves room for a preceding stake update and never enters the user's preceding-record window.
     */
    public Instant nextReservedSystemTimeFor(@NonNull final Instant before) {
        final var firstReserved = firstReservedSystemTimeFor(before);
        final var lastUsed = streamMode == RECORDS
                ? blockRecordManager.lastUsedConsensusTime()
                : blockStreamManager.lastUsedConsensusTime();
        final var afterLastUsed = lastUsed.plusNanos(MAX_NANOS_PER_SYSTEM_DISPATCH);
        final var next = firstReserved.isAfter(afterLastUsed) ? firstReserved : afterLastUsed;
        if (next.isAfter(lastReservedSystemTimeFor(before))) {
            throw new IllegalStateException("No reserved consensus time remains before " + before);
        }
        return next;
    }

    /**
     * Returns the id of a system-initiated transaction at the given consensus time. Like every system dispatch, it
     * uses the next dispatch nonce, so block stream consumers never mistake it for a transaction from an event.
     *
     * @param consensusTime the consensus time of the transaction
     * @return the transaction id
     */
    public TransactionID nextSystemTransactionIdAt(@NonNull final Instant consensusTime) {
        requireNonNull(consensusTime);
        final var systemAdmin = configProvider
                .getConfiguration()
                .getConfigData(AccountsConfig.class)
                .systemAdmin();
        return TransactionID.newBuilder()
                .accountID(idFactory.newAccountId(systemAdmin))
                .transactionValidStart(asTimestamp(consensusTime))
                .nonce(nextDispatchNonce++)
                .build();
    }

    private Instant lastReservedSystemTimeFor(final Instant before) {
        return before.minusNanos(1)
                .minusNanos(configProvider
                        .getConfiguration()
                        .getConfigData(ConsensusConfig.class)
                        .handleMaxPrecedingRecords());
    }

    /**
     * Whether a context for system transactions should use reserved prior consensus times, or pick up from
     * the time given to the transaction context factory.
     */
    @VisibleForTesting
    enum UseReservedConsensusTimes {
        YES,
        NO
    }

    /**
     * Whether the dispatches in a context for system transactions should trigger stake period boundary
     * side effects.
     */
    @VisibleForTesting
    enum TriggerStakePeriodSideEffects {
        YES,
        NO
    }

    @VisibleForTesting
    SystemContext newSystemContext(
            @NonNull final Instant now,
            @NonNull final State state,
            @NonNull final Consumer<Dispatch> onSuccess,
            @NonNull final UseReservedConsensusTimes useReservedConsensusTimes,
            @NonNull final TriggerStakePeriodSideEffects triggerStakePeriodSideEffects) {
        final var config = configProvider.getConfiguration();
        final boolean useReserved = useReservedConsensusTimes == UseReservedConsensusTimes.YES;
        final var firstConsTime = useReserved ? nextReservedSystemTimeFor(now) : now;
        final boolean applyStakePeriodSideEffects = triggerStakePeriodSideEffects == TriggerStakePeriodSideEffects.YES;
        // The number of dispatches we can do in this context is determined by the number of available consensus times,
        // where each dispatch also has an earlier nanosecond free for a preceding NODE_STAKE_UPDATE if this context is
        // applying stake period side effects
        final long availableNanos = useReserved
                ? java.time.Duration.between(firstConsTime, lastReservedSystemTimeFor(now))
                        .toNanos()
                : 0;
        final int nanosPerDispatch = applyStakePeriodSideEffects ? MAX_NANOS_PER_SYSTEM_DISPATCH : 1;
        final var remainingDispatches = new AtomicInteger(1 + (int) (availableNanos / nanosPerDispatch));
        final AtomicReference<Instant> nextConsTime = new AtomicReference<>(firstConsTime);
        final var systemAdminId = idFactory.newAccountId(
                config.getConfigData(AccountsConfig.class).systemAdmin());
        // Use whatever node happens to be first in the address book as the "creator"
        final var creatorInfo = networkInfo.addressBook().getFirst();
        final var validDuration =
                new Duration(config.getConfigData(HederaConfig.class).transactionMaxValidDuration());

        return new SystemContext() {
            @Override
            public boolean hasDispatchesRemaining() {
                return remainingDispatches.get() > 0;
            }

            @Override
            public void dispatchAdmin(@NonNull final Consumer<TransactionBody.Builder> spec) {
                requireNonNull(spec);
                final var builder = TransactionBody.newBuilder()
                        .transactionValidDuration(validDuration)
                        .transactionID(TransactionID.newBuilder()
                                .accountID(systemAdminId)
                                .transactionValidStart(asTimestamp(now()))
                                .nonce(nextDispatchNonce++)
                                .build());
                spec.accept(builder);
                final var body = builder.build();
                final var output = dispatch(body, 0, triggerStakePeriodSideEffects);
                final var statuses = output.preferredRecordSource().identifiedReceipts().stream()
                        .map(RecordSource.IdentifiedReceipt::receipt)
                        .map(TransactionReceipt::status)
                        .toList();
                if (!SUCCESSES.containsAll(statuses)) {
                    log.warn("Failed to dispatch system transaction {} - {}", body, statuses);
                }
            }

            @Override
            public void dispatchCreation(@NonNull final Consumer<TransactionBody.Builder> spec, final long entityNum) {
                requireNonNull(spec);
                final var builder = TransactionBody.newBuilder()
                        .transactionValidDuration(validDuration)
                        .transactionID(TransactionID.newBuilder()
                                .accountID(systemAdminId)
                                .transactionValidStart(asTimestamp(now()))
                                .nonce(nextDispatchNonce++)
                                .build());
                spec.accept(builder);
                dispatchCreation(builder.build(), entityNum);
            }

            @Override
            public void dispatchCreation(@NonNull final TransactionBody body, final long entityNum) {
                requireNonNull(body);
                dispatch(body, entityNum, triggerStakePeriodSideEffects);
            }

            @NonNull
            @Override
            public Configuration configuration() {
                return config;
            }

            @NonNull
            @Override
            public NetworkInfo networkInfo() {
                return networkInfo;
            }

            @NonNull
            @Override
            public Instant now() {
                return nextConsTime.get();
            }

            private HandleOutput dispatch(
                    @NonNull final TransactionBody body,
                    final long entityNum,
                    @NonNull final TriggerStakePeriodSideEffects triggerStakePeriodSideEffects) {
                if (remainingDispatches.decrementAndGet() < 0) {
                    throw new IllegalStateException("No more dispatches remaining in the system context");
                }
                final boolean applyStakePeriodSideEffects =
                        triggerStakePeriodSideEffects == TriggerStakePeriodSideEffects.YES;
                final int maxNanosUsed = applyStakePeriodSideEffects ? MAX_NANOS_PER_SYSTEM_DISPATCH : 1;
                final var now = nextConsTime.getAndUpdate(then -> then.plusNanos(maxNanosUsed));
                if (streamMode != BLOCKS) {
                    blockRecordManager.startUserTransaction(now, state);
                }
                final var handleOutput = executeSystem(
                        state,
                        now,
                        creatorInfo,
                        systemAdminId,
                        body,
                        entityNum,
                        onSuccess,
                        applyStakePeriodSideEffects);
                if (streamMode != BLOCKS) {
                    final var records = handleOutput.recordSourceOrThrow().precomputedRecords();
                    blockRecordManager.endUserTransaction(records.stream(), state);
                }
                if (streamMode != RECORDS) {
                    blockStreamManager.writeSavepointItems(
                            handleOutput.blockRecordSourceOrThrow().blockItems(),
                            handleOutput.lastAssignedConsensusTime());
                }
                return handleOutput;
            }
        };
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
     * @param now the time to execute the transaction at
     * @param creatorInfo the node info of the creator of the transaction
     * @param payerId the payer of the transaction
     * @param body the transaction to execute
     * @param nextEntityNum if not zero, the next entity number to use for the transaction
     * @param onSuccess the action to take after the transaction is successfully dispatched
     * @param applyStakePeriodSideEffects the flag indicating if this is a genesis transaction
     * @return the stream output from executing the transaction
     */
    private HandleOutput executeSystem(
            @NonNull final State state,
            @NonNull final Instant now,
            @NonNull final NodeInfo creatorInfo,
            @NonNull final AccountID payerId,
            @NonNull final TransactionBody body,
            final long nextEntityNum,
            @NonNull final Consumer<Dispatch> onSuccess,
            final boolean applyStakePeriodSideEffects) {
        final var parentTxn =
                parentTxnFactory.createSystemTxn(state, creatorInfo, now, INTERNAL_TRANSACTION, payerId, body);
        parentTxn.initBaseBuilder(exchangeRateManager.exchangeRates());
        final var createMetadata = new HandleContext.DispatchMetadata(SYSTEM_TXN_CREATION_ENTITY_NUM, nextEntityNum);
        createMetadata.putMetadata(INTERNAL_SYSTEM_TRANSACTION, true);
        try {
            // Fee computation for this dispatch (and advancing the stake period) can itself throw, e.g. if the
            // currently active simple fee schedule cannot price this system transaction's own functionality; that
            // must fail only this one system transaction, not propagate past this try
            final var dispatch = parentTxnFactory.createDispatch(
                    parentTxn, parentTxn.baseBuilder(), ignore -> true, NODE, createMetadata);
            stakePeriodChanges.advanceTimeTo(parentTxn, applyStakePeriodSideEffects);
            WritableSingletonState<EntityNumber> controlledNum =
                    dispatch.stack().getWritableStates(EntityIdService.NAME).getSingleton(ENTITY_ID_STATE_ID);
            final var prevEntityNum = requireNonNull(controlledNum.get()).number();
            if (nextEntityNum != 0) {
                controlledNum.put(new EntityNumber(nextEntityNum - 1));
            }

            dispatchProcessor.processDispatch(dispatch);
            final boolean isSuccess =
                    SUCCESSES.contains(dispatch.streamBuilder().status());
            if (!isSuccess) {
                log.error(
                        "Failed to dispatch system transaction {}{} - {}",
                        body,
                        nextEntityNum == 0 ? "" : (" for entity #" + nextEntityNum),
                        dispatch.streamBuilder().status());
            } else {
                onSuccess.accept(dispatch);
            }

            if (nextEntityNum != 0) {
                controlledNum.put(new EntityNumber(prevEntityNum));
            }

            dispatch.stack().commitFullStack();
            final var handleOutput = parentTxn
                    .stack()
                    .buildHandleOutput(
                            parentTxn.consensusNow(), exchangeRateManager.exchangeRates(), currentBlockNumber());
            recordCache.addRecordSource(
                    creatorInfo.nodeId(),
                    parentTxn.txnInfo().transactionID(),
                    HederaRecordCache.DueDiligenceFailure.NO,
                    handleOutput.preferredRecordSource());
            return handleOutput;
        } catch (final Exception e) {
            log.error("{} - exception thrown while handling system transaction", ALERT_MESSAGE, e);
            resyncAfterAbandonedTransaction(state);
            return failInvalidStreamItems(parentTxn, exchangeRateManager.exchangeRates(), streamMode, recordCache);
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
            log.error("{} - exception thrown while resyncing after an abandoned transaction", ALERT_MESSAGE, e);
        }
    }

    private @Nullable Long currentBlockNumber() {
        return streamMode == BLOCKS ? blockStreamManager.blockNo() : null;
    }

    private static Bytes parseSimpleFeesSchedules(@NonNull final InputStream in) {
        try {
            final var bytes = in.readAllBytes();
            final var feeSchedules = V0490FileSchema.parseSimpleFeesSchedules(bytes);
            return FeeSchedule.PROTOBUF.toBytes(feeSchedules);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Bytes parseThrottles(@NonNull final InputStream in) {
        try {
            final var json = new String(in.readAllBytes());
            return Bytes.wrap(V0490FileSchema.parseThrottleDefinitions(json));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Bytes parseConfig(@NonNull String purpose, @NonNull final InputStream in) {
        try {
            final var content = new String(in.readAllBytes());
            return parseConfigList(purpose, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<Long, Key> parseNodeAdminKeys(@NonNull final InputStream in) {
        try {
            final var json = new String(in.readAllBytes());
            return V053AddressBookSchema.parseEd25519NodeAdminKeys(json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
