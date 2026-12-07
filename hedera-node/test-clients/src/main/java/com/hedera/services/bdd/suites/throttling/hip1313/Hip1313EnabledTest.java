// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.throttling.hip1313;

import static com.hedera.services.bdd.junit.ContextRequirement.THROTTLE_OVERRIDES;
import static com.hedera.services.bdd.junit.TestTags.SIMPLE_FEES;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.keys.TrieSigMapGenerator.uniqueWithFullPrefixesFor;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getAutoCreatedAccountBalance;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getTxnRecord;
import static com.hedera.services.bdd.spec.transactions.TxnUtils.accountAllowanceHook;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.accountEvmHookStore;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.atomicBatch;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.createTopic;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoUpdate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.fileAppend;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.fileCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.scheduleCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAirdrop;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenClaimAirdrop;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.token.HapiTokenClaimAirdrop.pendingAirdrop;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingHbar;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.createHollow;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.overridingThrottles;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.validateChargedUsdWithChild;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withOpContext;
import static com.hedera.services.bdd.spec.utilops.streams.assertions.VisibleItemsAssertion.ALL_TX_IDS;
import static com.hedera.services.bdd.suites.HapiSuite.CIVILIAN_PAYER;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_MILLION_HBARS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.BUSY;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INNER_TRANSACTION_FAILED;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INSUFFICIENT_TX_FEE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.OK;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.REVERTED_SUCCESS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.TOKEN_HAS_NO_SUPPLY_KEY;
import static org.hiero.hapi.fees.HighVolumePricingCalculator.interpolatePiecewiseLinear;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.ByteString;
import com.hedera.node.app.hapi.utils.forensics.RecordStreamEntry;
import com.hedera.node.app.service.file.impl.schemas.V0490FileSchema;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.LeakyHapiTest;
import com.hedera.services.bdd.junit.OrderedInIsolation;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.queries.meta.HapiGetTxnRecord;
import com.hedera.services.bdd.spec.transactions.token.TokenMovement;
import com.hedera.services.bdd.spec.utilops.streams.assertions.VisibleItemsValidator;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.hiero.hapi.support.fees.FeeSchedule;
import org.hiero.hapi.support.fees.PiecewiseLinearCurve;
import org.hiero.hapi.support.fees.PiecewiseLinearPoint;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

