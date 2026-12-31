// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.clpr;

import static com.hedera.node.app.hapi.utils.blocks.BlockStreamAccess.BLOCK_STREAM_ACCESS;
import static com.hedera.services.bdd.junit.TestTags.MULTINETWORK;
import static com.hedera.services.bdd.junit.hedera.ExternalPath.BLOCK_STREAMS_DIR;
import static com.hedera.services.bdd.junit.hedera.NodeSelector.byNodeId;
import static com.hedera.services.bdd.junit.hedera.utils.NetworkUtils.classicFeeCollectorIdFor;
import static com.hedera.services.bdd.spec.HapiSpec.networkHapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoTransfer;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.crypto.HapiCryptoTransfer.tinyBarsFromTo;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withOpContext;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.contract.Utils.FunctionType.FUNCTION;
import static com.hedera.services.bdd.suites.contract.Utils.getABIFor;
import static java.util.stream.Collectors.groupingBy;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.MultiNetworkHapiTest;
import com.hedera.services.bdd.junit.MultiNetworkHapiTest.Network;
import com.hedera.services.bdd.junit.MultiNetworkLeakyHapiTest;
import com.hedera.services.bdd.junit.hedera.HederaNode;
import com.hedera.services.bdd.junit.hedera.subprocess.SubProcessNetwork;
import com.hedera.services.bdd.junit.support.translators.inputs.TransactionParts;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.spec.queries.QueryVerbs;
import com.hedera.services.bdd.spec.utilops.FakeNmt;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * The nodes of a ledger take turns submitting each bundle a peer ledger sends them (clpr-hiero-endpoint-spec.md
 * §13.5), so that normally one of them pays for it.
 *
 * <p>Ledger B has four nodes and sends messages to ledger A, which has one. While B has messages that A has not
 * acknowledged, every node of B syncs with A each second and receives A's bundle, which carries A's replies and
 * acknowledgements. So every node of B holds each of A's bundles, and without the stagger each would submit it. The
 * test counts the {@code ClprSubmitBundle} transactions B's nodes pay for in B's block stream, grouped by the SHA-256
 * of the bundle payload, and asserts the bound of #28691: at most 1.5 submissions per distinct bundle, and fewer than
 * one in ten distinct bundles submitted by more than one node. Then it stops one node of B and sends messages until a
 * bundle that node would have submitted first has gone out, which shows the next node took over. Last, it restarts
 * that node and waits until it is active, so that all of B is up when its logs and streams are validated.
 *
 * <p>B uses the default stagger ({@code clpr.bundleSubmissionStaggerStep=3s}, {@code ...Max=9s}). The test runs B with
 * a node down for a while, so it runs on its own networks.
 */
@Tag(MULTINETWORK)
@MultiNetworkLeakyHapiTest
public class ClprHieroToHieroStaggerSuite extends HieroToHieroBase {
    private static final Logger log = LogManager.getLogger(ClprHieroToHieroStaggerSuite.class);

    private static final String LEDGER_A = "ledgerA_stagger";
    private static final String LEDGER_B = "ledgerB_stagger";
    private static final int LEDGER_B_SIZE = 4;
    private static final String CALLER = "staggerCaller";

    /** Messages B sends, one at a time, while its submissions are counted. */
    private static final int COUNTED_ROUNDS = 12;

    /** Most messages B sends with a node down before a bundle that node would have submitted first goes out. */
    private static final int MAX_TAKEOVER_ROUNDS = 24;

    /** The node of B stopped for the takeover; not node 0, whose block stream the test reads. */
    private static final long STOPPED_NODE_ID = 3L;

    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofMinutes(1);

    /** The bound #28691 sets on node-paid submissions per distinct bundle, on average. */
    private static final double MAX_SUBMISSIONS_PER_BUNDLE = 1.5;

    /** The bound #28691 sets on the share of distinct bundles more than one node submits. */
    private static final double MAX_SHARE_SUBMITTED_BY_SEVERAL_NODES = 0.10;

    /** Balance given to each node account of B, which pays for the bundles that node submits. */
    private static final long NODE_ACCOUNT_FUNDING = 100_000_000_000L;

