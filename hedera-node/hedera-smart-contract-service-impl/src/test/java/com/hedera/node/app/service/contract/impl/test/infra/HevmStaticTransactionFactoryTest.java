// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.test.infra;

import static com.hedera.hapi.node.base.ResponseCodeEnum.MAX_GAS_LIMIT_EXCEEDED;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_EVM_ADDRESS_BYTES;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_SERVICE_ACCOUNT_ID;
import static com.hedera.node.app.service.contract.impl.hevm.HederaEvmTransaction.NOT_APPLICABLE;
import static com.hedera.node.app.service.contract.impl.test.TestHelpers.*;
import static com.hedera.node.app.service.contract.impl.utils.ConversionUtils.pbjToBesuAddress;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.node.base.QueryHeader;
import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.base.Transaction;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.contract.ContractCallLocalQuery;
import com.hedera.hapi.node.transaction.Query;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.service.contract.impl.exec.gas.HederaGasCalculator;
import com.hedera.node.app.service.contract.impl.infra.HevmStaticTransactionFactory;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.workflows.ClprDispatchMetadata;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.QueryContext;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class HevmStaticTransactionFactoryTest {
    @Mock
    private HederaGasCalculator gasCalculator;

    @Mock
    private QueryContext context;

    @Mock
    private ReadableAccountStore accountStore;

    private HevmStaticTransactionFactory subject;

    @BeforeEach
    void setUp() {
        given(context.configuration()).willReturn(DEFAULT_CONFIG);
        given(context.payer()).willReturn(SENDER_ID);
        subject = new HevmStaticTransactionFactory(context, gasCalculator);
    }

    @Test
    void fromQueryWorkWithSenderAndUsesPriorityAddress() {
        final var query = Query.newBuilder()
                .contractCallLocal(callLocalWith(b -> {
                    b.gas(21_000L);
                    b.senderId(SENDER_ID);
                    b.contractID(CALLED_CONTRACT_ID);
                    b.functionParameters(CALL_DATA);
                }))
                .build();
        given(gasCalculator.transactionGasRequirements(anyInt(), anyInt(), anyBoolean(), any(), any()))
                .willReturn(BASE_COST_CHARGING_RESULT);
        given(context.createStore(ReadableAccountStore.class)).willReturn(accountStore);
        given(accountStore.getContractById(CALLED_CONTRACT_ID)).willReturn(ALIASED_SOMEBODY);
        var transaction = subject.fromHapiQuery(query);
        assertThat(transaction.senderId()).isEqualTo(SENDER_ID);
        assertThat(transaction.relayerId()).isNull();
        assertThat(transaction.contractId()).isEqualTo(CALLED_CONTRACT_EVM_ADDRESS);
        assertThat(transaction.nonce()).isEqualTo(-1);
        assertThat(transaction.payload()).isEqualTo(CALL_DATA);
        assertThat(transaction.chainId()).isNull();
        assertThat(transaction.value()).isZero();
        assertThat(transaction.gasLimit()).isEqualTo(21_000L);
        assertThat(transaction.offeredGasPrice()).isEqualTo(1L);
        assertThat(transaction.maxGasAllowance()).isZero();
        assertThat(transaction.hapiCreation()).isNull();
        assertThat(transaction.senderAddress()).isNull();
        assertThat(transaction.isClprDispatch()).isFalse();
    }

    @Test
    void fromQueryWorkWithNoSender() {
        final var transactionID =
                TransactionID.newBuilder().accountID(SENDER_ID).build();
        final var txBody =
                TransactionBody.newBuilder().transactionID(transactionID).build();
        final var payment = Transaction.newBuilder().body(txBody).build();
        final var queryHeader = QueryHeader.newBuilder().payment(payment).build();
        given(gasCalculator.transactionGasRequirements(anyInt(), anyInt(), anyBoolean(), any(), any()))
                .willReturn(BASE_COST_CHARGING_RESULT);
        given(context.createStore(ReadableAccountStore.class)).willReturn(accountStore);

        final var query = Query.newBuilder()
                .contractCallLocal(callLocalWith(b -> {
                    b.gas(21_000L);
                    b.header(queryHeader);
                    b.contractID(CALLED_CONTRACT_ID);
                    b.functionParameters(CALL_DATA);
                }))
                .build();
        var transaction = subject.fromHapiQuery(query);
        assertThat(transaction.senderId()).isEqualTo(SENDER_ID);
        assertThat(transaction.relayerId()).isNull();
        assertThat(transaction.contractId()).isEqualTo(CALLED_CONTRACT_ID);
        assertThat(transaction.nonce()).isEqualTo(-1);
        assertThat(transaction.payload()).isEqualTo(CALL_DATA);
        assertThat(transaction.chainId()).isNull();
        assertThat(transaction.value()).isZero();
        assertThat(transaction.gasLimit()).isEqualTo(21_000L);
        assertThat(transaction.offeredGasPrice()).isEqualTo(1L);
        assertThat(transaction.maxGasAllowance()).isZero();
        assertThat(transaction.hapiCreation()).isNull();
        assertThat(transaction.senderAddress()).isNull();
        assertThat(transaction.isClprDispatch()).isFalse();
    }

    @Test
    void nativeClprQueryUsesSyntheticSenderAndConfiguredGasBudget() {
        given(context.clprDispatchMetadata())
                .willReturn(new ClprDispatchMetadata(CLPR_SERVICE_ACCOUNT_ID, CLPR_EVM_ADDRESS_BYTES));
        given(gasCalculator.transactionGasRequirements(anyInt(), anyInt(), anyBoolean(), any(), any()))
                .willReturn(BASE_COST_CHARGING_RESULT);
        given(context.createStore(ReadableAccountStore.class)).willReturn(accountStore);
        final long verifierGasLimit = DEFAULT_CONTRACTS_CONFIG.maxGasPerSec() + 1;
        final var query = Query.newBuilder()
                .contractCallLocal(callLocalWith(b -> b.gas(verifierGasLimit)
                        .senderId(SENDER_ID)
                        .contractID(CALLED_CONTRACT_ID)
                        .functionParameters(CALL_DATA)))
                .build();

        final var transaction = subject.fromHapiQuery(query);

        assertThat(transaction.senderId()).isEqualTo(CLPR_SERVICE_ACCOUNT_ID);
        assertThat(transaction.senderAddress()).isEqualTo(pbjToBesuAddress(CLPR_EVM_ADDRESS_BYTES));
        assertThat(transaction.isClprDispatch()).isTrue();
        assertThat(transaction.gasLimit()).isEqualTo(verifierGasLimit);
        assertThat(transaction.offeredGasPrice()).isEqualTo(NOT_APPLICABLE);
        assertThat(transaction.maxGasAllowance()).isEqualTo(NOT_APPLICABLE);
        assertThat(transaction.contractId()).isEqualTo(CALLED_CONTRACT_ID);
        assertThat(transaction.payload()).isEqualTo(CALL_DATA);
        verify(gasCalculator)
                .transactionGasRequirements(
                        (int) CALL_DATA.length(), HederaGasCalculator.payloadZeroBytes(CALL_DATA), false, null, null);
    }

    @Test
    void nativeClprQueryChecksMinimumGasAgainstActualCallData() {
        given(context.clprDispatchMetadata())
                .willReturn(new ClprDispatchMetadata(CLPR_SERVICE_ACCOUNT_ID, CLPR_EVM_ADDRESS_BYTES));
        given(gasCalculator.transactionGasRequirements(anyInt(), anyInt(), anyBoolean(), any(), any()))
                .willReturn(BASE_COST_CHARGING_RESULT);

        assertCallFailsWith(
                ResponseCodeEnum.INSUFFICIENT_GAS,
                builder -> builder.gas(20_999L).functionParameters(CALL_DATA));

        verify(gasCalculator)
                .transactionGasRequirements(
                        (int) CALL_DATA.length(), HederaGasCalculator.payloadZeroBytes(CALL_DATA), false, null, null);
    }

    @Test
    void fromQueryFailsWithNoContractCallLocal() {
        assertThatThrownBy(() -> subject.fromHapiQuery(Query.newBuilder().build()))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void fromQueryFailsWithNoSenderAndNoHeader() {
        final var query = Query.newBuilder()
                .contractCallLocal(callLocalWith(b -> {
                    b.gas(21_000L);
                }))
                .build();
        assertThatThrownBy(() -> subject.fromHapiQuery(query)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void fromQueryFailsWithNoContractID() {
        final var query = Query.newBuilder()
                .contractCallLocal(callLocalWith(b -> {
                    b.gas(21_000L);
                    b.senderId(SENDER_ID);
                }))
                .build();
        assertThatThrownBy(() -> subject.fromHapiQuery(query)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void fromQueryFailsWithGasBelowFixedLowerBound() {
        given(gasCalculator.transactionGasRequirements(anyInt(), anyInt(), anyBoolean(), any(), any()))
                .willReturn(BASE_COST_CHARGING_RESULT);
        assertCallFailsWith(ResponseCodeEnum.INSUFFICIENT_GAS, builder -> builder.gas(20_999L));
    }

    @Test
    void fromQueryFailsOverMaxGas() {
        given(gasCalculator.transactionGasRequirements(anyInt(), anyInt(), anyBoolean(), any(), any()))
                .willReturn(BASE_COST_CHARGING_RESULT);
        assertCallFailsWith(MAX_GAS_LIMIT_EXCEEDED, b -> b.gas(DEFAULT_CONTRACTS_CONFIG.maxGasPerSec() + 1));
    }

    @Test
    void fromQueryException() {
        given(context.createStore(ReadableAccountStore.class)).willReturn(accountStore);
        final var transaction = subject.fromHapiQueryException(
                Query.newBuilder()
                        .contractCallLocal(callLocalWith(b -> {
                            b.gas(21_000L);
                            b.senderId(SENDER_ID);
                            b.contractID(CALLED_CONTRACT_ID);
                            b.functionParameters(CALL_DATA);
                        }))
                        .build(),
                new HandleException(ResponseCodeEnum.INVALID_CONTRACT_ID));

        assertThat(transaction.senderId()).isEqualTo(SENDER_ID);
        assertThat(transaction.relayerId()).isNull();
        assertThat(transaction.contractId()).isEqualTo(CALLED_CONTRACT_ID);
        assertThat(transaction.nonce()).isEqualTo(-1);
        assertThat(transaction.payload()).isEqualTo(CALL_DATA);
        assertThat(transaction.chainId()).isNull();
        assertThat(transaction.value()).isZero();
        assertThat(transaction.gasLimit()).isEqualTo(21_000L);
        assertThat(transaction.offeredGasPrice()).isEqualTo(1L);
        assertThat(transaction.maxGasAllowance()).isZero();
        assertThat(transaction.hapiCreation()).isNull();
        assertThat(transaction.senderAddress()).isNull();
        assertThat(transaction.isClprDispatch()).isFalse();
    }

    @Test
    void nativeClprQueryExceptionPreservesSyntheticSender() {
        given(context.clprDispatchMetadata())
                .willReturn(new ClprDispatchMetadata(CLPR_SERVICE_ACCOUNT_ID, CLPR_EVM_ADDRESS_BYTES));
        given(context.createStore(ReadableAccountStore.class)).willReturn(accountStore);
        final var exception = new HandleException(ResponseCodeEnum.INVALID_CONTRACT_ID);
        final var transaction = subject.fromHapiQueryException(
                Query.newBuilder()
                        .contractCallLocal(callLocalWith(b -> b.gas(21_000L)
                                .senderId(SENDER_ID)
                                .contractID(CALLED_CONTRACT_ID)
                                .functionParameters(CALL_DATA)))
                        .build(),
                exception);

        assertThat(transaction.senderId()).isEqualTo(CLPR_SERVICE_ACCOUNT_ID);
        assertThat(transaction.senderAddress()).isEqualTo(pbjToBesuAddress(CLPR_EVM_ADDRESS_BYTES));
        assertThat(transaction.isClprDispatch()).isTrue();
        assertThat(transaction.offeredGasPrice()).isEqualTo(NOT_APPLICABLE);
        assertThat(transaction.maxGasAllowance()).isEqualTo(NOT_APPLICABLE);
        assertThat(transaction.exception()).isSameAs(exception);
        assertThat(transaction.contractId()).isEqualTo(CALLED_CONTRACT_ID);
        assertThat(transaction.payload()).isEqualTo(CALL_DATA);
    }

    private void assertCallFailsWith(
            @NonNull final ResponseCodeEnum status, @NonNull final Consumer<ContractCallLocalQuery.Builder> spec) {
        assertFailsWith(
                status,
                () -> subject.fromHapiQuery(Query.newBuilder()
                        .contractCallLocal(callLocalWith(spec))
                        .build()));
    }

    private ContractCallLocalQuery callLocalWith(final Consumer<ContractCallLocalQuery.Builder> spec) {
        final var builder = ContractCallLocalQuery.newBuilder();
        spec.accept(builder);
        return builder.build();
    }
}
