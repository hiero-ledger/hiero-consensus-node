// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle;

import static com.hedera.hapi.node.base.HederaFunctionality.CLPR_SUBMIT_BUNDLE;
import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_CALL;
import static com.hedera.hapi.node.base.HederaFunctionality.CRYPTO_TRANSFER;
import static com.hedera.hapi.node.base.HederaFunctionality.ETHEREUM_TRANSACTION;
import static com.hedera.hapi.node.base.HederaFunctionality.NODE_CREATE;
import static com.hedera.hapi.node.base.HederaFunctionality.SYSTEM_DELETE;
import static com.hedera.hapi.node.base.HederaFunctionality.SYSTEM_UNDELETE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.AUTHORIZATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CONSENSUS_GAS_EXHAUSTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.DUPLICATE_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.ENTITY_NOT_ALLOWED_TO_DELETE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_ACCOUNT_BALANCE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_ACCOUNT_ID;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_PAYER_SIGNATURE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_SIGNATURE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.NOT_SUPPORTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.TOKEN_NOT_ASSOCIATED_TO_ACCOUNT;
import static com.hedera.hapi.node.base.ResponseCodeEnum.UNAUTHORIZED;
import static com.hedera.node.app.spi.authorization.SystemPrivilege.UNNECESSARY;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.USER;
import static com.hedera.node.app.workflows.handle.HandleWorkflow.ALERT_MESSAGE;
import static com.hedera.node.app.workflows.handle.dispatch.DispatchValidator.DuplicateStatus.NO_DUPLICATE;
import static com.hedera.node.app.workflows.handle.dispatch.DispatchValidator.ServiceFeeStatus.UNABLE_TO_PAY_SERVICE_FEE;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newCreatorError;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newPayerDuplicateError;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newPayerError;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newPayerUniqueError;
import static com.hedera.node.app.workflows.handle.dispatch.ValidationResult.newSuccess;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.fees.AppFeeCharging;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.fees.FeeAccumulator;
import com.hedera.node.app.service.contract.impl.handlers.EthereumTransactionHandler;
import com.hedera.node.app.signature.AppKeyVerifier;
import com.hedera.node.app.signature.impl.SignatureVerificationImpl;
import com.hedera.node.app.spi.authorization.Authorizer;
import com.hedera.node.app.spi.authorization.SystemPrivilege;
import com.hedera.node.app.spi.fees.Fees;
import com.hedera.node.app.spi.fixtures.util.LogCaptor;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.key.KeyRequirement;
import com.hedera.node.app.spi.signatures.SignatureVerification;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.RollbackAwareException;
import com.hedera.node.app.workflows.OpWorkflowMetrics;
import com.hedera.node.app.workflows.SolvencyPreCheck;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.dispatcher.TransactionDispatcher;
import com.hedera.node.app.workflows.handle.dispatch.DispatchValidator;
import com.hedera.node.app.workflows.handle.dispatch.RecordFinalizer;
import com.hedera.node.app.workflows.handle.record.RecordStreamBuilder;
import com.hedera.node.app.workflows.handle.stack.SavepointStackImpl;
import com.hedera.node.app.workflows.handle.steps.HollowAccountCompletions.Details;
import com.hedera.node.app.workflows.handle.steps.PlatformStateUpdates;
import com.hedera.node.app.workflows.handle.steps.SystemFileUpdates;
import com.hedera.node.app.workflows.handle.throttle.DispatchUsageManager;
import com.hedera.node.app.workflows.handle.throttle.ThrottleException;
import com.hedera.node.app.workflows.prehandle.PreHandleResult;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
class DispatchProcessorTest {
    private static final Fees FEES = new Fees(1L, 2L, 3L);
    private static final AccountID PAYER_ACCOUNT_ID =
            AccountID.newBuilder().accountNum(1_234).build();
    private static final Account PAYER =
            Account.newBuilder().accountId(PAYER_ACCOUNT_ID).build();
    private static final AccountID CREATOR_ACCOUNT_ID =
            AccountID.newBuilder().accountNum(3).build();
    private static final Account HOLLOW = Account.newBuilder()
            .alias(Bytes.fromHex("abcdabcdabcdabcdabcdabcdabcdabcdabcdabcd"))
            .build();
    private static final SignatureVerification PASSED_VERIFICATION =
            new SignatureVerificationImpl(Key.DEFAULT, Bytes.EMPTY, true);
    private static final SignatureVerification FAILED_VERIFICATION =
            new SignatureVerificationImpl(Key.DEFAULT, Bytes.EMPTY, false);
    private static final TransactionBody TXN_BODY = TransactionBody.newBuilder()
            .transactionID(
                    TransactionID.newBuilder().accountID(PAYER_ACCOUNT_ID).build())
            .build();
    private static final TransactionInfo CRYPTO_TRANSFER_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, CRYPTO_TRANSFER, null);
    private static final TransactionInfo SYS_DEL_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, SYSTEM_DELETE, null);
    private static final TransactionInfo SYS_UNDEL_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, SYSTEM_UNDELETE, null);
    private static final TransactionInfo CONTRACT_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, CONTRACT_CALL, null);
    private static final TransactionInfo ETH_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, ETHEREUM_TRANSACTION, null);
    private static final TransactionInfo NODE_CREATE_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, NODE_CREATE, null);
    private static final TransactionInfo CLPR_SUBMIT_BUNDLE_TXN_INFO = new TransactionInfo(
            SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, CLPR_SUBMIT_BUNDLE, null);

    @Mock
    private EthereumTransactionHandler ethereumTransactionHandler;

    @Mock
    private Authorizer authorizer;

    @Mock
    private DispatchUsageManager dispatchUsageManager;

    @Mock
    private AppKeyVerifier keyVerifier;

    @Mock
    private HandleContext context;

    @Mock
    private DispatchValidator dispatchValidator;

    @Mock
    private RecordFinalizer recordFinalizer;

    @Mock
    private SystemFileUpdates systemFileUpdates;

    @Mock
    private PlatformStateUpdates platformStateUpdates;

    @Mock
    private ExchangeRateManager exchangeRateManager;

    @Mock
    private TransactionDispatcher dispatcher;

    @Mock
    private Dispatch dispatch;

    @Mock
    private SavepointStackImpl stack;

    @Mock
    private RecordStreamBuilder recordBuilder;

    @Mock
    private FeeAccumulator feeAccumulator;

    @Mock
    private NetworkInfo networkInfo;

    @Mock
    private OpWorkflowMetrics opWorkflowMetrics;

    @Mock
    private SolvencyPreCheck solvencyPreCheck;

    @Mock
    private Details hollowAccountCompletionsDetails;

    private static final PreHandleResult PRE_HANDLE_SUCCESS = new PreHandleResult(
            null, null, PreHandleResult.Status.SO_FAR_SO_GOOD, SUCCESS, null, null, null, null, null, null, 0);

    private DispatchProcessor subject;

    @BeforeEach
    void setUp() {
        subject = new DispatchProcessor(
                authorizer,
                dispatchValidator,
                recordFinalizer,
                systemFileUpdates,
                platformStateUpdates,
                dispatchUsageManager,
                exchangeRateManager,
                dispatcher,
                ethereumTransactionHandler,
                networkInfo,
                opWorkflowMetrics,
                new AppFeeCharging(solvencyPreCheck));
        given(dispatch.stack()).willReturn(stack);
        given(dispatch.streamBuilder()).willReturn(recordBuilder);
    }

    @Test
    void creatorErrorAsExpected() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newCreatorError(CREATOR_ACCOUNT_ID, INVALID_PAYER_SIGNATURE));
        final var creatorInfo = mock(NodeInfo.class);
        given(dispatch.creatorInfo()).willReturn(creatorInfo);
        given(creatorInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFee(CREATOR_ACCOUNT_ID, FEES.networkFee(), null);
        verify(recordBuilder).status(INVALID_PAYER_SIGNATURE);
        assertFinished(IsRootStack.NO);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
    }

    @Test
    void clprSubmitBundleCreatorErrorChargesCreator() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.txnInfo()).willReturn(CLPR_SUBMIT_BUNDLE_TXN_INFO);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newCreatorError(CREATOR_ACCOUNT_ID, INVALID_PAYER_SIGNATURE));
        final var creatorInfo = mock(NodeInfo.class);
        given(dispatch.creatorInfo()).willReturn(creatorInfo);
        given(creatorInfo.accountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verify(feeAccumulator).chargeFee(CREATOR_ACCOUNT_ID, FEES.networkFee(), null);
        verify(recordBuilder).status(INVALID_PAYER_SIGNATURE);
        assertFinished(IsRootStack.NO);
    }

    @Test
    void clprSubmitBundleHandleExceptionRollsBack() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CLPR_SUBMIT_BUNDLE_TXN_INFO);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization(CLPR_SUBMIT_BUNDLE_TXN_INFO);
        doThrow(new HandleException(TOKEN_NOT_ASSOCIATED_TO_ACCOUNT))
                .when(dispatcher)
                .dispatchHandle(context);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verify(recordBuilder).status(TOKEN_NOT_ASSOCIATED_TO_ACCOUNT);
        verify(stack).rollbackFullStack();
    }

    @Test
    void clprSubmitBundleThrottledIncrementsMetric() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CLPR_SUBMIT_BUNDLE_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        givenAuthorization(CLPR_SUBMIT_BUNDLE_TXN_INFO);
        doThrow(ThrottleException.newGasThrottleException())
                .when(dispatchUsageManager)
                .screenForCapacity(dispatch);
        doCallRealMethod().when(dispatch).charge(any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());

        subject.processDispatch(dispatch);

        verify(recordBuilder).status(CONSENSUS_GAS_EXHAUSTED);
        verify(opWorkflowMetrics).incrementThrottled(CLPR_SUBMIT_BUNDLE);
        assertFinished(IsRootStack.NO);
    }

    @Test
    void waivedFeesDoesNotCharge() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.txnCategory()).willReturn(USER);
        given(authorizer.hasWaivedFees(PAYER_ACCOUNT_ID, CRYPTO_TRANSFER_TXN_INFO.functionality(), TXN_BODY))
                .willReturn(true);
        given(recordBuilder.exchangeRate(any())).willReturn(recordBuilder);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization();

        subject.processDispatch(dispatch);

        verifyNoInteractions(feeAccumulator);
        verify(dispatcher).dispatchHandle(context);
        verify(recordBuilder).status(SUCCESS);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    @Test
    void unauthorizedSystemDeleteIsNotSupported() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(SYS_DEL_TXN_INFO);
        given(authorizer.isAuthorized(PAYER_ACCOUNT_ID, SYS_DEL_TXN_INFO.functionality()))
                .willReturn(false);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(recordBuilder).status(NOT_SUPPORTED);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    @Test
    void unauthorizedOtherIsUnauthorized() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(SYS_UNDEL_TXN_INFO);
        given(authorizer.isAuthorized(PAYER_ACCOUNT_ID, SYS_UNDEL_TXN_INFO.functionality()))
                .willReturn(false);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(recordBuilder).status(UNAUTHORIZED);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    @Test
    void unprivilegedSystemUndeleteIsAuthorizationFailed() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(SYS_DEL_TXN_INFO);
        given(authorizer.isAuthorized(PAYER_ACCOUNT_ID, SYS_DEL_TXN_INFO.functionality()))
                .willReturn(true);
        given(authorizer.hasPrivilegedAuthorization(PAYER_ACCOUNT_ID, SYS_DEL_TXN_INFO.functionality(), TXN_BODY))
                .willReturn(SystemPrivilege.UNAUTHORIZED);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(recordBuilder).status(AUTHORIZATION_FAILED);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    @Test
    void unprivilegedSystemDeleteIsImpermissible() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(SYS_DEL_TXN_INFO);
        given(authorizer.isAuthorized(PAYER_ACCOUNT_ID, SYS_DEL_TXN_INFO.functionality()))
                .willReturn(true);
        given(authorizer.hasPrivilegedAuthorization(PAYER_ACCOUNT_ID, SYS_DEL_TXN_INFO.functionality(), TXN_BODY))
                .willReturn(SystemPrivilege.IMPERMISSIBLE);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(recordBuilder).status(ENTITY_NOT_ALLOWED_TO_DELETE);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    @Test
    void invalidSignatureCryptoTransferFails() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(USER);
        givenAuthorization();
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.keyVerifier()).willReturn(keyVerifier);
        final var executingAccountRequirement = KeyRequirement.forAccount(PAYER_ACCOUNT_ID, Key.DEFAULT);
        final var otherAccountRequirement = KeyRequirement.forAccount(CREATOR_ACCOUNT_ID, Key.DEFAULT);
        given(dispatch.requiredKeyRequirements())
                .willReturn(new java.util.LinkedHashSet<>(
                        java.util.List.of(executingAccountRequirement, otherAccountRequirement)));
        given(keyVerifier.verificationFor(executingAccountRequirement)).willReturn(PASSED_VERIFICATION);
        given(keyVerifier.verificationFor(otherAccountRequirement)).willReturn(FAILED_VERIFICATION);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(keyVerifier).verificationFor(executingAccountRequirement);
        verify(keyVerifier).verificationFor(otherAccountRequirement);
        verify(recordBuilder).status(INVALID_SIGNATURE);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    @Test
    void invalidHollowAccountCryptoTransferFails() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        givenAuthorization();
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.keyVerifier()).willReturn(keyVerifier);
        given(dispatch.requiredKeyRequirements()).willReturn(Set.of(KeyRequirement.forKey(Key.DEFAULT)));
        given(keyVerifier.verificationFor(KeyRequirement.forKey(Key.DEFAULT))).willReturn(PASSED_VERIFICATION);
        given(dispatch.hollowAccounts()).willReturn(Set.of(HOLLOW));
        given(keyVerifier.verificationFor(HOLLOW.alias())).willReturn(FAILED_VERIFICATION);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(recordBuilder).status(INVALID_SIGNATURE);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    @Test
    void thrownHandleExceptionRollsBackIfRequested() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization();
        doThrow(new HandleException(TOKEN_NOT_ASSOCIATED_TO_ACCOUNT))
                .when(dispatcher)
                .dispatchHandle(context);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyUtilization();
        verify(dispatcher).dispatchHandle(context);
        verify(recordBuilder).status(TOKEN_NOT_ASSOCIATED_TO_ACCOUNT);
        final var inOrder = inOrder(feeAccumulator, stack);
        inOrder.verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        inOrder.verify(stack).rollbackFullStack();
        inOrder.verify(feeAccumulator).reverseAccumulatedNodeFees();
        inOrder.verify(feeAccumulator).resetRefundableFees();
        inOrder.verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        // The rollback must precede the commit, so the failed handler's mutations are discarded before the
        // stack is published. What remains committed is what legitimately accompanies a failed transaction:
        // the fees re-charged after the rollback, the record, and usage tracking.
        inOrder.verify(stack).commitFullStack();
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    /**
     * A throw from any recovery or pre-commit step must escape processDispatch so the trailing
     * commitFullStack() is never reached: no state is ever committed alongside the failing receipt.
     * The steps covered run from the start of stack rollback through the last statement before the
     * commit.
     */
    @ParameterizedTest(name = "{0} throwing commits no state")
    @EnumSource(RecoveryStep.class)
    @MockitoSettings(strictness = Strictness.LENIENT)
    void noStateIsCommittedWhenAnyRecoveryStepThrows(final RecoveryStep step) {
        // One unchecked type is enough: the recovery path declares no checked exceptions (Mockito refuses
        // to stub one that a method does not declare), and it does not branch on exception subtype -- every
        // type takes the same path out of processDispatch.
        final var thrown = new IllegalStateException("injected");
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization();
        doThrow(new HandleException(TOKEN_NOT_ASSOCIATED_TO_ACCOUNT))
                .when(dispatcher)
                .dispatchHandle(context);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);
        switch (step) {
            case ROLLBACK_FULL_STACK -> doThrow(thrown).when(stack).rollbackFullStack();
            case REVERSE_ACCUMULATED_NODE_FEES ->
                doThrow(thrown).when(feeAccumulator).reverseAccumulatedNodeFees();
            case RESET_REFUNDABLE_FEES -> doThrow(thrown).when(feeAccumulator).resetRefundableFees();
            case FINALIZE_AND_SAVE_USAGE ->
                doThrow(thrown).when(dispatchUsageManager).finalizeAndSaveUsage(dispatch);
            case FINALIZE_RECORD -> doThrow(thrown).when(recordFinalizer).finalizeRecord(dispatch);
        }

        assertThatThrownBy(() -> subject.processDispatch(dispatch)).isSameAs(thrown);

        verify(stack, never()).commitFullStack();
    }

    private enum RecoveryStep {
        ROLLBACK_FULL_STACK,
        REVERSE_ACCUMULATED_NODE_FEES,
        RESET_REFUNDABLE_FEES,
        FINALIZE_AND_SAVE_USAGE,
        FINALIZE_RECORD
    }

    @Test
    void replaysHollowFinalizationsAfterHandleExceptionReplay() {
        final List<String> replayOrder = new ArrayList<>();
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization();
        doThrow(new HandleException(
                        TOKEN_NOT_ASSOCIATED_TO_ACCOUNT, (ctx, childDispatch) -> replayOrder.add("exception-replay")))
                .when(dispatcher)
                .dispatchHandle(context);
        doAnswer(invocation -> {
                    replayOrder.add("hollow-replay");
                    return null;
                })
                .when(hollowAccountCompletionsDetails)
                .replay(any());
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch, hollowAccountCompletionsDetails);

        verify(hollowAccountCompletionsDetails).replay(any());
        verify(recordBuilder).status(TOKEN_NOT_ASSOCIATED_TO_ACCOUNT);
        assertEquals(List.of("exception-replay", "hollow-replay"), replayOrder);
    }

    @Test
    void blockFullChargesThrottleFeesWithoutExecuting() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CONTRACT_TXN_INFO);
        givenAuthorization(CONTRACT_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch, null, true);

        verifyTrackedFeePayments();
        verify(dispatcher, never()).dispatchHandle(context);
        verify(recordBuilder).status(com.hedera.hapi.node.base.ResponseCodeEnum.THROTTLED_AT_CONSENSUS);
        verify(dispatchUsageManager, never()).screenForCapacity(dispatch);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
        verify(feeAccumulator).reverseAccumulatedNodeFees();
        verify(opWorkflowMetrics).incrementThrottled(CONTRACT_CALL);
        assertFinished();
    }

    @Test
    void blockFullScheduledChargesPayerThrottleFeesWithoutExecuting() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        givenAuthorization(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.SCHEDULED);
        doCallRealMethod().when(dispatch).charge(any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());

        subject.processDispatch(dispatch, null, true);

        verifyTrackedFeePayments();
        verify(dispatcher, never()).dispatchHandle(context);
        verify(dispatchUsageManager, never()).screenForCapacity(dispatch);
        verify(recordBuilder).status(com.hedera.hapi.node.base.ResponseCodeEnum.THROTTLED_AT_CONSENSUS);
        // The full fee charged up front is rolled back, and the scheduled payer re-charged without the service fee
        verify(feeAccumulator).chargeFee(PAYER_ACCOUNT_ID, FEES.totalFee(), null);
        verify(feeAccumulator)
                .chargeFee(PAYER_ACCOUNT_ID, FEES.withoutServiceComponent().totalFee(), null);
        verify(feeAccumulator).reverseAccumulatedNodeFees();
        // A scheduled execution never charges the node that submitted its triggering transaction
        verify(feeAccumulator, never()).chargeFees(any(), any(), any(), any());
        verify(opWorkflowMetrics).incrementThrottled(CRYPTO_TRANSFER);
        assertFinished();
    }

    @Test
    void blockFullEthTxnRecordsEthereumHashWithoutExecuting() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.handleContext()).willReturn(context);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(ETH_TXN_INFO);
        givenAuthorization(ETH_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch, null, true);

        verifyTrackedFeePayments();
        verify(dispatcher, never()).dispatchHandle(context);
        verify(dispatchUsageManager, never()).screenForCapacity(dispatch);
        verify(recordBuilder).status(com.hedera.hapi.node.base.ResponseCodeEnum.THROTTLED_AT_CONSENSUS);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
        verify(feeAccumulator).reverseAccumulatedNodeFees();
        verify(ethereumTransactionHandler).handleThrottled(context);
        verify(opWorkflowMetrics).incrementThrottled(ETHEREUM_TRANSACTION);
        assertFinished();
    }

    @Test
    void blockFullStillReplaysHollowFinalizations() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization();
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch, hollowAccountCompletionsDetails, true);

        verify(dispatcher, never()).dispatchHandle(context);
        verify(recordBuilder).status(com.hedera.hapi.node.base.ResponseCodeEnum.THROTTLED_AT_CONSENSUS);
        // Like any other consensus throttling, the rollback must not undo finalizing the hollow payer
        verify(hollowAccountCompletionsDetails).replay(any());
        assertFinished();
    }

    @Test
    void consGasExhaustedWaivesServiceFee() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CONTRACT_TXN_INFO);
        givenAuthorization(CONTRACT_TXN_INFO);
        doThrow(ThrottleException.newGasThrottleException())
                .when(dispatchUsageManager)
                .screenForCapacity(dispatch);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(dispatcher, never()).dispatchHandle(context);
        verify(recordBuilder).status(CONSENSUS_GAS_EXHAUSTED);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
        verify(feeAccumulator).reverseAccumulatedNodeFees();
        verify(opWorkflowMetrics).incrementThrottled(CONTRACT_CALL);
        assertFinished();
    }

    @Test
    void throttledTxIncrementsMetric() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        givenAuthorization(CRYPTO_TRANSFER_TXN_INFO);
        doThrow(ThrottleException.newGasThrottleException())
                .when(dispatchUsageManager)
                .screenForCapacity(dispatch);
        doCallRealMethod().when(dispatch).charge(any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());

        subject.processDispatch(dispatch);

        verify(platformStateUpdates, never()).handleTxBody(stack, CRYPTO_TRANSFER_TXN_INFO.txBody(), dispatch.config());
        verify(recordBuilder).status(CONSENSUS_GAS_EXHAUSTED);
        verify(feeAccumulator).chargeFee(PAYER_ACCOUNT_ID, FEES.totalFee(), null);
        verify(opWorkflowMetrics).incrementThrottled(CRYPTO_TRANSFER);
        assertFinished(IsRootStack.NO);
    }

    @Test
    void consGasExhaustedForEthTxnDoesExtraWork() throws ThrottleException {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.handleContext()).willReturn(context);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(ETH_TXN_INFO);
        givenAuthorization(ETH_TXN_INFO);
        doThrow(ThrottleException.newGasThrottleException())
                .when(dispatchUsageManager)
                .screenForCapacity(dispatch);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(dispatcher, never()).dispatchHandle(context);
        verify(recordBuilder).status(CONSENSUS_GAS_EXHAUSTED);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
        verify(feeAccumulator).reverseAccumulatedNodeFees();
        verify(ethereumTransactionHandler).handleThrottled(context);
        verify(opWorkflowMetrics).incrementThrottled(ETHEREUM_TRANSACTION);
        assertFinished();
    }

    @ParameterizedTest
    @EnumSource(
            value = HederaFunctionality.class,
            names = {"CRYPTO_TRANSFER", "CLPR_CREATE_CHANNEL", "CLPR_SUBMIT_BUNDLE"})
    void unexpectedFailureBeforeExecutionWaivesServiceFeeAndRaisesAlert(final HederaFunctionality functionality) {
        givenUnexpectedFailure(functionality, new IllegalStateException("Unexpected failure before execution"));
        final var logs = new LogCaptor(LogManager.getLogger(DispatchProcessor.class));
        try {
            subject.processDispatch(dispatch);

            verifyUnexpectedFailureFeesAndStatus();
            verifyNoInteractions(context);
            assertThat(logs.errorLogs()).anyMatch(message -> message.contains(ALERT_MESSAGE));
        } finally {
            logs.stopCapture();
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = HederaFunctionality.class,
            names = {"CRYPTO_TRANSFER", "CLPR_CREATE_CHANNEL", "CLPR_SUBMIT_BUNDLE"})
    void unexpectedFailureReplaysExecutedChargesAfterRollbackWithoutServiceFee(
            final HederaFunctionality functionality) {
        final var failure = new RollbackAwareException(
                new IllegalStateException("Unexpected failure after execution"),
                (_, rollbackContext) -> rollbackContext.tryToCharge(PAYER_ACCOUNT_ID, 4L));
        givenUnexpectedFailure(functionality, failure);
        final var logs = new LogCaptor(LogManager.getLogger(DispatchProcessor.class));
        try {
            subject.processDispatch(dispatch);

            verifyUnexpectedFailureFeesAndStatus();
            final var order = inOrder(stack, feeAccumulator, context);
            order.verify(stack).rollbackFullStack();
            order.verify(feeAccumulator)
                    .chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
            order.verify(context).tryToCharge(PAYER_ACCOUNT_ID, 4L);
            assertThat(logs.errorLogs()).anyMatch(message -> message.contains(ALERT_MESSAGE));
        } finally {
            logs.stopCapture();
        }
    }

    private void givenUnexpectedFailure(final HederaFunctionality functionality, final RuntimeException failure) {
        final var txnInfo = new TransactionInfo(
                SignedTransaction.DEFAULT, TXN_BODY, SignatureMap.DEFAULT, Bytes.EMPTY, functionality, null);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(txnInfo);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization(txnInfo);
        doThrow(failure).when(dispatcher).dispatchHandle(context);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);
    }

    private void verifyUnexpectedFailureFeesAndStatus() {
        verifyTrackedFeePayments();
        verify(recordBuilder).status(FAIL_INVALID);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
        verify(feeAccumulator).reverseAccumulatedNodeFees();
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
        assertFinished();
    }

    @Test
    void happyPathContractCallAsExpected() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CONTRACT_TXN_INFO);
        given(dispatch.handleContext()).willReturn(context);
        given(dispatch.txnCategory()).willReturn(USER);
        given(dispatch.keyVerifier()).willReturn(keyVerifier);
        final var payerRequirement = KeyRequirement.forAccount(PAYER_ACCOUNT_ID, Key.DEFAULT);
        final var creatorRequirement = KeyRequirement.forAccount(CREATOR_ACCOUNT_ID, Key.DEFAULT);
        given(dispatch.requiredKeyRequirements()).willReturn(Set.of(payerRequirement, creatorRequirement));
        given(keyVerifier.verificationFor(payerRequirement)).willReturn(PASSED_VERIFICATION);
        given(keyVerifier.verificationFor(creatorRequirement)).willReturn(PASSED_VERIFICATION);
        given(dispatch.hollowAccounts()).willReturn(Set.of(HOLLOW));
        given(keyVerifier.verificationFor(HOLLOW.alias())).willReturn(PASSED_VERIFICATION);
        givenAuthorization(CONTRACT_TXN_INFO);
        givenSystemEffectSuccess(CONTRACT_TXN_INFO);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyUtilization();
        verify(keyVerifier).verificationFor(payerRequirement);
        verify(keyVerifier).verificationFor(creatorRequirement);
        verify(platformStateUpdates).handleTxBody(stack, CONTRACT_TXN_INFO.txBody(), dispatch.config());
        verify(recordBuilder, times(2)).status(SUCCESS);
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
        assertFinished();
    }

    @Test
    void happyPathChildCryptoTransferAsExpected() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization(CRYPTO_TRANSFER_TXN_INFO);
        doCallRealMethod().when(dispatch).charge(any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());

        subject.processDispatch(dispatch);

        verify(systemFileUpdates, never()).handleTxBody(stack, CRYPTO_TRANSFER_TXN_INFO.txBody());
        verify(platformStateUpdates, never()).handleTxBody(stack, CRYPTO_TRANSFER_TXN_INFO.txBody(), dispatch.config());
        verify(recordBuilder).status(SUCCESS);
        verify(feeAccumulator).chargeFee(PAYER_ACCOUNT_ID, FEES.totalFee(), null);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
        assertFinished(IsRootStack.NO);
    }

    @Test
    void systemUpdatesSkippedForBatchInnerDispatch() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.BATCH_INNER);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization(CRYPTO_TRANSFER_TXN_INFO);
        doCallRealMethod().when(dispatch).charge(any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());

        subject.processDispatch(dispatch);

        verify(systemFileUpdates, never()).handleTxBody(any(), any());
        verify(platformStateUpdates, never()).handleTxBody(any(), any(), any());
        verify(recordBuilder).status(SUCCESS);
        assertFinished(IsRootStack.NO);
    }

    @Test
    void happyPathFreeChildCryptoTransferAsExpected() {
        given(dispatch.fees()).willReturn(Fees.FREE);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.CHILD);
        given(dispatch.handleContext()).willReturn(context);
        givenAuthorization(CRYPTO_TRANSFER_TXN_INFO);

        subject.processDispatch(dispatch);

        verify(systemFileUpdates, never()).handleTxBody(stack, CRYPTO_TRANSFER_TXN_INFO.txBody());
        verify(platformStateUpdates, never()).handleTxBody(stack, CRYPTO_TRANSFER_TXN_INFO.txBody(), dispatch.config());
        verify(recordBuilder).status(SUCCESS);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
        assertFinished(IsRootStack.NO);
    }

    @Test
    void unableToAffordServiceFeesChargesAccordingly() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newPayerError(
                        CREATOR_ACCOUNT_ID,
                        PAYER,
                        INSUFFICIENT_ACCOUNT_BALANCE,
                        UNABLE_TO_PAY_SERVICE_FEE,
                        NO_DUPLICATE));
        given(dispatch.preHandleResult()).willReturn(PRE_HANDLE_SUCCESS);
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
        verify(recordBuilder).status(INSUFFICIENT_ACCOUNT_BALANCE);
        verifyNoInteractions(dispatcher);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
        assertFinished();
    }

    @Test
    void duplicateChargesAccordingly() {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newPayerDuplicateError(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.preHandleResult()).willReturn(PRE_HANDLE_SUCCESS);
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES.withoutServiceComponent(), null);
        verify(recordBuilder).status(DUPLICATE_TRANSACTION);
        verifyNoInteractions(dispatcher);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());
        assertFinished();
    }

    @Test
    void scheduledTxnWhosePreHandleFailedUnexpectedlyIsNotChargedTheServiceFee() {
        givenScheduledTxnThatFailedPreHandle(PreHandleResult.unknownFailure(), FAIL_INVALID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        // A pre-handle that throws unexpectedly is a bug in our software, so as when the handler throws one,
        // the payer is charged only the network and node fees
        verify(feeAccumulator)
                .chargeFee(PAYER_ACCOUNT_ID, FEES.withoutServiceComponent().totalFee(), null);
        verify(feeAccumulator, never()).chargeFee(PAYER_ACCOUNT_ID, FEES.totalFee(), null);
        verify(recordBuilder).status(FAIL_INVALID);
        verifyNoInteractions(dispatcher);
        assertFinished();
    }

    @Test
    void scheduledTxnWhosePreHandleFailedIsChargedTheFullFee() {
        givenScheduledTxnThatFailedPreHandle(
                new PreHandleResult(
                        null,
                        null,
                        PreHandleResult.Status.PRE_HANDLE_FAILURE,
                        INVALID_ACCOUNT_ID,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        0),
                INVALID_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFee(PAYER_ACCOUNT_ID, FEES.totalFee(), null);
        verify(recordBuilder).status(INVALID_ACCOUNT_ID);
        verifyNoInteractions(dispatcher);
        assertFinished();
    }

    private void givenScheduledTxnThatFailedPreHandle(
            @NonNull final PreHandleResult preHandleResult, @NonNull final ResponseCodeEnum status) {
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newPayerUniqueError(CREATOR_ACCOUNT_ID, PAYER, status));
        given(dispatch.preHandleResult()).willReturn(preHandleResult);
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(CRYPTO_TRANSFER_TXN_INFO);
        given(dispatch.txnCategory()).willReturn(HandleContext.TransactionCategory.SCHEDULED);
        doCallRealMethod().when(dispatch).charge(any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
    }

    @Test
    void unauthorizedNodeCreateWhenPayerNotTreasurySysAdminAddressBookAdmin() {
        given(dispatchValidator.validateFeeChargingScenario(dispatch))
                .willReturn(newSuccess(CREATOR_ACCOUNT_ID, PAYER));
        given(dispatch.payerId()).willReturn(PAYER_ACCOUNT_ID);
        given(dispatch.txnInfo()).willReturn(NODE_CREATE_TXN_INFO);
        given(authorizer.isAuthorized(PAYER_ACCOUNT_ID, NODE_CREATE_TXN_INFO.functionality()))
                .willReturn(false);
        given(dispatch.feeAccumulator()).willReturn(feeAccumulator);
        given(dispatch.fees()).willReturn(FEES);
        given(dispatch.txnCategory()).willReturn(USER);
        doCallRealMethod().when(dispatch).charge(any(), any(), any(), any());
        doCallRealMethod().when(dispatch).category();
        doCallRealMethod().when(dispatch).feeChargingOrElse(any());
        given(dispatch.nodeAccountId()).willReturn(CREATOR_ACCOUNT_ID);

        subject.processDispatch(dispatch);

        verifyTrackedFeePayments();
        verify(feeAccumulator).chargeFees(PAYER_ACCOUNT_ID, CREATOR_ACCOUNT_ID, FEES, null);
        verify(recordBuilder).status(UNAUTHORIZED);
        verify(opWorkflowMetrics, never()).incrementThrottled(any());

        assertFinished();
    }

    private void givenSystemEffectSuccess(@NonNull final TransactionInfo txnInfo) {
        given(systemFileUpdates.handleTxBody(stack, txnInfo.txBody())).willReturn(SUCCESS);
        given(exchangeRateManager.exchangeRates()).willReturn(ExchangeRateSet.DEFAULT);
        given(recordBuilder.exchangeRate(ExchangeRateSet.DEFAULT)).willReturn(recordBuilder);
    }

    private void givenAuthorization() {
        givenAuthorization(CRYPTO_TRANSFER_TXN_INFO);
    }

    private void givenAuthorization(@NonNull final TransactionInfo txnInfo) {
        given(authorizer.isAuthorized(PAYER_ACCOUNT_ID, txnInfo.functionality()))
                .willReturn(true);
        given(authorizer.hasPrivilegedAuthorization(PAYER_ACCOUNT_ID, txnInfo.functionality(), TXN_BODY))
                .willReturn(UNNECESSARY);
    }

    private enum IsRootStack {
        YES,
        NO
    }

    private void assertFinished() {
        assertFinished(IsRootStack.YES);
    }

    private void assertFinished(@NonNull final IsRootStack isRootStack) {
        verify(recordFinalizer).finalizeRecord(dispatch);
        verify(stack).commitFullStack();
    }

    private void verifyTrackedFeePayments() {
        verify(dispatchUsageManager).finalizeAndSaveUsage(dispatch);
    }

    private void verifyUtilization() {
        verify(dispatchUsageManager).finalizeAndSaveUsage(dispatch);
    }
}
