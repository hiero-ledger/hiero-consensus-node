// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.contract.HapiParserUtil.asHeadlongAddress;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.ENOUGH_GAS;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.withOps;

import com.esaulpaugh.headlong.abi.Address;
import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.Mask;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Token Service (HTS) token creation functions, called at
 * {@code 0x167} through the HTS wrapper contract. See {@link GasBaseline}.
 *
 * <p>A creation is payable: the gas is a fixed amount, and the value of the call pays the rest of the price (the
 * non-gas cost, recorded as the {@code amount} of an insufficient-gas call). The wrapper contract is the treasury, the
 * auto-renew account, the supply key and the fee collector of the tokens, so that its calls are signed by the
 * contract.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HtsCreateGasBaselineTest {
    private static final String HTS_CONTRACT = HtsViewGasBaselineTest.HTS_CONTRACT;

    private static final Address ZERO_ADDRESS = asHeadlongAddress(new byte[20]);
    private static final BigInteger SUPPLY_KEY_TYPE = BigInteger.valueOf(0x10);
    // More than the non-gas cost of any of the creations
    private static final long ENOUGH_VALUE = 30 * ONE_HBAR;

    private static volatile Address contract;

    /**
     * A creation: the baseline name, the function to call, its arguments, the gas limits to call with (the limits
     * below what the system contract needs, then {@link GasBaseline#ENOUGH_GAS}), and the value to send.
     */
    record CreateCall(String baseline, String function, Supplier<Object[]> args, long[] gasLimits, long value) {}

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        lifecycle.doAdhoc(
                uploadInitCode(HTS_CONTRACT),
                contractCreate(HTS_CONTRACT).gas(5_000_000L).exposingAddressTo(address -> contract = address));
    }

    private static Tuple supplyKey() {
        return Tuple.of(SUPPLY_KEY_TYPE, Tuple.from(false, contract, new byte[0], new byte[0], ZERO_ADDRESS));
    }

    /** A token that the contract owns, with the given keys. */
    private static Tuple token(final String name, final String symbol, final Tuple... keys) {
        return Tuple.from(
                name,
                symbol,
                contract,
                "created by the gas baseline",
                false,
                0L,
                false,
                keys,
                // no expiry second, the contract pays the auto-renewal
                Tuple.of(0L, contract, 8_000_000L));
    }

    private static Tuple fixedFee() {
        return Tuple.from(1L, ZERO_ADDRESS, true, false, contract);
    }

    private static Tuple fractionalFee() {
        return Tuple.from(1L, 100L, 1L, 10L, false, contract);
    }

    private static Tuple royaltyFee() {
        return Tuple.from(1L, 10L, 0L, ZERO_ADDRESS, false, contract);
    }

    static SpecOperation call(final CreateCall call, final String txn, final long gas) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(HTS_CONTRACT, call.function(), call.args().get())
                        .sending(call.value())
                        .via(txn)
                        .gas(gas)
                        .hasAnyKnownStatus()));
    }

    // The address of the contract in the call data differs from run to run, and so does the address of the new token
    private static final Mask[] MASKS = {Mask.CALL_DATA_GAS, Mask.OUTPUT, Mask.LOGS};

    private static List<SpecOperation> sweeps(final CreateCall call) {
        return GasBaseline.sweep(
                "hts/create/" + call.baseline(), call.gasLimits(), MASKS, (txn, gas) -> call(call, txn, gas));
    }

    @HapiTest
    final Stream<DynamicTest> createFungibleToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new CreateCall(
                        "create-fungible-token",
                        "createFungibleTokenCall",
                        () -> new Object[] {token("FungibleOne", "FUN1"), BigInteger.valueOf(1_000), BigInteger.TWO},
                        new long[] {164000, ENOUGH_GAS},
                        ENOUGH_VALUE))));
    }

    @HapiTest
    final Stream<DynamicTest> createFungibleTokenWithCustomFees() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new CreateCall(
                        "create-fungible-token-with-custom-fees",
                        "createFungibleTokenWithCustomFeesCall",
                        () -> new Object[] {
                            token("FungibleFees", "FUN2"),
                            BigInteger.valueOf(1_000),
                            BigInteger.TWO,
                            new Tuple[] {fixedFee()},
                            new Tuple[] {fractionalFee()}
                        },
                        new long[] {170000, ENOUGH_GAS},
                        ENOUGH_VALUE))));
    }

    @HapiTest
    final Stream<DynamicTest> createNonFungibleToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new CreateCall(
                        "create-non-fungible-token",
                        "createNonFungibleTokenCall",
                        () -> new Object[] {token("NonFungibleOne", "NFT1", supplyKey())},
                        new long[] {168000, ENOUGH_GAS},
                        ENOUGH_VALUE))));
    }

    @HapiTest
    final Stream<DynamicTest> createNonFungibleTokenWithCustomFees() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new CreateCall(
                        "create-non-fungible-token-with-custom-fees",
                        "createNonFungibleTokenWithCustomFeesCall",
                        () -> new Object[] {
                            token("NonFungibleFees", "NFT2", supplyKey()),
                            new Tuple[] {fixedFee()},
                            new Tuple[] {royaltyFee()}
                        },
                        new long[] {172000, ENOUGH_GAS},
                        ENOUGH_VALUE))));
    }

    /** A preempted dispatch: the creation is not dispatched, and its record is made without the dispatch. */
    @HapiTest
    final Stream<DynamicTest> createFungibleTokenInsufficientValue() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new CreateCall(
                        "create-fungible-token-insufficient-value",
                        "createFungibleTokenCall",
                        () -> new Object[] {token("FungibleNoValue", "FUN3"), BigInteger.valueOf(1_000), BigInteger.TWO
                        },
                        new long[] {132000, ENOUGH_GAS},
                        0))));
    }

    /** A preempted dispatch: the creation is not dispatched, and its record is made without the dispatch. */
    @HapiTest
    final Stream<DynamicTest> createFungibleTokenKeySelectsNoKey() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new CreateCall(
                        "create-fungible-token-key-selects-no-key",
                        "createFungibleTokenCall",
                        () -> new Object[] {
                            token(
                                    "FungibleNoKey",
                                    "FUN4",
                                    Tuple.of(BigInteger.ZERO, supplyKey().get(1))),
                            BigInteger.valueOf(1_000),
                            BigInteger.TWO
                        },
                        new long[] {168000, ENOUGH_GAS},
                        ENOUGH_VALUE))));
    }
}
