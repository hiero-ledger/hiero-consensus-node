// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.clpr;

import static com.hedera.hapi.node.state.clpr.ClprChannelStatus.ACTIVE;
import static com.hedera.hapi.node.state.clpr.ClprChannelStatus.PAUSED;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.CHANNELS_STATE_ID;
import static com.hedera.node.app.service.clpr.impl.schemas.V0780ClprSchema.LEDGER_CONFIGURATION_STATE_ID;
import static com.hedera.services.bdd.junit.EmbeddedReason.NEEDS_STATE_ACCESS;
import static com.hedera.services.bdd.junit.TestTags.CLPR;
import static com.hedera.services.bdd.spec.HapiSpec.hapiTest;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprCreateChannel;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprCreateConnector;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprSubmitBundle;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprUpdateLedgerConfiguration;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCall;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.contractCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.cryptoCreate;
import static com.hedera.services.bdd.spec.transactions.TxnVerbs.uploadInitCode;
import static com.hedera.services.bdd.spec.transactions.clpr.HapiClprUpdateLedgerConfiguration.defaultThrottles;
import static com.hedera.services.bdd.spec.utilops.CustomSpecAssert.allRunFor;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.blockingOrder;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.overriding;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.sourcing;
import static com.hedera.services.bdd.spec.utilops.UtilVerbs.withOpContext;
import static com.hedera.services.bdd.suites.HapiSuite.GENESIS;
import static com.hedera.services.bdd.suites.HapiSuite.ONE_HUNDRED_HBARS;
import static com.hedera.services.bdd.suites.clpr.ClprTestProofs.runningHashAfter;
import static com.hedera.services.bdd.suites.clpr.ClprTestProofs.toConfigProofBytes;
import static com.hedera.services.bdd.suites.interledger.ClprTestHelpers.CLPR_SERVICE_ADDRESS_20;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CLPR_NO_PROGRESS;
import static com.hederahashgraph.api.proto.java.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;

import com.google.protobuf.ByteString;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.LeakyEmbeddedHapiTest;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hedera.services.bdd.spec.transactions.contract.HapiContractCall;
import com.hederahashgraph.api.proto.java.ClprBundleContent;
import com.hederahashgraph.api.proto.java.ClprChannelStatus;
import com.hederahashgraph.api.proto.java.ClprLedgerConfiguration;
import com.hederahashgraph.api.proto.java.ClprMessage;
import com.hederahashgraph.api.proto.java.ClprMessagePayload;
import com.hederahashgraph.api.proto.java.ClprMessageReply;
import com.hederahashgraph.api.proto.java.ClprMessageReplyStatus;
import com.hederahashgraph.api.proto.java.ClprQueueMetadata;
import com.swirlds.state.spi.WritableKVState;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;

/**
 * Bundle-handler tests that play the role of a misbehaving or edge-case peer by submitting
 * forged {@link ClprBundleContent} payloads through {@code clprSubmitBundle}. Embedded mode
 * is used so {@code channel.sentRunningHash} can be read mid-test and folded into the
 * forgery — the handler's Step 4 hash check requires the bundle's claimed
 * {@code metadata.received_running_hash} to match A's actual outbound chain.
 */
@Tag(CLPR)
public class ClprNegativePeerSuite {

    private static final String VERIFIER_CONTRACT = "ClprPassThroughVerifier";
    private static final String CONNECTOR_CONTRACT = "PassThroughAuth";
    private static final String CLPR_CONTRACT = "ClprSystemContract";
    private static final byte[] ZERO_HASH = new byte[32];
    /** The peer's DATA message 1, addressed to an unknown connector. */
    private static final ClprMessagePayload FIRST_PEER_DATA = dataPayload(new byte[32], "B-data-1");

