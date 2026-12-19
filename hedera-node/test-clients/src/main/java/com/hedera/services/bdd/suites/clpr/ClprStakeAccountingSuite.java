// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.clpr;

import static com.hedera.services.bdd.junit.ContextRequirement.PROPERTY_OVERRIDES;
import static com.hedera.services.bdd.junit.TestTags.CLPR;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.assertions.AccountDetailsAsserts.accountDetailsWith;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getAccountDetails;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprCreateChannel;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprCreateConnector;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprDeleteConnector;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprSubmitBundle;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprUpdateLedgerConfiguration;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.clpr.HapiClprUpdateLedgerConfiguration.defaultThrottles;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.blockingOrder;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.overriding;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.sourcingContextual;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.clpr.ClprTestProofs.toBundleProofBytes;
import static com.hedera.services.bdd.suites.clpr.ClprTestProofs.toConfigProofBytes;
import static com.hedera.services.bdd.suites.interledger.ClprTestHelpers.CLPR_SERVICE_ADDRESS_20;

import com.google.protobuf.ByteString;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.services.bdd.junit.LeakyHapiTest;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprLedgerConfiguration;
import com.hederahashgraph.api.proto.java.ClprMessage;
import com.hederahashgraph.api.proto.java.ClprMessagePayload;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.stream.Stream;
import org.hiero.base.crypto.Ed25519;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * End-to-end accounting for the CLPR staking account: every connector's locked stake is backed by hbar in the
 * pool, a slash moves exactly the penalty out of it, and a connector owner always gets the remainder back.
 *
 * <p>Each spec points {@code clpr.stakingAccount} at a fresh account, so the pool holds only this test's stake,
 * and pays each connector's stake out to a fresh recipient created with a zero balance. The recipient's closing
 * balance is therefore exactly what the pool returned for that connector, with no fees mixed in.
 */
@Tag(CLPR)
public class ClprStakeAccountingSuite {

    private static final String VERIFIER_CONTRACT = "ClprPassThroughVerifier";
    // Deployed with a zero balance, so it cannot pay the worst-case charge for a DATA message and its
    // connector is slashed instead.
    private static final String CONNECTOR_CONTRACT = "PassThroughAuth";
    private static final String POOL = "clprStakingPool";
    private static final String OWNER_A = "ownerA";
    private static final String OWNER_B = "ownerB";
    private static final String RECIPIENT_A = "stakeRecipientA";
    private static final String RECIPIENT_B = "stakeRecipientB";
    private static final String RELAYER = "relayer";
    private static final byte[] ZERO_HASH = new byte[32];
    private static final long STAKE = 100_000_000L;
    // clpr.slashBasePenalty default; with the default clpr.slashMultiplier of 2 the penalties escalate 10M, 20M, ...
    private static final long BASE_PENALTY = 10_000_000L;

