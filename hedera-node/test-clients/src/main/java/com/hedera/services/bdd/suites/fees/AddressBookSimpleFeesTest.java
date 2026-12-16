// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.fees;

import static com.hedera.services.bdd.junit.TestTags.SIMPLE_FEES;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.nodeCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.nodeDelete;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.nodeUpdate;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.validateChargedUsd;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.hip1261.utils.SimpleFeesScheduleConstantsInUsd.NODE_DELETE_BASE_FEE_USD;
import static com.hedera.services.bdd.suites.hip1261.utils.SimpleFeesScheduleConstantsInUsd.NODE_UPDATE_BASE_FEE_USD;
import static com.hedera.services.bdd.suites.hip869.NodeCreateTest.uniqueGossipCertificate;

import com.hedera.services.bdd.junit.HapiTest;
import java.security.cert.CertificateEncodingException;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

@Tag(SIMPLE_FEES)
public class AddressBookSimpleFeesTest {

    @HapiTest
    final Stream<DynamicTest> nodeOperationsBaseFees() throws CertificateEncodingException {
        return hapiTest(
                cryptoCreate("payer").balance(ONE_HBAR),
                cryptoCreate("testNodeAccount"),
                nodeCreate("testNode", "testNodeAccount")
                        .fee(ONE_HBAR)
                        .gossipCaCertificate(uniqueGossipCertificate())
                        .memo("testMemo")
                        .adminKey("payer")
                        // we have to pay with privileged account
                        .payingWith(GENESIS)
                        .signedBy("payer", GENESIS, "testNodeAccount"),
                nodeUpdate("testNode")
                        .payingWith("payer")
                        .signedBy("payer")
                        .description("newDesc")
                        .via("nodeUpdateTxn"),
                nodeDelete("testNode").payingWith("payer").signedBy("payer").via("nodeDeleteTxn"),
                validateChargedUsd("nodeUpdateTxn", NODE_UPDATE_BASE_FEE_USD),
                validateChargedUsd("nodeDeleteTxn", NODE_DELETE_BASE_FEE_USD));
    }
}
