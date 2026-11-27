// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.node.app.hapi.utils.EthSigsUtils.recoverAddressFromPrivateKey;
import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getContractInfo;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCallWithFunctionAbi;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoApproveAllowance;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.contract.HapiParserUtil.asHeadlongAddress;
import static com.hedera.services.bdd.spec.transactions.crypto.HapiCryptoTransfer.tinyBarsFromAccountToAlias;
import static com.hedera.services.bdd.spec.transactions.crypto.HapiCryptoTransfer.tinyBarsFromTo;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.getEcdsaPrivateKeyFromSpec;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withAddressOfKey;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withLongZeroAddress;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.SECP_256K1_SHAPE;
import static com.hedera.services.bdd.suites.contract.Utils.FunctionType.FUNCTION;
import static com.hedera.services.bdd.suites.contract.Utils.getABIFor;
import static com.hedera.services.bdd.suites.contract.Utils.idAsHeadlongAddress;
import static com.hedera.services.bdd.suites.crypto.AutoAccountUpdateSuite.ALIAS;
import static com.hedera.services.bdd.suites.crypto.AutoCreateUtils.updateSpecFor;

import com.esaulpaugh.headlong.abi.Address;
import com.hedera.hapi.node.base.SignatureMap;
import com.hedera.hapi.node.base.SignaturePair;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.spec.keys.RepeatableKeyGenerator;
import com.hedera.services.bdd.utils.Signing;
import com.hederahashgraph.api.proto.java.AccountID;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Account Service (HAS) system contract functions, called
 * through {@code HRC632Contract} (and, for {@code setUnlimitedAutomaticAssociations}, through the account's own
 * address). See {@link GasBaseline}.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HasGasBaselineTest {
    private static final String HRC632_CONTRACT = "HRC632Contract";

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        lifecycle.doAdhoc(uploadInitCode(HRC632_CONTRACT), contractCreate(HRC632_CONTRACT));
    }

    private static final String ECDSA_KEY = "ecdsaKey";
    private static final String ACCOUNT = "account";
    private static final String SPENDER = "spender";

    /** Enough gas for the call to succeed. */
    private static final long ENOUGH_GAS = 2_000_000L;

    /**
     * The gas limits to call with: the given ones, which are chosen around the boundaries of the function (below the
     * intrinsic gas of the call, at the first and last gas limit where the system contract itself runs out of gas,
     * and at the first gas limit where it succeeds), and enough gas.
     */
    private static long[] gasLimits(final long... aroundBoundaries) {
        final var all = java.util.Arrays.copyOf(aroundBoundaries, aroundBoundaries.length + 1);
        all[aroundBoundaries.length] = ENOUGH_GAS;
        return all;
    }

    @HapiTest
    final Stream<DynamicTest> isAuthorizedRawEcdsa() {
        return hapiTest(withOps(
                List.of(
                        newKeyNamed(ECDSA_KEY).shape(SECP_256K1_SHAPE).generator(new RepeatableKeyGenerator()),
                        cryptoTransfer(tinyBarsFromAccountToAlias(GENESIS, ECDSA_KEY, ONE_HUNDRED_HBARS))),
                GasBaseline.sweep(
                        "has/is-authorized-raw-ecdsa",
                        gasLimits(30_000, 30_750, 33_500, 33_750, 34_300),
                        (txn, gas) -> doingContextual(spec -> {
                            final var messageHash = MiscCryptoUtils.keccak256DigestOf("submit".getBytes());
                            final var privateKey = getEcdsaPrivateKeyFromSpec(spec, ECDSA_KEY);
                            final var addressBytes = recoverAddressFromPrivateKey(privateKey);
                            final var signedBytes = Signing.signMessage(messageHash, privateKey);
                            allRunFor(
                                    spec,
                                    contractCall(
                                                    HRC632_CONTRACT,
                                                    "isAuthorizedRawCall",
                                                    asHeadlongAddress(addressBytes),
                                                    messageHash,
                                                    signedBytes)
                                            .via(txn)
                                            .gas(gas)
                                            .hasAnyKnownStatus());
                        }))));
    }

    @HapiTest
    final Stream<DynamicTest> isAuthorizedEcdsa() {
        return hapiTest(withOps(
                List.of(
                        newKeyNamed(ECDSA_KEY).shape(SECP_256K1_SHAPE).generator(new RepeatableKeyGenerator()),
                        cryptoTransfer(tinyBarsFromAccountToAlias(GENESIS, ECDSA_KEY, ONE_HUNDRED_HBARS))),
                GasBaseline.sweep(
                        "has/is-authorized-ecdsa",
                        gasLimits(30_000, 31_250, 34_000, 34_250, 35_250),
                        (txn, gas) -> doingContextual(spec -> {
                            final var message = "submit".getBytes();
                            final var messageHash = MiscCryptoUtils.keccak256DigestOf(message);
                            final var privateKey = getEcdsaPrivateKeyFromSpec(spec, ECDSA_KEY);
                            final var publicKey =
                                    spec.registry().getKey(ECDSA_KEY).getECDSASecp256K1();
                            final var addressBytes = recoverAddressFromPrivateKey(privateKey);
                            final var signedBytes = Signing.signMessage(messageHash, privateKey);
                            final var signatureMap = SignatureMap.newBuilder()
                                    .sigPair(SignaturePair.newBuilder()
                                            .ecdsaSecp256k1(Bytes.wrap(signedBytes))
                                            .pubKeyPrefix(Bytes.wrap(publicKey.toByteArray()))
                                            .build())
                                    .build();
                            allRunFor(
                                    spec,
                                    contractCall(
                                                    HRC632_CONTRACT,
                                                    "isAuthorizedCall",
                                                    asHeadlongAddress(addressBytes),
                                                    message,
                                                    SignatureMap.PROTOBUF
                                                            .toBytes(signatureMap)
                                                            .toByteArray())
                                            .via(txn)
                                            .gas(gas)
                                            .hasAnyKnownStatus());
                        }))));
    }

    @HapiTest
    final Stream<DynamicTest> hbarAllowance() {
        final var owner = new AtomicReference<Address>();
        final var spender = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(
                        cryptoCreate(ACCOUNT)
                                .balance(100 * ONE_HUNDRED_HBARS)
                                .exposingCreatedIdTo(id -> owner.set(idAsHeadlongAddress(id))),
                        cryptoCreate(SPENDER).exposingCreatedIdTo(id -> spender.set(idAsHeadlongAddress(id))),
                        cryptoApproveAllowance()
                                .addCryptoAllowance(ACCOUNT, SPENDER, 1_000_000)
                                .payingWith(ACCOUNT)),
                GasBaseline.sweep(
                        "has/hbar-allowance",
                        gasLimits(25_000, 26_000, 27_000, 27_250, 28_050),
                        (txn, gas) -> doingContextual(spec -> allRunFor(
                                spec,
                                contractCall(HRC632_CONTRACT, "hbarAllowanceCall", owner.get(), spender.get())
                                        .payingWith(ACCOUNT)
                                        .via(txn)
                                        .gas(gas)
                                        .hasAnyKnownStatus())))));
    }

    @HapiTest
    final Stream<DynamicTest> hbarApprove() {
        final var spender = new AtomicReference<Address>();
        final var contract = new AtomicReference<Address>();
        return hapiTest(withOps(
                List.of(
                        cryptoCreate(ACCOUNT).balance(100 * ONE_HUNDRED_HBARS),
                        cryptoCreate(SPENDER).exposingCreatedIdTo(id -> spender.set(idAsHeadlongAddress(id))),
                        getContractInfo(HRC632_CONTRACT).exposingEvmAddress(cb -> contract.set(asHeadlongAddress(cb))),
                        cryptoTransfer(tinyBarsFromTo(ACCOUNT, HRC632_CONTRACT, 1_000_000L))),
                GasBaseline.sweep(
                        "has/hbar-approve",
                        gasLimits(30_000, 60_000, 735_500, 743_000),
                        (txn, gas) -> doingContextual(spec -> allRunFor(
                                spec,
                                contractCall(
                                                HRC632_CONTRACT,
                                                "hbarApproveCall",
                                                contract.get(),
                                                spender.get(),
                                                BigInteger.valueOf(1_000_000L))
                                        .payingWith(ACCOUNT)
                                        .via(txn)
                                        .gas(gas)
                                        .hasAnyKnownStatus())))));
    }

    @HapiTest
    final Stream<DynamicTest> getEvmAddressAlias() {
        return hapiTest(withOps(
                aliasSetup(),
                GasBaseline.sweep(
                        "has/get-evm-address-alias",
                        gasLimits(25_000, 25_250, 26_250, 26_500, 27_500),
                        true,
                        (txn, gas) -> withLongZeroAddress(
                                ALIAS,
                                address -> contractCall(HRC632_CONTRACT, "getEvmAddressAliasCall", address)
                                        .via(txn)
                                        .gas(gas)
                                        .hasAnyKnownStatus()))));
    }

    @HapiTest
    final Stream<DynamicTest> getHederaAccountNumAlias() {
        return hapiTest(withOps(
                aliasSetup(),
                GasBaseline.sweep(
                        "has/get-hedera-account-num-alias",
                        gasLimits(25_000, 25_500, 26_500, 26_750, 27_700),
                        true,
                        (txn, gas) -> withAddressOfKey(
                                ALIAS,
                                address -> contractCall(HRC632_CONTRACT, "getHederaAccountNumAliasCall", address)
                                        .via(txn)
                                        .gas(gas)
                                        .hasAnyKnownStatus()))));
    }

    @HapiTest
    final Stream<DynamicTest> isValidAlias() {
        return hapiTest(withOps(
                aliasSetup(),
                GasBaseline.sweep(
                        "has/is-valid-alias",
                        gasLimits(25_000, 25_500, 26_500, 26_750, 27_250),
                        (txn, gas) -> withAddressOfKey(
                                ALIAS,
                                address -> contractCall(HRC632_CONTRACT, "isValidAliasCall", address)
                                        .via(txn)
                                        .gas(gas)
                                        .hasAnyKnownStatus()))));
    }

    @HapiTest
    final Stream<DynamicTest> setUnlimitedAutomaticAssociations() {
        final var accountId = new AtomicReference<AccountID>();
        return hapiTest(withOps(
                List.of(cryptoCreate(ACCOUNT)
                        .balance(100 * ONE_HUNDRED_HBARS)
                        .maxAutomaticTokenAssociations(0)
                        .exposingCreatedIdTo(accountId::set)),
                GasBaseline.sweep(
                        "has/set-unlimited-automatic-associations",
                        gasLimits(22_500, 25_000, 25_500, 25_550),
                        (txn, gas) -> doingContextual(spec -> allRunFor(
                                spec,
                                contractCallWithFunctionAbi(
                                                String.valueOf(accountId.get().getAccountNum()),
                                                getABIFor(FUNCTION, "setUnlimitedAutomaticAssociations", "HRC904"),
                                                true)
                                        .payingWith(ACCOUNT)
                                        .via(txn)
                                        .gas(gas)
                                        .hasAnyKnownStatus())))));
    }

    private static List<SpecOperation> aliasSetup() {
        return List.of(
                newKeyNamed(ALIAS).shape(SECP_256K1_SHAPE).generator(new RepeatableKeyGenerator()),
                cryptoTransfer(tinyBarsFromAccountToAlias(GENESIS, ALIAS, ONE_HUNDRED_HBARS)),
                doingContextual(spec -> updateSpecFor(spec, ALIAS)));
    }

    private static SpecOperation[] withOps(final List<SpecOperation> setup, final List<SpecOperation> cases) {
        final var all = new ArrayList<>(setup);
        all.addAll(cases);
        return all.toArray(SpecOperation[]::new);
    }
}
