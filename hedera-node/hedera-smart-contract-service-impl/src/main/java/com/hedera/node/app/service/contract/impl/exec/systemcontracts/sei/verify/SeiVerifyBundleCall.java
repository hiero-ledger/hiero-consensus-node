// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.sei.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.VERIFY_BUNDLE_RETURN;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.absentMetadataTuple;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.manifestStructTuple;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.metadataTuple;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.ordinalRevertResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.successResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult.gasOnly;
import static java.util.Objects.requireNonNull;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.clpr.impl.verifier.ProvenQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.sei.SeiCometBftProofVerifier;
import com.hedera.node.app.service.contract.impl.exec.gas.SystemContractGasCalculator;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.AbstractCall;
import com.hedera.node.app.service.contract.impl.hevm.HederaWorldUpdater;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hyperledger.besu.evm.frame.MessageFrame;

/**
 * Implements {@code verifyBundle(bytes bundlePayload, bytes trustAnchor, bytes channelContext)} for the
 * Sei verifier system contract (EVM address {@code 0x170}).
 *
 * <p>The {@code bundlePayload} is a proto-encoded {@code ClprSeiBundlePayload}; the
 * {@code trustAnchor} is the proto-encoded {@code SeiTrustAnchor} stored on the Channel.
 * Verification is delegated to {@link SeiCometBftProofVerifier#verifyBundle(byte[], byte[], byte[])}.
 *
 * <p>The {@code channelContext} is the local Channel record's {@code channelId(32) || serviceAddress(20)}. The
 * verifier requires its service address to match the trust anchor and accepts only proven storage slots of its
 * channel, so a valid proof of another channel's queue cannot be relayed into this one.
 *
 * <p>The Sei verifier enforces two service-level invariants before returning, because a Sei bundle's
 * trust anchor is <i>computed</i> from proven validator-set rotation rather than echoed from the
 * payload:
 * <ul>
 *   <li>the relayed {@code metadata} must equal the Merkle-proven queue metadata, the bundle's messages must start
 *       after the peer's proven {@code ackedMessageId}, and the metadata is then scoped to the bundle's last message
 *       when the bundle stops before the peer's last queued message; and</li>
 *   <li>{@code new_trust_anchor} is set on the returned content iff the payload carried verified
 *       rotation evidence, and is always the verifier-computed successor (never the relay's claim).</li>
 * </ul>
 */
public class SeiVerifyBundleCall extends AbstractCall {
    private static final Logger log = LogManager.getLogger(SeiVerifyBundleCall.class);
    private static final long GAS_REQUIREMENT = 100_000L;

    private final byte[] bundlePayload;
    private final byte[] trustAnchor;
    /** {@code channelId(32) || serviceAddress(20)} from the local Channel record; binds the proof to that channel. */
    private final byte[] channelContext;

    public SeiVerifyBundleCall(
            @NonNull final HederaWorldUpdater.Enhancement enhancement,
            @NonNull final SystemContractGasCalculator gasCalculator,
            @NonNull final byte[] bundlePayload,
            @NonNull final byte[] trustAnchor,
            @NonNull final byte[] channelContext) {
        super(gasCalculator, enhancement, true);
        this.bundlePayload = requireNonNull(bundlePayload);
        this.trustAnchor = requireNonNull(trustAnchor);
        this.channelContext = requireNonNull(channelContext);
    }

    @Override
    public boolean allowsStaticFrame() {
        return true;
    }

