// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.node.app.hapi.utils.EthSigsUtils.recoverAddressFromPrivateKey;
import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoApproveAllowance;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.contract.HapiParserUtil.asHeadlongAddress;
import static com.hedera.services.bdd.spec.transactions.token.CustomFeeSpecs.fixedHbarFee;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.moving;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingHbar;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingUnique;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.getEcdsaPrivateKeyFromSpec;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HBAR;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.SECP_256K1_SHAPE;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Token Service (HTS) transfers: the classic functions
 * (called at {@code 0x167}), and the ERC-20 and ERC-721 functions (called at the address of the token), all through
 * the HTS wrapper contract. See {@link GasBaseline}.
 *
 * <p>The wrapper contract is the sender of the transfers, or the spender of an allowance of another account. The
 * transfers to an account that is not yet associated with the token (and has free auto-associations) have a gas of
 * their own, because the auto-association is charged after the transfer is dispatched.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HtsTransferGasBaselineTest {
    private static final String HTS_CONTRACT = HtsViewGasBaselineTest.HTS_CONTRACT;

    private static final String TREASURY = "htsTransferTreasury";
    private static final String RECEIVER = "htsTransferReceiver";
    private static final String OWNER = "htsTransferOwner";
    private static final String AUTO_RECEIVER_1 = "htsTransferAutoReceiver1";
    private static final String AUTO_RECEIVER_2 = "htsTransferAutoReceiver2";
    private static final String AUTO_RECEIVER_3 = "htsTransferAutoReceiver3";
    private static final String SUPPLY_KEY = "htsTransferSupplyKey";
    private static final String FT = "htsTransferFt";
    private static final String NFT = "htsTransferNft";
    private static final String FT_AUTO_1 = "htsTransferFtAuto1";
    private static final String FT_AUTO_2 = "htsTransferFtAuto2";
    private static final String NFT_AUTO = "htsTransferNftAuto";
    private static final String COLLECTOR = "htsTransferCollector";
    private static final String FT_FEE = "htsTransferFtFee";
    private static final String NFT_FEE = "htsTransferNftFee";
    private static final String NEW_ACCOUNT_KEY = "htsTransferNewAccountKey";

    private static volatile Address contract;
    private static volatile Address receiver;
    private static volatile Address owner;
    private static volatile Address autoReceiver1;
    private static volatile Address autoReceiver2;
    private static volatile Address autoReceiver3;
    private static volatile Address ft;
    private static volatile Address nft;
    private static volatile Address ftAuto1;
    private static volatile Address ftAuto2;
    private static volatile Address nftAuto;
    private static volatile Address ftFee;
    private static volatile Address nftFee;

    /**
     * A transfer: the baseline name, the function to call, its arguments, the gas limits to call with (the limits
     * below what the system contract needs, then {@link GasBaseline#ENOUGH_GAS}).
     */
    record TransferCall(String baseline, String function, Supplier<Object[]> args, long[] gasLimits) {}

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_CONTRACT));
        ops.add(contractCreate(HTS_CONTRACT).gas(5_000_000L).exposingAddressTo(address -> contract = address));
        ops.add(cryptoCreate(TREASURY).balance(ONE_HUNDRED_HBARS));
        ops.add(cryptoCreate(RECEIVER).exposingCreatedIdTo(id -> receiver = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(OWNER)
                .balance(ONE_HUNDRED_HBARS)
                .exposingCreatedIdTo(id -> owner = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(AUTO_RECEIVER_1)
                .maxAutomaticTokenAssociations(-1)
                .exposingCreatedIdTo(id -> autoReceiver1 = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(AUTO_RECEIVER_2)
                .maxAutomaticTokenAssociations(-1)
                .exposingCreatedIdTo(id -> autoReceiver2 = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(AUTO_RECEIVER_3)
                .maxAutomaticTokenAssociations(-1)
                .exposingCreatedIdTo(id -> autoReceiver3 = idAsHeadlongAddress(id)));
        ops.add(newKeyNamed(SUPPLY_KEY));
        ops.add(tokenCreate(FT).treasury(TREASURY).initialSupply(10_000).exposingAddressTo(address -> ft = address));
        ops.add(tokenCreate(NFT)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nft = address));
        ops.add(tokenCreate(FT_AUTO_1)
                .treasury(TREASURY)
                .initialSupply(10_000)
                .exposingAddressTo(address -> ftAuto1 = address));
        ops.add(tokenCreate(FT_AUTO_2)
                .treasury(TREASURY)
                .initialSupply(10_000)
                .exposingAddressTo(address -> ftAuto2 = address));
        ops.add(tokenCreate(NFT_AUTO)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nftAuto = address));
        ops.add(cryptoCreate(COLLECTOR));
        // Transfers of these tokens charge a fixed fee of hbar to the sender
        ops.add(tokenCreate(FT_FEE)
                .treasury(TREASURY)
                .initialSupply(10_000)
                .withCustom(fixedHbarFee(1, COLLECTOR))
                .exposingAddressTo(address -> ftFee = address));
        ops.add(tokenCreate(NFT_FEE)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .supplyKey(SUPPLY_KEY)
                .withCustom(fixedHbarFee(1, COLLECTOR))
                .exposingAddressTo(address -> nftFee = address));
        ops.add(mintToken(NFT_FEE, List.of(ByteString.copyFromUtf8("serial-1"))));
        ops.add(mintToken(
                NFT,
                List.of(
                        ByteString.copyFromUtf8("serial-1"),
                        ByteString.copyFromUtf8("serial-2"),
                        ByteString.copyFromUtf8("serial-3"),
                        ByteString.copyFromUtf8("serial-4"))));
        ops.add(mintToken(NFT_AUTO, List.of(ByteString.copyFromUtf8("serial-1"))));
        ops.add(tokenAssociate(RECEIVER, FT, NFT, FT_FEE, NFT_FEE));
        ops.add(tokenAssociate(OWNER, FT, NFT));
        // The contract associates itself with the tokens it sends
        ops.add(doingContextual(spec -> allRunFor(
                spec,
                associate(FT),
                associate(NFT),
                associate(FT_AUTO_1),
                associate(FT_AUTO_2),
                associate(NFT_AUTO),
                associate(FT_FEE),
                associate(NFT_FEE))));
        ops.add(cryptoTransfer(
                movingHbar(10 * ONE_HBAR).between(TREASURY, HTS_CONTRACT),
                moving(5_000, FT).between(TREASURY, HTS_CONTRACT),
                moving(1_000, FT).between(TREASURY, OWNER),
                moving(1_000, FT_AUTO_1).between(TREASURY, HTS_CONTRACT),
                moving(1_000, FT_AUTO_2).between(TREASURY, HTS_CONTRACT),
                movingUnique(NFT, 1L, 2L, 4L).between(TREASURY, HTS_CONTRACT),
                movingUnique(NFT, 3L).between(TREASURY, OWNER),
                movingUnique(NFT_AUTO, 1L).between(TREASURY, HTS_CONTRACT),
                moving(1_000, FT_FEE).between(TREASURY, HTS_CONTRACT),
                movingUnique(NFT_FEE, 1L).between(TREASURY, HTS_CONTRACT)));
        // The contract can spend the tokens of the owner
        ops.add(cryptoApproveAllowance()
                .payingWith(OWNER)
                .addTokenAllowance(OWNER, FT, HTS_CONTRACT, 1_000)
                .addNftAllowance(OWNER, NFT, HTS_CONTRACT, true, List.of()));
        lifecycle.doAdhoc(ops.toArray(SpecOperation[]::new));
    }

    private static SpecOperation associate(final String token) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(
                                HTS_CONTRACT,
                                "associateTokenCall",
                                contract,
                                idAsHeadlongAddress(spec.registry().getTokenID(token)))
                        .gas(ENOUGH_GAS)));
    }

    private static Tuple accountAmount(final Address account, final long amount) {
        return Tuple.of(account, amount);
    }

    private static Tuple accountAmountV2(final Address account, final long amount) {
        return Tuple.of(account, amount, false);
    }

    static SpecOperation call(final TransferCall call, final String txn, final long gas) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(HTS_CONTRACT, call.function(), call.args().get())
                        .via(txn)
                        .gas(gas)
                        .hasAnyKnownStatus()));
    }

    // The token and account addresses in the call data differ from run to run, and so do the numbers in the events
    private static final Mask[] MASKS = {Mask.CALL_DATA_GAS, Mask.LOGS};

    private static List<SpecOperation> newAccountAddress(final AtomicReference<Address> address) {
        return List.of(
                newKeyNamed(NEW_ACCOUNT_KEY).shape(SECP_256K1_SHAPE),
                doingContextual(spec -> address.set(asHeadlongAddress(
                        recoverAddressFromPrivateKey(getEcdsaPrivateKeyFromSpec(spec, NEW_ACCOUNT_KEY))))));
    }

    private static List<SpecOperation> sweeps(final TransferCall call) {
        return GasBaseline.sweep(
                "hts/transfers/" + call.baseline(), call.gasLimits(), MASKS, (txn, gas) -> call(call, txn, gas));
    }

    @HapiTest
    final Stream<DynamicTest> cryptoTransferFunction() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "crypto-transfer",
                        "cryptoTransferCall",
                        () -> new Object[] {
                            new Tuple[] {
                                Tuple.of(
                                        ft,
                                        new Tuple[] {accountAmount(contract, -5), accountAmount(receiver, 5)},
                                        new Tuple[0])
                            }
                        },
                        new long[] {44000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> cryptoTransferV2() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "crypto-transfer-v2",
                        "cryptoTransferV2Call",
                        () -> new Object[] {
                            Tuple.singleton(new Tuple[] {accountAmountV2(contract, -1), accountAmountV2(receiver, 1)}),
                            new Tuple[] {
                                Tuple.of(
                                        ft,
                                        new Tuple[] {accountAmountV2(contract, -5), accountAmountV2(receiver, 5)},
                                        new Tuple[0])
                            }
                        },
                        new long[] {49000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferTokens() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-tokens",
                        "transferTokensCall",
                        () -> new Object[] {ft, new Address[] {contract, receiver}, new long[] {-5, 5}},
                        new long[] {43000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-token",
                        "transferTokenCall",
                        () -> new Object[] {ft, contract, receiver, 5L},
                        new long[] {40500, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferNfts() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-nfts",
                        "transferNFTsCall",
                        () -> new Object[] {nft, new Address[] {contract}, new Address[] {receiver}, new long[] {2L}},
                        new long[] {43000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferNft() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-nft",
                        "transferNFTCall",
                        () -> new Object[] {nft, contract, receiver, 1L},
                        new long[] {40000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferFrom() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-from",
                        "transferFromCall",
                        () -> new Object[] {ft, owner, receiver, BigInteger.valueOf(5)},
                        new long[] {40000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferFromNft() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-from-nft",
                        "transferFromNFTCall",
                        () -> new Object[] {nft, owner, receiver, BigInteger.valueOf(3)},
                        new long[] {40000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20Transfer() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "erc20-transfer",
                        "erc20TransferCall",
                        () -> new Object[] {ft, receiver, BigInteger.valueOf(5)},
                        new long[] {43000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20TransferFrom() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "erc20-transfer-from",
                        "erc20TransferFromCall",
                        () -> new Object[] {ft, owner, receiver, BigInteger.valueOf(5)},
                        new long[] {43000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721TransferFrom() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "erc721-transfer-from",
                        "erc721TransferFromCall",
                        () -> new Object[] {nft, contract, receiver, BigInteger.valueOf(4)},
                        new long[] {43000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferTokenAutoAssociation() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-token-auto-association",
                        "transferTokenCall",
                        () -> new Object[] {ftAuto1, contract, autoReceiver1, 5L},
                        new long[] {27000, 755000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20TransferAutoAssociation() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "erc20-transfer-auto-association",
                        "erc20TransferCall",
                        () -> new Object[] {ftAuto2, autoReceiver2, BigInteger.valueOf(5)},
                        new long[] {28500, 755000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721TransferFromAutoAssociation() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "erc721-transfer-from-auto-association",
                        "erc721TransferFromCall",
                        () -> new Object[] {nftAuto, contract, autoReceiver3, BigInteger.ONE},
                        new long[] {28500, 755000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferTokenCustomFees() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-token-custom-fees",
                        "transferTokenCall",
                        () -> new Object[] {ftFee, contract, receiver, 5L},
                        new long[] {55500, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferNftCustomFees() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new TransferCall(
                        "transfer-nft-custom-fees",
                        "transferNFTCall",
                        () -> new Object[] {nftFee, contract, receiver, 1L},
                        new long[] {54000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> cryptoTransferV2LazyCreation() {
        final var newAccount = new AtomicReference<Address>();
        return hapiTest(withOps(
                newAccountAddress(newAccount),
                sweeps(new TransferCall(
                        "crypto-transfer-v2-lazy-creation",
                        "cryptoTransferV2Call",
                        () -> new Object[] {
                            Tuple.singleton(
                                    new Tuple[] {accountAmountV2(contract, -1), accountAmountV2(newAccount.get(), 1)}),
                            new Tuple[0]
                        },
                        new long[] {746000, ENOUGH_GAS}))));
    }

    @HapiTest
    final Stream<DynamicTest> transferTokenLazyCreation() {
        final var newAccount = new AtomicReference<Address>();
        return hapiTest(withOps(
                newAccountAddress(newAccount),
                sweeps(new TransferCall(
                        "transfer-token-lazy-creation",
                        "transferTokenCall",
                        () -> new Object[] {ft, contract, newAccount.get(), 5L},
                        new long[] {1450000, ENOUGH_GAS}))));
    }
}
