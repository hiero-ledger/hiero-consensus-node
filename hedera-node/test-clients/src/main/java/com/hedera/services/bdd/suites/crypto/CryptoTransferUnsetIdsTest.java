// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.crypto;

import static com.hedera.services.bdd.junit.ContextRequirement.SYSTEM_ACCOUNT_BALANCES;
import static com.hedera.services.bdd.junit.EmbeddedReason.MUST_SKIP_INGEST;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.assertions.AccountInfoAsserts.reducedFromSnapshot;
import static com.hedera.services.bdd.spec.assertions.AccountInfoAsserts.unchangedFromSnapshot;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getAccountBalance;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.crypto.HapiCryptoTransfer.tinyBarsFromTo;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.balanceSnapshot;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.blockingOrder;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_ACCOUNT_ID;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_TOKEN_ID;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INVALID_TRANSFER_ACCOUNT_ID;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.SUCCESS;
import static com.hederahashgraph.api.proto.java.TokenType.NON_FUNGIBLE_UNIQUE;

import com.google.protobuf.ByteString;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.LeakyEmbeddedHapiTest;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hederahashgraph.api.proto.java.AccountAmount;
import com.hederahashgraph.api.proto.java.AccountID;
import com.hederahashgraph.api.proto.java.CryptoTransferTransactionBody;
import com.hederahashgraph.api.proto.java.NftTransfer;
import com.hederahashgraph.api.proto.java.ResponseCodeEnum;
import com.hederahashgraph.api.proto.java.TokenTransferList;
import com.hederahashgraph.api.proto.java.TransferList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;

/**
 * Verifies that a {@code CryptoTransfer} whose body leaves a required id unset is rejected with its {@code pureChecks}
 * status, both when a client submits it (the frontend throttle runs before {@code pureChecks} at ingest) and when a
 * node puts it in its own event, skipping ingest (its fee is computed and the backend throttle runs before the
 * {@code pureChecks} result is acted on). Neither the throttles nor fee calculation may throw on such a body; at
 * consensus, the submitting node is charged for its due-diligence failure and the payer is not.
 */
public class CryptoTransferUnsetIdsTest {
    private static final String PAYER = "unsetFieldsPayer";
    private static final String RECEIVER = "unsetFieldsReceiver";
    private static final String SUPPLY_KEY = "unsetFieldsSupplyKey";
    private static final String FT = "unsetFieldsFt";
    private static final String NFT = "unsetFieldsNft";
    // 0.0.4 is a non-default node; submitting to it bypasses ingest in embedded mode
    private static final String SUBMITTING_NODE_ACCOUNT_ID = "4";

    @HapiTest
    @DisplayName("transfers with an unset id from a client fail their pure checks at ingest")
    final Stream<DynamicTest> transfersWithUnsetIdsFromClientFailPrecheck() {
        return hapiTest(
                cryptoCreate(PAYER).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(RECEIVER).balance(0L),
                newKeyNamed(SUPPLY_KEY),
                tokenCreate(FT).treasury(PAYER).initialSupply(1_000L),
                tokenCreate(NFT)
                        .tokenType(NON_FUNGIBLE_UNIQUE)
                        .treasury(PAYER)
                        .supplyKey(SUPPLY_KEY)
                        .initialSupply(0L),
                mintToken(NFT, List.of(ByteString.copyFromUtf8("a"))),
                tokenAssociate(RECEIVER, FT, NFT),
                fromClient(INVALID_ACCOUNT_ID, CryptoTransferUnsetIdsTest::hbarWithoutAccount),
                fromClient(INVALID_TRANSFER_ACCOUNT_ID, CryptoTransferUnsetIdsTest::tokenWithoutAccount),
                fromClient(INVALID_TRANSFER_ACCOUNT_ID, CryptoTransferUnsetIdsTest::nftWithoutSender),
                fromClient(INVALID_TRANSFER_ACCOUNT_ID, CryptoTransferUnsetIdsTest::nftWithoutReceiver),
                fromClient(INVALID_TOKEN_ID, CryptoTransferUnsetIdsTest::tokenWithoutTokenId),
                // Control: a well-formed transfer from the same client succeeds
                cryptoTransfer((spec, b) -> b.setTransfers(TransferList.newBuilder()
                                .addAccountAmounts(aa(spec, PAYER, -5))
                                .addAccountAmounts(aa(spec, RECEIVER, +5))))
                        .payingWith(PAYER)
                        .signedBy(PAYER)
                        .hasKnownStatus(SUCCESS));
    }

