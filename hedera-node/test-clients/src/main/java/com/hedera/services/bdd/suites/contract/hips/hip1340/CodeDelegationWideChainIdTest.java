// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.hips.hip1340;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.ethereumCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingHbar;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.getEcdsaPrivateKeyFromSpec;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.overriding;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withOpContext;
import static com.hedera.services.bdd.suites.HapiSuite.CHAIN_ID;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_MILLION_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.RELAYER;

import com.esaulpaugh.headlong.abi.Address;
import com.esaulpaugh.headlong.rlp.RLPEncoder;
import com.hedera.node.app.hapi.utils.ethereum.EthTxData;
import com.hedera.node.app.hapi.utils.ethereum.EthTxData.EthTransactionType;
import com.hedera.services.bdd.junit.LeakyHapiTest;
import com.hedera.services.bdd.utils.Signing;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Checks that a code delegation signed for a chain id wider than 64 bits is ignored, even when its low 64 bits are
 * this chain's id or 0 (any chain), while one signed for this chain's id is applied.
 */
@Tag(SMART_CONTRACT)
public class CodeDelegationWideChainIdTest extends CodeDelegationTestBase {
    private static final String SENDER_KEY = "wideChainIdSenderKey";
    private static final BigInteger TWO_TO_64 = BigInteger.ONE.shiftLeft(64);

    @LeakyHapiTest(overrides = {"contracts.codeDelegations.enabled"})
    final Stream<DynamicTest> delegationsSignedForWideChainIdsAreIgnored() {
        final BigInteger[] chainIds = {
            BigInteger.valueOf(CHAIN_ID), TWO_TO_64.add(BigInteger.valueOf(CHAIN_ID)), TWO_TO_64
        };
        final AtomicReference<Address> target = new AtomicReference<>();
        return hapiTest(
                overriding("contracts.codeDelegations.enabled", "true"),
                uploadInitCode(CODE_DELEGATION_CONTRACT, CONTRACT),
                contractCreate(CODE_DELEGATION_CONTRACT).exposingAddressTo(target::set),
                contractCreate(CONTRACT),
                cryptoCreate(RELAYER).balance(ONE_MILLION_HBARS),
                withOpContext((spec, opLog) -> {
                    createSecp256k1Keys(spec, SENDER_KEY);
                    allRunFor(spec, cryptoTransfer(movingHbar(ONE_HUNDRED_HBARS).between(GENESIS, SENDER_KEY)));
                    for (int i = 0; i < chainIds.length; i++) {
                        final var authority = "wideChainIdAuthority" + i;
                        createSecp256k1Keys(spec, authority);
                        allRunFor(
                                spec,
                                cryptoTransfer(movingHbar(ONE_HUNDRED_HBARS).between(GENESIS, authority)));
                        final var tuple = Signing.signCodeDelegation(
                                unsigned(chainIds[i]),
                                target.get(),
                                0L,
                                getEcdsaPrivateKeyFromSpec(spec, authority),
                                false);
                        final var senderKey = getEcdsaPrivateKeyFromSpec(spec, SENDER_KEY);
                        allRunFor(
                                spec,
                                ethereumCall(CONTRACT, "create")
                                        .type(EthTransactionType.EIP7702)
                                        .signingWith(SENDER_KEY)
                                        .payingWith(RELAYER)
                                        .nonce(i)
                                        .gasLimit(2_000_000L)
                                        .withEthTxDataEncodeFunction(d -> withAuthorization(d, tuple, senderKey)));
                    }
                    verifyDelegationSet(spec, target.get(), "wideChainIdAuthority0");
                    // Signed for 2^64 + this chain's id, and for 2^64 (which truncates to 0, i.e. any chain)
                    verifyDelegationCleared(spec, "wideChainIdAuthority1", "wideChainIdAuthority2");
                }));
    }

    /** Replaces the (empty) authorization list with the given tuple and re-signs with the sender key. */
    private static byte[] withAuthorization(final EthTxData d, final Object[] tuple, final byte[] senderKey) {
        final Object[] list = new Object[] {tuple};
        final var unsigned = new EthTxData(
                null,
                d.type(),
                d.chainId(),
                d.nonce(),
                d.gasPrice(),
                d.maxPriorityGas(),
                d.maxGas(),
                d.gasLimit(),
                d.to(),
                d.value(),
                d.callData(),
                d.accessList(),
                d.accessListAsRlp(),
                RLPEncoder.list(list),
                list,
                0,
                null,
                null,
                null);
        return Signing.signMessage(unsigned, senderKey, false).encodeTx();
    }

    private static byte[] unsigned(final BigInteger value) {
        final byte[] bytes = value.toByteArray();
        return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }
}
