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
 * owner of the tokens it rejects. Each function uses tokens of its own, so that the calls do not depend on each other.
 */
@Tag(SMART_CONTRACT)
@HapiTestLifecycle
public class HtsAirdropGasBaselineTest {
    private static final String HTS_CONTRACT = HtsViewGasBaselineTest.HTS_CONTRACT;

    private static final String TREASURY = "htsAirdropTreasury";
    private static final String RECEIVER = "htsAirdropReceiver";
    private static final String AUTO_RECEIVER = "htsAirdropAutoReceiver";
    private static final String SUPPLY_KEY = "htsAirdropSupplyKey";

    // The tokens of each function, the contract holds them (it is associated with them), except the ones it claims
    private static final List<String> FUNGIBLE = List.of(
            "airdrop", "airdropAuto", "cancelBatch", "cancelHrc", "claimBatch", "claimHrc", "rejectBatch", "rejectHrc");
    private static final List<String> NON_FUNGIBLE = List.of("airdrop", "cancel", "claim", "rejectBatch", "rejectHrc");
    private static final List<String> CLAIMED = List.of("claimBatch", "claimHrc");

    private static final Map<String, Address> FT = new ConcurrentHashMap<>();
    private static final Map<String, Address> NFT = new ConcurrentHashMap<>();
    private static volatile Address contract;
    private static volatile Address treasury;
    private static volatile Address receiver;
    private static volatile Address autoReceiver;

    /**
     * An airdrop call: the baseline name, the function to call, its arguments, and the gas limits to call with (the
     * limit below what the system contract needs, then {@link GasBaseline#ENOUGH_GAS}).
     */
    record AirdropCall(String baseline, String function, Supplier<Object[]> args, long[] gasLimits) {}

    private static String ftName(final String key) {
        return "htsAirdropFt-" + key;
    }

    private static String nftName(final String key) {
        return "htsAirdropNft-" + key;
    }

