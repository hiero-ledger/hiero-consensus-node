// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.queries;

import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.assertions.AccountInfoAsserts.changeFromSnapshot;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getAccountBalance;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getContractBytecode;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getFileContents;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getTxnRecord;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.fileCreate;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingHbar;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.balanceSnapshot;
import static com.hedera.services.bdd.suites.HapiSuite.FUNDING;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_CONTRACT_ID;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_FILE_ID;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_TRANSACTION_ID;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.OK;

import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.spec.utilops.mod.QueryMutation;
import com.hederahashgraph.api.proto.java.Query;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;

/**
 * Checks that paid queries whose entity id is left unset are answered with the matching invalid-id status, as when
 * only their cost is asked for, instead of failing while their fee is computed; and that the payer is not charged.
 */
public class QueryWithoutEntityIdTest {
    private static final String PAYER = "missingIdPayer";
    private static final String FILE = "missingIdFile";
    private static final String INITCODE = "missingIdInitcode";
    private static final String CONTRACT = "missingIdContract";
    private static final String TXN = "missingIdTxn";
    private static final String PAYER_BEFORE = "missingIdPayerBefore";

    @HapiTest
    final Stream<DynamicTest> paidQueriesWithoutEntityIdAreRejectedAsInvalid() {
        return hapiTest(
                cryptoCreate(PAYER).balance(ONE_HUNDRED_HBARS),
                fileCreate(FILE).contents("abc"),
                fileCreate(INITCODE).contents("600180600b6000396000f300"),
                contractCreate(CONTRACT).bytecode(INITCODE).gas(200_000L),
                cryptoTransfer(movingHbar(1).between(GENESIS, PAYER)).via(TXN),
                // Controls with the id set
                getFileContents(FILE).payingWith(PAYER).nodePayment(ONE_HBAR).hasAnswerOnlyPrecheck(OK),
                getContractBytecode(CONTRACT)
                        .payingWith(PAYER)
                        .nodePayment(ONE_HBAR)
                        .hasAnswerOnlyPrecheck(OK),
                getTxnRecord(TXN)
                        .andAnyDuplicates()
                        .payingWith(PAYER)
                        .nodePayment(ONE_HBAR)
                        .hasAnswerOnlyPrecheck(OK),
                // The controls' payments reach consensus before this transfer does, so they land before the snapshot
                cryptoTransfer(movingHbar(1).between(GENESIS, FUNDING)),
                // The same queries with the id cleared; none of them may be charged
                balanceSnapshot(PAYER_BEFORE, PAYER),
                getFileContents(FILE)
                        .payingWith(PAYER)
                        .nodePayment(ONE_HBAR)
                        .withQueryMutation(clearing(q -> {
                            final var b = q.toBuilder();
                            b.getFileGetContentsBuilder().clearFileID();
                            return b.build();
                        }))
                        .hasAnswerOnlyPrecheck(INVALID_FILE_ID),
                getContractBytecode(CONTRACT)
                        .payingWith(PAYER)
                        .nodePayment(ONE_HBAR)
                        .withQueryMutation(clearing(q -> {
                            final var b = q.toBuilder();
                            b.getContractGetBytecodeBuilder().clearContractID();
                            return b.build();
                        }))
                        .hasAnswerOnlyPrecheck(INVALID_CONTRACT_ID),
                getTxnRecord(TXN)
                        .andAnyDuplicates()
                        .payingWith(PAYER)
                        .nodePayment(ONE_HBAR)
                        .withQueryMutation(clearing(q -> {
                            final var b = q.toBuilder();
                            b.getTransactionGetRecordBuilder().clearTransactionID();
                            return b.build();
                        }))
                        .hasAnswerOnlyPrecheck(INVALID_TRANSACTION_ID),
                // Any submitted query payment would reach consensus before this transfer does
                cryptoTransfer(movingHbar(1).between(GENESIS, FUNDING)),
                getAccountBalance(PAYER).hasTinyBars(changeFromSnapshot(PAYER_BEFORE, 0)));
    }

    private static QueryMutation clearing(final UnaryOperator<Query> op) {
        return QueryMutation.withTransform(op);
    }
}
