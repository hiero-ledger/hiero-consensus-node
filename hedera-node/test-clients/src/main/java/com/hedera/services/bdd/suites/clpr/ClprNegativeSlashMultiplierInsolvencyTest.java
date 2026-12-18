// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.clpr;

import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CONNECTORS_STATE_ID;
import static com.hedera.services.bdd.junit.ContextRequirement.PROPERTY_OVERRIDES;
import static com.hedera.services.bdd.junit.EmbeddedReason.NEEDS_STATE_ACCESS;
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
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.blockingOrder;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.overriding;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.sourcingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withOpContext;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.clpr.ClprTestProofs.toBundleProofBytes;
import static com.hedera.services.bdd.suites.clpr.ClprTestProofs.toConfigProofBytes;
import static com.hedera.services.bdd.suites.interledger.ClprTestHelpers.CLPR_SERVICE_ADDRESS_20;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import com.hedera.hapi.node.state.clpr.ClprConnector;
import com.hedera.hapi.node.state.clpr.ClprConnectorKey;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.LeakyEmbeddedHapiTest;
import com.hedera.services.bdd.spec.HapiSpec;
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
 * Regression test for the staking-pool insolvency reported as hedera-security-issues#7170.
 *
 * <p>{@code ClprConfig} accepts any {@code int} for {@code clpr.slashMultiplier}.
 * {@code ClprSlashingUtils.computePenalty} multiplies the base penalty by it once per prior slash, so with
 * {@code -2} every second penalty is negative; {@code applySlash} then sets
 * {@code lockedStake = lockedStake - penalty}, <em>raising</em> it, while {@code reimburseEndpoint} skips
 * non-positive amounts, so nothing enters the staking account to back the increase. The recorded stake then
 * exceeds the pool's balance, the inflated connector can withdraw more than it deposited, and another
 * connector's {@code ClprDeleteConnector} fails with {@code FAIL_INVALID}.
 *
 * <p>Two owners each lock 100,000,000 tinybar in their own connector (A and B) on one channel, and four
 * underfunded messages slash A. This test asserts the invariants that must hold whatever the configured
 * multiplier is:
 *
 * <ul>
 *   <li>a slash never raises a connector's recorded {@code lockedStake};
 *   <li>the staking account's balance always covers the stake it records (solvency);
 *   <li>every connector owner can withdraw their own connector's stake.
 * </ul>
 *
 * <p>Before the fix, A's stake rose 100M → 90M → 110M → 70M → 150M while only 50M left the pool, A's owner
 * withdrew 150M for a 100M deposit, and B's delete failed with {@code FAIL_INVALID}.
 */
@Tag(CLPR)
public class ClprNegativeSlashMultiplierInsolvencyTest {

    private static final String VERIFIER_CONTRACT = "ClprPassThroughVerifier";
    private static final String CONNECTOR_CONTRACT = "PassThroughAuth";
    private static final String POOL = "clprStakingPool";
    private static final String OWNER_A = "ownerA";
    private static final String OWNER_B = "ownerB";
    private static final String RELAYER = "relayer";
    private static final byte[] ZERO_HASH = new byte[32];
    private static final long STAKE = 100_000_000L;

