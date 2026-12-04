// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.ENOUGH_GAS;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.withOps;

import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.Mask;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Exchange Rate ({@code 0x168}) and PRNG ({@code 0x169}) system
 * contracts, called through the contracts {@code ExchangeRatePrecompile} and {@code PrngSystemContract}. See
 * {@link GasBaseline}.
 *
 * <p>These two contracts do not go through {@code Call} like the HAS, HSS and HTS ones, and their price is fixed (a
 * configuration value for the Exchange Rate, a canonical price for the PRNG). The returned values (the conversion
 * depends on the exchange rate of the moment, the PRNG on the running hash) are masked.
 *
 * <p>{@code ExchangeRatePrecompile} converts tinybars to tinycents in {@code approxUsdValue()}, and tinycents to
 * tinybars in the modifier of {@code gatedAccess()}, which needs a value of at least its toll (1 cent here).
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class ExchangeRateAndPrngGasBaselineTest {
    private static final String EXCHANGE_RATE_CONTRACT = "ExchangeRatePrecompile";
    private static final String PRNG_CONTRACT = "PrngSystemContract";

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        lifecycle.doAdhoc(
                uploadInitCode(EXCHANGE_RATE_CONTRACT),
                contractCreate(EXCHANGE_RATE_CONTRACT, BigInteger.ONE),
                uploadInitCode(PRNG_CONTRACT),
                contractCreate(PRNG_CONTRACT));
    }

    private static SpecOperation call(
            final String contract, final String function, final long value, final String txn, final long gas) {
        return contractCall(contract, function).sending(value).via(txn).gas(gas).hasAnyKnownStatus();
    }

    private static Stream<DynamicTest> run(
            final String baseline,
            final String contract,
            final String function,
            final long value,
            final long insufficientGas) {
        return hapiTest(withOps(
                List.of(),
                GasBaseline.sweep(
                        baseline,
                        new long[] {insufficientGas, ENOUGH_GAS},
                        GasBaseline.masking(Mask.OUTPUT),
                        (txn, gas) -> call(contract, function, value, txn, gas))));
    }

    // The Exchange Rate call has no child record, and after the system contract halts the calling contract keeps only
    // 1/64 of its gas and runs out too: the insufficient record is a parent INSUFFICIENT_GAS, the same as when the
    // calling contract runs out on its own, so the record cannot show which ran out. The limits were chosen with a
    // temporary print of the remaining gas in CustomMessageCallProcessor.completeSystemContract, so that 0x168 gets
    // 99 gas of the 100 it needs. The window is narrow: with a few gas less the contract does not reach the call, with
    // 1 gas
    // more the system contract succeeds and only the calling contract runs out.

    @HapiTest
    final Stream<DynamicTest> tinycentsToTinybars() {
        return run("exchange-rate/tinycents-to-tinybars", EXCHANGE_RATE_CONTRACT, "gatedAccess", ONE_HBAR, 26_618);
    }

    @HapiTest
    final Stream<DynamicTest> tinybarsToTinycents() {
        return run("exchange-rate/tinybars-to-tinycents", EXCHANGE_RATE_CONTRACT, "approxUsdValue", ONE_HBAR, 24_435);
    }

    @HapiTest
    final Stream<DynamicTest> getPseudorandomSeed() {
        return run("prng/get-pseudorandom-seed", PRNG_CONTRACT, "getPseudorandomSeed", 0, 38_000);
    }
}
