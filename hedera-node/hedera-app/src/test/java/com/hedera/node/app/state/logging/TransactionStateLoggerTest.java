// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.state.logging;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.base.TransactionID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TransactionStateLoggerTest {
    @Test
    void formatsValidStartInRangeAsInstant() {
        final var formatted = TransactionStateLogger.formatTransactionId(idWithValidStart(1_234_567_890L, 5));

        assertThat(formatted).startsWith("TransactionID[transactionValidStart=2009-02-13T23:31:30.000000005Z, ");
    }

    @ParameterizedTest
    @CsvSource({
        "9223372036854775807, 0",
        "9223372036854775806, 0",
        "-9223372036854775808, 0",
        "9223372036854775807, 999999999",
        "-9223372036854775808, -1",
        "31556889864403200, 0"
    })
    void formatsValidStartOutOfRangeAsRawFieldsWithoutThrowing(final long seconds, final int nanos) {
        final var formatted = TransactionStateLogger.formatTransactionId(idWithValidStart(seconds, nanos));

        assertThat(formatted)
                .startsWith("TransactionID[transactionValidStart=Timestamp[seconds=" + seconds + ", nanos=" + nanos
                        + "], accountID=");
    }

    private static TransactionID idWithValidStart(final long seconds, final int nanos) {
        return TransactionID.newBuilder()
                .transactionValidStart(
                        Timestamp.newBuilder().seconds(seconds).nanos(nanos).build())
                .accountID(AccountID.newBuilder().accountNum(1001L).build())
                .build();
    }
}