    @Override
    public @NonNull PricedResult execute(@NonNull final MessageFrame frame) {
        log.info(
                "verifyBundle (Sei) ENTER: bundlePayload={} bytes, trustAnchor={} bytes",
                bundlePayload.length,
                trustAnchor.length);

        final SeiCometBftProofVerifier.VerifiedBundle verified;
        try {
            verified = SeiCometBftProofVerifier.verifyBundle(bundlePayload, trustAnchor, channelContext);
        } catch (final ProofException e) {
            log.info("verifyBundle (Sei): proof rejected: {}", e.getMessage());
            return fail();
        } catch (final Exception e) {
            log.warn("verifyBundle (Sei): unexpected error", e);
            return fail();
        }
        log.info(
                "verifyBundle (Sei): verifier returned blockHash={}, bundleContent={}, provenMetadata={}, rotation={}",
                verified.blockHash32() == null ? "none" : Bytes.wrap(verified.blockHash32()),
                verified.bundleContentBytes() == null ? "none" : verified.bundleContentBytes().length + " bytes",
                verified.queueMetadata() == null ? "none" : metadataSummary(verified.queueMetadata()),
                verified.newTrustAnchor() == null ? "none" : verified.newTrustAnchor().length + " bytes");

        // Content-less result: a state-update-only bundle with no queue content — either a manifest-only
        // recovery (spec §8.1.4) or a trust-anchor rotation. Its queue metadata is absent, so it flows
        // through the same manifest-disabled and manifest-enabled tuple return path as a normal bundle:
        // bundleSuccess emits the zero-nextMessageId sentinel for the null metadata, which EvmClprVerifier
        // decodes back to null metadata so ClprSubmitBundleHandler takes its state-update-only path. (This
        // wire shape is not yet produced by the clpr-evm-endpoint relay — cross-repo follow-up.)
        if (verified.bundleContentBytes() == null) {
            final boolean hasManifest = verified.newEndpointManifestBytes().length > 0;
            final boolean hasRotation = verified.newTrustAnchor() != null;
            if (!hasManifest && !hasRotation) {
                log.warn("verifyBundle (Sei): bundle proved neither content, a trust-anchor rotation, nor a manifest");
                return fail();
            }
            // Build state-update-only content: queue metadata omitted (→ absent sentinel), no messages.
            final var stateBuilder = ClprBundleContent.newBuilder();
            if (hasRotation) {
                stateBuilder
                        .newTrustAnchor(Bytes.wrap(verified.newTrustAnchor()))
                        .newTrustAnchorId(Bytes.wrap(requireNonNull(verified.newTrustAnchorId())));
            }
            return bundleSuccess(stateBuilder.build(), verified);
        }

        final ClprBundleContent content;
        try {
            content = ClprBundleContent.PROTOBUF.parseStrict(
                    Bytes.wrap(verified.bundleContentBytes()).toReadableSequentialData());
        } catch (final Exception e) {
            log.warn("verifyBundle (Sei): inner bytes are not a valid ClprBundleContent: {}", e.getMessage());
            return fail();
        }

        // 1. The relayed metadata must match the Merkle-proven queue state exactly.
        final ClprQueueMetadata metadata = content.metadata();
        final ProvenQueueMetadata proven = requireNonNull(verified.queueMetadata());
        if (metadata == null) {
            log.warn("verifyBundle (Sei): bundle content metadata is missing");
            return fail();
        }
        if (proven.lastBundleMessageId() == 0 && !content.messages().isEmpty()) {
            log.warn(
                    "verifyBundle (Sei): message-bearing bundle is missing the last-message running-hash proof: messages={}",
                    content.messages().size());
            return fail();
        }
        final int contentStatus = metadata.status().protoOrdinal();
        if (metadata.nextMessageId() != proven.nextMessageId()
                || metadata.receivedMessageId() != proven.receivedMessageId()
                || contentStatus != proven.status()
                || !metadata.sentRunningHash().equals(Bytes.wrap(proven.sentRunningHash()))
                || !metadata.receivedRunningHash().equals(Bytes.wrap(proven.receivedRunningHash()))) {
            log.warn(
                    "verifyBundle (Sei): bundle content metadata does not match proven queue state: content={}, proven={}",
                    metadataSummary(metadata),
                    metadataSummary(proven));
            return fail();
        }
        log.info(
                "verifyBundle (Sei): bundle content parsed: messages={}, contentMetadata={}, claimedNewTrustAnchor={} bytes, claimedNewTrustAnchorId=0x{}",
                content.messages().size(),
                metadataSummary(metadata),
                content.newTrustAnchor().length(),
                content.newTrustAnchorId().toHex());

        // 2. The bundle's messages must start after the peer's proven acked message.
        if (!startsAfterAckedMessage(content, proven)) {
            return fail();
        }

        // 3. Scope the queue metadata to the bundle's last message.
        final ClprBundleContent scopedContent = scopeToLastMessage(content, proven);

        // 4. Reconcile trust-anchor rotation: the verifier-computed successor is authoritative.
        final ClprBundleContent outContent;
        if (verified.newTrustAnchor() == null) {
            if (content.newTrustAnchor().length() != 0) {
                log.warn(
                        "verifyBundle (Sei): content claims a rotation without proven evidence: claimedNewTrustAnchor={} bytes, claimedNewTrustAnchorId=0x{}",
                        content.newTrustAnchor().length(),
                        content.newTrustAnchorId().toHex());
                return fail();
            }
            outContent = scopedContent;
        } else {
            final var provenAnchor = Bytes.wrap(verified.newTrustAnchor());
            if (content.newTrustAnchor().length() != 0
                    && !content.newTrustAnchor().equals(provenAnchor)) {
                log.warn(
                        "verifyBundle (Sei): content new_trust_anchor differs from proven successor: claimed={} bytes id=0x{}, proven={} bytes id=0x{}",
                        content.newTrustAnchor().length(),
                        content.newTrustAnchorId().toHex(),
                        verified.newTrustAnchor().length,
                        Bytes.wrap(requireNonNull(verified.newTrustAnchorId())).toHex());
                return fail();
            }
            outContent = scopedContent
                    .copyBuilder()
                    .newTrustAnchor(provenAnchor)
                    .newTrustAnchorId(Bytes.wrap(requireNonNull(verified.newTrustAnchorId())))
                    .build();
        }

        return bundleSuccess(outContent, verified);
    }

