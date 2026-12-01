// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.hip904;

import static com.hedera.hapi.block.stream.output.TransactionOutput.TransactionOneOfType.CONTRACT_CALL;
import static com.hedera.hapi.block.stream.output.TransactionOutput.TransactionOneOfType.TOKEN_AIRDROP;
import static com.hedera.node.app.hapi.utils.CommonPbjConverters.protoToPbj;
import static com.hedera.node.app.hapi.utils.CommonPbjConverters.toPbj;
import static com.hedera.services.bdd.junit.TestTags.ATOMIC_BATCH;
import static com.hedera.services.bdd.junit.TestTags.SMART_CONTRACT;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.queries.QueryVerbs.getTxnRecord;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.atomicBatch;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAirdrop;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenAssociate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.tokenCreate;
import static com.hedera.services.bdd.spec.transactions.token.CustomFeeSpecs.fractionalFee;
import static com.hedera.services.bdd.spec.transactions.token.TokenMovement.moving;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.blockingOrder;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.newKeyNamed;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.sourcingContextual;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.streamMustIncludePassWithReplayFrom;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withAddressOfKey;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.HapiSuite.SECP_256K1_SHAPE;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.REVERTED_SUCCESS;
import static java.math.BigInteger.ZERO;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.esaulpaugh.headlong.abi.Function;
import com.hedera.hapi.block.stream.output.TransactionOutput.TransactionOneOfType;
import com.hedera.hapi.node.transaction.PendingAirdropRecord;
import com.hedera.services.bdd.junit.HapiTest;
import com.hedera.services.bdd.junit.support.translators.RoleFreeBlockUnitSplit;
import com.hedera.services.bdd.junit.support.translators.inputs.BlockTransactionParts;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.spec.dsl.annotations.Account;
import com.hedera.services.bdd.spec.dsl.annotations.Contract;
import com.hedera.services.bdd.spec.dsl.annotations.FungibleToken;
import com.hedera.services.bdd.spec.dsl.entities.SpecAccount;
import com.hedera.services.bdd.spec.dsl.entities.SpecContract;
import com.hedera.services.bdd.spec.dsl.entities.SpecFungibleToken;
import com.hedera.services.bdd.spec.utilops.streams.assertions.BlockStreamAssertion;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

class PendingAirdropOutputTest {
    private static final String SENDER = "sender";
    private static final String RECEIVER = "receiver";
    private static final String TOKEN = "token";

    @HapiTest
    @Tag(ATOMIC_BATCH)
    Stream<DynamicTest> innerAirdropsReportFeeAdjustedBalancesForAnAliasedRecipient() {
        final var records = new ArrayList<TransactionRecord>();
        return hapiTest(
                cryptoCreate("treasury"),
                cryptoCreate("collector").balance(ONE_HUNDRED_HBARS),
                cryptoCreate(SENDER).balance(ONE_HUNDRED_HBARS),
                newKeyNamed("aliasKey").shape(SECP_256K1_SHAPE),
                cryptoCreate(RECEIVER).key("aliasKey").withMatchingEvmAddress().maxAutomaticTokenAssociations(0),
                tokenCreate(TOKEN)
                        .treasury("treasury")
                        .initialSupply(200)
                        .withCustom(fractionalFee(1, 10, 1, OptionalLong.empty(), "collector"))
                        .payingWith("collector"),
                tokenAssociate(SENDER, TOKEN),
                cryptoTransfer(moving(200, TOKEN).between("treasury", SENDER)),
                withAddressOfKey(
                        "aliasKey",
                        alias -> atomicBatch(
                                        tokenAirdrop(moving(100, TOKEN).between(SENDER, alias))
                                                .payingWith(SENDER)
                                                .batchKey(SENDER)
                                                .via("first"),
                                        tokenAirdrop(moving(50, TOKEN).between(SENDER, alias))
                                                .payingWith(SENDER)
                                                .batchKey(SENDER)
                                                .via("second"))
                                .payingWith(SENDER)),
                getTxnRecord("first").exposingTo(records::add),
                getTxnRecord("second").exposingTo(records::add),
                assertPendingOutputs(records, List.of(90L, 135L)));
    }

