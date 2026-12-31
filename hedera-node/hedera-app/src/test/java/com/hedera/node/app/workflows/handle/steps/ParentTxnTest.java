// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.steps;

import static com.hedera.hapi.node.base.HederaFunctionality.CLPR_SUBMIT_BUNDLE;
import static com.hedera.hapi.node.base.HederaFunctionality.CONSENSUS_CREATE_TOPIC;
import static com.hedera.hapi.node.base.HederaFunctionality.STATE_SIGNATURE_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static com.hedera.node.app.service.token.impl.api.TokenServiceApiProvider.TOKEN_SERVICE_API_PROVIDER;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.ACCOUNTS_STATE_ID;
import static com.hedera.node.app.service.token.impl.schemas.V0490TokenSchema.ACCOUNTS_STATE_LABEL;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.INTERNAL_SYSTEM_TRANSACTION;
import static com.hedera.node.app.workflows.handle.TransactionType.ORDINARY_TRANSACTION;
import static com.hedera.node.app.workflows.prehandle.PreHandleResult.Status.UNKNOWN_FAILURE;
import static java.util.Collections.emptyMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.token.CryptoTransferTransactionBody;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.ServicesMain;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.impl.BlockStreamBuilder;
import com.hedera.node.app.blocks.impl.BoundaryStateChangeListener;
import com.hedera.node.app.blocks.impl.ImmediateStateChangeListener;
import com.hedera.node.app.blocks.impl.PairedStreamBuilder;
import com.hedera.node.app.fees.AppFeeCharging;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.fees.FeeManager;
import com.hedera.node.app.records.BlockRecordManager;
import com.hedera.node.app.service.consensus.impl.ConsensusServiceImpl;
import com.hedera.node.app.service.token.TokenService;
import com.hedera.node.app.service.token.api.TokenServiceApi;
import com.hedera.node.app.services.ServiceScopeLookup;
import com.hedera.node.app.spi.authorization.Authorizer;
import com.hedera.node.app.spi.fees.Fees;
import com.hedera.node.app.spi.fees.NodeFeeAccumulator;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.store.ReadableStoreFactory;
import com.hedera.node.app.spi.workflows.PreHandleContext;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.app.throttle.NetworkUtilizationManager;
import com.hedera.node.app.workflows.TransactionChecker;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.dispatcher.TransactionDispatcher;
import com.hedera.node.app.workflows.handle.DispatchProcessor;
import com.hedera.node.app.workflows.handle.dispatch.ChildDispatchFactory;
import com.hedera.node.app.workflows.handle.record.TokenContextImpl;
import com.hedera.node.app.workflows.handle.stack.SavepointStackImpl;
import com.hedera.node.app.workflows.prehandle.PreHandleResult;
import com.hedera.node.app.workflows.prehandle.PreHandleWorkflow;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.State;
import com.swirlds.state.spi.WritableStates;
import com.swirlds.state.test.fixtures.MapWritableKVState;
import java.time.Instant;
import java.util.Map;
import org.hiero.consensus.main.model.ConsensusTransaction;
import org.hiero.consensus.model.transaction.TransactionWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ParentTxnTest {
    private static final long CONGESTION_MULTIPLIER = 2L;
    // 100 nanos reserved for system transactions, 3 preceding records, and 1
    private static final int TXN_OFFSET_NANOS =
            ServicesMain.transactionOffsetNanos(HederaTestConfigBuilder.create().getOrCreateConfig());
    private static final Instant CONSENSUS_NOW = Instant.ofEpochSecond(1_234_567L, 890);
    private static final ConsensusTransaction PLATFORM_TXN = new TransactionWrapper(Bytes.EMPTY);
    private static final AccountID PAYER_ID =
            AccountID.newBuilder().accountNum(1234).build();
    private static final Key AN_ED25519_KEY = Key.newBuilder()
            .ed25519(Bytes.fromHex("0101010101010101010101010101010101010101010101010101010101010101"))
            .build();
    private static final Configuration BOTH_CONFIG = HederaTestConfigBuilder.create()
            .withValue("blockStream.streamMode", "BOTH")
            .getOrCreateConfig();
    private static final Configuration BLOCKS_CONFIG = HederaTestConfigBuilder.create()
            .withValue("blockStream.streamMode", "BLOCKS")
            .getOrCreateConfig();

    @Mock
    private State state;

    @Mock
    private NodeInfo creatorInfo;

    @Mock
    private PreHandleResult preHandleResult;

    @Mock
    private AppFeeCharging appFeeCharging;

    @Mock
    private PreHandleWorkflow preHandleWorkflow;

    @Mock
    private TransactionInfo txnInfo;

    @Mock
    private ImmediateStateChangeListener immediateStateChangeListener;

    @Mock
    private BoundaryStateChangeListener boundaryStateChangeListener;

    @Mock
    private Authorizer authorizer;

    @Mock
    private NetworkInfo networkInfo;

    @Mock
    private FeeManager feeManager;

    @Mock
    private DispatchProcessor dispatchProcessor;

    @Mock
    private ServiceScopeLookup serviceScopeLookup;

    @Mock
    private ExchangeRateManager exchangeRateManager;

    @Mock
    private ChildDispatchFactory childDispatchFactory;

    @Mock
    private TransactionDispatcher dispatcher;

    @Mock
    private NetworkUtilizationManager networkUtilizationManager;

    @Mock
    private BlockRecordManager blockRecordManager;

    @Mock
    private BlockStreamManager blockStreamManager;

    @Mock
    private ConfigProvider configProvider;

    @Mock
    private TransactionChecker transactionChecker;

    @Mock
    private PreHandleWorkflow.ShortCircuitCallback shortCircuitTxnCallback;

    @Mock
    private TokenContextImpl tokenContextImpl;

    @Mock
    private SavepointStackImpl stack;

    @Mock
    private ReadableStoreFactory readableStoreFactory;

    @BeforeEach
    void setUp() {
        lenient().when(txnInfo.functionality()).thenReturn(CONSENSUS_CREATE_TOPIC);
    }

    @Test
    void usesPairedStreamBuilder() {
        givenExistingCreator();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BOTH_CONFIG, 1));

        final var factory = createUserTxnFactory();
        final var subject =
                factory.createTopLevelTxn(state, creatorInfo, PLATFORM_TXN, CONSENSUS_NOW, shortCircuitTxnCallback);

        assertSame(CONSENSUS_CREATE_TOPIC, subject.functionality());
        assertSame(CONSENSUS_NOW, subject.consensusNow());
        assertSame(state, subject.state());
        assertSame(txnInfo, subject.txnInfo());
        assertSame(preHandleResult, subject.preHandleResult());
        assertSame(creatorInfo, subject.creatorInfo());
        assertNotNull(subject.tokenContextImpl());
        assertNotNull(subject.stack());
        assertNotNull(subject.readableStoreFactory());
        assertNotNull(subject.config());

        assertThat(subject.baseBuilder()).isInstanceOf(PairedStreamBuilder.class);
    }

    @Test
    void submitBundleGetsItsOwnFollowingRecords() {
        givenExistingCreator();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BOTH_CONFIG, 1));
        given(txnInfo.functionality()).willReturn(CLPR_SUBMIT_BUNDLE);

        final var subject = createUserTxnFactory()
                .createTopLevelTxn(state, creatorInfo, PLATFORM_TXN, CONSENSUS_NOW, shortCircuitTxnCallback);

        assertThat(subject.stack().childRecordCapacity()).isEqualTo(890);
        assertThat(subject.readableStoreFactory()).isNotNull();
    }

    @Test
    void submitBundleFollowingRecordsEndBeforeTheNextTransactionsReservedTime() {
        final var config = HederaTestConfigBuilder.create()
                .withValue("consensus.handle.maxClprSubmitBundleFollowingRecords", 950)
                .getOrCreateConfig();

        // 1000 nanos between transactions, less the 104 nano offset and 1
        assertThat(TXN_OFFSET_NANOS).isEqualTo(104);
        assertThat(ParentTxnFactory.clprSubmitBundleFollowingRecords(config, TXN_OFFSET_NANOS))
                .isEqualTo(895);
    }

    @Test
    void submitBundleFollowingRecordsUseThePlatformsTransactionSpacing() {
        // The platform spaces transactions 1000 nanos apart, however far apart the property says
        final var wider = HederaTestConfigBuilder.create()
                .withValue("consensus.handle.maxClprSubmitBundleFollowingRecords", 950)
                .withValue("scheduling.consTimeSeparationNanos", 2000)
                .getOrCreateConfig();
        assertThat(ParentTxnFactory.clprSubmitBundleFollowingRecords(wider, TXN_OFFSET_NANOS))
                .isEqualTo(895);

        // A narrower property spacing still lowers the ceiling: 900 - 104 - 1
        final var narrower = HederaTestConfigBuilder.create()
                .withValue("consensus.handle.maxClprSubmitBundleFollowingRecords", 950)
                .withValue("scheduling.consTimeSeparationNanos", 900)
                .getOrCreateConfig();
        assertThat(ParentTxnFactory.clprSubmitBundleFollowingRecords(narrower, TXN_OFFSET_NANOS))
                .isEqualTo(795);
    }

    @Test
    void submitBundleGetsAtLeastTheDefaultFollowingRecords() {
        final var config = HederaTestConfigBuilder.create()
                .withValue("consensus.handle.maxClprSubmitBundleFollowingRecords", 10)
                .getOrCreateConfig();

        assertThat(ParentTxnFactory.clprSubmitBundleFollowingRecords(config, TXN_OFFSET_NANOS))
                .isEqualTo(50);
    }

    @Test
    void submitBundleFollowingRecordsUseTheStartupTransactionOffset() {
        // The offset is fixed at startup, so later changes to the properties it came from do not move the ceiling
        final var changed = HederaTestConfigBuilder.create()
                .withValue("consensus.handle.maxClprSubmitBundleFollowingRecords", 950)
                .withValue("scheduling.reservedSystemTxnNanos", 50)
                .withValue("consensus.handle.maxPrecedingRecords", 1)
                .getOrCreateConfig();
        assertThat(ParentTxnFactory.clprSubmitBundleFollowingRecords(changed, TXN_OFFSET_NANOS))
                .isEqualTo(895);

        // A larger offset at startup lowers it: 1000 - 304 - 1
        assertThat(ParentTxnFactory.clprSubmitBundleFollowingRecords(changed, 304))
                .isEqualTo(695);
    }

    @Test
    void otherTransactionsKeepDefaultFollowingRecords() {
        givenExistingCreator();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BOTH_CONFIG, 1));

        final var subject = createUserTxnFactory()
                .createTopLevelTxn(state, creatorInfo, PLATFORM_TXN, CONSENSUS_NOW, shortCircuitTxnCallback);

        assertThat(subject.stack().childRecordCapacity()).isEqualTo(50);
    }

    @Test
    void returnsNullForStateSignatureTxn() {
        givenExistingCreator();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BLOCKS_CONFIG, 1));
        given(txnInfo.functionality()).willReturn(STATE_SIGNATURE_TRANSACTION);

        final var factory = createUserTxnFactory();
        assertNull(factory.createTopLevelTxn(state, creatorInfo, PLATFORM_TXN, CONSENSUS_NOW, shortCircuitTxnCallback));
    }

    @Test
    void returnsNullForNullCreator() {
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BLOCKS_CONFIG, 1));
        given(preHandleWorkflow.getCurrentPreHandleResult(
                        eq(null), eq(PLATFORM_TXN), any(ReadableStoreFactory.class), eq(shortCircuitTxnCallback)))
                .willReturn(preHandleResult);
        final var factory = createUserTxnFactory();

        assertNull(factory.createTopLevelTxn(state, null, PLATFORM_TXN, CONSENSUS_NOW, shortCircuitTxnCallback));
    }

    @Test
    void constructsDispatchAsExpectedWithCongestionMultiplierGreaterThanOne() {
        givenExistingCreator();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BLOCKS_CONFIG, 1));
        given(txnInfo.payerID()).willReturn(PAYER_ID);
        given(txnInfo.txBody())
                .willReturn(TransactionBody.newBuilder()
                        .transactionID(TransactionID.DEFAULT)
                        .build());
        given(txnInfo.signedTx()).willReturn(SignedTransaction.DEFAULT);
        given(preHandleResult.txnInfoOrThrow()).willReturn(txnInfo);
        given(txnInfo.signatureMap()).willReturn(SignatureMap.DEFAULT);
        given(preHandleResult.payerKey()).willReturn(AN_ED25519_KEY);
        given(preHandleResult.getVerificationResults()).willReturn(emptyMap());
        given(feeManager.congestionMultiplierFor(any(), eq(CONSENSUS_CREATE_TOPIC), any(ReadableStoreFactory.class)))
                .willReturn(CONGESTION_MULTIPLIER);
        given(serviceScopeLookup.getServiceName(any())).willReturn(ConsensusServiceImpl.NAME);
        given(dispatcher.dispatchComputeFees(any())).willReturn(Fees.FREE);

        final var factory = createUserTxnFactory();
        final var subject =
                factory.createTopLevelTxn(state, creatorInfo, PLATFORM_TXN, CONSENSUS_NOW, shortCircuitTxnCallback);

        final var dispatch = factory.createDispatch(subject, ExchangeRateSet.DEFAULT);

        final var inOrder = inOrder(networkUtilizationManager, dispatcher);
        inOrder.verify(networkUtilizationManager).refreshCongestionMultipliers(CONSENSUS_NOW);
        inOrder.verify(dispatcher).dispatchComputeFees(any());
        assertSame(PAYER_ID, dispatch.payerId());
        assertNull(dispatch.handleContext()
                .dispatchMetadata()
                .getMetadataIfPresent(INTERNAL_SYSTEM_TRANSACTION, Boolean.class));
        final var result = ((BlockStreamBuilder) subject.baseBuilder())
                .build(false, null).blockItems().stream()
                        .filter(BlockItem::hasTransactionResult)
                        .findFirst()
                        .map(BlockItem::transactionResultOrThrow)
                        .orElseThrow();
        assertEquals(CONGESTION_MULTIPLIER, result.congestionPricingMultiplier());
    }

    @Test
    void constructsDispatchAsExpectedWithCongestionMultiplierEqualToOne() {
        givenExistingCreator();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BLOCKS_CONFIG, 1));
        given(txnInfo.payerID()).willReturn(PAYER_ID);
        given(txnInfo.txBody())
                .willReturn(TransactionBody.newBuilder()
                        .transactionID(TransactionID.DEFAULT)
                        .build());
        given(txnInfo.signedTx()).willReturn(SignedTransaction.DEFAULT);
        given(txnInfo.signatureMap()).willReturn(SignatureMap.DEFAULT);
        given(preHandleResult.getVerificationResults()).willReturn(emptyMap());
        given(preHandleResult.txnInfoOrThrow()).willReturn(txnInfo);
        given(feeManager.congestionMultiplierFor(any(), eq(CONSENSUS_CREATE_TOPIC), any(ReadableStoreFactory.class)))
                .willReturn(1L);
        given(serviceScopeLookup.getServiceName(any())).willReturn(ConsensusServiceImpl.NAME);
        given(dispatcher.dispatchComputeFees(any())).willReturn(Fees.FREE);

        final var factory = createUserTxnFactory();
        final var subject =
                factory.createTopLevelTxn(state, creatorInfo, PLATFORM_TXN, CONSENSUS_NOW, shortCircuitTxnCallback);

        final var dispatch = factory.createDispatch(subject, ExchangeRateSet.DEFAULT);

        assertSame(PAYER_ID, dispatch.payerId());
        final var result = ((BlockStreamBuilder) subject.baseBuilder())
                .build(false, null).blockItems().stream()
                        .filter(BlockItem::hasTransactionResult)
                        .findFirst()
                        .map(BlockItem::transactionResultOrThrow)
                        .orElseThrow();
        assertEquals(0L, result.congestionPricingMultiplier());
    }

    @SuppressWarnings("ConstantConditions")
    @Test
    void testConstructorWithInvalidParameters() {
        assertThatThrownBy(() -> new ParentTxn(
                        null,
                        CONSENSUS_NOW,
                        state,
                        txnInfo,
                        tokenContextImpl,
                        stack,
                        preHandleResult,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        null,
                        state,
                        txnInfo,
                        tokenContextImpl,
                        stack,
                        preHandleResult,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        null,
                        txnInfo,
                        tokenContextImpl,
                        stack,
                        preHandleResult,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        state,
                        null,
                        tokenContextImpl,
                        stack,
                        preHandleResult,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        state,
                        txnInfo,
                        null,
                        stack,
                        preHandleResult,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        state,
                        txnInfo,
                        tokenContextImpl,
                        null,
                        preHandleResult,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        state,
                        txnInfo,
                        tokenContextImpl,
                        stack,
                        null,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        state,
                        txnInfo,
                        tokenContextImpl,
                        stack,
                        preHandleResult,
                        null,
                        BLOCKS_CONFIG,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        state,
                        txnInfo,
                        tokenContextImpl,
                        stack,
                        preHandleResult,
                        readableStoreFactory,
                        null,
                        creatorInfo))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ParentTxn(
                        CONSENSUS_CREATE_TOPIC,
                        CONSENSUS_NOW,
                        state,
                        txnInfo,
                        tokenContextImpl,
                        stack,
                        preHandleResult,
                        readableStoreFactory,
                        BLOCKS_CONFIG,
                        null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void systemTxnWhosePreHandleFailsUnexpectedlyIsCreatedAsFailInvalid() throws Exception {
        final var body = givenSystemTxnWithExistingPayer();
        willThrow(new IllegalStateException("unexpected"))
                .given(dispatcher)
                .dispatchPreHandle(any(PreHandleContext.class));

        final var factory = createUserTxnFactory();
        final var subject =
                factory.createSystemTxn(state, creatorInfo, CONSENSUS_NOW, ORDINARY_TRANSACTION, PAYER_ID, body);

        verify(dispatcher).dispatchPreHandle(any(PreHandleContext.class));
        assertEquals(UNKNOWN_FAILURE, subject.preHandleResult().status());
        assertEquals(FAIL_INVALID, subject.preHandleResult().responseCode());
    }

    @Test
    void systemTxnWhosePureChecksFailUnexpectedlyIsCreatedAsFailInvalid() throws Exception {
        final var body = givenSystemTxnWithExistingPayer();
        willThrow(new IllegalArgumentException("unexpected"))
                .given(dispatcher)
                .dispatchPureChecks(any(PureChecksContext.class));

        final var factory = createUserTxnFactory();
        final var subject =
                factory.createSystemTxn(state, creatorInfo, CONSENSUS_NOW, ORDINARY_TRANSACTION, PAYER_ID, body);

        verify(dispatcher).dispatchPureChecks(any(PureChecksContext.class));
        verify(dispatcher, never()).dispatchPreHandle(any(PreHandleContext.class));
        assertEquals(UNKNOWN_FAILURE, subject.preHandleResult().status());
        assertEquals(FAIL_INVALID, subject.preHandleResult().responseCode());
    }

    private TransactionBody givenSystemTxnWithExistingPayer() {
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(BLOCKS_CONFIG, 1));
        // The payer must exist with a key for the pre-handle context to be built
        final var accounts = new MapWritableKVState<AccountID, Account>(ACCOUNTS_STATE_ID, ACCOUNTS_STATE_LABEL);
        accounts.put(
                PAYER_ID,
                Account.newBuilder().accountId(PAYER_ID).key(Key.DEFAULT).build());
        // (Not reached when pure checks already fail, so these stubs are lenient)
        final var tokenStates = mock(WritableStates.class);
        lenient().when(tokenStates.<AccountID, Account>get(ACCOUNTS_STATE_ID)).thenReturn(accounts);
        lenient().when(state.getWritableStates(TokenService.NAME)).thenReturn(tokenStates);
        return TransactionBody.newBuilder()
                .transactionID(TransactionID.newBuilder().accountID(PAYER_ID))
                .cryptoTransfer(CryptoTransferTransactionBody.DEFAULT)
                .build();
    }

    private ParentTxnFactory createUserTxnFactory() {
        return new ParentTxnFactory(
                configProvider,
                immediateStateChangeListener,
                boundaryStateChangeListener,
                preHandleWorkflow,
                authorizer,
                networkInfo,
                feeManager,
                appFeeCharging,
                dispatchProcessor,
                serviceScopeLookup,
                exchangeRateManager,
                dispatcher,
                networkUtilizationManager,
                blockRecordManager,
                blockStreamManager,
                childDispatchFactory,
                transactionChecker,
                Map.of(TokenServiceApi.class, TOKEN_SERVICE_API_PROVIDER),
                NodeFeeAccumulator.NOOP,
                TXN_OFFSET_NANOS);
    }

    private void givenExistingCreator() {
        given(preHandleWorkflow.getCurrentPreHandleResult(
                        any(NodeInfo.class),
                        eq(PLATFORM_TXN),
                        any(ReadableStoreFactory.class),
                        eq(shortCircuitTxnCallback)))
                .willReturn(preHandleResult);
        given(preHandleResult.txInfo()).willReturn(txnInfo);
    }
}
