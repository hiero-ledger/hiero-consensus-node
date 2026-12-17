// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.throttle;

import static com.hedera.hapi.node.base.HederaFunctionality.CONSENSUS_SUBMIT_MESSAGE;
import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_CALL;
import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_CREATE;
import static com.hedera.hapi.node.base.HederaFunctionality.CRYPTO_CREATE;
import static com.hedera.hapi.node.base.HederaFunctionality.CRYPTO_TRANSFER;
import static com.hedera.hapi.node.base.HederaFunctionality.ETHEREUM_TRANSACTION;
import static com.hedera.hapi.node.base.HederaFunctionality.HOOK_DISPATCH;
import static com.hedera.hapi.node.base.HederaFunctionality.TOKEN_ASSOCIATE_TO_ACCOUNT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CONSENSUS_GAS_EXHAUSTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_ACCOUNT_AMOUNTS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.REJECTED_BY_ACCOUNT_ALLOWANCE_HOOK;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.THROTTLED_AT_CONSENSUS;
import static com.hedera.node.app.spi.workflows.HandleContext.ConsensusThrottling.OFF;
import static com.hedera.node.app.spi.workflows.HandleContext.ConsensusThrottling.ON;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.EMPTY_METADATA;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.ATTEMPTED_HOOK_CALL_GAS_LIMITS;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.CLPR_GAS_RESERVATION;
import static com.hedera.node.app.throttle.ThrottleAccumulator.ThrottleType.BACKEND_THROTTLE;
import static java.util.Objects.requireNonNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.base.AccountAmount;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.EvmHookCall;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.HookCall;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.base.TransferList;
import com.hedera.hapi.node.clpr.ClprCreateChannelTransactionBody;
import com.hedera.hapi.node.clpr.ClprSubmitBundleTransactionBody;
import com.hedera.hapi.node.contract.ContractCallTransactionBody;
import com.hedera.hapi.node.contract.ContractCreateTransactionBody;
import com.hedera.hapi.node.contract.EthereumTransactionBody;
import com.hedera.hapi.node.hooks.HookDispatchTransactionBody;
import com.hedera.hapi.node.hooks.HookExecution;
import com.hedera.hapi.node.token.CryptoTransferTransactionBody;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.ThrottleBucket;
import com.hedera.hapi.node.transaction.ThrottleDefinitions;
import com.hedera.hapi.node.transaction.ThrottleGroup;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.fees.congestion.CongestionMultipliers;
import com.hedera.node.app.hapi.utils.ethereum.EthTxData;
import com.hedera.node.app.hapi.utils.throttles.LeakyBucketDeterministicThrottle;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.store.ReadableStoreFactory;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata;
import com.hedera.node.app.throttle.CongestionThrottleService;
import com.hedera.node.app.throttle.NetworkUtilizationManager;
import com.hedera.node.app.throttle.NetworkUtilizationManagerImpl;
import com.hedera.node.app.throttle.ThrottleAccumulator;
import com.hedera.node.app.throttle.ThrottleServiceManager;
import com.hedera.node.app.workflows.OpWorkflowMetrics;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.handle.Dispatch;
import com.hedera.node.app.workflows.handle.record.RecordStreamBuilder;
import com.hedera.node.app.workflows.handle.stack.SavepointStackImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.spi.ReadableStates;
import java.time.Instant;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DispatchUsageManagerTest {
    private static final long GAS_USED = 123L;
    private static final long GAS_LIMIT = 456L;
    public static final Bytes ETH_WITH_TO_ADDRESS = Bytes.fromHex(
            "02f8ad82012a80a000000000000000000000000000000000000000000000000000000000000003e8a0000000000000000000000000000000000000000000000000000000746a528800831e848094fee687d5088faff48013a6767505c027e2742536880de0b6b3a764000080c080a0f5ddf2394311e634e2147bf38583a017af45f4326bdf5746cac3a1110f973e4fa025bad52d9a9f8b32eb983c9fb8959655258bd75e2826b2c6a48d4c26ec30d112");
    public static final EthTxData ETH_DATA_WITH_TO_ADDRESS =
            requireNonNull(EthTxData.populateEthTxData(ETH_WITH_TO_ADDRESS.toByteArray()));
    private static final Instant CONSENSUS_NOW = Instant.ofEpochSecond(1_234_567L, 890);
    public static final Configuration DEFAULT_CONFIG = HederaTestConfigBuilder.create()
            .withValue("contracts.throttle.throttleByGas", "true")
            .getOrCreateConfig();
    private static final long MAX_HOOK_GAS_LIMIT = 100_000L;
    private static final long GAS_IN_USE = 500_000L;
    private static final Configuration HOOK_GAS_CONFIG = HederaTestConfigBuilder.create()
            .withValue("contracts.throttle.throttleByGas", true)
            .withValue("contracts.maxGasPerSec", MAX_HOOK_GAS_LIMIT)
            .withValue("contracts.maxGasPerSecBackend", 1_000_000L)
            .getOrCreateConfig();
    private static final AccountID HOOK_OWNER_ID =
            AccountID.newBuilder().accountNum(5_678).build();
    private static final AccountID OTHER_HOOK_OWNER_ID =
            AccountID.newBuilder().accountNum(5_679).build();
    private static final AccountID CREATOR_ACCOUNT_ID =
            AccountID.newBuilder().accountNum(3).build();
    private static final AccountID OTHER_NODE_ID =
            AccountID.newBuilder().accountNum(4).build();
    private static final AccountID PAYER_ACCOUNT_ID =
            AccountID.newBuilder().accountNum(1_234).build();
    private static final TransactionBody NONDESCRIPT_TXN_BODY = TransactionBody.newBuilder()
            .nodeAccountID(CREATOR_ACCOUNT_ID)
            .transactionID(
                    TransactionID.newBuilder().accountID(PAYER_ACCOUNT_ID).build())
            .build();
    private static final TransactionBody CONTRACT_CALL_TXN_BODY = TransactionBody.newBuilder()
            .transactionID(
                    TransactionID.newBuilder().accountID(PAYER_ACCOUNT_ID).build())
            .contractCall(
                    ContractCallTransactionBody.newBuilder().gas(GAS_LIMIT).build())
            .build();
    private static final TransactionBody CONTRACT_CREATE_TXN_BODY = TransactionBody.newBuilder()
            .transactionID(
                    TransactionID.newBuilder().accountID(PAYER_ACCOUNT_ID).build())
            .contractCreateInstance(
                    ContractCreateTransactionBody.newBuilder().gas(GAS_LIMIT).build())
            .build();
    private static final TransactionBody ETH_TXN_BODY = TransactionBody.newBuilder()
            .transactionID(
                    TransactionID.newBuilder().accountID(PAYER_ACCOUNT_ID).build())
            .ethereumTransaction(EthereumTransactionBody.newBuilder()
                    .ethereumData(ETH_WITH_TO_ADDRESS)
                    .build())
            .build();
    private static final TransactionInfo ETH_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, ETH_TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, ETHEREUM_TRANSACTION, null);
    private static final TransactionInfo CRYPTO_TRANSFER_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, NONDESCRIPT_TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, CRYPTO_TRANSFER, null);
    private static final TransactionInfo CONTRACT_CALL_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, CONTRACT_CALL_TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, CONTRACT_CALL, null);
    private static final TransactionInfo CONTRACT_CREATE_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT,
            CONTRACT_CREATE_TXN_BODY,
            SignatureMap.DEFAULT,
            Bytes.EMPTY,
            CONTRACT_CREATE,
            null);
    private static final TransactionInfo SUBMIT_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT,
            NONDESCRIPT_TXN_BODY,
            SignatureMap.DEFAULT,
            Bytes.EMPTY,
            CONSENSUS_SUBMIT_MESSAGE,
            null);
    private static final TransactionInfo HOOKED_TRANSFER_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT,
            TransactionBody.newBuilder()
                    .transactionID(TransactionID.newBuilder()
                            .accountID(PAYER_ACCOUNT_ID)
                            .build())
                    .cryptoTransfer(CryptoTransferTransactionBody.newBuilder()
                            .transfers(TransferList.newBuilder()
                                    .accountAmounts(
                                            AccountAmount.newBuilder()
                                                    .accountID(HOOK_OWNER_ID)
                                                    .amount(-1L)
                                                    .preTxAllowanceHook(hookCallWithGas(40_000L))
                                                    .build(),
                                            AccountAmount.newBuilder()
                                                    .accountID(OTHER_HOOK_OWNER_ID)
                                                    .amount(+1L)
                                                    .prePostTxAllowanceHook(hookCallWithGas(30_000L))
                                                    .build())
                                    .build())
                            .build())
                    .build(),
            SignatureMap.DEFAULT,
            Bytes.EMPTY,
            CRYPTO_TRANSFER,
            null);

    @Mock
    private NetworkInfo networkInfo;

    @Mock
    private NodeInfo selfNodeInfo;

    @Mock
    private ReadableStoreFactory readableStoreFactory;

    @Mock
    private ReadableAccountStore readableAccountStore;

    @Mock
    private ReadableStates readableStates;

    @Mock
    private RecordStreamBuilder recordBuilder;

    @Mock
    private OpWorkflowMetrics opWorkflowMetrics;

    @Mock
    private ThrottleServiceManager throttleServiceManager;

    @Mock
    private NetworkUtilizationManager networkUtilizationManager;

    @Mock
    private SavepointStackImpl stack;

    @Mock
    private Dispatch dispatch;

    @Mock
    private HandleContext handleContext;

    private DispatchUsageManager subject;

    @BeforeEach
    void setUp() {
        subject = new DispatchUsageManager(
                networkInfo, opWorkflowMetrics, throttleServiceManager, networkUtilizationManager);
    }

    @Test
    void doesNotScreenIfThrottleStrategyOff() throws ThrottleException {
        given(dispatch.throttleStrategy()).willReturn(OFF);

        subject.screenForCapacity(dispatch);

        verifyNoInteractions(networkUtilizationManager);
    }

    @Test
    void throwsGasThrottleExceptionIfGasThrottled() {
        given(dispatch.txnInfo()).willReturn(CONTRACT_CALL_TXN_INFO);
        given(dispatch.consensusNow()).willReturn(CONSENSUS_NOW);
        given(dispatch.stack()).willReturn(stack);
        given(networkUtilizationManager.wasLastTxnGasThrottled()).willReturn(true);
        given(dispatch.throttleStrategy()).willReturn(ON);

        Assertions.assertThatThrownBy(() -> subject.screenForCapacity(dispatch))
                .isInstanceOf(ThrottleException.class)
                .extracting(ex -> ((ThrottleException) ex).getStatus())
                .isEqualTo(CONSENSUS_GAS_EXHAUSTED);

        verify(throttleServiceManager, never()).saveThrottleSnapshotsAndCongestionLevelStartsTo(any());
    }

    @Test
    void throwsNativeThrottleExceptionIfThrottled() {
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.consensusNow()).willReturn(CONSENSUS_NOW);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.throttleStrategy()).willReturn(ON);
        given(networkUtilizationManager.trackTxn(CRYPTO_TRANSFER_TXN_INFO, CONSENSUS_NOW, stack))
                .willReturn(true);

        Assertions.assertThatThrownBy(() -> subject.screenForCapacity(dispatch))
                .isInstanceOf(ThrottleException.class)
                .extracting(ex -> ((ThrottleException) ex).getStatus())
                .isEqualTo(THROTTLED_AT_CONSENSUS);

        verify(throttleServiceManager, never()).saveThrottleSnapshotsAndCongestionLevelStartsTo(any());
    }

    @Test
    void doesNotThrowIfNotThrottled() throws ThrottleException {
        final var inOrder = inOrder(networkUtilizationManager, throttleServiceManager);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.consensusNow()).willReturn(CONSENSUS_NOW);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.throttleStrategy()).willReturn(ON);
        given(stack.getReadableStates(CongestionThrottleService.NAME)).willReturn(readableStates);

        subject.screenForCapacity(dispatch);

        inOrder.verify(throttleServiceManager).resetThrottlesUnconditionally(readableStates);
        inOrder.verify(networkUtilizationManager).trackTxn(CRYPTO_TRANSFER_TXN_INFO, CONSENSUS_NOW, stack);
        inOrder.verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void alwaysSavesThrottleUsageSnapshotsForSafety() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(recordBuilder.status()).willReturn(SUCCESS);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(dispatch.stack()).willReturn(stack);

        subject.finalizeAndSaveUsage(dispatch);

        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void onlySnapshotsForNonAutoCreatingOperations() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(SUBMIT_TXN_INFO);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);

        subject.finalizeAndSaveUsage(dispatch);

        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
        verifyNoInteractions(opWorkflowMetrics);
    }

    @Test
    void leaksUnusedGasForContractCall() {
        givenRefundMetadata(EMPTY_METADATA);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CONTRACT_CALL_TXN_INFO);
        given(recordBuilder.hasContractResult()).willReturn(true);
        given(recordBuilder.getGasUsedForContractTxn()).willReturn(GAS_USED);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(dispatch.config()).willReturn(DEFAULT_CONFIG);
        given(dispatch.stack()).willReturn(stack);

        subject.finalizeAndSaveUsage(dispatch);

        verify(opWorkflowMetrics).addGasUsed(GAS_USED);
        verify(networkUtilizationManager).leakUnusedGasPreviouslyReserved(CONTRACT_CALL_TXN_INFO, GAS_LIMIT - GAS_USED);
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void leaksUnusedGasForContractCreate() {
        givenRefundMetadata(EMPTY_METADATA);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CONTRACT_CREATE_TXN_INFO);
        given(recordBuilder.hasContractResult()).willReturn(true);
        given(recordBuilder.getGasUsedForContractTxn()).willReturn(GAS_USED);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(dispatch.config()).willReturn(DEFAULT_CONFIG);
        given(dispatch.stack()).willReturn(stack);

        subject.finalizeAndSaveUsage(dispatch);

        verify(opWorkflowMetrics).addGasUsed(GAS_USED);
        verify(networkUtilizationManager)
                .leakUnusedGasPreviouslyReserved(CONTRACT_CREATE_TXN_INFO, GAS_LIMIT - GAS_USED);
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void leaksUnusedGasForEthTx() {
        givenRefundMetadata(EMPTY_METADATA);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(ETH_TXN_INFO);
        given(recordBuilder.hasContractResult()).willReturn(true);
        given(recordBuilder.getGasUsedForContractTxn()).willReturn(GAS_USED);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(dispatch.config()).willReturn(DEFAULT_CONFIG);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);

        subject.finalizeAndSaveUsage(dispatch);

        verify(opWorkflowMetrics).addGasUsed(GAS_USED);
        verify(networkUtilizationManager)
                .leakUnusedGasPreviouslyReserved(ETH_TXN_INFO, ETH_DATA_WITH_TO_ADDRESS.gasLimit() - GAS_USED);
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @ParameterizedTest
    @CsvSource({
        "3, CLPR_SUBMIT_BUNDLE, true, true",
        "1234, CLPR_SUBMIT_BUNDLE, true, true",
        "3, CLPR_CREATE_CHANNEL, true, false",
        "1234, CLPR_CREATE_CHANNEL, true, true",
        "3, CONTRACT_CALL, true, false",
        "3, CLPR_SUBMIT_BUNDLE, false, false",
        "1234, CLPR_SUBMIT_BUNDLE, false, false"
    })
    void verifierRefundUsesParentReservation(
            final long payerNum,
            final HederaFunctionality parentFunction,
            final boolean throttleByGas,
            final boolean reservesGas)
            throws ThrottleException {
        final long gasLimit = 2_000_000L;
        final long gasUsed = 100_000L;
        final long otherGasUsed = 300_000L;
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", true)
                .withValue("clpr.verifierGasLimit", gasLimit)
                .withValue("contracts.throttle.throttleByGas", throttleByGas)
                .withValue("contracts.maxGasPerSecBackend", 3_000_000L)
                .getOrCreateConfig();
        final var throttle = new ThrottleAccumulator(() -> config, () -> 1, BACKEND_THROTTLE);
        throttle.applyGasConfig();
        throttle.rebuildFor(ThrottleDefinitions.newBuilder()
                .throttleBuckets(ThrottleBucket.newBuilder()
                        .name("Verifier")
                        .burstPeriodMs(1000)
                        .throttleGroups(ThrottleGroup.newBuilder()
                                .milliOpsPerSec(10_000)
                                .operations(parentFunction)
                                .build())
                        .build())
                .build());
        final var gasThrottle = throttle.gasLimitThrottle();
        Assertions.assertThat(gasThrottle.allow(CONSENSUS_NOW, otherGasUsed)).isTrue();
        final var utilization = new NetworkUtilizationManagerImpl(throttle, mock(CongestionMultipliers.class));
        subject = new DispatchUsageManager(networkInfo, opWorkflowMetrics, throttleServiceManager, utilization);
        final var payer = AccountID.newBuilder().accountNum(payerNum).build();
        final var parentBodyBuilder = TransactionBody.newBuilder()
                .transactionID(TransactionID.newBuilder().accountID(payer));
        switch (parentFunction) {
            case CLPR_SUBMIT_BUNDLE -> parentBodyBuilder.clprSubmitBundle(ClprSubmitBundleTransactionBody.DEFAULT);
            case CLPR_CREATE_CHANNEL -> parentBodyBuilder.clprCreateChannel(ClprCreateChannelTransactionBody.DEFAULT);
            default ->
                parentBodyBuilder.contractCall(
                        ContractCallTransactionBody.newBuilder().gas(gasLimit));
        }
        final var parentBody = parentBodyBuilder.build();
        final var parentInfo = new TransactionInfo(
                SignedTransaction.DEFAULT, parentBody, SignatureMap.DEFAULT, Bytes.EMPTY, parentFunction, null);
        final var parentMetadata = new DispatchMetadata(EMPTY_METADATA);
        if (throttleByGas) {
            givenRefundMetadata(parentMetadata);
        }
        given(dispatch.throttleStrategy()).willReturn(ON);
        given(dispatch.txnInfo()).willReturn(parentInfo);
        given(dispatch.config()).willReturn(config);
        given(dispatch.consensusNow()).willReturn(CONSENSUS_NOW);
        given(dispatch.stack()).willReturn(stack);

        subject.screenForCapacity(dispatch);

        Assertions.assertThat(gasThrottle.used()).isEqualTo(otherGasUsed + (reservesGas ? gasLimit : 0));
        Assertions.assertThat(parentMetadata
                        .getMetadata(CLPR_GAS_RESERVATION, TransactionInfo.class)
                        .isPresent())
                .isEqualTo(reservesGas);
        final var childBody = parentBody
                .copyBuilder()
                .contractCall(ContractCallTransactionBody.newBuilder().gas(gasLimit))
                .build();
        final var childInfo = new TransactionInfo(
                SignedTransaction.DEFAULT, childBody, SignatureMap.DEFAULT, Bytes.EMPTY, CONTRACT_CALL, null);
        // DispatchHandleContext passes this reservation only to the direct verifier child.
        if (throttleByGas) {
            given(handleContext.dispatchMetadata()).willReturn(new DispatchMetadata(parentMetadata));
        }
        given(dispatch.txnInfo()).willReturn(childInfo);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.hasContractResult()).willReturn(true);
        given(recordBuilder.getGasUsedForContractTxn()).willReturn(gasUsed);

        subject.finalizeAndSaveUsage(dispatch);

        Assertions.assertThat(gasThrottle.used()).isEqualTo(otherGasUsed + (reservesGas ? gasUsed : 0));
    }

    private void givenRefundMetadata(final DispatchMetadata metadata) {
        given(dispatch.handleContext()).willReturn(handleContext);
        given(handleContext.dispatchMetadata()).willReturn(metadata);
    }

    @Test
    void doesNotLeakUnusedGasForContractOperationWithoutResult() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CONTRACT_CALL_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(dispatch.stack()).willReturn(stack);

        subject.finalizeAndSaveUsage(dispatch);

        verify(opWorkflowMetrics, never()).addGasUsed(GAS_USED);
        verify(networkUtilizationManager, never()).leakUnusedGasPreviouslyReserved(any(), anyLong());
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @ParameterizedTest
    @CsvSource({"40000, 10000", "100000, 25000"})
    void hookDispatchLeaksUnusedReservableGas(final long hookGasLimit, final long gasUsed) {
        final var gasThrottle = givenBackendGasThrottleWithUsage(GAS_IN_USE);
        givenFinishedHookDispatch(hookGasLimit, gasUsed);
        givenRefundMetadata(EMPTY_METADATA);

        subject.finalizeAndSaveUsage(dispatch);

        verify(opWorkflowMetrics).addGasUsed(gasUsed);
        Assertions.assertThat(gasThrottle.used()).isEqualTo(GAS_IN_USE - (hookGasLimit - gasUsed));
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @ParameterizedTest
    @CsvSource({"100001, 0", "-1, 0", "40000, 40000", "40000, 50000"})
    void hookDispatchLeaksNoGasWithoutUnusedReservableGas(final long hookGasLimit, final long gasUsed) {
        final var gasThrottle = givenBackendGasThrottleWithUsage(GAS_IN_USE);
        givenFinishedHookDispatch(hookGasLimit, gasUsed);

        subject.finalizeAndSaveUsage(dispatch);

        verify(opWorkflowMetrics).addGasUsed(gasUsed);
        Assertions.assertThat(gasThrottle.used()).isEqualTo(GAS_IN_USE);
        verify(dispatch, never()).handleContext();
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void contractCallAboveMaxHookGasLimitLeaksGasLimitMinusGasUsed() {
        final var gasThrottle = givenBackendGasThrottleWithUsage(GAS_IN_USE);
        final long gasLimit = 2 * MAX_HOOK_GAS_LIMIT;
        final var body = TransactionBody.newBuilder()
                .transactionID(
                        TransactionID.newBuilder().accountID(PAYER_ACCOUNT_ID).build())
                .contractCall(
                        ContractCallTransactionBody.newBuilder().gas(gasLimit).build())
                .build();
        given(dispatch.txnInfo())
                .willReturn(new TransactionInfo(
                        SignedTransaction.DEFAULT, body, SignatureMap.DEFAULT, Bytes.EMPTY, CONTRACT_CALL, null));
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.hasContractResult()).willReturn(true);
        given(recordBuilder.getGasUsedForContractTxn()).willReturn(GAS_USED);
        given(dispatch.config()).willReturn(HOOK_GAS_CONFIG);
        given(dispatch.stack()).willReturn(stack);
        givenRefundMetadata(EMPTY_METADATA);

        subject.finalizeAndSaveUsage(dispatch);

        Assertions.assertThat(gasThrottle.used()).isEqualTo(GAS_IN_USE - (gasLimit - GAS_USED));
    }

    @Test
    void transferReservesHookGasAndItsHookDispatchesLeakTheirUnusedGas() throws ThrottleException {
        final var gasThrottle = givenBackendGasThrottleWithUsage(0L);
        givenScreenedHookedTransfer();

        subject.screenForCapacity(dispatch);

        Assertions.assertThat(gasThrottle.used()).isEqualTo(40_000L + 2 * 30_000L);

        givenRefundMetadata(EMPTY_METADATA);
        givenFinishedHookDispatch(40_000L, 10_000L);
        subject.finalizeAndSaveUsage(dispatch);
        givenFinishedHookDispatch(30_000L, 5_000L);
        subject.finalizeAndSaveUsage(dispatch);
        givenFinishedHookDispatch(30_000L, 7_000L);
        subject.finalizeAndSaveUsage(dispatch);

        Assertions.assertThat(gasThrottle.used()).isEqualTo(10_000L + 5_000L + 7_000L);
    }

    @Test
    void failedTransferLeaksTheGasReservedForTheHookCallsItNeverAttempted() throws ThrottleException {
        final var gasThrottle = givenBackendGasThrottleWithUsage(0L);
        givenScreenedHookedTransfer();
        subject.screenForCapacity(dispatch);
        // The pre-only hook used 10,000 of its 40,000 gas and rejected, so the pre-post hook never ran
        givenRefundMetadata(EMPTY_METADATA);
        givenFinishedHookDispatch(40_000L, 10_000L);
        subject.finalizeAndSaveUsage(dispatch);

        given(dispatch.txnInfo()).willReturn(HOOKED_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(recordBuilder.status()).willReturn(REJECTED_BY_ACCOUNT_ALLOWANCE_HOOK);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(handleContext.dispatchMetadata())
                .willReturn(new DispatchMetadata(ATTEMPTED_HOOK_CALL_GAS_LIMITS, new long[] {40_000L}));
        subject.finalizeAndSaveUsage(dispatch);

        Assertions.assertThat(gasThrottle.used()).isEqualTo(10_000L);
    }

    @Test
    void transferLeaksNoHookGasWithoutConsensusThrottling() {
        given(dispatch.throttleStrategy()).willReturn(OFF);
        given(dispatch.txnInfo()).willReturn(HOOKED_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.SCHEDULED);
        given(dispatch.stack()).willReturn(stack);

        subject.finalizeAndSaveUsage(dispatch);

        verify(dispatch, never()).handleContext();
        verifyNoInteractions(networkUtilizationManager);
    }

    @Test
    void transferLeaksNoHookGasWhenGasIsNotThrottled() {
        given(dispatch.throttleStrategy()).willReturn(ON);
        given(dispatch.config())
                .willReturn(HederaTestConfigBuilder.create()
                        .withValue("contracts.throttle.throttleByGas", false)
                        .getOrCreateConfig());
        given(dispatch.txnInfo()).willReturn(HOOKED_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        given(dispatch.stack()).willReturn(stack);

        subject.finalizeAndSaveUsage(dispatch);

        verify(dispatch, never()).handleContext();
        verifyNoInteractions(networkUtilizationManager);
    }

    /**
     * Stubs a dispatch of a transfer with a pre-only hook of 40,000 gas and a pre-post hook of 30,000 gas, ready to be
     * screened for capacity.
     */
    private void givenScreenedHookedTransfer() {
        given(dispatch.throttleStrategy()).willReturn(ON);
        given(dispatch.txnInfo()).willReturn(HOOKED_TRANSFER_TXN_INFO);
        given(dispatch.consensusNow()).willReturn(CONSENSUS_NOW);
        given(dispatch.stack()).willReturn(stack);
        given(stack.getReadableStates(any())).willReturn(readableStates);
    }

    private LeakyBucketDeterministicThrottle givenBackendGasThrottleWithUsage(final long gasInUse) {
        final var throttle = new ThrottleAccumulator(() -> HOOK_GAS_CONFIG, () -> 1, BACKEND_THROTTLE);
        throttle.applyGasConfig();
        throttle.rebuildFor(ThrottleDefinitions.newBuilder()
                .throttleBuckets(ThrottleBucket.newBuilder()
                        .name("Transfers")
                        .burstPeriodMs(1000)
                        .throttleGroups(ThrottleGroup.newBuilder()
                                .milliOpsPerSec(10_000)
                                .operations(CRYPTO_TRANSFER)
                                .build())
                        .build())
                .build());
        final var gasThrottle = throttle.gasLimitThrottle();
        Assertions.assertThat(gasThrottle.allow(CONSENSUS_NOW, gasInUse)).isTrue();
        subject = new DispatchUsageManager(
                networkInfo,
                opWorkflowMetrics,
                throttleServiceManager,
                new NetworkUtilizationManagerImpl(throttle, mock(CongestionMultipliers.class)));
        return gasThrottle;
    }

    private void givenFinishedHookDispatch(final long hookGasLimit, final long gasUsed) {
        final var body = TransactionBody.newBuilder()
                .transactionID(
                        TransactionID.newBuilder().accountID(PAYER_ACCOUNT_ID).build())
                .hookDispatch(HookDispatchTransactionBody.newBuilder()
                        .execution(HookExecution.newBuilder()
                                .call(hookCallWithGas(hookGasLimit))
                                .build())
                        .build())
                .build();
        given(dispatch.txnInfo())
                .willReturn(new TransactionInfo(
                        SignedTransaction.DEFAULT, body, SignatureMap.DEFAULT, Bytes.EMPTY, HOOK_DISPATCH, null));
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.hasContractResult()).willReturn(true);
        given(recordBuilder.getGasUsedForContractTxn()).willReturn(gasUsed);
        given(dispatch.config()).willReturn(HOOK_GAS_CONFIG);
        given(dispatch.stack()).willReturn(stack);
    }

    private static HookCall hookCallWithGas(final long gasLimit) {
        return HookCall.newBuilder()
                .hookId(1L)
                .evmHookCall(EvmHookCall.newBuilder().gasLimit(gasLimit).build())
                .build();
    }

    @Test
    void reclaimsSelfFrontendCapacityOnFailedImplicitCreation() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(1);
        given(networkInfo.selfNodeInfo()).willReturn(selfNodeInfo);
        given(selfNodeInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.finalizeAndSaveUsage(dispatch);

        verify(throttleServiceManager).reclaimFrontendThrottleCapacity(1, CRYPTO_CREATE, false);
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void doesNotReclaimSelfFrontendCapacityOnZeroFailedImplicitCreation() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(0);

        subject.finalizeAndSaveUsage(dispatch);

        verify(throttleServiceManager, never()).reclaimFrontendThrottleCapacity(anyInt(), any(), anyBoolean());
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void doesntReclaimSelfFrontendCapacityOnFailedImplicitCreationFromOtherNode() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(1);
        given(networkInfo.selfNodeInfo()).willReturn(selfNodeInfo);
        given(selfNodeInfo.accountId()).willReturn(OTHER_NODE_ID);

        subject.finalizeAndSaveUsage(dispatch);

        verify(throttleServiceManager, never()).reclaimFrontendThrottleCapacity(anyInt(), any(), anyBoolean());
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void doesntReclaimFrontendCapacityOnFailedImplicitCreationNamingNoNode() {
        final var body = TransactionBody.newBuilder()
                .transactionID(NONDESCRIPT_TXN_BODY.transactionIDOrThrow())
                .build();
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo())
                .willReturn(new TransactionInfo(
                        SignedTransaction.DEFAULT, body, SignatureMap.DEFAULT, Bytes.EMPTY, CRYPTO_TRANSFER, null));
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(body, readableAccountStore))
                .willReturn(1);
        given(networkInfo.selfNodeInfo()).willReturn(selfNodeInfo);
        given(selfNodeInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.finalizeAndSaveUsage(dispatch);

        verify(throttleServiceManager, never()).reclaimFrontendThrottleCapacity(anyInt(), any(), anyBoolean());
        verify(throttleServiceManager).saveThrottleSnapshotsAndCongestionLevelStartsTo(stack);
    }

    @Test
    void reclaimsHighVolumeFrontendCapacityOnFailedImplicitCreation() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(2);
        given(networkInfo.selfNodeInfo()).willReturn(selfNodeInfo);
        given(selfNodeInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);
        given(throttleServiceManager.usesHighVolumeBucketForImplicitCreations(NONDESCRIPT_TXN_BODY, CRYPTO_TRANSFER, 2))
                .willReturn(true);

        subject.finalizeAndSaveUsage(dispatch);

        // The claim used the high-volume bucket, so the reclaim must leak it back into the high-volume bucket
        verify(throttleServiceManager).reclaimFrontendThrottleCapacity(2, CRYPTO_CREATE, true);
        verify(throttleServiceManager, never())
                .reclaimFrontendThrottleCapacity(anyInt(), eq(TOKEN_ASSOCIATE_TO_ACCOUNT), anyBoolean());
    }

    @Test
    void reclaimsBothImplicitCreationAndAutoAssociationCapacityWhenTransferDoesBoth() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.config()).willReturn(DEFAULT_CONFIG);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(1);
        given(throttleServiceManager.numAutoAssociations(eq(NONDESCRIPT_TXN_BODY), any()))
                .willReturn(3);
        given(networkInfo.selfNodeInfo()).willReturn(selfNodeInfo);
        given(selfNodeInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.finalizeAndSaveUsage(dispatch);

        verify(throttleServiceManager).reclaimFrontendThrottleCapacity(1, CRYPTO_CREATE, false);
        verify(throttleServiceManager).reclaimFrontendThrottleCapacity(3, TOKEN_ASSOCIATE_TO_ACCOUNT, false);
    }

    @Test
    void reclaimsBothLegsFromTheHighVolumeBucketWhenTheClaimUsedIt() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.config()).willReturn(DEFAULT_CONFIG);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(1);
        given(throttleServiceManager.numAutoAssociations(eq(NONDESCRIPT_TXN_BODY), any()))
                .willReturn(3);
        given(networkInfo.selfNodeInfo()).willReturn(selfNodeInfo);
        given(selfNodeInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);
        given(throttleServiceManager.usesHighVolumeBucketForImplicitCreations(NONDESCRIPT_TXN_BODY, CRYPTO_TRANSFER, 1))
                .willReturn(true);

        subject.finalizeAndSaveUsage(dispatch);

        // The claim leased both legs from the high-volume bucket, so both must be leaked back into it
        verify(throttleServiceManager).reclaimFrontendThrottleCapacity(1, CRYPTO_CREATE, true);
        verify(throttleServiceManager).reclaimFrontendThrottleCapacity(3, TOKEN_ASSOCIATE_TO_ACCOUNT, true);
    }

    @Test
    void reclaimsTokenAssociateCapacityWhenNoImplicitCreationsAndUnlimitedAutoAssociationsEnabled() {
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.config()).willReturn(DEFAULT_CONFIG);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(0);
        given(throttleServiceManager.numAutoAssociations(eq(NONDESCRIPT_TXN_BODY), any()))
                .willReturn(3);
        given(networkInfo.selfNodeInfo()).willReturn(selfNodeInfo);
        given(selfNodeInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.finalizeAndSaveUsage(dispatch);

        // Without implicit creations the claim used the normal bucket, so the reclaim passes false
        verify(throttleServiceManager).reclaimFrontendThrottleCapacity(3, TOKEN_ASSOCIATE_TO_ACCOUNT, false);
        verify(throttleServiceManager, never())
                .reclaimFrontendThrottleCapacity(anyInt(), eq(CRYPTO_CREATE), anyBoolean());
    }

    @Test
    void doesNotReclaimTokenAssociateWhenUnlimitedAutoAssociationsDisabled() {
        final var configWithFlagOff = HederaTestConfigBuilder.create()
                .withValue("entities.unlimitedAutoAssociationsEnabled", "false")
                .getOrCreateConfig();
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.USER);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
        given(recordBuilder.status()).willReturn(INVALID_ACCOUNT_AMOUNTS);
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.config()).willReturn(configWithFlagOff);
        given(dispatch.readableStoreFactory()).willReturn(readableStoreFactory);
        given(readableStoreFactory.readableStore(ReadableAccountStore.class)).willReturn(readableAccountStore);
        given(throttleServiceManager.numImplicitCreations(NONDESCRIPT_TXN_BODY, readableAccountStore))
                .willReturn(0);
        given(throttleServiceManager.numAutoAssociations(eq(NONDESCRIPT_TXN_BODY), any()))
                .willReturn(3);

        subject.finalizeAndSaveUsage(dispatch);

        // The claim never charged TOKEN_ASSOCIATE capacity because the flag was off, so nothing is reclaimed
        verify(throttleServiceManager, never()).reclaimFrontendThrottleCapacity(anyInt(), any(), anyBoolean());
    }

    @Test
    void delegatesTrackingFeePayments() {
        given(dispatch.consensusNow()).willReturn(CONSENSUS_NOW);
        given(dispatch.stack()).willReturn(stack);

        subject.trackFeePayments(dispatch);

        verify(networkUtilizationManager).trackFeePayments(CONSENSUS_NOW, stack);
    }
}
