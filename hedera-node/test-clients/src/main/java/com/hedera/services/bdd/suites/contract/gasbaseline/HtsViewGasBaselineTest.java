// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoApproveAllowance;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.grantTokenKyc;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.moving;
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
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Token Service (HTS) view functions, which are fixed price
 * and do not dispatch a transaction: the classic queries (called at {@code 0x167}) and the ERC-20, ERC-721 and HRC-719
 * views (called at the address of the token), all through the HTS wrapper contract. See {@link GasBaseline}.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HtsViewGasBaselineTest {
    static final String HTS_CONTRACT = "HtsGasBaselineContract";

    private static final String TREASURY = "htsViewTreasury";
    private static final String OWNER = "htsViewOwner";
    private static final String SPENDER = "htsViewSpender";
    private static final String OPERATOR = "htsViewOperator";
    private static final String FT = "htsViewFt";
    private static final String NFT = "htsViewNft";
    private static final String ADMIN_KEY = "htsViewAdminKey";
    private static final String KYC_KEY = "htsViewKycKey";
    private static final String FREEZE_KEY = "htsViewFreezeKey";
    private static final String SUPPLY_KEY = "htsViewSupplyKey";

    private static volatile Address ft;
    private static volatile Address nft;
    private static volatile Address owner;
    private static volatile Address spender;
    private static volatile Address operator;

    /**
     * A view function: the baseline name, the contract and function to call, its arguments, and the gas limit just
     * below what the system contract needs.
     */
    record ViewCall(
            String baseline,
            String contract,
            String function,
            Supplier<Object[]> args,
            long insufficientGas,
            Mask... masks) {}

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_CONTRACT));
        ops.add(contractCreate(HTS_CONTRACT).gas(5_000_000L));
        ops.add(cryptoCreate(TREASURY).balance(ONE_HUNDRED_HBARS));
        ops.add(cryptoCreate(OWNER)
                .balance(ONE_HUNDRED_HBARS)
                .maxAutomaticTokenAssociations(-1)
                .exposingCreatedIdTo(id -> owner = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(SPENDER).exposingCreatedIdTo(id -> spender = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(OPERATOR).exposingCreatedIdTo(id -> operator = idAsHeadlongAddress(id)));
        for (final var key : List.of(ADMIN_KEY, KYC_KEY, FREEZE_KEY, SUPPLY_KEY)) {
            ops.add(newKeyNamed(key));
        }
        ops.add(tokenCreate(FT)
                .treasury(TREASURY)
                .name("HtsViewFt")
                .symbol("HVF")
                .decimals(2)
                .initialSupply(1_000)
                .adminKey(ADMIN_KEY)
                .kycKey(KYC_KEY)
                .freezeKey(FREEZE_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> ft = address));
        ops.add(tokenCreate(NFT)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .name("HtsViewNft")
                .symbol("HVN")
                .initialSupply(0)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nft = address));
        ops.add(tokenAssociate(OWNER, FT, NFT));
        ops.add(grantTokenKyc(FT, OWNER));
        ops.add(mintToken(NFT, List.of(ByteString.copyFromUtf8("serial-1"))));
        ops.add(cryptoTransfer(
                moving(10, FT).between(TREASURY, OWNER), movingUnique(NFT, 1L).between(TREASURY, OWNER)));
        ops.add(cryptoApproveAllowance()
                .payingWith(OWNER)
                .addTokenAllowance(OWNER, FT, SPENDER, 5)
                .addNftAllowance(OWNER, NFT, SPENDER, false, List.of(1L))
                .addNftAllowance(OWNER, NFT, OPERATOR, true, List.of()));
        lifecycle.doAdhoc(ops.toArray(SpecOperation[]::new));
    }

    static SpecOperation call(final ViewCall view, final String txn, final long gas) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(view.contract(), view.function(), view.args().get())
                        .via(txn)
                        .gas(gas)
                        .hasAnyKnownStatus()));
    }

    private static Mask[] withCallDataGasMasked(final Mask[] masks) {
        final var all = new ArrayList<>(List.of(masks));
        all.add(Mask.CALL_DATA_GAS);
        return all.toArray(Mask[]::new);
    }

    private static List<SpecOperation> sweeps(final ViewCall view) {
        return GasBaseline.sweep(
                "hts/views/" + view.baseline(),
                new long[] {view.insufficientGas(), ENOUGH_GAS},
                // the token and account addresses in the call data differ from run to run
                withCallDataGasMasked(view.masks()),
                (txn, gas) -> call(view, txn, gas));
    }

    @HapiTest
    final Stream<DynamicTest> isFrozen() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "is-frozen", HTS_CONTRACT, "isFrozenCall", () -> new Object[] {ft, owner}, 25750))));
    }

    @HapiTest
    final Stream<DynamicTest> isKyc() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall("is-kyc", HTS_CONTRACT, "isKycCall", () -> new Object[] {ft, owner}, 26250))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenCustomFees() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-token-custom-fees",
                        HTS_CONTRACT,
                        "getTokenCustomFeesCall",
                        () -> new Object[] {ft},
                        25250,
                        Mask.OUTPUT))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenDefaultFreezeStatus() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-token-default-freeze-status",
                        HTS_CONTRACT,
                        "getTokenDefaultFreezeStatusCall",
                        () -> new Object[] {ft},
                        25250))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenDefaultKycStatus() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-token-default-kyc-status",
                        HTS_CONTRACT,
                        "getTokenDefaultKycStatusCall",
                        () -> new Object[] {ft},
                        25750))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenExpiryInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-token-expiry-info",
                        HTS_CONTRACT,
                        "getTokenExpiryInfoCall",
                        () -> new Object[] {ft},
                        25500,
                        Mask.OUTPUT))));
    }

    @HapiTest
    final Stream<DynamicTest> getFungibleTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-fungible-token-info",
                        HTS_CONTRACT,
                        "getFungibleTokenInfoCall",
                        () -> new Object[] {ft},
                        26250,
                        Mask.OUTPUT_SIZE))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-token-info",
                        HTS_CONTRACT,
                        "getTokenInfoCall",
                        () -> new Object[] {ft},
                        26000,
                        Mask.OUTPUT_SIZE))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenKey() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-token-key",
                        HTS_CONTRACT,
                        "getTokenKeyCall",
                        () -> new Object[] {ft, BigInteger.ONE},
                        25750,
                        Mask.OUTPUT))));
    }

    @HapiTest
    final Stream<DynamicTest> getNonFungibleTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-non-fungible-token-info",
                        HTS_CONTRACT,
                        "getNonFungibleTokenInfoCall",
                        () -> new Object[] {nft, 1L},
                        26500,
                        Mask.OUTPUT_SIZE))));
    }

    @HapiTest
    final Stream<DynamicTest> isToken() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall("is-token", HTS_CONTRACT, "isTokenCall", () -> new Object[] {ft}, 25500))));
    }

    @HapiTest
    final Stream<DynamicTest> getTokenType() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-token-type", HTS_CONTRACT, "getTokenTypeCall", () -> new Object[] {ft}, 25500))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20Name() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall("erc20-name", HTS_CONTRACT, "erc20NameCall", () -> new Object[] {ft}, 28000))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20Symbol() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall("erc20-symbol", HTS_CONTRACT, "erc20SymbolCall", () -> new Object[] {ft}, 27750))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20Decimals() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc20-decimals", HTS_CONTRACT, "erc20DecimalsCall", () -> new Object[] {ft}, 28000))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20TotalSupply() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc20-total-supply", HTS_CONTRACT, "erc20TotalSupplyCall", () -> new Object[] {ft}, 28250))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20BalanceOf() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc20-balance-of",
                        HTS_CONTRACT,
                        "erc20BalanceOfCall",
                        () -> new Object[] {ft, owner},
                        28000))));
    }

    @HapiTest
    final Stream<DynamicTest> erc20Allowance() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc20-allowance",
                        HTS_CONTRACT,
                        "erc20AllowanceCall",
                        () -> new Object[] {ft, owner, spender},
                        28500))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721TokenUri() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc721-token-uri",
                        HTS_CONTRACT,
                        "erc721TokenUriCall",
                        () -> new Object[] {nft, BigInteger.ONE},
                        28000))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721OwnerOf() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc721-owner-of",
                        HTS_CONTRACT,
                        "erc721OwnerOfCall",
                        () -> new Object[] {nft, BigInteger.ONE},
                        28000,
                        Mask.OUTPUT))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721GetApproved() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc721-get-approved",
                        HTS_CONTRACT,
                        "erc721GetApprovedCall",
                        () -> new Object[] {nft, BigInteger.ONE},
                        28250,
                        Mask.OUTPUT))));
    }

    @HapiTest
    final Stream<DynamicTest> erc721IsApprovedForAll() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "erc721-is-approved-for-all",
                        HTS_CONTRACT,
                        "erc721IsApprovedForAllCall",
                        () -> new Object[] {nft, owner, operator},
                        28500))));
    }

    @HapiTest
    final Stream<DynamicTest> hrc719IsAssociated() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "hrc719-is-associated",
                        HTS_CONTRACT,
                        "hrc719IsAssociatedCall",
                        () -> new Object[] {ft},
                        28250))));
    }

    @HapiTest
    final Stream<DynamicTest> allowance() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "allowance", HTS_CONTRACT, "allowanceCall", () -> new Object[] {ft, owner, spender}, 26750))));
    }

    @HapiTest
    final Stream<DynamicTest> getApproved() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "get-approved",
                        HTS_CONTRACT,
                        "getApprovedCall",
                        () -> new Object[] {nft, BigInteger.ONE},
                        26750,
                        Mask.OUTPUT))));
    }

    @HapiTest
    final Stream<DynamicTest> isApprovedForAll() {
        return hapiTest(withOps(
                List.of(),
                sweeps(new ViewCall(
                        "is-approved-for-all",
                        HTS_CONTRACT,
                        "isApprovedForAllCall",
                        () -> new Object[] {nft, owner, operator},
                        25750))));
    }
}