    /**
     * Checks that a bundle with messages starts after the peer's proven {@code ackedMessageId}: the peer has seen every
     * message up to it acknowledged, so a valid bundle never carries those again (verifier interface spec, section 3).
     * A bundle with messages has a proven last message; {@link #execute} rejects one without it.
     */
    private static boolean startsAfterAckedMessage(
            @NonNull final ClprBundleContent content, @NonNull final ProvenQueueMetadata proven) {
        final int messageCount = content.messages().size();
        if (messageCount == 0) {
            return true;
        }
        final long firstMessageId = proven.lastBundleMessageId() - messageCount + 1;
        if (firstMessageId > proven.ackedMessageId()) {
            return true;
        }
        log.warn(
                "verifyBundle (Sei): bundle of {} messages starts at message {}, at or before the peer's acked message"
                        + " {}",
                messageCount,
                firstMessageId,
                proven.ackedMessageId());
        return false;
    }

    /**
     * Scopes the queue metadata of a bundle that stops before the peer's last queued message to the bundle's last
     * message.
     *
     * <p>The relayed metadata describes the peer's whole queue: {@code nextMessageId} and {@code sentRunningHash} are
     * the values after its last queued message. A bundle capped by {@code max_messages_per_bundle} or
     * {@code max_sync_bytes} ends at an earlier message {@code L}, and its proof carries the running-hash slot of
     * {@code L}. The CLPR Service places the bundle's messages before {@code nextMessageId} and checks them against
     * {@code sentRunningHash}, so both are replaced with their values as of {@code L}: {@code nextMessageId = L + 1}
     * and {@code sentRunningHash} = the proven running hash of {@code L}. The verifier has already bound the proven
     * slot to {@code L}. A bundle without messages, or that ends at the peer's last queued message, keeps the peer's
     * queue metadata.
     *
     * @return the content with its metadata as of the bundle's last message, or unchanged when there is nothing to
     * scope
     */
    @NonNull
    private static ClprBundleContent scopeToLastMessage(
            @NonNull final ClprBundleContent content, @NonNull final ProvenQueueMetadata proven) {
        final long lastBundleMessageId = proven.lastBundleMessageId();
        final long lastQueuedMessageId = proven.nextMessageId() - 1;
        final int messageCount = content.messages().size();
        if (lastBundleMessageId == 0 || messageCount == 0 || lastBundleMessageId == lastQueuedMessageId) {
            return content;
        }
        log.info(
                "verifyBundle (Sei): bundle of {} messages stops at message {}, before the peer's last queued message"
                        + " {}",
                messageCount,
                lastBundleMessageId,
                lastQueuedMessageId);
        final ClprQueueMetadata metadata = requireNonNull(content.metadata());
        return content.copyBuilder()
                .metadata(metadata.copyBuilder()
                        .nextMessageId(lastBundleMessageId + 1)
                        .sentRunningHash(Bytes.wrap(proven.lastMessageRunningHash()))
                        .build())
                .build();
    }