    @MultiNetworkHapiTest({@Network(name = LEDGER_A), @Network(name = LEDGER_B, size = LEDGER_B_SIZE)})
    @DisplayName("Staggered submission: four nodes submit each of the peer's bundles about once, and the next node "
            + "takes over from a node that is down")
    Stream<DynamicTest> nodesTakeTurnsSubmittingPeerBundles(
            final SubProcessNetwork ledgerA, final SubProcessNetwork ledgerB) {
        final var crypto = new ClprCrypto(ledgerA, ledgerB);
        final int portA = ledgerA.nodes().getFirst().getGrpcPort();
        final int portB = ledgerB.nodes().getFirst().getGrpcPort();
        final var sent = new AtomicLong();
        return multiNetworkHapiTest(
                "nodesTakeTurnsSubmittingPeerBundles",
                Stream.of(
                                Stream.of(fundNodeAccounts(ledgerB)),
                                setupBothNetworks(ledgerA, ledgerB, portA, portB, crypto),
                                Stream.of(
                                        sendOneAtATime(ledgerB, crypto, sent, COUNTED_ROUNDS),
                                        assertEachBundleSubmittedAboutOnce(ledgerB, crypto),
                                        nextNodeTakesOverFromAStoppedOne(ledgerB, crypto, sent),
                                        restartStoppedNode(ledgerB, STOPPED_NODE_ID)))
                        .flatMap(steps -> steps));
    }

    /** Funds every node account of {@code network}, since any of its nodes may pay for a bundle. */
    private static DynamicTest fundNodeAccounts(final SubProcessNetwork network) {
        return networkHapiTest(
                        "Fund the node accounts of " + network.name(),
                        network,
                        network.nodes().stream()
                                .map(node -> cryptoTransfer(tinyBarsFromTo(
                                        GENESIS,
                                        String.valueOf(classicFeeCollectorIdFor(node.getNodeId())),
                                        NODE_ACCOUNT_FUNDING)))
                                .toArray(SpecOperation[]::new))
                .findFirst()
                .orElseThrow();
    }

    /**
     * Sends {@code rounds} messages from {@code network}, one at a time: each waits until {@code network} has received
     * the peer's reply to it and the peer's acknowledgement of it.
     */
    private static DynamicTest sendOneAtATime(
            final SubProcessNetwork network, final ClprCrypto crypto, final AtomicLong sent, final int rounds) {
        return networkHapiTest(
                        "Send " + rounds + " messages from " + network.name() + " one at a time",
                        network,
                        withOpContext((spec, opLog) -> {
                            prepareToSend(spec);
                            for (int i = 0; i < rounds; i++) {
                                sendAndAwaitReply(spec, network, crypto, sent);
                            }
                        }))
                .findFirst()
                .orElseThrow();
    }

    /** Asserts the bound of #28691 on what the nodes of {@code network} submitted so far for the channel. */
    private static DynamicTest assertEachBundleSubmittedAboutOnce(
            final SubProcessNetwork network, final ClprCrypto crypto) {
        return DynamicTest.dynamicTest("Each bundle was submitted about once on " + network.name(), () -> {
            final var submissions = nodePaidSubmissions(network, crypto);
            assertFalse(submissions.isEmpty(), "No node-paid ClprSubmitBundle on " + network.name());
            final Map<Bytes, List<Submission>> byBundle =
                    submissions.stream().collect(groupingBy(Submission::payloadHash));
            final int distinct = byBundle.size();
            final long submittedBySeveralNodes = byBundle.values().stream()
                    .filter(copies -> copies.stream()
                                    .mapToLong(Submission::payer)
                                    .distinct()
                                    .count()
                            > 1)
                    .count();
            final var summary = submissions.size() + " node-paid submissions of " + distinct + " distinct bundles, "
                    + submittedBySeveralNodes + " of them submitted by more than one node";
            log.info("On {}: {} (payers: {})", network.name(), summary, payerCounts(submissions));
            assertTrue(
                    submissions.size() <= MAX_SUBMISSIONS_PER_BUNDLE * distinct,
                    "Expected at most " + MAX_SUBMISSIONS_PER_BUNDLE + " submissions per bundle, got " + summary);
            assertTrue(
                    submittedBySeveralNodes < MAX_SHARE_SUBMITTED_BY_SEVERAL_NODES * distinct,
                    "Expected fewer than " + MAX_SHARE_SUBMITTED_BY_SEVERAL_NODES * 100
                            + "% of bundles submitted by more than one node, got " + summary);
        });
    }

