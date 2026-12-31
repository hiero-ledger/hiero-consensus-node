// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.node.app.service.contract.impl.utils.ConversionUtils.headlongAddressOf;
import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.keys.SigMapGenerator.Nature.FULL_PREFIXES;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCallWithFunctionAbi;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.scheduleCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.crypto.HapiCryptoTransfer.tinyBarsFromTo;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.getEd25519PrivateKeyFromSpec;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.overriding;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.restoreDefault;
import static com.hedera.services.bdd.suites.HapiSuite.FUNDING;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.contract.Utils.FunctionType.FUNCTION;
import static com.hedera.services.bdd.suites.contract.Utils.asScheduleId;
import static com.hedera.services.bdd.suites.contract.Utils.getABIFor;
import static com.hedera.services.bdd.suites.contract.Utils.idAsHeadlongAddress;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.ENOUGH_GAS;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.masking;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.withOps;

import com.esaulpaugh.headlong.abi.Address;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.SignaturePair;
import com.hedera.node.app.hapi.utils.CommonPbjConverters;
import com.hedera.node.app.hapi.utils.SignatureGenerator;
import com.hedera.node.app.service.contract.impl.utils.SystemContractUtils;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.spec.keys.RepeatableKeyGenerator;
import com.hedera.services.bdd.spec.keys.TrieSigMapGenerator;
import com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.Mask;
import com.hederahashgraph.api.proto.java.ScheduleID;
import com.hederahashgraph.api.proto.java.TokenType;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Schedule Service (HSS) system contract functions, called
 * through the existing schedule test contracts. See {@link GasBaseline}.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HssGasBaselineTest {
    static final String HIP1215_CONTRACT = "HIP1215Contract";
    static final String HRC755_CONTRACT = "HRC755Contract";
    static final String HIP756_CONTRACT = "HIP756Contract";
    static final String GET_SCHEDULE_INFO_CONTRACT = "GetScheduleInfo";
    static final String SCHEDULE_NATIVE_FLAG = "contracts.systemContract.scheduleService.scheduleNative.enabled";
    static final String PAYER_KEY = "hssPayerKey";
    static final String AUTO_RENEW = "hssAutoRenew";
    static final String TREASURY = "hssTreasury";
    static final String SCHEDULE_CALL_FLAG = "contracts.systemContract.scheduleService.scheduleCall.enabled";
    static final String PAYER = "hssPayer";
    static final String SUPPLY_KEY = "hssSupplyKey";

    /** Expiry shifts (seconds from now), spaced so that no two schedules are identical. */
    private static final AtomicInteger EXPIRY_SHIFT = new AtomicInteger(300);
    // A call takes its shift when built and is handled within 60 s, so 257 s steps put each expiry after
    // the earlier ones; 0x101 keeps two non-zero bytes per shift, so baseline call data gas does not change
    private static final int EXPIRY_SHIFT_STEP = 0x101;

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        lifecycle.doAdhoc(
                overriding(SCHEDULE_CALL_FLAG, "true"),
                overriding(SCHEDULE_NATIVE_FLAG, "true"),
                uploadInitCode(HIP1215_CONTRACT),
                contractCreate(HIP1215_CONTRACT).gas(4_000_000L),
                uploadInitCode(HRC755_CONTRACT),
                contractCreate(HRC755_CONTRACT),
                uploadInitCode(HIP756_CONTRACT),
                contractCreate(HIP756_CONTRACT).gas(4_000_000L),
                uploadInitCode(GET_SCHEDULE_INFO_CONTRACT),
                contractCreate(GET_SCHEDULE_INFO_CONTRACT).gas(5_000_000L));
    }

    @AfterAll
    static void afterAll(@NonNull final TestLifecycle lifecycle) {
        lifecycle.doAdhoc(restoreDefault(SCHEDULE_CALL_FLAG), restoreDefault(SCHEDULE_NATIVE_FLAG));
    }

    static BigInteger nextExpiryShift() {
        return BigInteger.valueOf(EXPIRY_SHIFT.getAndAdd(EXPIRY_SHIFT_STEP));
    }

    static SpecOperation hasScheduleCapacity(final String txn, final long gas) {
        return contractCall(HIP1215_CONTRACT, "hasScheduleCapacityExample", BigInteger.valueOf(120))
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    static SpecOperation scheduleCall(final String txn, final long gas) {
        return contractCall(HIP1215_CONTRACT, "scheduleCallExample", spec -> new Object[] {nextExpiryShift()})
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    static SpecOperation scheduleCallWithPayer(final String txn, final long gas, final Address payer) {
        return contractCall(HIP1215_CONTRACT, "scheduleCallWithPayerExample", spec ->
                        new Object[] {payer, nextExpiryShift()})
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    static SpecOperation executeCallOnPayerSignature(final String txn, final long gas, final Address payer) {
        return contractCall(HIP1215_CONTRACT, "executeCallOnPayerSignatureExample", spec ->
                        new Object[] {payer, nextExpiryShift()})
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    /** Creates a schedule and exposes its address. */
    static SpecOperation createSchedule(final AtomicReference<Address> schedule) {
        return contractCall(HIP1215_CONTRACT, "scheduleCallExample", spec -> new Object[] {nextExpiryShift()})
                .gas(ENOUGH_GAS)
                .exposingResultTo(res -> schedule.set((Address) res[1]));
    }

    static SpecOperation deleteSchedule(
            final String function, final String txn, final long gas, final Address schedule) {
        return contractCall(HIP1215_CONTRACT, function, schedule)
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    static SpecOperation authorizeSchedule(final String txn, final long gas, final Address schedule) {
        return contractCall(HRC755_CONTRACT, "authorizeScheduleCall", schedule)
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    static SpecOperation signSchedule(
            final String txn, final long gas, final Address schedule, final byte[] signatureMap) {
        return contractCall(HRC755_CONTRACT, "signScheduleCall", schedule, signatureMap)
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    /** The signature map for the sign schedule call: one signature of the schedule message by the signer key. */
    static byte[] signatureMap(final HapiSpec spec, final Address schedule) {
        final var keyName = PAYER_KEY;
        try {
            final var message =
                    SystemContractUtils.messageFromScheduleId(CommonPbjConverters.toPbj(asScheduleId(spec, schedule)));
            final var privateKey = getEd25519PrivateKeyFromSpec(spec, keyName);
            final var publicKey = spec.registry().getKey(keyName).getEd25519();
            final var signed = SignatureGenerator.signBytes(message.toByteArray(), privateKey);
            return SignatureMap.PROTOBUF
                    .toBytes(SignatureMap.newBuilder()
                            .sigPair(SignaturePair.newBuilder()
                                    .ed25519(Bytes.wrap(signed))
                                    .pubKeyPrefix(Bytes.wrap(publicKey.toByteArray()))
                                    .build())
                            .build())
                    .toByteArray();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Creates a schedule that needs the signature of the payer, and exposes its address. */
    static SpecOperation createScheduleNeedingSignature(final AtomicReference<Address> schedule, final Address payer) {
        return contractCall(HIP1215_CONTRACT, "scheduleCallWithPayerExample", spec ->
                        new Object[] {payer, nextExpiryShift()})
                .gas(ENOUGH_GAS)
                .exposingResultTo(res -> schedule.set((Address) res[1]));
    }

    static SpecOperation scheduleNative(
            final String txn, final long gas, final Address autoRenew, final Address treasury) {
        return contractCall(HIP756_CONTRACT, "scheduleCreateFT", autoRenew, treasury)
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    /** Schedules a fungible token create (through HAPI), and exposes the address of the schedule. */
    static SpecOperation scheduleTokenCreate(final String name, final AtomicReference<Address> schedule) {
        return scheduleCreate(
                        name, tokenCreate(name).treasury(TREASURY).symbol("HSS").initialSupply(1_000L))
                .exposingCreatedIdTo(id -> schedule.set(headlongAddressOf(id)));
    }

    static SpecOperation getScheduledFungibleInfo(final String txn, final long gas, final Address schedule) {
        return contractCall(GET_SCHEDULE_INFO_CONTRACT, "getFungibleCreateTokenInfo", schedule)
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    /** Schedules a non-fungible token create (through HAPI), and exposes the address of the schedule. */
    static SpecOperation scheduleNftCreate(final String name, final AtomicReference<Address> schedule) {
        return scheduleCreate(
                        name,
                        tokenCreate(name)
                                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                                .treasury(TREASURY)
                                .symbol("HSSNFT")
                                .supplyKey(SUPPLY_KEY)
                                .initialSupply(0L))
                .exposingCreatedIdTo(id -> schedule.set(headlongAddressOf(id)));
    }

    static SpecOperation getScheduledNonFungibleInfo(final String txn, final long gas, final Address schedule) {
        return contractCall(GET_SCHEDULE_INFO_CONTRACT, "getNonFungibleCreateTokenInfo", schedule)
                .via(txn)
                .gas(gas)
                .hasAnyKnownStatus();
    }

    static SpecOperation payerKey() {
        return newKeyNamed(PAYER_KEY).generator(new RepeatableKeyGenerator());
    }

    static SpecOperation payer(final AtomicReference<Address> payer) {
        return cryptoCreate(PAYER)
                .key(PAYER_KEY)
                .balance(ONE_HUNDRED_HBARS)
                .exposingCreatedIdTo(id -> payer.set(idAsHeadlongAddress(id)));
    }

    /**
     * The function is a view, so it has no child record, and the calling contract keeps only 1/64 of its gas, too
     * little to finish after the system contract halts: the insufficient case (25,800, with 1,131 gas left for the
     * system contract, which needs 1,200) is a parent record with {@code INSUFFICIENT_GAS} only.
     */
    @HapiTest
    final Stream<DynamicTest> hasScheduleCapacity() {
        return hapiTest(withOps(
                List.of(),
                GasBaseline.sweep(
                        "hss/has-schedule-capacity",
                        new long[] {25_800, ENOUGH_GAS},
                        HssGasBaselineTest::hasScheduleCapacity)));
    }

    @HapiTest
    final Stream<DynamicTest> scheduleCall() {
        return hapiTest(withOps(
                List.of(),
                GasBaseline.sweep(
                        "hss/schedule-call",
                        new long[] {1_440_000, ENOUGH_GAS},
                        masking(Mask.OUTPUT),
                        HssGasBaselineTest::scheduleCall)));
    }

    @HapiTest
    final Stream<DynamicTest> scheduleCallWithPayer() {
        final var payer = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(payerKey(), payer(payer)),
                GasBaseline.sweep(
                        "hss/schedule-call-with-payer",
                        new long[] {1_440_000, ENOUGH_GAS},
                        masking(Mask.OUTPUT, Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(
                                spec -> allRunFor(spec, scheduleCallWithPayer(txn, gas, payer.get()))))));
    }

    @HapiTest
    final Stream<DynamicTest> executeCallOnPayerSignature() {
        final var payer = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(payerKey(), payer(payer)),
                GasBaseline.sweep(
                        "hss/execute-call-on-payer-signature",
                        new long[] {1_440_000, ENOUGH_GAS},
                        masking(Mask.OUTPUT, Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(
                                spec -> allRunFor(spec, executeCallOnPayerSignature(txn, gas, payer.get()))))));
    }

    @HapiTest
    final Stream<DynamicTest> deleteSchedule() {
        final var schedule = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(createSchedule(schedule)),
                GasBaseline.sweep(
                        "hss/delete-schedule",
                        new long[] {40_500, ENOUGH_GAS},
                        masking(Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(spec ->
                                allRunFor(spec, deleteSchedule("deleteScheduleExample", txn, gas, schedule.get()))))));
    }

    @HapiTest
    final Stream<DynamicTest> deleteScheduleThroughProxy() {
        final var schedule = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(createSchedule(schedule)),
                GasBaseline.sweep(
                        "hss/delete-schedule-proxy",
                        new long[] {42_000, ENOUGH_GAS},
                        masking(Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(spec -> allRunFor(
                                spec, deleteSchedule("deleteScheduleProxyExample", txn, gas, schedule.get()))))));
    }

    @HapiTest
    final Stream<DynamicTest> authorizeSchedule() {
        final var schedule = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(createSchedule(schedule)),
                GasBaseline.sweep(
                        "hss/authorize-schedule",
                        new long[] {40_000, ENOUGH_GAS},
                        masking(Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(
                                spec -> allRunFor(spec, authorizeSchedule(txn, gas, schedule.get()))))));
    }

    @HapiTest
    final Stream<DynamicTest> signSchedule() {
        final var payer = new AtomicReference<Address>();
        final var schedule = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(
                        payerKey(),
                        payer(payer),
                        doingContextual(
                                spec -> allRunFor(spec, createScheduleNeedingSignature(schedule, payer.get())))),
                GasBaseline.sweep(
                        "hss/sign-schedule",
                        new long[] {43_000, ENOUGH_GAS},
                        masking(Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(spec -> allRunFor(
                                spec, signSchedule(txn, gas, schedule.get(), signatureMap(spec, schedule.get())))))));
    }

    /**
     * {@code signSchedule()} called on the address of the schedule (the IHRC755 proxy), by the account whose
     * signature the schedule needs. The signature completes the schedule, so the scheduled transfer runs.
     */
    @HapiTest
    final Stream<DynamicTest> signScheduleThroughProxy() {
        final var payer = new AtomicReference<Address>();
        final var schedule = new AtomicReference<ScheduleID>();
        return hapiTest(withOps(
                List.of(
                        payerKey(),
                        payer(payer),
                        scheduleCreate("proxySignSchedule", cryptoTransfer(tinyBarsFromTo(PAYER, FUNDING, 1)))
                                .exposingCreatedIdTo(schedule::set)),
                GasBaseline.sweep(
                        "hss/sign-schedule-proxy",
                        new long[] {36_000, ENOUGH_GAS},
                        masking(Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(spec -> allRunFor(
                                spec,
                                contractCallWithFunctionAbi(
                                                String.valueOf(schedule.get().getScheduleNum()),
                                                getABIFor(FUNCTION, "signSchedule", "IHRC755"))
                                        .payingWith(PAYER)
                                        .sigMapPrefixes(TrieSigMapGenerator.withNature(FULL_PREFIXES))
                                        .via(txn)
                                        .gas(gas)
                                        .hasAnyKnownStatus())))));
    }

    @HapiTest
    final Stream<DynamicTest> scheduleNative() {
        final var autoRenew = new AtomicReference<Address>();
        final var treasury = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(
                        cryptoCreate(AUTO_RENEW).exposingCreatedIdTo(id -> autoRenew.set(idAsHeadlongAddress(id))),
                        cryptoCreate(TREASURY).exposingCreatedIdTo(id -> treasury.set(idAsHeadlongAddress(id)))),
                GasBaseline.sweep(
                        "hss/schedule-native",
                        new long[] {167_000, ENOUGH_GAS},
                        masking(Mask.OUTPUT, Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(
                                spec -> allRunFor(spec, scheduleNative(txn, gas, autoRenew.get(), treasury.get()))))));
    }

    @HapiTest
    final Stream<DynamicTest> getScheduledCreateFungibleTokenInfo() {
        final var schedule = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(cryptoCreate(TREASURY), scheduleTokenCreate("tokenCreateSchedule", schedule)),
                GasBaseline.sweep(
                        "hss/get-scheduled-fungible-token-info",
                        new long[] {27_000, ENOUGH_GAS},
                        masking(Mask.OUTPUT_SIZE, Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(
                                spec -> allRunFor(spec, getScheduledFungibleInfo(txn, gas, schedule.get()))))));
    }

    @HapiTest
    final Stream<DynamicTest> getScheduledCreateNonFungibleTokenInfo() {
        final var schedule = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(
                        cryptoCreate(TREASURY),
                        newKeyNamed(SUPPLY_KEY),
                        scheduleNftCreate("nftCreateSchedule", schedule)),
                GasBaseline.sweep(
                        "hss/get-scheduled-non-fungible-token-info",
                        new long[] {27_000, ENOUGH_GAS},
                        masking(Mask.OUTPUT_SIZE, Mask.CALL_DATA_GAS),
                        (txn, gas) -> doingContextual(
                                spec -> allRunFor(spec, getScheduledNonFungibleInfo(txn, gas, schedule.get()))))));
    }
}
