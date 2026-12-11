// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.BDDMockito.given;

import com.hedera.hapi.node.base.Transaction;
import com.hedera.hapi.node.transaction.TransactionRecord;
import com.hedera.node.app.state.SingleTransactionRecord;
import com.hedera.node.app.state.recordcache.BlockRecordSource;
import com.hedera.node.app.state.recordcache.LegacyListRecordSource;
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
