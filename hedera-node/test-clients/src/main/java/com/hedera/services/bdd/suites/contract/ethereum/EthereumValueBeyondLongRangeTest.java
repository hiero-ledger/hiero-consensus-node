// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.ethereum;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getTxnRecord;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.ethereumCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.crypto.HapiCryptoTransfer.tinyBarsFromAccountToAlias;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.blockingOrder;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.getEcdsaPrivateKeyFromSpec;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withOpContext;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_MILLION_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.RELAYER;
import static com.hedera.services.bdd.suites.HapiSuite.SECP_256K1_SHAPE;
import static com.hedera.services.bdd.suites.HapiSuite.WEIBARS_IN_A_TINYBAR;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.INSUFFICIENT_PAYER_BALANCE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.hedera.node.app.hapi.utils.ethereum.EthTxData;
import com.hedera.node.app.hapi.utils.ethereum.EthTxData.EthTransactionType;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.spec.transactions.contract.HapiEthereumCall;
import com.hedera.services.bdd.utils.Signing;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import java.math.BigInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Verifies that an {@code EthereumTransaction} whose value is beyond the range of a {@code long} number of tinybars
 * is handled like any other value its sender cannot pay: it resolves to {@code INSUFFICIENT_PAYER_BALANCE}, with the
 * same gas and transaction fee as the largest value that does fit in a {@code long}. Each call is signed by its own
 * sender, so the outcome of one call cannot affect the other.
 */
@Tag(SMART_CONTRACT)
public class EthereumValueBeyondLongRangeTest {
    private static final String CONTROL_SENDER_KEY = "largestLongValueSenderKey";
    private static final String BEYOND_SENDER_KEY = "beyondLongRangeSenderKey";
    private static final String TARGET = "CreateTrivial";
    private static final long GAS_LIMIT = 500_000L;

    private static final BigInteger LARGEST_LONG_VALUE =
            BigInteger.valueOf(Long.MAX_VALUE).multiply(WEIBARS_IN_A_TINYBAR);
    private static final BigInteger FIRST_VALUE_BEYOND_LONG_RANGE =
            BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE).multiply(WEIBARS_IN_A_TINYBAR);

    @HapiTest
    final Stream<DynamicTest> callWithValueBeyondLongRangeIsChargedLikeLargestLongValue() {
        final var control = new AtomicReference<TransactionRecord>();
        final var beyond = new AtomicReference<TransactionRecord>();
        return hapiTest(
                setUp(),
                callSending(CONTROL_SENDER_KEY, LARGEST_LONG_VALUE, "largestLongValueCall"),
                callSending(BEYOND_SENDER_KEY, FIRST_VALUE_BEYOND_LONG_RANGE, "beyondLongRangeCall"),
                getTxnRecord("largestLongValueCall").exposingTo(control::set),
                getTxnRecord("beyondLongRangeCall").exposingTo(beyond::set),
                withOpContext((spec, opLog) -> {
                    final var controlResult = control.get().getContractCallResult();
                    final var beyondResult = beyond.get().getContractCallResult();
                    assertEquals(controlResult.getGasUsed(), beyondResult.getGasUsed(), "Gas charged differs");
                    assertEquals(
                            control.get().getTransactionFee(),
                            beyond.get().getTransactionFee(),
                            "Transaction fee differs");
                }));
    }

    @HapiTest
    final Stream<DynamicTest> createWithValueBeyondLongRangeIsChargedLikeLargestLongValue() {
        final var control = new AtomicReference<TransactionRecord>();
        final var beyond = new AtomicReference<TransactionRecord>();
        return hapiTest(
                setUp(),
                asCreation(
                        CONTROL_SENDER_KEY,
                        callSending(CONTROL_SENDER_KEY, LARGEST_LONG_VALUE, "largestLongValueCreate")),
                asCreation(
                        BEYOND_SENDER_KEY,
                        callSending(BEYOND_SENDER_KEY, FIRST_VALUE_BEYOND_LONG_RANGE, "beyondLongRangeCreate")),
                getTxnRecord("largestLongValueCreate").exposingTo(control::set),
                getTxnRecord("beyondLongRangeCreate").exposingTo(beyond::set),
                withOpContext((spec, opLog) -> {
                    final var controlResult = control.get().getContractCreateResult();
                    final var beyondResult = beyond.get().getContractCreateResult();
                    assertEquals(controlResult.getGasUsed(), beyondResult.getGasUsed(), "Gas charged differs");
                    assertEquals(
                            control.get().getTransactionFee(),
                            beyond.get().getTransactionFee(),
                            "Transaction fee differs");
                }));
    }

    private static SpecOperation setUp() {
        return blockingOrder(
                newKeyNamed(CONTROL_SENDER_KEY).shape(SECP_256K1_SHAPE),
                newKeyNamed(BEYOND_SENDER_KEY).shape(SECP_256K1_SHAPE),
                cryptoCreate(RELAYER).balance(ONE_MILLION_HBARS),
                cryptoTransfer(tinyBarsFromAccountToAlias(GENESIS, CONTROL_SENDER_KEY, ONE_HUNDRED_HBARS)),
                cryptoTransfer(tinyBarsFromAccountToAlias(GENESIS, BEYOND_SENDER_KEY, ONE_HUNDRED_HBARS)),
                uploadInitCode(TARGET),
                contractCreate(TARGET));
    }

    private static HapiEthereumCall callSending(
            final String senderKey, final BigInteger weibars, final String txnName) {
        return ethereumCall(TARGET, "create")
                .type(EthTransactionType.EIP1559)
                .signingWith(senderKey)
                .payingWith(RELAYER)
                .nonce(0)
                .gasLimit(GAS_LIMIT)
                .sendingWeibars(weibars)
                .hasKnownStatus(INSUFFICIENT_PAYER_BALANCE)
                .via(txnName);
    }

    /**
     * Turns the given call into a contract creation by removing its {@code to} address and signing it again.
     */
    private static SpecOperation asCreation(final String senderKey, final HapiEthereumCall call) {
        return withOpContext((spec, opLog) -> allRunFor(
                spec, call.withEthTxDataEncodeFunction(ethTxData -> withoutToAddress(ethTxData, senderKey, spec))));
    }

    private static byte[] withoutToAddress(final EthTxData ethTxData, final String senderKey, final HapiSpec spec) {
        return Signing.signMessage(ethTxData.replaceTo(new byte[0]), getEcdsaPrivateKeyFromSpec(spec, senderKey))
                .encodeTx();
    }
}