    @LeakyEmbeddedHapiTest(reason = MUST_SKIP_INGEST, requirement = SYSTEM_ACCOUNT_BALANCES)
    @DisplayName("transfers with an unset id from a node fail their pure checks and charge the node")
    final Stream<DynamicTest> transfersWithUnsetIdsFromNodeFailPureChecks() {
        return hapiTest(
                cryptoCreate(PAYER).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(RECEIVER).balance(0L),
                newKeyNamed(SUPPLY_KEY),
                tokenCreate(FT).treasury(PAYER).initialSupply(1_000L),
                tokenCreate(NFT)
                        .tokenType(NON_FUNGIBLE_UNIQUE)
                        .treasury(PAYER)
                        .supplyKey(SUPPLY_KEY)
                        .initialSupply(0L),
                mintToken(NFT, List.of(ByteString.copyFromUtf8("a"))),
                tokenAssociate(RECEIVER, FT, NFT),
                // Fund the submitting node so we can observe it being charged
                cryptoTransfer(tinyBarsFromTo(GENESIS, SUBMITTING_NODE_ACCOUNT_ID, ONE_HBAR)),
                fromNode("hbarNoAccount", INVALID_ACCOUNT_ID, CryptoTransferUnsetIdsTest::hbarWithoutAccount),
                fromNode(
                        "tokenNoAccount", INVALID_TRANSFER_ACCOUNT_ID, CryptoTransferUnsetIdsTest::tokenWithoutAccount),
                fromNode("nftNoSender", INVALID_TRANSFER_ACCOUNT_ID, CryptoTransferUnsetIdsTest::nftWithoutSender),
                fromNode("nftNoReceiver", INVALID_TRANSFER_ACCOUNT_ID, CryptoTransferUnsetIdsTest::nftWithoutReceiver),
                fromNode("tokenNoTokenId", INVALID_TOKEN_ID, CryptoTransferUnsetIdsTest::tokenWithoutTokenId),
                // Control: a well-formed transfer from the same node succeeds
                cryptoTransfer((spec, b) -> b.setTransfers(TransferList.newBuilder()
                                .addAccountAmounts(aa(spec, PAYER, -5))
                                .addAccountAmounts(aa(spec, RECEIVER, +5))))
                        .payingWith(PAYER)
                        .signedBy(PAYER)
                        .setNode(SUBMITTING_NODE_ACCOUNT_ID)
                        .hasKnownStatus(SUCCESS));
    }

    private static SpecOperation fromNode(
            final String name,
            final ResponseCodeEnum expectedStatus,
            final BiConsumer<HapiSpec, CryptoTransferTransactionBody.Builder> def) {
        return blockingOrder(
                balanceSnapshot(name + "PayerPre", PAYER),
                balanceSnapshot(name + "NodePre", SUBMITTING_NODE_ACCOUNT_ID),
                cryptoTransfer(def)
                        .payingWith(PAYER)
                        .signedBy(PAYER)
                        .setNode(SUBMITTING_NODE_ACCOUNT_ID)
                        .hasKnownStatus(expectedStatus),
                getAccountBalance(PAYER).hasTinyBars(unchangedFromSnapshot(name + "PayerPre")),
                getAccountBalance(SUBMITTING_NODE_ACCOUNT_ID).hasTinyBars(reducedFromSnapshot(name + "NodePre")));
    }

    private static SpecOperation fromClient(
            final ResponseCodeEnum expectedPrecheck,
            final BiConsumer<HapiSpec, CryptoTransferTransactionBody.Builder> def) {
        return cryptoTransfer(def).payingWith(PAYER).signedBy(PAYER).hasPrecheck(expectedPrecheck);
    }

    private static void hbarWithoutAccount(final HapiSpec spec, final CryptoTransferTransactionBody.Builder b) {
        b.setTransfers(TransferList.newBuilder()
                .addAccountAmounts(aa(spec, PAYER, -5))
                .addAccountAmounts(AccountAmount.newBuilder().setAmount(+5)));
    }

    private static void tokenWithoutAccount(final HapiSpec spec, final CryptoTransferTransactionBody.Builder b) {
        b.addTokenTransfers(TokenTransferList.newBuilder()
                .setToken(spec.registry().getTokenID(FT))
                .addTransfers(aa(spec, PAYER, -5))
                .addTransfers(AccountAmount.newBuilder().setAmount(+5)));
    }

    private static void nftWithoutSender(final HapiSpec spec, final CryptoTransferTransactionBody.Builder b) {
        b.addTokenTransfers(TokenTransferList.newBuilder()
                .setToken(spec.registry().getTokenID(NFT))
                .addNftTransfers(NftTransfer.newBuilder()
                        .setReceiverAccountID(id(spec, RECEIVER))
                        .setSerialNumber(1L)));
    }

    private static void nftWithoutReceiver(final HapiSpec spec, final CryptoTransferTransactionBody.Builder b) {
        b.addTokenTransfers(TokenTransferList.newBuilder()
                .setToken(spec.registry().getTokenID(NFT))
                .addNftTransfers(NftTransfer.newBuilder()
                        .setSenderAccountID(id(spec, PAYER))
                        .setSerialNumber(1L)));
    }

    private static void tokenWithoutTokenId(final HapiSpec spec, final CryptoTransferTransactionBody.Builder b) {
        b.addTokenTransfers(
                TokenTransferList.newBuilder().addTransfers(aa(spec, PAYER, -5)).addTransfers(aa(spec, RECEIVER, +5)));
    }

    private static AccountAmount aa(final HapiSpec spec, final String account, final long amount) {
        return AccountAmount.newBuilder()
                .setAccountID(id(spec, account))
                .setAmount(amount)
                .build();
    }

    private static AccountID id(final HapiSpec spec, final String account) {
        return spec.registry().getAccountID(account);
    }
}
