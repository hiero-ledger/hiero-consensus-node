// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.keys.KeyShape.CONTRACT;
import static com.hedera.services.bdd.spec.keys.KeyShape.SIMPLE;
import static com.hedera.services.bdd.spec.keys.KeyShape.sigs;
import static com.hedera.services.bdd.spec.keys.KeyShape.threshOf;
import static com.hedera.services.bdd.spec.keys.SigControl.ON;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.grantTokenKyc;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenUpdate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.moving;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingUnique;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.contract.Utils.idAsHeadlongAddress;
import static com.hedera.services.bdd.suites.contract.gasbaseline.GasBaseline.withOps;

import com.esaulpaugh.headlong.abi.Address;
import com.google.protobuf.ByteString;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.HapiTestLifecycle;
import com.hedera.services.bdd.junit.support.TestLifecycle;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.suites.contract.gasbaseline.HtsSupplyAndApprovalGasBaselineTest.DispatchCall;
import com.hederahashgraph.api.proto.java.TokenType;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Baseline of the gas used and of the records of the Hedera Token Service (HTS) functions that dispatch a transaction
 * to manage a token: wipe, freeze, unfreeze, grant and revoke KYC, pause, unpause and delete, called through the HTS
 * wrapper contract at {@code 0x167}. See {@link GasBaseline}.
 *
 * <p>The wrapper contract is the freeze, KYC, pause and wipe key of the tokens, and an admin key of the token to delete, so that its calls are signed by
 * the contract. The calls change the state in the order of {@link #CALLS}: for example the account is frozen before it
 * is unfrozen.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HtsTokenManagementGasBaselineTest {
    private static final String HTS_CONTRACT = HtsViewGasBaselineTest.HTS_CONTRACT;

    private static final String TREASURY = "htsAdminTreasury";
    private static final String ACCOUNT = "htsAdminAccount";
    private static final String CONTRACT_KEY = "htsAdminContractKey";
    private static final String ADMIN_KEY = "htsAdminAdminKey";
    private static final String CONTRACT_OR_ADMIN_KEY = "htsAdminContractOrAdminKey";
    private static final String FREEZE_KEY = "htsAdminFreezeKey";
    private static final String KYC_KEY = "htsAdminKycKey";
    private static final String PAUSE_KEY = "htsAdminPauseKey";
    private static final String WIPE_KEY = "htsAdminWipeKey";
    private static final String SUPPLY_KEY = "htsAdminSupplyKey";
    private static final String FT = "htsAdminFt";
    private static final String NFT = "htsAdminNft";
    private static final String FT_TO_DELETE = "htsAdminFtToDelete";

    private static volatile Address account;
    private static volatile Address ft;
    private static volatile Address nft;
    private static volatile Address ftToDelete;

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_CONTRACT));
        ops.add(contractCreate(HTS_CONTRACT).gas(5_000_000L));
        ops.add(cryptoCreate(TREASURY).balance(ONE_HUNDRED_HBARS));
        ops.add(cryptoCreate(ACCOUNT)
                .balance(ONE_HUNDRED_HBARS)
                .exposingCreatedIdTo(id -> account = idAsHeadlongAddress(id)));
        ops.add(newKeyNamed(CONTRACT_KEY).shape(CONTRACT.signedWith(HTS_CONTRACT)));
        // The admin key of a token has to sign when it is set, which a contract key cannot do, so it is a threshold
        // key that either a regular key or the contract can sign
        ops.add(newKeyNamed(CONTRACT_OR_ADMIN_KEY)
                .shape(threshOf(1, SIMPLE, CONTRACT).signedWith(sigs(ON, HTS_CONTRACT))));
        for (final var key : List.of(ADMIN_KEY, FREEZE_KEY, KYC_KEY, PAUSE_KEY, WIPE_KEY, SUPPLY_KEY)) {
            ops.add(newKeyNamed(key));
        }
        ops.add(tokenCreate(FT)
                .treasury(TREASURY)
                .initialSupply(1_000)
                .adminKey(ADMIN_KEY)
                .freezeKey(FREEZE_KEY)
                .kycKey(KYC_KEY)
                .pauseKey(PAUSE_KEY)
                .wipeKey(WIPE_KEY)
                .exposingAddressTo(address -> ft = address));
        ops.add(tokenCreate(NFT)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .adminKey(ADMIN_KEY)
                .wipeKey(WIPE_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nft = address));
        ops.add(tokenCreate(FT_TO_DELETE)
                .treasury(TREASURY)
                .adminKey(ADMIN_KEY)
                .exposingAddressTo(address -> ftToDelete = address));
        ops.add(tokenAssociate(ACCOUNT, FT, NFT));
        ops.add(grantTokenKyc(FT, ACCOUNT));
        ops.add(mintToken(NFT, List.of(ByteString.copyFromUtf8("serial-1"))));
        ops.add(cryptoTransfer(
                moving(100, FT).between(TREASURY, ACCOUNT),
                movingUnique(NFT, 1L).between(TREASURY, ACCOUNT)));
        // The keys are regular keys while the account is set up, and the contract after that
        ops.add(tokenUpdate(FT)
                .freezeKey(CONTRACT_KEY)
                .kycKey(CONTRACT_KEY)
                .pauseKey(CONTRACT_KEY)
                .wipeKey(CONTRACT_KEY)
                .signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(NFT).wipeKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(FT_TO_DELETE)
                .adminKey(CONTRACT_OR_ADMIN_KEY)
                .signedByPayerAnd(ADMIN_KEY, CONTRACT_OR_ADMIN_KEY));
        lifecycle.doAdhoc(ops.toArray(SpecOperation[]::new));
    }

    static final List<DispatchCall> CALLS = List.of(
            new DispatchCall(
                    "wipe-token-account", "wipeTokenAccountCall", () -> new Object[] {ft, account, 10L}, 40000),
            new DispatchCall(
                    "wipe-token-account-nft",
                    "wipeTokenAccountNFTCall",
                    () -> new Object[] {nft, account, new long[] {1L}},
                    40000),
            new DispatchCall("freeze-token", "freezeTokenCall", () -> new Object[] {ft, account}, 40000),
            new DispatchCall("unfreeze-token", "unfreezeTokenCall", () -> new Object[] {ft, account}, 40000),
            new DispatchCall("revoke-token-kyc", "revokeTokenKycCall", () -> new Object[] {ft, account}, 40000),
            new DispatchCall("grant-token-kyc", "grantTokenKycCall", () -> new Object[] {ft, account}, 40000),
            new DispatchCall("pause-token", "pauseTokenCall", () -> new Object[] {ft}, 40000),
            new DispatchCall("unpause-token", "unpauseTokenCall", () -> new Object[] {ft}, 39500),
            new DispatchCall("delete-token", "deleteTokenCall", () -> new Object[] {ftToDelete}, 40000));

    @HapiTest
    final Stream<DynamicTest> tokenManagementFunctions() {
        return hapiTest(withOps(List.of(), HtsSupplyAndApprovalGasBaselineTest.sweeps(CALLS)));
    }
}