    /**
     * Stops node {@link #STOPPED_NODE_ID} of {@code network}, then sends messages from it one at a time until a bundle
     * that node would have submitted first has been submitted by another node, and every message gets its reply.
     */
    private static DynamicTest nextNodeTakesOverFromAStoppedOne(
            final SubProcessNetwork network, final ClprCrypto crypto, final AtomicLong sent) {
        return networkHapiTest(
                        "Stop node " + STOPPED_NODE_ID + " of " + network.name()
                                + " and send until another node takes over its turn",
                        network,
                        FakeNmt.shutdownWithin(byNodeId(STOPPED_NODE_ID), SHUTDOWN_TIMEOUT),
                        withOpContext((spec, opLog) -> {
                            // Anything in a later block was submitted while the node was down
                            final long stoppedAfterBlock = latestBlockNumber(network);
                            prepareToSend(spec);
                            final var nodeIds = network.nodes().stream()
                                    .map(HederaNode::getNodeId)
                                    .sorted()
                                    .toList();
                            final long stoppedPayer = classicFeeCollectorIdFor(STOPPED_NODE_ID);
                            Optional<Submission> takeover = Optional.empty();
                            for (int i = 0; i < MAX_TAKEOVER_ROUNDS && takeover.isEmpty(); i++) {
                                sendAndAwaitReply(spec, network, crypto, sent);
                                final var submissions = nodePaidSubmissions(network, crypto);
                                // The boundary block lags consensus, so bundles the stopped node submitted can
                                // appear after it. Skip every bundle the stopped node paid for; only a bundle it
                                // never submitted shows a takeover
                                final var stoppedNodeBundles = submissions.stream()
                                        .filter(submission -> submission.payer() == stoppedPayer)
                                        .map(Submission::payloadHash)
                                        .collect(Collectors.toSet());
                                takeover = submissions.stream()
                                        .filter(submission -> submission.blockNumber() > stoppedAfterBlock)
                                        .filter(submission -> !stoppedNodeBundles.contains(submission.payloadHash()))
                                        .filter(submission ->
                                                firstToSubmit(nodeIds, submission.digest()) == STOPPED_NODE_ID)
                                        .findFirst();
                            }
                            assertTrue(
                                    takeover.isPresent(),
                                    "No other node submitted a bundle node " + STOPPED_NODE_ID
                                            + " would have submitted first in " + MAX_TAKEOVER_ROUNDS + " messages");
                            final long payer = takeover.get().payer();
                            opLog.info(
                                    "Node {} (account {}) submitted a bundle that node {} would have submitted first,"
                                            + " in block {}",
                                    nodeIds.stream()
                                            .filter(id -> classicFeeCollectorIdFor(id) == payer)
                                            .findFirst()
                                            .orElseThrow(),
                                    payer,
                                    STOPPED_NODE_ID,
                                    takeover.get().blockNumber());
                        }))
                .findFirst()
                .orElseThrow();
    }

    private static void prepareToSend(final HapiSpec spec) {
        allRunFor(
                spec,
                cryptoCreate(CALLER).balance(ONE_HUNDRED_HBARS),
                uploadInitCode(CLPR_CONTRACT),
                contractCreate(CLPR_CONTRACT));
    }

    /**
     * Sends one message from {@code network} and waits, for at most {@link #DELIVERY_TIMEOUT}, until the network has
     * received the peer's reply to it and the peer has acknowledged it.
     */
    private static void sendAndAwaitReply(
            final HapiSpec spec, final SubProcessNetwork network, final ClprCrypto crypto, final AtomicLong sent)
            throws InterruptedException {
        final long n = sent.incrementAndGet();
        allRunFor(spec, sendOp(crypto, CALLER, "stagger-" + n));
        final var queueStateAbi = getABIFor(FUNCTION, GET_QUEUE_STATE, CLPR_CONTRACT);
        final var deadline = Instant.now().plus(DELIVERY_TIMEOUT);
        final long[] counts = {0L, 0L};
        while (Instant.now().isBefore(deadline)) {
            allRunFor(
                    spec,
                    QueryVerbs.contractCallLocalWithFunctionAbi(CLPR_CONTRACT, queueStateAbi, (Object) crypto.channelId)
                            .exposingTypedResultsTo(results -> {
                                counts[0] = ((BigInteger) results[0]).longValue();
                                counts[1] = ((BigInteger) results[1]).longValue();
                            }));
            if (counts[0] >= n && counts[1] >= n) {
                return;
            }
            Thread.sleep(POLL_INTERVAL.toMillis());
        }
        throw new AssertionError("Message " + n + " from " + network.name() + " not answered within " + DELIVERY_TIMEOUT
                + ": received " + counts[0] + ", acknowledged " + counts[1]);
    }

