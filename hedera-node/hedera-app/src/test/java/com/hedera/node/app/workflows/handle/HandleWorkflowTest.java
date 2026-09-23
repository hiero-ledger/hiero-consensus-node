// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle;

import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.POST_UPGRADE_WORK;
import static com.hedera.node.app.hints.schemas.V059HintsSchema.ACTIVE_HINTS_CONSTRUCTION_STATE_ID;
import static com.hedera.node.app.history.schemas.V071HistorySchema.ACTIVE_PROOF_CONSTRUCTION_STATE_ID;
import static com.hedera.node.app.history.schemas.V071HistorySchema.LEDGER_ID_STATE_ID;
import static com.hedera.node.app.history.schemas.V071HistorySchema.NEXT_PROOF_CONSTRUCTION_STATE_ID;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.node.app.service.addressbook.impl.schemas.V053AddressBookSchema.NODES_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.ENDPOINT_MANIFEST_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.LEDGER_CONFIGURATION_STATE_ID;
import static com.hedera.node.app.service.entityid.impl.schemas.V0490EntityIdSchema.ENTITY_ID_STATE_ID;
import static com.hedera.node.app.service.entityid.impl.schemas.V0590EntityIdSchema.ENTITY_COUNTS_STATE_ID;
import static com.hedera.node.app.service.entityid.impl.schemas.V0730EntityIdSchema.HIGHEST_NODE_ID_STATE_ID;
import static com.hedera.node.app.service.file.impl.schemas.V0490FileSchema.FILES_STATE_ID;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.STAKING_INFOS_STATE_ID;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.STAKING_NETWORK_REWARDS_STATE_ID;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.BOTH;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static java.util.Collections.emptyIterator;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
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
import com.hedera.hapi.block.stream.output.StateChange;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.hapi.node.base.AccountAmount;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.FileID;
import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.TransferList;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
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
import com.hedera.hapi.platform.event.EventCore;
import com.hedera.hapi.platform.event.EventDescriptor;
import com.hedera.hapi.platform.state.PlatformState;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.blocks.BlockStreamManager;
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
import com.hedera.node.app.spi.migrate.StartupNetworks;
import com.hedera.node.app.spi.records.SelfNodeAccountIdManager;
import com.hedera.node.app.state.HederaRecordCache;
import com.hedera.node.app.throttle.CongestionMetrics;
import com.hedera.node.app.throttle.ThrottleServiceManager;
import com.hedera.node.app.tss.PreparedTssHandoff;
import com.hedera.node.app.tss.TssBlockHashSigner;
import com.hedera.node.app.workflows.OpWorkflowMetrics;
import com.hedera.node.app.workflows.clpr.ClprEndpointManifestReconciler;
import com.hedera.node.app.workflows.handle.cache.CacheWarmer;
import com.hedera.node.app.workflows.handle.record.MigrationRootHashSubmissions;
import com.hedera.node.app.workflows.handle.record.SystemTransactions;
import com.hedera.node.app.workflows.handle.steps.HollowAccountCompletions;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;
import org.apache.logging.log4j.LogManager;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.test.fixtures.CryptoRandomUtils;
import org.hiero.consensus.model.event.ConsensusEvent;
import org.hiero.consensus.model.event.EventDescriptorWrapper;
import org.hiero.consensus.model.hashgraph.Round;
import org.hiero.consensus.model.node.NodeId;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.model.transaction.ConsensusTransaction;
import org.hiero.consensus.model.transaction.TransactionWrapper;
import org.hiero.consensus.platformstate.V0540PlatformStateSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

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
        given(round.iterator())
                .willReturn(List.of(eventFromMissingCreator, eventFromPresentCreator)
                        .iterator())
                .willReturn(List.of(eventFromMissingCreator, eventFromPresentCreator)
                        .iterator());
        given(eventFromPresentCreator.getCreatorId()).willReturn(presentCreatorId);
        given(eventFromMissingCreator.getCreatorId()).willReturn(missingCreatorId);
        given(networkInfo.nodeInfo(presentCreatorId.id())).willReturn(mock(NodeInfo.class));
        given(networkInfo.nodeInfo(missingCreatorId.id())).willReturn(null);
        given(eventFromPresentCreator.consensusTransactionIterator()).willReturn(emptyIterator());
        given(eventFromMissingCreator.consensusTransactionIterator()).willReturn(emptyIterator());
        given(round.getConsensusTimestamp()).willReturn(Instant.ofEpochSecond(12345L));
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(NOW);

        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());

        subject.handleRound(state, round, txns -> {});

        verify(eventFromPresentCreator).consensusTransactionIterator();
        verify(eventFromMissingCreator).consensusTransactionIterator();
        verify(recordCache).resetRoundReceipts();
        verify(recordCache)
                .commitReceipts(any(), any(), same(immediateStateChangeListener), same(blockStreamManager), any());
    }

    @Test
    void writesEachMigrationStateChangeWithBlockTimestamp() {
        given(round.iterator())
                .willReturn(List.of(event).iterator())
                .willReturn(List.of(event).iterator());
        given(event.allParentsIterator()).willReturn(List.of(wrapper).iterator());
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
        given(event.allParentsIterator())
                .willReturn(List.<EventDescriptorWrapper>of().iterator());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);
        given(round.iterator()).willAnswer(invocation -> List.of(event).iterator());
        final var creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.consensusTransactionIterator())
                .willAnswer(invocation -> List.<ConsensusTransaction>of(txn).iterator());

        givenSubjectWith(StreamMode.BLOCKS, BlockStreamWriterMode.FILE, List.of());

        subject.handleRound(state, round, txns -> {});

        final var files = fileStates.<FileID, File>get(FILES_STATE_ID);
        assertNull(files.get(retiredFileId), "retired fee schedule file must be removed from state");
        assertNotNull(files.get(simpleFeesFileId), "unrelated system files must survive");
        assertEquals(1, counts.get().numFiles(), "file entity counter must be decremented");
    }

    @Test
    void disabledClprDoesNotInstantiateEndpointManifestReconciler() throws Exception {
        givenSubjectWith(
                RECORDS,
                BlockStreamWriterMode.FILE,
                emptyList(),
                Map.of("clpr.enabled", "false", "clpr.endpointManifestEnabled", "true"));

        for (final var methodName : List.of("reconcileClprEndpointManifest", "pruneClprEndpointManifestOnUpgrade")) {
            final var method =
                    HandleWorkflow.class.getDeclaredMethod(methodName, com.swirlds.state.State.class, Instant.class);
            method.setAccessible(true);
            method.invoke(subject, state, NOW);
        }

        assertEquals(0, clprEndpointManifestReconcilerProviderCalls.get());
    }

    @Test
    void writeEventHeaderWithNoParentEvents() {
        // Setup event with no parents
        given(event.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(event.allParentsIterator())
                .willReturn(List.<EventDescriptorWrapper>of().iterator());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);

        // Set up the round
        given(round.iterator()).willAnswer(invocationOnMock -> List.of(event).iterator());

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.consensusTransactionIterator())
                .willReturn(List.<ConsensusTransaction>of().iterator());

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
        given(event.allParentsIterator()).willReturn(List.of(parent).iterator());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.consensusTransactionIterator()).willReturn(emptyIterator());

        // Set up the round
        given(round.iterator()).willAnswer(invocationOnMock -> List.of(event).iterator());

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
        given(event.allParentsIterator()).willReturn(List.of(parent).iterator());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.consensusTransactionIterator()).willReturn(emptyIterator());

        // Set up the round
        given(round.iterator()).willAnswer(invocationOnMock -> List.of(event).iterator());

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
        given(event.allParentsIterator())
                .willReturn(List.of(parentInBlock, parentNotInBlock).iterator());
        given(event.getEventCore()).willReturn(EventCore.DEFAULT);

        // Setup node info for event creator
        NodeId creatorId = NodeId.of(0);
        given(event.getCreatorId()).willReturn(creatorId);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.consensusTransactionIterator()).willReturn(emptyIterator());

        // Set up the round
        given(round.iterator()).willAnswer(invocationOnMock -> List.of(event).iterator());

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
                null,
                nodeRewardManager,
                blockBufferService,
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
        given(event.allParentsIterator())
                .willReturn(List.<EventDescriptorWrapper>of().iterator());
        given(blockStreamManager.lastIntervalProcessTime()).willReturn(NOW);
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(event.consensusTransactionIterator()).willReturn(emptyIterator());
        given(round.iterator()).willAnswer(invocationOnMock -> List.of(event).iterator());

        // Create subject with streamToBlockNodes enabled
        givenSubjectWith(BOTH, BlockStreamWriterMode.FILE_AND_GRPC, emptyList());

        subject.handleRound(state, round, txn -> {});

        verify(blockBufferService).ensureNewBlocksPermitted();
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
                .reconcile(any(), any(), any(), reconciliationTimes.capture(), any(), eq(true), any(), eq(false));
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
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean());

        subject.handleRound(state, round, txn -> {});

        final var order = inOrder(historyService, hintsService, callbackStore);
        order.verify(historyService).recoverActiveBook(any(), any(), any());
        order.verify(hintsService).reconcile(any(), any(), any(), any(), any(), anyBoolean(), any());
        order.verify(historyService).reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean());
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
                    .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean());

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
                    .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean());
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
        verify(historyService, never()).reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean());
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
        given(event.allParentsIterator()).willAnswer(ignore -> emptyIterator());
        given(event.consensusTransactionIterator()).willAnswer(ignore -> emptyIterator());
        given(round.iterator()).willAnswer(ignore -> List.of(event).iterator());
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
        given(state.getWritableStates(ClprService.NAME)).willReturn(clprStates);
        given(clprStates.<ClprLedgerConfiguration>getSingleton(LEDGER_CONFIGURATION_STATE_ID))
                .willReturn(ledgerConfiguration);
        given(clprStates.<ClprEndpointManifest>getSingleton(ENDPOINT_MANIFEST_STATE_ID))
                .willReturn(manifest);

        final var method = HandleWorkflow.class.getDeclaredMethod(
                "initializeMissingClprSingletons", com.swirlds.state.State.class);
        method.setAccessible(true);
        method.invoke(subject, state);

        verify(ledgerConfiguration).put(any(ClprLedgerConfiguration.class));
        verify(manifest).put(any(ClprEndpointManifest.class));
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
        final var context = new HintsContext(
                mock(HintsLibrary.class), () -> configProvider.getConfiguration(), mock(HintsSigningMetrics.class));
        hintsService = spy(HintsServiceFixtures.serviceOver(context));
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
                .reconcile(any(), any(), any(), any(), any(), anyBoolean(), any(), anyBoolean());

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
        given(round.iterator()).willAnswer(ignore -> List.of(freezeEvent).iterator());
        given(freezeEvent.getCreatorId()).willReturn(creatorId);
        given(freezeEvent.getConsensusTimestamp()).willReturn(NOW);
        given(freezeEvent.getHash()).willReturn(CryptoRandomUtils.randomHash());
        given(freezeEvent.allParentsIterator())
                .willReturn(List.<EventDescriptorWrapper>of().iterator());
        given(freezeEvent.getEventCore()).willReturn(EventCore.DEFAULT);
        given(freezeEvent.consensusTransactionIterator()).willReturn(emptyIterator());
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
        given(event.consensusTransactionIterator()).willReturn(emptyIterator());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.iterator()).willAnswer(ignore -> List.of(event).iterator());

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
        given(event.consensusTransactionIterator()).willReturn(emptyIterator());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.iterator()).willAnswer(ignore -> List.of(event).iterator());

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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedWeightRotationWaitsForHistory(final boolean mockSignatures) throws Exception {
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
        given(historyStore.handoff(activeRoster, candidateRoster, candidateRosterHash))
                .willReturn(true);
        given(hintsService.handoff(any(), eq(activeRoster), eq(candidateRoster), eq(candidateRosterHash), any()))
                .willReturn(true);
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
        final var dispatch = mock(Dispatch.class, RETURNS_DEEP_STUBS);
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
            verify(historyStore, never()).handoff(any(), any(), any());
        }
        try (final var hintsStores =
                mockConstruction(WritableHintsStoreImpl.class, (store, _) -> prepared.stub(store))) {
            callback.getValue().onFinished(historyStore, prepared.history(), new TreeMap<>());
            verify(historyStore).handoff(activeRoster, candidateRoster, candidateRosterHash);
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
        given(round.iterator()).willAnswer(_ -> List.of(event).iterator());
        given(event.getConsensusTimestamp()).willReturn(NOW);
        given(event.allParentsIterator()).willReturn(emptyIterator());
        given(event.getCreatorId()).willReturn(creatorId);
        final var lastUsedConsTime = new AtomicReference<>(beforeEvents);
        // Stands in for handling the round's transactions, which advances the last-used consensus time
        given(event.consensusTransactionIterator()).willAnswer(invocation -> {
            lastUsedConsTime.set(afterEvents);
            return emptyIterator();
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
                initTrigger,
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
        given(event.consensusTransactionIterator()).willReturn(emptyIterator());
        given(networkInfo.nodeInfo(creatorId.id())).willReturn(mock(NodeInfo.class));
        given(round.iterator()).willAnswer(ignore -> List.of(event).iterator());
        given(blockRecordManager.consTimeOfLastHandledTxn()).willReturn(NOW);
        given(blockRecordManager.lastIntervalProcessTime()).willReturn(NOW);

        givenSubjectWith(RECORDS, BlockStreamWriterMode.FILE, emptyList());

        subject.handleRound(state, round, txns -> {});

        final InOrder inOrder = Mockito.inOrder(stakePeriodManager, nodeFeeManager);
        inOrder.verify(stakePeriodManager).setCurrentStakePeriodFor(eq(NOW));
        inOrder.verify(nodeFeeManager).distributeFees(any(), any(), any());
    }
}