    @LeakyHapiTest(
            requirement = PROPERTY_OVERRIDES,
            overrides = {"clpr.enabled", "clpr.stakingAccount"})
    @DisplayName("An underfunded DATA message slashes its connector by exactly the base penalty")
    final Stream<DynamicTest> underfundedDataMessageSlashesExactlyTheBasePenalty() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    final var a = new Connector(crypto.seed(), crypto.connectorSalt(), crypto.connectorId());
                    final var channelId = crypto.channelId();
                    return blockingOrder(
                            setUpClpr(),
                            cryptoCreate(RECIPIENT_A).balance(0L),
                            createChannel(crypto),
                            createConnector(channelId, a, OWNER_A),
                            // One underfunded DATA message: the connector contract cannot pay, so it is slashed.
                            submitDataMessages(channelId, a, 1),
                            deleteConnector(channelId, a, OWNER_A, RECIPIENT_A),
                            // The recipient's whole balance is the returned stake: the deposit less one penalty.
                            accountHolds(RECIPIENT_A, STAKE - BASE_PENALTY),
                            accountHolds(POOL, 0L));
                }));
    }

    @LeakyHapiTest(
            requirement = PROPERTY_OVERRIDES,
            overrides = {"clpr.enabled", "clpr.stakingAccount"})
    @DisplayName("The staking pool returns every connector's stake, including after another is slashed")
    final Stream<DynamicTest> stakingPoolReturnsEveryConnectorsStake() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    final var a = new Connector(crypto.seed(), crypto.connectorSalt(), crypto.connectorId());
                    final var b = Connector.random();
                    final var channelId = crypto.channelId();
                    return blockingOrder(
                            setUpClpr(),
                            cryptoCreate(OWNER_B).balance(ONE_HUNDRED_HBARS),
                            cryptoCreate(RECIPIENT_A).balance(0L),
                            cryptoCreate(RECIPIENT_B).balance(0L),
                            createChannel(crypto),
                            createConnector(channelId, a, OWNER_A),
                            createConnector(channelId, b, OWNER_B),
                            accountHolds(POOL, 2 * STAKE),
                            // Two underfunded DATA messages slash A twice: 10M, then 10M * 2.
                            submitDataMessages(channelId, a, 2),
                            // A's owner gets the remainder of A's stake back.
                            deleteConnector(channelId, a, OWNER_A, RECIPIENT_A),
                            accountHolds(RECIPIENT_A, STAKE - BASE_PENALTY - 2 * BASE_PENALTY),
                            // B was never slashed, so the pool still owes B its whole deposit and can pay it.
                            accountHolds(POOL, STAKE),
                            deleteConnector(channelId, b, OWNER_B, RECIPIENT_B),
                            accountHolds(RECIPIENT_B, STAKE),
                            accountHolds(POOL, 0L));
                }));
    }

    /** Enables CLPR, points the staking account at a fresh pool, and creates the accounts every spec needs. */
    private static SpecOperation setUpClpr() {
        return blockingOrder(
                overriding("clpr.enabled", "true"),
                cryptoCreate(POOL).balance(0L),
                cryptoCreate(OWNER_A).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(RELAYER).balance(ONE_HUNDRED_HBARS),
                sourcingContextual(spec -> overriding(
                        "clpr.stakingAccount",
                        String.valueOf(spec.registry().getAccountID(POOL).getAccountNum()))),
                uploadInitCode(CONNECTOR_CONTRACT),
                contractCreate(CONNECTOR_CONTRACT).balance(0L));
    }

    private static SpecOperation createChannel(final ClprChannelCrypto crypto) {
        return blockingOrder(
                clprUpdateLedgerConfiguration()
                        .configuration(defaultLedgerConfig())
                        .payingWith(GENESIS),
                clprCreateChannel()
                        .channelId(crypto.channelId())
                        .salt(crypto.salt())
                        .peerVerifier(crypto.peerVerifier())
                        .verifierContract(VERIFIER_CONTRACT)
                        .configProofBytes(toConfigProofBytes(defaultLedgerConfig()))
                        .payingWith(GENESIS));
    }

    private static SpecOperation createConnector(final byte[] channelId, final Connector c, final String owner) {
        return clprCreateConnector()
                .connectorId(c.id())
                .ed25519Identity(c.seed())
                .salt(c.salt())
                .channelId(channelId)
                .connectorContract(CONNECTOR_CONTRACT)
                .adminKeyName(owner)
                .lockedStake(STAKE)
                .payingWith(owner);
    }

    private static SpecOperation submitDataMessages(final byte[] channelId, final Connector c, final int count) {
        return clprSubmitBundle()
                .channelId(channelId)
                .bundlePayload(toBundleProofBytes(
                        ClprChannelStatus.ACTIVE, 0L, 0L, ZERO_HASH, Collections.nCopies(count, dataMessageFor(c))))
                .endpointNodeId(0L)
                .payingWith(RELAYER);
    }

    private static SpecOperation deleteConnector(
            final byte[] channelId, final Connector c, final String owner, final String recipient) {
        return clprDeleteConnector()
                .channelId(channelId)
                .connectorId(c.id())
                .adminKey(owner)
                .stakeRecipient(recipient)
                .payingWith(GENESIS);
    }

    /** Asserts an account holds exactly the given balance. */
    private static SpecOperation accountHolds(final String account, final long tinybars) {
        return getAccountDetails(account)
                .payingWith(GENESIS)
                .has(accountDetailsWith().balance(tinybars));
    }

    private static ClprMessagePayload dataMessageFor(final Connector c) {
        return ClprMessagePayload.newBuilder()
                .setMessage(ClprMessage.newBuilder()
                        .setConnectorId(ByteString.copyFrom(c.id()))
                        .setTargetApplication(ByteString.copyFrom(new byte[20]))
                        .setSender(ByteString.copyFrom(new byte[20]))
                        .setMessageData(ByteString.copyFrom(new byte[] {1}))
                        .build())
                .build();
    }

    private static ClprLedgerConfiguration defaultLedgerConfig() {
        return ClprLedgerConfiguration.newBuilder()
                .setChainId("hiero:testing")
                .setServiceAddress(ByteString.copyFrom(CLPR_SERVICE_ADDRESS_20))
                .setThrottles(defaultThrottles())
                .build();
    }

    /** connectorId = keccak256(ed25519PublicKey || salt), as {@link ClprChannelCrypto} derives it. */
    private record Connector(byte[] seed, byte[] salt, byte[] id) {
        static Connector random() {
            final var rng = new SecureRandom();
            final byte[] seed = new byte[Ed25519.SEED_BYTES];
            rng.nextBytes(seed);
            final byte[] publicKey = new byte[Ed25519.PUBLIC_KEY_BYTES];
            final byte[] secretKey = new byte[Ed25519.SECRET_KEY_BYTES];
            Ed25519.newKeypair(publicKey, secretKey, seed);
            final byte[] salt = new byte[32];
            rng.nextBytes(salt);
            final byte[] concat = new byte[publicKey.length + salt.length];
            System.arraycopy(publicKey, 0, concat, 0, publicKey.length);
            System.arraycopy(salt, 0, concat, publicKey.length, salt.length);
            return new Connector(seed, salt, MiscCryptoUtils.keccak256DigestOf(concat));
        }
    }
}
