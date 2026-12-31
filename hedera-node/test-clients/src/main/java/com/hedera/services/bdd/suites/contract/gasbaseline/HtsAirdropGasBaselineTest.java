// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.mintToken;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAirdrop;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.moving;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingHbar;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.movingUnique;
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
 * Baseline of the gas used and of the records of the Hedera Token Service (HTS) airdrop functions (airdrop, cancel,
 * claim and reject), and of the redirect of a call to a token, through the HTS wrapper contract. The airdrop, the batch
 * cancel, claim and reject, and the redirect are called at {@code 0x167}; the HRC functions of one token are called at
 * the address of the token. See {@link GasBaseline}.
 *
 * <p>The wrapper contract is the sender of the airdrops it cancels, the receiver of the airdrops it claims, and the
 * owner of the tokens it rejects. All calls use one fungible token and one NFT collection (a serial for each function); each function has a receiver of its own, so that the pending airdrops do not depend on each other.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HtsAirdropGasBaselineTest {
    private static final String HTS_CONTRACT = HtsViewGasBaselineTest.HTS_CONTRACT;

    private static final String TREASURY = "htsAirdropTreasury";
    private static final String AUTO_RECEIVER = "htsAirdropAutoReceiver";
    private static final String SUPPLY_KEY = "htsAirdropSupplyKey";
    private static final String FT_NAME = "htsAirdropFt";
    private static final String NFT_NAME = "htsAirdropNft";
    // Rejecting a fungible token rejects the whole balance, and an account cannot reject the same token again (a
    // second rejection fails with INSUFFICIENT_TOKEN_BALANCE), so each function that rejects one has a token of its own
    private static final String REJECT_BATCH_FT_NAME = "htsAirdropRejectBatchFt";
    private static final String REJECT_HRC_FT_NAME = "htsAirdropRejectHrcFt";

    // Each function has a receiver of its own (it has no free auto-associations, so an airdrop to it stays pending),
    // so that the pending airdrops of the functions do not share a sender, receiver and token
    private static final List<String> RECEIVERS =
            List.of("airdrop", "airdropNft", "cancelBatch", "cancelHrc", "cancelNft");
    // The senders of the airdrops that the contract claims, one for each fungible claim
    private static final List<String> SENDERS = List.of("claimBatch", "claimHrc");

    // The serials of the NFT collection, one for each function
    private static final long AIRDROP_SERIAL = 1L;
    private static final long CANCEL_SERIAL = 2L;
    private static final long CLAIM_SERIAL = 3L;
    private static final long REJECT_BATCH_SERIAL = 4L;
    private static final long REJECT_HRC_SERIAL = 5L;

    private static final Map<String, Address> ACCOUNTS = new ConcurrentHashMap<>();
    private static volatile Address ft;
    private static volatile Address nft;
    private static volatile Address rejectBatchFt;
    private static volatile Address rejectHrcFt;
    private static volatile Address contract;
    private static volatile Address treasury;
    private static volatile Address autoReceiver;

    /**
     * An airdrop call: the baseline name, the function to call, its arguments, and the gas limits to call with (the
     * limit below what the system contract needs, then {@link GasBaseline#ENOUGH_GAS}).
     */
    record AirdropCall(String baseline, String function, Supplier<Object[]> args, long[] gasLimits) {}

    private static String receiverName(final String key) {
        return "htsAirdropReceiver-" + key;
    }

    private static String senderName(final String key) {
        return "htsAirdropSender-" + key;
    }

    private static Address receiver(final String key) {
        return ACCOUNTS.get(receiverName(key));
    }

    private static Address sender(final String key) {
        return ACCOUNTS.get(senderName(key));
    }

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_CONTRACT));
        ops.add(contractCreate(HTS_CONTRACT).gas(5_000_000L).exposingAddressTo(address -> contract = address));
        ops.add(cryptoCreate(TREASURY)
                .balance(ONE_HUNDRED_HBARS)
                .exposingCreatedIdTo(id -> treasury = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(AUTO_RECEIVER)
                .maxAutomaticTokenAssociations(-1)
                .exposingCreatedIdTo(id -> autoReceiver = idAsHeadlongAddress(id)));
        for (final var key : RECEIVERS) {
            ops.add(cryptoCreate(receiverName(key))
                    .exposingCreatedIdTo(id -> ACCOUNTS.put(receiverName(key), idAsHeadlongAddress(id))));
        }
        ops.add(newKeyNamed(SUPPLY_KEY));
        ops.add(tokenCreate(FT_NAME)
                .treasury(TREASURY)
                .initialSupply(100_000)
                .exposingAddressTo(address -> ft = address));
        ops.add(tokenCreate(REJECT_BATCH_FT_NAME)
                .treasury(TREASURY)
                .initialSupply(10_000)
                .exposingAddressTo(address -> rejectBatchFt = address));
        ops.add(tokenCreate(REJECT_HRC_FT_NAME)
                .treasury(TREASURY)
                .initialSupply(10_000)
                .exposingAddressTo(address -> rejectHrcFt = address));
        ops.add(tokenCreate(NFT_NAME)
                .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                .treasury(TREASURY)
                .initialSupply(0)
                .supplyKey(SUPPLY_KEY)
                .exposingAddressTo(address -> nft = address));
        ops.add(mintToken(
                NFT_NAME,
                List.of(
                        ByteString.copyFromUtf8("serial-1"),
                        ByteString.copyFromUtf8("serial-2"),
                        ByteString.copyFromUtf8("serial-3"),
                        ByteString.copyFromUtf8("serial-4"),
                        ByteString.copyFromUtf8("serial-5"))));
        // The senders of the airdrops that the contract claims hold the fungible token, and pay the fee of the airdrop
        for (final var key : SENDERS) {
            ops.add(cryptoCreate(senderName(key))
                    .balance(ONE_HUNDRED_HBARS)
                    .exposingCreatedIdTo(id -> ACCOUNTS.put(senderName(key), idAsHeadlongAddress(id))));
            ops.add(tokenAssociate(senderName(key), FT_NAME));
            ops.add(cryptoTransfer(moving(100, FT_NAME).between(TREASURY, senderName(key))));
        }
        // The pending airdrops that the contract claims: the fungible ones from their senders, the NFT from the
        // treasury (the airdrop fee is paid by the sender). They are sent before the contract is associated with the
        // tokens, otherwise they would not be pending
        for (final var key : SENDERS) {
            ops.add(tokenAirdrop(moving(10, FT_NAME).between(senderName(key), HTS_CONTRACT))
                    .payingWith(senderName(key)));
        }
        ops.add(tokenAirdrop(movingUnique(NFT_NAME, CLAIM_SERIAL).between(TREASURY, HTS_CONTRACT))
                .payingWith(TREASURY));
        // The contract holds both tokens, and the serials it airdrops, cancels and rejects
        ops.add(associate(FT_NAME));
        ops.add(associate(NFT_NAME));
        ops.add(associate(REJECT_BATCH_FT_NAME));
        ops.add(associate(REJECT_HRC_FT_NAME));
        ops.add(cryptoTransfer(
                moving(10_000, FT_NAME).between(TREASURY, HTS_CONTRACT),
                moving(1_000, REJECT_BATCH_FT_NAME).between(TREASURY, HTS_CONTRACT),
                moving(1_000, REJECT_HRC_FT_NAME).between(TREASURY, HTS_CONTRACT),
                movingUnique(NFT_NAME, AIRDROP_SERIAL, CANCEL_SERIAL, REJECT_BATCH_SERIAL, REJECT_HRC_SERIAL)
                        .between(TREASURY, HTS_CONTRACT)));
        // The contract pays the fee of the airdrops it sends
        ops.add(cryptoTransfer(movingHbar(50 * ONE_HBAR).between(TREASURY, HTS_CONTRACT)));
        // The pending airdrops that the contract cancels, sent by the contract
        ops.add(doingContextual(spec -> allRunFor(
                spec, airdropOf(true, "cancelBatch"), airdropOf(true, "cancelHrc"), airdropOf(false, "cancelNft"))));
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
        return Tuple.of(account, amount, false);
    }

    /** The airdrop from the contract of 5 units of the fungible token, or of the serial of the NFT, to the receiver. */
    private static Tuple airdropList(final boolean fungible, final Address to, final long serial) {
        return fungible
                ? Tuple.of(ft, new Tuple[] {accountAmount(contract, -5), accountAmount(to, 5)}, new Tuple[0])
                : Tuple.of(nft, new Tuple[0], new Tuple[] {Tuple.from(contract, to, serial, false)});
    }

    /** The airdrop from the contract to the receiver {@code key}, the serial of an NFT is the one of its function. */
    private static SpecOperation airdropOf(final boolean fungible, final String key) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(HTS_CONTRACT, "airdropTokensCall", (Object)
                                new Tuple[] {airdropList(fungible, receiver(key), CANCEL_SERIAL)})
                        .gas(ENOUGH_GAS)));
    }

    /** A pending airdrop: sender, receiver, token and serial (0 for a fungible token). */
    private static Tuple pending(final Address sender, final Address to, final Address token, final long serial) {
        return Tuple.from(sender, to, token, serial);
    }

    /** The call data of the ERC-20 function {@code name()}. */
    private static byte[] nameCall() {
        return new com.esaulpaugh.headlong.abi.Function("name()")
                .encodeCall(Tuple.EMPTY)
                .array();
    }

    /** The call data of the ERC-20 function {@code approve(address,uint256)}, for the receiver and 5 units. */
    private static byte[] approveCall() {
        return new com.esaulpaugh.headlong.abi.Function("approve(address,uint256)")
                .encodeCall(Tuple.of(receiver("airdrop"), BigInteger.valueOf(5)))
                .array();
    }

    static SpecOperation call(final AirdropCall call, final String txn, final long gas) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(HTS_CONTRACT, call.function(), call.args().get())
                        .via(txn)
                        .gas(gas)
                        .hasAnyKnownStatus()));
    }

    // The token and account addresses in the call data differ from run to run, and so do the numbers in the events
    private static final Mask[] MASKS = {Mask.CALL_DATA_GAS, Mask.OUTPUT, Mask.LOGS};

    /** The test of the function: its two cases, each with its snapshot. */
    private static Stream<DynamicTest> run(final AirdropCall call) {
        return hapiTest(withOps(
                List.of(),
                GasBaseline.sweep(
                        "hts/airdrops/" + call.baseline(),
                        call.gasLimits(),
                        MASKS,
                        (txn, gas) -> call(call, txn, gas))));
    }

    @HapiTest
    final Stream<DynamicTest> airdropToken() {
        return run(new AirdropCall(
                "airdrop-token",
                "airdropTokensCall",
                () -> new Object[] {new Tuple[] {airdropList(true, receiver("airdrop"), 0L)}},
                new long[] {45000, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> airdropNft() {
        return run(new AirdropCall(
                "airdrop-nft",
                "airdropTokensCall",
                () -> new Object[] {new Tuple[] {airdropList(false, receiver("airdropNft"), AIRDROP_SERIAL)}},
                new long[] {43500, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> airdropTokenAutoAssociation() {
        return run(new AirdropCall(
                "airdrop-token-auto-association",
                "airdropTokensCall",
                () -> new Object[] {new Tuple[] {airdropList(true, autoReceiver, 0L)}},
                new long[] {45000, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> cancelAirdrops() {
        return run(new AirdropCall(
                "cancel-airdrops",
                "cancelAirdropsCall",
                () -> new Object[] {new Tuple[] {pending(contract, receiver("cancelBatch"), ft, 0L)}},
                new long[] {40500, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> cancelAirdropFt() {
        return run(new AirdropCall(
                "cancel-airdrop-ft", "cancelAirdropFTCall", () -> new Object[] {ft, receiver("cancelHrc")}, new long[] {
                    43500, ENOUGH_GAS
                }));
    }

    @HapiTest
    final Stream<DynamicTest> cancelAirdropNft() {
        return run(new AirdropCall(
                "cancel-airdrop-nft",
                "cancelAirdropNFTCall",
                () -> new Object[] {nft, receiver("cancelNft"), CANCEL_SERIAL},
                new long[] {42000, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> claimAirdrops() {
        return run(new AirdropCall(
                "claim-airdrops",
                "claimAirdropsCall",
                () -> new Object[] {new Tuple[] {pending(sender("claimBatch"), contract, ft, 0L)}},
                new long[] {40500, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> claimAirdropFt() {
        return run(new AirdropCall(
                "claim-airdrop-ft", "claimAirdropFTCall", () -> new Object[] {ft, sender("claimHrc")}, new long[] {
                    42000, ENOUGH_GAS
                }));
    }

    @HapiTest
    final Stream<DynamicTest> claimAirdropNft() {
        return run(new AirdropCall(
                "claim-airdrop-nft",
                "claimAirdropNFTCall",
                () -> new Object[] {nft, treasury, CLAIM_SERIAL},
                new long[] {42000, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> rejectTokens() {
        return run(new AirdropCall(
                "reject-tokens",
                "rejectTokensCall",
                () -> new Object[] {
                    contract, new Address[] {rejectBatchFt}, new Tuple[] {Tuple.of(nft, REJECT_BATCH_SERIAL)}
                },
                new long[] {54000, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> rejectTokenFt() {
        return run(new AirdropCall(
                "reject-token-ft", "rejectTokenFTCall", () -> new Object[] {rejectHrcFt}, new long[] {43500, ENOUGH_GAS
                }));
    }

    @HapiTest
    final Stream<DynamicTest> rejectTokenNfts() {
        return run(new AirdropCall(
                "reject-token-nfts",
                "rejectTokenNFTsCall",
                () -> new Object[] {nft, new long[] {REJECT_HRC_SERIAL}},
                new long[] {43500, ENOUGH_GAS}));
    }

    @HapiTest
    final Stream<DynamicTest> redirectForTokenName() {
        return run(new AirdropCall(
                "redirect-for-token-name", "redirectForTokenCall", () -> new Object[] {ft, nameCall()}, new long[] {
                    27000, ENOUGH_GAS
                }));
    }

    @HapiTest
    final Stream<DynamicTest> redirectForTokenApprove() {
        return run(new AirdropCall(
                "redirect-for-token-approve",
                "redirectForTokenCall",
                () -> new Object[] {ft, approveCall()},
                new long[] {740000, ENOUGH_GAS}));
    }
}