    @HapiTest
    @Tag(SMART_CONTRACT)
    Stream<DynamicTest> repeatedPrecompileCallsReportEachChildsPendingBalance(
            @Contract(contract = "StorageAroundCall", creationGas = 2_000_000L) final SpecContract caller,
            @Contract(contract = "Airdrop", creationGas = 5_000_000L) final SpecContract airdrop,
            @Account(name = SENDER, tinybarBalance = ONE_HUNDRED_HBARS) final SpecAccount sender,
            @Account(name = RECEIVER, maxAutoAssociations = 0) final SpecAccount receiver,
            @FungibleToken(name = TOKEN, initialSupply = 100L) final SpecFungibleToken token) {
        final var records = new ArrayList<TransactionRecord>();
        final var reverted = new ArrayList<TransactionRecord>();
        return hapiTest(
                sender.authorizeContract(airdrop),
                sender.transferHBarsTo(airdrop, ONE_HUNDRED_HBARS / 2),
                sender.associateTokens(token),
                token.treasury().transferUnitsTo(sender, 100L, token),
                receiver.getBalance(),
                sourcingContextual(spec -> {
                    final var network = spec.targetNetworkOrThrow();
                    final var call = new Function("tokenAirdrop(address,address,address,int64)")
                            .encodeCallWithArgs(
                                    token.addressOn(network),
                                    sender.addressOn(network),
                                    receiver.addressOn(network),
                                    10L)
                            .array();
                    final byte[][] calls = {call, call};
                    return blockingOrder(
                            caller.call("setCallSet", ZERO, ZERO, airdrop, calls, ZERO, ZERO, true)
                                    .gas(3_000_000L)
                                    .via("revertedMulticall")
                                    .andAssert(op -> op.hasKnownStatus(CONTRACT_REVERT_EXECUTED)),
                            caller.call("setCallSet", ZERO, ZERO, airdrop, calls, ZERO, ZERO, false)
                                    .gas(3_000_000L)
                                    .via("multicall"));
                }),
                getTxnRecord("revertedMulticall")
                        .exposingAllTo(all -> all.stream()
                                .filter(record -> record.getReceipt().getStatus() == REVERTED_SUCCESS)
                                .forEach(reverted::add)),
                streamMustIncludePassWithReplayFrom(
                        spec -> {
                            assertEquals(
                                    2, reverted.size(), "Both airdrops must have executed before the outer revert");
                            return forMatchingResults(reverted, (record, parts) -> {
                                assertTrue(parts.body().hasTokenAirdrop());
                                assertEquals(toPbj(REVERTED_SUCCESS), parts.status());
                                assertEquals(0, record.getNewPendingAirdropsCount());
                                assertTrue(
                                        parts.outputIfPresent(TOKEN_AIRDROP).isEmpty(),
                                        "Reverted airdrop emitted an output");
                            });
                        },
                        Duration.ofSeconds(30)),
                getTxnRecord("multicall")
                        .exposingAllTo(all -> all.stream()
                                .filter(record -> record.getNewPendingAirdropsCount() > 0)
                                .forEach(records::add)),
                assertPendingOutputs(records, List.of(10L, 20L), CONTRACT_CALL));
    }

    private static SpecOperation assertPendingOutputs(
            final List<TransactionRecord> records,
            final List<Long> balances,
            final TransactionOneOfType... additionalOutputs) {
        return streamMustIncludePassWithReplayFrom(
                spec -> {
                    assertEquals(balances.size(), records.size());
                    for (int i = 0; i < balances.size(); i++) {
                        final var expected = moving(balances.get(i), TOKEN)
                                .between(SENDER, RECEIVER)
                                .specializedForPendingAirdrop(spec);
                        assertEquals(expected, records.get(i).getNewPendingAirdropsList());
                    }
                    return forMatchingResults(records, (record, parts) -> {
                        for (final var kind : additionalOutputs) {
                            assertTrue(
                                    parts.outputIfPresent(kind).isPresent(),
                                    () -> "Missing " + kind + " at " + parts.consensusTimestamp());
                        }
                        final var output = parts.outputIfPresent(TOKEN_AIRDROP)
                                .orElseThrow(() ->
                                        new AssertionError("Missing airdrop output at " + parts.consensusTimestamp()));
                        final var expected = record.getNewPendingAirdropsList().stream()
                                .map(r -> protoToPbj(r, PendingAirdropRecord.class))
                                .toList();
                        assertEquals(expected, output.tokenAirdropOrThrow().newPendingAirdrops());
                    });
                },
                Duration.ofSeconds(30));
    }

    private static BlockStreamAssertion forMatchingResults(
            final List<TransactionRecord> records,
            final BiConsumer<TransactionRecord, BlockTransactionParts> assertion) {
        final var timestamps =
                records.stream().map(r -> toPbj(r.getConsensusTimestamp())).toList();
        return block -> {
            for (final var unit : new RoleFreeBlockUnitSplit().split(block)) {
                final var matches = unit.blockTransactionParts().stream()
                        .filter(BlockTransactionParts::hasResult)
                        .filter(parts -> timestamps.contains(parts.consensusTimestamp()))
                        .toList();
                if (matches.isEmpty()) {
                    continue;
                }
                assertEquals(records.size(), matches.size());
                for (int i = 0; i < records.size(); i++) {
                    final var parts = matches.get(i);
                    assertEquals(timestamps.get(i), parts.consensusTimestamp());
                    assertion.accept(records.get(i), parts);
                }
                return true;
            }
            return false;
        };
    }
}