    @LeakyEmbeddedHapiTest(
            reason = NEEDS_STATE_ACCESS,
            requirement = PROPERTY_OVERRIDES,
            overrides = {"clpr.enabled", "clpr.stakingAccount", "clpr.slashMultiplier"})
    @DisplayName("A negative slashMultiplier never inflates a connector's stake or strands another connector's")
    final Stream<DynamicTest> negativeSlashMultiplierKeepsStakingPoolSolvent() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    final var a = new Connector(crypto.seed(), crypto.connectorSalt(), crypto.connectorId());
                    final var b = Connector.random();
                    final var channelId = crypto.channelId();
                    final var slashA = Collections.nCopies(4, dataMessageFor(a));
                    return blockingOrder(
                            overriding("clpr.enabled", "true"),
                            // A dedicated staking account so the pool holds only this test's stake.
                            cryptoCreate(POOL).balance(0L),
                            cryptoCreate(OWNER_A).balance(ONE_HUNDRED_HBARS),
                            cryptoCreate(OWNER_B).balance(ONE_HUNDRED_HBARS),
                            cryptoCreate(RELAYER).balance(ONE_HUNDRED_HBARS),
                            sourcingContextual(spec -> overriding(
                                    "clpr.stakingAccount",
                                    String.valueOf(
                                            spec.registry().getAccountID(POOL).getAccountNum()))),
                            overriding("clpr.slashMultiplier", "-2"),
                            clprUpdateLedgerConfiguration()
                                    .configuration(defaultLedgerConfig())
                                    .payingWith(GENESIS),
                            uploadInitCode(CONNECTOR_CONTRACT),
                            contractCreate(CONNECTOR_CONTRACT).balance(0L),
                            clprCreateChannel()
                                    .channelId(channelId)
                                    .salt(crypto.salt())
                                    .peerVerifier(crypto.peerVerifier())
                                    .verifierContract(VERIFIER_CONTRACT)
                                    .configProofBytes(toConfigProofBytes(defaultLedgerConfig()))
                                    .payingWith(GENESIS),
                            createConnector(channelId, a, OWNER_A),
                            createConnector(channelId, b, OWNER_B),
                            poolHolds(2 * STAKE),
                            // Four underfunded messages slash connector A.
                            clprSubmitBundle()
                                    .channelId(channelId)
                                    .bundlePayload(
                                            toBundleProofBytes(ClprChannelStatus.ACTIVE, 0L, 0L, ZERO_HASH, slashA))
                                    .endpointNodeId(0L)
                                    .payingWith(RELAYER),
                            withOpContext((spec, opLog) -> {
                                final var storedA = connector(spec, channelId, a);
                                final var storedB = connector(spec, channelId, b);
                                assertNotNull(storedA, "connector A should still exist");
                                assertNotNull(storedB, "connector B should still exist");
                                opLog.info(
                                        "after 4 slashes: A lockedStake={} slashCount={}",
                                        storedA.lockedStake(),
                                        storedA.slashCount());
                                // Slashing may only ever lower a connector's stake.
                                assertTrue(
                                        storedA.lockedStake() <= STAKE,
                                        "slashing raised A's lockedStake to " + storedA.lockedStake() + ", above its "
                                                + STAKE + " deposit");
                                assertEquals(STAKE, storedB.lockedStake(), "B's stake is untouched");
                            }),
                            // The pool must still hold every tinybar of stake it records.
                            poolBacksRecordedStake(channelId, a, b),
                            // A's owner withdraws exactly what A still records — never more than A deposited.
                            withOpContext((spec, opLog) -> {
                                final var recordedA =
                                        connector(spec, channelId, a).lockedStake();
                                allRunFor(
                                        spec,
                                        clprDeleteConnector()
                                                .channelId(channelId)
                                                .connectorId(a.id())
                                                .adminKey(OWNER_A)
                                                .stakeRecipient(OWNER_A)
                                                .payingWith(GENESIS));
                                assertNull(connector(spec, channelId, a), "connector A should be deleted");
                                opLog.info("A's owner withdrew {} for a {} deposit", recordedA, STAKE);
                            }),
                            poolBacksRecordedStake(channelId, b),
                            // B's owner can still withdraw B's own stake in full.
                            clprDeleteConnector()
                                    .channelId(channelId)
                                    .connectorId(b.id())
                                    .adminKey(OWNER_B)
                                    .stakeRecipient(OWNER_B)
                                    .payingWith(GENESIS),
                            doingContextual(
                                    spec -> assertNull(connector(spec, channelId, b), "connector B should be deleted")),
                            // Both owners have their stake back, so the pool is empty.
                            poolHolds(0L));
                }));
    }

    /** Asserts the CLPR staking account holds exactly the given balance. */
    private static SpecOperation poolHolds(final long tinybars) {
        return getAccountDetails(POOL)
                .payingWith(GENESIS)
                .has(accountDetailsWith().balance(tinybars));
    }

    /**
     * Asserts the CLPR staking account holds exactly the stake the given connectors still record, i.e. that
     * the pool can return every connector's stake. The pool is a fresh account used by this test alone, so
     * its whole balance is connector stake.
     */
    private static SpecOperation poolBacksRecordedStake(final byte[] channelId, final Connector... connectors) {
        return sourcingContextual(spec -> {
            long recordedStake = 0L;
            for (final var c : connectors) {
                final var stored = connector(spec, channelId, c);
                assertNotNull(stored, "connector should still exist");
                recordedStake += stored.lockedStake();
            }
            return poolHolds(recordedStake);
        });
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

    private static ClprConnector connector(final HapiSpec spec, final byte[] channelId, final Connector c) {
        return spec.embeddedStateOrThrow()
                .getReadableStates(ClprService.NAME)
                .<ClprConnectorKey, ClprConnector>get(CONNECTORS_STATE_ID)
                .get(new ClprConnectorKey(Bytes.wrap(channelId), Bytes.wrap(c.id())));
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
