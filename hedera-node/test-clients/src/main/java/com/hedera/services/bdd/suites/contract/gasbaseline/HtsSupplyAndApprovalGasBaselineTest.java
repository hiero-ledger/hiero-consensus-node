// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.keys.KeyShape.CONTRACT;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenUpdate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingUnique;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.contract.Utils.idAsHeadlongAddress;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.ENOUGH_GAS;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.withOps;

import com.esaulpaugh.headlong.abi.Address;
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Token Service (HTS) functions that dispatch a transaction
 * and change the state: mint, burn, associate, dissociate and the approvals, called through the HTS wrapper contract
 * at {@code 0x167} or at the address of the token. See {@link GasBaseline}.
 *
 * <p>The wrapper contract is the supply key of the tokens and the owner of the approved token and NFT serial, so that
 * its calls are signed by the contract.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HtsSupplyAndApprovalGasBaselineTest {
    private static final String HTS_CONTRACT = HtsViewGasBaselineTest.HTS_CONTRACT;

    private static final String TREASURY = "htsDispatchTreasury";
    private static final String SPENDER = "htsDispatchSpender";
    private static final String CONTRACT_KEY = "htsDispatchContractKey";
    private static final String SUPPLY_KEY = "htsDispatchSupplyKey";
    private static final String ADMIN_KEY = "htsDispatchAdminKey";
    private static final String FT = "htsDispatchFt";
    private static final String NFT = "htsDispatchNft";
    // Minting and burning change the total supply that their records show, so the burns have tokens of their own
    private static final String FT_TO_BURN = "htsDispatchFtToBurn";
    private static final String NFT_TO_BURN = "htsDispatchNftToBurn";
    private static final String FT_TO_ASSOCIATE = "htsDispatchFtToAssociate";
    private static final String FT_TO_DISSOCIATE = "htsDispatchFtToDissociate";

    // The tokens that the associations of many tokens and the HRC-719 associations change, one set for each function
    private static final List<String> ASSOCIATION_KEYS = List.of(
            "associateMany1", "associateMany2", "dissociateMany1", "dissociateMany2", "hrcAssociate", "hrcDissociate");
    private static final Map<String, Address> ASSOCIATION_TOKENS = new ConcurrentHashMap<>();

    private static volatile Address contract;
    private static volatile Address spender;
    private static volatile Address ft;
    private static volatile Address nft;
    private static volatile Address ftToBurn;
    private static volatile Address nftToBurn;
    private static volatile Address ftToAssociate;
    private static volatile Address ftToDissociate;

    /**
     * A function that dispatches a transaction: the baseline name, the contract and function to call, its arguments,
     * and the gas limit just below what the system contract needs.
     */
    record DispatchCall(
            String baseline, String function, Supplier<Object[]> args, long insufficientGas, Mask... masks) {}

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_CONTRACT));
        ops.add(contractCreate(HTS_CONTRACT).gas(5_000_000L).exposingAddressTo(address -> contract = address));
        ops.add(cryptoCreate(TREASURY).balance(ONE_HUNDRED_HBARS));
        ops.add(cryptoCreate(SPENDER).exposingCreatedIdTo(id -> spender = idAsHeadlongAddress(id)));
        ops.add(newKeyNamed(CONTRACT_KEY).shape(CONTRACT.signedWith(HTS_CONTRACT)));
        ops.add(newKeyNamed(SUPPLY_KEY));
        ops.add(newKeyNamed(ADMIN_KEY));
        // The supply key is a regular key while the NFTs are minted, and the contract after that
        ops.add(tokenCreate(FT)
                .treasury(TREASURY)
                .initialSupply(1_000)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> ft = address));
        ops.add(tokenCreate(NFT)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nft = address));
        ops.add(tokenCreate(FT_TO_BURN)
                .treasury(TREASURY)
                .initialSupply(1_000)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> ftToBurn = address));
        ops.add(tokenCreate(NFT_TO_BURN)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nftToBurn = address));
        for (final var key : ASSOCIATION_KEYS) {
            ops.add(tokenCreate("htsDispatchFt-" + key)
                    .treasury(TREASURY)
                    .exposingAddressTo(address -> ASSOCIATION_TOKENS.put(key, address)));
        }
        ops.add(tokenCreate(FT_TO_ASSOCIATE).treasury(TREASURY).exposingAddressTo(address -> ftToAssociate = address));
        ops.add(tokenCreate(FT_TO_DISSOCIATE)
                .treasury(TREASURY)
                .exposingAddressTo(address -> ftToDissociate = address));
        ops.add(mintToken(
                NFT,
                List.of(
                        ByteString.copyFromUtf8("serial-1"),
                        ByteString.copyFromUtf8("serial-2"),
                        ByteString.copyFromUtf8("serial-3"))));
        ops.add(mintToken(
                NFT_TO_BURN,
                List.of(
                        ByteString.copyFromUtf8("serial-1"),
                        ByteString.copyFromUtf8("serial-2"),
                        ByteString.copyFromUtf8("serial-3"))));
        ops.add(tokenUpdate(FT_TO_BURN).supplyKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(NFT_TO_BURN).supplyKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(FT).supplyKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(NFT).supplyKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        // The contract associates itself with the tokens it owns or approves, and receives serial 3 of the NFT
        ops.add(doingContextual(spec -> allRunFor(
                spec,
                associate(contract, ft),
                associate(contract, nft),
                associate(contract, ftToDissociate),
                associate(contract, ASSOCIATION_TOKENS.get("dissociateMany1")),
                associate(contract, ASSOCIATION_TOKENS.get("dissociateMany2")),
                associate(contract, ASSOCIATION_TOKENS.get("hrcDissociate")),
                cryptoTransfer(movingUnique(NFT, 3L).between(TREASURY, HTS_CONTRACT)))));
        lifecycle.doAdhoc(ops.toArray(SpecOperation[]::new));
    }

    private static SpecOperation associate(final Address account, final Address token) {
        return contractCall(HTS_CONTRACT, "associateTokenCall", account, token).gas(ENOUGH_GAS);
    }

    static SpecOperation call(final DispatchCall call, final String txn, final long gas) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(HTS_CONTRACT, call.function(), call.args().get())
                        .via(txn)
                        .gas(gas)
                        .hasAnyKnownStatus()));
    }

    private static Mask[] withCallDataGasMasked(final Mask[] masks) {
        final var all = new ArrayList<>(List.of(masks));
        all.add(Mask.CALL_DATA_GAS);
        return all.toArray(Mask[]::new);
    }

    static List<SpecOperation> sweeps(final DispatchCall call) {
        return GasBaseline.sweep(
                "hts/dispatch/" + call.baseline(),
                new long[] {call.insufficientGas(), ENOUGH_GAS},
                withCallDataGasMasked(call.masks()),
                (txn, gas) -> call(call, txn, gas));
    }

    @HapiTest
    final Stream<DynamicTest> mintTokenFunction() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "mint-token",
                        "mintTokenCall",
                        () -> new Object[] {ft, BigInteger.TEN, new byte[0][]},
                        41000))));
    }

    @HapiTest
    final Stream<DynamicTest> mintNft() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "mint-nft",
                        "mintTokenCall",
                        () -> new Object[] {nft, BigInteger.ZERO, new byte[][] {"minted".getBytes()}},
                        313500))));
    }

    @HapiTest
    final Stream<DynamicTest> burnToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "burn-token",
                        "burnTokenCall",
                        () -> new Object[] {ftToBurn, BigInteger.TEN, new long[0]},
                        41000))));
    }

    @HapiTest
    final Stream<DynamicTest> burnNft() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "burn-nft",
                        "burnTokenCall",
                        () -> new Object[] {nftToBurn, BigInteger.ZERO, new long[] {1L}},
                        41000))));
    }

    @HapiTest
    final Stream<DynamicTest> associateToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "associate-token",
                        "associateTokenCall",
                        () -> new Object[] {contract, ftToAssociate},
                        740000))));
    }

    @HapiTest
    final Stream<DynamicTest> dissociateToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "dissociate-token",
                        "dissociateTokenCall",
                        () -> new Object[] {contract, ftToDissociate},
                        740000))));
    }

    @HapiTest
    final Stream<DynamicTest> approve() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "approve",
                        "approveCall",
                        () -> new Object[] {ft, spender, BigInteger.valueOf(5)},
                        740000,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> approveNft() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "approve-nft",
                        "approveNFTCall",
                        () -> new Object[] {nft, spender, BigInteger.valueOf(3)},
                        740000,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> setApprovalForAll() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "set-approval-for-all",
                        "setApprovalForAllCall",
                        () -> new Object[] {nft, spender, true},
                        740000,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20Approve() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "erc20-approve",
                        "erc20ApproveCall",
                        () -> new Object[] {ft, spender, BigInteger.valueOf(6)},
                        743000,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721Approve() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "erc721-approve",
                        "erc721ApproveCall",
                        () -> new Object[] {nft, spender, BigInteger.valueOf(3)},
                        742000,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721SetApprovalForAll() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "erc721-set-approval-for-all",
                        "erc721SetApprovalForAllCall",
                        () -> new Object[] {nft, spender, false},
                        743000,
                        Mask.LOGS))));
    }

    @HapiTest
    final Stream<DynamicTest> associateTokens() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "associate-tokens",
                        "associateTokensCall",
                        () -> new Object[] {
                            contract,
                            new Address[] {
                                ASSOCIATION_TOKENS.get("associateMany1"), ASSOCIATION_TOKENS.get("associateMany2")
                            }
                        },
                        1456000))));
    }

    @HapiTest
    final Stream<DynamicTest> dissociateTokens() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "dissociate-tokens",
                        "dissociateTokensCall",
                        () -> new Object[] {
                            contract,
                            new Address[] {
                                ASSOCIATION_TOKENS.get("dissociateMany1"), ASSOCIATION_TOKENS.get("dissociateMany2")
                            }
                        },
                        1456000))));
    }

    @HapiTest
    final Stream<DynamicTest> hrc719Associate() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "hrc719-associate",
                        "hrc719AssociateCall",
                        () -> new Object[] {ASSOCIATION_TOKENS.get("hrcAssociate")},
                        742000))));
    }

    @HapiTest
    final Stream<DynamicTest> hrc719Dissociate() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new DispatchCall(
                        "hrc719-dissociate",
                        "hrc719DissociateCall",
                        () -> new Object[] {ASSOCIATION_TOKENS.get("hrcDissociate")},
                        744000))));
    }
}
