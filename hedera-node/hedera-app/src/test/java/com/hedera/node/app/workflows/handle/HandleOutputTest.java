// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle;

import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.output.StateChange;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.Transaction;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.node.transaction.TransactionRecord;
import com.hedera.node.app.state.HederaRecordCache;
import com.hedera.node.app.state.SingleTransactionRecord;
import com.hedera.node.app.state.recordcache.BlockRecordSource;
import com.hedera.node.app.state.recordcache.LegacyListRecordSource;
import com.hedera.node.app.workflows.TransactionInfo;
import com.hedera.node.app.workflows.handle.steps.ParentTxn;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class HandleOutputTest {
    private static final Instant LAST_TIME = Instant.ofEpochSecond(1_234_567L, 890);
    private static final SingleTransactionRecord SINGLE_RECORD = new SingleTransactionRecord(
            Transaction.DEFAULT,
            TransactionRecord.DEFAULT,
            List.of(),
            new SingleTransactionRecord.TransactionOutputs(null));

    @Mock
    private BlockRecordSource blockRecordSource;

    @Mock
    private LegacyListRecordSource recordSource;

    @Mock
    private HederaRecordCache recordCache;

    @Test
    void throwsIfMissingRecordSourceWhenRequired() {
        final var subject = new HandleOutput(blockRecordSource, null, LAST_TIME);
        assertThrows(NullPointerException.class, subject::recordSourceOrThrow);
    }

    @Test
    void throwsIfMissingBlockRecordSourceWhenRequired() {
        final var subject = new HandleOutput(null, recordSource, LAST_TIME);
        assertThrows(NullPointerException.class, subject::blockRecordSourceOrThrow);
    }

    @Test
    void returnsRecordSourceWhenPresent() {
        final var subject = new HandleOutput(null, recordSource, LAST_TIME);
        assertEquals(recordSource, subject.recordSourceOrThrow());
    }

    @Test
    void returnsBlockRecordSourceWhenPresent() {
        final var subject = new HandleOutput(blockRecordSource, null, LAST_TIME);
        assertEquals(blockRecordSource, subject.blockRecordSourceOrThrow());
    }

    @Test
    void prefersBlockRecordSourceWhenItHasOutputs() {
        given(blockRecordSource.hasOutputs()).willReturn(true);
        final var withBothSources = new HandleOutput(blockRecordSource, recordSource, LAST_TIME);
        assertEquals(blockRecordSource, withBothSources.preferredRecordSource());
    }

    @Test
    void fallsBackToRecordSourceWhenBlockSourceHasNoOutputs() {
        final var withSuppressedBlockOutput = new HandleOutput(blockRecordSource, recordSource, LAST_TIME);
        assertEquals(recordSource, withSuppressedBlockOutput.preferredRecordSource());
    }

    @Test
    void failInvalidBlockOutputKeepsStateChangesCommittedBeforeTheFailure() {
        final var committed = List.of(
                StateChange.newBuilder().stateId(1).build(),
                StateChange.newBuilder().stateId(2).build());
        final var parentTxn = mock(ParentTxn.class, RETURNS_DEEP_STUBS);
        given(parentTxn.txnInfo()).willReturn(txnInfo());
        given(parentTxn.consensusNow()).willReturn(LAST_TIME);
        given(parentTxn.stack().committedStateChanges()).willReturn(committed);

        final var output = HandleOutput.failInvalidStreamItems(parentTxn, ExchangeRateSet.DEFAULT, BLOCKS, recordCache);

        verify(parentTxn.stack()).rollbackFullStack();
        final var streamed = output.blockRecordSourceOrThrow().blockItems().stream()
                .filter(BlockItem::hasStateChanges)
                .map(BlockItem::stateChangesOrThrow)
                .map(StateChanges::stateChanges)
                .toList();
        assertEquals(List.of(committed), streamed);
    }

    private static TransactionInfo txnInfo() {
        final var txBody = TransactionBody.newBuilder()
                .transactionID(TransactionID.newBuilder()
                        .accountID(AccountID.newBuilder().accountNum(2L))
                        .transactionValidStart(new Timestamp(LAST_TIME.getEpochSecond(), 0)))
                .build();
        final var signedTx = SignedTransaction.newBuilder()
                .bodyBytes(TransactionBody.PROTOBUF.toBytes(txBody))
                .build();
        return new TransactionInfo(
                signedTx,
                txBody,
                SignatureMap.DEFAULT,
                Bytes.EMPTY,
                HederaFunctionality.CRYPTO_TRANSFER,
                SignedTransaction.PROTOBUF.toBytes(signedTx));
    }

    @Test
    void prefersTheOnlyAvailableSource() {
        assertEquals(blockRecordSource, new HandleOutput(blockRecordSource, null, LAST_TIME).preferredRecordSource());
        assertEquals(recordSource, new HandleOutput(null, recordSource, LAST_TIME).preferredRecordSource());
    }

    @Test
    void singleTransactionRecordsComeFromTheRecordSourceWhenPresent() {
        given(recordSource.precomputedRecords()).willReturn(List.of(SINGLE_RECORD));
        assertEquals(
                List.of(SINGLE_RECORD), new HandleOutput(null, recordSource, LAST_TIME).singleTransactionRecords());
        assertEquals(
                List.of(SINGLE_RECORD),
                new HandleOutput(blockRecordSource, recordSource, LAST_TIME).singleTransactionRecords());
    }

    @Test
    void singleTransactionRecordsComeFromTheBlockSourceWithoutARecordSource() {
        given(blockRecordSource.precomputedRecords()).willReturn(List.of(SINGLE_RECORD));
        assertEquals(
                List.of(SINGLE_RECORD),
                new HandleOutput(blockRecordSource, null, LAST_TIME).singleTransactionRecords());
    }

    @Test
    void recordSourceCanOnlyBeALegacyListRecordSource() {
        // Any other RecordSource without a block source would make singleTransactionRecords() throw
        final var recordSourceType = Arrays.stream(HandleOutput.class.getRecordComponents())
                .filter(component -> component.getName().equals("recordSource"))
                .findFirst()
                .orElseThrow()
                .getType();
        assertEquals(LegacyListRecordSource.class, recordSourceType);
    }
}
