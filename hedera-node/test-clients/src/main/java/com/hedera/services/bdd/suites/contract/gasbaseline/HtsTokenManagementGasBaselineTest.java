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
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.grantTokenKyc;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.revokeTokenKyc;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenFreeze;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenUpdate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.contract.HapiParserUtil.asHeadlongAddress;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.moving;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingUnique;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.doingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.suites.HapiSuite.DEFAULT_PROPS;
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
import com.hedera.services.bdd.suites.contract.gasbaseline.HtsSupplyAndApprovalGasBaselineTest.DispatchCall;
import com.hederahashgraph.api.proto.java.TokenType;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
 * the contract. Each function that changes the state has a token of its own: for example the account is frozen before it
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
    private static final String FEE_SCHEDULE_KEY = "htsAdminFeeScheduleKey";
    // The state of the account and of the token (frozen, KYC granted, paused, the supply) is what these functions
    // change, so each of them has a fungible token of its own, in the state it needs
    private static final List<String> FT_KEYS =
            List.of("wipe", "freeze", "unfreeze", "revokeKyc", "grantKyc", "pause", "unpause");
    private static final String NFT = "htsAdminNft";
    private static final String FT_TO_DELETE = "htsAdminFtToDelete";
    private static final String FT_TO_UPDATE = "htsAdminFtToUpdate";
    private static final String FT_WITH_FEES = "htsAdminFtWithFees";
    private static final String NFT_WITH_FEES = "htsAdminNftWithFees";
    private static final Address ZERO_ADDRESS = asHeadlongAddress(new byte[20]);

    private static volatile Address account;
    private static final Map<String, Address> FTS = new ConcurrentHashMap<>();
    private static volatile Address nft;
    private static volatile Address ftToDelete;
    private static volatile Address ftToUpdate;
    private static volatile Address ftWithFees;
    private static volatile Address nftWithFees;
    private static volatile Address treasury;
    private static volatile Address contract;

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_CONTRACT));
        ops.add(contractCreate(HTS_CONTRACT).gas(5_000_000L).exposingAddressTo(address -> contract = address));
        ops.add(cryptoCreate(TREASURY)
                .balance(ONE_HUNDRED_HBARS)
                .exposingCreatedIdTo(id -> treasury = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(ACCOUNT)
                .balance(ONE_HUNDRED_HBARS)
                .exposingCreatedIdTo(id -> account = idAsHeadlongAddress(id)));
        ops.add(newKeyNamed(CONTRACT_KEY).shape(CONTRACT.signedWith(HTS_CONTRACT)));
        // The admin key of a token has to sign when it is set, which a contract key cannot do, so it is a threshold
        // key that either a regular key or the contract can sign
        ops.add(newKeyNamed(CONTRACT_OR_ADMIN_KEY)
                .shape(threshOf(1, SIMPLE, CONTRACT).signedWith(sigs(ON, HTS_CONTRACT))));
        for (final var key :
                List.of(ADMIN_KEY, FREEZE_KEY, KYC_KEY, PAUSE_KEY, WIPE_KEY, SUPPLY_KEY, FEE_SCHEDULE_KEY)) {
            ops.add(newKeyNamed(key));
        }
        for (final var key : FT_KEYS) {
            ops.add(tokenCreate(ftName(key))
                    .treasury(TREASURY)
                    .initialSupply(1_000)
                    .adminKey(ADMIN_KEY)
                    .freezeKey(FREEZE_KEY)
                    .kycKey(KYC_KEY)
                    .pauseKey(PAUSE_KEY)
                    .wipeKey(WIPE_KEY)
                    .exposingAddressTo(address -> FTS.put(key, address)));
        }
        ops.add(tokenCreate(NFT)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .adminKey(ADMIN_KEY)
                .wipeKey(WIPE_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nft = address));
        // The tokens whose custom fees are updated; the fee schedule key is a regular key while they are created
        ops.add(tokenCreate(FT_WITH_FEES)
                .treasury(TREASURY)
                .initialSupply(1_000)
                .adminKey(ADMIN_KEY)
                .feeScheduleKey(FEE_SCHEDULE_KEY)
                .exposingAddressTo(address -> ftWithFees = address));
        ops.add(tokenCreate(NFT_WITH_FEES)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .feeScheduleKey(FEE_SCHEDULE_KEY)
                .exposingAddressTo(address -> nftWithFees = address));
        ops.add(tokenCreate(FT_TO_DELETE)
                .treasury(TREASURY)
                .adminKey(ADMIN_KEY)
                .exposingAddressTo(address -> ftToDelete = address));
        ops.add(tokenCreate(FT_TO_UPDATE)
                .treasury(TREASURY)
                .adminKey(ADMIN_KEY)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> ftToUpdate = address));
        ops.add(tokenAssociate(ACCOUNT, NFT));
        ops.add(mintToken(NFT, List.of(ByteString.copyFromUtf8("serial-1"))));
        ops.add(cryptoTransfer(movingUnique(NFT, 1L).between(TREASURY, ACCOUNT)));
        for (final var key : FT_KEYS) {
            ops.add(tokenAssociate(ACCOUNT, ftName(key)));
            ops.add(grantTokenKyc(ftName(key), ACCOUNT));
            ops.add(cryptoTransfer(moving(100, ftName(key)).between(TREASURY, ACCOUNT)));
            // The state the function needs, set while the keys are regular keys
            switch (key) {
                case "unfreeze" -> ops.add(tokenFreeze(ftName(key), ACCOUNT));
                case "grantKyc" -> ops.add(revokeTokenKyc(ftName(key), ACCOUNT));
                default -> {}
            }
            // The keys are regular keys while the account is set up, and the contract after that
            ops.add(tokenUpdate(ftName(key))
                    .freezeKey(CONTRACT_KEY)
                    .kycKey(CONTRACT_KEY)
                    .pauseKey(CONTRACT_KEY)
                    .wipeKey(CONTRACT_KEY)
                    .signedByPayerAnd(ADMIN_KEY));
            if (key.equals("unpause")) {
                // A paused token cannot be updated, so the contract (the pause key) pauses it after the update
                ops.add(doingContextual(spec -> allRunFor(
                        spec,
                        contractCall(HTS_CONTRACT, "pauseTokenCall", FTS.get(key))
                                .gas(ENOUGH_GAS))));
            }
        }
        ops.add(tokenUpdate(NFT).wipeKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(FT_WITH_FEES).feeScheduleKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(NFT_WITH_FEES).feeScheduleKey(CONTRACT_KEY).signedByPayerAnd(ADMIN_KEY));
        ops.add(tokenUpdate(FT_TO_DELETE)
                .adminKey(CONTRACT_OR_ADMIN_KEY)
                .signedByPayerAnd(ADMIN_KEY, CONTRACT_OR_ADMIN_KEY));
        ops.add(tokenUpdate(FT_TO_UPDATE)
                .adminKey(CONTRACT_OR_ADMIN_KEY)
                .signedByPayerAnd(ADMIN_KEY, CONTRACT_OR_ADMIN_KEY));
        lifecycle.doAdhoc(ops.toArray(SpecOperation[]::new));
    }

    private static String ftName(final String key) {
        return "htsAdminFt-" + key;
    }

    /** An expiry later than the one of the tokens of the test, and not too far in the future. */
    private static long laterExpirySecond() {
        return Instant.now().getEpochSecond() + DEFAULT_PROPS.defaultExpirationSecs() + 200;
    }

    @HapiTest
    final Stream<DynamicTest> wipeTokenAccount() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "wipe-token-account",
                        "wipeTokenAccountCall",
                        () -> new Object[] {FTS.get("wipe"), account, 10L},
                        40000))));
    }

    @HapiTest
    final Stream<DynamicTest> wipeTokenAccountNft() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "wipe-token-account-nft",
                        "wipeTokenAccountNFTCall",
                        () -> new Object[] {nft, account, new long[] {1L}},
                        40000))));
    }

    @HapiTest
    final Stream<DynamicTest> freezeToken() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "freeze-token", "freezeTokenCall", () -> new Object[] {FTS.get("freeze"), account}, 40000))));
    }

    @HapiTest
    final Stream<DynamicTest> unfreezeToken() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "unfreeze-token",
                        "unfreezeTokenCall",
                        () -> new Object[] {FTS.get("unfreeze"), account},
                        40000))));
    }

    @HapiTest
    final Stream<DynamicTest> revokeTokenKycFunction() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "revoke-token-kyc",
                        "revokeTokenKycCall",
                        () -> new Object[] {FTS.get("revokeKyc"), account},
                        40000))));
    }

    @HapiTest
    final Stream<DynamicTest> grantTokenKycFunction() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "grant-token-kyc",
                        "grantTokenKycCall",
                        () -> new Object[] {FTS.get("grantKyc"), account},
                        40000))));
    }

    @HapiTest
    final Stream<DynamicTest> pauseToken() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "pause-token", "pauseTokenCall", () -> new Object[] {FTS.get("pause")}, 40000))));
    }

    @HapiTest
    final Stream<DynamicTest> unpauseToken() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "unpause-token", "unpauseTokenCall", () -> new Object[] {FTS.get("unpause")}, 39500))));
    }

    @HapiTest
    final Stream<DynamicTest> deleteToken() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(
                        new DispatchCall("delete-token", "deleteTokenCall", () -> new Object[] {ftToDelete}, 40000))));
    }

    @HapiTest
    final Stream<DynamicTest> updateTokenInfo() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "update-token-info",
                        "updateTokenInfoCall",
                        () -> new Object[] {
                            ftToUpdate,
                            // A zero treasury and expiry, and no keys, leave them unchanged
                            Tuple.from(
                                    "UpdatedName",
                                    "UPD",
                                    ZERO_ADDRESS,
                                    "updated memo",
                                    false,
                                    0L,
                                    false,
                                    new Tuple[0],
                                    Tuple.of(0L, ZERO_ADDRESS, 0L))
                        },
                        46000))));
    }

    @HapiTest
    final Stream<DynamicTest> updateTokenExpiryInfo() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "update-token-expiry-info",
                        "updateTokenExpiryInfoCall",
                        () -> new Object[] {ftToUpdate, Tuple.of(laterExpirySecond(), ZERO_ADDRESS, 0L)},
                        40000))));
    }

    @HapiTest
    final Stream<DynamicTest> updateTokenKeys() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "update-token-keys",
                        "updateTokenKeysCall",
                        () -> new Object[] {
                            ftToUpdate,
                            // The new supply key is the calling contract, so no other signature is needed
                            new Tuple[] {
                                Tuple.of(
                                        BigInteger.valueOf(0x10),
                                        Tuple.of(false, contract, new byte[0], new byte[0], ZERO_ADDRESS))
                            }
                        },
                        43500))));
    }

    /** A fixed fee of 1 tinybar, in the format of the update of custom fees (the amounts are int64). */
    private static Tuple fixedHbarFee() {
        return Tuple.from(1L, ZERO_ADDRESS, true, false, treasury);
    }

    @HapiTest
    final Stream<DynamicTest> updateFungibleTokenCustomFees() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "update-fungible-token-custom-fees",
                        "updateFungibleTokenCustomFeesCall",
                        () -> new Object[] {
                            ftWithFees,
                            new Tuple[] {fixedHbarFee()},
                            new Tuple[] {Tuple.from(1L, 100L, 1L, 10L, false, treasury)}
                        },
                        45000))));
    }

    @HapiTest
    final Stream<DynamicTest> updateNonFungibleTokenCustomFees() {
        return hapiTest(withOps(
                List.of(),
                HtsSupplyAndApprovalGasBaselineTest.sweeps(new DispatchCall(
                        "update-non-fungible-token-custom-fees",
                        "updateNonFungibleTokenCustomFeesCall",
                        () -> new Object[] {
                            nftWithFees,
                            new Tuple[] {fixedHbarFee()},
                            new Tuple[] {Tuple.from(1L, 10L, 0L, ZERO_ADDRESS, false, treasury)}
                        },
                        45500))));
    }
}
