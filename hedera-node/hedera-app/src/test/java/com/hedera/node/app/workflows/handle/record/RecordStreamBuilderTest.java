// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle.record;

import static com.hedera.hapi.node.base.ResponseCodeEnum.REVERTED_SUCCESS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.BATCH_INNER;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.PRECEDING;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.USER;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.ReversingBehavior.REVERSIBLE;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.SignedTxCustomizer.NOOP_SIGNED_TX_CUSTOMIZER;
import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.base.AccountAmount;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.TopicID;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.base.TransferList;
import com.hedera.hapi.node.contract.ContractFunctionResult;
import com.hedera.hapi.node.contract.ContractLoginfo;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.streams.ContractStateChange;
import com.hedera.hapi.streams.ContractStateChanges;
import com.hedera.hapi.streams.StorageChange;
import com.hedera.hapi.streams.TransactionSidecarRecord;
import com.hedera.pbj.runtime.OneOf;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import org.junit.jupiter.api.Test;

public class RecordStreamBuilderTest {
    private static final SignedTransaction SIGNED_TX =
            SignedTransaction.newBuilder().bodyBytes(Bytes.wrap("body")).build();

    @Test
    void successfulTransactionPreservesStorageWritesInSidecar() {
        final var stateChanges = new ContractStateChanges(List.of(new ContractStateChange(
                ContractID.DEFAULT,
                List.of(new StorageChange(
                        Bytes.wrap(new byte[] {0x01}), Bytes.EMPTY, Bytes.wrap(new byte[] {0x02}))))));
        final var record = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, USER)
                .signedTx(SIGNED_TX)
                .transactionID(TransactionID.DEFAULT)
                .status(SUCCESS)
                .addContractStateChanges(stateChanges, false)
                .build();

        assertThat(record.transactionSidecarRecords())
                .containsExactly(new TransactionSidecarRecord(
                        Timestamp.DEFAULT,
                        false,
                        new OneOf<>(TransactionSidecarRecord.SidecarRecordsOneOfType.STATE_CHANGES, stateChanges)));
    }

    @Test
    void revertedSuccessOmitsStorageChangeSidecar() {
        final var stateChanges = new ContractStateChanges(List.of(new ContractStateChange(
                ContractID.DEFAULT,
                List.of(new StorageChange(
                        Bytes.wrap(new byte[] {0x01}), Bytes.EMPTY, Bytes.wrap(new byte[] {0x02}))))));
        final var record = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, USER)
                .signedTx(SIGNED_TX)
                .transactionID(TransactionID.DEFAULT)
                .status(REVERTED_SUCCESS)
                .addContractStateChanges(stateChanges, false)
                .build();

        assertThat(record.transactionSidecarRecords()).noneMatch(sidecar -> sidecar.hasStateChanges());
    }

    @Test
    void nullOutSideEffectFieldsClearsContractCallResultFields() {
        final var result = ContractFunctionResult.newBuilder()
                .bloom(Bytes.wrap(new byte[] {1, 2, 3}))
                .logInfo(List.of(ContractLoginfo.DEFAULT))
                .createdContractIDs(List.of(ContractID.DEFAULT))
                .build();
        final var builder = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, USER)
                .signedTx(SIGNED_TX)
                .transactionID(TransactionID.DEFAULT)
                .contractCallResult(result);

        builder.nullOutSideEffectFields();

        final var record = builder.build().transactionRecord();

        assertThat(record.contractCallResult().logInfo()).isEmpty();
        assertThat(record.contractCallResult().bloom()).isEqualTo(Bytes.EMPTY);
        assertThat(record.contractCallResult().createdContractIDs()).isEmpty();
    }

    @Test
    void nullOutSideEffectFieldsClearsContractCreateResultFields() {
        final var result = ContractFunctionResult.newBuilder()
                .bloom(Bytes.wrap(new byte[] {1, 2, 3}))
                .logInfo(List.of(ContractLoginfo.DEFAULT))
                .createdContractIDs(List.of(ContractID.DEFAULT))
                .build();
        final var builder = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, USER)
                .signedTx(SIGNED_TX)
                .transactionID(TransactionID.DEFAULT)
                .createdContractID(ContractID.DEFAULT) // sets isContractCreate = true
                .contractCreateResult(result);

        builder.nullOutSideEffectFields();

        final var record = builder.build().transactionRecord();

        assertThat(record.contractCreateResult().logInfo()).isEmpty();
        assertThat(record.contractCreateResult().bloom()).isEqualTo(Bytes.EMPTY);
        assertThat(record.contractCreateResult().createdContractIDs()).isEmpty();
    }

    @Test
    void nullOutSideEffectFieldsClearsAccountCreationFields() {
        final var builder = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, PRECEDING)
                .signedTx(SIGNED_TX)
                .transactionID(TransactionID.DEFAULT)
                .status(SUCCESS)
                .accountID(AccountID.newBuilder().accountNum(1234L).build())
                .evmAddress(Bytes.wrap(new byte[20]))
                .transferList(TransferList.newBuilder()
                        .accountAmounts(AccountAmount.newBuilder()
                                .accountID(
                                        AccountID.newBuilder().accountNum(98L).build())
                                .amount(100L)
                                .build())
                        .build())
                .transactionFee(100L);

        builder.nullOutSideEffectFields();

        final var record = builder.build().transactionRecord();

        assertThat(record.receiptOrThrow().accountID()).isNull();
        assertThat(record.alias()).isEqualTo(Bytes.EMPTY);
        assertThat(record.evmAddress()).isEqualTo(Bytes.EMPTY);
        assertThat(record.transferListOrElse(TransferList.DEFAULT).accountAmounts())
                .isEmpty();
        assertThat(record.transactionFee()).isZero();
    }

    @Test
    void nullOutSideEffectFieldsKeepsFeeOfNonPrecedingBuilder() {
        // The fee of a rolled back atomic batch inner transaction is still charged, so its record must keep it
        final var builder = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, BATCH_INNER)
                .signedTx(SIGNED_TX)
                .transactionID(TransactionID.DEFAULT)
                .status(SUCCESS)
                .transactionFee(100L);

        builder.nullOutSideEffectFields();

        assertThat(builder.build().transactionRecord().transactionFee()).isEqualTo(100L);
    }

    @Test
    void nullOutSideEffectFieldsClearsCreatedTopicAndNodeIds() {
        final var builder = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, BATCH_INNER)
                .signedTx(SIGNED_TX)
                .transactionID(TransactionID.DEFAULT)
                .status(SUCCESS)
                .topicID(TopicID.newBuilder().topicNum(1234L).build())
                .nodeID(53L)
                .registeredNodeID(7L);

        builder.nullOutSideEffectFields();

        final var receipt = builder.build().transactionRecord().receiptOrThrow();
        assertThat(receipt.topicID()).isNull();
        assertThat(receipt.nodeId()).isZero();
        assertThat(receipt.registeredNodeId()).isZero();
    }
}
