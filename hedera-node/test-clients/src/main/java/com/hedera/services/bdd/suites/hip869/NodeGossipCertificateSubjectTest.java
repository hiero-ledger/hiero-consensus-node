// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.hip869;

import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.atomicBatch;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.nodeCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.nodeDelete;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.nodeUpdate;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.DEFAULT_PAYER;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INNER_TRANSACTION_FAILED;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_GOSSIP_CA_CERTIFICATE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_REGISTERED_NODE_ID;

import com.hedera.services.bdd.junit.HapiTest;
import java.security.SecureRandom;
import java.util.List;
import java.util.stream.Stream;
import org.hiero.base.crypto.SigningSchema;
import org.hiero.consensus.fakes.crypto.KeysAndCertsGenerator;
import org.hiero.consensus.main.model.NodeId;
import org.junit.jupiter.api.DynamicTest;

/**
 * The platform identifies gossip peers by the subject of their gossip CA certificate, so a node may not use a
 * certificate whose subject another node that is not deleted already uses.
 */
public class NodeGossipCertificateSubjectTest {
    // Generated certificate subjects are derived from a node id; these ids are used by no other test
    private static final long FIRST_SUBJECT_ID = 2_000_000L;
    private static final long SECOND_SUBJECT_ID = 2_000_001L;
    private static final long THIRD_SUBJECT_ID = 2_000_002L;
    private static final long BATCH_SUBJECT_ID = 2_000_010L;
    private static final long ORDER_SUBJECT_ID = 2_000_020L;
    // No registered node has this id
    private static final long MISSING_REGISTERED_NODE_ID = 9_999_999_999L;
    // The subject of the first genesis node's certificate in test networks
    private static final long GENESIS_SUBJECT_ID = 0L;

