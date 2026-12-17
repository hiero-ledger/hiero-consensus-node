// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.test.calculator;

import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_CALL;
import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_CREATE;
import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_DELETE;
import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_UPDATE;
import static com.hedera.hapi.node.base.HederaFunctionality.ETHEREUM_TRANSACTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hiero.hapi.fees.FeeScheduleUtils.makeExtraDef;
import static org.hiero.hapi.fees.FeeScheduleUtils.makeExtraIncluded;
import static org.hiero.hapi.fees.FeeScheduleUtils.makeService;
import static org.hiero.hapi.fees.FeeScheduleUtils.makeServiceFee;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.contract.ContractCallLocalQuery;
import com.hedera.hapi.node.contract.ContractCallTransactionBody;
import com.hedera.hapi.node.contract.ContractCreateTransactionBody;
import com.hedera.hapi.node.contract.ContractDeleteTransactionBody;
import com.hedera.hapi.node.contract.ContractGetBytecodeQuery;
import com.hedera.hapi.node.contract.ContractGetInfoQuery;
import com.hedera.hapi.node.contract.ContractUpdateTransactionBody;
import com.hedera.hapi.node.contract.EthereumTransactionBody;
import com.hedera.hapi.node.hooks.HookCreationDetails;
import com.hedera.hapi.node.state.contract.Bytecode;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.hapi.node.transaction.Query;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.fees.SimpleFeeCalculatorImpl;
import com.hedera.node.app.fees.context.SimpleFeeContextImpl;
import com.hedera.node.app.service.contract.impl.calculator.ContractCallFeeCalculator;
import com.hedera.node.app.service.contract.impl.calculator.ContractCallLocalFeeCalculator;
import com.hedera.node.app.service.contract.impl.calculator.ContractCreateFeeCalculator;
import com.hedera.node.app.service.contract.impl.calculator.ContractDeleteFeeCalculator;
import com.hedera.node.app.service.contract.impl.calculator.ContractGetByteCodeFeeCalculator;
import com.hedera.node.app.service.contract.impl.calculator.ContractGetInfoFeeCalculator;
import com.hedera.node.app.service.contract.impl.calculator.ContractUpdateFeeCalculator;
import com.hedera.node.app.service.contract.impl.calculator.EthereumFeeCalculator;
import com.hedera.node.app.service.contract.impl.state.ContractStateStore;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.fees.FeeContext;
import com.hedera.node.app.spi.workflows.QueryContext;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import java.util.Set;
import org.hiero.hapi.support.fees.Extra;
import org.hiero.hapi.support.fees.FeeSchedule;
import org.hiero.hapi.support.fees.NetworkFee;
import org.hiero.hapi.support.fees.NodeFee;
import org.hiero.hapi.support.fees.ServiceFeeDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class ContractServiceFeeCalculatorsTest {
    @Mock
    private QueryContext queryContext;

    @Mock
    private FeeContext feeContext;

    private SimpleFeeCalculatorImpl feeCalculator;

    @BeforeEach
    void setUp() {
        var testSchedule = createTestFeeSchedule();
        feeCalculator = new SimpleFeeCalculatorImpl(
                testSchedule,
                Set.of(
                        new ContractCreateFeeCalculator(),
                        new ContractUpdateFeeCalculator(),
                        new ContractDeleteFeeCalculator(),
                        new ContractCallFeeCalculator(),
                        new EthereumFeeCalculator()),
                Set.of(
                        new ContractCallLocalFeeCalculator(),
                        new ContractGetInfoFeeCalculator(),
                        new ContractGetByteCodeFeeCalculator()));
    }

    @Test
    void testCreate() {
        final var body = TransactionBody.newBuilder()
                .contractCreateInstance(
                        ContractCreateTransactionBody.newBuilder().build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(1);
        when(feeContext.functionality()).thenReturn(CONTRACT_CREATE);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(499000000L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(200000L);
    }

    @Test
    void testCreateWithAdminKey() {
        final var body = TransactionBody.newBuilder()
                .contractCreateInstance(ContractCreateTransactionBody.newBuilder()
                        .adminKey(Key.newBuilder()
                                .ed25519(Bytes.wrap(new byte[32]))
                                .build())
                        .build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(1);
        when(feeContext.functionality()).thenReturn(CONTRACT_CREATE);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(509000000L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(200000L);
    }

    @Test
    void testCreateWithHook() {
        final var body = TransactionBody.newBuilder()
                .contractCreateInstance(ContractCreateTransactionBody.newBuilder()
                        .hookCreationDetails(List.of(HookCreationDetails.DEFAULT))
                        .build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(1);
        when(feeContext.functionality()).thenReturn(CONTRACT_CREATE);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(519000000L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(200000L);
    }

    @Test
    void testUpdate() {
        final var body = TransactionBody.newBuilder()
                .contractUpdateInstance(
                        ContractUpdateTransactionBody.newBuilder().build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(3);
        when(feeContext.functionality()).thenReturn(CONTRACT_UPDATE);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(2100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(499000000L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(4200000L);
    }

    @Test
    void testUpdateWithAdminKey() {
        final var body = TransactionBody.newBuilder()
                .contractUpdateInstance(ContractUpdateTransactionBody.newBuilder()
                        .adminKey(Key.newBuilder()
                                .ed25519(Bytes.wrap(new byte[32]))
                                .build())
                        .build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(3);
        when(feeContext.functionality()).thenReturn(CONTRACT_UPDATE);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(2100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(509000000L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(4200000L);
    }

    @Test
    void testUpdateWithHook() {
        final var body = TransactionBody.newBuilder()
                .contractUpdateInstance(ContractUpdateTransactionBody.newBuilder()
                        .hookCreationDetails(List.of(HookCreationDetails.DEFAULT))
                        .hookIdsToDelete(List.of(1L))
                        .build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(3);
        when(feeContext.functionality()).thenReturn(CONTRACT_UPDATE);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(2100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(539000000L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(4200000L);
    }

    @Test
    void testDelete() {
        final var body = TransactionBody.newBuilder()
                .contractDeleteInstance(
                        ContractDeleteTransactionBody.newBuilder().build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(2);
        when(feeContext.functionality()).thenReturn(CONTRACT_DELETE);
        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(1100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(69000000L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(2200000L);
    }

    @Test
    void testCall() {
        final var body = TransactionBody.newBuilder()
                .contractCall(ContractCallTransactionBody.newBuilder().build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(1);
        when(feeContext.functionality()).thenReturn(CONTRACT_CALL);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(0L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(0L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(0L);
    }

    @Test
    void testEthereum() {
        final var body = TransactionBody.newBuilder()
                .ethereumTransaction(EthereumTransactionBody.newBuilder().build())
                .build();
        when(feeContext.numTxnSignatures()).thenReturn(1);
        when(feeContext.functionality()).thenReturn(ETHEREUM_TRANSACTION);

        final var result = feeCalculator.calculateTxFee(body, new SimpleFeeContextImpl(feeContext, null));

        assertThat(result.getNodeTotalTinycents()).isEqualTo(100000L);
        assertThat(result.getServiceTotalTinycents()).isEqualTo(0L);
        assertThat(result.getNetworkTotalTinycents()).isEqualTo(200000L);
    }

    @Test
    void testContractCallLocal() {
        final var query = Query.newBuilder()
                .contractCallLocal(ContractCallLocalQuery.newBuilder())
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(555);
    }

    @Test
    void testContractCallLocalWithGasExtra() {
        final var query = Query.newBuilder()
                .contractCallLocal(ContractCallLocalQuery.newBuilder().gas(12L))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(570);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1L, Long.MIN_VALUE + 6, Long.MIN_VALUE})
    void testContractCallLocalWithNegativeGasChargesBaseFeeOnly(final long gas) {
        // A client-supplied negative gas must not produce a negative or inflated extra fee: no gas
        // beyond the included count was used, so only the base fee is charged. The two smallest
        // inputs sit inside the window where `gas - included` underflows: for any gas in
        // [Long.MIN_VALUE, Long.MIN_VALUE + included - 1] the subtraction wraps positive, so the
        // Math.max(0, ...) guard lets a huge count through and the fee saturates to Long.MAX_VALUE.
        final var query = Query.newBuilder()
                .contractCallLocal(ContractCallLocalQuery.newBuilder().gas(gas))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(555);
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MAX_VALUE, Long.MAX_VALUE / 3 + 8})
    void testContractCallLocalWithHugeGasSaturatesInsteadOfWrapping(final long gas) {
        // A client-supplied huge gas must not wrap the fee product into a negative or undercharged
        // value: clampedMultiply/clampedAdd saturate at Long.MAX_VALUE, so the fee overcharges
        // rather than undercharging. Long.MAX_VALUE alone does not pin this -- the wrapped product
        // lands just short of Long.MAX_VALUE and the base fee saturates it back, so an unclamped
        // multiply would still produce the expected total. The mid-range input wraps negative and
        // cannot be rescued by the addition, so it is the one that fails without the clamp.
        final var query = Query.newBuilder()
                .contractCallLocal(ContractCallLocalQuery.newBuilder().gas(gas))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void testContractGetBytecode() {
        final var contractId = ContractID.newBuilder().contractNum(12333).build();
        final var contractStoreMock = mock(ContractStateStore.class);
        when(queryContext.createStore(ContractStateStore.class)).thenReturn(contractStoreMock);
        when(queryContext.createStore(ReadableAccountStore.class)).thenReturn(mock(ReadableAccountStore.class));
        when(contractStoreMock.getBytecode(contractId))
                .thenReturn(Bytecode.newBuilder().code(Bytes.EMPTY).build());

        final var query = Query.newBuilder()
                .contractGetBytecode(ContractGetBytecodeQuery.newBuilder().contractID(contractId))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(666);
    }

    @Test
    void testContractGetBytecodeWithProcessingBytesExtra() {
        final var contractId = ContractID.newBuilder().contractNum(12333).build();
        final var contractStoreMock = mock(ContractStateStore.class);
        when(queryContext.createStore(ContractStateStore.class)).thenReturn(contractStoreMock);
        when(queryContext.createStore(ReadableAccountStore.class)).thenReturn(mock(ReadableAccountStore.class));
        when(contractStoreMock.getBytecode(contractId))
                .thenReturn(
                        Bytecode.newBuilder().code(Bytes.wrap(new byte[20_005])).build());

        final var query = Query.newBuilder()
                .contractGetBytecode(ContractGetBytecodeQuery.newBuilder().contractID(contractId))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        // ContractGetBytecode includes 20_000 processing bytes; this query uses 20_005.
        assertThat(result.totalTinycents()).isEqualTo(691);
    }

    @Test
    void testContractGetBytecodeByEvmAddressChargesProcessingBytesExtra() {
        final var numericId = ContractID.newBuilder().contractNum(12333).build();
        final var evmAddressId = ContractID.newBuilder()
                .evmAddress(Bytes.fromHex("abcdefabcdefabcdefabcdefabcdefabcdefabcd"))
                .build();
        final var contractStoreMock = mock(ContractStateStore.class);
        final var accountStoreMock = mock(ReadableAccountStore.class);
        when(queryContext.createStore(ContractStateStore.class)).thenReturn(contractStoreMock);
        when(queryContext.createStore(ReadableAccountStore.class)).thenReturn(accountStoreMock);
        when(accountStoreMock.getContractById(evmAddressId))
                .thenReturn(Account.newBuilder()
                        .accountId(AccountID.newBuilder().accountNum(12333).build())
                        .smartContract(true)
                        .build());
        // Bytecode is only stored under the numeric id of the contract
        when(contractStoreMock.getBytecode(numericId))
                .thenReturn(
                        Bytecode.newBuilder().code(Bytes.wrap(new byte[20_005])).build());

        final var query = Query.newBuilder()
                .contractGetBytecode(ContractGetBytecodeQuery.newBuilder().contractID(evmAddressId))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        // Same fee as the numeric id form of the query: 20_005 bytes against 20_000 included.
        assertThat(result.totalTinycents()).isEqualTo(691);
    }

    @Test
    void testContractGetBytecodeByLongZeroAddressInNonZeroShardAndRealmChargesProcessingBytesExtra() {
        final var numericId = ContractID.newBuilder()
                .shardNum(11)
                .realmNum(12)
                .contractNum(12333)
                .build();
        // A long-zero address for contract 12333, sent without a shard and realm
        final var longZeroAddressId = ContractID.newBuilder()
                .evmAddress(Bytes.fromHex("000000000000000000000000000000000000302d"))
                .build();
        final var accountId = AccountID.newBuilder()
                .shardNum(11)
                .realmNum(12)
                .accountNum(12333)
                .build();
        final var contractStoreMock = mock(ContractStateStore.class);
        final var accountStoreMock = mock(ReadableAccountStore.class);
        when(queryContext.configuration())
                .thenReturn(HederaTestConfigBuilder.create()
                        .withValue("hedera.shard", 11)
                        .withValue("hedera.realm", 12)
                        .getOrCreateConfig());
        when(queryContext.createStore(ContractStateStore.class)).thenReturn(contractStoreMock);
        when(queryContext.createStore(ReadableAccountStore.class)).thenReturn(accountStoreMock);
        // The query handler finds the contract by the address's number in this network's shard and realm
        when(accountStoreMock.getAccountById(accountId))
                .thenReturn(Account.newBuilder()
                        .accountId(accountId)
                        .smartContract(true)
                        .build());
        when(contractStoreMock.getBytecode(numericId))
                .thenReturn(
                        Bytecode.newBuilder().code(Bytes.wrap(new byte[20_005])).build());

        final var query = Query.newBuilder()
                .contractGetBytecode(ContractGetBytecodeQuery.newBuilder().contractID(longZeroAddressId))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(691);
    }

    @Test
    void testContractGetBytecodeWithoutBytecodeInStateStore() {
        final var contractId = ContractID.newBuilder().contractNum(12333).build();
        final var contractStoreMock = mock(ContractStateStore.class);
        when(queryContext.createStore(ContractStateStore.class)).thenReturn(contractStoreMock);
        when(queryContext.createStore(ReadableAccountStore.class)).thenReturn(mock(ReadableAccountStore.class));
        when(contractStoreMock.getBytecode(contractId)).thenReturn(null);

        final var query = Query.newBuilder()
                .contractGetBytecode(ContractGetBytecodeQuery.newBuilder().contractID(contractId))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(666);
    }

    @Test
    void testContractGetBytecodeWithoutContractIdChargesOnlyTheBaseFee() {
        final var query = Query.newBuilder()
                .contractGetBytecode(ContractGetBytecodeQuery.newBuilder())
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(666);
        verify(queryContext, never()).createStore(ContractStateStore.class);
    }

    @Test
    void testContractGetBytecodeWithoutQueryContextChargesOnlyTheBaseFee() {
        final var query = Query.newBuilder()
                .contractGetBytecode(ContractGetBytecodeQuery.newBuilder()
                        .contractID(ContractID.newBuilder().contractNum(1001L).build()))
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, null));

        assertThat(result.totalTinycents()).isEqualTo(666);
    }

    @Test
    void testContractGetInfo() {
        final var query = Query.newBuilder()
                .contractGetInfo(ContractGetInfoQuery.newBuilder())
                .build();
        final var result = feeCalculator.calculateQueryFee(query, new SimpleFeeContextImpl(null, queryContext));

        assertThat(result.totalTinycents()).isEqualTo(777);
    }

    private static FeeSchedule createTestFeeSchedule() {
        return FeeSchedule.DEFAULT
                .copyBuilder()
                .node(NodeFee.newBuilder()
                        .baseFee(100000L)
                        .extras(List.of(makeExtraIncluded(Extra.SIGNATURES, 1)))
                        .build())
                .network(NetworkFee.newBuilder().multiplier(2).build())
                .extras(
                        makeExtraDef(Extra.SIGNATURES, 1000000),
                        makeExtraDef(Extra.KEYS, 10000000),
                        makeExtraDef(Extra.STATE_BYTES, 10),
                        makeExtraDef(Extra.PROCESSING_BYTES, 5),
                        makeExtraDef(Extra.HOOK_UPDATES, 20000000),
                        makeExtraDef(Extra.GAS, 3))
                .services(makeService(
                        "ContractService",
                        makeServiceFee(
                                CONTRACT_CREATE,
                                499000000,
                                makeExtraIncluded(Extra.KEYS, 0),
                                makeExtraIncluded(Extra.STATE_BYTES, 1000),
                                makeExtraIncluded(Extra.HOOK_UPDATES, 0)),
                        ServiceFeeDefinition.newBuilder()
                                .name(CONTRACT_CALL)
                                .baseFee(0)
                                .nodeNetworkFeeExempt(true)
                                .build(),
                        makeServiceFee(
                                CONTRACT_UPDATE,
                                499000000,
                                makeExtraIncluded(Extra.KEYS, 0),
                                makeExtraIncluded(Extra.STATE_BYTES, 1000),
                                makeExtraIncluded(Extra.HOOK_UPDATES, 0)),
                        makeServiceFee(CONTRACT_DELETE, 69000000),
                        makeServiceFee(ETHEREUM_TRANSACTION, 0),
                        makeServiceFee(HederaFunctionality.CONTRACT_CALL_LOCAL, 555, makeExtraIncluded(Extra.GAS, 7)),
                        makeServiceFee(
                                HederaFunctionality.CONTRACT_GET_BYTECODE,
                                666,
                                makeExtraIncluded(Extra.PROCESSING_BYTES, 20_000)),
                        makeServiceFee(HederaFunctionality.CONTRACT_GET_INFO, 777)))
                .build();
    }
}