    @NonNull
    private PricedResult bundleSuccess(
            @NonNull final ClprBundleContent outContent,
            @NonNull final SeiCometBftProofVerifier.VerifiedBundle verified) {
        // Metadata absent (a state-update-only bundle) → the zero-nextMessageId sentinel, with full
        // 32-byte zero hashes so it encodes against the bytes32 fields. Otherwise the proven queue state,
        // with endpointManifestVersion sourced from the PROVEN Channel slot (offset 15) rather than the
        // relayed content — a relay could otherwise inflate it to suppress our manifest re-pushes (spec §4.5).
        final ClprQueueMetadata meta = outContent.metadata();
        final Tuple metaTuple = meta == null
                ? absentMetadataTuple()
                : metadataTuple(meta, requireNonNull(verified.queueMetadata()).endpointManifestVersion());
        if (metaTuple == null) {
            log.warn("verifyBundle (Sei): queue metadata is not ABI-encodable");
            return fail();
        }
        final byte[][] messageBytes = outContent.messages().stream()
                .map(msg -> ClprMessagePayload.PROTOBUF.toBytes(msg).toByteArray())
                .toArray(byte[][]::new);
        final byte[] newTrustAnchor = outContent.newTrustAnchor().toByteArray();
        final byte[] newTrustAnchorId = outContent.newTrustAnchorId().toByteArray();
        log.info(
                "verifyBundle (Sei) EXIT: SUCCESS blockHash={} messages={}",
                verified.blockHash32() == null ? "none" : Bytes.wrap(verified.blockHash32()),
                messageBytes.length);
        // §4.2 Step 1b: append the extracted manifest as the 5th member (DEFAULT → version 0 = absent).
        ClprEndpointManifest manifest = ClprEndpointManifest.DEFAULT;
        final byte[] manifestBytes = verified.newEndpointManifestBytes();
        if (manifestBytes.length > 0) {
            try {
                manifest = ClprEndpointManifest.PROTOBUF.parseStrict(
                        Bytes.wrap(manifestBytes).toReadableSequentialData());
            } catch (final Exception e) {
                // The verifier already strict-parsed this preimage; a re-parse failure is a defect, not
                // a proof failure — surface as a bundle verification failure rather than escaping.
                log.warn("verifyBundle (Sei): proven manifest bytes are not a ClprEndpointManifest", e);
                return fail();
            }
        }
        return gasOnly(
                successResult(
                        VERIFY_BUNDLE_RETURN.encode(Tuple.of(
                                metaTuple,
                                messageBytes,
                                newTrustAnchor,
                                newTrustAnchorId,
                                manifestStructTuple(manifest))),
                        GAS_REQUIREMENT),
                SUCCESS,
                false);
    }

    @NonNull
    private PricedResult fail() {
        return gasOnly(
                ordinalRevertResult(CLPR_BUNDLE_VERIFICATION_FAILED, GAS_REQUIREMENT),
                CLPR_BUNDLE_VERIFICATION_FAILED,
                false);
    }

    @NonNull
    private static String metadataSummary(@NonNull final ClprQueueMetadata metadata) {
        return "nextMessageId=" + metadata.nextMessageId()
                + ", receivedMessageId=" + metadata.receivedMessageId()
                + ", status=" + metadata.status().protoOrdinal()
                + ", sentRunningHash=" + metadata.sentRunningHash()
                + ", receivedRunningHash=" + metadata.receivedRunningHash()
                + ", trustAnchorId=" + metadata.trustAnchorId();
    }

    @NonNull
    private static String metadataSummary(@NonNull final ProvenQueueMetadata metadata) {
        return "nextMessageId=" + metadata.nextMessageId()
                + ", receivedMessageId=" + metadata.receivedMessageId()
                + ", status=" + metadata.status()
                + ", sentRunningHash=" + Bytes.wrap(metadata.sentRunningHash())
                + ", receivedRunningHash=" + Bytes.wrap(metadata.receivedRunningHash())
                + ", ackedMessageId=" + metadata.ackedMessageId()
                + ", lastBundleMessageId=" + metadata.lastBundleMessageId()
                + ", lastMessageRunningHash=" + Bytes.wrap(metadata.lastMessageRunningHash());
    }
}