@Tag(SIMPLE_FEES)
@HapiTestLifecycle
@OrderedInIsolation
public class Hip1313EnabledTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final double CRYPTO_CREATE_BASE_FEE = 0.05;
    static final int CRYPTO_CREATE_HV_TPS = 800;
    static final int LINEAR_CRYPTO_CREATE_MAX_MULTIPLIER = 200_000;
    public static final NavigableMap<Integer, Long> CRYPTO_TOPIC_CREATE_MULTIPLIER_MAP = new TreeMap<>(Map.ofEntries(
            Map.entry(2, 4000L),
            Map.entry(3, 8000L),
            Map.entry(5, 10000L),
            Map.entry(7, 15000L),
            Map.entry(10, 20000L),
            Map.entry(15, 30000L),
            Map.entry(20, 40000L),
            Map.entry(50, 60000L),
            Map.entry(100, 80000L),
            Map.entry(200, 100000L),
            Map.entry(500, 150000L),
            Map.entry(1000, 200000L),
            Map.entry(10000, 200000L)));

    private static final double MULTIPLIER_TOLERANCE = 0.05;
    static final long ONE_X_MULTIPLIER = 1000L;
    private static final long FOUR_X_MULTIPLIER = 4000L;
    private static final String HOOK_CONTRACT = "StorageAccessHook";
    private static final String HOOK_OWNER = "hip1313HookOwner";
    private static final long HOOK_ID = 1313L;
    // Each BUSY pair goes to one node, whose normal bucket admits one operation and then takes minutes to refill
    private static final String INGEST_NODE = "3";

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle testLifecycle) {
        testLifecycle.overrideInClass(
                Map.of("networkAdmin.highVolumeThrottlesEnabled", "true", "hooks.hooksEnabled", "true"));
        testLifecycle.doAdhoc(
                cryptoCreate(CIVILIAN_PAYER).balance(ONE_MILLION_HBARS),
                uploadInitCode(HOOK_CONTRACT),
                contractCreate(HOOK_CONTRACT).gas(5_000_000),
                cryptoCreate(HOOK_OWNER)
                        .balance(ONE_HUNDRED_HBARS)
                        .withHooks(accountAllowanceHook(HOOK_ID, HOOK_CONTRACT)));
    }

    @LeakyHapiTest(
            requirement = {THROTTLE_OVERRIDES},
            throttles = "testSystemFiles/hip1313-high-volume-total-throttle.json")
    final Stream<DynamicTest> totalHighVolumeThrottleAppliesAcrossDifferentFunctionalities() {
        return hapiTest(
                cryptoCreate("hvTotalCreate")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .hasPrecheck(OK)
                        .via("createAccount"),
                getTxnRecord("createAccount").logged(),
                createTopic("createAccount")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .hasPrecheck(BUSY));
    }

    @HapiTest
    final Stream<DynamicTest> cryptoTransferAutoCreationsUsesHighVolume() {
        return hapiTest(
                newKeyNamed("alias"),
                cryptoCreate("hvTotalCreate")
                        .payingWith(CIVILIAN_PAYER)
                        .hasPrecheck(OK)
                        .via("createAccount"),
                cryptoTransfer(TokenMovement.movingHbar(ONE_HBAR).between(CIVILIAN_PAYER, "alias"))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("autoCreation"),
                getTxnRecord("autoCreation")
                        .andAllChildRecords()
                        .exposingAllTo(records -> {
                            assertAnyRecordMatches(
                                    records,
                                    record -> record.getTransactionID().getNonce() > 0
                                            && record.getHighVolumePricingMultiplier() > ONE_X_MULTIPLIER);
                            assertNoRecordMatches(
                                    records,
                                    record -> record.getTransactionID().getNonce() == 0
                                            && record.getHighVolumePricingMultiplier() > ONE_X_MULTIPLIER);
                        })
                        .logged(),
                // Apply high volume multiplier for crypto create only
                validateChargedUsdWithChild("autoCreation", 0.0001 + (0.05 * 4), 0.01));
    }

    @HapiTest
    final Stream<DynamicTest> cryptoTransferAutoCreationWithoutHighVolumeUsesDefaultPricing() {
        return hapiTest(
                newKeyNamed("alias"),
                cryptoCreate("nonHvCreate").payingWith(CIVILIAN_PAYER).via("createAccount"),
                cryptoTransfer(TokenMovement.movingHbar(ONE_HBAR).between(CIVILIAN_PAYER, "alias"))
                        .payingWith(CIVILIAN_PAYER)
                        .via("autoCreationNoHv"),
                getTxnRecord("autoCreationNoHv")
                        .andAllChildRecords()
                        .exposingAllTo(records ->
                                assertNoRecordMatches(records, record -> record.getHighVolumePricingMultiplier() > 0L))
                        .logged());
    }

    @HapiTest
    final Stream<DynamicTest> airdropAutoCreationsUsesHighVolume() {
        return hapiTest(
                newKeyNamed("alias"),
                cryptoCreate("hvTotalCreate")
                        .payingWith(CIVILIAN_PAYER)
                        .hasPrecheck(OK)
                        .via("createAccount"),
                tokenCreate("token").treasury(CIVILIAN_PAYER).initialSupply(1000L),
                tokenAirdrop(TokenMovement.moving(10, "token").between(CIVILIAN_PAYER, "alias"))
                        .payingWith(CIVILIAN_PAYER)
                        .signedBy(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("autoCreation"),
                getAutoCreatedAccountBalance("alias").hasTokenBalance("token", 10),
                getTxnRecord("autoCreation")
                        .andAllChildRecords()
                        .exposingAllTo(records -> {
                            assertAnyRecordMatches(
                                    records, record -> record.getHighVolumePricingMultiplier() == FOUR_X_MULTIPLIER);
                            assertNoRecordMatches(
                                    records, record -> record.getHighVolumePricingMultiplier() > FOUR_X_MULTIPLIER);
                        })
                        .logged(),
                validateChargedUsdWithChild("autoCreation", (0.05 * 4) + (0.001 * 4) + (0.1 * 4), 0.01));
    }

    @HapiTest
    final Stream<DynamicTest> airdropAutoCreationWithoutHighVolumeUsesDefaultPricing() {
        return hapiTest(
                newKeyNamed("alias"),
                cryptoCreate("nonHvCreate")
                        .payingWith(CIVILIAN_PAYER)
                        .hasPrecheck(OK)
                        .via("createAccount"),
                tokenCreate("token").treasury(CIVILIAN_PAYER).initialSupply(1000L),
                tokenAirdrop(TokenMovement.moving(10, "token").between(CIVILIAN_PAYER, "alias"))
                        .payingWith(CIVILIAN_PAYER)
                        .signedBy(CIVILIAN_PAYER)
                        .via("airdropNoHv"),
                getTxnRecord("airdropNoHv")
                        .andAllChildRecords()
                        .exposingAllTo(records ->
                                assertNoRecordMatches(records, record -> record.getHighVolumePricingMultiplier() > 0L))
                        .logged());
    }

    @HapiTest
    final Stream<DynamicTest> claimAirdropHollowCompletionUsesHighVolume() {
        final var hollowReceiver = "hollowReceiver";
        return hapiTest(
                createHollow(1, i -> hollowReceiver),
                tokenCreate("token").treasury(CIVILIAN_PAYER).initialSupply(1000L),
                cryptoUpdate(hollowReceiver)
                        .sigMapPrefixes(uniqueWithFullPrefixesFor(hollowReceiver))
                        .maxAutomaticAssociations(0),
                tokenAirdrop(TokenMovement.moving(10, "token").between(CIVILIAN_PAYER, hollowReceiver))
                        .payingWith(CIVILIAN_PAYER)
                        .signedBy(CIVILIAN_PAYER)
                        .via("pendingAirdrop"),
                getAutoCreatedAccountBalance(hollowReceiver).hasTokenBalance("token", 0),
                tokenClaimAirdrop(pendingAirdrop(CIVILIAN_PAYER, hollowReceiver, "token"))
                        .payingWith(hollowReceiver)
                        .sigMapPrefixes(uniqueWithFullPrefixesFor(hollowReceiver))
                        .withHighVolume()
                        .via("claimAirdrop"),
                getAutoCreatedAccountBalance(hollowReceiver).hasTokenBalance("token", 10),
                getTxnRecord("claimAirdrop")
                        .andAllChildRecords()
                        .exposingAllTo(records -> assertAnyRecordMatches(
                                records, record -> record.getHighVolumePricingMultiplier() > ONE_X_MULTIPLIER))
                        .logged(),
                validateChargedUsdWithChild("claimAirdrop", 0.001 * 4, 0.01));
    }

    @HapiTest
    final Stream<DynamicTest> claimAirdropHollowCompletionWithoutHighVolumeUsesDefaultPricing() {
        final var hollowReceiver = "hollowReceiverNoHv";
        return hapiTest(
                createHollow(1, i -> hollowReceiver),
                tokenCreate("tokenNoHv").treasury(CIVILIAN_PAYER).initialSupply(1000L),
                cryptoUpdate(hollowReceiver)
                        .sigMapPrefixes(uniqueWithFullPrefixesFor(hollowReceiver))
                        .maxAutomaticAssociations(0),
                tokenAirdrop(TokenMovement.moving(10, "tokenNoHv").between(CIVILIAN_PAYER, hollowReceiver))
                        .payingWith(CIVILIAN_PAYER)
                        .signedBy(CIVILIAN_PAYER)
                        .via("pendingAirdropNoHv"),
                getAutoCreatedAccountBalance(hollowReceiver).hasTokenBalance("tokenNoHv", 0),
                tokenClaimAirdrop(pendingAirdrop(CIVILIAN_PAYER, hollowReceiver, "tokenNoHv"))
                        .payingWith(hollowReceiver)
                        .sigMapPrefixes(uniqueWithFullPrefixesFor(hollowReceiver))
                        .via("claimAirdropNoHv"),
                getAutoCreatedAccountBalance(hollowReceiver).hasTokenBalance("tokenNoHv", 10),
                getTxnRecord("claimAirdropNoHv")
                        .andAllChildRecords()
                        .exposingAllTo(records ->
                                assertNoRecordMatches(records, record -> record.getHighVolumePricingMultiplier() > 0L))
                        .logged());
    }

    @HapiTest
    final Stream<DynamicTest> highVolumeFlagOnUnsupportedTxnIsIgnored() {
        return hapiTest(
                cryptoUpdate(CIVILIAN_PAYER)
                        .memo("hip-1313-ignore")
                        .withHighVolume()
                        .via("highVolumeUpdate"),
                getTxnRecord("highVolumeUpdate")
                        .andAllChildRecords()
                        .exposingAllTo(records ->
                                assertNoRecordMatches(records, record -> record.getHighVolumePricingMultiplier() > 0L))
                        .logged());
    }

    @HapiTest
    final Stream<DynamicTest> highVolumeFlagIsIgnoredForFileAppendScheduleCreateAndHookStore() {
        final var plainAppendFee = new AtomicLong();
        final var flaggedAppendFee = new AtomicLong();
        final var plainScheduleFee = new AtomicLong();
        final var flaggedScheduleFee = new AtomicLong();
        final var plainHookStoreFee = new AtomicLong();
        final var flaggedHookStoreFee = new AtomicLong();
        return hapiTest(
                cryptoCreate("unsignedSender").balance(ONE_HBAR),
                fileCreate("appendTarget").contents("0").payingWith(CIVILIAN_PAYER),
                fileAppend("appendTarget")
                        .content("1")
                        .payingWith(CIVILIAN_PAYER)
                        .via("plainAppend"),
                fileAppend("appendTarget")
                        .content("2")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("flaggedAppend"),
                // The sender never signs, so neither schedule executes; the two creates differ only in their memo
                scheduleCreate("plainSchedule", cryptoTransfer(movingHbar(1).between("unsignedSender", CIVILIAN_PAYER)))
                        .withEntityMemo("hv-ignored-1")
                        .payingWith(CIVILIAN_PAYER)
                        .via("plainSchedule"),
                scheduleCreate(
                                "flaggedSchedule",
                                cryptoTransfer(movingHbar(1).between("unsignedSender", CIVILIAN_PAYER)))
                        .withEntityMemo("hv-ignored-2")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("flaggedSchedule"),
                // Both store one new slot under a key of the same length
                accountEvmHookStore(HOOK_OWNER, HOOK_ID)
                        .putSlot(Bytes.wrap("plain"), Bytes.wrap("value"))
                        .payingWith(HOOK_OWNER)
                        .signedBy(HOOK_OWNER)
                        .via("plainHookStore"),
                accountEvmHookStore(HOOK_OWNER, HOOK_ID)
                        .putSlot(Bytes.wrap("flags"), Bytes.wrap("value"))
                        .payingWith(HOOK_OWNER)
                        .signedBy(HOOK_OWNER)
                        .withHighVolume()
                        .via("flaggedHookStore"),
                feeWithoutHighVolumePricing("plainAppend", plainAppendFee),
                feeWithoutHighVolumePricing("flaggedAppend", flaggedAppendFee),
                feeWithoutHighVolumePricing("plainSchedule", plainScheduleFee),
                feeWithoutHighVolumePricing("flaggedSchedule", flaggedScheduleFee),
                feeWithoutHighVolumePricing("plainHookStore", plainHookStoreFee),
                feeWithoutHighVolumePricing("flaggedHookStore", flaggedHookStoreFee),
                withOpContext((spec, opLog) -> {
                    assertEquals(plainAppendFee.get(), flaggedAppendFee.get(), "flagged FileAppend fee");
                    assertEquals(plainScheduleFee.get(), flaggedScheduleFee.get(), "flagged ScheduleCreate fee");
                    assertEquals(plainHookStoreFee.get(), flaggedHookStoreFee.get(), "flagged HookStore fee");
                }));
    }

    private static HapiGetTxnRecord feeWithoutHighVolumePricing(
            @NonNull final String txnName, @NonNull final AtomicLong fee) {
        return getTxnRecord(txnName).exposingTo(txnRecord -> {
            assertEquals(0L, txnRecord.getHighVolumePricingMultiplier(), txnName + " high-volume multiplier");
            fee.set(txnRecord.getTransactionFee());
        });
    }

    @LeakyHapiTest(
            requirement = {THROTTLE_OVERRIDES},
            throttles = "testSystemFiles/hip1313-slow-append-schedule-and-hook-store-with-hv-buckets.json")
    final Stream<DynamicTest> highVolumeFlagIsIgnoredForFileAppendScheduleCreateAndHookStoreWithHighVolumeBuckets() {
        return hapiTest(
                fileCreate("hvBucketsTarget").contents("0").payingWith(CIVILIAN_PAYER),
                fileAppend("hvBucketsTarget")
                        .content("1")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .deferStatusResolution()
                        .hasPrecheck(OK),
                // Each has room in its high-volume buckets, but its normal bucket's one operation is used up
                fileAppend("hvBucketsTarget")
                        .content("2")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .hasPrecheck(BUSY),
                scheduleCreate(
                                "hvBucketsSchedule1",
                                cryptoTransfer(movingHbar(1).between(CIVILIAN_PAYER, GENESIS)))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .deferStatusResolution()
                        .hasPrecheck(OK),
                scheduleCreate(
                                "hvBucketsSchedule2",
                                cryptoTransfer(movingHbar(2).between(CIVILIAN_PAYER, GENESIS)))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .hasPrecheck(BUSY),
                accountEvmHookStore(HOOK_OWNER, HOOK_ID)
                        .putSlot(Bytes.wrap("hvBuckets1"), Bytes.wrap("value"))
                        .payingWith(HOOK_OWNER)
                        .signedBy(HOOK_OWNER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .deferStatusResolution()
                        .hasPrecheck(OK),
                accountEvmHookStore(HOOK_OWNER, HOOK_ID)
                        .putSlot(Bytes.wrap("hvBuckets2"), Bytes.wrap("value"))
                        .payingWith(HOOK_OWNER)
                        .signedBy(HOOK_OWNER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .hasPrecheck(BUSY));
    }

    @HapiTest
    final Stream<DynamicTest> cryptoTransferWithoutAutoCreationDoesNotApplyHighVolumePricing() {
        return hapiTest(
                cryptoCreate("existingReceiver").balance(ONE_HBAR),
                cryptoTransfer(TokenMovement.movingHbar(ONE_HBAR).between(CIVILIAN_PAYER, "existingReceiver"))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("plainTransfer"),
                getTxnRecord("plainTransfer")
                        .andAllChildRecords()
                        .exposingAllTo(records -> {
                            assertNoRecordMatches(records, record -> record.getHighVolumePricingMultiplier() > 0L);
                            assertNoRecordMatches(
                                    records, record -> record.getHighVolumePricingMultiplier() > ONE_X_MULTIPLIER);
                        })
                        .logged(),
                validateChargedUsdWithChild("plainTransfer", 0.0001, 0.01));
    }

    @LeakyHapiTest(
            requirement = {THROTTLE_OVERRIDES},
            throttles = "testSystemFiles/hip1313-no-hv-one-tps-create.json")
    final Stream<DynamicTest> highVolumeTxnFallsBackToNormalThrottleWhenNoHighVolumeBucketExists() {
        return hapiTest(
                overridingThrottles("testSystemFiles/hip1313-no-hv-one-tps-create.json"),
                cryptoCreate("fallbackThrottleA")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .deferStatusResolution()
                        .hasPrecheck(OK),
                cryptoCreate("fallbackThrottleB")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .hasPrecheck(BUSY));
    }

    @LeakyHapiTest(
            requirement = {THROTTLE_OVERRIDES},
            throttles = "testSystemFiles/hip1313-slow-transfer-hv-create.json")
    final Stream<DynamicTest> highVolumeAutoCreatingTransferStillUsesNormalTransferCapacity() {
        return hapiTest(
                newKeyNamed("firstHvAlias"),
                newKeyNamed("secondHvAlias"),
                cryptoTransfer(movingHbar(ONE_HBAR).between(CIVILIAN_PAYER, "firstHvAlias"))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .deferStatusResolution()
                        .hasPrecheck(OK),
                // The high-volume CryptoCreate bucket has room, but the one normal transfer operation is used up
                cryptoTransfer(movingHbar(ONE_HBAR).between(CIVILIAN_PAYER, "secondHvAlias"))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .setNode(INGEST_NODE)
                        .hasPrecheck(BUSY));
    }

    @HapiTest
    final Stream<DynamicTest> onlyCryptoCreateChildHasHigherFeesWhileTransferStaysBaseFee() {
        return hapiTest(
                newKeyNamed("aliasFee"),
                cryptoTransfer(movingHbar(ONE_HBAR).between(CIVILIAN_PAYER, "aliasFee"))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("feeSplitTransfer"),
                getTxnRecord("feeSplitTransfer")
                        .andAllChildRecords()
                        .exposingAllTo(Hip1313EnabledTest::assertOnlyChildHasBoostedHighVolumeMultiplier),
                validateChargedUsdWithChild("feeSplitTransfer", 0.0001 + (0.05 * 4), 0.01));
    }

    @HapiTest
    final Stream<DynamicTest> hvCryptoTransferAutoCreationExceedingMaxFeeFailsAtIngest() {
        return hapiTest(
                newKeyNamed("autoCreateAlias"),
                cryptoTransfer(movingHbar(ONE_HBAR).between(CIVILIAN_PAYER, "autoCreateAlias"))
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .fee(1L)
                        .hasPrecheck(INSUFFICIENT_TX_FEE));
    }

    @LeakyHapiTest(
            requirement = {THROTTLE_OVERRIDES},
            throttles = "testSystemFiles/hip1313-no-hv-one-tps-create.json")
    final Stream<DynamicTest> hvCryptoCreateWithMaxFeeTooLowDoesNotBypassThrottleAndCongestion() {
        return hapiTest(
                overridingThrottles("testSystemFiles/hip1313-no-hv-one-tps-create.json"),
                cryptoCreate("congestionFiller1")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .fee(1L)
                        .hasPrecheck(INSUFFICIENT_TX_FEE),
                cryptoCreate("congestionFiller2")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .hasPrecheck(OK),
                cryptoCreate("congestionFiller3")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .hasPrecheck(BUSY),
                cryptoCreate("congestionFiller4")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .fee(1L)
                        .hasPrecheck(BUSY));
    }

    @HapiTest
    final Stream<DynamicTest> twoIdenticalHvCreatesUnderSameConditionsGetSameMultiplier() {
        final var firstMultiplier = new AtomicLong(-1L);
        final var secondMultiplier = new AtomicLong(-1L);
        return hapiTest(
                cryptoCreate("hvCreateFirst")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("hvFirstTxn"),
                getTxnRecord("hvFirstTxn")
                        .exposingTo(record -> firstMultiplier.set(record.getHighVolumePricingMultiplier())),
                cryptoCreate("hvCreateSecond")
                        .payingWith(CIVILIAN_PAYER)
                        .withHighVolume()
                        .via("hvSecondTxn"),
                getTxnRecord("hvSecondTxn")
                        .exposingTo(record -> secondMultiplier.set(record.getHighVolumePricingMultiplier())),
                withOpContext((spec, opLog) -> assertEquals(
                        firstMultiplier.get(),
                        secondMultiplier.get(),
                        "Both HV creates under identical low-utilization conditions should have the same multiplier,"
                                + " but first=" + firstMultiplier.get()
                                + " and second=" + secondMultiplier.get())));
    }

    @HapiTest
    final Stream<DynamicTest> batchFailsWhenHvInnerTxnFails() {
        final var hvInnerPayer = "hvInnerPayer";
        final var hvInnerTxId = "hvInnerTxId";
        final var standardInnerPayer = "standardInnerPayer";
        final var standardInnerTxId = "standardInnerTxId";
        final var batchOperator = "hvFailBatchOperator";
        return hapiTest(
                cryptoCreate(batchOperator).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(hvInnerPayer).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(standardInnerPayer).balance(ONE_HUNDRED_HBARS),
                tokenCreate("noSupplyToken").treasury(hvInnerPayer).initialSupply(0L),
                atomicBatch(
                                cryptoCreate("testAcc")
                                        .payingWith(standardInnerPayer)
                                        .signedBy(standardInnerPayer)
                                        .via(standardInnerTxId)
                                        .batchKey(batchOperator)
                                        .hasKnownStatus(REVERTED_SUCCESS),
                                mintToken("noSupplyToken", 1L)
                                        .payingWith(hvInnerPayer)
                                        .signedBy(hvInnerPayer)
                                        .via(hvInnerTxId)
                                        .withHighVolume()
                                        .batchKey(batchOperator)
                                        .hasKnownStatus(TOKEN_HAS_NO_SUPPLY_KEY))
                        .payingWith(batchOperator)
                        .signedByPayerAnd(batchOperator)
                        .hasKnownStatus(INNER_TRANSACTION_FAILED),

                // Verify/Double check high volume and standard txns were in fact submitted & processed as so
                getTxnRecord(standardInnerTxId)
                        .andAllChildRecords()
                        .exposingAllTo(records -> {
                            assertNoRecordMatches(
                                    records, record -> record.getHighVolumePricingMultiplier() >= ONE_X_MULTIPLIER);
                        })
                        .logged(),
                getTxnRecord(hvInnerTxId)
                        .andAllChildRecords()
                        .exposingAllTo(records -> {
                            assertAnyRecordMatches(
                                    records, record -> record.getHighVolumePricingMultiplier() >= ONE_X_MULTIPLIER);
                        })
                        .logged());
    }

    @HapiTest
    final Stream<DynamicTest> batchFailsWhenStdInnerTxnFails() {
        final var hvInnerPayer = "hvInnerPayer";
        final var hvInnerTxId = "hvInnerTxId";
        final var standardInnerPayer = "standardInnerPayer";
        final var standardInnerTxId = "standardInnerTxId";
        final var batchOperator = "hvFailBatchOperator";
        return hapiTest(
                cryptoCreate(batchOperator).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(hvInnerPayer).balance(ONE_HUNDRED_HBARS),
                cryptoCreate(standardInnerPayer).balance(ONE_HUNDRED_HBARS),
                tokenCreate("noSupplyToken").treasury(hvInnerPayer).initialSupply(0L),
                atomicBatch(
                                cryptoCreate("testAcc")
                                        .payingWith(hvInnerPayer)
                                        .signedBy(hvInnerPayer)
                                        .via(hvInnerTxId)
                                        .withHighVolume()
                                        .batchKey(batchOperator)
                                        .hasKnownStatus(REVERTED_SUCCESS),
                                mintToken("noSupplyToken", 1L)
                                        .payingWith(standardInnerPayer)
                                        .signedBy(standardInnerPayer)
                                        .via(standardInnerTxId)
                                        .batchKey(batchOperator)
                                        .hasKnownStatus(TOKEN_HAS_NO_SUPPLY_KEY))
                        .payingWith(batchOperator)
                        .signedByPayerAnd(batchOperator)
                        .hasKnownStatus(INNER_TRANSACTION_FAILED),

                // Verify/Double check high volume and standard txns were in fact submitted & processed as so
                getTxnRecord(standardInnerTxId).andAllChildRecords().exposingAllTo(records -> {
                    assertNoRecordMatches(
                            records, record -> record.getHighVolumePricingMultiplier() >= ONE_X_MULTIPLIER);
                }),
                getTxnRecord(hvInnerTxId).andAllChildRecords().exposingAllTo(records -> {
                    assertAnyRecordMatches(
                            records, record -> record.getHighVolumePricingMultiplier() >= ONE_X_MULTIPLIER);
                }));
    }

    private static void assertOnlyChildHasBoostedHighVolumeMultiplier(@NonNull final List<TransactionRecord> records) {
        assertNoRecordMatches(
                records,
                record -> record.getTransactionID().getNonce() == 0
                        && record.getHighVolumePricingMultiplier() > ONE_X_MULTIPLIER);
        assertAnyRecordMatches(
                records,
                record -> record.getTransactionID().getNonce() > 0
                        && record.getHighVolumePricingMultiplier() > ONE_X_MULTIPLIER);
    }

    public static long getInterpolatedMultiplier(
            final NavigableMap<Integer, Long> map, final int utilizationBasisPoints) {
        return interpolatePiecewiseLinear(asPiecewiseLinearCurve(map), utilizationBasisPoints);
    }

    private static PiecewiseLinearCurve asPiecewiseLinearCurve(final NavigableMap<Integer, Long> map) {
        final var points = map.entrySet().stream()
                .map(entry -> PiecewiseLinearPoint.newBuilder()
                        .utilizationBasisPoints(entry.getKey())
                        .multiplier(entry.getValue().intValue())
                        .build())
                .toList();
        return PiecewiseLinearCurve.newBuilder().points(points).build();
    }

    static void submitHighVolumeCryptoCreates(@NonNull final HapiSpec spec, final int numCreates) {
        for (int i = 0; i < numCreates; i++) {
            allRunFor(
                    spec,
                    cryptoCreate("hvTotalCreate" + i)
                            .payingWith(CIVILIAN_PAYER)
                            .deferStatusResolution()
                            .withHighVolume());
        }
    }

    static List<RecordStreamEntry> filteredHighVolumeEntries(
            @NonNull final AtomicReference<List<RecordStreamEntry>> highVolumeTxns,
            @NonNull final Predicate<RecordStreamEntry> additionalFilter) {
        return highVolumeTxns.get().stream()
                .filter(e -> e.body().getHighVolume())
                .filter(additionalFilter)
                // Expected multipliers are derived from utilization progression. For entries that can
                // share the same consensus timestamp, add txn-id tie-breakers for deterministic ordering.
                .sorted(Comparator.comparing(RecordStreamEntry::consensusTime)
                        .thenComparingLong(
                                e -> e.txnId().getTransactionValidStart().getSeconds())
                        .thenComparingInt(
                                e -> e.txnId().getTransactionValidStart().getNanos())
                        .thenComparingInt(e -> e.txnId().getNonce())
                        .thenComparingLong(e -> e.txnId().getAccountID().getAccountNum()))
                .toList();
    }

    static double observedMultiplier(@NonNull final HapiSpec spec, final long feeInTinybars, final double baseFeeUsd) {
        return spec.ratesProvider().toUsdWithActiveRates(feeInTinybars) / baseFeeUsd;
    }

    static void assertMultiplierAtLeast(final double observedMultiplier, @NonNull final String operation) {
        assertTrue(
                observedMultiplier >= 4,
                "Observed " + operation + " multiplier should be >= 4, but was " + observedMultiplier);
    }

    static void assertHighVolumeMultiplierSet(@NonNull final RecordStreamEntry entry, @NonNull final String operation) {
        final var multiplier = entry.txnRecord().getHighVolumePricingMultiplier();
        assertTrue(
                multiplier >= FOUR_X_MULTIPLIER,
                "Expected " + operation + " high-volume multiplier to be set (>4), but was " + multiplier);
    }

    static void assertAnyRecordMatches(
            @NonNull final List<TransactionRecord> records, @NonNull final Predicate<TransactionRecord> predicate) {
        final var conditionMatched = records.stream().anyMatch(predicate);
        assertTrue(conditionMatched);
    }

    static void assertNoRecordMatches(
            @NonNull final List<TransactionRecord> records, @NonNull final Predicate<TransactionRecord> predicate) {
        final var conditionMatched = records.stream().anyMatch(predicate);
        assertFalse(conditionMatched);
    }

    static void assertMultiplierMatchesExpectation(
            @NonNull final NavigableMap<Integer, Long> multiplierMap,
            final double observedMultiplier,
            final int utilizationBasisPointsBefore,
            final int utilizationBasisPointsAfter,
            @NonNull final String operation,
            final int numTxnsAllowed) {
        final var minBps = Math.max(0, Math.min(utilizationBasisPointsBefore, utilizationBasisPointsAfter) - 1);
        final var maxBps = Math.min(10_000, Math.max(utilizationBasisPointsBefore, utilizationBasisPointsAfter) + 1);
        final var acceptableMultipliers = IntStream.rangeClosed(minBps, maxBps)
                .mapToDouble(bps -> getInterpolatedMultiplier(multiplierMap, bps) / 1000.0)
                .distinct()
                .toArray();
        System.out.println("OBSERVED " + observedMultiplier + " EXPECTED: " + Arrays.toString(acceptableMultipliers)
                + " for " + operation
                + " BPS before: " + utilizationBasisPointsBefore
                + " BPS after: " + utilizationBasisPointsAfter);
        final var isAcceptable = IntStream.range(0, acceptableMultipliers.length)
                .anyMatch(i -> Math.abs(acceptableMultipliers[i] - observedMultiplier) <= MULTIPLIER_TOLERANCE);
        assertTrue(
                isAcceptable,
                "Given BPS before " + utilizationBasisPointsBefore + " and after " + utilizationBasisPointsAfter
                        + ", observed " + operation + " multiplier " + observedMultiplier
                        + " does not match acceptable multipliers "
                        + Arrays.toString(acceptableMultipliers) + " with " + numTxnsAllowed + " txns allowed");
    }

    static VisibleItemsValidator feeMultiplierValidator(final AtomicReference<List<RecordStreamEntry>> highVolumeTxns) {
        return (spec, records) -> {
            final var items = records.get(ALL_TX_IDS);
            highVolumeTxns.set(items.entries());
        };
    }

    static ByteString simpleFeesWithoutCryptoCreatePricingCurve() {
        try {
            final JsonNode root =
                    MAPPER.readTree(V0490FileSchema.loadResourceInPackage("genesis/simpleFeesSchedules.json"));
            final ObjectNode highVolumeRates = findCryptoCreateHighVolumeRates(root);
            highVolumeRates.remove("pricingCurve");
            final var pbjSimpleFees = FeeSchedule.JSON.parse(Bytes.wrap(MAPPER.writeValueAsBytes(root)));
            return ByteString.copyFrom(
                    FeeSchedule.PROTOBUF.toBytes(pbjSimpleFees).toByteArray());
        } catch (final Exception e) {
            throw new IllegalStateException(
                    "Unable to build simple fee schedule without CryptoCreate pricing curve", e);
        }
    }

    static ByteString simpleFeesWithOneXCryptoCreateHighVolumeRates() {
        try {
            final JsonNode root =
                    MAPPER.readTree(V0490FileSchema.loadResourceInPackage("genesis/simpleFeesSchedules.json"));
            final ObjectNode highVolumeRates = findCryptoCreateHighVolumeRates(root);
            highVolumeRates.put("maxMultiplier", 1000);
            highVolumeRates.remove("pricingCurve");
            final var pbjSimpleFees = FeeSchedule.JSON.parse(Bytes.wrap(MAPPER.writeValueAsBytes(root)));
            return ByteString.copyFrom(
                    FeeSchedule.PROTOBUF.toBytes(pbjSimpleFees).toByteArray());
        } catch (final Exception e) {
            throw new IllegalStateException("Unable to build simple fee schedule with 1x CryptoCreate multiplier", e);
        }
    }

    private static ObjectNode findCryptoCreateHighVolumeRates(@NonNull final JsonNode root) {
        for (final var service : root.path("services")) {
            for (final var scheduleEntry : service.path("schedule")) {
                if ("CryptoCreate".equals(scheduleEntry.path("name").asText())) {
                    final var highVolumeRates = scheduleEntry.get("highVolumeRates");
                    if (highVolumeRates instanceof ObjectNode objectNode) {
                        return objectNode;
                    }
                    throw new IllegalStateException("CryptoCreate schedule entry is missing highVolumeRates");
                }
            }
        }
        throw new IllegalStateException("Could not find CryptoCreate entry in simple fee schedule");
    }
}
