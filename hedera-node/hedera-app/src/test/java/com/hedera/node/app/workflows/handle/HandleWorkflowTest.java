// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle;

import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.ENDPOINT_MANIFEST_RECONCILIATION;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.GENESIS_INITIALIZATION;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.UPGRADE_INITIALIZATION;
import static com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason.UPGRADE_ROSTER_RECONCILIATION;
import static com.hedera.hapi.util.HapiUtils.asTimestamp;
import static com.hedera.hapi.util.HapiUtils.endpointFor;
import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.POST_UPGRADE_WORK;
import static com.hedera.node.app.hints.schemas.V059HintsSchema.ACTIVE_HINTS_CONSTRUCTION_STATE_ID;
import static com.hedera.node.app.history.schemas.V071HistorySchema.ACTIVE_PROOF_CONSTRUCTION_STATE_ID;
import static com.hedera.node.app.history.schemas.V071HistorySchema.LEDGER_ID_STATE_ID;
import static com.hedera.node.app.history.schemas.V071HistorySchema.NEXT_PROOF_CONSTRUCTION_STATE_ID;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.node.app.service.addressbook.impl.schemas.V053AddressBookSchema.NODES_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.ENDPOINT_MANIFEST_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.LEDGER_CONFIGURATION_STATE_ID;
import static com.hedera.node.app.service.entityid.impl.schemas.V0490EntityIdSchema.ENTITY_ID_STATE_ID;
import static com.hedera.node.app.service.entityid.impl.schemas.V0590EntityIdSchema.ENTITY_COUNTS_STATE_ID;
import static com.hedera.node.app.service.entityid.impl.schemas.V0730EntityIdSchema.HIGHEST_NODE_ID_STATE_ID;
import static com.hedera.node.app.service.file.impl.schemas.V0490FileSchema.FILES_STATE_ID;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.STAKING_INFOS_STATE_ID;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.STAKING_NETWORK_REWARDS_STATE_ID;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.SCHEDULED;
import static com.hedera.node.app.workflows.handle.TransactionType.ORDINARY_TRANSACTION;
import static com.hedera.node.app.workflows.handle.dispatch.ChildDispatchFactory.getTxnInfoFrom;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.BOTH;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;
import static org.hiero.consensus.platformstate.PlatformStateService.NAME;
import static org.hiero.consensus.roster.RosterStateId.ROSTERS_STATE_ID;
import static org.hiero.consensus.roster.RosterStateId.ROSTER_STATE_STATE_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.input.EventHeader;
import com.hedera.hapi.block.stream.input.ParentEventReference;
import com.hedera.hapi.block.stream.output.SingletonUpdateChange;
import com.hedera.hapi.block.stream.output.StateChange;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.hapi.node.base.AccountAmount;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.FileID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.Transaction;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.base.TransferList;
import com.hedera.hapi.node.state.addressbook.Node;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifestConstruction;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.state.common.EntityNumber;
import com.hedera.hapi.node.state.entity.EntityCounts;
import com.hedera.hapi.node.state.file.File;
import com.hedera.hapi.node.state.hints.CRSStage;
import com.hedera.hapi.node.state.hints.CRSState;
import com.hedera.hapi.node.state.hints.HintsConstruction;
import com.hedera.hapi.node.state.hints.HintsScheme;
import com.hedera.hapi.node.state.hints.NodePartyId;
import com.hedera.hapi.node.state.hints.PreprocessedKeys;
import com.hedera.hapi.node.state.history.History;
import com.hedera.hapi.node.state.history.HistoryProof;
import com.hedera.hapi.node.state.history.HistoryProofConstruction;
import com.hedera.hapi.node.state.history.ProofNodeWeight;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.hapi.node.state.roster.RosterState;
import com.hedera.hapi.node.state.roster.RoundRosterPair;
import com.hedera.hapi.node.state.token.NetworkStakingRewards;
import com.hedera.hapi.node.token.CryptoTransferTransactionBody;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.node.transaction.TransactionRecord;
import com.hedera.hapi.platform.event.EventCore;
import com.hedera.hapi.platform.event.EventDescriptor;
import com.hedera.hapi.platform.state.PlatformState;
import com.hedera.hapi.services.auxiliary.clpr.ClprMaintenanceReason;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.impl.BlockStreamBuilder;
import com.hedera.node.app.blocks.impl.BoundaryStateChangeListener;
import com.hedera.node.app.blocks.impl.ImmediateStateChangeListener;
import com.hedera.node.app.blocks.impl.streaming.BlockBufferService;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.hints.HintsLibrary;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.hints.WritableHintsStore;
import com.hedera.node.app.hints.impl.HintsContext;
import com.hedera.node.app.hints.impl.HintsGenerationWeights;
import com.hedera.node.app.hints.impl.HintsServiceFixtures;
import com.hedera.node.app.hints.impl.HintsSigningMetrics;
import com.hedera.node.app.hints.impl.OnHintsFinished;
import com.hedera.node.app.hints.impl.WritableHintsStoreImpl;
import com.hedera.node.app.hints.schemas.V059HintsSchema;
import com.hedera.node.app.hints.schemas.V060HintsSchema;
import com.hedera.node.app.hints.schemas.V079HintsSchema;
import com.hedera.node.app.history.HistoryService;
import com.hedera.node.app.history.WritableHistoryStore;
import com.hedera.node.app.history.impl.OnProofFinished;
import com.hedera.node.app.quiescence.QuiescenceController;
import com.hedera.node.app.records.BlockRecordService;
import com.hedera.node.app.records.impl.BlockRecordManagerImpl;
import com.hedera.node.app.records.impl.WrappedRecordBlockHashMigration;
import com.hedera.node.app.service.addressbook.AddressBookService;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.node.app.service.entityid.EntityIdFactory;
import com.hedera.node.app.service.entityid.EntityIdService;
import com.hedera.node.app.service.file.FileService;
import com.hedera.node.app.service.file.impl.FileServiceImpl;
import com.hedera.node.app.service.roster.RosterService;
import com.hedera.node.app.service.schedule.ExecutableTxn;
import com.hedera.node.app.service.schedule.ExecutableTxnIterator;
import com.hedera.node.app.service.schedule.ScheduleService;
import com.hedera.node.app.service.token.TokenService;
import com.hedera.node.app.service.token.impl.handlers.staking.StakeInfoHelper;
import com.hedera.node.app.service.token.impl.handlers.staking.StakePeriodManager;
import com.hedera.node.app.services.NodeFeeManager;
import com.hedera.node.app.services.NodeRewardManager;
import com.hedera.node.app.services.ServicesRegistry;
import com.hedera.node.app.spi.AppContext;
import com.hedera.node.app.spi.fixtures.util.LogCaptor;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.metrics.StoreMetricsService;
import com.hedera.node.app.spi.migrate.StartupNetworks;
import com.hedera.node.app.spi.records.SelfNodeAccountIdManager;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.app.state.HederaRecordCache;
import com.hedera.node.app.state.SingleTransactionRecord;
import com.hedera.node.app.state.recordcache.BlockRecordSource;
import com.hedera.node.app.state.recordcache.LegacyListRecordSource;
import com.hedera.node.app.throttle.CongestionMetrics;
import com.hedera.node.app.throttle.ThrottleServiceManager;
import com.hedera.node.app.tss.PreparedTssHandoff;
import com.hedera.node.app.tss.TssBlockHashSigner;
import com.hedera.node.app.workflows.OpWorkflowMetrics;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.clpr.ClprEndpointManifestReconciler;
import com.hedera.node.app.workflows.clpr.ClprHapiTlsEndpoint;
import com.hedera.node.app.workflows.clpr.ClprSubmissions;
import com.hedera.node.app.workflows.handle.cache.CacheWarmer;
import com.hedera.node.app.workflows.handle.record.MigrationRootHashSubmissions;
import com.hedera.node.app.workflows.handle.record.SystemTransactions;
import com.hedera.node.app.workflows.handle.stack.SavepointStackImpl;
import com.hedera.node.app.workflows.handle.steps.HollowAccountCompletions;
import com.hedera.node.app.workflows.handle.steps.ParentTxn;
import com.hedera.node.app.workflows.handle.steps.ParentTxnFactory;
import com.hedera.node.app.workflows.handle.steps.StakePeriodChanges;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.node.config.types.BlockStreamWriterMode;
import com.hedera.node.config.types.StreamMode;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.platform.system.InitTrigger;
import com.swirlds.state.State;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.state.spi.CommittableWritableStates;
import com.swirlds.state.spi.ReadableKVState;
import com.swirlds.state.spi.ReadableSingletonState;
import com.swirlds.state.spi.ReadableStates;
import com.swirlds.state.spi.WritableSingletonState;
import com.swirlds.state.spi.WritableStates;
import com.swirlds.state.test.fixtures.FunctionWritableSingletonState;
import com.swirlds.state.test.fixtures.MapWritableKVState;
import com.swirlds.state.test.fixtures.MapWritableStates;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import javax.inject.Provider;
import org.apache.logging.log4j.LogManager;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.test.fixtures.CryptoRandomUtils;
import org.hiero.consensus.main.model.ConsensusEvent;
import org.hiero.consensus.main.model.EventDescriptorWrapper;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.Round;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.model.transaction.TransactionWrapper;
import org.hiero.consensus.platformstate.V0540PlatformStateSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;

@ExtendWith(MockitoExtension.class)
class HandleWorkflowTest {

    private static final Instant NOW = Instant.ofEpochSecond(1_234_567L, 890);
    private static final Timestamp BLOCK_TIME = new Timestamp(1_234_567L, 890);

    @Mock
    private HintsService hintsService;

    @Mock
    private EventDescriptorWrapper wrapper;

    @Mock
    private QuiescenceController quiescenceController;

    @Mock
    private BlockHashSigner blockHashSigner;

    @Mock
    private HistoryService historyService;

    @Mock
    private NetworkInfo networkInfo;

    @Mock
    private StakePeriodChanges stakePeriodChanges;

    @Mock
    private DispatchProcessor dispatchProcessor;

    @Mock
    private StakePeriodManager stakePeriodManager;

    @Mock
    private ConfigProvider configProvider;

    @Mock
    private BlockRecordManagerImpl blockRecordManager;

    @Mock
    private BlockStreamManager blockStreamManager;

    @Mock
    private CacheWarmer cacheWarmer;

    @Mock
    private ScheduleService scheduleService;

    @Mock
    private ImmediateStateChangeListener immediateStateChangeListener;

    @Mock
    private BoundaryStateChangeListener boundaryStateChangeListener;

    @Mock
    private OpWorkflowMetrics opWorkflowMetrics;

    @Mock
    private ThrottleServiceManager throttleServiceManager;

    @Mock
    private InitTrigger initTrigger;

    @Mock
    private HollowAccountCompletions hollowAccountCompletions;

    @Mock
    private SystemTransactions systemTransactions;

    @Mock
    private HederaRecordCache recordCache;

    @Mock
    private ExchangeRateManager exchangeRateManager;

    @Mock
    private VirtualMapState state;

    @Mock
    private Round round;

    @Mock
    private ConsensusEvent event;

    @Mock
    private StakeInfoHelper stakeInfoHelper;

    @Mock
    private ClprEndpointManifestReconciler clprEndpointManifestReconciler;

    private final AtomicInteger clprEndpointManifestReconcilerProviderCalls = new AtomicInteger();

    @Mock
    private ParentTxnFactory parentTxnFactory;

    @Mock
    private CongestionMetrics congestionMetrics;

    @Mock
    private NodeRewardManager nodeRewardManager;

    @Mock
    private BlockBufferService blockBufferService;

    @Mock
    private DiskSpaceGate diskSpaceGate;

    @Mock
    private ReadableSingletonState<Object> platformStateReadableSingletonState;

    @Mock
    private PlatformState platformState;

    @Mock
    private NodeFeeManager nodeFeeManager;

    @Mock
    private FileServiceImpl fileService;

    @Mock
    private ServicesRegistry servicesRegistry;

    @Mock
    private StartupNetworks startupNetworks;

    @Mock
    private SelfNodeAccountIdManager selfNodeAccountIdManager;

    @Mock
    private WrappedRecordBlockHashMigration wrappedRecordBlockHashMigration;

    @Mock
    private MigrationRootHashSubmissions migrationRootHashSubmissions;

    @Mock
    private AppContext appContext;

    @Mock
    private EntityIdFactory entityIdFactory;

    @Mock
    private NodeInfo creatorInfo;

    private HandleWorkflow subject;

    @BeforeEach
    void setUp() {
        clprEndpointManifestReconcilerProviderCalls.set(0);
        final ReadableStates readableStates = mock(ReadableStates.class);
        final ReadableSingletonState singletonState = mock(ReadableSingletonState.class);
        lenient()
                .when(singletonState.get())
                .thenReturn(PlatformState.newBuilder()
                        .creationSoftwareVersion(
                                SemanticVersion.newBuilder().minor(1).build())
                        .build());
        lenient().when(state.getReadableStates(NAME)).thenReturn(readableStates);
        lenient()
                .when(readableStates.getSingleton(V0540PlatformStateSchema.PLATFORM_STATE_STATE_ID))
                .thenReturn(singletonState);

        // Mock BlockInfo readable state needed by handleRound's jumpstart voting check
        final ReadableStates blockRecordReadableStates = mock(ReadableStates.class);
        final ReadableSingletonState<BlockInfo> blockInfoSingleton = mock(ReadableSingletonState.class);
        lenient().when(blockInfoSingleton.get()).thenReturn(BlockInfo.DEFAULT);
        lenient().when(blockRecordReadableStates.getSingleton(BLOCKS_STATE_ID)).thenReturn((ReadableSingletonState)
                blockInfoSingleton);
        lenient().when(state.getReadableStates(BlockRecordService.NAME)).thenReturn(blockRecordReadableStates);
    }

    @Test
    void doesntSkipEventWithMissingCreator() {
        final var presentCreatorId = NodeId.of(1L);
        final var missingCreatorId = NodeId.of(2L);
        final var eventFromPresentCreator = mock(ConsensusEvent.class);
        final var eventFromMissingCreator = mock(ConsensusEvent.class);
        given(round.getConsensusEvents())
                .willAnswer(_ -> List.of(eventFromMissingCreator, eventFromPresentCreator))
                .willAnswer(_ -> List.of(eventFromMissingCreator, eventFromPresentCreator));
        given(eventFromPresentCreator.getCreatorId()).willReturn(presentCreatorId);
        given(eventFromMissingCreator.getCreatorId()).willReturn(missingCreatorId);
        given(networkInfo.nodeInfo(presentCreatorId.id())).willReturn(mock(NodeInfo.class));
        given(networkInfo.nodeInfo(missingCreatorId.id())).willReturn(null);
        given(eventFromPresentCreator.getTransactions()).willReturn(emptyList());
        given(eventFromMissingCreator.getTransactions()).willReturn(emptyList());
        given(round.getConsensusTimestamp()).willReturn(Instant.ofEpochSecond(12345L));
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(NOW);

        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());

        subject.handleRound(state, round, txns -> {});

