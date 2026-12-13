// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.keys.KeyShape.CONTRACT;
import static com.hedera.services.bdd.spec.keys.KeyShape.SIMPLE;
import static com.hedera.services.bdd.spec.keys.KeyShape.sigs;
import static com.hedera.services.bdd.spec.keys.KeyShape.threshOf;
import static com.hedera.services.bdd.spec.keys.SigControl.ON;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenUpdate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.contract.HapiParserUtil.asHeadlongAddress;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.moving;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.contract.Utils.idAsHeadlongAddress;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.ENOUGH_GAS;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.withOps;

import com.esaulpaugh.headlong.abi.Address;
import com.esaulpaugh.headlong.abi.Tuple;
import com.google.protobuf.ByteString;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.Mask;
import com.hederahashgraph.api.proto.java.TokenType;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Token Service (HTS) system contract functions at
 * {@code 0x16c}, called through {@code Hts16cGasBaselineContract}. Covers all {@code 0x16c}-only functions (token
 * creation {@code WITH_METADATA}, V2/metadata views, and metadata/key updates) plus a sample of shared functions
 * (one view, one dispatching call, one transfer). See {@link GasBaseline}.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class Hts16cGasBaselineTest {
    private static final String HTS_16C_CONTRACT = "Hts16cGasBaselineContract";

    private static final Address ZERO_ADDRESS = asHeadlongAddress(new byte[20]);
    private static final BigInteger SUPPLY_KEY_TYPE = BigInteger.valueOf(0x10);
    private static final BigInteger METADATA_KEY_TYPE = BigInteger.valueOf(128);
    private static final long ENOUGH_VALUE = 30 * ONE_HBAR;
    private static final byte[] INITIAL_METADATA = "initial-metadata".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UPDATED_METADATA = "updated-metadata".getBytes(StandardCharsets.UTF_8);

    private static final String TREASURY = "hts16cTreasury";
    private static final String RECEIVER = "hts16cReceiver";
    private static final String ADMIN_KEY = "hts16cAdminKey";
    private static final String FREEZE_KEY = "hts16cFreezeKey";
    private static final String PAUSE_KEY = "hts16cPauseKey";
    private static final String SUPPLY_KEY = "hts16cSupplyKey";
    private static final String METADATA_KEY = "hts16cMetadataKey";
    private static final String CONTRACT_KEY = "hts16cContractKey";
    private static final String CONTRACT_OR_ADMIN_KEY = "hts16cContractOrAdminKey";

    private static final String FT = "hts16cFt";
    private static final String NFT = "hts16cNft";
    private static final String FT_TO_UPDATE = "hts16cFtToUpdate";
    private static final String NFT_TO_UPDATE = "hts16cNftToUpdate";
    private static final String FT_TO_PAUSE = "hts16cFtToPause";

    private static volatile Address contract;
    private static volatile Address receiver;
    private static volatile Address ft;
    private static volatile Address nft;
    private static volatile Address ftToUpdate;
    private static volatile Address nftToUpdate;
    private static volatile Address ftToPause;

    record Call16c(
            String baseline,
            String function,
            Supplier<Object[]> args,
            long insufficientGas,
            long value,
            Mask... masks) {}

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_16C_CONTRACT));
        ops.add(contractCreate(HTS_16C_CONTRACT).gas(5_000_000L).exposingAddressTo(address -> contract = address));
        ops.add(cryptoCreate(TREASURY).balance(ONE_HUNDRED_HBARS));
        ops.add(cryptoCreate(RECEIVER).exposingCreatedIdTo(id -> receiver = idAsHeadlongAddress(id)));
        ops.add(newKeyNamed(CONTRACT_KEY).shape(CONTRACT.signedWith(HTS_16C_CONTRACT)));
        ops.add(newKeyNamed(CONTRACT_OR_ADMIN_KEY)
                .shape(threshOf(1, SIMPLE, CONTRACT).signedWith(sigs(ON, HTS_16C_CONTRACT))));
        for (final var key : List.of(ADMIN_KEY, FREEZE_KEY, PAUSE_KEY, SUPPLY_KEY, METADATA_KEY)) {
            ops.add(newKeyNamed(key));
        }
        ops.add(tokenCreate(FT)
                .treasury(TREASURY)
                .name("Hts16cFt")
                .symbol("H16F")
                .decimals(2)
                .initialSupply(1_000)
                .adminKey(ADMIN_KEY)
                .freezeKey(FREEZE_KEY)
                .pauseKey(PAUSE_KEY)
                .metadataKey(METADATA_KEY)
                .metaData("ft-metadata")
                .exposingAddressTo(address -> ft = address));
        ops.add(tokenCreate(NFT)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .name("Hts16cNft")
                .symbol("H16N")
                .initialSupply(0)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .metadataKey(METADATA_KEY)
                .metaData("nft-metadata")
                .exposingAddressTo(address -> nft = address));
        ops.add(mintToken(NFT, List.of(ByteString.copyFromUtf8("serial-1"))));
        ops.add(tokenAssociate(HTS_16C_CONTRACT, FT));
        ops.add(tokenAssociate(RECEIVER, FT));
        ops.add(cryptoTransfer(moving(100, FT).between(TREASURY, HTS_16C_CONTRACT)));

        ops.add(tokenCreate(FT_TO_UPDATE)
                .treasury(TREASURY)
                .adminKey(ADMIN_KEY)
                .metadataKey(METADATA_KEY)
                .metaData("ft-update-metadata")
                .exposingAddressTo(address -> ftToUpdate = address));
        ops.add(tokenUpdate(FT_TO_UPDATE)
                .adminKey(CONTRACT_OR_ADMIN_KEY)
                .metadataKey(CONTRACT_KEY)
                .signedByPayerAnd(ADMIN_KEY, CONTRACT_OR_ADMIN_KEY));

        ops.add(tokenCreate(NFT_TO_UPDATE)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .metadataKey(METADATA_KEY)
                .exposingAddressTo(address -> nftToUpdate = address));
        ops.add(mintToken(NFT_TO_UPDATE, List.of(ByteString.copyFromUtf8("serial-1"))));
        ops.add(tokenUpdate(NFT_TO_UPDATE).metadataKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));

        ops.add(tokenCreate(FT_TO_PAUSE)
                .treasury(TREASURY)
                .adminKey(ADMIN_KEY)
                .pauseKey(PAUSE_KEY)
                .exposingAddressTo(address -> ftToPause = address));
        ops.add(tokenUpdate(FT_TO_PAUSE).pauseKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));

        lifecycle.doAdhoc(ops.toArray(SpecOperation[]::new));
    }

    private static Tuple keyValue(final Address contractAddress) {
        return Tuple.from(false, contractAddress, new byte[0], new byte[0], ZERO_ADDRESS);
    }

    private static Tuple supplyKey() {
        return Tuple.of(SUPPLY_KEY_TYPE, keyValue(contract));
    }

    private static Tuple tokenWithMetadata(final String name, final String symbol, final Tuple... keys) {
        return Tuple.from(
                name,
                symbol,
                contract,
                "created by the 0x16c gas baseline",
                false,
                0L,
                false,
                keys,
                Tuple.of(0L, contract, 8_000_000L),
                INITIAL_METADATA);
    }

    private static Tuple fixedFeeV2() {
        return Tuple.from(1L, ZERO_ADDRESS, true, false, contract);
    }

    private static Tuple fractionalFeeV2() {
        return Tuple.from(1L, 100L, 1L, 10L, false, contract);
    }

    private static Tuple royaltyFeeV2() {
        return Tuple.from(1L, 10L, 0L, ZERO_ADDRESS, false, contract);
    }

    private static SpecOperation call(final Call16c call, final String txn, final long gas) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(HTS_16C_CONTRACT, call.function(), call.args().get())
                        .sending(call.value())
                        .via(txn)
                        .gas(gas)
                        .hasAnyKnownStatus()));
    }

    private static Mask[] withCallDataGasMasked(final Mask[] masks) {
        final var all = new ArrayList<>(List.of(masks));
        all.add(Mask.CALL_DATA_GAS);
        return all.toArray(Mask[]::new);
    }

    private static List<SpecOperation> sweeps(final Call16c call) {
        return GasBaseline.sweep(
                "hts-16c/" + call.baseline(),
                new long[] {call.insufficientGas(), ENOUGH_GAS},
                withCallDataGasMasked(call.masks()),
                (txn, gas) -> call(call, txn, gas));
    }

    // Create (WITH_METADATA)

    @HapiTest
    final Stream<DynamicTest> createFungibleToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "create/create-fungible-token",
                        "createFungibleTokenCall",
                        () -> new Object[] {tokenWithMetadata("Fungible16c", "F16C"), 1_000L, 2},
                        164_000L,
                        ENOUGH_VALUE,
                        Mask.OUTPUT,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> createFungibleTokenWithCustomFees() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "create/create-fungible-token-with-custom-fees",
                        "createFungibleTokenWithCustomFeesCall",
                        () -> new Object[] {
                            tokenWithMetadata("FungibleFees16c", "FF16"),
                            1_000L,
                            2,
                            new Tuple[] {fixedFeeV2()},
                            new Tuple[] {fractionalFeeV2()}
                        },
                        170_000L,
                        ENOUGH_VALUE,
                        Mask.OUTPUT,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> createNonFungibleToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "create/create-non-fungible-token",
                        "createNonFungibleTokenCall",
                        () -> new Object[] {tokenWithMetadata("NonFungible16c", "N16C", supplyKey())},
                        168_000L,
                        ENOUGH_VALUE,
                        Mask.OUTPUT,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> createNonFungibleTokenWithCustomFees() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "create/create-non-fungible-token-with-custom-fees",
                        "createNonFungibleTokenWithCustomFeesCall",
                        () -> new Object[] {
                            tokenWithMetadata("NonFungibleFees16c", "NF16", supplyKey()),
                            new Tuple[] {fixedFeeV2()},
                            new Tuple[] {royaltyFeeV2()}
                        },
                        172_000L,
                        ENOUGH_VALUE,
                        Mask.OUTPUT,
                        Mask.LOGS))));
    }

    // Views

    @HapiTest
    final Stream<DynamicTest> getTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "views/get-token-info",
                        "getTokenInfoCall",
                        () -> new Object[] {ft},
                        26_000L,
                        0L,
                        Mask.OUTPUT_SIZE))));
    }

    @HapiTest
    final Stream<DynamicTest> getFungibleTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "views/get-fungible-token-info",
                        "getFungibleTokenInfoCall",
                        () -> new Object[] {ft},
                        26_250L,
                        0L,
                        Mask.OUTPUT_SIZE))));
    }

    @HapiTest
    final Stream<DynamicTest> getNonFungibleTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "views/get-non-fungible-token-info",
                        "getNonFungibleTokenInfoCall",
                        () -> new Object[] {nft, 1L},
                        26_250L,
                        0L,
                        Mask.OUTPUT_SIZE))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenKey() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "views/get-token-key",
                        "getTokenKeyCall",
                        () -> new Object[] {ft, METADATA_KEY_TYPE},
                        25_500L,
                        0L,
                        Mask.OUTPUT))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenType() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c("views/get-token-type", "getTokenTypeCall", () -> new Object[] {ft}, 25_250L, 0L))));
    }

    // Updates

    @HapiTest
    final Stream<DynamicTest> updateTokenKeys() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "updates/update-token-keys",
                        "updateTokenKeysCall",
                        () -> new Object[] {ftToUpdate, new Tuple[] {Tuple.of(METADATA_KEY_TYPE, keyValue(contract))}},
                        43_500L,
                        0L))));
    }

    @HapiTest
    final Stream<DynamicTest> updateTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "updates/update-token-info",
                        "updateTokenInfoCall",
                        () -> new Object[] {
                            ftToUpdate,
                            Tuple.from(
                                    "Updated16c",
                                    "U16C",
                                    ZERO_ADDRESS,
                                    "updated memo",
                                    false,
                                    0L,
                                    false,
                                    new Tuple[0],
                                    Tuple.of(0L, ZERO_ADDRESS, 0L),
                                    UPDATED_METADATA)
                        },
                        46_000L,
                        0L))));
    }

    @HapiTest
    final Stream<DynamicTest> updateNFTsMetadata() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "updates/update-nfts-metadata",
                        "updateNFTsMetadataCall",
                        () -> new Object[] {nftToUpdate, new long[] {1L}, UPDATED_METADATA},
                        41_000L,
                        0L))));
    }

    // Shared sample at 0x16c (one view, one dispatching call, one transfer)

    @HapiTest
    final Stream<DynamicTest> isFrozen() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "shared/is-frozen", "isFrozenCall", () -> new Object[] {ft, contract}, 25_250L, 0L))));
    }

    @HapiTest
    final Stream<DynamicTest> pauseToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "shared/pause-token", "pauseTokenCall", () -> new Object[] {ftToPause}, 38_000L, 0L))));
    }

    @HapiTest
    final Stream<DynamicTest> transferToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new Call16c(
                        "shared/transfer-token",
                        "transferTokenCall",
                        () -> new Object[] {ft, contract, receiver, 1L},
                        38_000L,
                        0L))));
    }
}