    @HapiTest
    final Stream<DynamicTest> createRejectsSubjectOfAnotherNode() {
        return hapiTest(
                cryptoCreate("firstAccount"),
                cryptoCreate("secondAccount"),
                nodeCreate("firstNode", "firstAccount")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(FIRST_SUBJECT_ID)),
                // Same subject as the first node, different key
                nodeCreate("secondNode", "secondAccount")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(FIRST_SUBJECT_ID))
                        .hasKnownStatus(INVALID_GOSSIP_CA_CERTIFICATE),
                // Same subject as a genesis node
                nodeCreate("secondNode", "secondAccount")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(GENESIS_SUBJECT_ID))
                        .hasKnownStatus(INVALID_GOSSIP_CA_CERTIFICATE),
                // Control: a subject no other node uses
                nodeCreate("secondNode", "secondAccount")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(SECOND_SUBJECT_ID)),
                nodeDelete("firstNode"),
                nodeDelete("secondNode"));
    }

    @HapiTest
    final Stream<DynamicTest> updateRejectsSubjectOfAnotherNodeButAllowsOwnSubject() {
        return hapiTest(
                newKeyNamed("subjectTestAdminKey"),
                cryptoCreate("thirdAccount"),
                cryptoCreate("fourthAccount"),
                nodeCreate("thirdNode", "thirdAccount")
                        .adminKey("subjectTestAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(THIRD_SUBJECT_ID)),
                nodeCreate("fourthNode", "fourthAccount")
                        .adminKey("subjectTestAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(THIRD_SUBJECT_ID + 1)),
                nodeUpdate("fourthNode")
                        .signedBy(DEFAULT_PAYER, "subjectTestAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(THIRD_SUBJECT_ID))
                        .hasKnownStatus(INVALID_GOSSIP_CA_CERTIFICATE),
                nodeUpdate("fourthNode")
                        .signedBy(DEFAULT_PAYER, "subjectTestAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(GENESIS_SUBJECT_ID))
                        .hasKnownStatus(INVALID_GOSSIP_CA_CERTIFICATE),
                // A node may rotate to a new key under its own subject
                nodeUpdate("thirdNode")
                        .signedBy(DEFAULT_PAYER, "subjectTestAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(THIRD_SUBJECT_ID)),
                // The subject of a deleted node may be reused
                nodeDelete("thirdNode"),
                nodeUpdate("fourthNode")
                        .signedBy(DEFAULT_PAYER, "subjectTestAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(THIRD_SUBJECT_ID)),
                nodeDelete("fourthNode"));
    }

    @HapiTest
    final Stream<DynamicTest> batchRejectsRepeatedSubjectAndRollsBackEarlierCreate() {
        return hapiTest(
                cryptoCreate("subjectBatchOperator").balance(ONE_HUNDRED_HBARS),
                cryptoCreate("fifthAccount"),
                cryptoCreate("sixthAccount"),
                atomicBatch(
                                nodeCreate("fifthNode", "fifthAccount")
                                        .gossipCaCertificate(freshCertificateWithSubjectOf(BATCH_SUBJECT_ID))
                                        .batchKey("subjectBatchOperator"),
                                // Same subject as the node created earlier in the same batch
                                nodeCreate("sixthNode", "sixthAccount")
                                        .gossipCaCertificate(freshCertificateWithSubjectOf(BATCH_SUBJECT_ID))
                                        .batchKey("subjectBatchOperator")
                                        .hasKnownStatus(INVALID_GOSSIP_CA_CERTIFICATE))
                        .payingWith("subjectBatchOperator")
                        .hasKnownStatus(INNER_TRANSACTION_FAILED),
                // The first create was rolled back with the batch, so its subject is still free
                nodeCreate("fifthNode", "fifthAccount")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(BATCH_SUBJECT_ID)),
                nodeDelete("fifthNode"));
    }

    @HapiTest
    final Stream<DynamicTest> repeatedSubjectDoesNotChangeStatusOfTransactionThatAlreadyFails() {
        return hapiTest(
                newKeyNamed("subjectOrderAdminKey"),
                cryptoCreate("seventhAccount"),
                cryptoCreate("eighthAccount"),
                cryptoCreate("ninthAccount"),
                nodeCreate("seventhNode", "seventhAccount")
                        .adminKey("subjectOrderAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(ORDER_SUBJECT_ID)),
                nodeCreate("eighthNode", "eighthAccount")
                        .adminKey("subjectOrderAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(ORDER_SUBJECT_ID + 1)),
                // The subject is checked last, so a transaction that fails another check keeps that status
                nodeCreate("ninthNode", "ninthAccount")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(ORDER_SUBJECT_ID))
                        .associatedRegisteredNode(List.of(MISSING_REGISTERED_NODE_ID))
                        .hasKnownStatus(INVALID_REGISTERED_NODE_ID),
                nodeUpdate("eighthNode")
                        .signedBy(DEFAULT_PAYER, "subjectOrderAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(ORDER_SUBJECT_ID))
                        .associatedRegisteredNode(List.of(MISSING_REGISTERED_NODE_ID))
                        .hasKnownStatus(INVALID_REGISTERED_NODE_ID),
                // Control: the same transactions without the other failure are rejected for the subject
                nodeCreate("ninthNode", "ninthAccount")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(ORDER_SUBJECT_ID))
                        .hasKnownStatus(INVALID_GOSSIP_CA_CERTIFICATE),
                nodeUpdate("eighthNode")
                        .signedBy(DEFAULT_PAYER, "subjectOrderAdminKey")
                        .gossipCaCertificate(freshCertificateWithSubjectOf(ORDER_SUBJECT_ID))
                        .hasKnownStatus(INVALID_GOSSIP_CA_CERTIFICATE),
                nodeDelete("seventhNode"),
                nodeDelete("eighthNode"));
    }

    /**
     * Returns a certificate with the subject that test networks derive from the given node id, and a newly
     * generated key, so two calls with the same id give the same subject but different keys.
     */
    private static byte[] freshCertificateWithSubjectOf(final long nodeId) {
        try {
            return KeysAndCertsGenerator.generate(
                            NodeId.of(nodeId), SigningSchema.RSA, new SecureRandom(), new SecureRandom())
                    .sigCert()
                    .getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