        verify(eventFromPresentCreator).getTransactions();
        verify(eventFromMissingCreator).getTransactions();
        verify(recordCache).resetRoundReceipts();
        verify(recordCache)
                .commitReceipts(any(), any(), same(immediateStateChangeListener), same(blockStreamManager), any());
    }

    @Test
    void writesEachMigrationStateChangeWithBlockTimestamp() {
        given(round.getConsensusEvents()).willAnswer(_ -> List.of(event));
        given(event.getCreatorId()).willReturn(NodeId.of(0));
        given(event.getAllParents()).willReturn(List.of(wrapper));
        given(event.getConsensusTimestamp()).willReturn(NOW);
        given(systemTransactions.firstReservedSystemTimeFor(any())).willReturn(NOW);
        final var firstBuilder = StateChanges.newBuilder().stateChanges(List.of(StateChange.DEFAULT));
        final var secondBuilder =
                StateChanges.newBuilder().stateChanges(List.of(StateChange.DEFAULT, StateChange.DEFAULT));
        final var builders = List.of(firstBuilder, secondBuilder);
        givenSubjectWith(BOTH, BlockStreamWriterMode.FILE, builders);

        subject.handleRound(state, round, txns -> {});

        builders.forEach(builder -> verify(blockStreamManager)
                .writeItem(BlockItem.newBuilder()
                        .stateChanges(builder.consensusTimestamp(BLOCK_TIME).build())
                        .build()));
    }

    @Test
    void currentBlockNumberUsesRecordBlockNumberInRecordsMode() throws Exception {
        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());

        final var method = HandleWorkflow.class.getDeclaredMethod("currentBlockNumber");
        method.setAccessible(true);

        assertNull(method.invoke(subject));
        verify(blockStreamManager, never()).blockNo();
        verify(blockRecordManager, never()).blockNo();
    }

    @Test
    void currentBlockNumberUsesBlockStreamNumberInBlocksMode() throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        given(blockStreamManager.blockNo()).willReturn(123L);

        final var method = HandleWorkflow.class.getDeclaredMethod("currentBlockNumber");
        method.setAccessible(true);

        assertEquals(123L, method.invoke(subject));
        verify(blockStreamManager).blockNo();
        verify(blockRecordManager, never()).blockNo();
    }

    @Test
    void disabledClprDoesNotInstantiateEndpointManifestReconciler() throws Exception {
        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList(), Map.of("clpr.enabled", "false"));

        for (final var methodName : List.of("reconcileClprEndpointManifest", "pruneClprEndpointManifestOnUpgrade")) {
            final var reconcile = methodName.equals("reconcileClprEndpointManifest");
            final var method = reconcile
                    ? HandleWorkflow.class.getDeclaredMethod(
                            methodName, com.swirlds.state.State.class, Instant.class, Instant.class)
                    : HandleWorkflow.class.getDeclaredMethod(methodName, com.swirlds.state.State.class, Instant.class);
            method.setAccessible(true);
            if (reconcile) {
                method.invoke(subject, state, NOW, NOW);
            } else {
                method.invoke(subject, state, NOW);
            }
        }

        assertEquals(0, clprEndpointManifestReconcilerProviderCalls.get());
    }

    @Test
    void failedPostUpgradeSetupStaysPendingWithoutDroppingTheTransaction() {
        given(blockStreamManager.pendingWork()).willReturn(POST_UPGRADE_WORK);
        willThrow(new IllegalStateException("No reserved consensus time remains"))
                .given(systemTransactions)
                .doPostUpgradeSetup(any(), any());
        final var txn = new TransactionWrapper(com.hedera.pbj.runtime.io.buffer.Bytes.EMPTY);
        txn.setConsensusTimestamp(NOW);
        given(event.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(event.getAllParents()).willReturn(List.<EventDescriptorWrapper>of());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);
        given(round.getConsensusEvents()).willAnswer(invocation -> List.of(event));
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willAnswer(invocation -> List.of(txn));
        givenSubjectWith(StreamMode.BLOCKS, BlockStreamWriterMode.FILE, List.of());

        subject.handleRound(state, round, txns -> {});

        // The transaction is still handled, while the rest of the post-upgrade work waits for a later one
        verify(parentTxnFactory).createTopLevelTxn(eq(state), any(), eq(txn), eq(NOW), any());
        verify(blockStreamManager, never()).confirmPendingWorkFinished();
        verify(state, never()).getWritableStates(ClprService.NAME);
    }

    @Test
    void postUpgradeRemovesRetiredFeeScheduleFileFromState() {
        final var retiredFileId = FileID.newBuilder().fileNum(111L).build();
        final var simpleFeesFileId = FileID.newBuilder().fileNum(113L).build();
        final var counts =
                new AtomicReference<>(EntityCounts.newBuilder().numFiles(2).build());

        final var entityIdStates = MapWritableStates.builder()
                .state(new FunctionWritableSingletonState<>(
                        ENTITY_ID_STATE_ID, "ENTITY_ID", () -> EntityNumber.DEFAULT, n -> {}))
                .state(new FunctionWritableSingletonState<>(
                        ENTITY_COUNTS_STATE_ID, "ENTITY_COUNTS", counts::get, counts::set))
                .state(new FunctionWritableSingletonState<>(
                        HIGHEST_NODE_ID_STATE_ID,
                        "HIGHEST_NODE_ID",
                        () -> com.hedera.hapi.platform.state.NodeId.DEFAULT,
                        n -> {}))
                .build();
        final var tokenStates = MapWritableStates.builder()
                .state(MapWritableKVState.builder(STAKING_INFOS_STATE_ID, "STAKING_INFOS")
                        .build())
                .state(new FunctionWritableSingletonState<>(
                        STAKING_NETWORK_REWARDS_STATE_ID,
                        "STAKING_NETWORK_REWARDS",
                        () -> NetworkStakingRewards.DEFAULT,
                        n -> {}))
                .build();
        final var nodeStates = MapWritableStates.builder()
                .state(MapWritableKVState.builder(NODES_STATE_ID, "NODES").build())
                .build();
        final var fileStates = MapWritableStates.builder()
                .state(MapWritableKVState.<FileID, File>builder(FILES_STATE_ID, "FILES")
                        .value(
                                retiredFileId,
                                File.newBuilder().fileId(retiredFileId).build())
                        .value(
                                simpleFeesFileId,
                                File.newBuilder().fileId(simpleFeesFileId).build())
                        .build())
                .build();
        given(state.getWritableStates(TokenService.NAME)).willReturn(tokenStates);
        given(state.getWritableStates(EntityIdService.NAME)).willReturn(entityIdStates);
        given(state.getWritableStates(AddressBookService.NAME)).willReturn(nodeStates);
        given(state.getWritableStates(FileService.NAME)).willReturn(fileStates);
        given(blockStreamManager.pendingWork()).willReturn(POST_UPGRADE_WORK);

        // Same event scaffolding as writeEventHeaderWithNoParentEvents, but carrying one transaction
        // so the workflow reaches the post-upgrade branch of handlePlatformTransaction()
        final var txn = new TransactionWrapper(com.hedera.pbj.runtime.io.buffer.Bytes.EMPTY);
        txn.setConsensusTimestamp(NOW);
        given(event.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(event.getAllParents()).willReturn(List.<EventDescriptorWrapper>of());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);
        given(round.getConsensusEvents()).willAnswer(invocation -> List.of(event));
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willAnswer(invocation -> List.of(txn));

        givenSubjectWith(StreamMode.BLOCKS, BlockStreamWriterMode.FILE, List.of());

        subject.handleRound(state, round, txns -> {});

        final var files = fileStates.<FileID, File>get(FILES_STATE_ID);
        assertNull(files.get(retiredFileId), "retired fee schedule file must be removed from state");
        assertNotNull(files.get(simpleFeesFileId), "unrelated system files must survive");
        assertEquals(1, counts.get().numFiles(), "file entity counter must be decremented");
    }

    @Test
    void writeEventHeaderWithNoParentEvents() {
        // Setup event with no parents
        given(event.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(event.getAllParents()).willReturn(List.<EventDescriptorWrapper>of());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);

        // Set up the round
        given(round.getConsensusEvents()).willAnswer(invocationOnMock -> List.of(event));

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willReturn(emptyList());

        // Create subject with BLOCKS mode
        givenSubjectWith(StreamMode.BLOCKS, BlockStreamWriterMode.FILE, List.of());

        // WHEN
        subject.handleRound(state, round, txns -> {});

        // THEN
        verify(blockStreamManager).trackEventHash(event.getHash());

        ArgumentCaptor<BlockItem> blockItemCaptor = ArgumentCaptor.forClass(BlockItem.class);
        verify(blockStreamManager, atLeastOnce()).writeItem(blockItemCaptor.capture());

        // Find the BlockItem that has an event header
        final var eventHeaderItem = blockItemCaptor.getAllValues().stream()
                .filter(BlockItem::hasEventHeader)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No BlockItem with event header found"));

        EventHeader header = eventHeaderItem.eventHeaderOrThrow();
        assertEquals(EventCore.DEFAULT, header.eventCore());
        assertTrue(header.parents().isEmpty());
    }

    @Test
    void writeEventHeaderWithParentEventsInCurrentBlock() {
        // Create event hash and parent hash
        Hash eventHash = CryptoRandomUtils.randomHash();
        Hash parentHash = CryptoRandomUtils.randomHash();

        // Setup parent in current block
        given(blockStreamManager.getEventIndex(parentHash)).willReturn(Optional.of(5)); // Parent is at index 5
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);

        // Setup event with one parent
        EventDescriptorWrapper parent = mock(EventDescriptorWrapper.class);
        given(parent.hash()).willReturn(parentHash);

        given(event.getHash()).willReturn(eventHash);
        given(event.getAllParents()).willReturn(List.of(parent));
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willReturn(emptyList());

        // Set up the round
        given(round.getConsensusEvents()).willAnswer(invocationOnMock -> List.of(event));

        // Create subject with BLOCKS mode
        givenSubjectWith(StreamMode.BLOCKS, BlockStreamWriterMode.FILE, List.of());

        // WHEN
        subject.handleRound(state, round, txns -> {});

        // THEN
        verify(blockStreamManager).trackEventHash(eventHash);

        ArgumentCaptor<BlockItem> blockItemCaptor = ArgumentCaptor.forClass(BlockItem.class);
        verify(blockStreamManager, atLeastOnce()).writeItem(blockItemCaptor.capture());

        // Find the BlockItem that has an event header
        final var eventHeaderItem = blockItemCaptor.getAllValues().stream()
                .filter(BlockItem::hasEventHeader)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No BlockItem with event header found"));

        EventHeader header = eventHeaderItem.eventHeaderOrThrow();

        // Verify parent reference uses index
        assertEquals(1, header.parents().size());
        ParentEventReference parentRef = header.parents().get(0);
        assertTrue(parentRef.hasIndex());
        assertEquals(5, parentRef.indexOrThrow());
        assertFalse(parentRef.hasEventDescriptor());
    }

    @Test
    void writeEventHeaderWithParentEventsNotInCurrentBlock() {
        // Create event hash and parent hash
        Hash eventHash = CryptoRandomUtils.randomHash();
        Hash parentHash = CryptoRandomUtils.randomHash();

        // Setup parent not in current block
        given(blockStreamManager.getEventIndex(parentHash)).willReturn(Optional.empty());
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);

        // Setup event with one parent
        EventDescriptor parentDescriptor = EventDescriptor.newBuilder().build();
        EventDescriptorWrapper parent = mock(EventDescriptorWrapper.class);
        given(parent.hash()).willReturn(parentHash);
        given(parent.toPbj()).willReturn(parentDescriptor);

        given(event.getHash()).willReturn(eventHash);
        given(event.getAllParents()).willReturn(List.of(parent));
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willReturn(emptyList());

        // Set up the round
        given(round.getConsensusEvents()).willAnswer(invocationOnMock -> List.of(event));

        // Create subject with BLOCKS mode
        givenSubjectWith(StreamMode.BLOCKS, BlockStreamWriterMode.FILE, List.of());

        // WHEN
        subject.handleRound(state, round, txns -> {});

        // THEN
        verify(blockStreamManager).trackEventHash(eventHash);

        ArgumentCaptor<BlockItem> blockItemCaptor = ArgumentCaptor.forClass(BlockItem.class);
        verify(blockStreamManager, atLeastOnce()).writeItem(blockItemCaptor.capture());

        // Find the BlockItem that has an event header
        final var eventHeaderItem = blockItemCaptor.getAllValues().stream()
                .filter(BlockItem::hasEventHeader)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No BlockItem with event header found"));

        EventHeader header = eventHeaderItem.eventHeaderOrThrow();

        // Verify parent reference uses full descriptor
        assertEquals(1, header.parents().size());
        ParentEventReference parentRef = header.parents().get(0);
        assertFalse(parentRef.hasIndex());
        assertTrue(parentRef.hasEventDescriptor());
        assertEquals(parentDescriptor, parentRef.eventDescriptorOrThrow());
    }

    @Test
    void writeEventHeaderWithMixedParentEvents() {
        // Create event hash and parent hashes
        Hash eventHash = CryptoRandomUtils.randomHash();
        Hash parentInBlockHash = CryptoRandomUtils.randomHash();
        Hash parentNotInBlockHash = CryptoRandomUtils.randomHash();

        // Setup parents - one in block, one not in block
        given(blockStreamManager.getEventIndex(parentInBlockHash)).willReturn(Optional.of(3));
        given(blockStreamManager.getEventIndex(parentNotInBlockHash)).willReturn(Optional.empty());
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);

        // Setup descriptors for parents
        EventDescriptor notInBlockDescriptor = EventDescriptor.newBuilder().build();

        // Setup parent wrappers
        EventDescriptorWrapper parentInBlock = mock(EventDescriptorWrapper.class);
        given(parentInBlock.hash()).willReturn(parentInBlockHash);

        EventDescriptorWrapper parentNotInBlock = mock(EventDescriptorWrapper.class);
        given(parentNotInBlock.hash()).willReturn(parentNotInBlockHash);
        given(parentNotInBlock.toPbj()).willReturn(notInBlockDescriptor);

        // Setup event with two parents
        given(event.getHash()).willReturn(eventHash);
        given(event.getAllParents()).willReturn(List.of(parentInBlock, parentNotInBlock));
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willReturn(emptyList());

        // Set up the round
        given(round.getConsensusEvents()).willAnswer(invocationOnMock -> List.of(event));

        // Create subject with BLOCKS mode
        givenSubjectWith(StreamMode.BLOCKS, BlockStreamWriterMode.FILE, List.of());

        // WHEN
        subject.handleRound(state, round, txns -> {});

        // THEN
        verify(blockStreamManager).trackEventHash(eventHash);

        ArgumentCaptor<BlockItem> blockItemCaptor = ArgumentCaptor.forClass(BlockItem.class);
        verify(blockStreamManager, atLeastOnce()).writeItem(blockItemCaptor.capture());

        // Find the BlockItem that has an event header
        final var eventHeaderItem = blockItemCaptor.getAllValues().stream()
                .filter(BlockItem::hasEventHeader)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No BlockItem with event header found"));

        EventHeader header = eventHeaderItem.eventHeaderOrThrow();

        // Verify parent references - one index, one descriptor
        assertEquals(2, header.parents().size());

        ParentEventReference inBlockRef = header.parents().get(0);
        assertTrue(inBlockRef.hasIndex());
        assertEquals(3, inBlockRef.indexOrThrow());
        assertFalse(inBlockRef.hasEventDescriptor());

        ParentEventReference notInBlockRef = header.parents().get(1);
        assertFalse(notInBlockRef.hasIndex());
        assertTrue(notInBlockRef.hasEventDescriptor());
        assertEquals(notInBlockDescriptor, notInBlockRef.eventDescriptorOrThrow());
    }

    private void givenSubjectWith(
            @NonNull final StreamMode mode,
            @NonNull BlockStreamWriterMode streamWriterMode,
            @NonNull final List<StateChanges.Builder> migrationStateChanges) {
        givenSubjectWith(mode, streamWriterMode, migrationStateChanges, Map.of(), 1);
    }

    private void givenSubjectWith(
            @NonNull final StreamMode mode,
            @NonNull final BlockStreamWriterMode streamWriterMode,
            @NonNull final List<StateChanges.Builder> migrationStateChanges,
            @NonNull final Map<String, String> configOverrides) {
        givenSubjectWith(mode, streamWriterMode, migrationStateChanges, configOverrides, 1);
    }

    private void givenSubjectWith(
            @NonNull final StreamMode mode,
            @NonNull final BlockStreamWriterMode streamWriterMode,
            @NonNull final List<StateChanges.Builder> migrationStateChanges,
            @NonNull final Map<String, String> configOverrides,
            final int txnOffsetNanos) {
        final var config = HederaTestConfigBuilder.create()
                .withValue("blockStream.streamMode", "" + mode)
                .withValue("blockStream.writerMode", "" + streamWriterMode)
                .withValue("tss.hintsEnabled", "false")
                .withValue("tss.historyEnabled", "false");
        configOverrides.forEach(config::withValue);
        final var hederaConfig = config.getOrCreateConfig();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(hederaConfig, 1L));
        lenient().when(round.getConsensusTimestamp()).thenReturn(NOW);
        lenient()
                .when(systemTransactions.nextReservedSystemTimeFor(any()))
                .thenAnswer(invocation -> ((Instant) invocation.getArgument(0)).minusNanos(100));
        lenient()
                .when(systemTransactions.nextSystemTransactionIdAt(any()))
                .thenAnswer(invocation -> TransactionID.newBuilder()
                        .transactionValidStart(asTimestamp(invocation.getArgument(0)))
                        .nonce(1)
                        .build());
        lenient().when(exchangeRateManager.exchangeRates()).thenReturn(ExchangeRateSet.DEFAULT);
        subject = new HandleWorkflow(
                networkInfo,
                stakePeriodChanges,
                dispatchProcessor,
                configProvider,
                blockRecordManager,
                blockStreamManager,
                cacheWarmer,
                opWorkflowMetrics,
                throttleServiceManager,
                initTrigger,
                hollowAccountCompletions,
                systemTransactions,
                stakeInfoHelper,
                () -> {
                    clprEndpointManifestReconcilerProviderCalls.incrementAndGet();
                    return clprEndpointManifestReconciler;
                },
                recordCache,
                exchangeRateManager,
                stakePeriodManager,
                migrationStateChanges,
                parentTxnFactory,
                boundaryStateChangeListener,
                immediateStateChangeListener,
                scheduleService,
                hintsService,
                historyService,
                congestionMetrics,
                () -> PlatformStatus.ACTIVE,
                blockHashSigner,
                new java.util.concurrent.atomic.AtomicBoolean(),
                nodeRewardManager,
                blockBufferService,
                diskSpaceGate,
                Map.of(),
                quiescenceController,
                nodeFeeManager,
                txnOffsetNanos);
    }

    private void givenFreezeRoundPlatformState() {
        final var readableStates = mock(ReadableStates.class);
        final ReadableSingletonState<PlatformState> readableSingletonState = mock(ReadableSingletonState.class);
        final var writableStates = mock(WritableStates.class);
        final WritableSingletonState<PlatformState> writableSingletonState = mock(WritableSingletonState.class);
        final var freezeState = PlatformState.newBuilder()
                .creationSoftwareVersion(SemanticVersion.newBuilder().minor(1).build())
                .freezeTime(new Timestamp(NOW.getEpochSecond() - 1, NOW.getNano()))
                .build();

        given(state.getReadableStates(NAME)).willReturn(readableStates);
        given(readableStates.getSingleton(V0540PlatformStateSchema.PLATFORM_STATE_STATE_ID))
                .willReturn((ReadableSingletonState) readableSingletonState);
        given(readableSingletonState.get()).willReturn(freezeState);

        given(state.getWritableStates(NAME)).willReturn(writableStates);
        given(writableStates.getSingleton(V0540PlatformStateSchema.PLATFORM_STATE_STATE_ID))
                .willReturn((WritableSingletonState) writableSingletonState);
        given(writableSingletonState.get()).willReturn(freezeState);
    }

    @Test
    void startRoundShouldCallEnsureNewBlocksPermitted() {
        // Mock the round iterator and event
        final NodeId creatorId = NodeId.of(0);
        final Hash eventHash = CryptoRandomUtils.randomHash();
        given(event.getHash()).willReturn(eventHash);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(event.getAllParents()).willReturn(List.<EventDescriptorWrapper>of());
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willReturn(emptyList());
        given(round.getConsensusEvents()).willAnswer(_ -> List.of(event));

        // Create subject with streamToBlockNodes enabled
        givenSubjectWith(BOTH, BlockStreamWriterMode.FILE_AND_GRPC, emptyList());

        subject.handleRound(state, round, _ -> {});

        verify(blockBufferService).ensureNewBlocksPermitted();
    }

    @Test
    void startRoundWaitsForFreeDiskSpaceBeforeAnyRoundWork() {
        final NodeId creatorId = NodeId.of(0);
        given(event.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(event.getAllParents()).willReturn(List.<EventDescriptorWrapper>of());
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.getTransactions()).willReturn(emptyList());
        given(round.getConsensusEvents()).willAnswer(invocationOnMock -> List.of(event));
        givenSubjectWith(BOTH, BlockStreamWriterMode.FILE_AND_GRPC, emptyList());

        subject.handleRound(state, round, txn -> {});

        final var order = inOrder(blockBufferService, diskSpaceGate, cacheWarmer, blockStreamManager);
        order.verify(blockBufferService).ensureNewBlocksPermitted();
        order.verify(diskSpaceGate).awaitFreeSpace();
        order.verify(cacheWarmer).warm(state, round);
        order.verify(blockStreamManager).startRound(round, state);
    }

    @Test
    void historyRecoveryClockAdvancesOnEmptyRoundsUntilSignerIsReady() {
        givenTssEnabledEmptyRounds();
        given(blockHashSigner.isReady()).willReturn(false);
        given(blockStreamManager.lastUsedConsensusTime()).willReturn(NOW);

        // A missing genesis WRAPS message must not freeze recovery time before its 10-second deadline.
        final var firstRoundTime = NOW.plusSeconds(1);
        final var afterGracePeriod = NOW.plusSeconds(11);
        given(round.getConsensusTimestamp()).willReturn(firstRoundTime);
        subject.handleRound(state, round, txn -> {});
        given(round.getConsensusTimestamp()).willReturn(afterGracePeriod);
        subject.handleRound(state, round, txn -> {});

        // After readiness, history must retain the block-based clock even when subsequent rounds are empty.
        final var readyBlockTime = NOW.plusSeconds(12);
        given(blockHashSigner.isReady()).willReturn(true);
        given(blockStreamManager.lastUsedConsensusTime()).willReturn(readyBlockTime);
        given(round.getConsensusTimestamp()).willReturn(NOW.plusSeconds(13));
        subject.handleRound(state, round, txn -> {});
        given(round.getConsensusTimestamp()).willReturn(NOW.plusSeconds(23));
        subject.handleRound(state, round, txn -> {});

        final var reconciliationTimes = ArgumentCaptor.forClass(Instant.class);
        verify(historyService, times(4))
                .reconcile(
                        any(),
                        any(),
                        any(),
                        reconciliationTimes.capture(),
                        any(),
                        eq(true),
                        any(),
                        eq(false),
                        any(),
                        anyLong());
        assertEquals(
                List.of(firstRoundTime, afterGracePeriod, readyBlockTime, readyBlockTime),
                reconciliationTimes.getAllValues());
    }

    @Test
    void invalidSigningGenerationStillCommitsHintsProgressAndCompletesHistoryLedgerWork() {
        givenTssEnabledEmptyRounds();
        final var failure = assertThrows(
                HintsGenerationWeights.InvalidGenerationException.class,
                () -> HintsGenerationWeights.from(HintsConstruction.DEFAULT, null));
        willThrow(failure).given(hintsService).reconcile(any(), any(), any(), any(), any(), anyBoolean(), any());
        final var callback = new AtomicReference<OnProofFinished>();
        willAnswer(invocation -> {
                    callback.set(invocation.getArgument(0));
                    return null;
                })
                .given(historyService)
                .onFinishedConstruction(any());
        final var proof =
                HistoryProof.newBuilder().targetHistory(History.DEFAULT).build();
        final var completed = HistoryProofConstruction.newBuilder()
                .constructionId(5)
                .targetProof(proof)
                .build();
        final var callbackStore = mock(WritableHistoryStore.class);
        given(callbackStore.getActiveConstruction()).willReturn(completed);
        final var ledgerId = Bytes.wrap("recovered-ledger-id");
        given(historyService.ledgerIdOf(proof)).willReturn(ledgerId);
        willAnswer(_ -> {
                    callback.get().onFinished(callbackStore, completed, new TreeMap<>());
                    return null;
                })
                .given(historyService)
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), anyLong());

        subject.handleRound(state, round, txn -> {});

        final var order = inOrder(historyService, hintsService, callbackStore);
        order.verify(historyService).recoverActiveBook(any(), any(), any());
        order.verify(hintsService).reconcile(any(), any(), any(), any(), any(), anyBoolean(), any());
        order.verify(historyService)
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), anyLong());
        order.verify(historyService).setLatestHistoryProof(proof);
        order.verify(callbackStore).setLedgerId(ledgerId);
        verify((CommittableWritableStates) state.getWritableStates(HintsService.NAME))
                .commit();
        verify((CommittableWritableStates) state.getWritableStates(HistoryService.NAME), times(2))
                .commit();
        verify(hintsService, never()).setActiveConstruction(any(), any(), any());
    }

    @Test
    void repeatedInvalidGenerationsAreLoggedOnceWhileHistoryContinuesAndResetAfterRecovery() {
        givenTssEnabledEmptyRounds();
        final var failure = assertThrows(
                HintsGenerationWeights.InvalidGenerationException.class,
                () -> HintsGenerationWeights.from(HintsConstruction.DEFAULT, null));
        final var currentFailure = new AtomicReference<RuntimeException>(failure);
        willAnswer(_ -> {
                    if (currentFailure.get() != null) {
                        throw currentFailure.get();
                    }
                    return null;
                })
                .given(hintsService)
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any());
        final var logs = new LogCaptor(LogManager.getLogger(HandleWorkflow.class));
        try {
            for (int i = 1; i <= 3; i++) {
                given(round.getConsensusTimestamp()).willReturn(NOW.plusSeconds(i));
                subject.handleRound(state, round, txn -> {});
            }
            assertEquals(
                    1,
                    logs.errorLogs().stream()
                            .filter(message ->
                                    message.contains("Cannot advance hinTS with the current generation snapshot"))
                            .count());
            verify(historyService, times(3))
                    .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), anyLong());

            currentFailure.set(null);
            given(round.getConsensusTimestamp()).willReturn(NOW.plusSeconds(4));
            subject.handleRound(state, round, txn -> {});
            currentFailure.set(failure);
            given(round.getConsensusTimestamp()).willReturn(NOW.plusSeconds(5));
            subject.handleRound(state, round, txn -> {});

            assertEquals(
                    2,
                    logs.errorLogs().stream()
                            .filter(message ->
                                    message.contains("Cannot advance hinTS with the current generation snapshot"))
                            .count());
            verify(historyService, times(5))
                    .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), anyLong());
            verify((CommittableWritableStates) state.getWritableStates(HintsService.NAME), times(5))
                    .commit();
        } finally {
            logs.stopCapture();
        }
    }

    @Test
    void unrelatedHintsFailureStillAbortsTheTssReconciliationAction() {
        givenTssEnabledEmptyRounds();
        willThrow(new IllegalStateException("unrelated local failure"))
                .given(hintsService)
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any());

        subject.handleRound(state, round, txn -> {});

        verify(historyService).recoverActiveBook(any(), any(), any());
        verify(historyService, never())
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), anyLong());
        verify((CommittableWritableStates) state.getWritableStates(HintsService.NAME), never())
                .commit();
        verify((CommittableWritableStates) state.getWritableStates(HistoryService.NAME))
                .commit();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void compatibilityCompletionStartsGenesisSigningWithoutAHistorySnapshot(final boolean historyEnabled)
            throws Exception {
        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of(
                        "tss.hintsEnabled",
                        "true",
                        "tss.historyEnabled",
                        "" + historyEnabled,
                        "tss.forceMockSignatures",
                        "" + historyEnabled));
        final var configure =
                HandleWorkflow.class.getDeclaredMethod("configureTssCallbacks", State.class, AtomicReference.class);
        configure.setAccessible(true);
        configure.invoke(subject, state, new AtomicReference<>());
        final var callback = ArgumentCaptor.forClass(OnHintsFinished.class);
        verify(hintsService).onFinishedConstruction(callback.capture());
        final var active = HintsConstruction.newBuilder()
                .constructionId(7)
                .hintsScheme(HintsScheme.DEFAULT)
                .build();
        final var store = mock(WritableHintsStore.class);
        given(store.getActiveConstruction()).willReturn(active);
        given(store.getCrsStateFor(active)).willReturn(CRSState.DEFAULT);

        callback.getValue().accept(store, active, mock(HintsContext.class));

        verify(hintsService).setActiveConstruction(active, CRSState.DEFAULT);
        verify(hintsService, never()).setActiveConstruction(any(), any(), any());
    }

    @Test
    void switchingFromCompatibilityToStrictModeClearsTheCapturedHintsCallback() throws Exception {
        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of("tss.hintsEnabled", "true", "tss.historyEnabled", "false", "tss.forceMockSignatures", "false"));
        final var installedCallback = new AtomicReference<OnHintsFinished>();
        willAnswer(invocation -> {
                    installedCallback.set(invocation.getArgument(0));
                    return null;
                })
                .given(hintsService)
                .onFinishedConstruction(any());
        final var configure =
                HandleWorkflow.class.getDeclaredMethod("configureTssCallbacks", State.class, AtomicReference.class);
        configure.setAccessible(true);
        configure.invoke(subject, state, new AtomicReference<>());
        assertNotNull(installedCallback.get());

        final var strictConfig = HederaTestConfigBuilder.create()
                .withValue("tss.hintsEnabled", true)
                .withValue("tss.historyEnabled", true)
                .withValue("tss.forceMockSignatures", false)
                .getOrCreateConfig();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(strictConfig, 2L));
        configure.invoke(subject, state, new AtomicReference<>());

        assertNull(installedCallback.get());
        final var order = inOrder(hintsService);
        order.verify(hintsService).onFinishedConstruction(any(OnHintsFinished.class));
        order.verify(hintsService).onFinishedConstruction(null);
    }

    private void givenTssEnabledEmptyRounds() {
        final var rosterStates = mock(ReadableStates.class);
        final ReadableSingletonState<RosterState> rosterState = mock(ReadableSingletonState.class);
        given(state.getReadableStates(RosterService.NAME)).willReturn(rosterStates);
        given(rosterStates.<RosterState>getSingleton(ROSTER_STATE_STATE_ID)).willReturn(rosterState);
        given(rosterState.get())
                .willReturn(RosterState.newBuilder()
                        .roundRosterPairs(new RoundRosterPair(0, Bytes.wrap("genesis-roster")))
                        .build());

        final var entityStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        given(state.getWritableStates(EntityIdService.NAME)).willReturn(entityStates);
        final var hintsStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        final WritableSingletonState<HintsConstruction> hintsConstruction = mock(WritableSingletonState.class);
        given(state.getWritableStates(HintsService.NAME)).willReturn(hintsStates);
        lenient()
                .when(hintsStates.<HintsConstruction>getSingleton(ACTIVE_HINTS_CONSTRUCTION_STATE_ID))
                .thenReturn(hintsConstruction);
        given(hintsConstruction.get()).willReturn(HintsConstruction.DEFAULT);
        final var historyStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        given(state.getWritableStates(HistoryService.NAME)).willReturn(historyStates);
        lenient()
                .when(historyStates.<ProtoBytes>getSingleton(LEDGER_ID_STATE_ID))
                .thenReturn(mock(WritableSingletonState.class));
        final WritableSingletonState<HistoryProofConstruction> proofConstruction = mock(WritableSingletonState.class);
        lenient()
                .when(historyStates.<HistoryProofConstruction>getSingleton(ACTIVE_PROOF_CONSTRUCTION_STATE_ID))
                .thenReturn(proofConstruction);
        lenient()
                .when(historyStates.<HistoryProofConstruction>getSingleton(NEXT_PROOF_CONSTRUCTION_STATE_ID))
                .thenReturn(proofConstruction);
        lenient().when(proofConstruction.get()).thenReturn(HistoryProofConstruction.DEFAULT);

        given(event.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(event.getCreatorId()).willReturn(NodeId.of(0));
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(event.getAllParents()).willAnswer(ignore -> emptyList());
        given(event.getTransactions()).willAnswer(ignore -> emptyList());
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        given(networkInfo.nodeInfo(0)).willReturn(mock(NodeInfo.class));
        lenient().when(blockStreamManager.lastIntervalProcessTime()).thenReturn(NOW);
        lenient()
                .when(scheduleService.executableTxns(any(), any(), any()))
                .thenReturn(mock(ExecutableTxnIterator.class));
        lenient().when(state.getWritableStates(ScheduleService.NAME)).thenReturn(mock(WritableStates.class));

        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of("tss.hintsEnabled", "true", "tss.historyEnabled", "true"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void initializesMissingClprSingletonsOnUpgrade() throws Exception {
        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());
        final var clprStates = mock(WritableStates.class);
        final WritableSingletonState<ClprLedgerConfiguration> ledgerConfiguration = mock(WritableSingletonState.class);
        final WritableSingletonState<ClprEndpointManifest> manifest = mock(WritableSingletonState.class);
        final WritableSingletonState<ClprEndpointManifestConstruction> construction =
                mock(WritableSingletonState.class);
        given(state.getWritableStates(ClprService.NAME)).willReturn(clprStates);
        given(clprStates.<ClprLedgerConfiguration>getSingleton(LEDGER_CONFIGURATION_STATE_ID))
                .willReturn(ledgerConfiguration);
        given(clprStates.<ClprEndpointManifest>getSingleton(ENDPOINT_MANIFEST_STATE_ID))
                .willReturn(manifest);
        given(clprStates.<ClprEndpointManifestConstruction>getSingleton(ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID))
                .willReturn(construction);

        final var method = HandleWorkflow.class.getDeclaredMethod(
                "setUpClprSingletons", com.swirlds.state.State.class, Instant.class, ClprMaintenanceReason.class);
        method.setAccessible(true);
        method.invoke(subject, state, NOW, UPGRADE_INITIALIZATION);

        verify(ledgerConfiguration).put(any(ClprLedgerConfiguration.class));
        verify(manifest).put(any(ClprEndpointManifest.class));
        verify(construction).put(ClprEndpointManifestConstruction.DEFAULT);
    }

    @ParameterizedTest
    @EnumSource(
            value = StreamMode.class,
            names = {"BLOCKS", "BOTH"})
    void upgradeSingletonInitializationEmitsOneTransactionAndPreservesBoundaryChanges(final StreamMode mode)
            throws Exception {
        boundaryStateChangeListener = new BoundaryStateChangeListener(
                mock(StoreMetricsService.class), () -> configProvider.getConfiguration());
        final var ledgerConfig =
                clprSingleton(LEDGER_CONFIGURATION_STATE_ID, "LEDGER_CONFIGURATION", (ClprLedgerConfiguration) null);
        final var manifest =
                clprSingleton(ENDPOINT_MANIFEST_STATE_ID, "ENDPOINT_MANIFEST", (ClprEndpointManifest) null);
        final var construction = clprSingleton(
                ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID,
                "ENDPOINT_MANIFEST_CONSTRUCTION",
                (ClprEndpointManifestConstruction) null);
        final var clprStates = MapWritableStates.builder()
                .state(ledgerConfig)
                .state(manifest)
                .state(construction)
                .build();
        given(state.getWritableStates(ClprService.NAME)).willReturn(clprStates);
        givenSubjectWith(mode, BlockStreamWriterMode.FILE, emptyList(), Map.of("contracts.chainId", "299"));
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "setUpClprSingletons", com.swirlds.state.State.class, Instant.class, ClprMaintenanceReason.class);
        method.setAccessible(true);
        boundaryStateChangeListener.singletonUpdateChange(LEDGER_ID_STATE_ID, new ProtoBytes(Bytes.wrap("ledger-id")));
        final var pendingChange = boundaryStateChangeListener.allStateChanges().getFirst();

        method.invoke(subject, state, NOW, UPGRADE_INITIALIZATION);

        final var changes = boundaryStateChangeListener.allStateChanges();
        assertEquals(List.of(pendingChange), changes);
        verify(blockStreamManager)
                .writeSavepointItems(
                        argThat(items -> {
                            final var updates = items.stream()
                                    .filter(BlockItem::hasStateChanges)
                                    .flatMap(item -> item.stateChangesOrThrow().stateChanges().stream())
                                    .toList();
                            return updates.size() == 3
                                    && reasonOf(items) == UPGRADE_INITIALIZATION
                                    && items.get(1).hasTransactionResult();
                        }),
                        eq(NOW.minusNanos(100)));
        assertEquals(ClprEndpointManifestConstruction.DEFAULT, construction.get());
        assertEquals("eip155:299", ledgerConfig.get().chainId());
        assertEquals(new Timestamp(1, 0), ledgerConfig.get().timestamp());
        assertEquals(1, manifest.get().version());

        // Once the block boundary has consumed these changes, initialization must not emit them again.
        boundaryStateChangeListener.reset();
        method.invoke(subject, state, NOW, UPGRADE_INITIALIZATION);
        assertTrue(boundaryStateChangeListener.allStateChanges().isEmpty());
        verify(blockStreamManager, times(1)).writeSavepointItems(any(), any());
    }

    @ParameterizedTest
    @CsvSource({
        "hiero:localnet, 295, eip155:295",
        "hiero:localnet, 297, eip155:297",
        "hiero:mainnet, 295, eip155:295",
        "'', 297, eip155:297",
        "eip1550:123, 297, eip155:297",
        "eip155:297, 297, eip155:297",
        "eip155:456, 297, eip155:456"
    })
    void upgradeMigratesChainIdsOutsideTheEip155Namespace(
            final String storedId, final String evmId, final String expectedId) throws Exception {
        final var existing = ClprLedgerConfiguration.newBuilder()
                .chainId(storedId)
                .protocolVersion(1)
                .timestamp(new Timestamp(1234, 5))
                .serviceAddress(Bytes.wrap("service"))
                .initialTrustAnchor(Bytes.wrap("anchor"))
                .initialTrustAnchorId(Bytes.wrap("anchor-id"))
                .throttles(ClprThrottles.newBuilder().maxQueueDepth(64).build())
                .build();
        final var ledger = clprSingleton(LEDGER_CONFIGURATION_STATE_ID, "LEDGER_CONFIGURATION", existing);
        given(state.getWritableStates(ClprService.NAME))
                .willReturn(MapWritableStates.builder()
                        .state(ledger)
                        .state(clprSingleton(
                                ENDPOINT_MANIFEST_STATE_ID, "ENDPOINT_MANIFEST", ClprEndpointManifest.DEFAULT))
                        .state(clprSingleton(
                                ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID,
                                "ENDPOINT_MANIFEST_CONSTRUCTION",
                                ClprEndpointManifestConstruction.DEFAULT))
                        .build());
        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of("contracts.chainId", evmId, "clpr.enabled", "false"));
        final var setup = HandleWorkflow.class.getDeclaredMethod(
                "setUpClprSingletons", com.swirlds.state.State.class, Instant.class, ClprMaintenanceReason.class);
        setup.setAccessible(true);
        setup.invoke(subject, state, NOW, GENESIS_INITIALIZATION);
        assertEquals(existing, ledger.get());
        verify(blockStreamManager, never()).writeSavepointItems(any(), any());

        setup.invoke(subject, state, NOW, UPGRADE_INITIALIZATION);
        setup.invoke(subject, state, NOW, UPGRADE_INITIALIZATION);

        final var expected = existing.copyBuilder().chainId(expectedId).build();
        assertEquals(expected, ledger.get());
        if (storedId.equals(expectedId)) {
            verify(blockStreamManager, never()).writeSavepointItems(any(), any());
        } else {
            final ArgumentCaptor<List<BlockItem>> items = ArgumentCaptor.captor();
            verify(blockStreamManager).writeSavepointItems(items.capture(), eq(NOW.minusNanos(100)));
            assertEquals(UPGRADE_INITIALIZATION, reasonOf(items.getValue()));
            final var changes = items.getValue().getLast().stateChangesOrThrow().stateChanges();
            assertEquals(1, changes.size());
            assertEquals(LEDGER_CONFIGURATION_STATE_ID, changes.getFirst().stateId());
            assertEquals(expected, changes.getFirst().singletonUpdateOrThrow().clprLedgerConfigurationValueOrThrow());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "false, NONE", "true, NONE",
        "false, TLS_ENDPOINT_INITIALIZATION", "true, TLS_ENDPOINT_INITIALIZATION",
        "false, SUBMISSION", "true, SUBMISSION",
        "false, SUBMISSIONS_INITIALIZATION", "true, SUBMISSIONS_INITIALIZATION"
    })
    void emptyRoundStreamsReconciliationDespiteLocalPublicationFailures(
            final boolean extendsGrace, final LocalClprFailure failure) throws Exception {
        boundaryStateChangeListener = new BoundaryStateChangeListener(
                mock(StoreMetricsService.class), () -> configProvider.getConfiguration());
        final var hapiTlsEndpoint = mock(ClprHapiTlsEndpoint.class);
        lenient().when(hapiTlsEndpoint.certificateDer()).thenReturn(Bytes.EMPTY);
        final var submissions = mock(ClprSubmissions.class);
        final Provider<ClprHapiTlsEndpoint> hapiTlsEndpointProvider = () -> {
            if (failure == LocalClprFailure.TLS_ENDPOINT_INITIALIZATION) {
                throw new IllegalStateException("local HAPI TLS endpoint unavailable");
            }
            return hapiTlsEndpoint;
        };
        final Provider<ClprSubmissions> submissionsProvider = () -> {
            if (failure == LocalClprFailure.SUBMISSIONS_INITIALIZATION) {
                throw new IllegalStateException("local submissions unavailable");
            }
            return submissions;
        };
        if (failure == LocalClprFailure.SUBMISSION) {
            given(submissions.submitEndpointPublication(any()))
                    .willThrow(new RejectedExecutionException("local gossip executor unavailable"));
        }
        clprEndpointManifestReconciler =
                new ClprEndpointManifestReconciler(submissionsProvider, hapiTlsEndpointProvider);
        // Timeout-close without changing manifest contents, or extend grace while waiting for a publication.
        final var manifest = clprSingleton(
                ENDPOINT_MANIFEST_STATE_ID,
                "ENDPOINT_MANIFEST",
                ClprEndpointManifest.newBuilder().version(1).build());
        final var construction = clprSingleton(
                ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID,
                "ENDPOINT_MANIFEST_CONSTRUCTION",
                ClprEndpointManifestConstruction.newBuilder()
                        .constructionId(2)
                        .targetNodeIds(List.of(0L))
                        .gracePeriodEndTime(new Timestamp(NOW.getEpochSecond() - 1, 0))
                        .graceExtensionsUsed(extendsGrace ? 0 : 2)
                        .build());
        given(state.getWritableStates(ClprService.NAME))
                .willReturn(MapWritableStates.builder()
                        .state(manifest)
                        .state(construction)
                        .state(clprSingleton(
                                LEDGER_CONFIGURATION_STATE_ID, "LEDGER_CONFIGURATION", ClprLedgerConfiguration.DEFAULT))
                        .build());
        givenClprRoster(Roster.DEFAULT);
        given(networkInfo.selfNodeInfo()).willReturn(creatorInfo);
        final var firstEventTime = givenEmptyRound();
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList(), Map.of("clpr.enabled", "true"));
        // Preserve singleton updates from earlier rounds of this still-open block.
        boundaryStateChangeListener.singletonUpdateChange(LEDGER_ID_STATE_ID, new ProtoBytes(Bytes.wrap("ledger-id")));
        final var pendingChange = boundaryStateChangeListener.allStateChanges().getFirst();

        subject.handleRound(state, round, ignore -> {});
        subject.handleRound(state, round, ignore -> {});

        final var changes = boundaryStateChangeListener.allStateChanges();
        verify(systemTransactions, atLeastOnce()).nextReservedSystemTimeFor(firstEventTime);
        verify(blockStreamManager)
                .writeSavepointItems(
                        argThat(items -> {
                            final var updates = items.stream()
                                    .filter(BlockItem::hasStateChanges)
                                    .flatMap(item -> item.stateChangesOrThrow().stateChanges().stream())
                                    .toList();
                            return reasonOf(items) == ENDPOINT_MANIFEST_RECONCILIATION
                                    && updates.stream()
                                            .anyMatch(change -> change.singletonUpdateOrThrow()
                                                    .hasClprEndpointManifestConstructionValue());
                        }),
                        eq(firstEventTime.minusNanos(100)));
        assertEquals(List.of(pendingChange), changes);
        if (extendsGrace) {
            assertEquals(1, construction.get().graceExtensionsUsed());
        } else {
            assertEquals(ClprEndpointManifestConstruction.DEFAULT, construction.get());
        }
        assertEquals(1, manifest.get().version());
    }

    private void givenClprRoster(final Roster roster) {
        final var rosterHash = Bytes.wrap("active-roster");
        final var rosterState = new FunctionWritableSingletonState<>(
                ROSTER_STATE_STATE_ID,
                "ROSTER_STATE",
                () -> RosterState.newBuilder()
                        .roundRosterPairs(new RoundRosterPair(0, rosterHash))
                        .build(),
                ignore -> {});
        given(state.getReadableStates(RosterService.NAME))
                .willReturn(MapWritableStates.builder()
                        .state(rosterState)
                        .state(MapWritableKVState.<ProtoBytes, Roster>builder(ROSTERS_STATE_ID, "ROSTERS")
                                .value(new ProtoBytes(rosterHash), roster)
                                .build())
                        .build());
        given(state.getReadableStates(AddressBookService.NAME))
                .willReturn(MapWritableStates.builder()
                        .state(MapWritableKVState.<EntityNumber, Node>builder(NODES_STATE_ID, "NODES")
                                .value(
                                        new EntityNumber(0),
                                        Node.newBuilder()
                                                .nodeId(0)
                                                .accountId(AccountID.newBuilder()
                                                        .accountNum(3)
                                                        .build())
                                                .serviceEndpoint(endpointFor("10.0.0.1", 50211))
                                                .build())
                                .build())
                        .build());
        given(state.getReadableStates(EntityIdService.NAME)).willReturn(mock(ReadableStates.class));
    }

    private Instant givenEmptyRound() {
        given(event.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(event.getCreatorId()).willReturn(NodeId.of(0));
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(event.getAllParents()).willAnswer(ignore -> emptyList());
        given(event.getTransactions()).willAnswer(ignore -> emptyList());
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        final var firstEventTime = NOW.minusNanos(1000);
        given(event.getConsensusTimestamp()).willReturn(firstEventTime);
        given(networkInfo.nodeInfo(0)).willReturn(creatorInfo);
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);
        return firstEventTime;
    }

    @Test
    void genesisSeedsClprInsideSyntheticTransaction() {
        final var clprStates = MapWritableStates.builder()
                .state(clprSingleton(
                        LEDGER_CONFIGURATION_STATE_ID, "LEDGER_CONFIGURATION", (ClprLedgerConfiguration) null))
                .state(clprSingleton(ENDPOINT_MANIFEST_STATE_ID, "ENDPOINT_MANIFEST", (ClprEndpointManifest) null))
                .state(clprSingleton(
                        ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID,
                        "ENDPOINT_MANIFEST_CONSTRUCTION",
                        (ClprEndpointManifestConstruction) null))
                .build();
        given(state.getWritableStates(ClprService.NAME)).willReturn(clprStates);
        given(blockStreamManager.pendingWork())
                .willReturn(com.hedera.node.app.blocks.BlockStreamManager.PendingWork.GENESIS_WORK);
        final var firstEventTime = givenEmptyRound();
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        willAnswer(invocation -> {
                    final SystemTransactions.StateChangeStreaming streaming = invocation.getArgument(2);
                    streaming.doStreamingChanges(
                            clprStates,
                            null,
                            () -> com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.initializeSingletons(
                                    clprStates, configProvider.getConfiguration()));
                    return null;
                })
                .given(systemTransactions)
                .doGenesisSetup(eq(firstEventTime), eq(state), any());

        subject.handleRound(state, round, ignore -> {});

        verify(blockStreamManager)
                .writeSavepointItems(
                        argThat(items -> items.size() == 3
                                && reasonOf(items) == GENESIS_INITIALIZATION
                                && items.getLast()
                                                .stateChangesOrThrow()
                                                .stateChanges()
                                                .size()
                                        == 3),
                        eq(firstEventTime.minusNanos(100)));
        assertEquals(
                ClprEndpointManifestConstruction.DEFAULT,
                clprStates.getSingleton(ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID).get());
    }

    @Test
    void upgradeRosterChangeEmitsSyntheticMaintenanceTransaction() throws Exception {
        clprEndpointManifestReconciler = new ClprEndpointManifestReconciler(
                () -> mock(ClprSubmissions.class), () -> mock(ClprHapiTlsEndpoint.class));
        final var construction = clprSingleton(
                ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID,
                "ENDPOINT_MANIFEST_CONSTRUCTION",
                ClprEndpointManifestConstruction.DEFAULT);
        final var clprStates = MapWritableStates.builder()
                .state(clprSingleton(
                        LEDGER_CONFIGURATION_STATE_ID, "LEDGER_CONFIGURATION", ClprLedgerConfiguration.DEFAULT))
                .state(clprSingleton(
                        ENDPOINT_MANIFEST_STATE_ID,
                        "ENDPOINT_MANIFEST",
                        ClprEndpointManifest.newBuilder().version(1).build()))
                .state(construction)
                .build();
        given(state.getWritableStates(ClprService.NAME)).willReturn(clprStates);
        givenClprRoster(Roster.newBuilder()
                .rosterEntries(RosterEntry.newBuilder().nodeId(0).weight(1).build())
                .build());
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList(), Map.of("clpr.enabled", "true"));
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "pruneClprEndpointManifestOnUpgrade", com.swirlds.state.State.class, Instant.class);
        method.setAccessible(true);

        method.invoke(subject, state, NOW);

        verify(blockStreamManager)
                .writeSavepointItems(
                        argThat(items -> reasonOf(items) == UPGRADE_ROSTER_RECONCILIATION
                                && items.getLast()
                                                .stateChangesOrThrow()
                                                .stateChanges()
                                                .size()
                                        == 1),
                        eq(NOW.minusNanos(100)));
        assertEquals(List.of(0L), construction.get().targetNodeIds());
        assertEquals(2, construction.get().constructionId());
    }

    private static ClprMaintenanceReason reasonOf(final List<BlockItem> items) {
        try {
            final var body = TransactionBody.PROTOBUF.parse(SignedTransaction.PROTOBUF
                    .parse(items.getFirst().signedTransactionOrThrow())
                    .bodyBytes());
            return body.clprMaintenanceOrThrow().reason();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private enum LocalClprFailure {
        NONE,
        TLS_ENDPOINT_INITIALIZATION,
        SUBMISSION,
        SUBMISSIONS_INITIALIZATION
    }

    private <T> FunctionWritableSingletonState<T> clprSingleton(final int stateId, final String name, final T initial) {
        final var value = new AtomicReference<>(initial);
        final var singleton = new FunctionWritableSingletonState<>(stateId, name, value::get, value::set);
        singleton.registerListener(updated -> boundaryStateChangeListener.singletonUpdateChange(stateId, updated));
        return singleton;
    }

    @Test
    @SuppressWarnings("unchecked")
    void initializingClprSingletonsKeepsPendingSingletonChangesOfOpenBlock() throws Exception {
        givenSubjectWith(BOTH, BlockStreamWriterMode.FILE, emptyList());
        final var clprStates = mock(WritableStates.class);
        given(state.getWritableStates(ClprService.NAME)).willReturn(clprStates);
        given(clprStates.<ClprLedgerConfiguration>getSingleton(LEDGER_CONFIGURATION_STATE_ID))
                .willReturn(mock(WritableSingletonState.class));
        given(clprStates.<ClprEndpointManifest>getSingleton(ENDPOINT_MANIFEST_STATE_ID))
                .willReturn(mock(WritableSingletonState.class));
        given(clprStates.<ClprEndpointManifestConstruction>getSingleton(ENDPOINT_MANIFEST_CONSTRUCTION_STATE_ID))
                .willReturn(mock(WritableSingletonState.class));

        final var method = HandleWorkflow.class.getDeclaredMethod(
                "setUpClprSingletons", com.swirlds.state.State.class, Instant.class, ClprMaintenanceReason.class);
        method.setAccessible(true);
        method.invoke(subject, state, NOW, UPGRADE_INITIALIZATION);

        verify(boundaryStateChangeListener, never()).reset();
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamingAllChangesFlushesPendingBoundarySingletonsBeforeReset() throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        // A boundary singleton change made earlier in the still-open block, before the action
        final var pendingChange = StateChange.newBuilder()
                .stateId(ENTITY_COUNTS_STATE_ID)
                .singletonUpdate(SingletonUpdateChange.DEFAULT)
                .build();
        given(boundaryStateChangeListener.allStateChanges()).willReturn(new LinkedList<>(List.of(pendingChange)));

        final var method = HandleWorkflow.class.getDeclaredMethod(
                "doStreamingAllChanges", WritableStates.class, WritableStates.class, Runnable.class);
        method.setAccessible(true);
        method.invoke(subject, mock(WritableStates.class), null, (Runnable) () -> {});

        // The pending change is streamed before the listener is reset, so it is neither dropped nor repeated
        // when the block closes
        final ArgumentCaptor<Function<Timestamp, BlockItem>> itemCaptor = ArgumentCaptor.forClass(Function.class);
        final var inOrder = inOrder(blockStreamManager, boundaryStateChangeListener);
        inOrder.verify(blockStreamManager).writeItem(itemCaptor.capture());
        inOrder.verify(boundaryStateChangeListener).reset();
        assertEquals(
                List.of(pendingChange),
                itemCaptor.getValue().apply(BLOCK_TIME).stateChangesOrThrow().stateChanges());
    }

    @Test
    void suppressesDuplicateTssReconcileErrorsUntilReset() {
        givenSubjectWith(BOTH, BlockStreamWriterMode.FILE, emptyList());
        final var logCaptor = new LogCaptor(LogManager.getLogger(HandleWorkflow.class));

        try {
            invokeLogTssReconcileFailure(duplicateTssReconcileFailure());
            invokeLogTssReconcileFailure(duplicateTssReconcileFailure());

            assertEquals(1, logCaptor.errorLogs().size());
            assertTrue(logCaptor.errorLogs().get(0).contains("trying to reconcile TSS state"));

            invokeResetTssReconcileFailureSuppression();
            invokeLogTssReconcileFailure(duplicateTssReconcileFailure());

            assertEquals(2, logCaptor.errorLogs().size());
        } finally {
            logCaptor.stopCapture();
        }
    }

    @Test
    void logsDifferentTssReconcileErrorsIndependently() {
        givenSubjectWith(BOTH, BlockStreamWriterMode.FILE, emptyList());
        final var logCaptor = new LogCaptor(LogManager.getLogger(HandleWorkflow.class));

        try {
            invokeLogTssReconcileFailure(duplicateTssReconcileFailure());
            invokeLogTssReconcileFailure(differentTssReconcileFailure());

            assertEquals(2, logCaptor.errorLogs().size());
        } finally {
            logCaptor.stopCapture();
        }
    }

    private void givenPositiveFreezeRound() {
        given(platformStateReadableSingletonState.get()).willReturn(platformState);
        given(platformState.latestFreezeRound()).willReturn(10L);
    }

    private void invokeLogTssReconcileFailure(@NonNull final Exception e) {
        try {
            final var method = HandleWorkflow.class.getDeclaredMethod("logTssReconcileFailure", Exception.class);
            method.setAccessible(true);
            method.invoke(subject, e);
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void restartedNodeUsesTheSameTssWorkTimeInTheRoundSigningIsInstalled() throws Exception {
        // Both nodes handle the round after the genesis history proof completed; one restarted in between
        final var runningNodeWorkTime = tssWorkTimeInRoundAfterGenesisProof(false);
        final var restartedNodeWorkTime = tssWorkTimeInRoundAfterGenesisProof(true);

        assertEquals(runningNodeWorkTime, restartedNodeWorkTime);
    }

    @SuppressWarnings("unchecked")
    private Instant tssWorkTimeInRoundAfterGenesisProof(final boolean restartedBeforeRound) throws Exception {
        final var rosterHash = Bytes.wrap("genesis-roster");
        final var verificationKey = Bytes.wrap("vk");
        final var active = HintsConstruction.newBuilder()
                .constructionId(1L)
                .crsId(1L)
                .numParties(16)
                .sourceRosterHash(rosterHash)
                .targetRosterHash(rosterHash)
                .hintsScheme(new HintsScheme(
                        new PreprocessedKeys(Bytes.wrap("ak"), verificationKey),
                        LongStream.range(0, 7)
                                .mapToObj(id -> new NodePartyId(id, (int) id + 1, 1L))
                                .toList()))
                .build();
        final var crs = CRSState.newBuilder()
                .stage(CRSStage.COMPLETED)
                .ceremonyId(1L)
                .numParties(16)
                .crs(Bytes.wrap("crs"))
                .build();
        final var history = HistoryProofConstruction.newBuilder()
                .constructionId(1L)
                .sourceRosterHash(rosterHash)
                .targetRosterHash(rosterHash)
                .targetProof(HistoryProof.newBuilder()
                        .targetHistory(new History(Bytes.wrap("book-hash"), verificationKey))
                        .targetNodeWeights(LongStream.range(0, 10)
                                .mapToObj(id -> new ProofNodeWeight(id, 1L))
                                .toList()))
                .build();
        final var roster = new Roster(LongStream.range(0, 10)
                .mapToObj(id -> RosterEntry.newBuilder().nodeId(id).weight(1L).build())
                .toList());

        final var rosterStates = mock(ReadableStates.class);
        final ReadableSingletonState<RosterState> rosterState = mock(ReadableSingletonState.class);
        final ReadableKVState<ProtoBytes, Roster> rosters = mock(ReadableKVState.class);
        lenient().when(state.getReadableStates(RosterService.NAME)).thenReturn(rosterStates);
        lenient()
                .when(rosterStates.<RosterState>getSingleton(ROSTER_STATE_STATE_ID))
                .thenReturn(rosterState);
        lenient().when(rosterStates.<ProtoBytes, Roster>get(ROSTERS_STATE_ID)).thenReturn(rosters);
        lenient()
                .when(rosterState.get())
                .thenReturn(RosterState.newBuilder()
                        .roundRosterPairs(new RoundRosterPair(0, rosterHash))
                        .build());
        lenient().when(rosters.get(new ProtoBytes(rosterHash))).thenReturn(roster);
        lenient()
                .when(state.getWritableStates(EntityIdService.NAME))
                .thenReturn(
                        mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class)));
        final var hintsStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        lenient().when(state.getWritableStates(HintsService.NAME)).thenReturn(hintsStates);
        givenSingleton(hintsStates, ACTIVE_HINTS_CONSTRUCTION_STATE_ID, active);
        givenSingleton(hintsStates, V059HintsSchema.NEXT_HINTS_CONSTRUCTION_STATE_ID, HintsConstruction.DEFAULT);
        givenSingleton(hintsStates, V060HintsSchema.CRS_STATE_STATE_ID, crs);
        givenSingleton(hintsStates, V079HintsSchema.NEXT_CRS_STATE_ID, CRSState.DEFAULT);
        final var historyStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        lenient().when(state.getWritableStates(HistoryService.NAME)).thenReturn(historyStates);
        givenSingleton(historyStates, ACTIVE_PROOF_CONSTRUCTION_STATE_ID, history);
        givenSingleton(historyStates, NEXT_PROOF_CONSTRUCTION_STATE_ID, HistoryProofConstruction.DEFAULT);
        givenSingleton(historyStates, LEDGER_ID_STATE_ID, new ProtoBytes(Bytes.wrap("ledger")));

        // The real signing context, service, and block hash signer decide readiness
        final var selfNodeInfo = mock(NodeInfo.class);
        final var context = new HintsContext(
                mock(HintsLibrary.class),
                () -> configProvider.getConfiguration(),
                mock(HintsSigningMetrics.class),
                () -> selfNodeInfo);
        hintsService = spy(HintsServiceFixtures.serviceOver(context));
        // Key provenance needs native-sized keys and has no part in readiness
        doReturn(null).when(hintsService).keyProvenanceFor(any());
        // Lets the second node restub the answers that read their argument
        Mockito.reset(systemTransactions);
        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of("tss.hintsEnabled", "true", "tss.historyEnabled", "true", "tss.forceMockSignatures", "false"));
        final var signer = new TssBlockHashSigner(hintsService, historyService, configProvider);
        lenient().when(blockHashSigner.isReady()).thenAnswer(_ -> signer.isReady());
        // The completed genesis proof is set on a running node in the previous round, and on a restarted node at init
        lenient().when(historyService.isReady()).thenReturn(true);
        lenient().when(blockStreamManager.lastUsedConsensusTime()).thenReturn(NOW.minusSeconds(7));
        if (restartedBeforeRound) {
            // What Hedera.initializeHintsSigning() does with this state at startup
            hintsService.setActiveConstruction(active, crs, history);
        }
        final var workTime = new AtomicReference<Instant>();
        willAnswer(invocation -> {
                    workTime.set(invocation.getArgument(3));
                    return null;
                })
                .given(historyService)
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean(), any(), anyLong());

        final var configure =
                HandleWorkflow.class.getDeclaredMethod("configureTssCallbacks", State.class, AtomicReference.class);
        configure.setAccessible(true);
        configure.invoke(subject, state, new AtomicReference<>());
        final var reconcile = HandleWorkflow.class.getDeclaredMethod("reconcileTssState", State.class, Instant.class);
        reconcile.setAccessible(true);
        reconcile.invoke(subject, state, NOW);

        // Either way the node signs blocks from this round on
        assertTrue(signer.isReady());
        return requireNonNull(workTime.get());
    }

    @SuppressWarnings("unchecked")
    private static <T> void givenSingleton(final WritableStates states, final int stateId, final T value) {
        final WritableSingletonState<T> singleton = mock(WritableSingletonState.class);
        lenient().when(states.<T>getSingleton(stateId)).thenReturn(singleton);
        lenient().when(singleton.get()).thenReturn(value);
    }

    private void invokeResetTssReconcileFailureSuppression() {
        try {
            final var method = HandleWorkflow.class.getDeclaredMethod("resetTssReconcileFailureSuppression");
            method.setAccessible(true);
            method.invoke(subject);
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    private static NullPointerException duplicateTssReconcileFailure() {
        return new NullPointerException("boom");
    }

    private static IllegalStateException differentTssReconcileFailure() {
        return new IllegalStateException("boom");
    }

    @Test
    void freezeRoundSkipsWrappedHashWritesInBlocksMode() {
        final var freezeEvent = mock(ConsensusEvent.class);
        final var creatorId = NodeId.of(0);
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(freezeEvent));
        given(freezeEvent.getCreatorId()).willReturn(creatorId);
        given(freezeEvent.getConsensusTimestamp()).willReturn(NOW);
        given(freezeEvent.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(freezeEvent.getAllParents()).willReturn(List.<EventDescriptorWrapper>of());
        given(freezeEvent.getEventCore()).willReturn(EventCore.DEFAULT);
        given(freezeEvent.getTransactions()).willReturn(emptyList());
        givenFreezeRoundPlatformState();
        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of(
                        "hedera.recordStream.liveWritePrevWrappedRecordHashes", "true",
                        "hedera.recordStream.writeWrappedRecordFileBlockHashesToDisk", "true"),
                1);

        subject.handleRound(state, round, txns -> {});

        verify(blockRecordManager, never()).endRound(state);
        verify(blockRecordManager, never()).closeCurrentRecordFileIfOpen(state);
    }

    @ParameterizedTest
    @EnumSource(
            value = HederaFunctionality.class,
            names = {"CRYPTO_TRANSFER", "CLPR_SUBMIT_BUNDLE"})
    void fullBlockDelegatesToFeeChargingDispatchPath(final HederaFunctionality functionality) throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        given(blockStreamManager.hasReachedMaxBlockSize()).willReturn(true);
        final var parent = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parent.functionality()).willReturn(functionality);
        // CLPR bundles are never payer-exempt, so their payer is not consulted
        lenient()
                .when(parent.txnInfo().payerID())
                .thenReturn(AccountID.newBuilder().accountNum(1001L).build());
        given(parent.consensusNow()).willReturn(NOW);
        given(parent.baseBuilder().status()).willReturn(ResponseCodeEnum.THROTTLED_AT_CONSENSUS);
        final var dispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(eq(parent), any())).willReturn(dispatch);
        given(parent.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(new BlockRecordSource(List.of()), null, NOW));
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "executeSubmittedParent", ParentTxn.class, long.class, State.class);
        method.setAccessible(true);
        method.invoke(subject, parent, 100L, state);
        verify(dispatchProcessor).processDispatch(eq(dispatch), any(), eq(true));
        verify(blockStreamManager).recordSubmittedTransaction(List.of(), true);
    }

    @ParameterizedTest
    @CsvSource({"0,false", "1,true", "37,true", "38,false"})
    void fullBlockRespectsConfiguredThrottleExemptPayerRange(final long payerNum, final boolean exempt)
            throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList(), Map.of("accounts.lastThrottleExempt", "37"));
        lenient().when(blockStreamManager.hasReachedMaxBlockSize()).thenReturn(true);
        final var parent = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parent.functionality()).willReturn(HederaFunctionality.CRYPTO_TRANSFER);
        given(parent.txnInfo().payerID())
                .willReturn(AccountID.newBuilder().accountNum(payerNum).build());
        given(parent.consensusNow()).willReturn(NOW);
        final var dispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(eq(parent), any())).willReturn(dispatch);
        given(parent.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(new BlockRecordSource(List.of()), null, NOW));
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "executeSubmittedParent", ParentTxn.class, long.class, State.class);
        method.setAccessible(true);

        method.invoke(subject, parent, 100L, state);

        if (exempt) {
            verify(dispatchProcessor).processDispatch(eq(dispatch), any());
            verify(dispatchProcessor, never()).processDispatch(any(), any(), eq(true));
        } else {
            verify(dispatchProcessor).processDispatch(eq(dispatch), any(), eq(true));
        }
        verify(blockStreamManager).recordSubmittedTransaction(List.of(), false);
    }

    @Test
    void fullBlockRejectsClprBundleRelayedByThrottleExemptNodePayer() throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        given(blockStreamManager.hasReachedMaxBlockSize()).willReturn(true);
        final var parent = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parent.functionality()).willReturn(HederaFunctionality.CLPR_SUBMIT_BUNDLE);
        // Nodes relay bundles with their own accounts, which are within the default throttle-exempt range
        lenient()
                .when(parent.txnInfo().payerID())
                .thenReturn(AccountID.newBuilder().accountNum(3L).build());
        given(parent.consensusNow()).willReturn(NOW);
        given(parent.baseBuilder().status()).willReturn(ResponseCodeEnum.THROTTLED_AT_CONSENSUS);
        final var dispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(eq(parent), any())).willReturn(dispatch);
        given(parent.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(new BlockRecordSource(List.of()), null, NOW));
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "executeSubmittedParent", ParentTxn.class, long.class, State.class);
        method.setAccessible(true);

        method.invoke(subject, parent, 100L, state);

        verify(dispatchProcessor).processDispatch(eq(dispatch), any(), eq(true));
        verify(dispatchProcessor, never()).processDispatch(any(), any());
        verify(blockStreamManager).recordSubmittedTransaction(List.of(), true);
    }

    @ParameterizedTest
    @EnumSource(
            value = HederaFunctionality.class,
            names = {
                "HINTS_PARTIAL_SIGNATURE",
                "MIGRATION_ROOT_HASH_VOTE",
                "HINTS_KEY_PUBLICATION",
                "HINTS_PREPROCESSING_VOTE",
                "CRS_PUBLICATION",
                "HISTORY_PROOF_KEY_PUBLICATION",
                "HISTORY_ASSEMBLY_SIGNATURE",
                "HISTORY_PROOF_VOTE",
                "CLPR_ENDPOINT_PUBLICATION"
            })
    void fullBlockStillDispatchesProtocolTransactionsWithNonExemptPayer(final HederaFunctionality functionality)
            throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        lenient().when(blockStreamManager.hasReachedMaxBlockSize()).thenReturn(true);
        final var parent = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parent.functionality()).willReturn(functionality);
        given(parent.txnInfo().payerID())
                .willReturn(AccountID.newBuilder().accountNum(1001L).build());
        given(parent.consensusNow()).willReturn(NOW);
        final var dispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(eq(parent), any())).willReturn(dispatch);
        given(parent.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(new BlockRecordSource(List.of()), null, NOW));
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "executeSubmittedParent", ParentTxn.class, long.class, State.class);
        method.setAccessible(true);

        method.invoke(subject, parent, 100L, state);

        verify(dispatchProcessor).processDispatch(eq(dispatch), any());
        verify(dispatchProcessor, never()).processDispatch(any(), any(), eq(true));
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fullBlockRejectsButStillConsumesDueSchedulesWithNonExemptPayer(final boolean initiallyFull) throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList(), Map.of("scheduling.longTermEnabled", "true"));
        final var executionStart = NOW.minusSeconds(2);
        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        given(state.getWritableStates(EntityIdService.NAME)).willReturn(entityIdStates);
        given(state.getWritableStates(ScheduleService.NAME)).willReturn(mock(WritableStates.class));
        given(blockStreamManager.lastUsedConsensusTime()).willReturn(NOW);
        // Either the block is already full, or the first scheduled execution's output fills it
        final var full = new AtomicBoolean(initiallyFull);
        lenient().when(blockStreamManager.hasReachedMaxBlockSize()).thenAnswer(ignore -> full.get());
        willAnswer(ignore -> {
                    full.set(true);
                    return null;
                })
                .given(blockStreamManager)
                .writeSavepointItems(any(), any());

        // Schedules paid by an account outside the throttle-exempt range
        final var executable = new ExecutableTxn<>(
                TransactionBody.DEFAULT,
                AccountID.newBuilder().accountNum(1001L).build(),
                key -> true,
                executionStart,
                StreamBuilder.class,
                builder -> {});
        final var remaining = new AtomicInteger(3);
        final var iter = mock(ExecutableTxnIterator.class);
        given(iter.hasNext()).willAnswer(ignore -> remaining.get() > 0);
        given(iter.next()).willAnswer(ignore -> executable);
        willAnswer(ignore -> {
                    remaining.decrementAndGet();
                    return null;
                })
                .given(iter)
                .remove();
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(iter);

        final var parent = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parentTxnFactory.createSystemTxn(any(), any(), any(), any(), any(), any()))
                .willReturn(parent);
        final var dispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(eq(parent), any(), any(), any())).willReturn(dispatch);
        given(parent.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(new BlockRecordSource(List.of()), null, NOW.plusNanos(1)));

        final var method = HandleWorkflow.class.getDeclaredMethod(
                "executeAsManyScheduled", State.class, Instant.class, Instant.class, NodeInfo.class);
        method.setAccessible(true);

        assertTrue((boolean) method.invoke(subject, state, executionStart, NOW, mock(NodeInfo.class)));

        // Only a schedule handled before the block is full executes; every later one is rejected
        final int executed = initiallyFull ? 0 : 1;
        verify(dispatchProcessor, times(executed)).processDispatch(dispatch);
        verify(dispatchProcessor, times(3 - executed)).processDispatch(dispatch, null, true);
        // Rejected schedules are still consumed and their output written, so none are retried in a later block
        assertEquals(0, remaining.get());
        verify(blockStreamManager, times(3)).writeSavepointItems(any(), any());
        verify(blockStreamManager).setLastIntervalProcessTime(NOW);
        assertTrue(full.get());
    }

    @Test
    void dueScheduleWithNoConsensusTimeLeftIsScannedAgainByTheNextUserTxn() throws Exception {
        givenSubjectWith(
                BLOCKS, BlockStreamWriterMode.FILE, emptyList(), Map.of("scheduling.longTermEnabled", "true"), 104);
        final var executionStart = NOW.minusSeconds(3);
        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        given(state.getWritableStates(EntityIdService.NAME)).willReturn(entityIdStates);
        given(state.getWritableStates(ScheduleService.NAME)).willReturn(mock(WritableStates.class));
        // The user transaction's following records end past the last time a scheduled transaction can start
        // (NOW + 1000 - 50 - 104), as after a ClprSubmitBundle with many callbacks
        given(blockStreamManager.lastUsedConsensusTime()).willReturn(NOW.plusNanos(890));
        final var iter = mock(ExecutableTxnIterator.class);
        given(iter.hasNext()).willReturn(true);
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(iter);
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "executeAsManyScheduled", State.class, Instant.class, Instant.class, NodeInfo.class);
        method.setAccessible(true);
        final var lastExecutedSecond = HandleWorkflow.class.getDeclaredField("lastExecutedSecond");
        lastExecutedSecond.setAccessible(true);
        final long lastExecutedSecondBefore = lastExecutedSecond.getLong(subject);

        assertFalse((boolean) method.invoke(subject, state, executionStart, NOW, mock(NodeInfo.class)));

        verify(iter, never()).next();
        // Neither marked done nor skipped, so the schedule due three seconds ago is found by the next scan
        verify(blockStreamManager).setLastIntervalProcessTime(executionStart);
        verify(blockStreamManager, never()).setLastIntervalProcessTime(NOW);
        assertEquals(lastExecutedSecondBefore, lastExecutedSecond.getLong(subject));
    }

    @ParameterizedTest
    @CsvSource({"0,false", "1,true", "2,true", "37,true", "38,false", "1001,false"})
    void fullBlockRejectsDueScheduleUnlessPayerIsThrottleExempt(final long payerNum, final boolean exempt)
            throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList(), Map.of("accounts.lastThrottleExempt", "37"));
        given(blockStreamManager.hasReachedMaxBlockSize()).willReturn(true);
        final var dispatch =
                givenScheduledDispatch(exempt ? ResponseCodeEnum.SUCCESS : ResponseCodeEnum.THROTTLED_AT_CONSENSUS);

        invokeExecuteScheduled(scheduledPaidBy(payerNum));

        if (exempt) {
            verify(dispatchProcessor).processDispatch(dispatch);
            verify(dispatchProcessor, never()).processDispatch(any(), any(), anyBoolean());
        } else {
            verify(dispatchProcessor).processDispatch(dispatch, null, true);
            verify(dispatchProcessor, never()).processDispatch(any());
        }
        // Scheduled executions feed their own diagnostics, never the submitted-transaction ones
        verify(blockStreamManager).recordScheduledTransaction(List.of(), !exempt);
        verify(blockStreamManager, never()).recordSubmittedTransaction(any(), anyBoolean());
    }

    @Test
    void fullBlockDoesNotCountScheduleThatFailedBeforeBudgetRejection() throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        given(blockStreamManager.hasReachedMaxBlockSize()).willReturn(true);
        // The payer could not cover the fees, so the dispatch fails before reaching the block-full rejection
        final var dispatch = givenScheduledDispatch(ResponseCodeEnum.INSUFFICIENT_PAYER_BALANCE);

        invokeExecuteScheduled(scheduledPaidBy(1001L));

        verify(dispatchProcessor).processDispatch(dispatch, null, true);
        verify(blockStreamManager).recordScheduledTransaction(List.of(), false);
    }

    @Test
    void dueScheduleWithNonExemptPayerExecutesBeforeBlockIsFull() throws Exception {
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList());
        given(blockStreamManager.hasReachedMaxBlockSize()).willReturn(false);
        final var dispatch = givenScheduledDispatch(ResponseCodeEnum.SUCCESS);

        invokeExecuteScheduled(scheduledPaidBy(1001L));

        verify(dispatchProcessor).processDispatch(dispatch);
        verify(dispatchProcessor, never()).processDispatch(any(), any(), anyBoolean());
        verify(blockStreamManager).recordScheduledTransaction(List.of(), false);
    }

    @ParameterizedTest
    @EnumSource(
            value = StreamMode.class,
            names = {"BOTH", "RECORDS"})
    void dueScheduleIgnoresBlockBudgetOutsideBlocksStreamMode(final StreamMode mode) throws Exception {
        givenSubjectWith(mode, BlockStreamWriterMode.FILE, emptyList());
        // Only StreamMode.BLOCKS enforces the budget, even if the manager were to report a full block
        lenient().when(blockStreamManager.hasReachedMaxBlockSize()).thenReturn(true);
        final var dispatch = givenScheduledDispatch(ResponseCodeEnum.SUCCESS);

        invokeExecuteScheduled(scheduledPaidBy(1001L));

        verify(dispatchProcessor).processDispatch(dispatch);
        verify(dispatchProcessor, never()).processDispatch(any(), any(), anyBoolean());
        verify(blockStreamManager, never()).recordScheduledTransaction(any(), anyBoolean());
    }

    private static ExecutableTxn<StreamBuilder> scheduledPaidBy(final long payerNum) {
        return new ExecutableTxn<>(
                TransactionBody.DEFAULT,
                AccountID.newBuilder().accountNum(payerNum).build(),
                key -> true,
                NOW.minusSeconds(1),
                StreamBuilder.class,
                builder -> {});
    }

    private Dispatch givenScheduledDispatch(@NonNull final ResponseCodeEnum finalStatus) {
        final var scheduledTxn = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parentTxnFactory.createSystemTxn(any(), any(), any(), any(), any(), any()))
                .willReturn(scheduledTxn);
        // The status the (mocked) dispatch processor would have left on the base builder
        final var baseBuilder = mock(StreamBuilder.class);
        lenient().when(baseBuilder.status()).thenReturn(finalStatus);
        given(scheduledTxn.initBaseBuilder(any(), any(), any())).willReturn(baseBuilder);
        final var dispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(eq(scheduledTxn), any(), any(), any()))
                .willReturn(dispatch);
        given(scheduledTxn.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(new BlockRecordSource(List.of()), null, NOW));
        return dispatch;
    }

    private void invokeExecuteScheduled(@NonNull final ExecutableTxn<StreamBuilder> executableTxn) throws Exception {
        final var method = HandleWorkflow.class.getDeclaredMethod(
                "executeScheduled", State.class, Instant.class, NodeInfo.class, ExecutableTxn.class);
        method.setAccessible(true);
        method.invoke(subject, state, NOW, mock(NodeInfo.class), executableTxn);
    }

    /**
     * The {@code nextTime} for the first scheduled transaction must equal
     * {@code lastUsedConsensusTime + txnOffsetNanos}. This test uses {@code txnOffsetNanos = 104}
     * (= reservedSystemTxnNanos=100 + maxPrecedingRecords=3 + 1) and confirms that
     * {@code StakePeriodManager.setCurrentStakePeriodFor} — called at the top of the scheduling
     * loop with {@code nextTime} — receives exactly {@code NOW.plusNanos(104)}.
     *
     * <p>Under the old formula, {@code nextTime = lastTime + (maxPrecedingRecords + 1) = NOW + 4},
     * so a failure here would point to a regression to the old calculation.
     */
    @Test
    void scheduledTxnNextTimeUsesTxnOffsetNanos() {
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getTransactions()).willReturn(emptyList());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));

        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        // EPOCH causes executionStart to be set to consensusNow, keeping the window simple
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(Instant.EPOCH);
        // lastTime = NOW → nextTime = NOW + txnOffsetNanos
        given(blockRecordManager.lastUsedConsensusTime()).willReturn(NOW);

        // Minimal state setup for WritableEntityIdStoreImpl construction in executeAsManyScheduled.
        // The entity-id states must implement CommittableWritableStates so the cast in
        // doStreamingChangesInternal succeeds; getSingleton returns null (acceptable since the
        // store's internals are never accessed — the scheduleService mock ignores the StoreFactory).
        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        lenient().when(state.getWritableStates(EntityIdService.NAME)).thenReturn(entityIdStates);
        lenient().when(state.getWritableStates(ScheduleService.NAME)).thenReturn(mock(WritableStates.class));

        // Iterator reports one pending txn; iter.next() returns null which triggers an NPE inside
        // executeScheduled — caught by executeScheduledTransactions — after setCurrentStakePeriodFor
        // has already been called with nextTime.
        final var schedIter = mock(ExecutableTxnIterator.class);
        given(schedIter.hasNext()).willReturn(true);
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(schedIter);

        // txnOffsetNanos=104; with defaults consTimeSeparationNanos=1000 and maxFollowingRecords=50:
        // lastUsableTime = NOW + (1000 - 50 - 104) = NOW + 846, which is comfortably above nextTime.
        givenSubjectWith(
                RECORDS, BlockStreamWriterMode.FILE, emptyList(), Map.of("scheduling.longTermEnabled", "true"), 104);

        subject.handleRound(state, round, txns -> {});

        // Old formula: NOW + (maxPrecedingRecords + 1) = NOW + 4
        // New formula: NOW + txnOffsetNanos = NOW + 104
        verify(stakePeriodManager).setCurrentStakePeriodFor(eq(NOW.plusNanos(104)));
    }

    /**
     * A scheduled transaction that fails after its pre-handle but before its dispatch runs (for example in
     * its fee calculation) must be externalized as {@code FAIL_INVALID} on its own: the other schedules due in
     * the same interval still execute, the failed schedule is still removed from state, and the interval is
     * marked processed up to its checked end rather than skipped to the current consensus time.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scheduledTxnFailingBeforeItsDispatchDoesNotAbortTheInterval(final boolean resyncFails) {
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getTransactions()).willReturn(emptyList());
        given(event.getAllParents()).willReturn(emptyList());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(creatorInfo);
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        // The interval starts further back than scheduling.maxExpirySecsToCheckPerUserTxn (30s), so the
        // checked interval ends before consensusNow and the two possible end markers are distinguishable
        final var executionStart = NOW.minusSeconds(100);
        final var checkedIntervalEnd = executionStart.plusSeconds(30);
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(executionStart);
        given(blockStreamManager.lastUsedConsensusTime()).willReturn(NOW);
        given(exchangeRateManager.exchangeRates()).willReturn(ExchangeRateSet.DEFAULT);
        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        given(state.getWritableStates(EntityIdService.NAME)).willReturn(entityIdStates);
        given(state.getWritableStates(ScheduleService.NAME))
                .willReturn(
                        mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class)));
        givenSubjectWith(BLOCKS, BlockStreamWriterMode.FILE, emptyList(), Map.of("scheduling.longTermEnabled", "true"));

        final var failingTxn = scheduledTxnWithMemo("fails before dispatch");
        final var laterTxn = scheduledTxnWithMemo("still runs");
        final var schedIter = mock(ExecutableTxnIterator.class);
        given(schedIter.hasNext()).willReturn(true, true, false);
        willAnswer(new Answer<ExecutableTxn<?>>() {
                    private int calls = 0;

                    @Override
                    public ExecutableTxn<?> answer(final InvocationOnMock invocation) {
                        return calls++ == 0 ? failingTxn : laterTxn;
                    }
                })
                .given(schedIter)
                .next();
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(schedIter);
        final var failingParent = parentTxnFor(failingTxn);
        final var laterParent = parentTxnFor(laterTxn);
        given(parentTxnFactory.createSystemTxn(
                        eq(state), any(), any(), eq(ORDINARY_TRANSACTION), any(), eq(failingTxn.body())))
                .willReturn(failingParent);
        given(parentTxnFactory.createSystemTxn(
                        eq(state), any(), any(), eq(ORDINARY_TRANSACTION), any(), eq(laterTxn.body())))
                .willReturn(laterParent);
        // The first schedule fails while its dispatch is created, after createSystemTxn has returned
        given(parentTxnFactory.createDispatch(eq(failingParent), any(), any(), eq(SCHEDULED)))
                .willThrow(new IllegalStateException("cannot compute fees"));
        final var laterDispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(eq(laterParent), any(), any(), eq(SCHEDULED)))
                .willReturn(laterDispatch);
        given(laterParent.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(new BlockRecordSource(List.of()), null, NOW.plusNanos(1)));
        if (resyncFails) {
            willThrow(new IllegalStateException("resync failed"))
                    .given(dispatchProcessor)
                    .resyncAfterAbandonedTransaction(state);
        }

        subject.handleRound(state, round, txns -> {});

        // The failed schedule is abandoned and the in-memory facilities resynced, even if that resync fails
        verify(dispatchProcessor).resyncAfterAbandonedTransaction(state);

        // Only the later schedule is dispatched, and both are removed from state
        verify(dispatchProcessor).processDispatch(laterDispatch);
        verify(dispatchProcessor, times(1)).processDispatch(any());
        verify(schedIter, times(2)).remove();
        // The failed schedule is externalized as FAIL_INVALID with its stack rolled back
        verify(failingParent.stack()).rollbackFullStack();
        verify(recordCache)
                .addRecordSource(
                        eq(creatorInfo.nodeId()),
                        eq(failingTxn.body().transactionIDOrThrow()),
                        eq(HederaRecordCache.DueDiligenceFailure.NO),
                        any());
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<List<BlockItem>> itemsCaptor = ArgumentCaptor.forClass(List.class);
        verify(blockStreamManager, times(2)).writeSavepointItems(itemsCaptor.capture(), any());
        final var statuses = itemsCaptor.getAllValues().stream()
                .flatMap(List::stream)
                .filter(BlockItem::hasTransactionResult)
                .map(item -> item.transactionResultOrThrow().status())
                .toList();
        assertEquals(List.of(FAIL_INVALID), statuses);
        // The interval is marked processed up to its checked end, not skipped to consensusNow
        verify(blockStreamManager).setLastIntervalProcessTime(checkedIntervalEnd);
        verify(blockStreamManager, never()).setLastIntervalProcessTime(NOW);
    }

    private static ExecutableTxn<BlockStreamBuilder> scheduledTxnWithMemo(@NonNull final String memo) {
        final var payerId = AccountID.newBuilder().accountNum(1234L).build();
        final var body = TransactionBody.newBuilder()
                .transactionID(TransactionID.newBuilder()
                        .accountID(payerId)
                        .transactionValidStart(Timestamp.newBuilder().nanos(memo.hashCode() & 0x7fffffff)))
                .memo(memo)
                .cryptoTransfer(CryptoTransferTransactionBody.DEFAULT)
                .build();
        return new ExecutableTxn<>(body, payerId, key -> true, NOW.minusSeconds(90), BlockStreamBuilder.class, b -> {});
    }

    private ParentTxn parentTxnFor(@NonNull final ExecutableTxn<?> executableTxn) {
        final var parentTxn = mock(ParentTxn.class);
        final var stack = mock(SavepointStackImpl.class);
        given(parentTxn.stack()).willReturn(stack);
        given(parentTxn.txnInfo()).willReturn(getTxnInfoFrom(executableTxn.payerId(), executableTxn.body()));
        given(parentTxn.consensusNow()).willReturn(NOW.plusNanos(1));
        given(parentTxn.creatorInfo()).willReturn(creatorInfo);
        return parentTxn;
    }

    /**
     * When {@code txnOffsetNanos} is large enough that
     * {@code nextTime = lastUsedConsensusTime + txnOffsetNanos} exceeds
     * {@code lastUsableTime = consensusNow + (consTimeSeparationNanos - maxFollowingRecords - txnOffsetNanos)},
     * the scheduling loop must not execute any transactions at all.
     *
     * <p>Here {@code txnOffsetNanos = 951} with defaults
     * {@code consTimeSeparationNanos=1000, maxFollowingRecords=50} gives
     * {@code lastUsableTime = NOW - 1}, which is strictly before {@code nextTime = NOW + 951}.
     */
    @Test
    void lastUsableTimePreventsScheduledDispatchWhenOffsetTooLarge() {
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getTransactions()).willReturn(emptyList());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));

        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(Instant.EPOCH);
        given(blockRecordManager.lastUsedConsensusTime()).willReturn(NOW);

        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        lenient().when(state.getWritableStates(EntityIdService.NAME)).thenReturn(entityIdStates);
        lenient().when(state.getWritableStates(ScheduleService.NAME)).thenReturn(mock(WritableStates.class));

        final var schedIter = mock(ExecutableTxnIterator.class);
        given(schedIter.hasNext()).willReturn(true);
        //        given(schedIter.purgeUntilNext()).willReturn(false);
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(schedIter);

        // txnOffsetNanos=951; lastUsableTime = NOW + (1000 - 50 - 951) = NOW - 1 < nextTime = NOW + 951
        givenSubjectWith(
                RECORDS, BlockStreamWriterMode.FILE, emptyList(), Map.of("scheduling.longTermEnabled", "true"), 951);

        subject.handleRound(state, round, txns -> {});

        // The iterator was obtained (confirms we reached executeAsManyScheduled)
        verify(scheduleService).executableTxns(any(), any(), any());
        // Only the round-start initialization — no scheduled txn dispatch triggered a second call
        verify(stakePeriodManager).setCurrentStakePeriodFor(eq(NOW));
    }

    /**
     * A scheduled transaction whose fee cannot be computed makes dispatch creation throw. That must fail only
     * the one scheduled transaction, not abandon the rest of the interval: the failing transaction is still
     * consumed from the iterator and its failure output externalized, and the next due transaction still executes.
     */
    @Test
    void scheduledTxnWhoseDispatchCannotBeCreatedDoesNotDropTheNextOne() {
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getTransactions()).willReturn(emptyList());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(Instant.EPOCH);
        given(blockRecordManager.lastUsedConsensusTime()).willReturn(NOW);
        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        lenient().when(state.getWritableStates(EntityIdService.NAME)).thenReturn(entityIdStates);
        lenient().when(state.getWritableStates(ScheduleService.NAME)).thenReturn(mock(WritableStates.class));
        final var schedIter = mock(ExecutableTxnIterator.class);
        given(schedIter.hasNext()).willReturn(true, true, false);
        final var executableTxn = new ExecutableTxn<>(
                TransactionBody.DEFAULT, AccountID.DEFAULT, key -> true, NOW, StreamBuilder.class, b -> {});
        Mockito.doReturn(executableTxn, executableTxn).when(schedIter).next();
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(schedIter);
        final var failingTxn = mock(ParentTxn.class);
        final var laterTxn = mock(ParentTxn.class);
        given(laterTxn.creatorInfo()).willReturn(mock(NodeInfo.class));
        given(laterTxn.txnInfo()).willReturn(mock(TransactionInfo.class));
        given(laterTxn.stack()).willReturn(mock(SavepointStackImpl.class));
        given(parentTxnFactory.createSystemTxn(any(), any(), any(), any(), any(), any()))
                .willReturn(failingTxn, laterTxn);
        final var laterDispatch = mock(Dispatch.class);
        given(parentTxnFactory.createDispatch(any(), any(), any(), any()))
                .willThrow(new IllegalArgumentException("Extra not defined"))
                .willReturn(laterDispatch);
        final var failureOutput = mock(HandleOutput.class);
        given(failureOutput.lastAssignedConsensusTime()).willReturn(NOW);
        given(failureOutput.recordSourceOrThrow()).willReturn(new LegacyListRecordSource(List.of(), List.of()));
        final var laterOutput = mock(HandleOutput.class);
        given(laterOutput.lastAssignedConsensusTime()).willReturn(NOW);
        given(laterOutput.recordSourceOrThrow()).willReturn(new LegacyListRecordSource(List.of(), List.of()));
        given(laterTxn.stack().buildHandleOutput(any(), any(), any())).willReturn(laterOutput);
        givenSubjectWith(
                RECORDS, BlockStreamWriterMode.FILE, emptyList(), Map.of("scheduling.longTermEnabled", "true"), 104);

        try (final var handleOutput = Mockito.mockStatic(HandleOutput.class)) {
            handleOutput
                    .when(() -> HandleOutput.failInvalidStreamItems(any(), any(), any(), any()))
                    .thenReturn(failureOutput);

            subject.handleRound(state, round, txns -> {});

            handleOutput.verify(() -> HandleOutput.failInvalidStreamItems(same(failingTxn), any(), any(), any()));
            handleOutput.verify(
                    () -> HandleOutput.failInvalidStreamItems(same(laterTxn), any(), any(), any()), never());
        }
        verify(dispatchProcessor).processDispatch(same(laterDispatch));
        verify(blockRecordManager, times(2)).endUserTransaction(any(), same(state));
        verify(schedIter, times(2)).remove();
    }

    /**
     * A user transaction that fails unexpectedly is abandoned: the in-memory facilities are resynced from the state
     * that remains, and the transaction is still externalized as {@code FAIL_INVALID}, even if the resync fails too.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abandonedUserTransactionResyncsAndIsStillExternalizedEvenIfTheResyncFails(final boolean resyncFails) {
        final var txn = new TransactionWrapper(Bytes.EMPTY);
        txn.setConsensusTimestamp(NOW);
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getEventCore())
                .willReturn(EventCore.newBuilder().birthRound(1L).build());
        given(event.getTransactions()).willAnswer(ignore -> List.of(txn));
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(NOW);
        given(blockRecordManager.lastUsedConsensusTime()).willReturn(NOW);
        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        given(state.getWritableStates(EntityIdService.NAME)).willReturn(entityIdStates);
        given(state.getWritableStates(ScheduleService.NAME)).willReturn(mock(WritableStates.class));
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(mock(ExecutableTxnIterator.class));
        final var parentTxn = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parentTxn.functionality()).willReturn(HederaFunctionality.CRYPTO_TRANSFER);
        given(parentTxn.consensusNow()).willReturn(NOW);
        given(parentTxnFactory.createTopLevelTxn(eq(state), any(), eq(txn), eq(NOW), any()))
                .willReturn(parentTxn);
        given(parentTxnFactory.createDispatch(eq(parentTxn), any()))
                .willThrow(new IllegalStateException("unexpected failure while dispatching"));
        if (resyncFails) {
            willThrow(new IllegalStateException("resync failed"))
                    .given(dispatchProcessor)
                    .resyncAfterAbandonedTransaction(state);
        }
        final var record = new SingleTransactionRecord(
                Transaction.DEFAULT,
                TransactionRecord.DEFAULT,
                List.of(),
                new SingleTransactionRecord.TransactionOutputs(null));
        final var failureOutput = new HandleOutput(null, new LegacyListRecordSource(List.of(record), List.of()), NOW);
        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());

        try (final var handleOutput = Mockito.mockStatic(HandleOutput.class)) {
            handleOutput
                    .when(() -> HandleOutput.failInvalidStreamItems(same(parentTxn), any(), any(), any()))
                    .thenReturn(failureOutput);

            subject.handleRound(state, round, txns -> {});

            handleOutput.verify(() -> HandleOutput.failInvalidStreamItems(same(parentTxn), any(), any(), any()));
        }
        verify(dispatchProcessor).resyncAfterAbandonedTransaction(state);
        final ArgumentCaptor<Stream<SingleTransactionRecord>> streamed = ArgumentCaptor.forClass(Stream.class);
        verify(blockRecordManager).endUserTransaction(streamed.capture(), same(state));
        assertEquals(List.of(record), streamed.getValue().toList());
    }

    @Test
    void recordStreamEndsUserTransactionWithItsLegacyRecords() {
        final var txn = new TransactionWrapper(Bytes.EMPTY);
        txn.setConsensusTimestamp(NOW);
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getEventCore())
                .willReturn(EventCore.newBuilder().birthRound(1L).build());
        given(event.getTransactions()).willAnswer(ignore -> List.of(txn));
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(NOW);
        given(blockRecordManager.lastUsedConsensusTime()).willReturn(NOW);
        final var entityIdStates =
                mock(WritableStates.class, withSettings().extraInterfaces(CommittableWritableStates.class));
        given(state.getWritableStates(EntityIdService.NAME)).willReturn(entityIdStates);
        given(state.getWritableStates(ScheduleService.NAME)).willReturn(mock(WritableStates.class));
        given(scheduleService.executableTxns(any(), any(), any())).willReturn(mock(ExecutableTxnIterator.class));
        final var parentTxn = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parentTxn.functionality()).willReturn(HederaFunctionality.CRYPTO_TRANSFER);
        given(parentTxn.consensusNow()).willReturn(NOW);
        given(parentTxnFactory.createTopLevelTxn(eq(state), any(), eq(txn), eq(NOW), any()))
                .willReturn(parentTxn);
        given(parentTxnFactory.createDispatch(eq(parentTxn), any())).willReturn(mock(Dispatch.class));
        final var record = new SingleTransactionRecord(
                Transaction.DEFAULT,
                TransactionRecord.DEFAULT,
                List.of(),
                new SingleTransactionRecord.TransactionOutputs(null));
        given(parentTxn.stack().buildHandleOutput(any(), any(), any()))
                .willReturn(new HandleOutput(null, new LegacyListRecordSource(List.of(record), List.of()), NOW));
        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());

        subject.handleRound(state, round, txns -> {});

        final ArgumentCaptor<Stream<SingleTransactionRecord>> streamed = ArgumentCaptor.forClass(Stream.class);
        verify(blockRecordManager).endUserTransaction(streamed.capture(), same(state));
        assertEquals(List.of(record), streamed.getValue().toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedWeightRotationWaitsForHistoryAndRecordsDispatchTime(final boolean mockSignatures) throws Exception {
        given(hintsService.requiresHistoryWeights()).willReturn(!mockSignatures);
        final var activeRosterHash = Bytes.wrap("ACTIVE");
        final var candidateRosterHash = Bytes.wrap("CANDIDATE");
        final var activeRoster = Roster.newBuilder()
                .rosterEntries(RosterEntry.newBuilder().nodeId(0L).weight(1L).build())
                .build();
        final var candidateRoster = Roster.newBuilder()
                .rosterEntries(RosterEntry.newBuilder().nodeId(0L).weight(2L).build())
                .build();
        final var rosterStates = mock(ReadableStates.class);
        final ReadableSingletonState<RosterState> rosterState = mock(ReadableSingletonState.class);
        final ReadableKVState<ProtoBytes, Roster> rosters = mock(ReadableKVState.class);
        given(state.getReadableStates(RosterService.NAME)).willReturn(rosterStates);
        given(rosterStates.<RosterState>getSingleton(ROSTER_STATE_STATE_ID)).willReturn(rosterState);
        given(rosterStates.<ProtoBytes, Roster>get(ROSTERS_STATE_ID)).willReturn(rosters);
        given(rosterState.get())
                .willReturn(RosterState.newBuilder()
                        .candidateRosterHash(candidateRosterHash)
                        .roundRosterPairs(new RoundRosterPair(0, activeRosterHash))
                        .build());
        given(rosters.get(new ProtoBytes(activeRosterHash))).willReturn(activeRoster);
        given(rosters.get(new ProtoBytes(candidateRosterHash))).willReturn(candidateRoster);
        final var prepared = new PreparedTssHandoff(candidateRosterHash, 2L);
        final var historyStore = mock(WritableHistoryStore.class);
        prepared.stub(historyStore);
        final var boundary = NOW.plusSeconds(5).plusNanos(123);
        given(historyStore.handoff(activeRoster, candidateRoster, candidateRosterHash, boundary))
                .willReturn(true);
        given(hintsService.handoff(any(), eq(activeRoster), eq(candidateRoster), eq(candidateRosterHash), any()))
                .willReturn(true);
        final var dispatch = mock(Dispatch.class, RETURNS_DEEP_STUBS);
        given(dispatch.consensusNow()).willReturn(boundary);
        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of(
                        "tss.hintsEnabled",
                        "true",
                        "tss.historyEnabled",
                        "true",
                        "tss.forceMockSignatures",
                        "" + mockSignatures));
        final var field = HandleWorkflow.class.getDeclaredField("inFlightDispatch");
        field.setAccessible(true);
        field.set(subject, dispatch);
        final var configure =
                HandleWorkflow.class.getDeclaredMethod("configureTssCallbacks", State.class, AtomicReference.class);
        configure.setAccessible(true);
        configure.invoke(subject, state, new AtomicReference<>());
        final var callback = ArgumentCaptor.forClass(OnProofFinished.class);
        verify(historyService).onFinishedConstruction(callback.capture());
        if (mockSignatures) {
            final var hintsCallback = ArgumentCaptor.forClass(OnHintsFinished.class);
            verify(hintsService).onFinishedConstruction(hintsCallback.capture());
            final var completedHintsStore = mock(WritableHintsStore.class);
            prepared.stub(completedHintsStore);

            hintsCallback.getValue().accept(completedHintsStore, prepared.next(), mock(HintsContext.class));

            // Mock signatures relax the signing denominator, but both persistent generations still adopt together.
            assertEquals(prepared.next(), completedHintsStore.getNextConstruction());
            assertEquals(prepared.active(), completedHintsStore.getActiveConstruction());
            verify(hintsService, never()).handoff(any(), any(), any(), any());
            verify(hintsService, never()).handoff(any(), any(), any(), any(), any());
            verify(historyStore, never()).handoff(any(), any(), any(), any());
        }
        try (final var hintsStores =
                mockConstruction(WritableHintsStoreImpl.class, (store, _) -> prepared.stub(store))) {
            callback.getValue().onFinished(historyStore, prepared.history(), new TreeMap<>());
            verify(historyStore).handoff(activeRoster, candidateRoster, candidateRosterHash, boundary);
            verify(hintsService)
                    .handoff(
                            same(hintsStores.constructed().getFirst()),
                            eq(activeRoster),
                            eq(candidateRoster),
                            eq(candidateRosterHash),
                            any());
            verify(historyService).setLatestHistoryProof(prepared.history().targetProofOrThrow());
            assertEquals(1, hintsStores.constructed().size());
        }
    }

    @Test
    void freshGenesisHandoffKeepsTheProofKeysOfNodesAPendingCandidateRosterDrops() {
        final var activeRosterHash = Bytes.wrap("ACTIVE");
        final var candidateRosterHash = Bytes.wrap("CANDIDATE");
        final var activeRoster = Roster.newBuilder()
                .rosterEntries(
                        RosterEntry.newBuilder().nodeId(0L).weight(1L).build(),
                        RosterEntry.newBuilder().nodeId(1L).weight(1L).build())
                .build();
        final var candidateRoster = Roster.newBuilder()
                .rosterEntries(RosterEntry.newBuilder().nodeId(0L).weight(1L).build())
                .build();
        final var rosterStates = mock(ReadableStates.class);
        final ReadableSingletonState<RosterState> rosterState = mock(ReadableSingletonState.class);
        final ReadableKVState<ProtoBytes, Roster> rosters = mock(ReadableKVState.class);
        given(state.getReadableStates(RosterService.NAME)).willReturn(rosterStates);
        given(rosterStates.<RosterState>getSingleton(ROSTER_STATE_STATE_ID)).willReturn(rosterState);
        given(rosterStates.<ProtoBytes, Roster>get(ROSTERS_STATE_ID)).willReturn(rosters);
        given(rosterState.get())
                .willReturn(RosterState.newBuilder()
                        .candidateRosterHash(candidateRosterHash)
                        .roundRosterPairs(new RoundRosterPair(0, activeRosterHash))
                        .build());
        given(rosters.get(new ProtoBytes(activeRosterHash))).willReturn(activeRoster);
        given(rosters.get(new ProtoBytes(candidateRosterHash))).willReturn(candidateRoster);
        final var historyStore = mock(WritableHistoryStore.class);
        given(historyStore.getActiveConstruction())
                .willReturn(
                        HistoryProofConstruction.newBuilder().constructionId(1L).build());
        // A finished construction that grounds a new chain of trust for the roster the network already has
        final var groundingConstruction = HistoryProofConstruction.newBuilder()
                .constructionId(2L)
                .sourceRosterHash(activeRosterHash)
                .targetRosterHash(activeRosterHash)
                .targetProof(HistoryProof.DEFAULT)
                .build();
        willAnswer(invocation -> {
                    invocation
                            .<OnProofFinished>getArgument(0)
                            .onFinished(historyStore, groundingConstruction, new TreeMap<>());
                    return null;
                })
                .given(historyService)
                .onFinishedConstruction(any());
        // A round with one event and no transactions
        final var creatorId = NodeId.of(0L);
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        lenient().when(event.getConsensusTimestamp()).thenReturn(NOW);
        lenient().when(event.getAllParents()).thenAnswer(ignore -> emptyList());
        lenient().when(event.getCreatorId()).thenReturn(creatorId);
        lenient().when(event.getTransactions()).thenAnswer(ignore -> emptyList());
        lenient().when(networkInfo.nodeInfo(creatorId.id())).thenReturn(mock(NodeInfo.class));
        lenient().when(blockStreamManager.lastIntervalProcessTime()).thenReturn(NOW);
        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of("tss.hintsEnabled", "true", "tss.historyEnabled", "true"));

        subject.handleRound(state, round, txns -> {});

        // The roster does not change, so no node's proof key may be removed
        verify(historyStore).handoff(activeRoster, null, null, null);
    }

    @Test
    void ledgerIdExternalizationDoesNotReuseTheNodeFeeConsensusTime() {
        final var beforeEvents = Instant.ofEpochSecond(1_234_600L, 100);
        final var afterEvents = beforeEvents.plusSeconds(1);
        final var ledgerId = Bytes.wrap("LEDGER_ID");
        final var targetRosterHash = Bytes.wrap("generation roster");
        final var verificationKey = Bytes.wrap("generation verification key");
        final var proof = HistoryProof.newBuilder()
                .targetHistory(History.newBuilder()
                        .addressBookHash(Bytes.wrap("ADDRESS_BOOK_HASH"))
                        .metadata(verificationKey)
                        .build())
                .targetNodeWeights(new ProofNodeWeight(0L, 1L))
                .build();
        final var construction = HistoryProofConstruction.newBuilder()
                .constructionId(1L)
                .targetRosterHash(targetRosterHash)
                .targetProof(proof)
                .build();
        final var historyStore = mock(WritableHistoryStore.class);
        given(historyStore.getActiveConstruction()).willReturn(construction);
        // Stand in for a finished proof; in production the callback fires from the controller, either while
        // reconciling TSS state or while handling the HistoryProofVote that completes the construction
        willAnswer(invocation -> {
                    invocation.<OnProofFinished>getArgument(0).onFinished(historyStore, construction, new TreeMap<>());
                    return null;
                })
                .given(historyService)
                .onFinishedConstruction(any());
        given(historyService.ledgerIdOf(proof)).willReturn(ledgerId);
        given(state.getReadableStates(RosterService.NAME)).willReturn(mock(ReadableStates.class));

        final var creatorId = NodeId.of(0L);
        given(round.getConsensusEvents()).willAnswer(_ -> List.of(event));
        given(event.getConsensusTimestamp()).willReturn(NOW);
        given(event.getAllParents()).willReturn(emptyList());
        given(event.getCreatorId()).willReturn(creatorId);
        final var lastUsedConsTime = new AtomicReference<>(beforeEvents);
        // Stands in for handling the round's transactions, which advances the last-used consensus time
        given(event.getTransactions()).willAnswer(invocation -> {
            lastUsedConsTime.set(afterEvents);
            return emptyList();
        });
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(blockHashSigner.isReady()).willReturn(true);
        given(blockStreamManager.lastUsedConsensusTime()).willAnswer(invocation -> lastUsedConsTime.get());
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);

        givenSubjectWith(
                BLOCKS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of("tss.hintsEnabled", "true", "tss.historyEnabled", "true"));

        // Both dispatches under test run through a real SystemTransactions, so each transaction is assigned the
        // consensus time production would give it; the dispatch is then aborted, since carrying one out needs the
        // entire handle stack
        given(appContext.idFactory()).willReturn(entityIdFactory);
        given(entityIdFactory.newAccountId(anyLong())).willReturn(AccountID.DEFAULT);
        given(networkInfo.addressBook()).willReturn(List.of(creatorInfo));
        final var realSystemTransactions = new SystemTransactions(
                parentTxnFactory,
                fileService,
                networkInfo,
                configProvider,
                dispatchProcessor,
                appContext,
                servicesRegistry,
                blockRecordManager,
                blockStreamManager,
                exchangeRateManager,
                recordCache,
                startupNetworks,
                stakePeriodChanges,
                selfNodeAccountIdManager,
                wrappedRecordBlockHashMigration,
                migrationRootHashSubmissions);
        final var assignedConsTimes = ArgumentCaptor.forClass(Instant.class);
        given(parentTxnFactory.createSystemTxn(any(), any(), assignedConsTimes.capture(), any(), any(), any()))
                .willThrow(new IllegalStateException("Aborting dispatch after its consensus time is assigned"));
        // Mirrors NodeFeeManager.distributeFees(), which forwards its consensus time to dispatchNodePayments()
        given(nodeFeeManager.distributeFees(any(), any(), any())).willAnswer(invocation -> {
            realSystemTransactions.dispatchNodePayments(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    TransferList.newBuilder()
                            .accountAmounts(AccountAmount.newBuilder()
                                    .accountID(AccountID.DEFAULT)
                                    .amount(1L)
                                    .build())
                            .build());
            return true;
        });
        willAnswer(invocation -> {
                    realSystemTransactions.externalizeLedgerId(
                            invocation.getArgument(0),
                            invocation.getArgument(1),
                            invocation.getArgument(2),
                            invocation.getArgument(3),
                            invocation.getArgument(4));
                    return null;
                })
                .given(systemTransactions)
                .externalizeLedgerId(any(), any(), any(), any(), any());

        subject.handleRound(state, round, txns -> {});

        verify(hintsService, never()).setActiveConstruction(any(), any(), any());
        final var consTimes = assignedConsTimes.getAllValues();
        assertEquals(2, consTimes.size(), "Expected the node fee payment and the ledger id publication to dispatch");
        final var nodeFeeConsTime = consTimes.getFirst();
        final var ledgerIdConsTime = consTimes.getLast();
        assertNotEquals(
                nodeFeeConsTime,
                ledgerIdConsTime,
                "The node fee payment and the ledger id publication were assigned the same consensus time, "
                        + nodeFeeConsTime);
        assertTrue(
                ledgerIdConsTime.isAfter(afterEvents),
                "The ledger id publication was assigned " + ledgerIdConsTime + ", which precedes the last transaction "
                        + "handled in the round at " + afterEvents);
    }

    @Test
    void stakePeriodInitializedBeforeFeeDistribution() {
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getConsensusTimestamp()).willReturn(NOW);
        given(event.getTransactions()).willReturn(emptyList());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(NOW);

        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());

        subject.handleRound(state, round, txns -> {});

        final InOrder inOrder = Mockito.inOrder(stakePeriodManager, nodeFeeManager);
        inOrder.verify(stakePeriodManager).setCurrentStakePeriodFor(eq(NOW));
        inOrder.verify(nodeFeeManager).distributeFees(any(), any(), any());
    }

    @Test
    void feeAndRewardDispatchesPrecedeFirstEventUntilSignerIsReady() {
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(event.getConsensusTimestamp()).willReturn(NOW);
        given(event.getTransactions()).willReturn(emptyList());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.getConsensusEvents()).willAnswer(ignore -> List.of(event));
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(NOW);
        given(blockHashSigner.isReady()).willReturn(false);
        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());
        // The round's consensus time is that of its last transaction, which is handled after these dispatches
        final var lastTxnTime = NOW.plusSeconds(1);
        given(round.getConsensusTimestamp()).willReturn(lastTxnTime);

        subject.handleRound(state, round, txns -> {});

        // The mock SystemTransactions reserves the time 100ns before the round's first event
        verify(nodeFeeManager).distributeFees(any(), eq(NOW.minusNanos(100)), any());
        verify(nodeRewardManager).maybeRewardActiveNodes(any(), eq(NOW.minusNanos(100)), any());
    }
}