    /**
     * A {@code ClprSubmitBundle} a node paid for.
     *
     * @param blockNumber the block it is in
     * @param payloadHash the SHA-256 of its bundle payload
     * @param digest the SHA-256 of its channel id and bundle payload, which ranks the nodes for it
     * @param payer the number of the node account that paid for it
     */
    private record Submission(long blockNumber, Bytes payloadHash, Bytes digest, long payer) {}

    /** Reads the node-paid {@code ClprSubmitBundle} transactions for the channel from node 0's block stream. */
    private static List<Submission> nodePaidSubmissions(final SubProcessNetwork network, final ClprCrypto crypto) {
        final var channelId = Bytes.wrap(crypto.channelId);
        final var nodeAccounts = network.nodes().stream()
                .map(node -> classicFeeCollectorIdFor(node.getNodeId()))
                .toList();
        final var blocksDir = network.nodes().getFirst().getExternalPath(BLOCK_STREAMS_DIR);
        final List<Submission> submissions = new ArrayList<>();
        for (final var block : BLOCK_STREAM_ACCESS.readBlocksIgnoringMarkersAndReadErrors(blocksDir)) {
            long blockNumber = -1;
            for (final var item : block.items()) {
                if (item.hasBlockHeader()) {
                    blockNumber = item.blockHeaderOrThrow().number();
                }
                if (!item.hasSignedTransaction()) {
                    continue;
                }
                final var body = bodyOf(item.signedTransactionOrThrow());
                if (body == null
                        || !body.hasClprSubmitBundle()
                        || !channelId.equals(body.clprSubmitBundleOrThrow().channelId())) {
                    continue;
                }
                final long payer =
                        body.transactionIDOrThrow().accountIDOrThrow().accountNumOrThrow();
                if (!nodeAccounts.contains(payer)) {
                    continue;
                }
                final var payload = body.clprSubmitBundleOrThrow().bundlePayload();
                submissions.add(new Submission(blockNumber, sha256(payload), sha256(channelId, payload), payer));
            }
        }
        return submissions;
    }

    /** The number of the latest block in node 0's block stream. */
    private static long latestBlockNumber(final SubProcessNetwork network) {
        final var blocksDir = network.nodes().getFirst().getExternalPath(BLOCK_STREAMS_DIR);
        return BLOCK_STREAM_ACCESS.readBlocksIgnoringMarkersAndReadErrors(blocksDir).stream()
                .flatMap(block -> block.items().stream())
                .filter(item -> item.hasBlockHeader())
                .mapToLong(item -> item.blockHeaderOrThrow().number())
                .max()
                .orElse(-1L);
    }

    /**
     * The node that submits a bundle without waiting, as clpr-hiero-endpoint-spec.md §13.5 describes: the node ids,
     * in ascending order, rotated left by the bundle digest's first eight bytes read as a {@code long}.
     */
    private static long firstToSubmit(final List<Long> sortedNodeIds, final Bytes digest) {
        final long first = ByteBuffer.wrap(digest.toByteArray()).getLong();
        return sortedNodeIds.get(Math.floorMod(first, sortedNodeIds.size()));
    }

    private static Map<Long, Long> payerCounts(final List<Submission> submissions) {
        return submissions.stream().collect(groupingBy(Submission::payer, TreeMap::new, Collectors.counting()));
    }

    private static TransactionBody bodyOf(final Bytes signedTransaction) {
        try {
            return TransactionParts.from(signedTransaction).body();
        } catch (final RuntimeException ignore) {
            return null;
        }
    }

    private static Bytes sha256(final Bytes... parts) {
        try {
            final var digest = MessageDigest.getInstance("SHA-256");
            for (final var part : parts) {
                part.writeTo(digest);
            }
            return Bytes.wrap(digest.digest());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
