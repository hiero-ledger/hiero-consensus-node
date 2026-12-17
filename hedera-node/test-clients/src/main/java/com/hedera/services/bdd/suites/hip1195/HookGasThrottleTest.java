// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.hip1195;

import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getReceipt;
import static com.hedera.services.bdd.spec.transactions.TxnUtils.accountAllowanceHook;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingHbar;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.overriding;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.sleepFor;
import static com.hedera.services.bdd.suites.HapiSuite.THOUSAND_HBAR;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.BUSY;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONSENSUS_GAS_EXHAUSTED;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.SUCCESS;

import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.LeakyHapiTest;
import com.hedera.services.bdd.junit.OrderedInIsolation;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.dsl.annotations.Contract;
import com.hedera.services.bdd.spec.dsl.entities.SpecContract;
import com.hedera.services.bdd.spec.transactions.crypto.HapiCryptoTransfer;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;

@HapiTestLifecycle
@OrderedInIsolation
public class HookGasThrottleTest {
    private static final String PAYER = "payer";
    private static final String OWNER = "owner";
    private static final String OTHER_OWNER = "otherOwner";
    private static final long OWNER_HOOK_ID = 1L;
    private static final long OTHER_OWNER_HOOK_ID = 2L;

    @Contract(contract = "TruePreHook", creationGas = 5_000_000L)
    static SpecContract TRUE_ALLOWANCE_HOOK;

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle testLifecycle) {
        testLifecycle.overrideInClass(Map.of("hooks.hooksEnabled", "true"));
        testLifecycle.doAdhoc(TRUE_ALLOWANCE_HOOK.getInfo());
    }

    @LeakyHapiTest(overrides = {"contracts.maxGasPerSec"})
    final Stream<DynamicTest> hookTransferOverGasCapacityIsThrottled() {
        return hapiTest(
                cryptoCreate(PAYER).balance(100 * THOUSAND_HBAR),
                cryptoCreate(OWNER).withHooks(accountAllowanceHook(OWNER_HOOK_ID, TRUE_ALLOWANCE_HOOK.name())),
                cryptoCreate(OTHER_OWNER)
                        .withHooks(accountAllowanceHook(OTHER_OWNER_HOOK_ID, TRUE_ALLOWANCE_HOOK.name())),
                overriding("contracts.maxGasPerSec", "100000"),
                cryptoTransfer(movingHbar(1).between(OWNER, OTHER_OWNER))
                        .withPreHookFor(OWNER, OWNER_HOOK_ID, 60_000L, "")
                        .withPreHookFor(OTHER_OWNER, OTHER_OWNER_HOOK_ID, 60_000L, "")
                        .payingWith(PAYER)
                        .signedBy(PAYER)
                        .hasPrecheck(BUSY),
                sleepFor(1_000L),
                cryptoTransfer(movingHbar(1).between(OWNER, OTHER_OWNER))
                        .withPreHookFor(OWNER, OWNER_HOOK_ID, 40_000L, "")
                        .withPreHookFor(OTHER_OWNER, OTHER_OWNER_HOOK_ID, 40_000L, "")
                        .payingWith(PAYER)
                        .signedBy(PAYER)
                        .hasKnownStatus(SUCCESS));
    }

    @LeakyHapiTest(overrides = {"contracts.maxGasPerSecBackend"})
    final Stream<DynamicTest> hookGasIsThrottledAndGivenBackAtConsensus() {
        return hapiTest(
                cryptoCreate(PAYER).balance(100 * THOUSAND_HBAR),
                cryptoCreate(OWNER).withHooks(accountAllowanceHook(OWNER_HOOK_ID, TRUE_ALLOWANCE_HOOK.name())),
                cryptoCreate(OTHER_OWNER)
                        .withHooks(accountAllowanceHook(OTHER_OWNER_HOOK_ID, TRUE_ALLOWANCE_HOOK.name())),
                // Ingest keeps its default capacity, so only consensus throttles
                overriding("contracts.maxGasPerSecBackend", "100000"),
                // Two 60,000-gas hooks (120,000) exceed the 100,000 capacity
                cryptoTransfer(movingHbar(1).between(OWNER, OTHER_OWNER))
                        .withPreHookFor(OWNER, OWNER_HOOK_ID, 60_000L, "")
                        .withPreHookFor(OTHER_OWNER, OTHER_OWNER_HOOK_ID, 60_000L, "")
                        .payingWith(PAYER)
                        .signedBy(PAYER)
                        .hasKnownStatus(CONSENSUS_GAS_EXHAUSTED),
                // One 90,000-gas hook each, sent back to back; the second only fits if the first gave back the gas
                // its hook did not use
                hookTransfer(90_000L).deferStatusResolution().via("firstHookTransfer"),
                hookTransfer(90_000L).hasKnownStatus(SUCCESS),
                getReceipt("firstHookTransfer").hasPriorityStatus(SUCCESS));
    }

    private static HapiCryptoTransfer hookTransfer(final long gas) {
        return cryptoTransfer(movingHbar(1).between(OWNER, OTHER_OWNER))
                .withPreHookFor(OWNER, OWNER_HOOK_ID, gas, "")
                .payingWith(PAYER)
                .signedBy(PAYER);
    }
}