    @BeforeAll
    static void beforeAll(@NonNull final TestLifecycle lifecycle) {
        final var ops = new ArrayList<SpecOperation>();
        ops.add(uploadInitCode(HTS_CONTRACT));
        ops.add(contractCreate(HTS_CONTRACT).gas(5_000_000L).exposingAddressTo(address -> contract = address));
        ops.add(cryptoCreate(TREASURY)
                .balance(ONE_HUNDRED_HBARS)
                .exposingCreatedIdTo(id -> treasury = idAsHeadlongAddress(id)));
        // No free auto-associations: an airdrop to this account stays pending
        ops.add(cryptoCreate(RECEIVER).exposingCreatedIdTo(id -> receiver = idAsHeadlongAddress(id)));
        ops.add(cryptoCreate(AUTO_RECEIVER)
                .maxAutomaticTokenAssociations(-1)
                .exposingCreatedIdTo(id -> autoReceiver = idAsHeadlongAddress(id)));
        ops.add(newKeyNamed(SUPPLY_KEY));
        for (final var key : FUNGIBLE) {
            ops.add(tokenCreate(ftName(key))
                    .treasury(TREASURY)
                    .initialSupply(10_000)
                    .exposingAddressTo(address -> FT.put(key, address)));
        }
        for (final var key : NON_FUNGIBLE) {
            ops.add(tokenCreate(nftName(key))
                    .tokenType(TokenType.NON_FUNGIBLE_UNIQUE)
                    .treasury(TREASURY)
                    .initialSupply(0)
                    .supplyKey(SUPPLY_KEY)
                    .exposingAddressTo(address -> NFT.put(key, address)));
            ops.add(mintToken(nftName(key), List.of(ByteString.copyFromUtf8("serial-1"))));
        }
        // The contract is associated with the tokens it holds, and receives them
        ops.add(doingContextual(spec -> {
            final var associations = new ArrayList<SpecOperation>();
            for (final var key : FUNGIBLE) {
                if (!CLAIMED.contains(key)) {
                    associations.add(associate(ftName(key)));
                }
            }
            for (final var key : NON_FUNGIBLE) {
                if (!key.equals("claim")) {
                    associations.add(associate(nftName(key)));
                }
            }
            allRunFor(spec, associations.toArray(SpecOperation[]::new));
        }));
        final var funds = new ArrayList<com.hedera.services.bdd.spec.transactions.token.TokenMovement>();
        for (final var key : FUNGIBLE) {
            if (!CLAIMED.contains(key)) {
                funds.add(moving(1_000, ftName(key)).between(TREASURY, HTS_CONTRACT));
            }
        }
        for (final var key : NON_FUNGIBLE) {
            if (!key.equals("claim")) {
                funds.add(movingUnique(nftName(key), 1L).between(TREASURY, HTS_CONTRACT));
            }
        }
        // A transfer has a limit on the number of token transfers
        for (int i = 0; i < funds.size(); i += 4) {
            ops.add(cryptoTransfer(funds.subList(i, Math.min(i + 4, funds.size()))
                    .toArray(com.hedera.services.bdd.spec.transactions.token.TokenMovement[]::new)));
        }
        // The contract pays the fee of the airdrops it sends
        ops.add(cryptoTransfer(movingHbar(50 * ONE_HBAR).between(TREASURY, HTS_CONTRACT)));
        // The pending airdrops that the contract cancels, sent by the contract
        ops.add(doingContextual(spec -> allRunFor(
                spec, airdropOf("cancelBatch", null), airdropOf("cancelHrc", null), airdropOf(null, "cancel"))));
        // The pending airdrops that the contract claims, sent by the treasury
        ops.add(tokenAirdrop(
                        moving(10, ftName("claimBatch")).between(TREASURY, HTS_CONTRACT),
                        moving(10, ftName("claimHrc")).between(TREASURY, HTS_CONTRACT),
                        movingUnique(nftName("claim"), 1L).between(TREASURY, HTS_CONTRACT))
                .payingWith(TREASURY));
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

    /** The airdrop from the contract to the receiver of a fungible token (5 units) or of the serial 1 of an NFT. */
    private static Tuple airdropList(final String fungible, final String nonFungible, final Address to) {
        return fungible != null
                ? Tuple.of(
                        FT.get(fungible), new Tuple[] {accountAmount(contract, -5), accountAmount(to, 5)}, new Tuple[0])
                : Tuple.of(NFT.get(nonFungible), new Tuple[0], new Tuple[] {Tuple.from(contract, to, 1L, false)});
    }

    private static SpecOperation airdropOf(final String fungible, final String nonFungible) {
        return doingContextual(spec -> allRunFor(
                spec,
                contractCall(HTS_CONTRACT, "airdropTokensCall", (Object)
                                new Tuple[] {airdropList(fungible, nonFungible, receiver)})
                        .gas(ENOUGH_GAS)));
    }

    /** A pending airdrop: sender, receiver, token and serial (0 for a fungible token). */
    private static Tuple pending(final Address sender, final Address to, final Address token, final long serial) {
        return Tuple.from(sender, to, token, serial);
    }

    static final List<AirdropCall> CALLS = List.of(
            new AirdropCall(
                    "airdrop-token",
                    "airdropTokensCall",
                    () -> new Object[] {new Tuple[] {airdropList("airdrop", null, receiver)}},
                    new long[] {45000, ENOUGH_GAS}),
            new AirdropCall(
                    "airdrop-nft",
                    "airdropTokensCall",
                    () -> new Object[] {new Tuple[] {airdropList(null, "airdrop", receiver)}},
                    new long[] {43500, ENOUGH_GAS}),
            new AirdropCall(
                    "airdrop-token-auto-association",
                    "airdropTokensCall",
                    () -> new Object[] {new Tuple[] {airdropList("airdropAuto", null, autoReceiver)}},
                    new long[] {45000, ENOUGH_GAS}),
            new AirdropCall(
                    "cancel-airdrops",
                    "cancelAirdropsCall",
                    () -> new Object[] {new Tuple[] {pending(contract, receiver, FT.get("cancelBatch"), 0L)}},
                    new long[] {40500, ENOUGH_GAS}),
            new AirdropCall(
                    "cancel-airdrop-ft",
                    "cancelAirdropFTCall",
                    () -> new Object[] {FT.get("cancelHrc"), receiver},
                    new long[] {43500, ENOUGH_GAS}),
            new AirdropCall(
                    "cancel-airdrop-nft",
                    "cancelAirdropNFTCall",
                    () -> new Object[] {NFT.get("cancel"), receiver, 1L},
                    new long[] {42000, ENOUGH_GAS}),
            new AirdropCall(
                    "claim-airdrops",
                    "claimAirdropsCall",
                    () -> new Object[] {new Tuple[] {pending(treasury, contract, FT.get("claimBatch"), 0L)}},
                    new long[] {40500, ENOUGH_GAS}),
            new AirdropCall(
                    "claim-airdrop-ft",
                    "claimAirdropFTCall",
                    () -> new Object[] {FT.get("claimHrc"), treasury},
                    new long[] {42000, ENOUGH_GAS}),
            new AirdropCall(
                    "claim-airdrop-nft",
                    "claimAirdropNFTCall",
                    () -> new Object[] {NFT.get("claim"), treasury, 1L},
                    new long[] {42000, ENOUGH_GAS}),
            new AirdropCall(
                    "reject-tokens",
                    "rejectTokensCall",
                    () -> new Object[] {
                        contract,
                        new Address[] {FT.get("rejectBatch")},
                        new Tuple[] {Tuple.of(NFT.get("rejectBatch"), 1L)}
                    },
                    new long[] {54000, ENOUGH_GAS}),
            new AirdropCall(
                    "reject-token-ft", "rejectTokenFTCall", () -> new Object[] {FT.get("rejectHrc")}, new long[] {
                        43500, ENOUGH_GAS
                    }),
            new AirdropCall(
                    "reject-token-nfts",
                    "rejectTokenNFTsCall",
                    () -> new Object[] {NFT.get("rejectHrc"), new long[] {1L}},
                    new long[] {43500, ENOUGH_GAS}),
            new AirdropCall(
                    "redirect-for-token-name",
                    "redirectForTokenCall",
                    () -> new Object[] {FT.get("airdrop"), nameCall()},
                    new long[] {27000, ENOUGH_GAS}),
            new AirdropCall(
                    "redirect-for-token-approve",
                    "redirectForTokenCall",
                    () -> new Object[] {FT.get("airdrop"), approveCall()},
                    new long[] {740000, ENOUGH_GAS}));

    /** The call data of the ERC-20 function {@code name()}. */
    private static byte[] nameCall() {
        return new com.esaulpaugh.headlong.abi.Function("name()")
                .encodeCall(Tuple.EMPTY)
                .array();
    }

    /** The call data of the ERC-20 function {@code approve(address,uint256)}, for the receiver and 5 units. */
    private static byte[] approveCall() {
        return new com.esaulpaugh.headlong.abi.Function("approve(address,uint256)")
                .encodeCall(Tuple.of(receiver, BigInteger.valueOf(5)))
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

    private static List<SpecOperation> sweeps(final List<AirdropCall> calls) {
        final var ops = new ArrayList<SpecOperation>();
        for (final var call : calls) {
            ops.addAll(GasBaseline.sweep(
                    "hts/airdrops/" + call.baseline(), call.gasLimits(), MASKS, (txn, gas) -> call(call, txn, gas)));
        }
        return ops;
    }

    @HapiTest
    final Stream<DynamicTest> airdrops() {
        return hapiTest(withOps(List.of(), sweeps(CALLS)));
    }
}