    @LeakyEmbeddedHapiTest(reason = NEEDS_STATE_ACCESS)
    @DisplayName("Malformed (raw) bundle → CLPR_BUNDLE_VERIFICATION_FAILED")
    final Stream<DynamicTest> malformedBundleRejected() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    return blockingOrder(
                            clprUpdateLedgerConfiguration()
                                    .configuration(defaultLedgerConfig())
                                    .payingWith(GENESIS),
                            clprCreateChannel()
                                    .channelId(crypto.channelId())
                                    .salt(crypto.salt())
                                    .peerVerifier(crypto.peerVerifier())
                                    .verifierContract(VERIFIER_CONTRACT)
                                    .configProofBytes(toConfigProofBytes(defaultLedgerConfig()))
                                    .payingWith(GENESIS),
                            clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(bundleWithSwappedMessageOrder())
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)
                                    .hasKnownStatus(CLPR_BUNDLE_VERIFICATION_FAILED));
                }));
    }

    /** Spec §4.5 step 4: out-of-order replies → channel PAUSED (no bundle-level rejection). */
    @LeakyEmbeddedHapiTest(reason = NEEDS_STATE_ACCESS)
    @DisplayName("Out-of-order replies → channel PAUSED (spec §4.5)")
    final Stream<DynamicTest> outOfOrderReplies() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    final var aSentRunningHash = new AtomicReference<byte[]>();
                    return blockingOrder(concat(
                            setupChannelWithTwoSends(crypto, defaultLedgerConfig(), aSentRunningHash),
                            sourcing(() -> clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(bundleWithOutOfOrderReplies(aSentRunningHash.get()))
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)),
                            requirePaused(crypto)));
                }));
    }

    /** Spec §4.5 PAUSED-recovery: after PAUSED, a well-formed reply bundle returns the channel to ACTIVE. */
    @LeakyEmbeddedHapiTest(reason = NEEDS_STATE_ACCESS)
    @DisplayName("PAUSED → ACTIVE recovery after a multi-message bundle (spec §4.5)")
    final Stream<DynamicTest> pausedToActiveRecoveryAfterMultiMessageBundle() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    final var aSentRunningHash = new AtomicReference<byte[]>();
                    return blockingOrder(concat(
                            setupChannelWithTwoSends(crypto, defaultLedgerConfig(), aSentRunningHash),
                            sourcing(() -> clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(bundleWithOutOfOrderReplies(aSentRunningHash.get()))
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)),
                            requirePaused(crypto),
                            sourcing(() -> clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(bundleWithCorrectlyOrderedReplies(aSentRunningHash.get()))
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)),
                            requireActive(crypto)));
                }));
    }

    /**
     * A bundle whose messages the channel already received makes no progress. Resubmitting it is rejected
     * and does not resume a channel that a later bundle paused.
     */
    @LeakyEmbeddedHapiTest(reason = NEEDS_STATE_ACCESS)
    @DisplayName("Resubmitted bundle → CLPR_NO_PROGRESS and channel stays PAUSED")
    final Stream<DynamicTest> resubmittedBundleDoesNotResumePausedChannel() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    final var aSentRunningHash = new AtomicReference<byte[]>();
                    return blockingOrder(concat(
                            setupChannelWithTwoSends(crypto, defaultLedgerConfig(), aSentRunningHash),
                            // B1: the peer's first DATA message is accepted
                            sourcing(() -> clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(firstDataBundle(aSentRunningHash.get()))
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)),
                            requireActive(crypto),
                            requireReceivedMessageId(crypto, 1),
                            // B2: replies out of order pause the channel
                            sourcing(() -> clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(outOfOrderRepliesAfterFirstData(aSentRunningHash.get()))
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)),
                            requirePaused(crypto),
                            // B1 again: nothing new, so it is rejected and the channel stays paused
                            sourcing(() -> clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(firstDataBundle(aSentRunningHash.get()))
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)
                                    .hasKnownStatus(CLPR_NO_PROGRESS)),
                            requirePaused(crypto),
                            requireReceivedMessageId(crypto, 1)));
                }));
    }

    /**
     * Spec §4.2 step 6 vs §4.3 step 5: handler-driven reply enqueues bypass {@code maxQueueDepth},
     * but the next app-originated {@code sendMessage} respects it and reverts.
     */
    @LeakyEmbeddedHapiTest(
            reason = NEEDS_STATE_ACCESS,
            overrides = {"clpr.connectorQueueQuotaPct"})
    @DisplayName("Queue-full during multi-message inbound: reply enqueues bypass cap, app sends blocked")
    final Stream<DynamicTest> queueFullDuringMultiMessageInbound() {
        final var aSentRunningHash = new AtomicReference<byte[]>();
        // 2 sends fit under cap=4; the bundle's 2 reply enqueues push next_message_id to 5.
        final int tightQueueDepth = 4;
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT,
                "hiero:testing",
                CLPR_SERVICE_ADDRESS_20,
                crypto -> withOpContext((spec, log) -> {
                    final var original = readLedgerConfig(spec);
                    // This embedded fixture represents a ledger that began with a small queue limit.
                    // Admin reductions are rejected; only fixture setup may seed this starting state.
                    writeLedgerConfig(
                            spec,
                            original.copyBuilder()
                                    .throttles(original.throttlesOrThrow()
                                            .copyBuilder()
                                            .maxQueueDepth(tightQueueDepth))
                                    .build());
                    try {
                        allRunFor(
                                spec,
                                concat(
                                        new SpecOperation[] {
                                            // 100% disables the per-connector quota so the depth cap isn't masked by
                                            // §8.11.
                                            overriding("clpr.connectorQueueQuotaPct", "100"),
                                        },
                                        setupChannelWithTwoSends(
                                                crypto, defaultLedgerConfig(tightQueueDepth), aSentRunningHash),
                                        sourcing(() -> clprSubmitBundle()
                                                .channelId(crypto.channelId())
                                                .bundlePayload(bundleWithTwoDataMessagesUnknownConnector(
                                                        aSentRunningHash.get()))
                                                .endpointNodeId(0L)
                                                .payingWith(GENESIS)),
                                        withOpContext((checkSpec, opLog) -> {
                                            final var conn = readChannel(checkSpec, crypto);
                                            if (conn.nextMessageId() <= tightQueueDepth) {
                                                throw new AssertionError("Expected next_message_id > " + tightQueueDepth
                                                        + " after reply enqueues; was " + conn.nextMessageId());
                                            }
                                        }),
                                        sendMessageOp(crypto, "msg-blocked").hasKnownStatus(CONTRACT_REVERT_EXECUTED)));
                    } finally {
                        writeLedgerConfig(spec, original);
                    }
                })));
    }

    /** Step 8's non-resetting {@code responseIndex} must skip the Data slot between two replies. */
    @LeakyEmbeddedHapiTest(reason = NEEDS_STATE_ACCESS)
    @DisplayName("Interleaved Data+Reply in same bundle → channel stays ACTIVE")
    final Stream<DynamicTest> interleavedDataAndReplyInSameBundle() {
        return hapiTest(ClprChannelCrypto.withVerifier(
                VERIFIER_CONTRACT, "hiero:testing", CLPR_SERVICE_ADDRESS_20, crypto -> {
                    final var aSentRunningHash = new AtomicReference<byte[]>();
                    return blockingOrder(concat(
                            setupChannelWithTwoSends(crypto, defaultLedgerConfig(), aSentRunningHash),
                            sourcing(() -> clprSubmitBundle()
                                    .channelId(crypto.channelId())
                                    .bundlePayload(bundleInterleavedDataAndReply(aSentRunningHash.get()))
                                    .endpointNodeId(0L)
                                    .payingWith(GENESIS)),
                            requireActive(crypto)));
                }));
    }

    // ── Setup helpers ────────────────────────────────────────────────────────

    /**
     * Builds the common setup: ledger config + verifier/connector/system contracts + channel
     * creation + connector registration + 2 app-originated sends. Captures A's
     * {@code sentRunningHash} into {@code aSentRunningHash} so forged bundles can pass Step 4.
     */
    private SpecOperation[] setupChannelWithTwoSends(
            final ClprChannelCrypto crypto,
            final ClprLedgerConfiguration config,
            final AtomicReference<byte[]> aSentRunningHash) {
        return new SpecOperation[] {
            clprUpdateLedgerConfiguration().configuration(config).payingWith(GENESIS),
            uploadInitCode(CONNECTOR_CONTRACT),
            contractCreate(CONNECTOR_CONTRACT),
            uploadInitCode(CLPR_CONTRACT),
            contractCreate(CLPR_CONTRACT),
            cryptoCreate("caller").balance(ONE_HUNDRED_HBARS),
            clprCreateChannel()
                    .channelId(crypto.channelId())
                    .salt(crypto.salt())
                    .peerVerifier(crypto.peerVerifier())
                    .verifierContract(VERIFIER_CONTRACT)
                    .configProofBytes(toConfigProofBytes(config))
                    .payingWith(GENESIS),
            clprCreateConnector()
                    .connectorId(crypto.connectorId())
                    .ed25519Identity(crypto.seed())
                    .salt(crypto.connectorSalt())
                    .channelId(crypto.channelId())
                    .connectorContract(CONNECTOR_CONTRACT)
                    .adminKeyName(GENESIS)
                    .lockedStake(100_000_000L)
                    .payingWith(GENESIS),
            sendMessageOp(crypto, "msg-1"),
            sendMessageOp(crypto, "msg-2"),
            withOpContext((spec, opLog) -> aSentRunningHash.set(
                    readChannel(spec, crypto).sentRunningHash().toByteArray())),
        };
    }

    private static HapiContractCall sendMessageOp(final ClprChannelCrypto crypto, final String data) {
        return contractCall(
                        CLPR_CONTRACT,
                        "sendMessage",
                        crypto.channelId(),
                        crypto.connectorId(),
                        new byte[20],
                        data.getBytes(StandardCharsets.UTF_8))
                .gas(2_000_000L)
                .payingWith("caller");
    }

    private SpecOperation requireActive(final ClprChannelCrypto crypto) {
        return withOpContext((spec, opLog) -> {
            final var conn = readChannel(spec, crypto);
            if (conn.status() != ACTIVE) {
                throw new AssertionError("Expected ACTIVE, was " + conn.status());
            }
        });
    }

    private SpecOperation requirePaused(final ClprChannelCrypto crypto) {
        return withOpContext((spec, opLog) -> {
            final var conn = readChannel(spec, crypto);
            if (conn.status() != PAUSED) {
                throw new AssertionError("Expected PAUSED, was " + conn.status());
            }
        });
    }

    private SpecOperation requireReceivedMessageId(final ClprChannelCrypto crypto, final long expected) {
        return withOpContext((spec, opLog) -> {
            final var conn = readChannel(spec, crypto);
            if (conn.receivedMessageId() != expected) {
                throw new AssertionError(
                        "Expected received_message_id " + expected + ", was " + conn.receivedMessageId());
            }
        });
    }

    private ClprChannel readChannel(final HapiSpec spec, final ClprChannelCrypto crypto) {
        final var conn = embeddedClprChannelsOrThrow(spec).get(new ProtoBytes(Bytes.wrap(crypto.channelId())));
        if (conn == null) {
            throw new IllegalStateException("Channel not found in embedded state");
        }
        return conn;
    }

    private @NonNull WritableKVState<ProtoBytes, ClprChannel> embeddedClprChannelsOrThrow(final HapiSpec spec) {
        return spec.embeddedStateOrThrow().getWritableStates(ClprService.NAME).get(CHANNELS_STATE_ID);
    }

    private static SpecOperation[] concat(final SpecOperation[] head, final SpecOperation... tail) {
        final var out = new SpecOperation[head.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(tail, 0, out, head.length, tail.length);
        return out;
    }

    private static SpecOperation[] concat(
            final SpecOperation[] head, final SpecOperation[] mid, final SpecOperation... tail) {
        final var out = new SpecOperation[head.length + mid.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(mid, 0, out, head.length, mid.length);
        System.arraycopy(tail, 0, out, head.length + mid.length, tail.length);
        return out;
    }

    private static com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration readLedgerConfig(final HapiSpec spec) {
        return spec.embeddedStateOrThrow()
                .getReadableStates(ClprService.NAME)
                .<com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration>getSingleton(LEDGER_CONFIGURATION_STATE_ID)
                .get();
    }

    private static void writeLedgerConfig(
            final HapiSpec spec, final com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration config) {
        spec.mutateEmbeddedState(state -> state.getWritableStates(ClprService.NAME)
                .<com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration>getSingleton(LEDGER_CONFIGURATION_STATE_ID)
                .put(config));
    }

    private static ClprLedgerConfiguration defaultLedgerConfig() {
        return defaultLedgerConfig(10_000);
    }

    private static ClprLedgerConfiguration defaultLedgerConfig(final int maxQueueDepth) {
        return ClprLedgerConfiguration.newBuilder()
                .setChainId("hiero:testing")
                .setServiceAddress(ByteString.copyFrom(CLPR_SERVICE_ADDRESS_20))
                .setThrottles(defaultThrottles().toBuilder()
                        .setMaxQueueDepth(maxQueueDepth)
                        .build())
                .build();
    }

    // ── Bundle helpers ─────────────────────────────────────────────────────

    /** Raw {@link ClprBundleContent} (not wrapped in a StateProof) — verifier reverts. */
    private static byte[] bundleWithSwappedMessageOrder() {
        final var payloadA = dataPayload(new byte[] {1, 2, 3}, "msg-A");
        final var payloadB = dataPayload(new byte[] {4, 5, 6}, "msg-B");
        final var h1 = sha256(ZERO_HASH, payloadA.toByteArray());
        final var claimedRunningHash = sha256(h1, payloadB.toByteArray());
        return ClprBundleContent.newBuilder()
                .setMetadata(ClprQueueMetadata.newBuilder()
                        .setNextMessageId(3)
                        .setSentRunningHash(ByteString.copyFrom(claimedRunningHash))
                        .setReceivedMessageId(0)
                        .setStatus(ClprChannelStatus.ACTIVE)
                        .build())
                .addMessages(payloadB)
                .addMessages(payloadA)
                .build()
                .toByteArray();
    }

    /** [data 1] — the peer's first message; it acknowledges none of A's messages. */
    private static byte[] firstDataBundle(final byte[] aSentRunningHash) {
        final var bundle = ClprBundleContent.newBuilder()
                .setMetadata(ClprQueueMetadata.newBuilder()
                        .setNextMessageId(2)
                        .setReceivedMessageId(0)
                        .setReceivedRunningHash(ByteString.copyFrom(aSentRunningHash))
                        .setStatus(ClprChannelStatus.ACTIVE)
                        .build())
                .addMessages(FIRST_PEER_DATA)
                .build();
        return ClprTestProofs.toBundleProofBytes(bundle);
    }

    /** [reply→2, reply→1] as the peer's messages 2 and 3, following {@link #firstDataBundle}. */
    private static byte[] outOfOrderRepliesAfterFirstData(final byte[] aSentRunningHash) {
        final var bundle = ClprBundleContent.newBuilder()
                .setMetadata(ClprQueueMetadata.newBuilder()
                        .setNextMessageId(4)
                        .setReceivedMessageId(2)
                        .setReceivedRunningHash(ByteString.copyFrom(aSentRunningHash))
                        .setStatus(ClprChannelStatus.ACTIVE)
                        .build())
                .addMessages(replyPayload(2L))
                .addMessages(replyPayload(1L))
                .build();
        return ClprTestProofs.toBundleProofBytes(bundle, runningHashAfter(ZERO_HASH, List.of(FIRST_PEER_DATA)));
    }

    /** [reply→2, reply→1] — violates the strictly-increasing order Step 8 expects. */
    private static byte[] bundleWithOutOfOrderReplies(final byte[] aSentRunningHash) {
        return replyBundle(aSentRunningHash, replyPayload(2L), replyPayload(1L));
    }

    /** [reply→1, reply→2] — well-formed, used to drive PAUSED → ACTIVE recovery. */
    private static byte[] bundleWithCorrectlyOrderedReplies(final byte[] aSentRunningHash) {
        return replyBundle(aSentRunningHash, replyPayload(1L), replyPayload(2L));
    }

    /**
     * 2 data messages with an unknown connector_id. The handler emits
     * {@code CONNECTOR_NOT_FOUND} replies (still enqueued into A's outbound).
     * {@code metadata.received_message_id = 0} so A's {@code ackedMessageId} doesn't
     * advance — otherwise the in-flight count would mask the depth-cap boundary.
     */
    private static byte[] bundleWithTwoDataMessagesUnknownConnector(final byte[] aSentRunningHash) {
        final var bundle = ClprBundleContent.newBuilder()
                .setMetadata(ClprQueueMetadata.newBuilder()
                        // nextMessageId = ackedMessageId(0) + 1 + msgCount(2) — see ClprTestProofs.
                        .setNextMessageId(3)
                        .setReceivedMessageId(0)
                        .setReceivedRunningHash(ByteString.copyFrom(aSentRunningHash))
                        .setStatus(ClprChannelStatus.ACTIVE)
                        .build())
                .addMessages(dataPayload(new byte[32], "B-data-1"))
                .addMessages(dataPayload(new byte[32], "B-data-2"))
                .build();
        return ClprTestProofs.toBundleProofBytes(bundle);
    }

    /** [reply→1, data, reply→2] — exercises Step 8's non-resetting responseIndex. */
    private static byte[] bundleInterleavedDataAndReply(final byte[] aSentRunningHash) {
        final var bundle = ClprBundleContent.newBuilder()
                .setMetadata(ClprQueueMetadata.newBuilder()
                        .setNextMessageId(4)
                        .setReceivedMessageId(2)
                        .setReceivedRunningHash(ByteString.copyFrom(aSentRunningHash))
                        .setStatus(ClprChannelStatus.ACTIVE)
                        .build())
                .addMessages(replyPayload(1L))
                .addMessages(dataPayload(new byte[32], "B-interleaved-data"))
                .addMessages(replyPayload(2L))
                .build();
        return ClprTestProofs.toBundleProofBytes(bundle);
    }

    private static byte[] replyBundle(final byte[] aSentRunningHash, final ClprMessagePayload... replies) {
        final var bundleBuilder = ClprBundleContent.newBuilder()
                .setMetadata(ClprQueueMetadata.newBuilder()
                        .setNextMessageId(replies.length + 1)
                        .setReceivedMessageId(replies.length)
                        .setReceivedRunningHash(ByteString.copyFrom(aSentRunningHash))
                        .setStatus(ClprChannelStatus.ACTIVE)
                        .build());
        for (final var reply : replies) {
            bundleBuilder.addMessages(reply);
        }
        return ClprTestProofs.toBundleProofBytes(bundleBuilder.build());
    }

    private static ClprMessagePayload replyPayload(final long replyTargetId) {
        return ClprMessagePayload.newBuilder()
                .setMessageReply(ClprMessageReply.newBuilder()
                        .setMessageId(replyTargetId)
                        .setStatus(ClprMessageReplyStatus.SUCCESS)
                        .setMessageReplyData(ByteString.EMPTY)
                        .build())
                .build();
    }

    private static ClprMessagePayload dataPayload(final byte[] connectorAddr, final String data) {
        return ClprMessagePayload.newBuilder()
                .setMessage(ClprMessage.newBuilder()
                        .setConnectorId(ByteString.copyFrom(connectorAddr))
                        .setTargetApplication(ByteString.copyFrom(new byte[20]))
                        .setSender(ByteString.copyFrom(new byte[20]))
                        .setMessageData(ByteString.copyFromUtf8(data))
                        .build())
                .build();
    }

    private static byte[] sha256(final byte[] previousHash, final byte[] serializedPayload) {
        try {
            final var digest = MessageDigest.getInstance("SHA-256");
            digest.update(previousHash);
            digest.update(serializedPayload);
            return digest.digest();
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
